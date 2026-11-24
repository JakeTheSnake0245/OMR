// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"context"
	"errors"
	"io"
	"net/netip"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
)

func resetPeers(t *testing.T) {
	t.Helper()
	reset := func() {
		peersMu.Lock()
		peers = map[netip.Addr]*peerEntry{}
		peersMu.Unlock()
		peersNow = time.Now
	}
	reset()
	t.Cleanup(reset)
}

var (
	ipMesh1  = netip.MustParseAddr("10.41.0.1")
	tailPeer = netip.MustParseAddr("100.64.0.77")
)

// What ATAK sends is XML or protobuf; the endpoint is text in both.
const (
	saXML = `<event version="2.0" uid="ANDROID-x" type="a-f-G-U-C"><detail><contact endpoint="100.64.0.77:4242:tcp" callsign="A"/></detail></event>`
	saPB  = "\xbf\x01\xbf\x12\x34\x0a\x02ab\x22\x14" + "100.64.0.77:4242:tcp" + "\x2a\x03abc"
)

func TestAdvertisedEndpointLearned(t *testing.T) {
	pipeForTest(t)
	resetPeers(t)

	for name, payload := range map[string]string{"xml": saXML, "protobuf": saPB} {
		resetPeers(t)
		noteAdvertised(ipMesh1, []byte(payload))
		got, ok := meshAddrFor(tailPeer)
		if !ok || got != ipMesh1 {
			t.Errorf("%s: meshAddrFor(%v) = %v, %v; want %v", name, tailPeer, got, ok, ipMesh1)
		}
		if kind, ok := classifyDivert(tailPeer); !ok || kind != netMesh {
			t.Errorf("%s: a tailnet peer heard on the mesh is classified (%v, %v), want the mesh", name, kind, ok)
		}
	}
	// somebody who was not heard still goes to WireGuard
	if _, ok := classifyDivert(netip.MustParseAddr("100.64.0.78")); ok {
		t.Error("an unheard tailnet address was diverted")
	}
	// and so does MagicDNS
	if _, ok := classifyDivert(netip.MustParseAddr("100.100.100.100")); ok {
		t.Error("MagicDNS was diverted")
	}
}

func TestAdvertisedEndpointIgnored(t *testing.T) {
	pipeForTest(t)
	resetPeers(t)

	// an address that is not the tailnet's
	noteAdvertised(ipMesh1, []byte(`<contact endpoint="192.168.1.5:4242:tcp"/>`))
	// from somebody who is not on the mesh
	noteAdvertised(netip.MustParseAddr("192.168.1.9"), []byte(saXML))
	// from ourselves (the device's own mesh address is 10.41.0.146)
	noteAdvertised(netip.MustParseAddr("10.41.0.146"), []byte(saXML))
	// a server-style endpoint with no address
	noteAdvertised(ipMesh1, []byte(`<contact endpoint="*:-1:stcp"/>`))
	// garbage
	noteAdvertised(ipMesh1, []byte("\x00\x01\xff 100.64.0.77 4242 tcp"))
	if n := peerCount(); n != 0 {
		t.Errorf("%d pairings were kept, want none", n)
	}
}

func TestPeerNeedsAMeshAndAPipe(t *testing.T) {
	pipeForTest(t)
	resetPeers(t)
	noteAdvertised(ipMesh1, []byte(saXML))
	if _, ok := meshAddrFor(tailPeer); !ok {
		t.Fatal("not learned")
	}
	SetPipe(nil)
	if _, ok := meshAddrFor(tailPeer); ok {
		t.Error("a peer is reached over the mesh with no pipe attached")
	}
}

func TestPeerExpires(t *testing.T) {
	pipeForTest(t)
	resetPeers(t)
	now := time.Now()
	peersNow = func() time.Time { return now }
	noteAdvertised(ipMesh1, []byte(saXML))

	now = now.Add(peerTTL - time.Second)
	if _, ok := meshAddrFor(tailPeer); !ok {
		t.Error("expired too soon")
	}
	// heard again: the clock restarts
	noteAdvertised(ipMesh1, []byte(saXML))
	now = now.Add(peerTTL - time.Second)
	if _, ok := meshAddrFor(tailPeer); !ok {
		t.Error("hearing the peer again did not keep it")
	}
	now = now.Add(2 * time.Second)
	if _, ok := meshAddrFor(tailPeer); ok {
		t.Error("a peer not heard for longer than the limit is still used")
	}
}

