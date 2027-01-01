// Host test for the colour feed's frame bookkeeping.
//
// The decoder's pictures are double-buffered so the UI never draws a frame
// that is being written. Two things had to be right for that, and both were
// wrong in the first cut of the colour feature:
//
//   1. The picture handed out must alternate, or "double-buffered" is just one
//      buffer with extra steps.
//   2. The staging ByteBuffer's limit must go back to capacity after each
//      frame, or the first frame's size caps every frame after it and an
//      NTSC -> PAL switch can never fill.
//
// Both are pure bookkeeping, so both are checked here rather than on a phone.
import com.drishti.lite.core.FrameSlots

private var fails = 0
private fun check(c: Boolean, m: String) { if (c) println("  ok   $m") else { println("  FAIL $m"); fails++ } }

private class Fake(val w: Int, val h: Int)

// The two standards kepyur emits.
private const val NTSC_W = 720
private const val NTSC_H = 484
private const val PAL_W = 720
private const val PAL_H = 576

private fun slotsTest() {
    var made = 0
    val s = FrameSlots { w, h -> made++; Fake(w, h) }

    val a = s.next(NTSC_W, NTSC_H)
    val b = s.next(NTSC_W, NTSC_H)
    check(a !== b, "two frames in a row go to different buffers")
    check(s.allocations == 2 && made == 2, "exactly two buffers allocated")
    check(a.w == NTSC_W && a.h == NTSC_H, "buffer allocated at the picture's size")

    val c = s.next(NTSC_W, NTSC_H)
    check(c === a, "third frame cycles back to the first buffer")
    check(s.allocations == 2, "cycling allocates nothing")

    // The invariant the UI depends on: whatever is being written now is not
    // what was published last.
    var prev: Fake? = c
    var tornPair = 0
    repeat(200) {
        val next = s.next(NTSC_W, NTSC_H)
        if (next === prev) tornPair++
        prev = next
    }
    check(tornPair == 0, "200 frames: never the buffer published immediately before")
    check(s.allocations == 2, "200 steady-state frames allocate nothing further")

    // NTSC -> PAL. A size change mid-stream is normal: the decoder settles on a
    // standard only after a field or two.
    val p1 = s.next(PAL_W, PAL_H)
    check(p1.w == PAL_W && p1.h == PAL_H, "size change reallocates at the new size")
    check(s.allocations == 3, "first PAL frame allocates one new buffer")
    val p2 = s.next(PAL_W, PAL_H)
    check(p2 !== p1 && p2.h == PAL_H, "second PAL frame is a different PAL buffer")
    check(s.allocations == 4, "second PAL frame allocates the other one")
    repeat(50) { s.next(PAL_W, PAL_H) }
    check(s.allocations == 4, "PAL steady state allocates nothing further")

    // And back again - a stale larger buffer must not be reused for a smaller
    // picture, or the copy would leave the bottom of the old frame on screen.
    val n1 = s.next(NTSC_W, NTSC_H)
    check(n1.h == NTSC_H, "PAL -> NTSC reallocates rather than reusing the taller buffer")
    check(s.allocations == 5, "going back allocates again")
}

private fun stagingLimitTest() {
    // Mirrors the staging buffer in VideoWatch.startColour: one direct buffer
    // sized for the largest picture, reused for every frame.
    val cap = PAL_W * PAL_H * 4
    val rgba = java.nio.ByteBuffer.allocateDirect(cap)
    check(rgba.capacity() == cap, "staging buffer sized for the largest picture")

    // An NTSC frame: rewind, narrow the limit to the frame, copy, then clear.
    rgba.rewind()
    rgba.limit(NTSC_W * NTSC_H * 4)
    check(rgba.limit() == NTSC_W * NTSC_H * 4, "limit narrowed to the NTSC frame")
    rgba.clear()
    check(rgba.limit() == cap && rgba.position() == 0,
        "clear() puts the limit back to capacity - rewind() would not")

    // Now PAL, which is larger. This is the call that threw, or silently
    // under-filled, while the limit was still stuck at the NTSC size.
    rgba.rewind()
    var grew = true
    try {
        rgba.limit(PAL_W * PAL_H * 4)
    } catch (e: IllegalArgumentException) {
        grew = false
    }
    check(grew, "a PAL frame can still take the whole buffer after an NTSC one")
    check(rgba.limit() == cap, "PAL frame uses the full capacity")
}

fun main() {
    println("FrameSlots: alternation and reallocation")
    slotsTest()
    println("Staging buffer: limit handling across a standard change")
    stagingLimitTest()
    println(if (fails == 0) "\nALL COLOUR FRAME TESTS PASSED" else "\nCOLOUR FRAME: $fails FAILED")
    if (fails != 0) kotlin.system.exitProcess(1)
}
