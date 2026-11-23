// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"net/netip"
	"testing"
)

func meshState(local string) *State {
	s := &State{Prefixes: []netip.Prefix{netip.MustParsePrefix("10.41.0.0/16")}}
	if local != "" {
		s.LocalAddr = netip.MustParseAddr(local)
	}
	return s
}

func TestTunAddrs(t *testing.T) {
	tailnet := []netip.Prefix{netip.MustParsePrefix("100.64.0.23/32")}
	cases := []struct {
		name    string
		tailnet []netip.Prefix
		st      *State
		want    string
	}{
		{"tailnet connected: its address, untouched", tailnet, meshState("10.41.0.151"), "100.64.0.23/32"},
		{"tailnet connected and no mesh", tailnet, nil, "100.64.0.23/32"},
		{"no tailnet, mesh joined: the phone's mesh address", nil, meshState("10.41.0.162"), "10.41.0.162/32"},
		{"no tailnet, mesh configured but no address yet: placeholder", nil, meshState(""), "192.0.0.8/32"},
		{"no tailnet and no mesh: no interface", nil, nil, ""},
		{"no tailnet, mesh with no routes: no interface", nil, &State{LocalAddr: netip.MustParseAddr("10.41.0.9")}, ""},
		{"an unusable mesh address falls back to the placeholder", nil, meshState("0.0.0.0"), "192.0.0.8/32"},
		{"a multicast mesh address falls back to the placeholder", nil, meshState("239.2.3.1"), "192.0.0.8/32"},
	}
	for _, c := range cases {
		if got := AddrsKey(TunAddrs(c.tailnet, c.st)); got != c.want {
			t.Errorf("%s: got %q, want %q", c.name, got, c.want)
		}
	}
}

func TestAddrsKeyChangesWithTheAddress(t *testing.T) {
	a := AddrsKey(TunAddrs(nil, meshState("10.41.0.162")))
	b := AddrsKey(TunAddrs(nil, meshState("10.41.0.163")))
	c := AddrsKey(TunAddrs(nil, meshState("10.41.0.162")))
	if a == b {
		t.Fatalf("a new DHCP address must change the key: %q == %q", a, b)
	}
	if a != c {
		t.Fatalf("the same address must give the same key: %q != %q", a, c)
	}
}