func TestPeerFailureFallsBackThenRecovers(t *testing.T) {
	pipeForTest(t)
	resetPeers(t)
	now := time.Now()
	peersNow = func() time.Time { return now }
	noteAdvertised(ipMesh1, []byte(saXML))

	noteMeshDial(tailPeer, errors.New("refused"))
	if _, ok := classifyDivert(tailPeer); ok {
		t.Error("a peer whose mesh dial just failed is still sent over the mesh")
	}
	noteAdvertised(ipMesh1, []byte(saXML)) // same place: not a reason to try again yet
	if _, ok := meshAddrFor(tailPeer); ok {
		t.Error("hearing it again from the same address cancelled the penalty")
	}
	now = now.Add(peerBadFor + time.Second)
	noteAdvertised(ipMesh1, []byte(saXML))
	if _, ok := meshAddrFor(tailPeer); !ok {
		t.Error("the peer was not tried again after the penalty")
	}
	// the peer moved (a new lease): that is a new place to try at once
	noteMeshDial(tailPeer, errors.New("refused"))
	noteAdvertised(netip.MustParseAddr("10.41.0.9"), []byte(saXML))
	if got, ok := meshAddrFor(tailPeer); !ok || got != netip.MustParseAddr("10.41.0.9") {
		t.Errorf("after the peer moved: %v %v", got, ok)
	}
	// a good dial clears it
	noteMeshDial(tailPeer, errors.New("refused"))
	noteMeshDial(tailPeer, nil)
	if _, ok := meshAddrFor(tailPeer); !ok {
		t.Error("a successful dial did not clear the penalty")
	}
}

// The whole thing: a packet from the mesh announces the peer, then an app on the device dials the peer's
// tailnet address and the connection is made, from the device's mesh address, to the peer's mesh address.
func TestTailnetPeerOverMesh(t *testing.T) {
	peer := pipeForTest(t)
	resetPeers(t)
	dev, _ := newDeviceStack(t)

	// the peer (10.41.0.1) announces itself on the TAK group; the packet arrives through the pipe
	announce := buildMulticastUDP(netip.MustParseAddr("10.41.0.1"), netip.MustParseAddr("239.2.3.1"), 6969, []byte(saXML))
	PipeInput(announce)
	deadline := time.Now().Add(3 * time.Second)
	for {
		if _, ok := meshAddrFor(tailPeer); ok {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("the announcement that arrived through the pipe was not learned")
		}
		time.Sleep(10 * time.Millisecond)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	c, err := gonet.DialContextTCP(ctx, dev, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4(tailPeer.As4()), Port: 7000}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("dial the peer's tailnet address: %v", err)
	}
	defer c.Close()
	c.Write([]byte("hello over the mesh"))
	got := make([]byte, len("hello over the mesh"))
	c.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := io.ReadFull(c, got); err != nil || string(got) != "hello over the mesh" {
		t.Fatalf("echo = %q, %v", got, err)
	}
	if from, _ := peer.sources(); len(from) != 1 || from[0] != netip.MustParseAddr("10.41.0.146") {
		t.Errorf("the peer saw the connection from %v, want the device's mesh address", from)
	}

	// ping answers as the address that was pinged
	ps := activePipe()
	req := buildEcho(header.ICMPv4Echo, [4]byte{192, 0, 0, 8}, tailPeer.As4(), 0x77, 3, []byte("ping"))
	reply := ps.ping(req, header.IPv4MinimumSize)
	if reply == nil {
		t.Fatal("no ping reply over the mesh for a tailnet address")
	}
	if got := netip.AddrFrom4([4]byte(reply[12:16])); got != tailPeer {
		t.Errorf("the reply came from %v, want %v", got, tailPeer)
	}
}

// A peer that is announced but does not answer on the mesh (an old build, a closed port) is given up on
// after the first failure, so the next try goes to the tailnet.
func TestTailnetPeerOverMeshRefusedFallsBack(t *testing.T) {
	pipeForTest(t)
	resetPeers(t)
	dev, _ := newDeviceStack(t)
	noteAdvertised(ipMesh1, []byte(saXML))

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if _, err := gonet.DialContextTCP(ctx, dev, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4(tailPeer.As4()), Port: 7001}, ipv4.ProtocolNumber); err == nil {
		t.Fatal("connected to a port nothing listens on")
	}
	deadline := time.Now().Add(3 * time.Second)
	for {
		if _, ok := classifyDivert(tailPeer); !ok {
			return
		}
		if time.Now().After(deadline) {
			t.Fatal("the peer is still sent over the mesh after its dial was refused")
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// buildMulticastUDP builds an IPv4 UDP datagram from src to a group, as the mesh delivers it.
func buildMulticastUDP(src, group netip.Addr, port uint16, payload []byte) []byte {
	total := header.IPv4MinimumSize + header.UDPMinimumSize + len(payload)
	b := make([]byte, total)
	ip := header.IPv4(b)
	ip.Encode(&header.IPv4Fields{
		TotalLength: uint16(total),
		TTL:         1,
		Protocol:    uint8(header.UDPProtocolNumber),
		SrcAddr:     tcpip.AddrFrom4(src.As4()),
		DstAddr:     tcpip.AddrFrom4(group.As4()),
	})
	ip.SetChecksum(^ip.CalculateChecksum())
	u := header.UDP(b[header.IPv4MinimumSize:])
	u.Encode(&header.UDPFields{SrcPort: 4242, DstPort: port, Length: uint16(header.UDPMinimumSize + len(payload))})
	copy(b[header.IPv4MinimumSize+header.UDPMinimumSize:], payload)
	return b
}
