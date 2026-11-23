// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package multitun

import (
	"errors"
	"fmt"
	"os"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/tailscale/wireguard-go/tun"
)

// fakeDev stands in for an Android TUN device: Read blocks until a packet is
// fed to it or the device is closed (which is what closing the descriptor does).
type fakeDev struct {
	name    string
	in      chan []byte
	written chan []byte
	events  chan tun.Event

	closed  chan struct{}
	closes  atomic.Int32
	revoked chan struct{} // closed to make Read fail the way a revoked interface does
}

func newFakeDev(name string) *fakeDev {
	return &fakeDev{
		name:    name,
		in:      make(chan []byte, 8),
		written: make(chan []byte, 64),
		events:  make(chan tun.Event),
		closed:  make(chan struct{}),
		revoked: make(chan struct{}),
	}
}

func (f *fakeDev) File() *os.File { return nil }

func (f *fakeDev) Read(slab []byte, packets []tun.ReadPacket) (int, error) {
	select {
	case p := <-f.in:
		n := copy(slab, p)
		packets[0] = tun.ReadPacket{Offset: 0, Size: n}
		return 1, nil
	case <-f.closed:
		return 0, os.ErrClosed
	case <-f.revoked:
		return 0, errors.New("interface revoked")
	}
}

func (f *fakeDev) Write(bufs [][]byte, offset int) (int, error) {
	select {
	case <-f.closed:
		return 0, os.ErrClosed
	default:
	}
	for _, b := range bufs {
		f.written <- append([]byte(nil), b[offset:]...)
	}
	return len(bufs), nil
}

func (f *fakeDev) MTU() (int, error)        { return 1280, nil }
func (f *fakeDev) Name() (string, error)    { return f.name, nil }
func (f *fakeDev) Events() <-chan tun.Event { return f.events }
func (f *fakeDev) BatchSize() int           { return 1 }

func (f *fakeDev) Close() error {
	if f.closes.Add(1) == 1 {
		close(f.closed)
	}
	return nil
}

// engine plays wireguard-go: it reads from the Device in a loop.
type engine struct {
	got  chan string
	errs chan error
	done chan struct{}
}

