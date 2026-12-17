/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

// PresentationPacer - Evenly paced presentation for the live preview
//
// Frames reach the phone with uneven delay (keyframes crossing the Bluetooth link are the slowest),
// so rendering each one as soon as it decodes turns that jitter into visible stutter. The pacer
// gives every frame a presentation slot at `pts + floor + delay`, where the floor is the best-case
// arrival latency seen recently. A deadline rather than a fixed delay: early frames wait longer and
// late ones less, which removes the jitter instead of shifting it.
//
// The delay adapts to the link: enough to cover the latest arrival and the slowest decode seen
// recently, plus the compositor's lead. The worst case rather than a percentile, because the frames
// that need the delay most are keyframes, and they are too rare for any percentile to include. It
// rises quickly when frames start missing their slots and
// falls slowly once the link calms down, so a single slow keyframe does not set the latency for
// good and a short calm stretch does not bring the stutter back.
//
// Below 5fps frames are not paced at all: each one stays on screen for long enough that its
// arrival jitter does not show, and holding it back would only add latency.

package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.roundToLong

class PresentationPacer {

  companion object {
    // How far ahead of its slot a decoded frame is handed to the display. The compositor latches a
    // buffer a couple of vsyncs before showing it; this covers that plus timer slop.
    private const val COMPOSITOR_LEAD_MS = 50L

    private const val INITIAL_DELAY_MS = 200.0
    private const val MIN_DELAY_MS = 100.0
    private const val MAX_DELAY_MS = 350.0

    // Delay changes shift every slot after them, so they are rate limited rather than stepped.
    private const val DELAY_RAISE_MS_PER_S = 100.0
    private const val DELAY_LOWER_MS_PER_S = 30.0
    private const val FLOOR_RISE_MS_PER_S = 30.0

    // Frames further apart than this render as soon as they decode. Sits between 7fps (143ms),
    // which is paced, and 2fps (500ms), which is not.
    private const val MAX_PACED_FRAME_INTERVAL_MS = 200L
    // The frame interval is the median gap over this many recent frames, so one lost frame does
    // not switch pacing off.
    private const val FRAME_INTERVAL_SAMPLES = 9

    // A frame this far from the floor means the timestamps jumped, not that the link slowed.
    private const val MAX_DRIFT_MS = 2_000L

    // Frames the decoder drops never come out, so their queue times are forgotten past this many.
    private const val MAX_FRAMES_IN_DECODER = 32

    private const val NANOS_PER_MS = 1_000_000L
  }

  private val floorWindow = SampleWindow()
  private val latenessWindow = SampleWindow()
  private val decodeWindow = SampleWindow()

  private var floorMs: Double? = null
  private var delayMs = INITIAL_DELAY_MS
  private var lastAdaptMs: Long? = null
  private var lastPresentationTimeUs: Long? = null
  private val frameIntervalsMs = ArrayDeque<Long>()
  private var frameIntervalMs: Long? = null

