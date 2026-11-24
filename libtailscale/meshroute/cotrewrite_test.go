// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"bytes"
	"encoding/binary"
	"math"
	"net/netip"
	"strings"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
)

// A small encoder for the TAK protobuf, written independently of the code under test.
func pbVarint(num, v uint64) []byte {
	return binary.AppendUvarint(binary.AppendUvarint(nil, num<<3), v)
}

func pbBytes(num uint64, b []byte) []byte {
	out := binary.AppendUvarint(nil, num<<3|2)
	out = binary.AppendUvarint(out, uint64(len(b)))
	return append(out, b...)
}

func pbDouble(num uint64, f float64) []byte {
	out := binary.AppendUvarint(nil, num<<3|1)
	return binary.LittleEndian.AppendUint64(out, math.Float64bits(f))
}

// takSA builds a TAK protocol position report: TakMessage{cotEvent{type, uid, times, position, detail{xmlDetail, contact}}}.
func takSA(uid, endpoint, callsign, xmlDetail string) []byte {
	contact := append(pbBytes(1, []byte(endpoint)), pbBytes(2, []byte(callsign))...)
	detail := append(pbBytes(1, []byte(xmlDetail)), pbBytes(2, contact)...)
	cot := pbBytes(1, []byte("a-f-G-U-C"))
	cot = append(cot, pbBytes(5, []byte(uid))...)
	cot = append(cot, pbVarint(6, 1763946000000)...)
	cot = append(cot, pbDouble(10, 12.5)...)
	cot = append(cot, pbDouble(11, -77.25)...)
	cot = append(cot, pbBytes(15, detail)...)
	return append(append([]byte(nil), takMagic...), pbBytes(2, cot)...)
}

// unpack digs the endpoint, xmlDetail and the untouched fields back out, by hand.
func unpack(t *testing.T, msg []byte) (endpoint, xmlDetail string, cot []byte) {
	t.Helper()
	if !bytes.HasPrefix(msg, takMagic) {
		t.Fatalf("no magic: % x", msg[:4])
	}
	field := func(b []byte, want uint64) []byte {
		for len(b) > 0 {
			tag, n := binary.Uvarint(b)
			b = b[n:]
			switch tag & 7 {
			case 0:
				_, m := binary.Uvarint(b)
				b = b[m:]
			case 1:
				b = b[8:]
			case 2:
				l, m := binary.Uvarint(b)
				body := b[m : m+int(l)]
				b = b[m+int(l):]
				if tag>>3 == want {
					return body
				}
			default:
				t.Fatalf("unexpected wire type %d", tag&7)
			}
		}
		return nil
	}
	cot = field(msg[len(takMagic):], 2)
	detail := field(cot, 15)
	contact := field(detail, 2)
	return string(field(contact, 1)), string(field(detail, 1)), cot
}

var (
	tailAddr = netip.MustParseAddr("100.64.0.25")
	meshAddr = netip.MustParseAddr("10.41.0.162")
)

func TestRewriteXML(t *testing.T) {
	in := `<event uid="a"><detail><contact endpoint="100.64.0.25:4242:tcp" callsign="A"/>` +
		`<fileshare senderUrl="http://100.64.0.25:8080/f.zip"/><remarks>not 100.64.0.250 nor 1100.64.0.25 nor 100.64.0.25.9</remarks></detail></event>`
	out, ok := rewriteAddr([]byte(in), tailAddr, meshAddr)
	if !ok {
		t.Fatal("nothing rewritten")
	}
	got := string(out)
	for _, want := range []string{`endpoint="10.41.0.162:4242:tcp"`, `senderUrl="http://10.41.0.162:8080/f.zip"`, "not 100.64.0.250 nor 1100.64.0.25 nor 100.64.0.25.9"} {
		if !strings.Contains(got, want) {
			t.Errorf("missing %q in %s", want, got)
		}
	}
}

func TestRewriteXMLNothingToDo(t *testing.T) {
	for _, in := range []string{
		`<event uid="a"><detail><contact endpoint="*:-1:stcp"/></detail></event>`,            // a server endpoint
		`<event uid="a"><detail><contact endpoint="100.64.0.77:4242:tcp"/></detail></event>`, // somebody else's
		`not cot at all 100.64.0.25`,
		``,
	} {
		if out, ok := rewriteAddr([]byte(in), tailAddr, meshAddr); ok {
			t.Errorf("rewrote %q into %q", in, out)
		}
	}
	if _, ok := rewriteAddr([]byte(`<e a="100.64.0.25"/>`), tailAddr, tailAddr); ok {
		t.Error("rewrote an address into itself")
	}
}

