package com.github.damontecres.wholphin.services

import org.junit.Assert.assertEquals
import org.junit.Test

class LetterboxDetectorTest {
    /** Rows of a 320x180 frame with black (or [bar]) rows at top and bottom and picture of brightness [luma] */
    private fun frame(
        top: Int,
        bottom: Int = top,
        luma: Int = 128,
        bar: Int = 0,
    ) = IntArray(180) { if (it < top || it >= 180 - bottom) bar else luma }

    private fun decide(
        frames: List<IntArray>,
        dense: Boolean = true,
    ) = LetterboxDetector.decide(frames, 320, dense)

    private val scope = List(100) { frame(23) }

    @Test
    fun profileReadsOneThumbnailOfASheet() {
        // Second tile of a 2x1 sheet has bars and a small logo in the top bar, the first is full height
        val black = 0xFF000000.toInt()
        val grey = 0xFF808080.toInt()
        val sheet =
            IntArray(640 * 180) {
                val x = it % 640
                val y = it / 640
                if (x < 320 || y in 23 until 157 || (y < 10 && x >= 620)) grey else black
            }
        assertEquals(List(180) { 128 }, LetterboxDetector.profile(sheet, 640, 0, 0, 320, 180).toList())
        assertEquals(frame(23).toList(), LetterboxDetector.profile(sheet, 640, 320, 0, 320, 180).toList())
    }

    @Test
    fun aspects() {
        assertEquals(true, decide(scope))
        // 2.35:1
        assertEquals(true, decide(List(100) { frame(22) }))
        // 2.20:1, 2.00:1, 1.85:1, 16:9
        listOf(17, 10, 3, 0).forEach { assertEquals(false, decide(List(100) { _ -> frame(it) })) }
    }

    @Test
    fun darkMovies() {
        // Dark picture is still distinguishable from the bars
        assertEquals(true, decide(List(100) { frame(23, luma = 14) }))
        // Grey bars as in untonemapped HDR
        assertEquals(true, decide(List(100) { frame(23, bar = 36) }))
        // Full-height night scenes end anywhere, these are no bars
        assertEquals(null, decide(List(100) { frame(20 + it % 37, 20 + it * 7 % 41) }))
        // Black frames say nothing
        assertEquals(true, decide(scope + List(200) { frame(0, luma = 0) }))
        assertEquals(null, decide(List(200) { frame(0, luma = 0) }))
    }

    @Test
    fun tallerScenes() {
        val open = frame(0)
        // Two in a row (IMAX sequence) keep 16:9, also with IMAX 1.90:1
        assertEquals(false, decide(scope.take(50) + open + open + scope))
        assertEquals(false, decide(scope.take(50) + frame(6) + frame(6) + scope))
        // Many scattered ones too
        assertEquals(false, decide(List(100) { if (it % 10 == 0) open else frame(23) }))
        // A single stray one is ignored if frames are dense, but not if they are minutes apart
        assertEquals(true, decide(scope.take(50) + open + scope))
        assertEquals(false, decide(scope.take(50) + open + scope, dense = false))
    }

    @Test
    fun subtitlesInTheBar() {
        assertEquals(true, decide(List(100) { if (it % 3 == 0) frame(23, 5) else frame(23) }))
    }

    @Test
    fun scrollingCreditsAreIgnored() {
        val credits = List(20) { i -> IntArray(180) { if ((it + i) % 10 < 4) 240 else 0 } }
        assertEquals(true, decide(scope + credits))
        assertEquals(true, decide(scope + credits, dense = false))
    }

    @Test
    fun tooFewFrames() {
        assertEquals(null, decide(emptyList()))
        assertEquals(null, decide(scope.take(10)))
    }
}
