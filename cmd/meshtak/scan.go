// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package main

import (
	"bytes"
	"errors"
)

// maxEventSize caps one CoT message. ATAK's largest (a route, a drawing with many points) are tens of
// kilobytes; anything near this is not a TAK client.
const maxEventSize = 4 << 20

var (
	evStart = []byte("<event")
	evEnd   = []byte("</event>")

	errEventTooLarge = errors.New("CoT event larger than the limit")
)

// scanner cuts the byte stream of a TAK client's TCP connection into whole <event> messages, each kept
// byte for byte so it can be passed on exactly as it came. Clients send events back to back, sometimes
// with an XML declaration or a newline in between, and TCP delivers them in whatever pieces it likes.
type scanner struct {
	buf []byte
}

func (s *scanner) write(p []byte) { s.buf = append(s.buf, p...) }

// next returns the next whole event, or nil when more bytes are needed. The error is returned when what
// has arrived can no longer be a CoT event; the caller drops the connection.
func (s *scanner) next() ([]byte, error) {
	for {
		i := bytes.Index(s.buf, evStart)
		if i < 0 {
			// nothing that starts an event: keep only a tail, in case "<event" arrives split
			if n := len(evStart) - 1; len(s.buf) > n {
				s.buf = append(s.buf[:0], s.buf[len(s.buf)-n:]...)
			}
			return nil, nil
		}
		if i > 0 {
			s.buf = s.buf[i:] // an XML declaration, whitespace, junk
		}
		if len(s.buf) <= len(evStart) {
			return nil, nil
		}
		switch s.buf[len(evStart)] {
		case ' ', '\t', '\r', '\n', '>', '/':
		default: // "<eventful>" is not an event
			s.buf = s.buf[1:]
			continue
		}
		gt := bytes.IndexByte(s.buf, '>')
		if gt < 0 {
			return s.more()
		}
		end := gt + 1
		if s.buf[gt-1] != '/' { // not a self-closing <event .../>
			e := bytes.Index(s.buf[gt:], evEnd)
			if e < 0 {
				return s.more()
			}
			end = gt + e + len(evEnd)
		}
		ev := append([]byte(nil), s.buf[:end]...)
		s.buf = s.buf[end:]
		if len(s.buf) == 0 {
			s.buf = nil
		}
		return ev, nil
	}
}

func (s *scanner) more() ([]byte, error) {
	if len(s.buf) > maxEventSize {
		return nil, errEventTooLarge
	}
	return nil, nil
}