func startEngine(d *Device) *engine {
	e := &engine{got: make(chan string, 64), errs: make(chan error, 8), done: make(chan struct{})}
	go func() {
		defer close(e.done)
		slab := make([]byte, 2048)
		packets := make([]tun.ReadPacket, 1)
		for {
			n, err := d.Read(slab, packets)
			if err != nil {
				e.errs <- err
				return
			}
			if n > 0 {
				p := packets[0]
				e.got <- string(slab[p.Offset : p.Offset+p.Size])
			}
		}
	}()
	return e
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

// TestEveryDeviceIsClosedExactlyOnce is the stale interface bug: devices added
// in quick succession (route changes arrive in bursts) left the ones in the
// middle open forever, each one an interface left on the phone with its
// address, and stalled the readers behind them.
func TestEveryDeviceIsClosedExactlyOnce(t *testing.T) {
	d := New(1280)
	defer d.Close()
	d.Up()
	e := startEngine(d)

	devs := make([]*fakeDev, 6)
	for i := range devs {
		devs[i] = newFakeDev(fmt.Sprintf("tun%d", i))
		d.Add(devs[i]) // no pause: as fast as updateTUN can establish them
	}
	last := devs[len(devs)-1]

	waitFor(t, "every superseded device to be closed", func() bool {
		for _, f := range devs[:len(devs)-1] {
			if f.closes.Load() == 0 {
				return false
			}
		}
		return true
	})
	time.Sleep(50 * time.Millisecond) // a second close would show by now
	for _, f := range devs[:len(devs)-1] {
		if n := f.closes.Load(); n != 1 {
			t.Errorf("%s closed %d times, want exactly once", f.name, n)
		}
	}
	if n := last.closes.Load(); n != 0 {
		t.Errorf("the newest device was closed %d times while in use", n)
	}

	// and the newest carries the traffic, both ways
	if name, _ := d.Name(); name != last.name {
		t.Errorf("Name() = %q, want the newest device %q", name, last.name)
	}
	if _, err := d.Write([][]byte{[]byte("to-the-network")}, 0); err != nil {
		t.Fatal(err)
	}
	select {
	case p := <-last.written:
		if string(p) != "to-the-network" {
			t.Errorf("wrote %q", p)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("a write never reached the newest device")
	}
	last.in <- []byte("from-the-network")
	select {
	case p := <-e.got:
		if p != "from-the-network" {
			t.Errorf("read %q", p)
		}
	case err := <-e.errs:
		t.Fatalf("the reader failed: %v", err)
	case <-time.After(2 * time.Second):
		t.Fatal("a read was never served by the newest device (a stalled pump)")
	}

	if err := d.Close(); err != nil {
		t.Errorf("Close: %v", err)
	}
	for _, f := range devs {
		if n := f.closes.Load(); n != 1 {
			t.Errorf("after Close, %s closed %d times, want 1", f.name, n)
		}
	}
}

// TestConcurrentRebuilds hammers Add from several goroutines while traffic flows
// (run with -race): nothing may be left open but the last device.
func TestConcurrentRebuilds(t *testing.T) {
	d := New(1280)
	defer d.Close()
	d.Up()
	startEngine(d)

	var all []*fakeDev
	var mu sync.Mutex
	var wg sync.WaitGroup
	for g := 0; g < 4; g++ {
		wg.Add(1)
		go func(g int) {
			defer wg.Done()
			for i := 0; i < 15; i++ {
				f := newFakeDev(fmt.Sprintf("g%d-%d", g, i))
				mu.Lock()
				all = append(all, f)
				mu.Unlock()
				d.Add(f)
				d.Write([][]byte{{1, 2, 3}}, 0)
				time.Sleep(time.Duration(i%3) * time.Millisecond)
			}
		}(g)
	}
	wg.Wait()

	name, _ := d.Name()
	waitFor(t, "all but the newest device to be closed", func() bool {
		open := 0
		for _, f := range all {
			if f.closes.Load() == 0 {
				open++
			}
		}
		return open == 1
	})
	for _, f := range all {
		if n := f.closes.Load(); n > 1 {
			t.Errorf("%s closed %d times", f.name, n)
		} else if n == 0 && f.name != name {
			t.Errorf("%s is still open but %s is the newest", f.name, name)
		}
	}
}

// TestShutdownReleasesEverything: Shutdown (the VPN being brought down) must not
// wait on a device that never got to serve a request, and must leave the Device
// usable for the next sequence.
func TestShutdownReleasesEverything(t *testing.T) {
	d := New(1280)
	defer d.Close()
	d.Up()
	startEngine(d)

	devs := []*fakeDev{newFakeDev("a"), newFakeDev("b"), newFakeDev("c")}
	for _, f := range devs {
		d.Add(f)
	}
	done := make(chan struct{})
	go func() { d.Shutdown(); close(done) }()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("Shutdown hung")
	}
	for _, f := range devs {
		if n := f.closes.Load(); n != 1 {
			t.Errorf("%s closed %d times after Shutdown, want 1", f.name, n)
		}
	}

	next := newFakeDev("next")
	d.Add(next)
	next.in <- []byte("again")
	if name, _ := d.Name(); name != "next" {
		t.Errorf("after Shutdown a new device is not used: Name() = %q", name)
	}
}

// TestRevokedOldDeviceIsNotAnError: Android can revoke the old interface a
// moment before the new one is handed over. The reader must not see that as a
// failure (wireguard-go would tear the device down).
func TestRevokedOldDeviceIsNotAnError(t *testing.T) {
	d := New(1280)
	defer d.Close()
	d.Up()
	e := startEngine(d)

	old := newFakeDev("old")
	d.Add(old)
	waitFor(t, "the reader to be waiting on the old device", func() bool { return true })
	time.Sleep(50 * time.Millisecond)
	close(old.revoked) // the old read now fails, before any replacement exists
	time.Sleep(100 * time.Millisecond)

	next := newFakeDev("next")
	d.Add(next)
	next.in <- []byte("on-the-new-device")

	select {
	case p := <-e.got:
		if p != "on-the-new-device" {
			t.Errorf("read %q", p)
		}
	case err := <-e.errs:
		t.Fatalf("a revoked old device surfaced as a reader error: %v", err)
	case <-time.After(3 * time.Second):
		t.Fatal("nothing was read from the new device")
	}
}

// TestAddAfterCloseDoesNotLeak: a device that arrives after Close is closed too.
func TestAddAfterCloseDoesNotLeak(t *testing.T) {
	d := New(1280)
	d.Close()
	f := newFakeDev("late")
	d.Add(f)
	if n := f.closes.Load(); n != 1 {
		t.Errorf("a device added after Close was closed %d times, want 1", n)
	}
}

func TestUpDownAndMTU(t *testing.T) {
	d := New(1280)
	defer d.Close()
	if mtu, _ := d.MTU(); mtu != 1280 {
		t.Errorf("MTU before any device = %d", mtu)
	}
	if !d.Up() || d.Up() {
		t.Error("Up should report true once")
	}
	if !d.Down() || d.Down() {
		t.Error("Down should report true once")
	}
	// while down, a write is dropped at once even with no device
	done := make(chan struct{})
	go func() { d.Write([][]byte{{1}}, 0); close(done) }()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("a write blocked while the tunnel was down")
	}
}
