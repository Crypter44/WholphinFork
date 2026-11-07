package com.github.damontecres.wholphin.services

import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import androidx.datastore.core.DataStore
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.size.Size
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.LetterboxDetector.FrameAspect
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.ui.showToast
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.trickplayApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Switches an Epson projector between lens memory 1 (16:9) and 2 (21:9) when a movie is played.
 *
 * A movie gets 21:9 only if it is scope the whole time: either its video is encoded wider than 2.2:1, or
 * its trickplay thumbnails show black bars in every bright frame (see [LetterboxDetector]). After playback
 * the lens goes back to 16:9, so menus are fully visible again.
 */
@Singleton
class LensService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        private val preferences: DataStore<AppPreferences>,
        @param:IoCoroutineScope private val ioScope: CoroutineScope,
    ) {
        private val store = context.getSharedPreferences("projector_lens", Context.MODE_PRIVATE)
        private val analyses = ConcurrentHashMap<String, Deferred<Boolean?>>()
        private val requests = Channel<Int>(Channel.CONFLATED)
        private var playJob: Job? = null

        /** Lens memory this app loaded last, null if unknown */
        @Volatile
        private var currentLens: Int? = null

        init {
            ioScope.launch {
                for (lens in requests) load(lens)
            }
        }

        private suspend fun enabled() = preferences.data.first().playbackPreferences.projectorLensSwitching

        /**
         * Analyzes a movie in the background (e.g. when its details page opens) so the result is ready on play
         */
        fun prefetch(item: BaseItem) {
            if (item.type != BaseItemKind.MOVIE) return
            ioScope.launch {
                if (enabled()) isScope(item.data, item.data.mediaSources?.firstOrNull())
            }
        }

        /**
         * Called when the player starts [item] from [source]. Only movies change the lens.
         */
        fun onPlay(
            item: BaseItem,
            source: MediaSourceInfo?,
        ) {
            if (item.type != BaseItemKind.MOVIE) return
            playJob?.cancel()
            playJob =
                ioScope.launch {
                    if (!enabled()) return@launch
                    val scope = withTimeoutOrNull(ANALYSIS_TIMEOUT) { isScope(item.data, source) } == true
                    Timber.i("Lens for %s: %s", item.name, if (scope) "21:9" else "16:9")
                    requests.send(if (scope) LENS_SCOPE else LENS_16_9)
                }
        }

        /** Called when the player closes, goes back to 16:9 if a movie switched to 21:9 */
        fun onPlaybackClosed() {
            playJob?.cancel()
            playJob = null
            if (currentLens == LENS_SCOPE) requests.trySend(LENS_16_9)
        }

        private suspend fun load(lens: Int) {
            val configured =
                preferences.data
                    .first()
                    .playbackPreferences.projectorHost
                    .trim()
            try {
                var host = configured.ifBlank { store.getString(KEY_FOUND_HOST, null) }
                if (host == null) {
                    host = discover() ?: throw IllegalStateException("no Epson projector found on the network")
                }
                if (lens != currentLens) {
                    showToast(context, if (lens == LENS_SCOPE) "Lens 21:9 …" else "Lens 16:9 …", Toast.LENGTH_SHORT)
                }
                try {
                    EpsonProjector.loadLens(host, lens)
                } catch (ex: Exception) {
                    // A found projector may have a new address, so search once more
                    if (configured.isNotBlank()) throw ex
                    val newHost = discover()?.takeIf { it != host } ?: throw ex
                    EpsonProjector.loadLens(newHost, lens)
                }
                currentLens = lens
            } catch (ex: Exception) {
                Timber.w(ex, "Could not load lens memory %s", lens)
                currentLens = null
                showToast(context, "Projector: ${ex.message}", Toast.LENGTH_LONG)
            }
        }

        private suspend fun discover(): String? =
            EpsonProjector.discover(context)?.also {
                Timber.i("Found Epson projector at %s", it)
                store.edit { putString(KEY_FOUND_HOST, it) }
            }

        /** True if scope throughout, false if not, null if it cannot be told (not cached, trickplay may come later) */
        private suspend fun isScope(
            item: BaseItemDto,
            source: MediaSourceInfo?,
        ): Boolean? {
            val key = "${item.id}_${source?.id}"
            if (store.contains(key)) return store.getBoolean(key, false)
            val analysis =
                analyses.computeIfAbsent(key) {
                    ioScope.async {
                        try {
                            analyze(item, source)?.also { store.edit { putBoolean(key, it) } }
                        } catch (ex: Exception) {
                            Timber.w(ex, "Aspect analysis failed for %s", item.name)
                            null
                        } finally {
                            analyses.remove(key)
                        }
                    }
                }
            return analysis.await()
        }

        private suspend fun analyze(
            item: BaseItemDto,
            source: MediaSourceInfo?,
        ): Boolean? {
            if (source == null) return null
            val video = source.mediaStreams?.firstOrNull { it.type == MediaStreamType.VIDEO }
            val width = video?.width
            val height = video?.height
            if (width != null && height != null && height > 0) {
                val aspect = width.toFloat() / height
                // Encoded scope cannot contain full-height scenes, 4:3 is never scope
                if (aspect >= LetterboxDetector.WIDE_ASPECT || aspect < 1.7f) {
                    Timber.i("Aspect of %s from video stream: %sx%s", item.name, width, height)
                    return aspect >= LetterboxDetector.WIDE_ASPECT
                }
            }

            val info =
                item.trickplay
                    ?.get(source.id)
                    ?.values
                    ?.minByOrNull { it.width }
            if (info == null) {
                Timber.i("No trickplay images for %s (source %s, have %s)", item.name, source.id, item.trickplay?.keys)
                return null
            }
            val perSheet = info.tileWidth * info.tileHeight
            if (perSheet <= 0 || info.thumbnailCount <= 0 || info.interval <= 0) return null
            val runtimeMs =
                source.runTimeTicks?.let { it / 10_000 } ?: (info.thumbnailCount.toLong() * info.interval)
            // Skip studio logos at the start and the credits at the end
            val startMs = SKIP_START.inWholeMilliseconds
            val endMs = (runtimeMs * (1 - SKIP_END_SHARE)).toLong()
            val sourceId = source.id?.toUUIDOrNull()

            val frames = ArrayList<FrameAspect>(info.thumbnailCount)
            val sheets = (info.thumbnailCount + perSheet - 1) / perSheet
            for (sheet in 0 until sheets) {
                val url = api.trickplayApi.getTrickplayTileImageUrl(item.id, info.width, sheet, sourceId)
                val bitmap = loadBitmap(url)
                if (bitmap == null) {
                    Timber.w("Could not load trickplay sheet %s of %s", sheet, item.name)
                    return null
                }
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                for (tile in 0 until perSheet) {
                    val index = sheet * perSheet + tile
                    if (index >= info.thumbnailCount) break
                    val timeMs = index.toLong() * info.interval
                    if (timeMs < startMs || timeMs > endMs) continue
                    val x = (tile % info.tileWidth) * info.width
                    val y = (tile / info.tileWidth) * info.height
                    if (x + info.width > bitmap.width || y + info.height > bitmap.height) continue
                    frames.add(LetterboxDetector.classify(pixels, bitmap.width, x, y, info.width, info.height))
                }
            }
            Timber.i(
                "Aspect analysis for %s: %s wide, %s full, %s unknown",
                item.name,
                frames.count { it == FrameAspect.WIDE },
                frames.count { it == FrameAspect.FULL },
                frames.count { it == FrameAspect.UNKNOWN },
            )
            return LetterboxDetector.decide(frames)
        }

        private suspend fun loadBitmap(url: String): Bitmap? {
            val result =
                context.imageLoader.execute(
                    ImageRequest
                        .Builder(context)
                        .data(url)
                        .allowHardware(false)
                        .bitmapConfig(Bitmap.Config.ARGB_8888)
                        .size(Size.ORIGINAL)
                        .build(),
                )
            return (result as? SuccessResult)
                ?.image
                ?.asDrawable(context.resources)
                ?.toBitmap(config = Bitmap.Config.ARGB_8888)
        }

        companion object {
            const val LENS_16_9 = 1
            const val LENS_SCOPE = 2
            private const val KEY_FOUND_HOST = "found_host"
            private val SKIP_START = 3.minutes
            private const val SKIP_END_SHARE = 0.08
            private val ANALYSIS_TIMEOUT = 20.seconds
        }
    }
