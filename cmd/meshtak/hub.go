// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package main

import (
	"bytes"
	"encoding/xml"
	"fmt"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"
)

// A hub is the whole server: it keeps the TAK clients that are connected, passes what one sends to the
// others (a direct chat only to the client it is for), remembers the latest state of everything that is
// still current so a client that connects later sees it at once, and answers the pings ATAK sends to know
// the server is there.
//
// It is a relay and nothing else: no accounts, no certificates, no storage. It is meant for a mesh that has
// no internet, no tailnet and no real TAK server, where ATAK's plain "tcp" connection to a box on the mesh
// is what turns the multicast mesh into a chat room with memory.

const (
	maxClients    = 64
	clientQueue   = 256 // events queued for one client before it is considered too slow
	maxDropsInRow = 64
	writeTimeout  = 20 * time.Second
	idleTimeout   = 10 * time.Minute // ATAK pings every few seconds when connected
	maxCached     = 1000
)

type hub struct {
	allow []netip.Prefix
	logf  func(format string, args ...any)
	now   func() time.Time

	mu      sync.Mutex
	clients map[*client]struct{}
	cache   map[string]cachedEvent
	seq     uint64

	statsMu                      sync.Mutex
	eventsIn, eventsOut, dropped int64
}

type cachedEvent struct {
	raw   []byte
	stale time.Time
	seq   uint64
}

func newHub(allow []netip.Prefix, logf func(string, ...any)) *hub {
	if logf == nil {
		logf = func(string, ...any) {}
	}
	return &hub{allow: allow, logf: logf, now: time.Now, clients: map[*client]struct{}{}, cache: map[string]cachedEvent{}}
}

type client struct {
	conn   net.Conn
	remote string
	out    chan []byte
	done   chan struct{}
	once   sync.Once

	mu       sync.Mutex
	uid      string
	callsign string
	drops    int
}

func (c *client) close() {
	c.once.Do(func() {
		close(c.done)
		c.conn.Close()
	})
}

func (c *client) identity() (uid, callsign string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.uid, c.callsign
}

// the parts of a CoT event the relay looks at; everything else is passed on untouched.
type cotEvent struct {
	UID    string `xml:"uid,attr"`
	Type   string `xml:"type,attr"`
	Stale  string `xml:"stale,attr"`
	Detail struct {
		Contact struct {
			Callsign string `xml:"callsign,attr"`
		} `xml:"contact"`
		Marti struct {
			Dest []struct {
				Callsign string `xml:"callsign,attr"`
				UID      string `xml:"uid,attr"`
			} `xml:"dest"`
		} `xml:"marti"`
		Link []struct {
			UID string `xml:"uid,attr"`
		} `xml:"link"`
	} `xml:"detail"`
}

func (h *hub) allowed(a netip.Addr) bool {
	if len(h.allow) == 0 {
		return true
	}
	a = a.Unmap()
	for _, p := range h.allow {
		if p.Contains(a) {
			return true
		}
	}
	return false
}

// serve accepts connections until the listener is closed.
func (h *hub) serve(l net.Listener) error {
	for {
		conn, err := l.Accept()
		if err != nil {
			return err
		}
		go h.handle(conn)
	}
}

func (h *hub) handle(conn net.Conn) {
	remote := conn.RemoteAddr().String()
	ap, err := netip.ParseAddrPort(remote)
	if err != nil || !h.allowed(ap.Addr()) {
		h.logf("refused %s (not in the allowed networks)", remote)
		conn.Close()
		return
	}
	if tc, ok := conn.(*net.TCPConn); ok {
		tc.SetKeepAlive(true)
		tc.SetKeepAlivePeriod(30 * time.Second)
		tc.SetNoDelay(true)
	}
	c := &client{conn: conn, remote: remote, out: make(chan []byte, clientQueue), done: make(chan struct{})}

	h.mu.Lock()
	if len(h.clients) >= maxClients {
		h.mu.Unlock()
		h.logf("refused %s (server full)", remote)
		conn.Close()
		return
	}
	h.clients[c] = struct{}{}
	replay := h.snapshotLocked()
	n := len(h.clients)
	h.mu.Unlock()
	h.logf("connected %s (%d connected)", remote, n)

	go h.writer(c)
	for _, raw := range replay {
		h.enqueue(c, raw)
	}

	var sc scanner
	buf := make([]byte, 32*1024)
	for {
		conn.SetReadDeadline(h.now().Add(idleTimeout))
		k, err := conn.Read(buf)
		if k > 0 {
			sc.write(buf[:k])
			for {
				ev, serr := sc.next()
				if serr != nil {
					h.logf("dropping %s: %v", remote, serr)
					err = serr
					break
				}
				if ev == nil {
					break
				}
				h.dispatch(c, ev)
			}
		}
		if err != nil {
			break
		}
	}

	h.mu.Lock()
	delete(h.clients, c)
	n = len(h.clients)
	h.mu.Unlock()
	c.close()
	_, cs := c.identity()
	h.logf("disconnected %s %s(%d connected)", remote, label(cs), n)
}

func label(callsign string) string {
	if callsign == "" {
		return ""
	}
	return "[" + callsign + "] "
}

func (h *hub) writer(c *client) {
	for {
		select {
		case <-c.done:
			return
		case raw := <-c.out:
			c.conn.SetWriteDeadline(h.now().Add(writeTimeout))
			if _, err := c.conn.Write(raw); err != nil {
				c.close()
				return
			}
			h.statsMu.Lock()
			h.eventsOut++
			h.statsMu.Unlock()
		}
	}
}

