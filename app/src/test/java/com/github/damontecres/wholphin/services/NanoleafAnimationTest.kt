package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.services.NanoleafAnimation.Panel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NanoleafAnimationTest {
    private val panels = listOf(Panel(1, 0, 0), Panel(2, 100, 50), Panel(3, 200, 100))

    private fun parse(data: String): Map<Int, List<IntArray>> {
        val t = data.split(' ').map { it.toInt() }
        var i = 1
        val result = mutableMapOf<Int, List<IntArray>>()
        repeat(t[0]) {
            val id = t[i++]
            val frames = t[i++]
            result[id] = List(frames) { IntArray(5) { t[i++] } }
        }
        assertEquals(t.size, i)
        return result
    }

    private fun List<IntArray>.duration() = sumOf { it[4] } * 100L

    @Test
    fun flashEndsBlack() {
        val anim = parse(NanoleafAnimation.flash(panels))
        assertEquals(setOf(1, 2, 3), anim.keys)
        anim.values.forEach {
            assertArrayEquals(intArrayOf(255, 255, 255, 0, 0), it.first())
            assertEquals(listOf(0, 0, 0), it.last().take(3))
            assertTrue(it.duration() <= NanoleafAnimation.FLASH_MS)
        }
    }

    @Test
    fun lightsUpStartsInTheMiddle() {
        val anim = parse(NanoleafAnimation.houseLightsUp(panels))
        fun start(id: Int) = anim.getValue(id).take(2).sumOf { it[4] }
        assertTrue(start(2) < start(1))
        assertEquals(start(1), start(3))
        anim.values.forEach {
            assertEquals(listOf(0, 0, 0), it.first().take(3))
            assertEquals(listOf(255, 120, 20), it.last().take(3))
            assertTrue(it.duration() <= NanoleafAnimation.LIGHTS_UP_MS)
        }
    }

    @Test
    fun ambientFollowsCorners() {
        // Panel 1 is bottom left, 3 top right
        val anim = parse(NanoleafAnimation.ambient(panels, 0xFF0000, 0x00FF00, 0x0000FF, 4)!!)
        val topRight = anim.getValue(3).single()
        assertTrue(topRight[1] > 200 && topRight[0] < 60 && topRight[2] < 60)
        assertEquals(4, topRight[4])
        // Every panel at full power
        anim.values.forEach { assertEquals(255, it.single().take(3).max()) }
        assertNull(NanoleafAnimation.ambient(panels, null, null, null, 4))
    }

    @Test
    fun fullPowerKeepsHue() {
        assertArrayEquals(intArrayOf(255, 128, 0), NanoleafAnimation.fullPower(100f, 50f, 0f))
    }
}
