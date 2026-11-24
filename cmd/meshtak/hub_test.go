// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package main

import (
	"fmt"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"
)

func ts(t time.Time) string { return t.UTC().Format("2006-01-02T15:04:05.000Z") }

// sa is a position report of the kind ATAK sends every few seconds.
func sa(uid, callsign string, stale time.Time) string {
	now := time.Now()
	return fmt.Sprintf(`<event version="2.0" uid="%s" type="a-f-G-U-C" how="m-g" time="%s" start="%s" stale="%s">`+
		`<point lat="1.0" lon="2.0" hae="0" ce="10" le="10"/><detail><contact callsign="%s" endpoint="100.64.0.9:4242:tcp"/></detail></event>`,
		uid, ts(now), ts(now), ts(stale), callsign)
}

// chat is a GeoChat message; to == "" is the all-chat room, anything else a direct message.
func chat(from, to, text string) string {
	now := time.Now()
	dest := ""
	if to != "" {
		dest = fmt.Sprintf(`<marti><dest callsign="%s"/></marti>`, to)
	}
	return fmt.Sprintf(`<?xml version="1.0" encoding="UTF-8" standalone="yes"?><event version="2.0" uid="GeoChat.%s.%s.%d" type="b-t-f" how="h-g-i-g-o" time="%s" start="%s" stale="%s">`+
		`<point lat="1.0" lon="2.0" hae="0" ce="10" le="10"/><detail><__chat chatroom="%s" senderCallsign="%s"/><remarks>%s</remarks>%s</detail></event>`,
		from, to, now.UnixNano(), ts(now), ts(now), ts(now.Add(time.Minute)), orAll(to), from, text, dest)
}

func orAll(to string) string {
	if to == "" {
		return "All Chat Rooms"
	}
	return to
}

func startHub(t *testing.T, allow []netip.Prefix) (*hub, string) {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	h := newHub(allow, nil) // silent: the hub logs from goroutines that outlive the test, which t.Logf does not allow
	go h.serve(l)
	t.Cleanup(func() { l.Close() })
	return h, l.Addr().String()
}

type tclient struct {
	t    *testing.T
	conn net.Conn
	sc   scanner
}

func dial(t *testing.T, addr string) *tclient {
	t.Helper()
	c, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return &tclient{t: t, conn: c}
}

func (c *tclient) send(s string) {
	c.t.Helper()
	if _, err := c.conn.Write([]byte(s)); err != nil {
		c.t.Fatal(err)
	}
}

// recv returns the next event within d, or "" if none came.
func (c *tclient) recv(d time.Duration) string {
	c.t.Helper()
	deadline := time.Now().Add(d)
	buf := make([]byte, 8192)
	for {
		if ev, err := c.sc.next(); err != nil {
			c.t.Fatal(err)
		} else if ev != nil {
			return string(ev)
		}
		c.conn.SetReadDeadline(deadline)
		n, err := c.conn.Read(buf)
		if n > 0 {
			c.sc.write(buf[:n])
			continue
		}
		if err != nil {
			return ""
		}
	}
}

func (c *tclient) expectNone(d time.Duration) {
	c.t.Helper()
	if ev := c.recv(d); ev != "" {
		c.t.Fatalf("received an event that was not for this client: %.120s", ev)
	}
}

func (c *tclient) expect(contains string) string {
	c.t.Helper()
	ev := c.recv(3 * time.Second)
	if ev == "" {
		c.t.Fatalf("nothing arrived, wanted an event with %q", contains)
	}
	if !strings.Contains(ev, contains) {
		c.t.Fatalf("got %.200s, wanted %q in it", ev, contains)
	}
	return ev
}

