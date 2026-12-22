package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.services.EpsonProjector.LensResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Runs [LensSwitcher] and [EpsonProjector] over real sockets against a simulated projector */
class LensSwitcherTest {
    /** Behaves like the real one: everything but PWR? is ERR unless it is on, the lens answers after moving */
    private class FakeEpson(
        @Volatile var power: String = "01",
        @Volatile var refuse: Int = 0,
        @Volatile var dropConnections: Int = 0,
        val moveMs: Long = 100,
    ) {
        val lensLoads = CopyOnWriteArrayList<Int>()

        @Volatile
        var lens = 1
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

        init {
            thread(isDaemon = true) {
                while (true) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { serve(s) } }
                }
            }
        }

        private fun serve(s: Socket) =
            s.use {
                if (dropConnections > 0) {
                    dropConnections--
                    return@use
                }
                val input = s.getInputStream()
                val hello = input.readNBytes(16)
                assertEquals("ESC/VP.net", String(hello, 0, 10))
                s.getOutputStream().write("ESC/VP.net".toByteArray() + byteArrayOf(0x10, 3, 0, 0, 0x20, 0))
                val cmd = StringBuilder()
                while (true) {
                    val c = input.read()
                    if (c < 0) return@use
                    if (c != '\r'.code) {
                        cmd.append(c.toChar())
                        continue
                    }
                    val command = cmd.toString()
                    cmd.clear()
                    val reply =
                        when {
                            command == "PWR?" -> "PWR=$power\r:"
                            power != "01" -> "ERR\r:"
                            refuse > 0 -> "ERR\r:".also { refuse-- }
                            command == "POPLP 01" || command == "POPLP 02" -> {
                                val n = command.takeLast(1).toInt()
                                lensLoads.add(n)
                                Thread.sleep(moveMs)
                                lens = n
                                ":"
                            }
                            else -> "ERR\r:"
                        }
                    s.getOutputStream().write(reply.toByteArray())
                }
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val saved = CopyOnWriteArrayList<Int>()
    private val errors = CopyOnWriteArrayList<String>()

    private fun switcher(
        epson: FakeEpson,
        initial: Int? = null,
        giveUpMs: Long = 10_000,
    ) = LensSwitcher(
        scope,
        initial,
        load = { EpsonProjector.loadLens("127.0.0.1", it, epson.server.localPort) },
        saveLens = { saved.add(it) },
        onError = { errors.add(it) },
        retryDelay = 50.milliseconds,
        giveUpAfter = giveUpMs.milliseconds,
    )

    private fun waitFor(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5.seconds.inWholeMilliseconds
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < end)
            Thread.sleep(5)
        }
    }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun loadsLens() {
        val epson = FakeEpson()
        val switcher = switcher(epson)
        switcher.request(2)
        waitFor { switcher.loadedLens == 2 }
        assertEquals(2, epson.lens)
        assertEquals(listOf(2), saved)
    }

    @Test
    fun answersDependOnPower() =
        runBlocking {
            val epson = FakeEpson(power = "04")
            assertEquals(LensResult.NOT_READY, EpsonProjector.loadLens("127.0.0.1", 2, epson.server.localPort))
            epson.power = "01"
            epson.refuse = 1
            assertEquals(LensResult.REFUSED, EpsonProjector.loadLens("127.0.0.1", 2, epson.server.localPort))
            assertEquals(LensResult.LOADED, EpsonProjector.loadLens("127.0.0.1", 2, epson.server.localPort))
        }

    @Test
    fun waitsForWarmUp() {
        val epson = FakeEpson(power = "02")
        switcher(epson).request(2)
        Thread.sleep(700)
        assertTrue(epson.lensLoads.isEmpty())
        epson.power = "01"
        waitFor { epson.lens == 2 }
        assertTrue(errors.isEmpty())
    }

    @Test
    fun retriesAfterRefusalAndDroppedConnection() {
        val epson = FakeEpson(refuse = 2, dropConnections = 2)
        switcher(epson).request(2)
        waitFor { epson.lens == 2 }
        assertTrue(errors.isEmpty())
    }

    @Test
    fun closedWhileLensIsMoving() {
        val epson = FakeEpson(moveMs = 300)
        val switcher = switcher(epson)
        switcher.request(2)
        waitFor { epson.lensLoads == listOf(2) }
        // The movie is closed before the lens arrived
        assertEquals(2, switcher.lens)
        switcher.request(1)
        waitFor { epson.lensLoads == listOf(2, 1) && epson.lens == 1 }
    }

    @Test
    fun newerRequestReplacesWaitingOne() {
        val epson = FakeEpson(power = "04")
        val switcher = switcher(epson)
        switcher.request(2)
        Thread.sleep(200)
        switcher.request(1)
        Thread.sleep(200)
        epson.power = "01"
        waitFor { epson.lensLoads.isNotEmpty() }
        Thread.sleep(300)
        assertEquals(listOf(1), epson.lensLoads)
    }

    @Test
    fun reportsPermanentFailureAndStillWorksLater() {
        val epson = FakeEpson(refuse = 6)
        val switcher = switcher(epson)
        switcher.request(2)
        waitFor { errors.size == 1 }
        switcher.request(2)
        waitFor { epson.lens == 2 }
    }

    @Test
    fun givesUpQuietlyWhenOff() {
        val epson = FakeEpson(power = "00")
        val switcher = switcher(epson, giveUpMs = 200)
        switcher.request(2)
        Thread.sleep(800)
        epson.power = "01"
        Thread.sleep(300)
        assertTrue(epson.lensLoads.isEmpty() && errors.isEmpty())
        assertEquals(null, switcher.loadedLens)
        switcher.request(1)
        waitFor { epson.lensLoads == listOf(1) }
    }

    @Test
    fun remembersLensAfterRestart() {
        assertEquals(2, switcher(FakeEpson(), initial = 2).lens)
    }
}
