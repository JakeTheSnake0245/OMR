// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"context"
	"io"
	"net"
	"net/netip"
	"strconv"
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

// TestPipeMagicsockSocket: with a pipe attached, magicsock's socket is paired with one on the pipe stack
// bound to the same port, so a peer on the mesh sees traffic come from the advertised port and what it
// sends back to that port is read by magicsock (disco and WireGuard for tailnet peers on the mesh).
func TestPipeMagicsockSocket(t *testing.T) {
	peer := pipeForTest(t)
	pc, err := ListenPacket(context.Background(), "udp4", "127.0.0.1:0", &net.ListenConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	port := pc.LocalAddr().(*net.UDPAddr).Port
	dc, ok := pc.(*meshDualConn)
	if !ok {
		t.Fatalf("ListenPacket returned %T; want the dual socket", pc)
	}
	if _, ok := dc.mesh.(*pipeUDP); !ok {
		t.Fatalf("mesh half is %T; want the pipe socket", dc.mesh)
	}

	peerIP := tcpip.AddrFrom4([4]byte{10, 41, 0, 1})
	rx, err := gonet.DialUDP(peer.s, &tcpip.FullAddress{NIC: 1, Addr: peerIP, Port: 7777}, nil, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer rx.Close()

	// magicsock -> peer on the mesh
	to := netip.MustParseAddrPort("10.41.0.1:7777")
	if _, err := pc.WriteToUDPAddrPort([]byte("disco-ping"), to); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 2048)
	rx.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, from, err := rx.ReadFrom(buf)
	if err != nil {
		t.Fatalf("the peer never heard magicsock: %v", err)
	}
	if got, want := from.String(), net.JoinHostPort("10.41.0.146", strconv.Itoa(port)); got != want || string(buf[:n]) != "disco-ping" {
		t.Errorf("the peer heard %q from %s; want it from %s", buf[:n], got, want)
	}

	// peer -> magicsock, to the advertised address and port
	tx, err := gonet.DialUDP(peer.s, &tcpip.FullAddress{NIC: 1, Addr: peerIP, Port: 7778},
		&tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 146}), Port: uint16(port)}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Close()
	if _, err := tx.Write([]byte("disco-pong")); err != nil {
		t.Fatal(err)
	}
	pc.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, ap, err := pc.ReadFromUDPAddrPort(buf)
	if err != nil {
		t.Fatalf("magicsock never heard the peer: %v", err)
	}
	if string(buf[:n]) != "disco-pong" || ap != netip.MustParseAddrPort("10.41.0.1:7778") {
		t.Errorf("magicsock read %q from %v", buf[:n], ap)
	}

	// traffic that is not for the mesh still leaves by the regular socket
	other, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	if _, err := pc.WriteToUDPAddrPort([]byte("internet"), other.LocalAddr().(*net.UDPAddr).AddrPort()); err != nil {
		t.Fatal(err)
	}
	other.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, from, err := other.ReadFromUDPAddrPort(buf); err != nil || int(from.Port()) != port {
		t.Errorf("a non-mesh datagram: %v from %v, want the primary socket on port %d", err, from, port)
	}
}

// publicHost gives the peer (standing in for the mesh gateway and the world behind it) a public address
// with a TCP echo on 7000 and a UDP echo on 6969/7779.
func publicHost(t *testing.T, peer *meshPeer, addr string) {
	t.Helper()
	a := netip.MustParseAddr(addr)
	if err := peer.s.AddProtocolAddress(1, tcpip.ProtocolAddress{
		Protocol:          ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom4(a.As4()).WithPrefix(),
	}, stack.AddressProperties{}); err != nil {
		t.Fatal(err)
	}
	full := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4(a.As4()), Port: 7000}
	ln, err := gonet.ListenTCP(peer.s, full, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { io.Copy(c, c); c.Close() }()
		}
	}()
}

func setUplinkForTest(t *testing.T) {
	t.Helper()
	SetUplink(true)
	t.Cleanup(func() { SetUplink(false) })
}

// TestUplinkClassify: with the uplink on, the rest of the IPv4 world is diverted to the pipe, the mesh,
// the tailnet and what Tailscale routes itself are not, and cellular rescue still takes precedence.
func TestUplinkClassify(t *testing.T) {
	setMeshForTest(t, "10.41.0.0/16", false)
	tailnet := []netip.Prefix{netip.MustParsePrefix("100.64.0.0/10"), netip.MustParsePrefix("192.168.50.0/24")}
	tailnetRoutes.Store(&tailnet)

	if _, ok := classifyDivert(netip.MustParseAddr("8.8.8.8")); ok {
		t.Error("the world was diverted with the uplink off")
	}
	setUplinkForTest(t)
	for _, tt := range []struct {
		dst  string
		want netKind
		ok   bool
	}{
		{"8.8.8.8", netUplink, true},
		{"93.184.216.34", netUplink, true},
		{"192.168.1.1", netUplink, true}, // a LAN is not special: that is the user's choice of uplink
		{"10.41.3.4", netMesh, true},     // the mesh stays the mesh
		{"100.64.0.3", 0, false},         // the tailnet always goes to WireGuard
		{"100.100.100.100", 0, false},
		{"192.168.50.9", 0, false}, // a subnet route Tailscale owns
		{"224.0.0.251", 0, false},  // not global unicast
	} {
		kind, ok := classifyDivert(netip.MustParseAddr(tt.dst))
		if ok != tt.ok || (ok && kind != tt.want) {
			t.Errorf("classifyDivert(%s) = %v, %v; want %v, %v", tt.dst, kind, ok, tt.want, tt.ok)
		}
	}
	SetState("10.41.0.0/16", "10.41.0.2", true) // rescue on as well: cellular wins
	if kind, _ := classifyDivert(netip.MustParseAddr("8.8.8.8")); kind != netInternet {
		t.Errorf("with rescue on the world went to %v, want internet", kind)
	}
}

