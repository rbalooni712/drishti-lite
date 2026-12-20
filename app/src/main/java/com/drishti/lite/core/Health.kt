package com.drishti.lite.core

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Where the time actually goes.
 *
 * This exists because the hang has survived several rounds of fixes aimed at
 * causes found by reading code: the recomposition storm, the control-mutex
 * contention in the liveness probe, the GNSS alert loop. Each was a real
 * defect and none of them was the whole answer, which means the remaining
 * cause is somewhere nobody has measured.
 *
 * The question this settles in one reading is WHICH SIDE stalls:
 *
 *  - frames produced per second falls, UI redraws tracks it      -> the radio,
 *    the USB link or the sweep loop. Look at the native side.
 *  - frames produced holds steady, UI redraws falls behind       -> rendering
 *    or the main thread. Look at Compose.
 *  - both hold steady and it still feels stuck                   -> whatever
 *    is freezing is not the spectrum path at all.
 *
 * Those three need completely different fixes, and without this they look
 * identical from the outside.
 *
 * Every counter is a plain atomic; the cost is a few nanoseconds per frame.
 */
object Health {

    private val produced = AtomicLong(0)
    private val drawn = AtomicLong(0)

    private val lastProducedMs = AtomicLong(0)
    private val worstGapMs = AtomicLong(0)

    /** Rolling sum and count of how long the detector takes, in microseconds. */
    private val detectorUs = AtomicLong(0)
    private val detectorN = AtomicInteger(0)
    private val detectorWorstUs = AtomicLong(0)

    private val windowStartMs = AtomicLong(0)
    private val windowProduced = AtomicLong(0)
    private val windowDrawn = AtomicLong(0)

    @Volatile var producedPerSec: Float = 0f; private set
    @Volatile var drawnPerSec: Float = 0f; private set

    /** Called once per sweep frame, on the producer side. */
    fun frameProduced(nowMs: Long) {
        produced.incrementAndGet()
        windowProduced.incrementAndGet()
        val prev = lastProducedMs.getAndSet(nowMs)
        if (prev != 0L) {
            val gap = nowMs - prev
            // The longest a frame has ever been late. A stall shows up here
            // even if it happened once, minutes ago, which is exactly what is
            // needed for something intermittent.
            while (true) {
                val cur = worstGapMs.get()
                if (gap <= cur || worstGapMs.compareAndSet(cur, gap)) break
            }
        }
        tick(nowMs)
    }

    /** Called when the spectrum pane actually redraws. */
    fun frameDrawn() {
        drawn.incrementAndGet()
        windowDrawn.incrementAndGet()
    }

    /** How long the detector took for one frame. */
    fun detector(micros: Long) {
        detectorUs.addAndGet(micros)
        detectorN.incrementAndGet()
        while (true) {
            val cur = detectorWorstUs.get()
            if (micros <= cur || detectorWorstUs.compareAndSet(cur, micros)) break
        }
    }

    private fun tick(nowMs: Long) {
        val start = windowStartMs.get()
        if (start == 0L) { windowStartMs.set(nowMs); return }
        val elapsed = nowMs - start
        if (elapsed < WINDOW_MS) return
        if (!windowStartMs.compareAndSet(start, nowMs)) return
        val secs = elapsed / 1000f
        producedPerSec = windowProduced.getAndSet(0) / secs
        drawnPerSec = windowDrawn.getAndSet(0) / secs
    }

    /** One line for the diagnostics panel. */
    fun line(): String {
        val n = detectorN.get()
        val mean = if (n == 0) 0L else detectorUs.get() / n
        return "frames %.1f/s made · %.1f/s drawn · worst gap %d ms · detector %d us avg, %d us worst"
            .format(
                producedPerSec, drawnPerSec, worstGapMs.get(),
                mean, detectorWorstUs.get(),
            )
    }

    /** Forget the worst-case marks, so a stall can be attributed to a change. */
    fun reset() {
        worstGapMs.set(0)
        detectorWorstUs.set(0)
        detectorUs.set(0)
        detectorN.set(0)
        lastProducedMs.set(0)
    }

    private const val WINDOW_MS = 2_000L
}
