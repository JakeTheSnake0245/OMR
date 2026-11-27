// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

// Command meshtak is a small TAK relay for a mesh that has no internet and no real TAK server: ATAK
// connects to it with a plain "tcp" server connection (host:port:tcp), and what one device sends
// (positions, markers, chat) reaches the others, with direct chat routed by callsign and the latest
// state replayed to anyone who connects later.
//
// It has no dependencies and no state on disk, so it runs on the mesh base station next to
// openmanetd (on a port of its own), on a Raspberry Pi, on a laptop plugged into the mesh.
//
//	meshtak -listen 10.41.0.1:8088 -allow 10.41.0.0/16
//
// then in ATAK: Settings > Network Preferences > Network Connections > Manage Server Connections > add
// "10.41.0.1", port 8088, protocol tcp.
package main

import (
	"flag"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

func main() {
	listen := flag.String("listen", ":8088", "address and port to listen on (give the mesh address on a router that also faces the internet)")
	allow := flag.String("allow", "10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10,127.0.0.0/8", "comma-separated networks clients may connect from; empty allows any")
	iface := flag.String("iface", "", "the mesh's network interface (br-ahwlan on an OpenMANET node): listen on its address and, unless -allow is given, let only its subnet connect")
	port := flag.Int("port", 8088, "port to listen on with -iface")
	statsEvery := flag.Duration("stats", 10*time.Minute, "how often to log a summary (0 turns it off)")
	quiet := flag.Bool("q", false, "log only problems and the summary, not each connection")
	flag.Parse()

	given := map[string]bool{}
	flag.Visit(func(f *flag.Flag) { given[f.Name] = true })
	if *iface != "" {
		ip, subnet, err := waitIfaceV4(*iface, 2*time.Minute)
		if err != nil {
			fmt.Fprintf(os.Stderr, "meshtak: %v\n", err)
			os.Exit(1)
		}
		if !given["listen"] {
			*listen = netip.AddrPortFrom(ip, uint16(*port)).String()
		}
		if !given["allow"] {
			*allow = subnet.String() + ",127.0.0.0/8"
		}
	}

	var prefixes []netip.Prefix
	for _, s := range strings.Split(*allow, ",") {
		s = strings.TrimSpace(s)
		if s == "" {
			continue
		}
		p, err := netip.ParsePrefix(s)
		if err != nil {
			fmt.Fprintf(os.Stderr, "meshtak: bad -allow entry %q: %v\n", s, err)
			os.Exit(2)
		}
		prefixes = append(prefixes, p)
	}

	logf := log.Printf
	if *quiet {
		logf = func(format string, args ...any) {
			if strings.HasPrefix(format, "refused") || strings.HasPrefix(format, "dropping") || strings.HasPrefix(format, "cutting") {
				log.Printf(format, args...)
			}
		}
	}
	h := newHub(prefixes, logf)

	l, err := net.Listen("tcp", *listen)
	if err != nil {
		fmt.Fprintf(os.Stderr, "meshtak: %v\n", err)
		os.Exit(1)
	}
	log.Printf("meshtak listening on %s (allowed: %v)", l.Addr(), prefixes)

	if *statsEvery > 0 {
		go func() {
			for range time.Tick(*statsEvery) {
				c, in, out, dropped, cached := h.stats()
				log.Printf("%d connected, %d events in, %d out, %d dropped, %d current", c, in, out, dropped, cached)
			}
		}()
	}

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		<-sig
		log.Printf("meshtak stopping")
		l.Close()
	}()
	if err := h.serve(l); err != nil && !strings.Contains(err.Error(), "closed") {
		log.Fatalf("meshtak: %v", err)
	}
}
