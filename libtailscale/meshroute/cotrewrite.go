// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package meshroute

import (
	"bytes"
	"encoding/binary"
	"net/netip"
)

// What a position report says about how to reach its sender.
//
// ATAK writes the address of the interface it is bound to into every situational awareness message it sends
// ("endpoint=100.64.0.25:4242:tcp"), and a VPN phone's only interface is the tailnet's. A peer that wants
// to chat to this phone connects to that address, which on a mesh with no internet is no address at all
// (and which the tailnet's own policy may not route between two phones anyway). So the message is changed
// on its way onto the mesh: wherever it names the address the app sent it from, it now names the address
// the phone has on the mesh. The peer's chat then goes to a place that is routed on the mesh and answered
// (publish.go). Nothing else about the message changes.
//
// Both forms ATAK sends are handled: the XML event, and the protobuf TAK message (magic 0xbf 0x01 0xbf) that
// ATAK uses on multicast by default.

var takMagic = []byte{0xbf, 0x01, 0xbf}

// rewriteAddr returns payload with the address from replaced by to in the places a CoT message names its
// sender's address, or false if it has none (or is not CoT).
func rewriteAddr(payload []byte, from, to netip.Addr) ([]byte, bool) {
	if from == to || !from.Is4() || !to.Is4() || len(payload) == 0 {
		return nil, false
	}
	f, t := from.String(), to.String()
	switch {
	case bytes.HasPrefix(payload, takMagic):
		body, changed, ok := rewriteMsg(payload[len(takMagic):], 0, f, t)
		if !ok || !changed {
			return nil, false
		}
		return append(append(make([]byte, 0, len(takMagic)+len(body)), takMagic...), body...), true
	case payload[0] == '<':
		out, n := replaceAddrText(payload, f, t)
		return out, n > 0
	}
	return nil, false
}

// replaceAddrText replaces every whole occurrence of the dotted address f in b by t: "100.64.0.25" is not
// found inside "100.64.0.250" or "1100.64.0.25".
func replaceAddrText(b []byte, f, t string) ([]byte, int) {
	var out []byte
	n, last := 0, 0
	for i := 0; ; {
		j := bytes.Index(b[i:], []byte(f))
		if j < 0 {
			break
		}
		j += i
		end := j + len(f)
		// not part of a longer number: "100.64.0.25" is not in "100.64.0.250", "1100.64.0.25" or
		// "100.64.0.25.9" (but is at the end of a sentence)
		if (j > 0 && isAddrChar(b[j-1])) || (end < len(b) && isDigit(b[end])) || (end+1 < len(b) && b[end] == '.' && isDigit(b[end+1])) {
			i = j + 1
			continue
		}
		if out == nil {
			out = make([]byte, 0, len(b)+8)
		}
		out = append(out, b[last:j]...)
		out = append(out, t...)
		last, i = end, end
		n++
	}
	if n == 0 {
		return nil, 0
	}
	return append(out, b[last:]...), n
}

func isDigit(c byte) bool    { return c >= '0' && c <= '9' }
func isAddrChar(c byte) bool { return isDigit(c) || c == '.' }

// The TAK protocol's protobuf (takmessage.proto), as far as it leads to text that can hold an address:
//
//	TakMessage { cotEvent = 2 }
//	CotEvent   { detail = 15 }
//	Detail     { xmlDetail = 1 (text), contact = 2 }
//	Contact    { endpoint = 1, callsign = 2, and in newer ATAK a QUIC endpoint = 3 (all text) }
//
// Checked against what two phones really send (ATAK-CIV 5.x): the older build carries its endpoint only
// inside xmlDetail, the newer one in Contact.endpoint (field 1) and Contact field 3 ("ip:4243:quic").
type fieldKind int

const (
	fieldOther fieldKind = iota
	fieldMessage
	fieldText
)

var takSchema = map[int]map[uint64]fieldKind{
	0: {2: fieldMessage},
	1: {15: fieldMessage},
	2: {1: fieldText, 2: fieldMessage},
}

// contactLevel is the depth of the Contact message; every string in it is a candidate, because newer ATAK
// adds endpoints there (the QUIC one) and the replacement only fires on an exact address match.
const contactLevel = 3

func kindOf(level int, num uint64) fieldKind {
	if level == contactLevel {
		return fieldText
	}
	return takSchema[level][num]
}

// rewriteMsg walks one protobuf message at the given depth of takSchema, copying every field as it is
// except the ones that lead to an address, which are rewritten and re-encoded with their new lengths.
func rewriteMsg(b []byte, level int, f, t string) (out []byte, changed, ok bool) {
	for len(b) > 0 {
		start := b
		tag, n := binary.Uvarint(b)
		if n <= 0 {
			return nil, false, false
		}
		b = b[n:]
		num, wire := tag>>3, tag&7
		switch wire {
		case 0:
			_, m := binary.Uvarint(b)
			if m <= 0 {
				return nil, false, false
			}
			b = b[m:]
		case 1:
			if len(b) < 8 {
				return nil, false, false
			}
			b = b[8:]
		case 5:
			if len(b) < 4 {
				return nil, false, false
			}
			b = b[4:]
		case 2:
			l, m := binary.Uvarint(b)
			if m <= 0 || uint64(len(b)-m) < l {
				return nil, false, false
			}
			body := b[m : m+int(l)]
			b = b[m+int(l):]

			var nb []byte
			switch kindOf(level, num) {
			case fieldMessage:
				var ch, good bool
				nb, ch, good = rewriteMsg(body, level+1, f, t)
				if !good {
					return nil, false, false
				}
				if !ch {
					nb = nil
				}
			case fieldText:
				nb, _ = replaceAddrText(body, f, t)
			}
			if nb != nil {
				out = binary.AppendUvarint(out, tag)
				out = binary.AppendUvarint(out, uint64(len(nb)))
				out = append(out, nb...)
				changed = true
				continue
			}
		default: // groups and anything unknown: not a TAK message we understand
			return nil, false, false
		}
		out = append(out, start[:len(start)-len(b)]...)
	}
	return out, changed, true
}
