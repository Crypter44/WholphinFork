package com.github.damontecres.wholphin.services

import android.media.MediaMetadataRetriever
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Reads still frames directly out of a video file on the server, for movies without trickplay images.
 */
object VideoFrameSampler {
    const val WIDTH = 320

    /** Up to this many frames are taken over the whole movie */
    const val COUNT = 60

    /** Has no common factor with [COUNT], so every position comes up once */
    private const val STEP = 37

    /**
     * Adds the row profiles (see [LetterboxDetector.profile]) of frames spread evenly from [startMs] to [endMs]
     * to [samples], keyed by position. Frames that are already there are not read again, so it can be
     * interrupted and resumed. The order jumps through the movie, so any part of the frames covers all of it.
     *
     * @param videoAspect width / height the video is encoded with
     * @param keepGoing asked before each frame
     */
    suspend fun sample(
        samples: MutableMap<Int, IntArray>,
        url: String,
        headers: Map<String, String>,
        startMs: Long,
        endMs: Long,
        videoAspect: Float,
        keepGoing: () -> Boolean,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1 || endMs <= startMs) return
        withContext(Dispatchers.IO) {
            val height = (WIDTH / videoAspect).toInt()
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(url, headers)
                val pixels = IntArray(WIDTH * height)
                var failed = 0
                for (i in 0 until COUNT) {
                    val position = i * STEP % COUNT
                    if (position in samples) continue
                    coroutineContext.ensureActive()
                    if (!keepGoing()) break
                    val timeUs = (startMs + (endMs - startMs) * position / COUNT) * 1000
                    val frame =
                        retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, WIDTH, height)
                    if (frame == null) {
                        // This device cannot decode the video, do not try all the others
                        if (++failed >= 3 && samples.isEmpty()) break
                        continue
                    }
                    // The size may be off by a pixel to keep the aspect
                    if (frame.width <= WIDTH && frame.height <= height && frame.height >= height - 2) {
                        frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
                        val rows = LetterboxDetector.profile(pixels, frame.width, 0, 0, frame.width, frame.height)
                        if (samples.isEmpty() || samples.values.first().size == rows.size) samples[position] = rows
                    }
                    frame.recycle()
                }
            } finally {
                retriever.release()
            }
        }
    }
}