// TestUplinkTCPThroughThePipe: a flow to a public address reaches the gateway side from the device's mesh
// address, and without the uplink the same dial is refused (nothing is sent to the mesh by accident).
func TestUplinkTCPThroughThePipe(t *testing.T) {
	peer := pipeForTest(t)
	publicHost(t, peer, "93.184.216.34")
	dev, _ := newDeviceStack(t)
	dial := func() (*gonet.TCPConn, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
		defer cancel()
		return gonet.DialContextTCP(ctx, dev, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{93, 184, 216, 34}), Port: 7000}, ipv4.ProtocolNumber)
	}
	if c, err := dial(); err == nil {
		c.Close()
		t.Fatal("a dial to a public address worked with the uplink off")
	}

	setUplinkForTest(t)
	c, err := dial()
	if err != nil {
		t.Fatalf("dial through the uplink: %v", err)
	}
	defer c.Close()
	msg := []byte("through the mesh gateway")
	go c.Write(msg)
	got := make([]byte, len(msg))
	c.SetReadDeadline(time.Now().Add(8 * time.Second))
	if _, err := io.ReadFull(c, got); err != nil || string(got) != string(msg) {
		t.Fatalf("echo: %q, %v", got, err)
	}
}

// TestUplinkMagicsockUsesThePipe: WireGuard and disco packets for a peer on the internet leave through the
// pipe from magicsock's own port when the mesh is the uplink.
func TestUplinkMagicsockUsesThePipe(t *testing.T) {
	peer := pipeForTest(t)
	publicHost(t, peer, "93.184.216.34")
	setUplinkForTest(t)
	pc, err := ListenPacket(context.Background(), "udp4", "127.0.0.1:0", &net.ListenConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	port := pc.LocalAddr().(*net.UDPAddr).Port

	rx, err := gonet.DialUDP(peer.s, &tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{93, 184, 216, 34}), Port: 7779}, nil, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer rx.Close()
	if _, err := pc.WriteToUDPAddrPort([]byte("wg-handshake"), netip.MustParseAddrPort("93.184.216.34:7779")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 2048)
	rx.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, from, err := rx.ReadFrom(buf)
	if err != nil {
		t.Fatalf("the packet for the internet never came out of the pipe: %v", err)
	}
	if want := net.JoinHostPort("10.41.0.146", strconv.Itoa(port)); from.String() != want || string(buf[:n]) != "wg-handshake" {
		t.Errorf("heard %q from %s, want it from %s", buf[:n], from, want)
	}
}

// TestRouteKey: a change of only the device's mesh address must not look like a route change, or the
// TUN would be rebuilt (resetting every app's connections) on each DHCP lease.
func TestRouteKey(t *testing.T) {
	setMeshForTest(t, "10.41.0.0/16", false)
	a := Current().RouteKey()
	SetState("10.41.0.0/16", "10.41.0.99", false) // new lease, same routes
	if b := Current().RouteKey(); a == "" || a != b {
		t.Errorf("route key changed with the address: %q -> %q", a, b)
	}
	SetState("10.41.0.0/16,239.2.3.1/32", "10.41.0.99", false)
	if Current().RouteKey() == a {
		t.Error("route key did not change when a route was added")
	}
	SetState("10.41.0.0/16", "10.41.0.99", true)
	if Current().RouteKey() == a {
		t.Error("route key did not change when rescue came on")
	}
	SetState("10.41.0.0/16", "10.41.0.99", false)
	setUplinkForTest(t)
	if Current().RouteKey() == a {
		t.Error("route key did not change when the uplink came on")
	}
	SetState("", "", false)
	if Current().RouteKey() != "" {
		t.Error("a down mesh should have an empty key")
	}
	var nilState *State
	if nilState.RouteKey() != "" {
		t.Error("a nil state should have an empty key")
	}
}

func TestPipeInterface(t *testing.T) {
	if PipeInterface() != nil {
		t.Error("an interface without a pipe")
	}
	pipeForTest(t)
	ifc := PipeInterface()
	if ifc == nil {
		t.Fatal("no interface for the attached pipe")
	}
	addrs, _ := ifc.Addrs()
	if len(addrs) != 1 || addrs[0].(*net.IPNet).IP.String() != "10.41.0.146" || !ifc.IsUp() || ifc.IsLoopback() {
		t.Errorf("interface %+v addrs %v", ifc.Interface, addrs)
	}
	SetState("10.41.0.0/16", "", false) // lease gone
	if PipeInterface() != nil {
		t.Error("an interface without an address")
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
