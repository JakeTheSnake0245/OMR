// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"log"
	"net/netip"
	"regexp"
	"sync"
	"time"

	"tailscale.com/net/tsaddr"
)

// Tailnet peers that are in radio range.
//
// ATAK puts the address of the interface it is bound to in the contact endpoint of its situational
// awareness ("100.64.0.25:4242:tcp"), and a VPN phone's only interface is the tailnet's. A direct chat
// to that peer is then a TCP connection to a tailnet address, which has two ways to fail on a mesh:
// it needs the internet (or a direct WireGuard path, which tailnet policy may not allow between
// phones), and neither exists when the radios are all there is.
//
// The same packet that advertises the tailnet address was sent from the peer's mesh address, so the
// pairing is right there in what arrives from the mesh. This table keeps it. A flow to a tailnet
// address that was heard on the mesh recently is carried to the peer's mesh address through the pipe
// instead of through WireGuard (classifyDivert and dialBound do the swap); the app keeps talking to
// the address it chose. If the mesh dial fails, the peer is put aside for a while and the flow goes the
// ordinary way again, so a peer that cannot be reached on the mesh costs nothing.
//
// The mesh is encrypted hop by hop (SAE), the same protection every other mesh flow has; the table
// only ever pairs addresses learned from the mesh, never from the tailnet.

const (
	// peerTTL is how long a pairing lasts without being heard again. ATAK repeats its
	// situational awareness every few seconds to a minute; the mesh drops some of the multicast.
	peerTTL = 5 * time.Minute

	// peerBadFor is how long a peer whose mesh dial failed is left to the tailnet.
	peerBadFor = 45 * time.Second

	maxPeers = 256
)

type peerEntry struct {
	mesh     netip.Addr
	seen     time.Time
	badUntil time.Time
}

var (
	peersMu sync.Mutex
	peers   = map[netip.Addr]*peerEntry{} // tailnet address -> where it was heard on the mesh

	peersNow = time.Now // tests move the clock
)

// endpointRE finds a contact endpoint ("ip:port:tcp") in a CoT message, in ATAK's XML as well as in its
// protobuf form: the endpoint is plain text in both.
var endpointRE = regexp.MustCompile(`([0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}):[0-9]{1,5}:(?:tcp|udp)`)

// noteAdvertised records the tailnet addresses a message from the mesh address src gives as its sender's
// endpoint.
func noteAdvertised(src netip.Addr, payload []byte) {
	s := cur.Load()
	if !s.Active() || !s.Contains(src) || src == s.LocalAddr || len(payload) == 0 || len(payload) > 4096 {
		return
	}
	var found []netip.Addr
	for _, m := range endpointRE.FindAllSubmatch(payload, 4) {
		ip, err := netip.ParseAddr(string(m[1]))
		if err != nil || !tsaddr.CGNATRange().Contains(ip) || ip == src {
			continue
		}
		found = append(found, ip)
	}
	if len(found) == 0 {
		return
	}
	now := peersNow()
	peersMu.Lock()
	defer peersMu.Unlock()
	for _, ip := range found {
		e := peers[ip]
		if e == nil {
			if len(peers) >= maxPeers {
				prunePeersLocked(now)
				if len(peers) >= maxPeers {
					continue
				}
			}
			e = &peerEntry{}
			peers[ip] = e
		}
		if e.mesh != src {
			if e.mesh.IsValid() || e.seen.IsZero() {
				log.Printf("mesh: tailnet peer %v is at %v on the mesh", ip, src)
			}
			e.badUntil = time.Time{} // a new place to try
		}
		e.mesh, e.seen = src, now
	}
}

func prunePeersLocked(now time.Time) {
	for k, e := range peers {
		if now.Sub(e.seen) > peerTTL {
			delete(peers, k)
		}
	}
}

// meshAddrFor returns the mesh address of the tailnet address a, if it was heard on the mesh recently,
// has not just failed, and the mesh pipe is there to carry it.
func meshAddrFor(a netip.Addr) (netip.Addr, bool) {
	if !a.Is4() || !tsaddr.CGNATRange().Contains(a) {
		return netip.Addr{}, false
	}
	s := cur.Load()
	if !s.Active() || !s.LocalAddr.IsValid() || activePipe() == nil {
		return netip.Addr{}, false
	}
	now := peersNow()
	peersMu.Lock()
	defer peersMu.Unlock()
	e := peers[a]
	if e == nil {
		return netip.Addr{}, false
	}
	if now.Sub(e.seen) > peerTTL {
		delete(peers, a)
		return netip.Addr{}, false
	}
	if now.Before(e.badUntil) || !s.Contains(e.mesh) {
		return netip.Addr{}, false
	}
	return e.mesh, true
}

// toMeshDst replaces a tailnet destination by the mesh address it was heard on, if there is one.
func toMeshDst(dst netip.AddrPort) netip.AddrPort {
	if m, ok := meshAddrFor(dst.Addr()); ok {
		return netip.AddrPortFrom(m, dst.Port())
	}
	return dst
}

// noteMeshDial tells the table how a dial to the mesh went, for destinations that were swapped.
func noteMeshDial(dst netip.Addr, err error) {
	if !tsaddr.CGNATRange().Contains(dst) {
		return
	}
	peersMu.Lock()
	defer peersMu.Unlock()
	if e := peers[dst]; e != nil {
		if err != nil {
			if !peersNow().Before(e.badUntil) {
				log.Printf("mesh: tailnet peer %v did not answer at %v on the mesh (%v); using the tailnet for a while", dst, e.mesh, err)
			}
			e.badUntil = peersNow().Add(peerBadFor)
		} else {
			e.badUntil = time.Time{}
		}
	}
}

func peerCount() int {
	peersMu.Lock()
	defer peersMu.Unlock()
	prunePeersLocked(peersNow())
	return len(peers)
}
