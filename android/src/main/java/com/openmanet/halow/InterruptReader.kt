// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Port of morse_usb_enable_int()/morse_usb_int_handler()/morse_usb_irq_work() — morse_driver
 * mm8108-2.2.3 usb.c:145-266.
 *
 * Linux keeps one 8-byte interrupt URB permanently in flight and resubmits it from the completion
 * handler; each completion is a "chip IRQ" that queues `morse_hw_irq_handle` on a work queue (a
 * second completion while the work is still pending coalesces into it). Here: one [UsbRequest] kept
 * queued, re-queued immediately on completion, and completions conflated into a single-thread IRQ
 * executor.
 *
 * A timeout from requestWait() is normal — the endpoint NAKs while the chip has nothing to report —
 * and leaves the request queued, so it is only counted.
 */
class InterruptReader(
    private val connection: UsbDeviceConnection,
    private val endpoint: UsbEndpoint,
    private val handleIrq: () -> Unit,
    private val onFatal: (String) -> Unit,
    private val log: (String) -> Unit,
) {
  class Stats {
    val completions = AtomicLong()
    val idlePolls = AtomicLong()
    val errors = AtomicLong()
    val irqRuns = AtomicLong()
    val irqFailures = AtomicLong()
    @Volatile var lastCompletionMs = 0L
    @Volatile var maxGapMs = 0L
    @Volatile var startedMs = 0L
    @Volatile var lastPayload: ByteArray = ByteArray(0)
  }

  val stats = Stats()

  @Volatile private var running = false
  private var thread: Thread? = null
  private var request: UsbRequest? = null
  private val irqPending = AtomicBoolean(false)
  private val irqExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "halow-irq").also { it.isDaemon = true }
  }

  fun start() {
    check(!running) { "already started" }
    running = true
    stats.startedMs = System.currentTimeMillis()
    thread =
        Thread(::loop, "halow-int").also {
          it.isDaemon = true
          it.start()
        }
  }

  fun stop() {
    running = false
    runCatching { request?.cancel() }
    thread?.join(1500)
    irqExecutor.shutdownNow()
    runCatching { request?.close() }
    request = null
  }

  /**
   * Runs on a thread of its own with no one above it: anything thrown here would take the whole
   * app down (it did, with "this request is currently queued"). Whatever happens, it ends as a
   * radio failure the app can recover from.
   */
  private fun loop() {
    try {
      pump()
    } catch (e: Throwable) {
      if (running) fail("interrupt reader stopped: $e") else Unit
    }
  }

  private fun pump() {
    val req = UsbRequest()
    if (!req.initialize(connection, endpoint)) {
      onFatal("UsbRequest.initialize failed for the interrupt endpoint")
      return
    }
    request = req
    val buf = ByteBuffer.allocate(BUFFER_SIZE)
    var consecutiveErrors = 0
    var queued = false

    while (running) {
      if (!queued) {
        buf.clear()
        // After a failed wait the request can still be in flight, and queueing it again throws
        // "this request is currently queued": that is the state we want, so wait on it.
        val ok =
            try {
              req.queue(buf)
            } catch (_: IllegalStateException) {
              true
            }
        if (!ok) {
          stats.errors.incrementAndGet()
          if (++consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
            fail("cannot queue interrupt request")
            return
          }
          Thread.sleep(50)
          continue
        }
        queued = true
      }
      val done: UsbRequest? =
          try {
            connection.requestWait(WAIT_MS)
          } catch (_: TimeoutException) {
            stats.idlePolls.incrementAndGet()
            continue // request is still queued
          } catch (e: Exception) {
            if (running) {
              stats.errors.incrementAndGet()
              fail("requestWait threw: $e")
            }
            return
          }
      if (!running) return
      if (done == null) { // failed or cancelled
        queued = false
        stats.errors.incrementAndGet()
        if (++consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
          fail("interrupt endpoint keeps failing")
          return
        }
        Thread.sleep(50)
        continue
      }
      queued = false
      consecutiveErrors = 0
      val now = System.currentTimeMillis()
      stats.completions.incrementAndGet()
      if (stats.lastCompletionMs != 0L)
          stats.maxGapMs = maxOf(stats.maxGapMs, now - stats.lastCompletionMs)
      stats.lastCompletionMs = now
      stats.lastPayload = buf.array().copyOf(BUFFER_SIZE)
      signalIrq() // re-queue happens at the top of the loop, before the IRQ work runs
    }
  }

  /** Equivalent of queue_work(): a completion arriving while one is pending adds nothing. */
  private fun signalIrq() {
    if (!irqPending.compareAndSet(false, true)) return
    try {
      irqExecutor.execute {
        irqPending.set(false)
        stats.irqRuns.incrementAndGet()
        try {
          handleIrq()
        } catch (e: Exception) {
          // Log the first few only: a yanked cable otherwise produces hundreds in <200 ms.
          if (stats.irqFailures.incrementAndGet() <= MAX_LOGGED_IRQ_FAILURES)
              log("IRQ handler failed: $e")
        }
      }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
      // stopping
    }
  }

  private fun fail(msg: String) {
    running = false
    onFatal(msg)
  }

  companion object {
    /** MORSE_EP_INT_BUFFER_SIZE, usb.c:21 */
    const val BUFFER_SIZE = 8
    private const val WAIT_MS = 1000L
    private const val MAX_CONSECUTIVE_ERRORS = 20
    private const val MAX_LOGGED_IRQ_FAILURES = 5
  }
}
