// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"io"
	"log"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
)

// Inbound publishing.
//
// Everything the forwarder does starts on the device: an app dials a mesh address and the flow is
// re-dialled across the pipe. A peer that dials *this* phone is the other direction, and without
// something listening on the mesh address nobody answers: the pipe's host stack holds only
// magicsock's port. TAK is built on exactly that: a direct chat is a TCP connection to the peer's
// advertised endpoint (ATAK listens on 4242), and so is a shared file (8080/8443). Positions arrive
// by multicast, which is why they worked while chat did not.
//
// So the pipe stack listens on the ports of the apps that serve peers and relays each connection
// (or datagram) to the same port on the phone's loopback, where the app listens on every address.
// Loopback is never routed into the VPN, so the relay needs no TUN address and no socket binding.

// DefaultPublishedTCP and DefaultPublishedUDP are the ports published when the app does not say
// otherwise. They are what ATAK-CIV itself listens on (read from /proc/net on both test phones): its
// direct CoT input on 4242 and the stream input on 8087 (TCP and UDP), its local web server for file
// sharing on 8443, and 4243/udp, the QUIC endpoint newer builds advertise next to the TCP one.
const (
	DefaultPublishedTCP = "4242,8087,8443"
	DefaultPublishedUDP = "4242,4243,8087"
)

const (
	publishDialTimeout = 3 * time.Second
	publishUDPIdle     = 60 * time.Second
	publishUDPSessions = 64
)

var (
	publishedMu  sync.Mutex
	publishedTCP = parsePorts(DefaultPublishedTCP)
	publishedUDP = parsePorts(DefaultPublishedUDP)

	inboundTCP atomic.Int64
	inboundUDP atomic.Int64
	inboundErr atomic.Int64
	lastInErr  atomic.Pointer[string]
)

// parsePorts reads a comma-separated list of ports, skipping anything that is not one and repeats.
func parsePorts(csv string) []uint16 {
	var out []uint16
	seen := map[uint16]bool{}
	for _, f := range strings.Split(csv, ",") {
		n, err := strconv.ParseUint(strings.TrimSpace(f), 10, 16)
		if err != nil || n == 0 || seen[uint16(n)] {
			continue
		}
		seen[uint16(n)] = true
		out = append(out, uint16(n))
	}
	return out
}

// SetPublishedPorts chooses the TCP and UDP ports that peers on the mesh may reach on this phone
// (comma-separated lists; an empty list publishes nothing). A pipe that is already attached is
// restarted with them.
func SetPublishedPorts(tcpPorts, udpPorts string) {
	publishedMu.Lock()
	publishedTCP, publishedUDP = parsePorts(tcpPorts), parsePorts(udpPorts)
	publishedMu.Unlock()
	if ps := activePipe(); ps != nil {
		ps.restartPublishing()
	}
}

func noteInboundError(err error) {
	if inboundErr.Add(1) <= 5 { // the first few only: a peer retrying every second would fill the log
		log.Printf("mesh: inbound connection to an app failed: %v", err)
	}
	s := err.Error()
	lastInErr.Store(&s)
}

var loggedInbound sync.Map // port -> true once the first connection to it has been logged

func noteInbound(proto string, port uint16) {
	if _, seen := loggedInbound.LoadOrStore(proto+strconv.Itoa(int(port)), true); !seen {
		log.Printf("mesh: a peer reached %s port %d on this phone through the mesh", proto, port)
	}
}

// publisher holds the listeners of one pipe stack.
type publisher struct {
	mu      sync.Mutex
	closers []io.Closer
	closed  bool
}

var testLoopback atomic.Pointer[string] // tests: where the "app" listens

func loopbackHost() string {
	if s := testLoopback.Load(); s != nil {
		return *s
	}
	return "127.0.0.1"
}

func (p *pipeStack) startPublishing() {
	publishedMu.Lock()
	tcpPorts := append([]uint16(nil), publishedTCP...)
	udpPorts := append([]uint16(nil), publishedUDP...)
	publishedMu.Unlock()

	p.pub.mu.Lock()
	defer p.pub.mu.Unlock()
	if p.pub.closed {
		return
	}
	for _, port := range tcpPorts {
		ln, err := gonet.ListenTCP(p.ipstack, tcpip.FullAddress{NIC: pipeNICID, Port: port}, ipv4.ProtocolNumber)
		if err != nil {
			noteInboundError(err)
			continue
		}
		p.pub.closers = append(p.pub.closers, ln)
		go p.acceptPublished(ln, port)
	}
	for _, port := range udpPorts {
		uc, err := gonet.DialUDP(p.ipstack, &tcpip.FullAddress{NIC: pipeNICID, Port: port}, nil, ipv4.ProtocolNumber)
		if err != nil {
			noteInboundError(err)
			continue
		}
		p.pub.closers = append(p.pub.closers, uc)
		go p.relayPublishedUDP(uc, port)
	}
}

