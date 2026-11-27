// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package main

import (
	"fmt"
	"net"
	"net/netip"
	"time"
)

// ifaceV4 returns the first IPv4 address of the named network interface and the subnet it is in. This is how meshtak finds
// "the mesh address" without being told: give it the mesh's interface (br-ahwlan on an OpenMANET node) and it listens there
// and lets that subnet connect, whatever addresses this particular mesh uses.
func ifaceV4(name string) (netip.Addr, netip.Prefix, error) {
	ifc, err := net.InterfaceByName(name)
	if err != nil {
		return netip.Addr{}, netip.Prefix{}, fmt.Errorf("interface %q: %w", name, err)
	}
	addrs, err := ifc.Addrs()
	if err != nil {
		return netip.Addr{}, netip.Prefix{}, fmt.Errorf("interface %q: %w", name, err)
	}
	for _, a := range addrs {
		n, ok := a.(*net.IPNet)
		if !ok {
			continue
		}
		ip, ok := netip.AddrFromSlice(n.IP)
		if !ok || !ip.Unmap().Is4() {
			continue
		}
		ip = ip.Unmap()
		ones, _ := n.Mask.Size()
		return ip, netip.PrefixFrom(ip, ones).Masked(), nil
	}
	return netip.Addr{}, netip.Prefix{}, fmt.Errorf("interface %q has no IPv4 address", name)
}

// waitIfaceV4 is ifaceV4, trying again for up to wait: at boot the mesh bridge can come up after the service starts.
func waitIfaceV4(name string, wait time.Duration) (netip.Addr, netip.Prefix, error) {
	deadline := time.Now().Add(wait)
	for {
		ip, p, err := ifaceV4(name)
		if err == nil || time.Now().After(deadline) {
			return ip, p, err
		}
		time.Sleep(2 * time.Second)
	}
}
