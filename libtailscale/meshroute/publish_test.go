// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"context"
	"io"
	"net"
	"strconv"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
)

// appTCP is an "app" on the phone: a TCP echo on the loopback, such as ATAK's 4242 listener.
func appTCP(t *testing.T) uint16 {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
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
	return uint16(ln.Addr().(*net.TCPAddr).Port)
}

// appUDP is an "app" that answers every datagram with "echo:" and the datagram.
func appUDP(t *testing.T) uint16 {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { pc.Close() })
	go func() {
		buf := make([]byte, 2048)
		for {
			n, from, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			pc.WriteTo(append([]byte("echo:"), buf[:n]...), from)
		}
	}()
	return uint16(pc.LocalAddr().(*net.UDPAddr).Port)
}

func publishForTest(t *testing.T, tcpPort, udpPort uint16) {
	t.Helper()
	tp, up := "", ""
	if tcpPort != 0 {
		tp = strconv.Itoa(int(tcpPort))
	}
	if udpPort != 0 {
		up = strconv.Itoa(int(udpPort))
	}
	SetPublishedPorts(tp, up)
	t.Cleanup(func() { SetPublishedPorts(DefaultPublishedTCP, DefaultPublishedUDP) })
}

func TestParsePorts(t *testing.T) {
	got := parsePorts(" 4242, 8080,4242 ,, 70000, x, 0, 9 ")
	if len(got) != 3 || got[0] != 4242 || got[1] != 8080 || got[2] != 9 {
		t.Fatalf("parsePorts = %v, want [4242 8080 9]", got)
	}
	if p := parsePorts(""); len(p) != 0 {
		t.Errorf("empty list gave %v", p)
	}
}

// A peer on the mesh opens a TCP connection to the phone's mesh address on a published port and gets
// the app on the loopback, which is what a direct chat to ATAK is.
func TestPublishedTCPFromMesh(t *testing.T) {
	peer := pipeForTest(t)
	port := appTCP(t)
	publishForTest(t, port, 0)

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	c, err := gonet.DialContextTCP(ctx, peer.s, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 146}), Port: port}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("a peer could not connect to the phone's published port: %v", err)
	}
	defer c.Close()

	msg := make([]byte, 50_000)
	for i := range msg {
		msg[i] = byte(i * 13)
	}
	go c.Write(msg)
	got := make([]byte, len(msg))
	c.SetReadDeadline(time.Now().Add(15 * time.Second))
	if _, err := io.ReadFull(c, got); err != nil {
		t.Fatalf("read the app's echo: %v", err)
	}
	for i := range got {
		if got[i] != msg[i] {
			t.Fatalf("echo mismatch at byte %d", i)
		}
	}
	if inboundTCP.Load() == 0 {
		t.Error("the inbound counter did not move")
	}
}

// A published port nobody listens on closes the peer's connection at once rather than hanging it.
func TestPublishedTCPAppAbsent(t *testing.T) {
	peer := pipeForTest(t)
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := uint16(l.Addr().(*net.TCPAddr).Port)
	l.Close() // nothing listens there now
	publishForTest(t, port, 0)

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	c, err := gonet.DialContextTCP(ctx, peer.s, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 146}), Port: port}, ipv4.ProtocolNumber)
	if err != nil {
		return // refused outright is as good
	}
	defer c.Close()
	c.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := c.Read(make([]byte, 1)); err == nil {
		t.Fatal("read data from a port with no app behind it")
	} else if ne, ok := err.(net.Error); ok && ne.Timeout() {
		t.Fatal("the connection hung instead of closing")
	}
}

// Datagrams reach the app and its answers go back to the sender.
func TestPublishedUDPFromMesh(t *testing.T) {
	peer := pipeForTest(t)
	port := appUDP(t)
	publishForTest(t, 0, port)

	c, err := gonet.DialUDP(peer.s, nil, &tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 146}), Port: port}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	for _, msg := range []string{"one", "two", "three"} {
		if _, err := c.Write([]byte(msg)); err != nil {
			t.Fatal(err)
		}
		c.SetReadDeadline(time.Now().Add(5 * time.Second))
		buf := make([]byte, 2048)
		n, err := c.Read(buf)
		if err != nil {
			t.Fatalf("%q: no answer from the app: %v", msg, err)
		}
		if got := string(buf[:n]); got != "echo:"+msg {
			t.Errorf("%q: got %q", msg, got)
		}
	}
	if inboundUDP.Load() == 0 {
		t.Error("the inbound counter did not move")
	}
}

// Changing the published ports on a running pipe takes effect: the old port closes, the new one opens.
func TestPublishedPortsChangeWhileAttached(t *testing.T) {
	peer := pipeForTest(t)
	p1, p2 := appTCP(t), appTCP(t)
	publishForTest(t, p1, 0)

	try := func(port uint16) bool {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		c, err := gonet.DialContextTCP(ctx, peer.s, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 41, 0, 146}), Port: port}, ipv4.ProtocolNumber)
		if err != nil {
			return false
		}
		defer c.Close()
		c.Write([]byte("x"))
		c.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, err = c.Read(make([]byte, 1))
		return err == nil
	}
	if !try(p1) {
		t.Fatal("the first published port does not answer")
	}
	if try(p2) {
		t.Fatal("a port that is not published answered")
	}
	publishForTest(t, p2, 0)
	if !try(p2) {
		t.Fatal("the newly published port does not answer")
	}
	if try(p1) {
		t.Fatal("the port that was unpublished still answers")
	}
}
