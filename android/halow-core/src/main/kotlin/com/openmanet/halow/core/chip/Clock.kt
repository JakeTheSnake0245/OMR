// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.chip

/**
 * Time source so the boot code (which polls and sleeps — hundreds of ms in total) is unit-testable
 * without real delays. Sub-millisecond udelay()/usleep_range() calls in upstream are omitted: a single
 * USB transaction already costs >= 125 us, so they cannot matter here.
 */
interface Clock {
    fun nowMs(): Long
    fun sleepMs(ms: Long)

    object System : Clock {
        override fun nowMs(): Long = java.lang.System.nanoTime() / 1_000_000
        override fun sleepMs(ms: Long) {
            if (ms > 0) Thread.sleep(ms)
        }
    }
}

/** Deterministic clock: sleeping just advances time. */
class FakeClock(var now: Long = 0) : Clock {
    var totalSleptMs = 0L
        private set

    override fun nowMs(): Long = now
    override fun sleepMs(ms: Long) {
        now += ms
        totalSleptMs += ms
    }
}
