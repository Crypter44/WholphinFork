package com.github.damontecres.wholphin.services

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.widget.Toast
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.edit
import androidx.datastore.core.DataStore
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.ui.showToast
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
 * Drives Nanoleaf panels (local OpenAPI, port 16021) along with the app:
 * - while Wholphin is visible, the panels show the colors of the dynamic backdrop at full brightness
 * - a movie or episode starts with a short white flash, then the panels go off
 * - when the credits begin (outro media segment), warm house lights come up slowly
 * - back in the app the backdrop colors return, leaving the app restores the scene from before
 */
@Singleton
class NanoleafService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val preferences: DataStore<AppPreferences>,
        private val backdropService: BackdropService,
        @param:IoCoroutineScope private val ioScope: CoroutineScope,
    ) {
        private enum class Mode { IDLE, AMBIENT, MOVIE, CREDITS }

        private data class Scene(
            val on: Boolean,
            val brightness: Int,
            val effect: String?,
            val colorMode: String?,
            val hue: Int,
            val sat: Int,
            val ct: Int,
        )

        private val store = context.getSharedPreferences("nanoleaf", Context.MODE_PRIVATE)
        private val mutex = Mutex()
        private var mode = Mode.IDLE
        private var visible = false
        private var ambientJob: Job? = null

        /** Brightness set for the ambient colors, null if the panels are not showing them */
        private var ambientBrightness: Int? = null

        /** Scene before the app took over the panels */
        private var saved: Scene? = null
        private var panels: List<NanoleafAnimation.Panel>? = null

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
                            panels = null
                            Timber.i("Paired Nanoleaf at %s", host)
                            if (visible) launchLocked { startAmbient() }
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

        /** Called from the activity's onStart/onStop */
        fun setAppVisible(isVisible: Boolean) =
            launchLocked {
                visible = isVisible
                if (isVisible) {
                    if (mode == Mode.IDLE) startAmbient()
                } else {
                    stopAmbient()
                    restore()
                    mode = Mode.IDLE
                }
            }

        /** Called when the player starts [item], movies and episodes flash and go dark */
        fun onPlay(item: BaseItem) {
            if (item.type != BaseItemKind.MOVIE && item.type != BaseItemKind.EPISODE) return
            launchLocked {
                if (!enabled()) return@launchLocked
                stopAmbient()
                mode = Mode.MOVIE
                flashOff()
            }
        }

        /** Called repeatedly while the credits (outro segment) play */
        fun onCredits() {
            if (mode != Mode.MOVIE) return
            launchLocked {
                if (mode != Mode.MOVIE) return@launchLocked
                mode = Mode.CREDITS
                lightsUp()
            }
        }

        /** Called when the player closes */
        fun onPlaybackClosed() =
            launchLocked {
                if (mode == Mode.MOVIE || mode == Mode.CREDITS) {
                    mode = Mode.IDLE
                    if (visible) startAmbient(fadeTime = AMBIENT_RETURN_FADE)
                }
            }

        /** Flash, house lights up, then back to the backdrop colors */
        fun test() =
            launchLocked {
                stopAmbient()
                mode = Mode.MOVIE
                flashOff()
                delay(2000)
                mode = Mode.CREDITS
                lightsUp()
                delay(NanoleafAnimation.LIGHTS_UP_MS + 2000)
                mode = Mode.IDLE
                if (visible) startAmbient(fadeTime = AMBIENT_RETURN_FADE)
            }

        private fun launchLocked(block: suspend () -> Unit) {
            ioScope.launch {
                mutex.withLock {
                    try {
                        block()
                    } catch (ex: Exception) {
                        Timber.w(ex, "Nanoleaf failed")
                        showToast(context, "Nanoleaf: ${ex.message}", Toast.LENGTH_LONG)
                    }
                }
            }
        }

        private fun Color.rgbOrNull(): Int? = if (isSpecified) copy(alpha = 1f).toArgb() and 0xFFFFFF else null

        /** Must hold [mutex] */
        @OptIn(FlowPreview::class)
        private suspend fun startAmbient(fadeTime: Int = AMBIENT_FADE) {
            if (!enabled() || pairedHost == null) return
            mode = Mode.AMBIENT
            saveScene()
            var first = true
            ambientJob?.cancel()
            ambientJob =
                ioScope.launch {
                    backdropService.backdropFlow
                        .map {
                            Triple(it.secondaryColor.rgbOrNull(), it.tertiaryColor.rgbOrNull(), it.primaryColor.rgbOrNull())
                        }.distinctUntilChanged()
                        .debounce(AMBIENT_DEBOUNCE_MS)
                        .collect { (topLeft, topRight, bottomRight) ->
                            mutex.withLock {
                                if (mode != Mode.AMBIENT) return@withLock
                                try {
                                    showAmbient(topLeft, topRight, bottomRight, if (first) fadeTime else AMBIENT_STEP)
                                    first = false
                                } catch (ex: Exception) {
                                    Timber.w(ex, "Nanoleaf ambient failed")
                                }
                            }
                        }
                }
        }

        private fun stopAmbient() {
            ambientJob?.cancel()
            ambientJob = null
        }

        private suspend fun showAmbient(
            topLeft: Int?,
            topRight: Int?,
            bottomRight: Int?,
            time: Int,
        ) {
            val api = api() ?: return
            val panels = panels(api)
            val colors = NanoleafAnimation.ambient(panels, topLeft, topRight, bottomRight, time)
            // Pages without backdrop colors (e.g. a library without backdrop) get a soft warm light
            val data = colors ?: NanoleafAnimation.solid(panels, NanoleafAnimation.NEUTRAL_WARM, NEUTRAL_FADE)
            val brightness = if (colors != null) 100 else NEUTRAL_BRIGHTNESS
            display(api, data)
            Timber.i("Nanoleaf ambient %06X %06X %06X", topLeft ?: 0, topRight ?: 0, bottomRight ?: 0)
            if (ambientBrightness != brightness) {
                val change = value(brightness)
                if (ambientBrightness != null) change.put("duration", 1)
                request("PUT", "$api/state", JSONObject().put("on", value(true)).put("brightness", change)).ensureOk()
                ambientBrightness = brightness
            }
        }

        private suspend fun flashOff() {
            val api = api() ?: return
            saveScene()
            request("PUT", "$api/state", JSONObject().put("brightness", value(100))).ensureOk()
            display(api, NanoleafAnimation.flash(panels(api)))
            delay(NanoleafAnimation.FLASH_MS + 200)
            request("PUT", "$api/state", JSONObject().put("on", value(false))).ensureOk()
            ambientBrightness = null
            Timber.i("Nanoleaf flash, lights off")
        }

        private suspend fun lightsUp() {
            val api = api() ?: return
            display(api, NanoleafAnimation.houseLightsUp(panels(api)))
            request("PUT", "$api/state", JSONObject().put("on", value(true)).put("brightness", value(HOUSE_BRIGHTNESS))).ensureOk()
            ambientBrightness = null
            Timber.i("Nanoleaf house lights up")
        }

        private suspend fun display(
            api: String,
            animData: String,
        ) {
            val write =
                JSONObject()
                    .put("command", "display")
                    .put("version", "1.0")
                    .put("animType", "custom")
                    .put("animData", animData)
                    .put("loop", false)
                    .put("palette", JSONArray())
            request("PUT", "$api/effects", JSONObject().put("write", write)).ensureOk()
        }

        /** Remembers the user's own scene once, before the app changes anything */
        private suspend fun saveScene() {
            if (saved != null) return
            val api = api() ?: return
            val info = JSONObject(request("GET", "$api/").ensureOk())
            val state = info.getJSONObject("state")
            var effect = info.optJSONObject("effects")?.optString("select")
            if (effect == DISPLAY_EFFECT) {
                // Still showing this app's colors (e.g. the app was killed), the user's scene is the last one seen
                effect = store.getString(KEY_LAST_EFFECT, null)
            } else if (effect != null && !effect.startsWith("*")) {
                store.edit { putString(KEY_LAST_EFFECT, effect) }
            }
            saved =
                Scene(
                    on = state.getJSONObject("on").getBoolean("value"),
                    brightness = state.getJSONObject("brightness").getInt("value"),
                    effect = effect,
                    colorMode = state.optString("colorMode"),
                    hue = state.optJSONObject("hue")?.optInt("value") ?: 0,
                    sat = state.optJSONObject("sat")?.optInt("value") ?: 0,
                    ct = state.optJSONObject("ct")?.optInt("value") ?: 0,
                )
            panels = parsePanels(info.getJSONObject("panelLayout").getJSONObject("layout"))
            Timber.i("Nanoleaf saved scene %s", saved)
        }

        private suspend fun panels(api: String): List<NanoleafAnimation.Panel> =
            panels ?: parsePanels(JSONObject(request("GET", "$api/panelLayout/layout").ensureOk())).also { panels = it }

        private fun parsePanels(layout: JSONObject): List<NanoleafAnimation.Panel> {
            val data = layout.getJSONArray("positionData")
            return (0 until data.length())
                .map { data.getJSONObject(it) }
                .filter { it.optInt("shapeType") !in NO_LIGHT_SHAPES }
                .map { NanoleafAnimation.Panel(it.getInt("panelId"), it.getInt("x"), it.getInt("y")) }
        }

        /** Puts the user's scene back with a slow fade */
        private suspend fun restore() {
            val scene = saved ?: return
            saved = null
            ambientBrightness = null
            val api = api() ?: return
            if (!scene.on) {
                request("PUT", "$api/state", JSONObject().put("on", value(false))).ensureOk()
                Timber.i("Nanoleaf restored: off")
                return
            }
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
                JSONObject().put("on", value(true)).put("brightness", value(scene.brightness).put("duration", RESTORE_FADE_SECONDS)),
            ).ensureOk()
            Timber.i("Nanoleaf restored %s", scene)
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
            private const val KEY_LAST_EFFECT = "last_effect"

            /** Effect name the panels report while showing a `display` write */
            private const val DISPLAY_EFFECT = "*Dynamic*"
            private const val DISCOVERY_TIMEOUT_MS = 6000L
            private const val RESTORE_FADE_SECONDS = 3
            private const val HOUSE_BRIGHTNESS = 70

            /** Fades in tenths of a second */
            private const val AMBIENT_FADE = 10
            private const val AMBIENT_RETURN_FADE = 20
            private const val AMBIENT_STEP = 4
            private const val AMBIENT_DEBOUNCE_MS = 300L
            private const val NEUTRAL_FADE = 10
            private const val NEUTRAL_BRIGHTNESS = 60

            /** Rhythm module and Shapes controller have no LEDs */
            private val NO_LIGHT_SHAPES = setOf(1, 12)
        }
    }
