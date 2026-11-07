package com.github.damontecres.wholphin.services

import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.time.Duration.Companion.seconds

/**
 * Minimal ESC/VP.net client (TCP 3629) for Epson projectors, used to load lens memories.
 *
 * `POPLP 01`/`POPLP 02` loads lens memory 1/2. The projector only answers with ":" once the lens has
 * finished moving (~12 s), so commands are read with a generous timeout.
 */
object EpsonProjector {
    const val PORT = 3629

    private val HANDSHAKE = "ESC/VP.net".toByteArray() + byteArrayOf(0x10, 0x03, 0, 0, 0, 0)

    suspend fun loadLens(
        host: String,
        lens: Int,
    ) = withContext(Dispatchers.IO) {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, PORT), 3000)
            s.soTimeout = 40_000
            val out = s.getOutputStream()
            val input = s.getInputStream()
            out.write(HANDSHAKE)
            val hdr = ByteArray(16)
            var n = 0
            while (n < hdr.size) {
                val r = input.read(hdr, n, hdr.size - n)
                if (r < 0) throw IOException("Projector closed the connection")
                n += r
            }
            if (hdr[14].toInt() != 0x20) throw IOException("ESC/VP.net refused (status ${hdr[14]})")
            out.write("POPLP %02d\r".format(lens).toByteArray())
            val reply = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0 || c == ':'.code) break
                reply.append(c.toChar())
            }
            if (reply.trim().startsWith("ERR")) throw IOException("Projector has no lens memory $lens")
        }
    }

    /**
     * Scans the own /24 network for a device answering the ESC/VP.net handshake, returns its address or null
     */
    suspend fun discover(context: Context): String? =
        withContext(Dispatchers.IO) {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@withContext null
            val link = cm.getLinkProperties(cm.activeNetwork) ?: return@withContext null
            val own =
                link.linkAddresses
                    .map { it.address }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull() ?: return@withContext null
            val prefix = own.hostAddress!!.substringBeforeLast('.')
            val permits = Semaphore(32)
            withTimeoutOrNull(20.seconds) {
                coroutineScope {
                    (1..254)
                        .map { i ->
                            async { permits.withPermit { probe("$prefix.$i") } }
                        }.awaitAll()
                        .firstNotNullOfOrNull { it }
                }
            }
        }

    private fun probe(ip: String): String? =
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, PORT), 400)
                s.soTimeout = 1500
                s.getOutputStream().write(HANDSHAKE)
                val hdr = ByteArray(16)
                if (s.getInputStream().read(hdr) >= 10 && String(hdr, 0, 10) == "ESC/VP.net") ip else null
            }
        } catch (_: Exception) {
            null
        }
}
