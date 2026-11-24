// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import "syscall"

// UsbReset asks the kernel to reset the USB device behind fd, the usbfs descriptor of a connection the app
// holds to the LongWave dongle (UsbDeviceConnection.getFileDescriptor). For the device it is as good as being
// unplugged and plugged back in, without anyone touching it: a dongle that stopped answering over USB
// (every transfer failing, seen after a drop behind a hub) often answers again afterwards. It returns an
// empty string on success and the error text otherwise; the app tries it and carries on either way.
func UsbReset(fd int32) string {
	const usbdevfsReset = 0x5514 // _IO('U', 20), linux/usbdevice_fs.h
	if _, _, errno := syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), usbdevfsReset, 0); errno != 0 {
		return errno.Error()
	}
	return ""
}
