// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

// Package multitun implements a tun.Device that is made of a sequence of
// underlying devices, newest last.
//
// This is necessary because Android VPN interfaces have a static
// configuration: any change of routes or addresses means establishing a new
// interface with a new file descriptor, while wgengine.NewUserspaceEngine
// assumes a single tun.Device for its whole life.
//
// Every device that is added is closed exactly once, whatever the order and
// speed in which devices come and go. That matters beyond tidiness: the kernel
// keeps an interface (with its address) for as long as any file descriptor to
// it is open, so a device that is never closed is a stale interface left on
// the phone, and two interfaces with the same address stop apps that join
// multicast groups by address (ATAK does) from working.
package multitun

import (
	"errors"
	"log"
	"os"
	"runtime/debug"
	"sync"
	"time"

	"github.com/tailscale/wireguard-go/tun"
	"tailscale.com/syncs"
)

// replaceGrace is how long a read error on the newest device is held back
// in case it is only Android revoking the interface a moment before the
// replacement is handed over.
const replaceGrace = 500 * time.Millisecond

// Device is a tun.Device over a sequence of devices. The newest one carries
// all reads and writes; when a newer one is added the older one is stopped
// and closed at once.
type Device struct {
	defaultMTU int

	adds      chan tun.Device
	events    chan tun.Event
	closing   chan struct{} // closed by Close
	closeOnce sync.Once
	closeErr  chan error
	reads     chan readRequest
	writes    chan writeRequest
	mtus      chan chan mtuReply
	names     chan chan nameReply
	shutdowns chan chan struct{}

	mu      sync.Mutex
	members []*member // every device not yet fully released, newest last

	downMu sync.Mutex
	// downCh is closed when the Device is brought down, such as when
	// Tailscale transitions to the Stopped state. Outgoing packets are then
	// dropped, and Write returns immediately, until Up is called.
	// It can be read without holding downMu, but the mutex must be held when
	// writing. See Down and tailscale/tailscale#18679.
	downCh syncs.AtomicValue[chan struct{}]
	down   bool // whether downCh is closed
}

// member is one underlying device and the goroutines serving it.
type member struct {
	dev tun.Device

	stop     chan struct{} // closed to make the pumps stop taking requests
	stopOnce sync.Once

	closeOnce sync.Once
	closeErr  error

	pumps sync.WaitGroup // read, write and event pumps
}

func newMember(dev tun.Device) *member {
	return &member{dev: dev, stop: make(chan struct{})}
}

func (m *member) stopped() bool {
	select {
	case <-m.stop:
		return true
	default:
		return false
	}
}

func (m *member) signalStop() { m.stopOnce.Do(func() { close(m.stop) }) }

// closeDevice closes the underlying device, once, however often it is asked
// and from wherever. Closing the file descriptor is what releases the kernel
// interface.
func (m *member) closeDevice() error {
	m.closeOnce.Do(func() { m.closeErr = m.dev.Close() })
	return m.closeErr
}

// release stops the member, closes its device and waits for its goroutines.
// It is safe to call more than once and concurrently.
func (m *member) release() error {
	m.signalStop()
	err := m.closeDevice() // also unblocks a pump that is inside dev.Read
	m.pumps.Wait()
	return err
}

type readRequest struct {
	slab    []byte
	packets []tun.ReadPacket
	reply   chan<- ioReply
}

type writeRequest struct {
	data   [][]byte
	offset int
	reply  chan<- ioReply
}

type ioReply struct {
	count int
	err   error
}

type mtuReply struct {
	mtu int
	err error
}

type nameReply struct {
	name string
	err  error
}

// New returns a Device with no underlying device yet, brought down.
// defaultMTU is reported until the first device is added.
func New(defaultMTU int) *Device {
	d := &Device{
		defaultMTU: defaultMTU,
		adds:       make(chan tun.Device),
		events:     make(chan tun.Event),
		closing:    make(chan struct{}),
		closeErr:   make(chan error),
		reads:      make(chan readRequest),
		writes:     make(chan writeRequest),
		mtus:       make(chan chan mtuReply),
		names:      make(chan chan nameReply),
		shutdowns:  make(chan chan struct{}),
		down:       true, // initially down
	}
	downCh := make(chan struct{})
	d.downCh.Store(downCh)
	close(downCh)
	go d.run()
	return d
}

