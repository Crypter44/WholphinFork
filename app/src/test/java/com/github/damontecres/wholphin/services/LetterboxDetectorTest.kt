package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.services.LetterboxDetector.FrameAspect
import org.junit.Assert.assertEquals
import org.junit.Test

class LetterboxDetectorTest {
    private val black = 0xFF000000.toInt()
    private val grey = 0xFF808080.toInt()
    private val darkGrey = 0xFF101010.toInt()

    /** 320x180 thumbnail with [barHeight] black rows at top and bottom, picture filled with [fill] */
    private fun frame(
        barHeight: Int,
        fill: Int = grey,
    ): IntArray =
        IntArray(320 * 180) { i ->
            val y = i / 320
            if (y < barHeight || y >= 180 - barHeight) black else fill
        }

    private fun classify(pixels: IntArray) = LetterboxDetector.classify(pixels, 320, 0, 0, 320, 180)

    @Test
    fun scopeFrameIsWide() {
        // 2.39:1 in 16:9 is 134 rows of picture, so 23 rows bars each
        assertEquals(FrameAspect.WIDE, classify(frame(23)))
    }

    @Test
    fun fullFrameIsFull() {
        assertEquals(FrameAspect.FULL, classify(frame(0)))
        // 1.85:1 has tiny bars
        assertEquals(FrameAspect.FULL, classify(frame(3)))
    }

    @Test
    fun darkOrBlackFramesAreUnknown() {
        assertEquals(FrameAspect.UNKNOWN, classify(frame(0, darkGrey)))
        assertEquals(FrameAspect.UNKNOWN, classify(IntArray(320 * 180) { black }))
    }

    @Test
    fun thumbnailInsideSheet() {
        // Second tile of a 2x1 sheet, first tile is full height
        val sheet = IntArray(640 * 180)
        val wide = frame(23)
        val full = frame(0)
        for (y in 0 until 180) {
            for (x in 0 until 320) {
                sheet[y * 640 + x] = full[y * 320 + x]
                sheet[y * 640 + 320 + x] = wide[y * 320 + x]
            }
        }
        assertEquals(FrameAspect.FULL, LetterboxDetector.classify(sheet, 640, 0, 0, 320, 180))
        assertEquals(FrameAspect.WIDE, LetterboxDetector.classify(sheet, 640, 320, 0, 320, 180))
    }

    @Test
    fun decide() {
        val wide = List(100) { FrameAspect.WIDE }
        assertEquals(true, LetterboxDetector.decide(wide))
        // Unknown frames between do not matter
        assertEquals(true, LetterboxDetector.decide(wide + List(50) { FrameAspect.UNKNOWN }))
        // A single stray full frame is tolerated
        assertEquals(true, LetterboxDetector.decide(wide.take(50) + FrameAspect.FULL + wide.take(50)))
        // A full-height scene of two frames in a row (IMAX sequence) keeps 16:9
        assertEquals(
            false,
            LetterboxDetector.decide(wide.take(50) + FrameAspect.FULL + FrameAspect.FULL + wide.take(50)),
        )
        // Many scattered full frames keep 16:9
        assertEquals(
            false,
            LetterboxDetector.decide(List(100) { if (it % 10 == 0) FrameAspect.FULL else FrameAspect.WIDE }),
        )
        assertEquals(false, LetterboxDetector.decide(List(100) { FrameAspect.FULL }))
        // Too few usable frames
        assertEquals(null, LetterboxDetector.decide(List(10) { FrameAspect.WIDE }))
    }
}
