package com.github.damontecres.wholphin.services

/**
 * Decides from still frames of a movie whether it is scope (~2.35-2.40:1) the whole time.
 *
 * Each frame is reduced to a brightness profile of its rows ([profile]). [decide] then looks at the whole
 * movie: black bars are at the same place in every frame, while dark scenes start and end anywhere. That
 * works for dark movies and for bars that are not perfectly black (HDR, analog masters).
 */
object LetterboxDetector {
    /** Active picture at least this wide counts as scope. 2.20:1 (70 mm) does not, it would be cropped by the lens memory */
    const val WIDE_ASPECT = 2.25f

    /** A frame showing picture above and below the bars of this aspect is a taller scene (IMAX 1.90:1, 16:9) */
    private const val OPEN_ASPECT = 2.15f

    private const val MIN_USABLE_FRAMES = 20

    /** Share of a row that has to be brighter than the bars, so small logos and noise do not count as picture */
    private const val LIT_SHARE = 0.10f

    /** Bars are never brighter than this (0-255) */
    private const val MAX_BAR_LUMA = 48

    /** Picture has to be this much brighter than the bars */
    private const val CONTRAST = 10

    /** Share of the rows between the edges that have to be lit for a frame to count as picture */
    private const val FILLED_SHARE = 0.75f

    /** Share of the frames that must have their edges at the same rows, dark full-height movies do not */
    private const val CONSISTENT_SHARE = 0.4f
    private const val EDGE_TOLERANCE = 2

    /** Single taller frames (logos, inserts, broken thumbnails) up to this share are tolerated in dense frames */
    private const val STRAY_SHARE = 0.02f

    /**
     * Brightness (0-255) of each row that [LIT_SHARE] of its pixels reach, for the frame at ([x0], [y0]) with
     * size [w]×[h] inside an ARGB [pixels] array with row length [stride]
     */
    fun profile(
        pixels: IntArray,
        stride: Int,
        x0: Int,
        y0: Int,
        w: Int,
        h: Int,
    ): IntArray {
        val histogram = IntArray(256)
        val needed = (w * LIT_SHARE).toInt().coerceAtLeast(1)
        return IntArray(h) { y ->
            histogram.fill(0)
            val base = (y0 + y) * stride + x0
            for (x in 0 until w) histogram[luma(pixels[base + x])]++
            var count = 0
            var value = 255
            while (value > 0) {
                count += histogram[value]
                if (count >= needed) break
                value--
            }
            value
        }
    }

    /**
     * Returns true when the movie is scope throughout, false when it is not or has taller scenes, null when
     * there are too few usable frames to tell.
     *
     * @param profiles row profiles in playback order, all with the same height
     * @param width frame width in pixels
     * @param dense true if the frames are only seconds apart (trickplay). Then a taller scene shows up in
     * several frames in a row and single ones are ignored. Otherwise one taller frame is enough for false.
     */
    fun decide(
        profiles: List<IntArray>,
        width: Int,
        dense: Boolean,
    ): Boolean? {
        val height = profiles.firstOrNull()?.size ?: return null
        val threshold = barLuma(profiles) + CONTRAST

        val tops = ArrayList<Int>(profiles.size)
        val bottoms = ArrayList<Int>(profiles.size)
        // Bars smaller than this on both sides mean a taller scene
        val openBar = (height - width / OPEN_ASPECT) / 2
        var open = 0
        var previousOpen = false
        for (rows in profiles) {
            val top = rows.indexOfFirst { it > threshold }
            if (top < 0) continue
            val bottom = height - 1 - rows.indexOfLast { it > threshold }
            if (height - top - bottom < height * 0.3f) continue
            // Text on black (credits, title cards) has dark rows between its lines and says nothing about the bars
            val lit = (top until height - bottom).count { rows[it] > threshold }
            if (lit < (height - top - bottom) * FILLED_SHARE) continue
            tops.add(top)
            bottoms.add(bottom)
            // Subtitles in a bar only open one side
            val isOpen = top < openBar && bottom < openBar
            if (isOpen) {
                open++
                if (dense && previousOpen) return false
            }
            previousOpen = isOpen
        }
        if (tops.size < MIN_USABLE_FRAMES) return null
        if (open > if (dense) tops.size * STRAY_SHARE else 0f) return false

        val top = mostCommon(tops)
        val bottom = mostCommon(bottoms)
        val consistent = { edges: List<Int>, edge: Int ->
            edges.count { it in edge - EDGE_TOLERANCE..edge + EDGE_TOLERANCE } >= edges.size * CONSISTENT_SHARE
        }
        if (!consistent(tops, top) || !consistent(bottoms, bottom)) return null
        return width.toFloat() / (height - top - bottom) >= WIDE_ASPECT
    }

    /** Typical brightness of the outermost rows, which is the bars' if there are any */
    private fun barLuma(profiles: List<IntArray>): Int {
        val edges = profiles.flatMap { listOf(it[1.coerceAtMost(it.lastIndex)], it[(it.size - 2).coerceAtLeast(0)]) }.sorted()
        return edges[edges.size / 2].coerceAtMost(MAX_BAR_LUMA)
    }

    private fun mostCommon(edges: List<Int>): Int = edges.groupingBy { it }.eachCount().maxBy { it.value }.key

    private fun luma(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 150 + b * 29) shr 8
    }
}
