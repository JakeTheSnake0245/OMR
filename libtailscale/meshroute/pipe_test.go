// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"context"
	"io"
	"net/netip"
	"sync"
	"testing"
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
)

// meshPeer is a host on the far side of the pipe, such as an HD01's client
// behind the mesh: a TCP echo on 7000 and a UDP echo on 6969, and it answers
// pings like any IPv4 host.
type meshPeer struct {
	s  *stack.Stack
	ep *channel.Endpoint

	mu      sync.Mutex
	tcpFrom []netip.Addr // source addresses of accepted connections
	udpFrom []netip.Addr
}

func (p *meshPeer) WriteMeshPacket(pkt []byte) {
	pb := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), pkt...))})
	p.ep.InjectInbound(header.IPv4ProtocolNumber, pb)
	pb.DecRef()
}

func (p *meshPeer) sources() (tcpFrom, udpFrom []netip.Addr) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]netip.Addr(nil), p.tcpFrom...), append([]netip.Addr(nil), p.udpFrom...)
}

func newMeshPeer(t *testing.T, addr string) *meshPeer {
	t.Helper()
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	ep := channel.New(512, pipeMTU, "")
	if err := s.CreateNIC(1, ep); err != nil {
		t.Fatal(err)
	}
	a := netip.MustParseAddr(addr)
	s.AddProtocolAddress(1, tcpip.ProtocolAddress{
		Protocol:          ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom4(a.As4()).WithPrefix(),
	}, stack.AddressProperties{})
	s.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}})
	p := &meshPeer{s: s, ep: ep}
	s.JoinGroup(ipv4.ProtocolNumber, 1, tcpip.AddrFrom4([4]byte{239, 2, 3, 1}))

	full := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4(a.As4())}
	tcpFull, udpFull := full, full
	tcpFull.Port, udpFull.Port = 7000, 6969
	ln, err := gonet.ListenTCP(s, tcpFull, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			if ap, ok := c.RemoteAddr().(interface{ String() string }); ok {
				if h, err := netip.ParseAddrPort(ap.String()); err == nil {
					p.mu.Lock()
					p.tcpFrom = append(p.tcpFrom, h.Addr())
					p.mu.Unlock()
				}
			}
			go func() { io.Copy(c, c); c.Close() }()
		}
	}()
	pc, err := gonet.DialUDP(s, &udpFull, nil, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		buf := make([]byte, 2048)
		for {
			n, from, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			if h, err := netip.ParseAddrPort(from.String()); err == nil {
				p.mu.Lock()
				p.udpFrom = append(p.udpFrom, h.Addr())
				p.mu.Unlock()
			}
			pc.WriteTo(append([]byte("echo:"), buf[:n]...), from)
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	// What the peer sends goes back across the pipe.
	go func() {
		for {
			pb := ep.ReadContext(ctx)
			if pb == nil {
				return
			}
			view := pb.ToView()
			pkt := append([]byte(nil), view.AsSlice()...)
			view.Release()
			pb.DecRef()
			PipeInput(pkt)
		}
	}()
	t.Cleanup(func() {
		cancel()
		ln.Close()
		pc.Close()
		s.Close()
	})
	return p
}

// pipeForTest gives the mesh the device address 10.41.0.146, with peer at
// 10.41.0.1 on the far side of a pipe.
func pipeForTest(t *testing.T) *meshPeer {
	t.Helper()
	setMeshForTest(t, "10.41.0.0/16", false)
	SetState("10.41.0.0/16", "10.41.0.146", false)
	peer := newMeshPeer(t, "10.41.0.1")
	SetPipe(peer)
	t.Cleanup(func() { SetPipe(nil) })
	return peer
}

func TestPipeTCP(t *testing.T) {
	peer := pipeForTest(t)
	dev, _ := newDeviceStack(t)

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	c, err := gonet.DialContextTCP(ctx, dev, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 1}), Port: 7000}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("dial across the pipe: %v", err)
	}
	defer c.Close()
	msg := make([]byte, 200_000)
	for i := range msg {
		msg[i] = byte(i * 7)
	}
	go c.Write(msg)
	got := make([]byte, len(msg))
	c.SetReadDeadline(time.Now().Add(20 * time.Second))
	if _, err := io.ReadFull(c, got); err != nil {
		t.Fatalf("read echo: %v", err)
	}
	for i := range got {
		if got[i] != msg[i] {
			t.Fatalf("echo mismatch at byte %d", i)
		}
	}
	tcpFrom, _ := peer.sources()
	if len(tcpFrom) != 1 || tcpFrom[0] != netip.MustParseAddr("10.41.0.146") {
		t.Errorf("the peer saw the connection from %v, want the device's mesh address 10.41.0.146", tcpFrom)
	}
	if pipeTx.Load() == 0 || pipeRx.Load() == 0 {
		t.Errorf("pipe counters tx=%d rx=%d", pipeTx.Load(), pipeRx.Load())
	}
}

