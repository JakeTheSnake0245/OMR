// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"log"
	"net/netip"
	"sync"
	"sync/atomic"

	"github.com/tailscale/wireguard-go/tun"
	"tailscale.com/net/tsaddr"
)

// classifyDivert reports whether a packet to dst should bypass WireGuard
// and be forwarded by the mesh stack, and over which network.
func classifyDivert(dst netip.Addr) (netKind, bool) {
	s := cur.Load()
	if !s.Active() || !dst.Is4() {
		return 0, false
	}
	// Tailnet addresses (including MagicDNS at 100.100.100.100) go through
	// WireGuard, whatever the mesh link claims, except a peer that was heard on
	// the mesh a moment ago: that one is reached over the mesh (see peers.go).
	if tsaddr.CGNATRange().Contains(dst) {
		if _, ok := meshAddrFor(dst); ok {
			return netMesh, true
		}
		return 0, false
	}
	if s.Contains(dst) {
		return netMesh, true
	}
	if !s.Rescue && !uplink.Load() {
		return 0, false
	}
	if !dst.IsGlobalUnicast() {
		return 0, false
	}
	if coveredByTailnetRoutes(dst) {
		return 0, false
	}
	if s.Rescue {
		return netInternet, true
	}
	// The mesh gateway is the phone's way out (see SetUplink).
	return netUplink, true
}

// coveredByTailnetRoutes reports whether Tailscale itself routes dst (a subnet
// router, an exit node): such traffic always goes to WireGuard.
func coveredByTailnetRoutes(dst netip.Addr) bool {
	if rp := tailnetRoutes.Load(); rp != nil {
		for _, p := range *rp {
			if p.Contains(dst) {
				return true
			}
		}
	}
	return false
}

// divertPacket reports whether the IPv4 packet pkt should be diverted to
// the mesh stack, and over which network.
func divertPacket(pkt []byte) (netKind, bool) {
	if len(pkt) < 20 || pkt[0]>>4 != 4 {
		return 0, false
	}
	return classifyDivert(netip.AddrFrom4([4]byte(pkt[16:20])))
}

// TUN wraps the tun.Device given to the WireGuard engine. Packets that
// leave the device for the mesh (or, during rescue, the internet) are
// handed to the mesh stack instead of being returned to the engine; the
// stack writes its replies straight to the wrapped device.
type TUN struct {
	tun.Device

	stackOnce sync.Once
	stack     *meshStack
}

// deviceWriter writes an IPv4 packet to the VPN's TUN device, for traffic that
// arrives from the mesh without a flow of ours to belong to (multicast groups,
// see pipeStack.deliver).
var deviceWriter atomic.Pointer[func([]byte)]

// NewTUN returns a TUN wrapping d.
func NewTUN(d tun.Device) *TUN {
	t := &TUN{Device: d}
	w := t.writeDevice
	deviceWriter.Store(&w)
	return t
}

func (t *TUN) writeDevice(pkt []byte) {
	packetsFromStack.Add(1)
	t.Device.Write([][]byte{pkt}, 0)
}

func (t *TUN) meshStack() *meshStack {
	t.stackOnce.Do(func() {
		s, err := newMeshStack(t.writeDevice)
		if err != nil {
			log.Printf("mesh: creating stack: %v", err)
			return
		}
		t.stack = s
	})
	return t.stack
}

func (t *TUN) Read(slab []byte, packets []tun.ReadPacket) (int, error) {
	for {
		n, err := t.Device.Read(slab, packets)
		if n == 0 || !cur.Load().Active() {
			return n, err
		}
		kept := 0
		for i := range n {
			rp := packets[i]
			pkt := slab[rp.Offset : rp.Offset+rp.Size]
			if kind, ok := divertPacket(pkt); ok {
				if s := t.meshStack(); s != nil {
					if kind == netMesh || kind == netUplink {
						packetsToMesh.Add(1)
					} else {
						packetsToInternet.Add(1)
					}
					s.inject(pkt, kind)
				}
				continue
			}
			packets[kept] = rp
			kept++
		}
		if kept > 0 || err != nil {
			return kept, err
		}
	}
}