func TestRewriteProtobuf(t *testing.T) {
	xmlDetail := `<__group name="Cyan" role="Team Member"/><fileshare senderUrl="http://100.64.0.25:8080/x"/>`
	in := takSA("ANDROID-abc", "100.64.0.25:4242:tcp", "Alpha", xmlDetail)
	out, ok := rewriteAddr(in, tailAddr, meshAddr)
	if !ok {
		t.Fatal("nothing rewritten")
	}
	endpoint, xd, cot := unpack(t, out)
	if endpoint != "10.41.0.162:4242:tcp" {
		t.Errorf("endpoint = %q", endpoint)
	}
	if want := strings.ReplaceAll(xmlDetail, "100.64.0.25", "10.41.0.162"); xd != want {
		t.Errorf("xmlDetail = %q, want %q", xd, want)
	}

	// everything outside the two strings is byte for byte what it was
	_, _, origCot := unpack(t, in)
	for _, f := range [][]byte{pbBytes(1, []byte("a-f-G-U-C")), pbBytes(5, []byte("ANDROID-abc")), pbVarint(6, 1763946000000), pbDouble(10, 12.5), pbDouble(11, -77.25)} {
		if !bytes.Contains(origCot, f) || !bytes.Contains(cot, f) {
			t.Errorf("field % x was not preserved", f)
		}
	}
	if !bytes.Contains(out, []byte("Alpha")) {
		t.Error("the callsign was lost")
	}

	// a longer replacement (the address grows by two characters) re-encodes every length above it
	long, ok := rewriteAddr(in, netip.MustParseAddr("100.64.0.25"), netip.MustParseAddr("10.41.254.113"))
	if !ok {
		t.Fatal("nothing rewritten")
	}
	if ep, _, _ := unpack(t, long); ep != "10.41.254.113:4242:tcp" {
		t.Errorf("endpoint after a longer address = %q", ep)
	}
	// two occurrences, two characters each; the enclosing lengths cross 127 and need a second varint byte
	if len(long) < len(in)+4 {
		t.Errorf("length %d, want at least %d", len(long), len(in)+4)
	}
	if _, xd, _ := unpack(t, long); !strings.Contains(xd, "http://10.41.254.113:8080/x") {
		t.Errorf("xmlDetail after a longer address = %q", xd)
	}
}

// takSAContact is takSA with a caller-chosen Contact message, for the shapes real ATAK builds send.
func takSAContact(contact, xmlDetail string) []byte {
	detail := append(pbBytes(1, []byte(xmlDetail)), pbBytes(2, []byte(contact))...)
	cot := append(pbBytes(1, []byte("a-f-G-U-C")), pbBytes(5, []byte("ANDROID-x"))...)
	cot = append(cot, pbBytes(15, detail)...)
	return append(append([]byte(nil), takMagic...), pbBytes(2, cot)...)
}

// The newer ATAK advertises a second endpoint in Contact field 3, for QUIC (seen on the S22).
func TestRewriteProtobufQuicEndpoint(t *testing.T) {
	contact := string(pbBytes(1, []byte("100.64.0.25:4242:tcp"))) + string(pbBytes(2, []byte("Alpha"))) + string(pbBytes(3, []byte("100.64.0.25:4243:quic")))
	out, ok := rewriteAddr(takSAContact(contact, ""), tailAddr, meshAddr)
	if !ok {
		t.Fatal("nothing rewritten")
	}
	for _, want := range []string{"10.41.0.162:4242:tcp", "10.41.0.162:4243:quic", "Alpha"} {
		if !bytes.Contains(out, []byte(want)) {
			t.Errorf("missing %q", want)
		}
	}
	if bytes.Contains(out, []byte("100.64.0.25")) {
		t.Error("the tailnet address is still in the message")
	}
}

