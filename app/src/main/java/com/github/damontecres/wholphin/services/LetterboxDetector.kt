package com.github.damontecres.wholphin.services

/**
 * Decides from a movie's trickplay thumbnails whether it is scope (~2.35-2.40:1) the whole time.
 *
 * Each thumbnail is checked for black bars at the top and bottom. Dark frames (fades, night scenes,
 * credits) cannot tell bars from picture, so they are ignored.
 */
object LetterboxDetector {
    enum class FrameAspect { WIDE, FULL, UNKNOWN }

    /** Pixels darker than this (0-255 luma) count as black */
    private const val BLACK_LUMA = 32

    /** A row is a bar row when this share of its pixels is black */
    private const val BLACK_ROW_SHARE = 0.97f

    /** Frames whose picture area is darker than this on average are ignored */
    private const val MIN_MEAN_LUMA = 30

    /** Active picture at least this wide counts as scope */
    const val WIDE_ASPECT = 2.2f

    /** Active picture at most this wide counts as full height (16:9, 1.85:1, IMAX 1.90:1) */
    const val FULL_ASPECT = 1.95f

    /**
     * Classifies one thumbnail at ([x0], [y0]) with size [w]×[h] inside an ARGB [pixels] array with row length [stride]
     */
    fun classify(
        pixels: IntArray,
        stride: Int,
        x0: Int,
        y0: Int,
        w: Int,
        h: Int,
    ): FrameAspect {
        if (w <= 0 || h <= 0) return FrameAspect.UNKNOWN
        val rowIsBlack =
            BooleanArray(h) { y ->
                var black = 0
                val base = (y0 + y) * stride + x0
                for (x in 0 until w) {
                    if (luma(pixels[base + x]) < BLACK_LUMA) black++
                }
                black >= w * BLACK_ROW_SHARE
            }
        val top = rowIsBlack.indexOfFirst { !it }.takeIf { it >= 0 } ?: return FrameAspect.UNKNOWN
        val bottom = h - 1 - rowIsBlack.indexOfLast { !it }
        val activeHeight = h - top - bottom
        if (activeHeight < h * 0.3f) return FrameAspect.UNKNOWN

        var sum = 0L
        for (y in top until h - bottom) {
            val base = (y0 + y) * stride + x0
            for (x in 0 until w) sum += luma(pixels[base + x])
        }
        if (sum / (activeHeight.toLong() * w) < MIN_MEAN_LUMA) return FrameAspect.UNKNOWN

        val aspect = w.toFloat() / activeHeight
        return when {
            aspect >= WIDE_ASPECT -> FrameAspect.WIDE
            aspect <= FULL_ASPECT -> FrameAspect.FULL
            else -> FrameAspect.UNKNOWN
        }
    }

    /**
     * Returns true when the movie is scope throughout, false when it has full-height scenes, null when
     * there are too few usable frames to tell. [frames] must be in playback order.
     *
     * Two full-height frames in a row (with the default 10 s trickplay interval, at least ~20 s) or more
     * than 2 % full-height frames mean the movie stays on 16:9, so variable aspect ratio (IMAX) movies do too.
     */
    fun decide(frames: List<FrameAspect>): Boolean? {
        val usable = frames.filter { it != FrameAspect.UNKNOWN }
        if (usable.size < MIN_USABLE_FRAMES) return null
        var fullCount = 0
        var run = 0
        for (frame in usable) {
            if (frame == FrameAspect.FULL) {
                fullCount++
                run++
                if (run >= 2) return false
            } else {
                run = 0
            }
        }
        return fullCount <= usable.size * 0.02f
    }

    const val MIN_USABLE_FRAMES = 20

    private fun luma(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 150 + b * 29) shr 8
    }
}