func (p *pipeStack) stopPublishing(final bool) {
	p.pub.mu.Lock()
	cl := p.pub.closers
	p.pub.closers = nil
	if final {
		p.pub.closed = true
	}
	p.pub.mu.Unlock()
	for _, c := range cl {
		c.Close()
	}
}

func (p *pipeStack) restartPublishing() {
	p.stopPublishing(false)
	p.startPublishing()
}

func (p *pipeStack) acceptPublished(ln *gonet.TCPListener, port uint16) {
	for {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		go servePublishedTCP(c, port)
	}
}

// servePublishedTCP relays one inbound connection to the app on the loopback. A refused dial
// closes the peer's connection at once, as if nothing listened there.
func servePublishedTCP(c net.Conn, port uint16) {
	d := net.Dialer{Timeout: publishDialTimeout}
	app, err := d.Dial("tcp4", net.JoinHostPort(loopbackHost(), strconv.Itoa(int(port))))
	if err != nil {
		noteInboundError(err)
		c.Close()
		return
	}
	inboundTCP.Add(1)
	noteInbound("TCP", port)
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		io.Copy(app, c)
		if cw, ok := app.(interface{ CloseWrite() error }); ok {
			cw.CloseWrite()
		}
	}()
	io.Copy(c, app)
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		cw.CloseWrite()
	}
	wg.Wait()
	c.Close()
	app.Close()
}

// relayPublishedUDP hands every datagram a peer sends to port to the app on the loopback, keeping a
// socket per peer so that whatever the app answers goes back to that peer.
func (p *pipeStack) relayPublishedUDP(uc *gonet.UDPConn, port uint16) {
	type session struct {
		conn *net.UDPConn
		last atomic.Int64
	}
	var (
		mu       sync.Mutex
		sessions = map[netip.AddrPort]*session{}
	)
	target := &net.UDPAddr{IP: net.ParseIP(loopbackHost()), Port: int(port)}
	defer func() {
		mu.Lock()
		for _, s := range sessions {
			s.conn.Close()
		}
		mu.Unlock()
	}()

	buf := make([]byte, 65535)
	for {
		n, from, err := uc.ReadFrom(buf)
		if err != nil {
			return
		}
		ua, ok := from.(*net.UDPAddr)
		if !ok {
			continue
		}
		ip4 := ua.IP.To4()
		if ip4 == nil { // the pipe stack is IPv4 only; never let an odd address panic a goroutine in the app
			continue
		}
		peer := netip.AddrPortFrom(netip.AddrFrom4([4]byte(ip4)), uint16(ua.Port))

		mu.Lock()
		s := sessions[peer]
		if s == nil {
			if len(sessions) >= publishUDPSessions {
				for k, old := range sessions { // drop the idlest
					if time.Since(time.Unix(0, old.last.Load())) > publishUDPIdle/2 {
						old.conn.Close()
						delete(sessions, k)
					}
				}
			}
			if len(sessions) >= publishUDPSessions {
				mu.Unlock()
				continue
			}
			c, err := net.DialUDP("udp4", nil, target)
			if err != nil {
				mu.Unlock()
				noteInboundError(err)
				continue
			}
			s = &session{conn: c}
			s.last.Store(time.Now().UnixNano())
			sessions[peer] = s
			go func(peer netip.AddrPort, s *session) {
				rb := make([]byte, 65535)
				for {
					s.conn.SetReadDeadline(time.Now().Add(publishUDPIdle))
					m, err := s.conn.Read(rb)
					if err != nil {
						if ne, ok := err.(net.Error); ok && ne.Timeout() && time.Since(time.Unix(0, s.last.Load())) < publishUDPIdle {
							continue
						}
						mu.Lock()
						if sessions[peer] == s {
							delete(sessions, peer)
						}
						mu.Unlock()
						s.conn.Close()
						return
					}
					uc.WriteTo(rb[:m], &net.UDPAddr{IP: peer.Addr().AsSlice(), Port: int(peer.Port())})
				}
			}(peer, s)
		}
		s.last.Store(time.Now().UnixNano())
		mu.Unlock()
		if _, err := s.conn.Write(buf[:n]); err != nil {
			noteInboundError(err)
		} else {
			inboundUDP.Add(1)
			noteInbound("UDP", port)
		}
	}
}