func TestPipeTCPRefused(t *testing.T) {
	pipeForTest(t)
	dev, _ := newDeviceStack(t)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	start := time.Now()
	_, err := gonet.DialContextTCP(ctx, dev, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 1}), Port: 7001}, ipv4.ProtocolNumber)
	if err == nil {
		t.Fatal("dial succeeded; want connection refused")
	}
	if time.Since(start) > 5*time.Second {
		t.Errorf("refusal took %v; the peer's reset should come back at once", time.Since(start))
	}
}

func TestPipeUDP(t *testing.T) {
	peer := pipeForTest(t)
	dev, _ := newDeviceStack(t)
	c, err := gonet.DialUDP(dev, nil, &tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 1}), Port: 6969}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	for i, msg := range []string{"one", "two", "three"} {
		if _, err := c.Write([]byte(msg)); err != nil {
			t.Fatal(err)
		}
		c.SetReadDeadline(time.Now().Add(5 * time.Second))
		buf := make([]byte, 2048)
		n, err := c.Read(buf)
		if err != nil {
			t.Fatalf("datagram %d: %v", i, err)
		}
		if got := string(buf[:n]); got != "echo:"+msg {
			t.Errorf("datagram %d = %q", i, got)
		}
	}
	_, udpFrom := peer.sources()
	for _, a := range udpFrom {
		if a != netip.MustParseAddr("10.41.0.146") {
			t.Errorf("peer saw UDP from %v, want 10.41.0.146", a)
		}
	}
}

func TestPipePing(t *testing.T) {
	pipeForTest(t)
	ps := activePipe()
	app := [4]byte{192, 0, 0, 8} // the app's own address on the TUN
	peerIP := [4]byte{10, 41, 0, 1}
	req := buildEcho(header.ICMPv4Echo, app, peerIP, 0x4242, 9, []byte("mesh ping"))
	reply := ps.ping(req, header.IPv4MinimumSize)
	if reply == nil {
		t.Fatal("no echo reply across the pipe")
	}
	ip := header.IPv4(reply)
	if !ip.IsValid(len(reply)) || ip.SourceAddress() != tcpip.AddrFrom4(peerIP) || ip.DestinationAddress() != tcpip.AddrFrom4(app) {
		t.Errorf("reply from %v to %v", ip.SourceAddress(), ip.DestinationAddress())
	}
	icmp := header.ICMPv4(ip.Payload())
	if icmp.Type() != header.ICMPv4EchoReply || icmp.Ident() != 0x4242 || icmp.Sequence() != 9 || string(icmp.Payload()) != "mesh ping" {
		t.Errorf("reply type=%v id=%#x seq=%d payload=%q; want the app's own id and payload back", icmp.Type(), icmp.Ident(), icmp.Sequence(), icmp.Payload())
	}

	// Nobody home: no reply, and the pending entry does not linger.
	gone := buildEcho(header.ICMPv4Echo, app, [4]byte{10, 41, 0, 99}, 1, 1, nil)
	start := time.Now()
	if r := ps.ping(gone, header.IPv4MinimumSize); r != nil {
		t.Error("got a reply from a host that does not exist")
	}
	if d := time.Since(start); d < meshPingTimeout-200*time.Millisecond {
		t.Errorf("gave up after %v", d)
	}
	ps.mu.Lock()
	n := len(ps.pings)
	ps.mu.Unlock()
	if n != 0 {
		t.Errorf("%d pings still pending", n)
	}
}

func TestPipeFollowsAddressChange(t *testing.T) {
	peer := pipeForTest(t)
	dev, _ := newDeviceStack(t)
	dial := func() {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		c, err := gonet.DialContextTCP(ctx, dev, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 1}), Port: 7000}, ipv4.ProtocolNumber)
		if err != nil {
			t.Fatalf("dial: %v", err)
		}
		c.Write([]byte("x"))
		c.SetReadDeadline(time.Now().Add(5 * time.Second))
		b := make([]byte, 1)
		if _, err := io.ReadFull(c, b); err != nil {
			t.Fatalf("echo: %v", err)
		}
		c.Close()
	}
	dial()
	SetState("10.41.0.0/16", "10.41.0.150", false) // the DHCP lease changed
	dial()
	from, _ := peer.sources()
	if len(from) != 2 || from[0] != netip.MustParseAddr("10.41.0.146") || from[1] != netip.MustParseAddr("10.41.0.150") {
		t.Errorf("peer saw sources %v, want .146 then .150", from)
	}
}

