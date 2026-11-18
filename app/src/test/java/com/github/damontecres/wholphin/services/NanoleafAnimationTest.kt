package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.services.NanoleafAnimation.Panel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NanoleafAnimationTest {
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

    @Test
    fun outerPanelsGoDarkFirst() {
        val panels = listOf(Panel(1, 0, 0), Panel(2, 100, 50), Panel(3, 200, 0))
        val anim = parse(NanoleafAnimation.houseLightsDown(panels))
        assertEquals(setOf(1, 2, 3), anim.keys)
        fun darkAt(id: Int) = anim.getValue(id).dropLast(1).sumOf { it[4] }
        assertTrue(darkAt(1) < darkAt(2))
        assertEquals(darkAt(1), darkAt(3))
        // Every panel ends black, no panel outlasts the announced duration
        anim.values.forEach { frames ->
            assertEquals(listOf(0, 0, 0), frames.last().take(3))
            assertTrue(frames.sumOf { it[4] } * 100L <= NanoleafAnimation.DURATION_MS)
        }
    }

    @Test
    fun noPanels() {
        assertEquals("0", NanoleafAnimation.houseLightsDown(emptyList()))
    }
}
