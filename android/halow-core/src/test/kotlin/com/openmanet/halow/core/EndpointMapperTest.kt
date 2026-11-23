// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.fake.FakeMorseDevice
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapResult.Reason
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.MorseEndpointRole
import com.openmanet.halow.core.usb.UsbEndpointInfo
import com.openmanet.halow.core.usb.UsbEndpointInfo.Companion.TYPE_BULK
import com.openmanet.halow.core.usb.UsbEndpointInfo.Companion.TYPE_INTERRUPT
import com.openmanet.halow.core.usb.UsbInterfaceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** usb.c:677-802 morse_detect_endpoints. */
class EndpointMapperTest {

    private fun bulkIn(n: Int, maxp: Int = 512) = UsbEndpointInfo(0x80 or n, TYPE_BULK, maxp, 0)
    private fun bulkOut(n: Int, maxp: Int = 512) = UsbEndpointInfo(n, TYPE_BULK, maxp, 0)
    private fun intIn(n: Int, maxp: Int = 8) = UsbEndpointInfo(0x80 or n, TYPE_INTERRUPT, maxp, 4)
    private fun ok(eps: List<UsbEndpointInfo>) = assertIs<EndpointMapResult.Ok>(EndpointMapper.map(eps)).map
    private fun failed(eps: List<UsbEndpointInfo>) = assertIs<EndpointMapResult.Failed>(EndpointMapper.map(eps))

    @Test
    fun `typical layout maps first bulk to MEM and second bulk to REG`() {
        val m = ok(listOf(bulkIn(1), bulkOut(1), bulkIn(2), bulkOut(2), intIn(3)))
        assertEquals(0x81, m.memRd.address)
        assertEquals(0x01, m.memWr.address)
        assertEquals(0x82, m.regRd?.address)
        assertEquals(0x02, m.regWr?.address)
        assertEquals(0x83, m.int.address)
    }

    @Test
    fun `real dongle layout observed on hardware maps as expected`() {
        // 325b:8100, interface 0 alt 0 class FF/FF/29: bulk IN 0x82, bulk OUT 0x02, int IN 0x81 maxp 8
        val m = ok(FakeMorseDevice.observedInterface().endpoints)
        assertEquals(0x82, m.memRd.address)
        assertEquals(0x02, m.memWr.address)
        assertEquals(0x02, m.cmd.address)
        assertEquals(0x81, m.int.address)
        assertNull(m.regRd)
        assertNull(m.regWr)
        assertEquals(8, m.int.maxPacketSize)
    }

    @Test
    fun `command endpoint is the MEM_WR endpoint`() {
        val m = ok(listOf(bulkIn(1), bulkOut(1), intIn(3)))
        assertEquals(m.memWr, m.cmd)
        assertEquals(
            setOf(MorseEndpointRole.MEM_WR, MorseEndpointRole.CMD),
            m.roleOf(m.memWr).toSet(),
        )
    }

    @Test
    fun `mapping depends on descriptor order not endpoint number`() {
        val m = ok(listOf(bulkOut(5), bulkIn(7), intIn(2), bulkOut(3), bulkIn(1)))
        assertEquals(0x87, m.memRd.address)
        assertEquals(0x81, m.regRd?.address)
        assertEquals(0x05, m.memWr.address)
        assertEquals(0x03, m.regWr?.address)
        assertEquals(0x82, m.int.address)
    }

    @Test
    fun `register endpoints are optional`() {
        val m = ok(listOf(bulkIn(1), bulkOut(1), intIn(2)))
        assertNull(m.regRd)
        assertNull(m.regWr)
    }

    @Test
    fun `third bulk endpoint in each direction is ignored`() {
        val m = ok(listOf(bulkIn(1), bulkIn(2), bulkIn(3), bulkOut(1), bulkOut(2), bulkOut(3), intIn(4)))
        assertEquals(0x82, m.regRd?.address)
        assertEquals(0x02, m.regWr?.address)
        assertTrue(m.roleOf(bulkIn(3)).isEmpty())
    }

    @Test
    fun `last interrupt IN wins like the unconditional assignment in usb c`() {
        val m = ok(listOf(bulkIn(1), bulkOut(1), intIn(2), intIn(5)))
        assertEquals(0x85, m.int.address)
    }

    @Test
    fun `fails without bulk IN`() {
        assertEquals(Reason.MISSING_MEM_ENDPOINTS, failed(listOf(bulkOut(1), intIn(2))).reason)
    }

    @Test
    fun `fails without bulk OUT`() {
        assertEquals(Reason.MISSING_MEM_ENDPOINTS, failed(listOf(bulkIn(1), intIn(2))).reason)
    }

    @Test
    fun `fails without interrupt IN`() {
        assertEquals(Reason.MISSING_INTERRUPT, failed(listOf(bulkIn(1), bulkOut(1))).reason)
    }

    @Test
    fun `an interrupt OUT does not count as the INT endpoint`() {
        val intOut = UsbEndpointInfo(0x03, TYPE_INTERRUPT, 8, 4)
        assertEquals(Reason.MISSING_INTERRUPT, failed(listOf(bulkIn(1), bulkOut(1), intOut)).reason)
    }

    @Test
    fun `interrupt endpoint smaller than 8 bytes is rejected`() {
        assertEquals(Reason.INTERRUPT_TOO_SMALL, failed(listOf(bulkIn(1), bulkOut(1), intIn(2, maxp = 4))).reason)
        ok(listOf(bulkIn(1), bulkOut(1), intIn(2, maxp = 8)))
    }

    @Test
    fun `maxp ignores high speed multiplier bits like usb_endpoint_maxp`() {
        // wMaxPacketSize 0x0808 = 1 extra transaction/microframe (bits 12:11) + 8 bytes
        assertEquals(8, intIn(2, maxp = 0x0808).maxPacketSize)
        ok(listOf(bulkIn(1), bulkOut(1), intIn(2, maxp = 0x0808)))
    }

    @Test
    fun `missing mem endpoints is reported before missing interrupt`() {
        // usb.c:730 is checked before usb.c:736
        assertEquals(Reason.MISSING_MEM_ENDPOINTS, failed(emptyList()).reason)
    }

    @Test
    fun `isoc and control endpoints are ignored`() {
        val isoIn = UsbEndpointInfo(0x84, UsbEndpointInfo.TYPE_ISOCHRONOUS, 1024, 1)
        val ctl = UsbEndpointInfo(0x00, UsbEndpointInfo.TYPE_CONTROL, 64, 0)
        val m = ok(listOf(ctl, isoIn, bulkIn(1), bulkOut(1), intIn(2)))
        assertEquals(0x81, m.memRd.address)
    }

    @Test
    fun `device level mapping picks first usable interface at alt setting 0`() {
        val useless = UsbInterfaceInfo(0, 0, 0xFF, 0, 0, listOf(bulkIn(1)))
        val altOnly = UsbInterfaceInfo(1, 1, 0xFF, 0, 0, FakeMorseDevice.typicalInterface().endpoints)
        val good = FakeMorseDevice.typicalInterface().copy(id = 2)

        assertNull(EndpointMapper.mapDevice(listOf(useless, altOnly)))
        val (intf, _) = assertNotNull(EndpointMapper.mapDevice(listOf(useless, altOnly, good)))
        assertEquals(2, intf.id)
    }
}
