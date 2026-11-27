// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package main

import (
	"net/netip"
	"testing"
	"time"
)

func TestIfaceV4(t *testing.T) {
	// the loopback interface is called lo on Linux and lo0 on macOS and the BSDs
	var ip netip.Addr
	var p netip.Prefix
	var err error
	for _, name := range []string{"lo", "lo0"} {
		if ip, p, err = ifaceV4(name); err == nil {
			break
		}
	}
	if err != nil {
		t.Skipf("no loopback interface found: %v", err)
	}
	if !ip.IsLoopback() {
		t.Fatalf("loopback address expected, got %v", ip)
	}
	if !p.Contains(ip) || p != p.Masked() {
		t.Fatalf("subnet %v should contain %v and be masked", p, ip)
	}
}

func TestIfaceV4Missing(t *testing.T) {
	if _, _, err := ifaceV4("no-such-interface0"); err == nil {
		t.Fatal("a missing interface should be an error")
	}
	start := time.Now()
	if _, _, err := waitIfaceV4("no-such-interface0", 0); err == nil || time.Since(start) > time.Second {
		t.Fatalf("with no time to wait it should fail at once, got %v after %v", err, time.Since(start))
	}
}
