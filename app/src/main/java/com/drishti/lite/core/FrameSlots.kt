package com.drishti.lite.core

/**
 * Which of two buffers the next decoded picture goes into.
 *
 * A colour feed is double-buffered: the poll thread fills one picture while the
 * UI is still drawing the one published before it, so a frame is never read
 * while it is being written. Before this existed the decoder's single raw
 * buffer was published straight to Compose, which converted it on another
 * thread - a drawn frame could be the top of one picture and the bottom of the
 * next.
 *
 * Kept apart from [VideoWatch] and free of imports on purpose: the allocator is
 * injected, so the alternation and the reallocation rules can be tested on the
 * host without an Android runtime. VideoWatch passes Bitmap.createBitmap; the
 * test passes a counter.
 *
 * Not thread safe, and does not need to be: one poll coroutine owns it.
 */
internal class FrameSlots<T : Any>(private val alloc: (Int, Int) -> T) {

    private val slots = arrayOfNulls<Any>(2)
    private var idx = 0
    private var w = 0
    private var h = 0

    /** How many buffers have been allocated. Steady state must not move this. */
    var allocations: Int = 0
        private set

    /**
     * The buffer to write a [width] x [height] picture into.
     *
     * Both slots are dropped when the size changes, because NTSC 720x484 and
     * PAL 720x576 differ and the decoder only settles on one after a field or
     * two - a size change mid-stream is normal, not an error. Each slot is then
     * allocated once, lazily, so steady state allocates nothing.
     */
    @Suppress("UNCHECKED_CAST")
    fun next(width: Int, height: Int): T {
        if (w != width || h != height) {
            slots[0] = null
            slots[1] = null
            w = width
            h = height
        }
        val existing = slots[idx]
        val target = if (existing != null) {
            existing as T
        } else {
            alloc(width, height).also {
                slots[idx] = it
                allocations++
            }
        }
        idx = 1 - idx
        return target
    }
}