  // When each frame still inside the decoder was queued, by presentation time, oldest first.
  private val queuedAtMs =
      object : LinkedHashMap<Long, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>): Boolean =
            size > MAX_FRAMES_IN_DECODER
      }

  /** Records the arrival of a frame, which keeps the floor and delay current. */
  @Synchronized
  fun onFrameArrived(presentationTimeUs: Long) {
    val nowMs = SystemClock.elapsedRealtime()
    val latencyMs = nowMs - presentationTimeUs / 1000
    val currentFloorMs = floorMs
    if (currentFloorMs != null && abs(latencyMs - currentFloorMs) > MAX_DRIFT_MS) {
      floorWindow.clear()
      floorMs = null
      lastPresentationTimeUs = null
    }
    updateFrameInterval(presentationTimeUs)
    val elapsedS = lastAdaptMs?.let { (nowMs - it) / 1000.0 } ?: 0.0
    lastAdaptMs = nowMs

    floorWindow.add(latencyMs, nowMs)
    updateFloor(elapsedS)
    val latenessMs = latencyMs - (floorMs ?: latencyMs.toDouble())
    latenessWindow.add(latenessMs.roundToLong(), nowMs)
    updateDelay(elapsedS)
  }

  /**
   * Records a frame entering the decoder. A frame split across several slices is queued once per
   * slice; its decode starts at the first.
   */
  @Synchronized
  fun onFrameQueued(presentationTimeUs: Long) {
    queuedAtMs.putIfAbsent(presentationTimeUs, SystemClock.elapsedRealtime())
  }

  /** Records a frame leaving the decoder, which measures how long it took to decode. */
  @Synchronized
  fun onFrameDecoded(presentationTimeUs: Long) {
    val queuedAt = queuedAtMs.remove(presentationTimeUs) ?: return
    val nowMs = SystemClock.elapsedRealtime()
    decodeWindow.add(nowMs - queuedAt, nowMs)
  }

  /**
   * Milliseconds to hold a decoded frame before handing it to the display, or null to hand it over
   * now. Capped at the largest delay, since a longer hold can only come from a frame queued before
   * the timestamps jumped back and the floor was re-measured.
   */
  @Synchronized
  fun releaseDelayMs(presentationTimeUs: Long): Long? {
    val slotMs = slotMs(presentationTimeUs) ?: return null
    return (slotMs - COMPOSITOR_LEAD_MS - SystemClock.elapsedRealtime()).coerceIn(
        0L,
        MAX_DELAY_MS.toLong(),
    )
  }

  /**
   * The [System.nanoTime] instant to pass to `MediaCodec.releaseOutputBuffer` for a decoded frame,
   * or null to render it immediately. A slot already passed renders at once, so a late frame costs
   * one late frame and nothing more: every slot comes from its own timestamp.
   */
  @Synchronized
  fun renderTimeNs(presentationTimeUs: Long): Long? {
    val slotMs = slotMs(presentationTimeUs) ?: return null
    val untilSlotMs = slotMs - SystemClock.elapsedRealtime()
    // releaseOutputBuffer times against the monotonic clock, arrivals against boot time.
    return System.nanoTime() + untilSlotMs.coerceIn(0L, MAX_DELAY_MS.toLong()) * NANOS_PER_MS
  }

  @Synchronized
  fun reset() {
    floorWindow.clear()
    latenessWindow.clear()
    decodeWindow.clear()
    floorMs = null
    delayMs = INITIAL_DELAY_MS
    lastAdaptMs = null
    lastPresentationTimeUs = null
    frameIntervalsMs.clear()
    frameIntervalMs = null
    queuedAtMs.clear()
  }

  /**
   * The floor is the minimum latency rather than the mean: the frame that waited for nothing is the
   * only arrival that measures the clock offset instead of the clock offset plus a queue. A lower
   * arrival proves the floor is at least that low, so it is taken at once; a rising minimum only
   * means the old one aged out, which is soft evidence and gets slewed. The slew still lets the
   * floor follow the two clocks drifting apart.
   */
  private fun updateFloor(elapsedS: Double) {
    val measured = floorWindow.min()?.toDouble() ?: return
    val current = floorMs
    floorMs =
        when {
          current == null || measured < current -> measured
          else -> minOf(measured, current + FLOOR_RISE_MS_PER_S * elapsedS)
        }
  }

  private fun updateDelay(elapsedS: Double) {
    val latenessMs = latenessWindow.max() ?: return
    val decodeMs = decodeWindow.max() ?: 0L
    val target =
        (latenessMs + decodeMs + COMPOSITOR_LEAD_MS).toDouble().coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
    delayMs =
        if (target > delayMs) minOf(target, delayMs + DELAY_RAISE_MS_PER_S * elapsedS)
        else maxOf(target, delayMs - DELAY_LOWER_MS_PER_S * elapsedS)
  }

  private fun updateFrameInterval(presentationTimeUs: Long) {
    val intervalMs = lastPresentationTimeUs?.let { (presentationTimeUs - it) / 1000 }
    lastPresentationTimeUs = presentationTimeUs
    if (intervalMs == null || intervalMs <= 0) return
    frameIntervalsMs.addLast(intervalMs)
    if (frameIntervalsMs.size > FRAME_INTERVAL_SAMPLES) frameIntervalsMs.removeFirst()
    frameIntervalMs = frameIntervalsMs.sorted()[frameIntervalsMs.size / 2]
  }

  private fun isPaced(): Boolean =
      frameIntervalMs?.let { it <= MAX_PACED_FRAME_INTERVAL_MS } ?: false

  private fun slotMs(presentationTimeUs: Long): Long? {
    if (!isPaced()) return null
    val floor = floorMs ?: return null
    return presentationTimeUs / 1000 + (floor + delayMs).roundToLong()
  }
}

/** The samples of the last [WINDOW_MS]. */
private class SampleWindow {

  companion object {
    private const val WINDOW_MS = 10_000L
  }

  private class Sample(val atMs: Long, val value: Long)

  private val samples = ArrayDeque<Sample>()

  fun add(value: Long, atMs: Long) {
    samples.addLast(Sample(atMs, value))
    while (samples.first().atMs < atMs - WINDOW_MS) {
      samples.removeFirst()
    }
  }

  fun min(): Long? = samples.minOfOrNull { it.value }

  fun max(): Long? = samples.maxOfOrNull { it.value }

  fun clear() {
    samples.clear()
  }
}