func (d *Device) run() {
	defer func() {
		if p := recover(); p != nil {
			log.Printf("panic in multitun.run %s: %s", p, debug.Stack())
			panic(p)
		}
	}()

	var cur *member // the newest device
	for {
		select {
		case dev := <-d.adds:
			next := newMember(dev)
			old := cur
			cur = next
			if old != nil {
				// Stop the old device's pumps taking requests before the new ones
				// start, so a request does not go to a device on its way out.
				old.signalStop()
			}
			d.mu.Lock()
			d.members = append(d.members, next)
			d.mu.Unlock()
			d.start(next)
			if old != nil {
				// Android does not unblock a pending read on the old descriptor when
				// a new one is established, so close it instead of draining it.
				go d.retire(old)
			}
		case done := <-d.shutdowns:
			d.releaseAll()
			cur = nil
			close(done)
		case <-d.closing:
			d.closeErr <- d.releaseAll()
			return
		case m := <-d.mtus:
			r := mtuReply{mtu: d.defaultMTU}
			if cur != nil {
				r.mtu, r.err = cur.dev.MTU()
			}
			m <- r
		case n := <-d.names:
			var r nameReply
			if cur != nil {
				r.name, r.err = cur.dev.Name()
			}
			n <- r
		}
	}
}

// retire releases an old device and forgets it.
func (d *Device) retire(m *member) {
	m.release()
	d.mu.Lock()
	for i, x := range d.members {
		if x == m {
			d.members = append(d.members[:i:i], d.members[i+1:]...)
			break
		}
	}
	d.mu.Unlock()
}

// releaseAll releases every device that is still around, whether it is the
// newest, on its way out, or never got to serve a request.
func (d *Device) releaseAll() error {
	d.mu.Lock()
	all := append([]*member(nil), d.members...)
	d.members = nil
	d.mu.Unlock()
	var first error
	for _, m := range all {
		if err := m.release(); err != nil && first == nil {
			first = err
		}
	}
	return first
}

func (d *Device) start(m *member) {
	m.pumps.Add(3)
	go d.readPump(m)
	go d.writePump(m)
	go d.eventPump(m)
}

func (d *Device) readPump(m *member) {
	defer m.pumps.Done()
	defer func() {
		if p := recover(); p != nil {
			log.Printf("panic in multitun.readPump %s: %s", p, debug.Stack())
			panic(p)
		}
	}()
	for {
		// Prefer stopping to taking another request when both are possible.
		select {
		case <-m.stop:
			return
		case <-d.closing:
			return
		default:
		}
		select {
		case r := <-d.reads:
			n, err := m.dev.Read(r.slab, r.packets)
			if err != nil && !m.stopped() {
				// Android may revoke the old interface a moment before the new one is
				// handed over; that is not an error for the caller.
				select {
				case <-m.stop:
				case <-d.closing:
				case <-time.After(replaceGrace):
				}
			}
			if err != nil && m.stopped() {
				n, err = 0, nil
			}
			r.reply <- ioReply{n, err}
			if m.stopped() {
				return
			}
		case <-m.stop:
			return
		case <-d.closing:
			return
		}
	}
}

func (d *Device) writePump(m *member) {
	defer m.pumps.Done()
	defer func() {
		if p := recover(); p != nil {
			log.Printf("panic in multitun.writePump %s: %s", p, debug.Stack())
			panic(p)
		}
	}()
	for {
		select {
		case <-m.stop:
			return
		case <-d.closing:
			return
		default:
		}
		select {
		case w := <-d.writes:
			n, err := m.dev.Write(w.data, w.offset)
			w.reply <- ioReply{n, err}
		case <-m.stop:
			return
		case <-d.closing:
			return
		}
	}
}

func (d *Device) eventPump(m *member) {
	defer m.pumps.Done()
	defer func() {
		if p := recover(); p != nil {
			log.Printf("panic in multitun.eventPump %s: %s", p, debug.Stack())
			panic(p)
		}
	}()
	for {
		select {
		case e, ok := <-m.dev.Events():
			if !ok {
				return
			}
			select {
			case d.events <- e:
			case <-m.stop:
				return
			case <-d.closing:
				return
			}
		case <-m.stop:
			return
		case <-d.closing:
			return
		}
	}
}

