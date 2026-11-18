package com.github.damontecres.wholphin.services

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * "House lights down": the panels first glow warm amber like the lights in a cinema hall, then go dark
 * from the outer edges inwards, as if the curtain closes in front of them. The panels in the middle
 * stay lit longest and fade out through a dark red ember.
 *
 * Builds Nanoleaf `custom` animData (version 1): `numPanels; panelId numFrames R G B W T ...`, where T is
 * the transition time to that frame in tenths of a second.
 */
object NanoleafAnimation {
    data class Panel(
        val id: Int,
        val x: Int,
        val y: Int,
    )

    private const val FADE_IN = 8
    private const val HOLD = 4

    /** Time between the outermost and the innermost panel going dark */
    private const val WAVE = 25
    private const val TO_EMBER = 5
    private const val TO_BLACK = 8

    /** Share of the panels nearest the middle that keep the ember a bit longer */
    private const val EMBER_SHARE = 0.25f
    private const val EMBER_HOLD = 6

    private val AMBER = intArrayOf(255, 120, 20)
    private val EMBER = intArrayOf(140, 18, 0)

    fun houseLightsDown(panels: List<Panel>): String {
        if (panels.isEmpty()) return "0"
        val cx = (panels.minOf { it.x } + panels.maxOf { it.x }) / 2f
        val maxDx = panels.maxOf { abs(it.x - cx) }.coerceAtLeast(1f)
        val emberLimit = maxDx * EMBER_SHARE
        val sb = StringBuilder().append(panels.size)
        for (p in panels) {
            val dx = abs(p.x - cx)
            val delay = (WAVE * (1 - dx / maxDx)).roundToInt()
            val emberHold = if (dx <= emberLimit) EMBER_HOLD else 0
            sb.append(' ').append(p.id).append(' ').append(5)
            frame(sb, AMBER, FADE_IN)
            frame(sb, AMBER, HOLD + delay)
            frame(sb, EMBER, TO_EMBER)
            frame(sb, EMBER, 1 + emberHold)
            frame(sb, intArrayOf(0, 0, 0), TO_BLACK)
        }
        return sb.toString()
    }

    /** Length of [houseLightsDown] in milliseconds */
    const val DURATION_MS = (FADE_IN + HOLD + WAVE + TO_EMBER + 1 + EMBER_HOLD + TO_BLACK) * 100L

    private fun frame(
        sb: StringBuilder,
        rgb: IntArray,
        time: Int,
    ) {
        sb
            .append(' ')
            .append(rgb[0])
            .append(' ')
            .append(rgb[1])
            .append(' ')
            .append(rgb[2])
            .append(" 0 ")
            .append(time)
    }
}
