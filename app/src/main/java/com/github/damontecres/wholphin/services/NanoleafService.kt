package com.github.damontecres.wholphin.services

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.widget.Toast
import androidx.core.content.edit
import androidx.datastore.core.DataStore
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.ui.showToast
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.model.api.BaseItemKind
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Dims Nanoleaf panels (local OpenAPI, port 16021) with [NanoleafAnimation.houseLightsDown] when a movie
 * starts and brings the previous scene back with a slow fade when the player closes.
 */
@Singleton
class NanoleafService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val preferences: DataStore<AppPreferences>,
        @param:IoCoroutineScope private val ioScope: CoroutineScope,
    ) {
        private val store = context.getSharedPreferences("nanoleaf", Context.MODE_PRIVATE)
        private val mutex = Mutex()
        private var downJob: Job? = null

        /** Scene before the lights went down, null if they were not dimmed by this app */
        @Volatile
        private var saved: Scene? = null

        private data class Scene(
            val brightness: Int,
            val effect: String?,
            val colorMode: String?,
            val hue: Int,
            val sat: Int,
            val ct: Int,
        )

        private suspend fun enabled() = preferences.data.first().playbackPreferences.nanoleafLights

        /** Address of the paired device, null if not paired */
        val pairedHost: String?
            get() = store.getString(KEY_HOST, null)?.takeIf { store.contains(KEY_TOKEN) }

        /**
         * Requests a token. The power button on the controller must have been held for 5-7 s (LEDs flash)
         * less than 30 s before. Returns a message for the user.
         */
        suspend fun pair(): String =
            withContext(Dispatchers.IO) {
                val host =
                    configuredHost() ?: discover() ?: return@withContext "Kein Nanoleaf im Netz gefunden, bitte Adresse eintragen"
                try {
                    val (code, body) = request("POST", "http://$host:$PORT/api/v1/new")
                    when (code) {
                        200 -> {
                            val token = JSONObject(body).getString("auth_token")
                            store.edit {
                                putString(KEY_HOST, host)
                                putString(KEY_TOKEN, token)
                            }
                            Timber.i("Paired Nanoleaf at %s", host)
                            "Nanoleaf gekoppelt ($host)"
                        }

                        403 -> "Power-Taste am Nanoleaf 5–7 s halten, bis die LEDs blinken, dann nochmal klicken"
                        else -> "Nanoleaf antwortet mit $code"
                    }
                } catch (ex: Exception) {
                    Timber.w(ex, "Nanoleaf pairing failed")
                    "Nanoleaf nicht erreichbar: ${ex.message}"
                }
            }

        /** Called when the player starts [item], only movies dim the lights */
        fun onPlay(item: BaseItem) {
            if (item.type != BaseItemKind.MOVIE) return
            downJob?.cancel()
            downJob =
                ioScope.launch {
                    if (enabled()) mutex.withLock { lightsDown() }
                }
        }

        /** Called when the player closes */
        fun onPlaybackClosed() {
            downJob?.cancel()
            downJob = null
            if (saved == null) return
            ioScope.launch { mutex.withLock { lightsUp() } }
        }

        /** Plays the animation and brings the lights back after a few seconds */
        fun test() {
            ioScope.launch {
                mutex.withLock {
                    lightsDown()
                    delay(3000)
                    lightsUp()
                }
            }
        }

        private suspend fun lightsDown() {
            val api = api() ?: return
            try {
                val info = JSONObject(request("GET", "$api/").ensureOk())
                val state = info.getJSONObject("state")
                if (!state.getJSONObject("on").getBoolean("value")) {
                    Timber.i("Nanoleaf already off")
                    return
                }
                saved =
                    Scene(
                        brightness = state.getJSONObject("brightness").getInt("value"),
                        effect = info.optJSONObject("effects")?.optString("select"),
                        colorMode = state.optString("colorMode"),
                        hue = state.optJSONObject("hue")?.optInt("value") ?: 0,
                        sat = state.optJSONObject("sat")?.optInt("value") ?: 0,
                        ct = state.optJSONObject("ct")?.optInt("value") ?: 0,
                    )
                val layout = info.getJSONObject("panelLayout").getJSONObject("layout").getJSONArray("positionData")
                val panels =
                    (0 until layout.length())
                        .map { layout.getJSONObject(it) }
                        .filter { it.optInt("shapeType") !in NO_LIGHT_SHAPES }
                        .map { NanoleafAnimation.Panel(it.getInt("panelId"), it.getInt("x"), it.getInt("y")) }
                val write =
                    JSONObject()
                        .put("command", "display")
                        .put("version", "1.0")
                        .put("animType", "custom")
                        .put("animData", NanoleafAnimation.houseLightsDown(panels))
                        .put("loop", false)
                        .put("palette", JSONArray())
                request("PUT", "$api/effects", JSONObject().put("write", write)).ensureOk()
                Timber.i("Nanoleaf lights down (%s panels, was %s)", panels.size, saved)
                delay(NanoleafAnimation.DURATION_MS + 300)
                request("PUT", "$api/state", JSONObject().put("on", value(false))).ensureOk()
            } catch (ex: Exception) {
                Timber.w(ex, "Nanoleaf lights down failed")
                showToast(context, "Nanoleaf: ${ex.message}", Toast.LENGTH_LONG)
            }
        }

        private suspend fun lightsUp() {
            val scene = saved ?: return
            saved = null
            val api = api() ?: return
            try {
                request(
                    "PUT",
                    "$api/state",
                    JSONObject().put("on", value(true)).put("brightness", value(0)),
                ).ensureOk()
                when {
                    scene.effect != null && !scene.effect.startsWith("*") ->
                        request("PUT", "$api/effects", JSONObject().put("select", scene.effect))

                    scene.colorMode == "ct" ->
                        request("PUT", "$api/state", JSONObject().put("ct", value(scene.ct)))

                    else ->
                        request(
                            "PUT",
                            "$api/state",
                            JSONObject().put("hue", value(scene.hue)).put("sat", value(scene.sat)),
                        )
                }.ensureOk()
                request(
                    "PUT",
                    "$api/state",
                    JSONObject().put("brightness", value(scene.brightness).put("duration", FADE_UP_SECONDS)),
                ).ensureOk()
                Timber.i("Nanoleaf lights up")
            } catch (ex: Exception) {
                Timber.w(ex, "Nanoleaf lights up failed")
                showToast(context, "Nanoleaf: ${ex.message}", Toast.LENGTH_LONG)
            }
        }

        private suspend fun api(): String? {
            val token = store.getString(KEY_TOKEN, null)
            val host = configuredHost() ?: store.getString(KEY_HOST, null)
            if (token == null || host == null) {
                showToast(context, "Nanoleaf nicht gekoppelt (Einstellungen → Erweitert)", Toast.LENGTH_LONG)
                return null
            }
            return "http://$host:$PORT/api/v1/$token"
        }

        private suspend fun configuredHost() =
            preferences.data
                .first()
                .playbackPreferences.nanoleafHost
                .trim()
                .ifBlank { null }

        private suspend fun discover(): String? {
            val nsd = context.getSystemService(NsdManager::class.java) ?: return null
            val service =
                withTimeoutOrNull(DISCOVERY_TIMEOUT_MS) {
                    suspendCancellableCoroutine<NsdServiceInfo?> { cont ->
                        val listener =
                            object : NsdManager.DiscoveryListener {
                                override fun onServiceFound(info: NsdServiceInfo) {
                                    if (cont.isActive) cont.resume(info)
                                }

                                override fun onStartDiscoveryFailed(
                                    serviceType: String,
                                    errorCode: Int,
                                ) {
                                    if (cont.isActive) cont.resume(null)
                                }

                                override fun onDiscoveryStarted(serviceType: String) = Unit

                                override fun onDiscoveryStopped(serviceType: String) = Unit

                                override fun onServiceLost(info: NsdServiceInfo) = Unit

                                override fun onStopDiscoveryFailed(
                                    serviceType: String,
                                    errorCode: Int,
                                ) = Unit
                            }
                        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
                        cont.invokeOnCancellation { runCatching { nsd.stopServiceDiscovery(listener) } }
                    }
                } ?: return null
            @Suppress("DEPRECATION")
            val resolved =
                withTimeoutOrNull(DISCOVERY_TIMEOUT_MS) {
                    suspendCancellableCoroutine<NsdServiceInfo?> { cont ->
                        nsd.resolveService(
                            service,
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(
                                    info: NsdServiceInfo,
                                    errorCode: Int,
                                ) {
                                    if (cont.isActive) cont.resume(null)
                                }

                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    if (cont.isActive) cont.resume(info)
                                }
                            },
                        )
                    }
                }
            return resolved?.host?.hostAddress?.also { Timber.i("Found Nanoleaf at %s", it) }
        }

        private fun value(v: Any) = JSONObject().put("value", v)

        private fun Pair<Int, String>.ensureOk(): String {
            if (first !in 200..299) throw IOException("HTTP $first")
            return second
        }

        private suspend fun request(
            method: String,
            url: String,
            body: JSONObject? = null,
        ): Pair<Int, String> =
            withContext(Dispatchers.IO) {
                val conn = URL(url).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = method
                    conn.connectTimeout = 3000
                    conn.readTimeout = 5000
                    if (body != null || method == "POST") {
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type", "application/json")
                        conn.outputStream.use { it.write((body?.toString() ?: "").toByteArray()) }
                    }
                    val code = conn.responseCode
                    val text = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }
                    code to (text ?: "")
                } finally {
                    conn.disconnect()
                }
            }

        companion object {
            private const val PORT = 16021
            private const val SERVICE_TYPE = "_nanoleafapi._tcp"
            private const val KEY_TOKEN = "token"
            private const val KEY_HOST = "host"
            private const val DISCOVERY_TIMEOUT_MS = 6000L
            private const val FADE_UP_SECONDS = 4

            /** Rhythm module and Shapes controller have no LEDs */
            private val NO_LIGHT_SHAPES = setOf(1, 12)
        }
    }