// Add makes dev the device that carries traffic and retires the previous
// one. If the Device is already closed, dev is closed at once so its
// interface is not left behind.
func (d *Device) Add(dev tun.Device) {
	select {
	case d.adds <- dev:
	case <-d.closing:
		dev.Close()
	}
}

// Up brings the Device up, allowing it to write packets to the underlying
// tunnel device. If there is no underlying device yet, write operations are
// pended until one is added with Add.
//
// It reports whether this call brought the device up.
func (d *Device) Up() bool {
	d.downMu.Lock()
	defer d.downMu.Unlock()
	if !d.down {
		return false
	}
	d.downCh.Store(make(chan struct{}))
	d.down = false
	return true
}

// Down brings the Device down, causing all outgoing packets to be dropped
// without waiting for the underlying tunnel device, and makes all Write calls
// return immediately until Up is called.
//
// It mainly exists to distinguish between cases where the underlying device
// is temporarily unavailable due to VPN reconfiguration, in which case write
// requests should be pended, and cases where Tailscale is stopped, where any
// pending and new requests should complete immediately to prevent deadlocks.
// See tailscale/tailscale#18679.
//
// It reports whether this call brought the device down.
func (d *Device) Down() bool {
	d.downMu.Lock()
	defer d.downMu.Unlock()
	if d.down {
		return false
	}
	close(d.downCh.Load())
	d.down = true
	return true
}

// File implements tun.Device. The underlying file descriptor is not constant
// on Android, so there is none to give.
func (d *Device) File() *os.File {
	panic("not available on Android")
}

// Read implements tun.Device.
func (d *Device) Read(slab []byte, packets []tun.ReadPacket) (int, error) {
	r := make(chan ioReply)
	select {
	// We don't care about d.downCh here, as it's fine to continue waiting
	// until the tunnel is up again or the Device is permanently closed. This
	// does not block WireGuard reconfiguration.
	case d.reads <- readRequest{slab: slab, packets: packets, reply: r}:
		rep := <-r
		return rep.count, rep.err
	case <-d.closing:
		return 0, os.ErrClosed
	}
}

// Write implements tun.Device.
func (d *Device) Write(data [][]byte, offset int) (int, error) {
	r := make(chan ioReply)
	select {
	case d.writes <- writeRequest{data: data, offset: offset, reply: r}:
		rep := <-r
		return rep.count, rep.err
	case <-d.downCh.Load():
		// Drop the packet silently if the tunnel is down. Otherwise a race may
		// occur during wireguard reconfig and result in a deadlock, since a
		// wireguard-go/device.Peer cannot be removed until its
		// RoutineSequentialReceiver returns, and it will not return if it is
		// blocked in Write while sending to d.writes without a receiver.
		return 0, nil
	case <-d.closing:
		return 0, os.ErrClosed
	}
}

// MTU implements tun.Device.
func (d *Device) MTU() (int, error) {
	r := make(chan mtuReply)
	select {
	case d.mtus <- r:
		rep := <-r
		return rep.mtu, rep.err
	case <-d.closing:
		return d.defaultMTU, os.ErrClosed
	}
}

// Name implements tun.Device.
func (d *Device) Name() (string, error) {
	r := make(chan nameReply)
	select {
	case d.names <- r:
		rep := <-r
		return rep.name, rep.err
	case <-d.closing:
		return "", os.ErrClosed
	}
}

// Events implements tun.Device.
func (d *Device) Events() <-chan tun.Event { return d.events }

// Shutdown closes every underlying device and returns once they are all
// released. The Device stays usable: a later Add starts a new sequence.
func (d *Device) Shutdown() {
	done := make(chan struct{})
	select {
	case d.shutdowns <- done:
		<-done
	case <-d.closing:
	}
}

// Close implements tun.Device: it releases every underlying device and
// closes the Device for good.
func (d *Device) Close() error {
	first := false
	d.closeOnce.Do(func() {
		first = true
		close(d.closing)
	})
	if !first {
		return errors.New("multitun: already closed")
	}
	return <-d.closeErr
}

// BatchSize implements tun.Device.
func (d *Device) BatchSize() int {
	// TODO(raggi): currently Android disallows the necessary ioctls to enable
	// batching. File a bug.
	return 1
}