// enqueue queues an event for a client without ever waiting on it: a client that cannot keep up loses
// events, and one that stays behind is cut off, so a stuck phone cannot hold up the others.
func (h *hub) enqueue(c *client, raw []byte) {
	select {
	case c.out <- raw:
		c.mu.Lock()
		c.drops = 0
		c.mu.Unlock()
	default:
		h.statsMu.Lock()
		h.dropped++
		h.statsMu.Unlock()
		c.mu.Lock()
		c.drops++
		cut := c.drops > maxDropsInRow
		c.mu.Unlock()
		if cut {
			h.logf("cutting off %s: too slow", c.remote)
			c.close()
		}
	}
}

func (h *hub) dispatch(from *client, raw []byte) {
	var ev cotEvent
	if err := xml.Unmarshal(raw, &ev); err != nil {
		return // not CoT we understand; never pass on what cannot be read
	}
	h.statsMu.Lock()
	h.eventsIn++
	h.statsMu.Unlock()

	switch {
	case ev.Type == "t-x-c-t": // ATAK's ping: answer the sender, tell nobody else
		h.enqueue(from, h.pong())
		return
	case strings.HasPrefix(ev.Type, "t-x-takp"): // protocol negotiation: we speak plain XML only
		return
	}

	// who this client is, from its own position reports
	if strings.HasPrefix(ev.Type, "a-") && ev.Detail.Contact.Callsign != "" {
		from.mu.Lock()
		from.uid, from.callsign = ev.UID, ev.Detail.Contact.Callsign
		from.mu.Unlock()
	}

	dest := ev.Detail.Marti.Dest
	if ev.Type == "t-x-d-d" { // a delete: whatever it names is no longer current
		h.mu.Lock()
		for _, l := range ev.Detail.Link {
			delete(h.cache, l.UID)
		}
		h.mu.Unlock()
	} else if len(dest) == 0 && cacheable(ev.Type) && ev.UID != "" {
		h.remember(ev, raw)
	}

	h.mu.Lock()
	targets := make([]*client, 0, len(h.clients))
	for c := range h.clients {
		if c == from {
			continue
		}
		if len(dest) > 0 && !addressedTo(c, ev) {
			continue
		}
		targets = append(targets, c)
	}
	h.mu.Unlock()
	for _, c := range targets {
		h.enqueue(c, raw)
	}
}

// addressedTo reports whether a direct message (one with <marti><dest>) is for client c, by the callsign
// or the uid the client announced.
func addressedTo(c *client, ev cotEvent) bool {
	uid, callsign := c.identity()
	for _, d := range ev.Detail.Marti.Dest {
		if (d.Callsign != "" && d.Callsign == callsign) || (d.UID != "" && d.UID == uid) {
			return true
		}
	}
	return false
}

// cacheable says which events describe state worth showing to a client that connects later: positions
// and markers (a-*), drawings and shapes (u-d-*), map points and routes (b-m-*). Chat, pings, tasking and
// file transfer happen once and are not replayed.
func cacheable(t string) bool {
	return strings.HasPrefix(t, "a-") || strings.HasPrefix(t, "u-d-") || strings.HasPrefix(t, "b-m-")
}

func (h *hub) remember(ev cotEvent, raw []byte) {
	stale, err := time.Parse(time.RFC3339Nano, ev.Stale)
	if err != nil {
		stale = h.now().Add(2 * time.Minute)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	h.seq++
	h.cache[ev.UID] = cachedEvent{raw: raw, stale: stale, seq: h.seq}
	if len(h.cache) > maxCached {
		h.pruneLocked()
	}
}

func (h *hub) pruneLocked() {
	now := h.now()
	for uid, c := range h.cache {
		if now.After(c.stale) {
			delete(h.cache, uid)
		}
	}
	for len(h.cache) > maxCached { // still too many: drop the oldest
		var oldest string
		var min uint64 = ^uint64(0)
		for uid, c := range h.cache {
			if c.seq < min {
				oldest, min = uid, c.seq
			}
		}
		delete(h.cache, oldest)
	}
}

// snapshotLocked returns what is still current, oldest first.
func (h *hub) snapshotLocked() [][]byte {
	now := h.now()
	type item struct {
		seq uint64
		raw []byte
	}
	var items []item
	for uid, c := range h.cache {
		if now.After(c.stale) {
			delete(h.cache, uid)
			continue
		}
		items = append(items, item{c.seq, c.raw})
	}
	for i := 1; i < len(items); i++ { // insertion sort: the list is short
		for j := i; j > 0 && items[j].seq < items[j-1].seq; j-- {
			items[j], items[j-1] = items[j-1], items[j]
		}
	}
	out := make([][]byte, len(items))
	for i, it := range items {
		out[i] = it.raw
	}
	return out
}

// pong is what a TAK server answers to ATAK's ping.
func (h *hub) pong() []byte {
	now := h.now().UTC()
	ts := func(t time.Time) string { return t.Format("2006-01-02T15:04:05.000Z") }
	var b bytes.Buffer
	fmt.Fprintf(&b, `<event version="2.0" uid="takPong" type="t-x-c-t-r" how="h-g-i-g-o" time="%s" start="%s" stale="%s">`, ts(now), ts(now), ts(now.Add(20*time.Second)))
	b.WriteString(`<point lat="0.0" lon="0.0" hae="0.0" ce="999999.0" le="999999.0"/></event>`)
	return b.Bytes()
}

func (h *hub) stats() (clients int, in, out, dropped int64, cached int) {
	h.mu.Lock()
	clients, cached = len(h.clients), len(h.cache)
	h.mu.Unlock()
	h.statsMu.Lock()
	in, out, dropped = h.eventsIn, h.eventsOut, h.dropped
	h.statsMu.Unlock()
	return
}
