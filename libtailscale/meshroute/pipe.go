// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"tailscale.com/net/netmon"
)

// A Pipe is a mesh link that has no Android network: the app drives the
// radio itself (the LongWave USB dongle) and exchanges whole IPv4 packets
// with this package. While a pipe is set, flows for the mesh are relayed
// through a small host stack on the pipe, with the device's mesh address,
// instead of through sockets bound to an Android network.
//
// The app does the link layer (ARP, next hop selection, framing); a packet
// written to the pipe only needs to be routed.
type Pipe interface {
	// WriteMeshPacket sends one IPv4 packet toward the mesh. pkt is not
	// retained after the call returns.
	WriteMeshPacket(pkt []byte)
}

const (
	pipeNICID = 1

	// pipeMTU leaves room for the 802.11 and batman-adv headers on top of a
	// 1500 byte client frame, so nothing needs fragmenting on the air.
	pipeMTU = 1400

	pipeInputQueue = 1024
)

var (
	activePipeStack atomic.Pointer[pipeStack]

	pipeTx atomic.Int64
	pipeRx atomic.Int64

	errPipeNoAddress = errors.New("the mesh link has no IPv4 address yet")
)

// SetPipe attaches (or, with nil, detaches) a pipe mesh link.
func SetPipe(p Pipe) {
	var next *pipeStack
	if p != nil {
		var err error
		if next, err = newPipeStack(p); err != nil {
			return
		}
	}
	old := activePipeStack.Swap(next)
	pipeGen.Add(1)
	if old != nil {
		old.close()
	}
}

// pipeGen counts attach/detach events, so the backend can tell that the
// sockets it holds on an earlier pipe stack are dead and reopen them.
var pipeGen atomic.Uint64

// PipeGeneration returns a number that changes whenever the pipe is attached,
// replaced or detached.
func PipeGeneration() uint64 { return pipeGen.Load() }

// PipeInput hands the stack an IPv4 packet that arrived from the mesh for
// this device. It never blocks; packets are dropped when the stack falls
// behind, as a congested link would.
func PipeInput(pkt []byte) {
	if ps := activePipeStack.Load(); ps != nil {
		ps.input(pkt)
	}
}

// activePipe returns the attached pipe's stack, or nil.
func activePipe() *pipeStack { return activePipeStack.Load() }

type pingKey struct {
	dst [4]byte
	id  uint16
	seq uint16
}

// pipeStack is a gVisor host with the device's mesh address on the pipe.
type pipeStack struct {
	ipstack *stack.Stack
	linkEP  *channel.Endpoint
	out     Pipe
	ctx     context.Context
	cancel  context.CancelFunc
	in      chan []byte

	mu     sync.Mutex
	addr   netip.Addr // the address currently on the NIC
	pings  map[pingKey]chan struct{}
	pingID uint16

	pub publisher // listeners that give peers a way in to the apps on this phone (publish.go)
}

func newPipeStack(out Pipe) (*pipeStack, error) {
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	sack := tcpip.TCPSACKEnabled(true)
	s.SetTransportProtocolOption(tcp.ProtocolNumber, &sack)

	ep := channel.New(512, pipeMTU, "")
	if err := s.CreateNIC(pipeNICID, ep); err != nil {
		return nil, errors.New(err.String())
	}
	s.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: pipeNICID}})

	ctx, cancel := context.WithCancel(context.Background())
	p := &pipeStack{
		ipstack: s,
		linkEP:  ep,
		out:     out,
		ctx:     ctx,
		cancel:  cancel,
		in:      make(chan []byte, pipeInputQueue),
		pings:   make(map[pingKey]chan struct{}),
	}
	go p.outboundLoop()
	go p.inboundLoop()
	p.startPublishing()
	return p, nil
}

func (p *pipeStack) close() {
	p.stopPublishing(true)
	p.cancel()
	p.linkEP.Close()
	p.ipstack.Close()
}

func (p *pipeStack) outboundLoop() {
	for {
		pb := p.linkEP.ReadContext(p.ctx)
		if pb == nil {
			return
		}
		view := pb.ToView()
		pkt := append([]byte(nil), view.AsSlice()...)
		view.Release()
		pb.DecRef()
		pipeTx.Add(1)
		p.out.WriteMeshPacket(pkt)
	}
}

