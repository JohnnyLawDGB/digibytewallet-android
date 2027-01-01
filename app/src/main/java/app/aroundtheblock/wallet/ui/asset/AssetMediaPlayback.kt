package app.aroundtheblock.wallet.ui.asset

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.BootGuard
import app.aroundtheblock.wallet.core.media.AgreedSize
import app.aroundtheblock.wallet.core.media.AssetMediaDownloads
import app.aroundtheblock.wallet.core.media.MediaCheck
import app.aroundtheblock.wallet.core.media.MediaConsent
import app.aroundtheblock.wallet.core.media.MediaOutcome
import app.aroundtheblock.wallet.core.media.MediaStop
import app.aroundtheblock.wallet.core.tor.TorRoute
import app.aroundtheblock.wallet.media.AssetMediaPlayer
import app.aroundtheblock.wallet.media.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the card of the file that was tapped shows in place of its Play button. */
sealed interface MediaCardState {
    /** Before the file is here. [of] is its size once the server has said it. */
    data class Getting(val bytes: Long, val of: Long?) : MediaCardState

    class Asking(val question: MediaQuestion, val answer: (Boolean) -> Unit) : MediaCardState

    data class Opening(val check: MediaCheck) : MediaCardState
    data class Playing(val at: PlaybackState.Ready, val check: MediaCheck) : MediaCardState

    data class Said(val message: MediaMessage) : MediaCardState
}

/** The one file, by the address the metadata gives it, that was tapped last. */
data class ActiveMedia(val url: String, val state: MediaCardState)

/**
 * One tap on Play, from the start-up gate to the end of the file, for the one screen it is on. At most one file at
 * a time, in the app and here. Everything is for the main thread.
 *
 * Nothing is asked of the network before a tap. What ends a tap by itself (a lock, a wipe, a route change, a limit)
 * ends it in [AssetMediaDownloads] and [AssetMediaPlayer]; this follows them. [stop] is for what only a screen knows.
 */