// waitClients waits until the hub has n connected clients (the handler registers a moment after dial).
func waitClients(t *testing.T, h *hub, n int) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		if c, _, _, _, _ := h.stats(); c == n {
			return
		}
		if time.Now().After(deadline) {
			c, _, _, _, _ := h.stats()
			t.Fatalf("%d clients connected, want %d", c, n)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func fresh() time.Time { return time.Now().Add(10 * time.Minute) }

func TestRelaysToOthersNotBack(t *testing.T) {
	h, addr := startHub(t, nil)
	a, b := dial(t, addr), dial(t, addr)
	waitClients(t, h, 2)

	msg := sa("ANDROID-a", "Alpha", fresh())
	a.send(msg)
	if got := b.expect("Alpha"); got != msg {
		t.Errorf("the event was altered on the way:\n got %s\nwant %s", got, msg)
	}
	a.expectNone(200 * time.Millisecond)
}

func TestNewcomerSeesCurrentState(t *testing.T) {
	h, addr := startHub(t, nil)
	a := dial(t, addr)
	waitClients(t, h, 1)
	a.send(sa("ANDROID-a", "Alpha", fresh()))
	a.send(sa("ANDROID-old", "Gone", time.Now().Add(-time.Minute))) // already stale: never replayed
	a.send(chat("Alpha", "", "hello"))                              // chat is not state
	time.Sleep(100 * time.Millisecond)

	b := dial(t, addr)
	b.expect("Alpha")
	b.expectNone(300 * time.Millisecond) // neither the stale position nor the chat
}

func TestDirectChatGoesOnlyToItsAddressee(t *testing.T) {
	h, addr := startHub(t, nil)
	a, b, c := dial(t, addr), dial(t, addr), dial(t, addr)
	waitClients(t, h, 3)
	a.send(sa("ANDROID-a", "Alpha", fresh()))
	b.send(sa("ANDROID-b", "Bravo", fresh()))
	c.send(sa("ANDROID-c", "Charlie", fresh()))
	for _, x := range []*tclient{a, b, c} { // drain the position reports
		x.expect("a-f-G-U-C")
		x.expect("a-f-G-U-C")
	}

	a.send(chat("Alpha", "Bravo", "just for you"))
	b.expect("just for you")
	c.expectNone(300 * time.Millisecond)
	a.expectNone(100 * time.Millisecond)

	// the all-chat room reaches everyone but the sender
	a.send(chat("Alpha", "", "hello all"))
	b.expect("hello all")
	c.expect("hello all")
	a.expectNone(100 * time.Millisecond)
}

func TestDirectMessageToUnknownCallsignGoesNowhere(t *testing.T) {
	h, addr := startHub(t, nil)
	a, b := dial(t, addr), dial(t, addr)
	waitClients(t, h, 2)
	b.send(sa("ANDROID-b", "Bravo", fresh()))
	a.expect("Bravo")
	a.send(chat("Alpha", "Nobody", "anyone?"))
	b.expectNone(300 * time.Millisecond)
}

func TestPingIsAnsweredAndNotPassedOn(t *testing.T) {
	h, addr := startHub(t, nil)
	a, b := dial(t, addr), dial(t, addr)
	waitClients(t, h, 2)
	a.send(`<event version="2.0" uid="takPing" type="t-x-c-t" how="m-g" time="2025-01-01T00:00:00Z" start="2025-01-01T00:00:00Z" stale="2025-01-01T00:00:10Z"><point lat="0" lon="0" hae="0" ce="999999" le="999999"/><detail/></event>`)
	pong := a.expect(`type="t-x-c-t-r"`)
	if !strings.Contains(pong, `uid="takPong"`) {
		t.Errorf("pong = %s", pong)
	}
	b.expectNone(300 * time.Millisecond)
}

func TestProtocolNegotiationIsIgnored(t *testing.T) {
	h, addr := startHub(t, nil)
	a, b := dial(t, addr), dial(t, addr)
	waitClients(t, h, 2)
	a.send(`<event version="2.0" uid="x" type="t-x-takp-q" how="m-g" time="2025-01-01T00:00:00Z" start="2025-01-01T00:00:00Z" stale="2025-01-01T00:00:10Z"><point lat="0" lon="0" hae="0" ce="0" le="0"/><detail><TakControl><TakRequest version="1"/></TakControl></detail></event>`)
	a.expectNone(200 * time.Millisecond)
	b.expectNone(200 * time.Millisecond)
}

func TestEventsSplitAcrossWritesAndGluedTogether(t *testing.T) {
	h, addr := startHub(t, nil)
	a, b := dial(t, addr), dial(t, addr)
	waitClients(t, h, 2)

	one, two := sa("ANDROID-1", "One", fresh()), sa("ANDROID-2", "Two", fresh())
	stream := one + two
	for i := 0; i < len(stream); i += 7 { // seven bytes at a time
		end := i + 7
		if end > len(stream) {
			end = len(stream)
		}
		a.send(stream[i:end])
	}
	if got := b.expect("One"); got != one {
		t.Errorf("first event garbled: %s", got)
	}
	if got := b.expect("Two"); got != two {
		t.Errorf("second event garbled: %s", got)
	}
}

func TestDeleteRemovesStateFromReplay(t *testing.T) {
	h, addr := startHub(t, nil)
	a := dial(t, addr)
	waitClients(t, h, 1)
	a.send(sa("ANDROID-a", "Alpha", fresh()))
	a.send(`<event version="2.0" uid="del-1" type="t-x-d-d" how="m-g" time="2025-01-01T00:00:00Z" start="2025-01-01T00:00:00Z" stale="2035-01-01T00:00:00Z"><point lat="0" lon="0" hae="0" ce="0" le="0"/><detail><link uid="ANDROID-a" relation="p-p" type="a-f-G-U-C"/></detail></event>`)
	time.Sleep(100 * time.Millisecond)
	b := dial(t, addr)
	b.expectNone(300 * time.Millisecond)
}

func TestOnlyAllowedNetworksConnect(t *testing.T) {
	_, addr := startHub(t, []netip.Prefix{netip.MustParsePrefix("10.41.0.0/16")}) // the test client is 127.0.0.1
	c := dial(t, addr)
	c.conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := c.conn.Read(make([]byte, 1)); err == nil {
		t.Fatal("a client outside the allowed networks was kept")
	}
}

func TestSlowClientDoesNotHoldUpOthers(t *testing.T) {
	h, addr := startHub(t, nil)
	a, slow, c := dial(t, addr), dial(t, addr), dial(t, addr)
	_ = slow // never reads
	waitClients(t, h, 3)

	big := sa("ANDROID-a", "Alpha"+strings.Repeat("x", 30000), fresh())
	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < clientQueue+maxDropsInRow+200; i++ {
			a.send(big)
		}
	}()
	// the healthy client keeps receiving while the slow one's queue overflows
	got := 0
	for got < 50 {
		if c.recv(5*time.Second) == "" {
			t.Fatalf("the healthy client stopped receiving after %d events", got)
		}
		got++
	}
	<-done
}

func TestScannerLimitsAndJunk(t *testing.T) {
	var s scanner
	s.write([]byte("garbage <?xml version='1.0'?>\n <eventful>no</eventful> <event uid='1'/> <event uid='2'></event>"))
	ev1, err := s.next()
	if err != nil || string(ev1) != "<event uid='1'/>" {
		t.Fatalf("first = %q, %v", ev1, err)
	}
	ev2, err := s.next()
	if err != nil || string(ev2) != "<event uid='2'></event>" {
		t.Fatalf("second = %q, %v", ev2, err)
	}
	if ev, _ := s.next(); ev != nil {
		t.Fatalf("a third event out of nothing: %q", ev)
	}

	var big scanner
	big.write([]byte("<event uid='x'>"))
	big.write([]byte(strings.Repeat("a", maxEventSize+1)))
	if _, err := big.next(); err == nil {
		t.Error("an event larger than the limit was accepted")
	}
}
