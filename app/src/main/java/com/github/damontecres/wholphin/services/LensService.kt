package com.github.damontecres.wholphin.services

import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import androidx.datastore.core.DataStore
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.size.Size
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.EpsonProjector.LensResult
import com.github.damontecres.wholphin.services.hilt.IoCoroutineScope
import com.github.damontecres.wholphin.ui.showToast
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.trickplayApi
import org.jellyfin.sdk.api.client.extensions.videosApi
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.TrickplayInfo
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
 * A movie gets 21:9 only if it is scope the whole time: either its video is encoded that wide, or frames
 * from the whole movie show the same black bars (see [LetterboxDetector]). The frames come from the
 * server's trickplay images, or, if there are none, directly out of the video. After playback the lens goes
 * back to 16:9, so menus are fully visible again.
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
        private var playJob: Job? = null

        /** The player that started playing last, a closing older one must not reset the lens */
        @Volatile
        private var player: Any? = null
        private var played: BaseItem? = null
        private var playedSource: MediaSourceInfo? = null

        private val switcher =
            LensSwitcher(
                scope = ioScope,
                initialLens = store.getInt(KEY_LENS, 0).takeIf { it != 0 },
                load = ::load,
                saveLens = { store.edit { putInt(KEY_LENS, it) } },
                onError = { showToast(context, "Projector: $it", Toast.LENGTH_LONG) },
            )

        private suspend fun enabled() = preferences.data.first().playbackPreferences.projectorLensSwitching

        /**
         * Analyzes a movie in the background (e.g. when its details page opens) so the result is ready on play
         */
        fun prefetch(
            item: BaseItem,
            source: MediaSourceInfo? = item.data.mediaSources?.firstOrNull(),
        ) {
            if (item.type != BaseItemKind.MOVIE) return
            ioScope.launch {
                if (enabled()) isScope(item.data, source)
            }
        }

        /**
         * Called when [player] starts [item] from [source]. Only movies are analyzed, everything else is 16:9.
         */
        @Synchronized
        fun onPlay(
            player: Any,
            item: BaseItem,
            source: MediaSourceInfo?,
        ) {
            this.player = player
            played = item
            playedSource = source
            playJob?.cancel()
            playJob =
                ioScope.launch {
                    if (!enabled()) return@launch
                    if (item.type != BaseItemKind.MOVIE) {
                        resetLens()
                        return@launch
                    }
                    // A lens moving in the middle of the movie is worse than bars, so a late result only counts next time
                    val scope = withTimeoutOrNull(ANALYSIS_TIMEOUT) { isScope(item.data, source) }
                    Timber.i("Lens for %s: %s (scope=%s)", item.name, if (scope == true) "21:9" else "16:9", scope)
                    switcher.request(if (scope == true) LENS_SCOPE else LENS_16_9)
                }
        }

        /** Called when [player] closes, goes back to 16:9 if a movie switched to 21:9 */
        @Synchronized
        fun onPlaybackClosed(player: Any) {
            if (player !== this.player) return
            this.player = null
            playJob?.cancel()
            playJob = null
            resetLens()
            // Frames are not read from the video during playback, so make up for it now for the next time
            played?.let { prefetch(it, playedSource) }
            played = null
            playedSource = null
        }

        /** Called when the app becomes visible */
        @Synchronized
        fun onAppStart() {
            val player = player
            val item = played
            if (player != null && item != null) {
                // Back to a movie that was left with the home button
                onPlay(player, item, playedSource)
            } else {
                // The lens is still on 21:9 if the app was killed during a movie
                resetLens()
            }
        }

        /** Called when the app is no longer visible, the launcher and other apps need 16:9 */
        @Synchronized
        fun onAppStop() {
            playJob?.cancel()
            resetLens()
        }

        private fun resetLens() {
            if (switcher.lens == LENS_SCOPE) switcher.request(LENS_16_9)
        }

        private suspend fun load(lens: Int): LensResult {
            val configured =
                preferences.data
                    .first()
                    .playbackPreferences.projectorHost
                    .trim()
            val host =
                configured.ifBlank { store.getString(KEY_FOUND_HOST, null) }
                    ?: discover()
                    ?: throw IllegalStateException("no Epson projector found on the network")
            return try {
                EpsonProjector.loadLens(host, lens)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // A found projector may have a new address, so search once more
                if (configured.isNotBlank()) throw ex
                val newHost = discover()?.takeIf { it != host } ?: throw ex
                EpsonProjector.loadLens(newHost, lens)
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
            val key = "$RESULT_VERSION${item.id}_${source?.id}"
            if (store.contains(key)) return store.getBoolean(key, false)
            val analysis =
                analyses.computeIfAbsent(key) {
                    ioScope.async {
                        try {
                            analyze(item, source)?.also { store.edit { putBoolean(key, it) } }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.w(ex, "Aspect analysis failed for %s", item.name)
                            null
                        } catch (ex: OutOfMemoryError) {
                            Timber.w(ex, "Not enough memory to analyze %s", item.name)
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
            val width = video?.width ?: 0
            val height = video?.height ?: 0
            val videoAspect = if (width > 0 && height > 0) width.toFloat() / height else null
            // Encoded scope cannot contain taller scenes, 4:3 is never scope
            if (videoAspect != null && (videoAspect >= LetterboxDetector.WIDE_ASPECT || videoAspect < 1.7f)) {
                Timber.i("Aspect of %s from video stream: %sx%s", item.name, width, height)
                return videoAspect >= LetterboxDetector.WIDE_ASPECT
            }

            val runtimeMs = source.runTimeTicks?.let { it / 10_000 } ?: 0L
            val info =
                item.trickplay
                    ?.get(source.id)
                    ?.values
                    ?.minByOrNull { it.width }
                    ?.takeIf { it.tileWidth * it.tileHeight > 0 && it.thumbnailCount > 0 && it.interval > 0 }
            if (info != null) {
                val profiles = trickplayProfiles(item, source, info, runtimeMs)
                val dense = info.interval <= MAX_DENSE_INTERVAL_MS
                val result = LetterboxDetector.decide(profiles, info.width, dense)
                Timber.i("Aspect of %s from %s trickplay images: scope=%s", item.name, profiles.size, result)
                if (result != null) return result
            } else {
                Timber.i("No trickplay images for %s (source %s, have %s)", item.name, source.id, item.trickplay?.keys)
            }

            // The player needs the video decoder and the bandwidth
            if (videoAspect == null || runtimeMs <= 0 || player != null) return null
            val startedAt = System.currentTimeMillis()
            val profiles =
                VideoFrameSampler.profiles(
                    url =
                        api.videosApi.getVideoStreamUrl(
                            itemId = item.id,
                            mediaSourceId = source.id,
                            static = true,
                        ),
                    headers = mapOf("Authorization" to authorization()),
                    startMs = startMs(runtimeMs),
                    endMs = endMs(runtimeMs),
                    videoAspect = videoAspect,
                    keepGoing = { player == null },
                )
            val result = LetterboxDetector.decide(profiles, VideoFrameSampler.WIDTH, dense = false)
            Timber.i(
                "Aspect of %s from %s video frames in %s ms: scope=%s",
                item.name,
                profiles.size,
                System.currentTimeMillis() - startedAt,
                result,
            )
            return result
        }

        private fun authorization() =
            AuthorizationHeaderBuilder.buildHeader(
                clientName = api.clientInfo.name,
                clientVersion = api.clientInfo.version,
                deviceId = api.deviceInfo.id,
                deviceName = api.deviceInfo.name,
                accessToken = api.accessToken,
            )

        // Skip studio logos at the start and the credits at the end
        private fun startMs(runtimeMs: Long) = minOf(SKIP_START.inWholeMilliseconds, runtimeMs / 10)

        private fun endMs(runtimeMs: Long) = (runtimeMs * (1 - SKIP_END_SHARE)).toLong()

        private suspend fun trickplayProfiles(
            item: BaseItemDto,
            source: MediaSourceInfo,
            info: TrickplayInfo,
            sourceRuntimeMs: Long,
        ): List<IntArray> {
            val perSheet = info.tileWidth * info.tileHeight
            val runtimeMs = if (sourceRuntimeMs > 0) sourceRuntimeMs else info.thumbnailCount.toLong() * info.interval
            val times = startMs(runtimeMs)..endMs(runtimeMs)
            val sourceId = source.id?.toUUIDOrNull()

            val profiles = ArrayList<IntArray>(info.thumbnailCount)
            val pixels = IntArray(info.width * info.height)
            for (sheet in 0..(info.thumbnailCount - 1) / perSheet) {
                val bitmap = loadBitmap(api.trickplayApi.getTrickplayTileImageUrl(item.id, info.width, sheet, sourceId))
                if (bitmap == null) {
                    Timber.w("Could not load trickplay sheet %s of %s", sheet, item.name)
                    return emptyList()
                }
                for (tile in 0 until perSheet) {
                    val index = sheet * perSheet + tile
                    if (index >= info.thumbnailCount) break
                    if (index.toLong() * info.interval !in times) continue
                    val x = (tile % info.tileWidth) * info.width
                    val y = (tile / info.tileWidth) * info.height
                    if (x + info.width > bitmap.width || y + info.height > bitmap.height) continue
                    bitmap.getPixels(pixels, 0, info.width, x, y, info.width, info.height)
                    profiles.add(LetterboxDetector.profile(pixels, info.width, 0, 0, info.width, info.height))
                }
            }
            return profiles
        }

        private suspend fun loadBitmap(url: String): Bitmap? {
            val result =
                context.imageLoader.execute(
                    ImageRequest
                        .Builder(context)
                        .data(url)
                        .allowHardware(false)
                        .bitmapConfig(Bitmap.Config.ARGB_8888)
                        // A sheet has 20+ MB, do not push all posters out of the cache
                        .memoryCachePolicy(CachePolicy.DISABLED)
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
            private const val KEY_LENS = "lens"

            /** Prefix of stored results, change it when the analysis changes */
            private const val RESULT_VERSION = "v2_"
            private val SKIP_START = 3.minutes
            private const val SKIP_END_SHARE = 0.08
            private const val MAX_DENSE_INTERVAL_MS = 20_000
            private val ANALYSIS_TIMEOUT = 90.seconds
        }
    }
