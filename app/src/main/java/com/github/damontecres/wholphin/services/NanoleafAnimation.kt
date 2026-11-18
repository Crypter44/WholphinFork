package com.github.damontecres.wholphin.services

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Nanoleaf `custom` animData (version 1): `numPanels; panelId numFrames R G B W T ...`, where T is the
 * transition time to that frame in tenths of a second.
 */
object NanoleafAnimation {
    data class Panel(
        val id: Int,
        val x: Int,
        val y: Int,
    )

    private val BLACK = intArrayOf(0, 0, 0)
    private val WHITE = intArrayOf(255, 255, 255)
    private val AMBER = intArrayOf(255, 120, 20)
    private val EMBER = intArrayOf(140, 18, 0)

    /** Short, glaring white flash on all panels, then black: "here we go" */
    fun flash(panels: List<Panel>): String =
        build(panels) { _, sb ->
            frame(sb, WHITE, 0)
            frame(sb, WHITE, FLASH_HOLD)
            frame(sb, BLACK, FLASH_FADE)
        }

    private const val FLASH_HOLD = 1
    private const val FLASH_FADE = 3
    const val FLASH_MS = (FLASH_HOLD + FLASH_FADE) * 100L

    /**
     * House lights up for the credits: starts black, the middle begins to glow dark red, and the warm amber
     * spreads outwards slowly.
     */
    fun houseLightsUp(panels: List<Panel>): String {
        val dist = distanceFromMiddle(panels)
        return build(panels) { p, sb ->
            frame(sb, BLACK, 0)
            frame(sb, BLACK, 1 + (UP_WAVE * dist.getValue(p.id)).roundToInt())
            frame(sb, EMBER, UP_TO_EMBER)
            frame(sb, AMBER, UP_TO_AMBER)
        }
    }

    private const val UP_WAVE = 40
    private const val UP_TO_EMBER = 20
    private const val UP_TO_AMBER = 33
    const val LIGHTS_UP_MS = (1 + UP_WAVE + UP_TO_EMBER + UP_TO_AMBER) * 100L

    /**
     * Static colors like Wholphin's dynamic backdrop: [topLeft], [topRight] and [bottomRight] (RGB, null if
     * missing) are spread over the panels by position and brightened to full power. Fades in over [time].
     * Returns null if there is no color at all.
     */
    fun ambient(
        panels: List<Panel>,
        topLeft: Int?,
        topRight: Int?,
        bottomRight: Int?,
        time: Int,
    ): String? {
        val corners =
            listOfNotNull(
                topLeft?.let { Triple(0f, 0f, it) },
                topRight?.let { Triple(1f, 0f, it) },
                bottomRight?.let { Triple(1f, 1f, it) },
            )
        if (corners.isEmpty()) return null
        val minX = panels.minOfOrNull { it.x } ?: 0
        val minY = panels.minOfOrNull { it.y } ?: 0
        val rangeX = ((panels.maxOfOrNull { it.x } ?: 0) - minX).coerceAtLeast(1).toFloat()
        val rangeY = ((panels.maxOfOrNull { it.y } ?: 0) - minY).coerceAtLeast(1).toFloat()
        return build(panels) { p, sb ->
            val u = (p.x - minX) / rangeX
            // Nanoleaf y grows upwards, screen y downwards
            val v = 1 - (p.y - minY) / rangeY
            var r = 0f
            var g = 0f
            var b = 0f
            var sum = 0f
            for ((cx, cy, rgb) in corners) {
                val d2 = (u - cx) * (u - cx) + (v - cy) * (v - cy)
                val w = 1 / (d2 * d2 + 0.01f)
                r += w * ((rgb shr 16) and 0xFF)
                g += w * ((rgb shr 8) and 0xFF)
                b += w * (rgb and 0xFF)
                sum += w
            }
            frame(sb, fullPower(r / sum, g / sum, b / sum), time)
        }
    }

    /** All panels in one [rgb] color, fading in over [time] */
    fun solid(
        panels: List<Panel>,
        rgb: IntArray,
        time: Int,
    ): String = build(panels) { _, sb -> frame(sb, rgb, time) }

    /** Soft warm white for pages without backdrop colors */
    val NEUTRAL_WARM = intArrayOf(255, 170, 90)

    /** Scales a color so its brightest channel is 255, keeping hue and saturation */
    internal fun fullPower(
        r: Float,
        g: Float,
        b: Float,
    ): IntArray {
        val max = maxOf(r, g, b)
        if (max < 1f) return intArrayOf(255, 255, 255)
        val s = 255f / max
        return intArrayOf((r * s).roundToInt(), (g * s).roundToInt(), (b * s).roundToInt())
    }

    /** 0 for the panel(s) in the horizontal middle, 1 for the outermost */
    private fun distanceFromMiddle(panels: List<Panel>): Map<Int, Float> {
        if (panels.isEmpty()) return emptyMap()
        val cx = (panels.minOf { it.x } + panels.maxOf { it.x }) / 2f
        val maxDx = panels.maxOf { abs(it.x - cx) }.coerceAtLeast(1f)
        return panels.associate { it.id to abs(it.x - cx) / maxDx }
    }

    private fun build(
        panels: List<Panel>,
        frames: (Panel, StringBuilder) -> Unit,
    ): String {
        val sb = StringBuilder().append(panels.size)
        for (p in panels) {
            val panel = StringBuilder()
            frames(p, panel)
            val count = panel.count { it == ',' }
            sb
                .append(' ')
                .append(p.id)
                .append(' ')
                .append(count)
                .append(panel.toString().replace(",", ""))
        }
        return sb.toString()
    }

    /** Appends one frame, marked with a ',' so [build] can count them */
    private fun frame(
        sb: StringBuilder,
        rgb: IntArray,
        time: Int,
    ) {
        sb.append(", ${rgb[0]} ${rgb[1]} ${rgb[2]} 0 $time")
    }
}