func (p *pipeStack) input(pkt []byte) {
	select {
	case p.in <- append([]byte(nil), pkt...):
	default:
	}
}

func (p *pipeStack) inboundLoop() {
	for {
		select {
		case <-p.ctx.Done():
			return
		case pkt := <-p.in:
			pipeRx.Add(1)
			p.deliver(pkt)
		}
	}
}

// deliver gives an arrived packet to whoever wants it: a pending ping, or
// the stack.
func (p *pipeStack) deliver(pkt []byte) {
	if len(pkt) >= header.IPv4MinimumSize && pkt[0]>>4 == 4 && header.IsV4MulticastAddress(tcpip.AddrFrom4([4]byte(pkt[16:20]))) {
		// What a peer announces to a group carries the endpoint apps should use to reach it,
		// and the packet says where it came from: keep the pairing (peers.go).
		if ihl := int(pkt[0]&0x0f) * 4; ihl >= header.IPv4MinimumSize && len(pkt) > ihl+header.UDPMinimumSize && pkt[9] == byte(header.UDPProtocolNumber) {
			noteAdvertised(netip.AddrFrom4([4]byte(pkt[12:16])), pkt[ihl+header.UDPMinimumSize:])
		}
		// A group the apps asked for (TAK's situational awareness, say): there is no
		// flow of ours to terminate it, so it goes straight to the device, where the
		// apps that joined the group on the VPN interface hear it.
		if kind, ok := divertPacket(pkt); ok && kind == netMesh {
			if w := deviceWriter.Load(); w != nil {
				(*w)(pkt)
			}
		}
		return
	}
	// The stack only accepts packets for addresses it holds; keep it in step with
	// the device's mesh address so what arrives for a socket we hold (magicsock's
	// port, see listenUDP) is not dropped before anything has dialled out.
	p.ensureAddr()
	if len(pkt) >= header.IPv4MinimumSize+header.ICMPv4MinimumSize && header.IPv4(pkt).TransportProtocol() == header.ICMPv4ProtocolNumber {
		ihl := int(pkt[0]&0x0f) * 4
		if ihl >= header.IPv4MinimumSize && len(pkt) >= ihl+header.ICMPv4MinimumSize {
			icmp := header.ICMPv4(pkt[ihl:])
			if icmp.Type() == header.ICMPv4EchoReply {
				key := pingKey{id: icmp.Ident(), seq: icmp.Sequence()}
				copy(key.dst[:], pkt[12:16])
				if p.finishPing(key) {
					return
				}
			}
		}
	}
	pb := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(pkt)})
	p.linkEP.InjectInbound(header.IPv4ProtocolNumber, pb)
	pb.DecRef()
}

// ensureAddr makes sure the NIC holds the device's current mesh address and
// returns it.
func (p *pipeStack) ensureAddr() (netip.Addr, error) {
	s := cur.Load()
	if s == nil || !s.LocalAddr.IsValid() {
		return netip.Addr{}, errPipeNoAddress
	}
	want := s.LocalAddr
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.addr == want {
		return want, nil
	}
	if p.addr.IsValid() {
		p.ipstack.RemoveAddress(pipeNICID, tcpip.AddrFrom4(p.addr.As4()))
	}
	err := p.ipstack.AddProtocolAddress(pipeNICID, tcpip.ProtocolAddress{
		Protocol:          ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom4(want.As4()).WithPrefix(),
	}, stack.AddressProperties{})
	if err != nil {
		return netip.Addr{}, errors.New(err.String())
	}
	p.addr = want
	return want, nil
}

// dial opens a TCP connection or a connected UDP socket to dst across the
// pipe. network is "tcp4" or "udp4".
func (p *pipeStack) dial(ctx context.Context, network string, dst netip.AddrPort) (net.Conn, error) {
	local, err := p.ensureAddr()
	if err != nil {
		return nil, err
	}
	remote := tcpip.FullAddress{NIC: pipeNICID, Addr: tcpip.AddrFrom4(dst.Addr().As4()), Port: dst.Port()}
	switch network {
	case "tcp4":
		ctx, cancel := context.WithTimeout(ctx, meshTCPDialTimeout)
		defer cancel()
		c, err := gonet.DialContextTCP(ctx, p.ipstack, remote, ipv4.ProtocolNumber)
		if err != nil {
			return nil, err
		}
		return c, nil
	case "udp4":
		c, err := gonet.DialUDP(p.ipstack, &tcpip.FullAddress{NIC: pipeNICID, Addr: tcpip.AddrFrom4(local.As4())}, &remote, ipv4.ProtocolNumber)
		if err != nil {
			return nil, err
		}
		return c, nil
	}
	return nil, errors.New("unsupported network " + network)
}

