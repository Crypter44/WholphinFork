package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.services.EpsonProjector.LensResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Brings the projector to the requested lens memory, one command at a time.
 *
 * Only the latest request counts. If the projector is off or still warming up, or the network fails, it is
 * tried again until it works, a newer request replaces it, or [giveUpAfter] has passed.
 *
 * @param load loads a lens memory on the projector
 * @param saveLens remembers the lens this app loaded last, also across restarts
 */
class LensSwitcher(
    scope: CoroutineScope,
    initialLens: Int?,
    private val load: suspend (Int) -> LensResult,
    private val saveLens: (Int) -> Unit,
    private val onError: suspend (String) -> Unit,
    private val retryDelay: Duration = 5.seconds,
    private val giveUpAfter: Duration = 10.minutes,
    private val maxFailures: Int = 6,
) {
    private val requests = Channel<Int>(Channel.CONFLATED)

    /** Lens memory the projector is on or on its way to, null if this app never loaded one */
    @Volatile
    var lens: Int? = initialLens
        private set

    /** Lens memory the projector confirmed last, null before the first and while a request is open */
    @Volatile
    var loadedLens: Int? = null
        private set

    init {
        scope.launch {
            var next: Int? = null
            while (true) {
                val target = next ?: requests.receive()
                next = switchTo(target)
            }
        }
    }

    fun request(lens: Int) {
        this.lens = lens
        loadedLens = null
        // Saved before the command, the app may be killed while the lens is moving
        saveLens(lens)
        requests.trySend(lens)
    }

    /** Returns a newer request that came in while waiting for a retry, or null */
    private suspend fun switchTo(target: Int): Int? {
        var failures = 0
        var waited = Duration.ZERO
        while (true) {
            val error =
                try {
                    when (load(target)) {
                        LensResult.LOADED -> {
                            Timber.i("Lens memory %s loaded", target)
                            if (lens == target) loadedLens = target
                            return null
                        }

                        LensResult.NOT_READY -> {
                            null
                        }

                        LensResult.REFUSED -> {
                            "refused lens memory $target"
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.w(ex, "Could not load lens memory %s", target)
                    ex.message ?: ex.toString()
                }
            if (error != null && ++failures >= maxFailures) {
                Timber.w("Giving up on lens memory %s: %s", target, error)
                onError(error)
                return null
            }
            if (waited >= giveUpAfter) {
                Timber.i("Projector is off, giving up on lens memory %s", target)
                return null
            }
            if (waited == Duration.ZERO) Timber.i("Lens memory %s has to wait: %s", target, error ?: "projector not on")
            withTimeoutOrNull(retryDelay) { requests.receive() }?.let { return it }
            waited += retryDelay
        }
    }
}
