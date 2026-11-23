// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

// OpenRoute mesh routing glue; see package meshroute.

package libtailscale

import (
	"context"
	"log"
	"sync/atomic"
	"time"

	"github.com/tailscale/tailscale-android/libtailscale/meshroute"
	"tailscale.com/ipn/ipnlocal"
	"tailscale.com/wgengine/magicsock"
)

func init() {
	magicsock.ListenPacketHook = meshroute.ListenPacket
	// Keep the last tailnet map on disk so the VPN (and mesh routing) can come
	// up from it when the control server can't be reached, e.g. radio only.
	// It is encrypted (see netmapCacheHook) and only used for
	// offlineMapMaxAge after the server last sent an update, so a device
	// removed on the server is dropped within that time even by phones that
	// restart offline.
	ipnlocal.ForceCacheNetworkMaps = true
	ipnlocal.CachedNetworkMapMaxAge = offlineMapMaxAge
}

// offlineMapMaxAge is how long the cached tailnet map stays usable after the
// control server last confirmed it.
const offlineMapMaxAge = 72 * time.Hour

// offlineMapBackend is the running backend, for ClearOfflineMap.
var offlineMapBackend atomic.Pointer[ipnlocal.LocalBackend]

// SetOfflineMapEnabled turns the cached tailnet map on or off. Turning it off
// also deletes the cached map. Call it before Start so a cached map is never
// loaded while turned off.
func SetOfflineMapEnabled(on bool) {
	ipnlocal.NetworkMapCacheOff.Store(!on)
	if !on {
		ClearOfflineMap()
	}
}

// ClearOfflineMap deletes the cached tailnet map. While the offline map is on,
// it is saved again the next time the control server sends one.
func ClearOfflineMap() {
	if b := offlineMapBackend.Load(); b != nil {
		if err := b.ClearNetmapCache(context.Background()); err != nil {
			log.Printf("clearing offline map: %v", err)
		}
	}
}

// onMeshStateChanged is notified when SetMeshState changes the mesh state,
// so the backend can rebuild the TUN.
var onMeshStateChanged = make(chan struct{}, 1)

// SetMeshState is called by the Android app whenever the mesh link or the
// mesh settings change. prefixes is a comma-separated list of IPv4 CIDRs to
// route to the mesh (empty when the link is down), localAddr is the device's
// IPv4 address on the mesh link (may be empty), and rescue reports whether
// internet traffic should be carried over the internet network because the
// mesh link has become Android's default network.
func SetMeshState(prefixes, localAddr string, rescue bool) {
	if !meshroute.SetState(prefixes, localAddr, rescue) {
		return
	}
	select {
	case onMeshStateChanged <- struct{}{}:
	default:
	}
}

// MeshPipe is a mesh link the app drives itself, such as the LongWave USB
// dongle, which has no Android network. See meshroute.Pipe.
type MeshPipe interface {
	// WriteMeshPacket sends one IPv4 packet toward the mesh.
	WriteMeshPacket(pkt []byte)
}

// SetMeshPipe attaches a pipe mesh link, or detaches it when p is null. While
// one is attached, flows for the mesh subnets leave through it instead of
// through sockets bound to an Android network. The device's mesh address is
// the localAddr given to SetMeshState.
func SetMeshPipe(p MeshPipe) {
	if p == nil {
		meshroute.SetPipe(nil)
	} else {
		meshroute.SetPipe(p)
	}
	// Let the backend reopen magicsock's sockets: the pipe stack they were
	// bound on is gone.
	select {
	case onMeshStateChanged <- struct{}{}:
	default:
	}
}

// SetMeshUplink says whether the mesh gateway is the phone's way out. When it
// is, traffic for the rest of the IPv4 world (the tailnet's own control, relay
// and WireGuard traffic included) leaves through the mesh pipe instead of an
// Android network. It only takes effect while a pipe is attached and the mesh
// has an address.
func SetMeshUplink(on bool) {
	if !meshroute.SetUplink(on) {
		return
	}
	select {
	case onMeshStateChanged <- struct{}{}:
	default:
	}
}

// MeshPipeInput hands the stack an IPv4 packet that arrived from the pipe.
func MeshPipeInput(pkt []byte) {
	meshroute.PipeInput(pkt)
}

// MeshStatsJSON returns mesh packet counters for the app's status display.
func MeshStatsJSON() string {
	return meshroute.StatsJSON()
}