// pipeUDP is a UDP socket on the pipe stack, adapted to what meshDualConn
// needs of its mesh half. magicsock's WireGuard and disco traffic for peers
// on the mesh goes through it.
type pipeUDP struct {
	c  *gonet.UDPConn
	ps *pipeStack
}

// listenUDP binds a UDP socket on the pipe stack to port, on any address, so
// it can be created before the device has a mesh address.
func (p *pipeStack) listenUDP(port uint16) (*pipeUDP, error) {
	c, err := gonet.DialUDP(p.ipstack, &tcpip.FullAddress{NIC: pipeNICID, Port: port}, nil, ipv4.ProtocolNumber)
	if err != nil {
		return nil, err
	}
	return &pipeUDP{c: c, ps: p}, nil
}

func (u *pipeUDP) ReadFromUDPAddrPort(b []byte) (int, netip.AddrPort, error) {
	n, from, err := u.c.ReadFrom(b)
	if err != nil {
		// The stack is gone or the socket closed: end the read loop.
		return 0, netip.AddrPort{}, net.ErrClosed
	}
	ua, ok := from.(*net.UDPAddr)
	if !ok {
		return n, netip.AddrPort{}, nil
	}
	ap := ua.AddrPort()
	return n, netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port()), nil
}

func (u *pipeUDP) WriteToUDPAddrPort(b []byte, addr netip.AddrPort) (int, error) {
	if _, err := u.ps.ensureAddr(); err != nil {
		return 0, err
	}
	return u.c.WriteTo(b, &net.UDPAddr{IP: addr.Addr().AsSlice(), Port: int(addr.Port())})
}

func (u *pipeUDP) SetWriteDeadline(t time.Time) error { return u.c.SetWriteDeadline(t) }

func (u *pipeUDP) Close() error { return u.c.Close() }

// pipeIfIndex is the index given to the pipe's pseudo interface; real
// interfaces on a phone have small indexes.
const pipeIfIndex = 10_000

// PipeInterface describes the pipe mesh link as a network interface, or nil
// when there is none or it has no address yet. Android has no interface for
// the dongle, so Tailscale's interface list would never include the mesh
// address; adding this entry is what makes it advertise the address as a
// local endpoint, as it does for the address of an Ethernet or Wi-Fi mesh link,
// and lets peers on the mesh find us with disco.
func PipeInterface() *netmon.Interface {
	if activePipe() == nil {
		return nil
	}
	s := cur.Load()
	if s == nil || !s.LocalAddr.IsValid() {
		return nil
	}
	return &netmon.Interface{
		Interface: &net.Interface{
			Name:  "longwave0",
			Index: pipeIfIndex,
			MTU:   pipeMTU,
			Flags: net.FlagUp | net.FlagBroadcast | net.FlagMulticast,
		},
		AltAddrs: []net.Addr{&net.IPNet{IP: net.IP(s.LocalAddr.AsSlice()), Mask: net.CIDRMask(32, 32)}},
	}
}

