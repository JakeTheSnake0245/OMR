// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"net/netip"
	"strings"
)

// PlaceholderAddr is the VPN address of last resort: the mesh is configured
// but this phone has no address on it yet and the tailnet has none either.
// 192.0.0.8 is the IANA "IPv4 dummy address" (RFC 7600).
var PlaceholderAddr = netip.MustParsePrefix("192.0.0.8/32")

// TunAddrs returns the addresses the VPN interface carries.
//
// The tailnet's own addresses win: when Tailscale is connected nothing
// changes. Without them (never logged in, an offline start in the field, an
// expired key, the tailnet switched off) the interface still has to exist for
// the mesh to reach the phone's apps, and it carries the phone's own mesh
// address. That matters for TAK: ATAK advertises its interface address in the
// situational awareness it sends, and the other phones answer that address,
// so a dummy address would leave every contact unreachable. Until the mesh has
// given the phone an address, PlaceholderAddr keeps the interface up.
//
// nil means no interface at all: no tailnet address and no mesh.
func TunAddrs(tailnet []netip.Prefix, st *State) []netip.Prefix {
	if len(tailnet) > 0 {
		return tailnet
	}
	if !st.Active() {
		return nil
	}
	if a := st.LocalAddr; a.IsValid() && a.Is4() && !a.IsUnspecified() && !a.IsLoopback() && !a.IsMulticast() {
		return []netip.Prefix{netip.PrefixFrom(a, 32)}
	}
	return []netip.Prefix{PlaceholderAddr}
}

// AddrsKey is a comparable form of an address list, to tell whether the
// interface that was built still carries the addresses TunAddrs wants now.
func AddrsKey(p []netip.Prefix) string {
	parts := make([]string, len(p))
	for i, x := range p {
		parts[i] = x.String()
	}
	return strings.Join(parts, ",")
}