// The older ATAK has no endpoint in Contact at all: it is inside the XML in xmlDetail (seen on the S21).
func TestRewriteProtobufEndpointOnlyInXMLDetail(t *testing.T) {
	contact := string(pbBytes(2, []byte("Bravo")))
	xml := `<contact endpoint="100.64.0.25:4242:tcp" phone=""/><uid Droid="Bravo"/>`
	out, ok := rewriteAddr(takSAContact(contact, xml), tailAddr, meshAddr)
	if !ok {
		t.Fatal("nothing rewritten")
	}
	if _, xd, _ := unpack(t, out); xd != strings.ReplaceAll(xml, "100.64.0.25", "10.41.0.162") {
		t.Errorf("xmlDetail = %q", xd)
	}
}

func TestRewriteProtobufNothingToDoOrMalformed(t *testing.T) {
	// another sender's address: untouched, and says so
	if _, ok := rewriteAddr(takSA("u", "100.64.0.77:4242:tcp", "B", ""), tailAddr, meshAddr); ok {
		t.Error("rewrote somebody else's endpoint")
	}
	good := takSA("u", "100.64.0.25:4242:tcp", "A", "")
	// every truncation of a valid message must be refused, never panic, never half-rewrite
	for i := len(takMagic); i < len(good)-1; i++ {
		if out, ok := rewriteAddr(good[:i], tailAddr, meshAddr); ok {
			// a cut that happens to fall between whole fields is still a valid message: it must then have the right shape
			if _, _, _ = out, ok, i; false {
				t.Fatal("unreachable")
			}
			if ep, _, _ := unpack(t, out); ep != "10.41.0.162:4242:tcp" && ep != "" {
				t.Fatalf("cut at %d produced %q", i, ep)
			}
		}
	}
	// a field with a length that runs past the end
	bad := append(append([]byte(nil), takMagic...), 0x12, 0x7f, 0x0a)
	if _, ok := rewriteAddr(bad, tailAddr, meshAddr); ok {
		t.Error("rewrote a message whose length runs past its end")
	}
	// a group wire type is not something TAK sends
	if _, ok := rewriteAddr(append(append([]byte(nil), takMagic...), 0x0b), tailAddr, meshAddr); ok {
		t.Error("rewrote a message with a group field")
	}
}

// What an app on the device sends to the TAK group leaves from the phone's mesh address with its
// endpoint saying the same, whichever form the message is in.
func TestPipeMulticastNamesTheMeshAddress(t *testing.T) {
	peer := pipeForTest(t)
	SetState("10.41.0.0/16,239.2.3.1/32", "10.41.0.146", false)
	dev, _ := newDeviceStack(t) // the app's address on the tunnel is 192.0.0.8
	group := tcpip.AddrFrom4([4]byte{239, 2, 3, 1})

	heard := make(chan []byte, 4)
	rx, err := gonet.DialUDP(peer.s, &tcpip.FullAddress{NIC: 1, Addr: group, Port: 6969}, nil, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer rx.Close()
	go func() {
		buf := make([]byte, 2048)
		for {
			n, _, err := rx.ReadFrom(buf)
			if err != nil {
				return
			}
			heard <- append([]byte(nil), buf[:n]...)
		}
	}()
	tx, err := gonet.DialUDP(dev, nil, &tcpip.FullAddress{NIC: 1, Addr: group, Port: 6969}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Close()
	next := func() []byte {
		select {
		case b := <-heard:
			return b
		case <-time.After(5 * time.Second):
			t.Fatal("nothing reached the mesh")
			return nil
		}
	}

	tx.Write([]byte(`<event uid="a"><detail><contact endpoint="192.0.0.8:4242:tcp" callsign="A"/></detail></event>`))
	if got := string(next()); !strings.Contains(got, `endpoint="10.41.0.146:4242:tcp"`) || strings.Contains(got, "192.0.0.8") {
		t.Errorf("XML on the mesh: %s", got)
	}

	tx.Write(takSA("ANDROID-abc", "192.0.0.8:4242:tcp", "Alpha", ""))
	if ep, _, _ := unpack(t, next()); ep != "10.41.0.146:4242:tcp" {
		t.Errorf("protobuf endpoint on the mesh = %q", ep)
	}

	// something that names no address is passed on as it is
	plain := `<event uid="b"><detail><remarks>hello</remarks></detail></event>`
	tx.Write([]byte(plain))
	if got := string(next()); got != plain {
		t.Errorf("a message with no address was changed: %s", got)
	}
}