// sendMulticast sends a UDP datagram the device's apps addressed to a group
// that is routed to the mesh. gVisor's forwarder is not offered group
// traffic, so it is passed on as it is, from the device's mesh address (the
// checksums follow the new source). Anything but plain UDP is dropped: the
// kernel's own IGMP is not ours to relay, the host stack has joined the
// groups itself.
func (p *pipeStack) sendMulticast(pkt []byte) {
	local, err := p.ensureAddr()
	if err != nil || len(pkt) < header.IPv4MinimumSize {
		return
	}
	ip := header.IPv4(pkt)
	total := int(ip.TotalLength())
	ihl := int(ip.HeaderLength())
	if !ip.IsValid(len(pkt)) || ip.TransportProtocol() != header.UDPProtocolNumber || total > pipeMTU || ip.More() || ip.FragmentOffset() != 0 || total < ihl+header.UDPMinimumSize {
		return
	}
	out := append([]byte(nil), pkt[:total]...)
	h := header.IPv4(out)
	// A position report names the address to reach its sender at; on the mesh that is not the
	// tailnet address the app is bound to but the one this phone has here (cotrewrite.go).
	if orig := netip.AddrFrom4([4]byte(out[12:16])); orig != local {
		if np, ok := rewriteAddr(out[ihl+header.UDPMinimumSize:], orig, local); ok {
			grown := make([]byte, 0, ihl+header.UDPMinimumSize+len(np))
			grown = append(append(grown, out[:ihl+header.UDPMinimumSize]...), np...)
			if len(grown) <= pipeMTU {
				out = grown
				h = header.IPv4(out)
				h.SetTotalLength(uint16(len(out)))
				header.UDP(out[ihl:]).SetLength(uint16(len(out) - ihl))
			}
		}
	}
	h.SetSourceAddress(tcpip.AddrFrom4(local.As4()))
	h.SetChecksum(0)
	h.SetChecksum(^h.CalculateChecksum())
	udpBytes := out[ihl:]
	if u := header.UDP(udpBytes); u.Checksum() != 0 { // zero means the sender did not use one
		u.SetChecksum(0)
		pseudo := make([]byte, 12+len(udpBytes))
		copy(pseudo[0:4], out[12:16])
		copy(pseudo[4:8], out[16:20])
		pseudo[9] = byte(header.UDPProtocolNumber)
		pseudo[10], pseudo[11] = byte(len(udpBytes)>>8), byte(len(udpBytes))
		copy(pseudo[12:], udpBytes)
		sum := ^checksum(pseudo)
		if sum == 0 {
			sum = 0xffff
		}
		u.SetChecksum(sum)
	}
	pipeTx.Add(1)
	p.out.WriteMeshPacket(out)
}

func (p *pipeStack) startPing(key pingKey) chan struct{} {
	done := make(chan struct{})
	p.mu.Lock()
	p.pings[key] = done
	p.mu.Unlock()
	return done
}

func (p *pipeStack) finishPing(key pingKey) bool {
	p.mu.Lock()
	done, ok := p.pings[key]
	delete(p.pings, key)
	p.mu.Unlock()
	if ok {
		close(done)
	}
	return ok
}

func (p *pipeStack) nextPingID() uint16 {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.pingID++
	return p.pingID
}

// ping sends the echo request in pkt (an IPv4 packet whose header is ihl
// bytes) across the pipe from the device's mesh address and returns the
// reply to write to the TUN, or nil if none came back in time. Echo
// identifiers are replaced so concurrent pings from different apps cannot
// be confused.
func (p *pipeStack) ping(pkt []byte, ihl int) []byte {
	local, err := p.ensureAddr()
	if err != nil {
		return nil
	}
	var origSrc, dst [4]byte
	copy(origSrc[:], pkt[12:16])
	copy(dst[:], pkt[16:20])
	icmpReq := pkt[ihl:]
	origID := uint16(icmpReq[4])<<8 | uint16(icmpReq[5])
	seq := uint16(icmpReq[6])<<8 | uint16(icmpReq[7])
	payload := icmpReq[8:]

	// A tailnet peer heard on the mesh is pinged at its mesh address; the app is answered as
	// from the address it pinged.
	wire := dst
	if m, ok := meshAddrFor(netip.AddrFrom4(dst)); ok {
		wire = m.As4()
	}

	id := p.nextPingID()
	done := p.startPing(pingKey{dst: wire, id: id, seq: seq})
	req := buildEcho(header.ICMPv4Echo, local.As4(), wire, id, seq, payload)
	pipeTx.Add(1)
	p.out.WriteMeshPacket(req)

	timer := time.NewTimer(meshPingTimeout)
	defer timer.Stop()
	select {
	case <-done:
		return buildEchoReply(dst, origSrc, origID, seq, payload)
	case <-timer.C:
		p.mu.Lock()
		delete(p.pings, pingKey{dst: wire, id: id, seq: seq})
		p.mu.Unlock()
		return nil
	case <-p.ctx.Done():
		return nil
	}
}