class AssetMediaPlayback internal constructor(
    private val fetch: suspend (cid: String, consent: MediaConsent, onBytes: (Long) -> Unit) -> MediaOutcome,
    private val stopFetch: (MediaStop) -> Unit,
    private val player: AssetMediaPlayer,
    /** [BootGuard.settled]. */
    private val settled: () -> Boolean,
    private val metered: () -> Boolean,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _active = MutableStateFlow<ActiveMedia?>(null)
    val active: StateFlow<ActiveMedia?> = _active.asStateFlow()

    /** The picture that plays is shown in a window of its own, over the whole screen. */
    var fullScreen by mutableStateOf(false)

    private var tap: Job? = null
    internal var view: SurfaceView? = null
        private set

    /**
     * The user tapped Play, or Try again, on [file]. It plays for as long as [owner], the screen, is started. A
     * second tap while the first is under way is a slip, and would cost another request: it does nothing.
     */
    @MainThread
    fun play(file: AssetMediaFile, owner: LifecycleOwner) {
        val cid = file.fileId?.takeIf { file.offer == MediaOffer.PLAY } ?: return
        if (_active.value?.let { it.url == file.url && it.state !is MediaCardState.Said } == true) return
        stop(MediaStop.REPLACED)
        if (!settled()) return show(file, MediaCardState.Said(AssetMediaWords.STARTING))
        player.refusal()?.let { why -> return show(file, AssetMediaWords.of(why)) }
        tap = scope.launch {
            val outcome = get(file, cid)
            val message = if (outcome is MediaOutcome.Ready) playToEnd(file, outcome, owner) else AssetMediaWords.of(outcome, now())
            show(file, message)
            val until = message?.notBefore ?: return@launch
            // In steps: a phone that slept in between is asked for the time again.
            while (now() < until) delay((until - now()).coerceAtMost(CLOCK_STEP_MS))
            _active.value = null
        }
    }

    private suspend fun get(file: AssetMediaFile, cid: String): MediaOutcome = coroutineScope {
        val arrived = MutableStateFlow(0L)
        var size: Long? = null
        show(file, MediaCardState.Getting(0, null))
        // A child of the tap, so that nothing it shows can come after a stop.
        val progress = launch {
            arrived.collect { bytes ->
                if (bytes > 0) show(file, MediaCardState.Getting(bytes, size))
                delay(PROGRESS_MS)
            }
        }
        try {
            fetch(cid, Consent(file) { size = it }, { arrived.value = it })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No file a stranger made may end the app.
            Log.w(TAG, "fetch threw ${e.javaClass.simpleName}")
            MediaOutcome.Failed
        } finally {
            progress.cancel()
        }
    }

    /** Null, or why it ended. [AssetMediaPlayer.play] sets its state before it returns: no state here is an earlier file's. */
    private suspend fun playToEnd(file: AssetMediaFile, ready: MediaOutcome.Ready, owner: LifecycleOwner): MediaMessage? {
        player.play(ready, owner)
        val over = player.state.onEach { at ->
            when (at) {
                is PlaybackState.Ready -> show(file, MediaCardState.Playing(at, ready.check))
                PlaybackState.Opening -> show(file, MediaCardState.Opening(ready.check))
                PlaybackState.Idle, is PlaybackState.Over -> Unit
            }
        }.first { it is PlaybackState.Over } as PlaybackState.Over
        return AssetMediaWords.of(over.why)
    }

    private inner class Consent(private val file: AssetMediaFile, private val sizeKnown: (Long?) -> Unit) : MediaConsent {
        private var agreed: MediaQuestion? = null

        override suspend fun directWithTorOn(): Boolean = ask(AssetMediaWords.beforeGoingDirect(metered()))

        override suspend fun download(size: AgreedSize, route: TorRoute): Boolean {
            sizeKnown(size.declared)
            val question = AssetMediaWords.beforeDownload(size, route, metered(), agreed)
            if (question != null && !ask(question)) return false
            show(file, MediaCardState.Getting(0, size.declared))
            return true
        }

        private suspend fun ask(question: MediaQuestion): Boolean {
            val answer = CompletableDeferred<Boolean>()
            show(file, MediaCardState.Asking(question) { answer.complete(it) })
            return answer.await().also { yes ->
                if (yes) { agreed = question; show(file, MediaCardState.Getting(0, null)) }
            }
        }
    }

    private fun show(file: AssetMediaFile, state: MediaCardState) { _active.value = ActiveMedia(file.url, state) }
    private fun show(file: AssetMediaFile, message: MediaMessage?) {
        if (message == null) _active.value = null else show(file, MediaCardState.Said(message))
    }

    /** Ends the download or the playback, whichever there is, and the card is as before the tap. */
    @MainThread
    fun stop(why: MediaStop) {
        val ending = tap ?: run { _active.value = null; return }
        tap = null
        ending.cancel()
        stopFetch(why)
        player.stop()
        view = null
        fullScreen = false
        _active.value = null
    }

    /** [stop], unless nothing but a message is on the card: one may say until when the server is not asked. */
    @MainThread
    fun background() { if (_active.value?.state !is MediaCardState.Said) stop(MediaStop.BACKGROUND) }

    @MainThread fun pause() = player.pause()
    @MainThread fun resume() = player.resume()
    @MainThread fun seekTo(positionMs: Long) = player.seekTo(positionMs)
    @MainThread fun setMuted(muted: Boolean) = player.setMuted(muted)

    /** The picture goes to [shown], and the same playback goes on there. */
    @MainThread fun showOn(shown: SurfaceView) { view = shown; player.setView(shown) }

    /** [gone] is no longer on screen. It may already have handed the picture to another view. */
    @MainThread fun hideFrom(gone: SurfaceView) { if (view === gone) { view = null; player.setView(null) } }

    private companion object {
        const val TAG = "AssetMediaPlayback"
        const val PROGRESS_MS = 200L
        const val CLOCK_STEP_MS = 30_000L
    }
}

/** Holds the detail screen's playback, and ends it with the screen. */
@HiltViewModel
class AssetMediaViewModel @Inject constructor(
    downloads: AssetMediaDownloads,
    player: AssetMediaPlayer,
    @ApplicationContext context: Context,
) : ViewModel() {
    val android: Int = Build.VERSION.SDK_INT

    val playback = AssetMediaPlayback(
        downloads::fetch, downloads::stop, player,
        settled = { BootGuard.settled(context) },
        metered = { context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true },
        scope = viewModelScope,
    )

    override fun onCleared() = playback.stop(MediaStop.LEFT)
}