// TestPipeMulticast: TAK's situational awareness group crosses the pipe both ways. What the apps send to
// the group (routed to the mesh as a /32) leaves from the device's mesh address; what the mesh sends to
// it is written to the device, and only for groups the apps asked for. gVisor's forwarder is never offered
// group traffic, which is why this does not go through the flow relay.
func TestPipeMulticast(t *testing.T) {
	peer := pipeForTest(t)
	SetState("10.41.0.0/16,239.2.3.1/32", "10.41.0.146", false)
	dev, _ := newDeviceStack(t)
	group := tcpip.AddrFrom4([4]byte{239, 2, 3, 1})

	// the peer listens on the group
	heard := make(chan string, 4)
	rx, err := gonet.DialUDP(peer.s, &tcpip.FullAddress{NIC: 1, Addr: group, Port: 6969}, nil, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer rx.Close()
	go func() {
		buf := make([]byte, 2048)
		for {
			n, from, err := rx.ReadFrom(buf)
			if err != nil {
				return
			}
			heard <- from.String() + " " + string(buf[:n])
		}
	}()

	// apps -> mesh
	tx, err := gonet.DialUDP(dev, nil, &tcpip.FullAddress{NIC: 1, Addr: group, Port: 6969}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Close()
	if _, err := tx.Write([]byte("sa-from-phone")); err != nil {
		t.Fatal(err)
	}
	select {
	case got := <-heard:
		if got[:len("10.41.0.146:")] != "10.41.0.146:" || got[len(got)-len("sa-from-phone"):] != "sa-from-phone" {
			t.Errorf("the peer heard %q; want the datagram from the device's mesh address", got)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the group datagram never reached the mesh")
	}

	// mesh -> device
	toDevice := make(chan []byte, 4)
	w := func(pkt []byte) { toDevice <- append([]byte(nil), pkt...) }
	deviceWriter.Store(&w)
	t.Cleanup(func() { deviceWriter.Store(nil) })

	send := func(group [4]byte, text string) {
		c, err := gonet.DialUDP(peer.s, &tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 1})},
			&tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4(group), Port: 6969}, ipv4.ProtocolNumber)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		c.Write([]byte(text))
	}
	send([4]byte{239, 9, 9, 9}, "nobody asked for this group") // not routed: must not reach the apps
	send([4]byte{239, 2, 3, 1}, "sa-from-mesh")
	select {
	case pkt := <-toDevice:
		ip := header.IPv4(pkt)
		if !ip.IsValid(len(pkt)) || ip.DestinationAddress() != group || ip.SourceAddress() != tcpip.AddrFrom4([4]byte{10, 41, 0, 1}) {
			t.Errorf("device got a packet from %v to %v", ip.SourceAddress(), ip.DestinationAddress())
		}
		if got := string(ip.Payload()[header.UDPMinimumSize:]); got != "sa-from-mesh" {
			t.Errorf("device got %q; the unrequested group's datagram may have come first", got)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the group datagram never reached the device")
	}
	select {
	case pkt := <-toDevice:
		t.Errorf("a second packet reached the device: % x", pkt[:20])
	case <-time.After(300 * time.Millisecond):
	}
}

func TestPipeWithoutAddressRefuses(t *testing.T) {
	pipeForTest(t)
	SetState("10.41.0.0/16", "", false) // no lease yet
	ps := activePipe()
	if _, err := ps.dial(context.Background(), "tcp4", netip.MustParseAddrPort("10.41.0.1:7000")); err != errPipeNoAddress {
		t.Errorf("dial without an address: %v", err)
	}
	if r := ps.ping(buildEcho(header.ICMPv4Echo, [4]byte{192, 0, 0, 8}, [4]byte{10, 41, 0, 1}, 1, 1, nil), header.IPv4MinimumSize); r != nil {
		t.Error("ping answered without an address")
	}
}

func TestPipeDetachFallsBackToSockets(t *testing.T) {
	pipeForTest(t)
	SetPipe(nil)
	if activePipe() != nil {
		t.Fatal("pipe still active after detach")
	}
	PipeInput([]byte{0x45}) // a stray packet after detach is ignored, not a crash
}
