// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

//go:build !linux

package libtailscale

// UsbReset is only meaningful on the phone (Linux/Android); see usbreset_linux.go.
func UsbReset(fd int32) string { return "not supported on this platform" }
