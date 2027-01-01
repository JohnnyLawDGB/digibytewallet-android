package app.aroundtheblock.wallet.media

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.BundledExtractorsAdapter
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.extractor.Extractor
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.media.AssetMediaStores
import app.aroundtheblock.wallet.core.media.MediaContainer
import app.aroundtheblock.wallet.core.media.MediaOutcome
import app.aroundtheblock.wallet.core.media.MediaStop
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import androidx.media3.common.util.Log as Media3Log

sealed interface PlaybackState {
    data object Idle : PlaybackState
    data object Opening : PlaybackState

    /**
     * [durationMs] is what the file says, when it says. [width] and [height] are the picture as shown, 0 until
     * there is one; [hasPicture] is known before that. Not [canSeek] for an MP4 laid out in fragments.
     */
    data class Ready(
        val playing: Boolean, val positionMs: Long, val durationMs: Long?, val canSeek: Boolean, val muted: Boolean,
        val width: Int = 0, val height: Int = 0, val hasPicture: Boolean = false,
    ) : PlaybackState

    /** The player is gone. Playing again is another tap, from the fetch on. */
    data class Over(val why: PlaybackEnd) : PlaybackState
}

/**
 * Plays one downloaded file, once. Design: `docs/superpowers/specs/2026-11-22-asset-media-player-design.md`,
 * whose section 14 is as built.
 *
 * It reads one local file ([OneFileSource]) with the parser for the container the wallet found
 * ([HeldExtractor]), and has no means to do anything else: no address, playlist, licence server, subtitle,
 * media session, notification or wake lock. A track is refused before there is a decoder ([TrackRules]).
 *
 * The player is released, and the file closed, when it ends, on any error or limit, when the wallet is not
 * unlocked, when [play]'s owner stops, on another [play], when another file is fetched, and before the
 * wallet's files are deleted. Everything but [letGo] is for the main thread.
 */
@OptIn(UnstableApi::class)
class AssetMediaPlayer internal constructor(
    context: Context,
    private val walletId: String,
    private val walletState: StateFlow<WalletState>,
    private val android: Int = Build.VERSION.SDK_INT,
    private val decoders: MediaCodecSelector = MediaCodecSelector.DEFAULT,
    private val heap: PlaybackWatch.Heap = PlaybackWatch.Heap.OfThisProcess,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val parsers: (MediaContainer, buffered: () -> Int) -> Array<Extractor> = HeldExtractor::of,
) : AssetMediaStores.Reader {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    /** Written on the main thread. */
    @Volatile private var session: Session? = null

    /** What Media3 tells of a picture's size or a lost audio focus, for tests: their decoders draw nothing. */
    internal val listener: Player.Listener? get() = session

    /** Null when a file could be played now. Ask before the download: nothing is fetched for a phone that cannot play it. */
    fun refusal(): PlaybackEnd? = when {
        !playsOn(android) -> PlaybackEnd.CANNOT_PLAY_FORMAT
        !PlaybackWatch.roomToStart(heap) -> PlaybackEnd.LOW_MEMORY
        else -> null
    }

    /** Opens [ready] and plays it for as long as [owner], the screen it is on, is started. */
    @MainThread
    fun play(ready: MediaOutcome.Ready, owner: LifecycleOwner) {
        session?.end(PlaybackEnd.STOPPED)
        val refusal = refusal()
        if (refusal != null) { _state.value = PlaybackState.Over(refusal); return }
        _state.value = PlaybackState.Opening
        Session(ready, owner.lifecycle).also { session = it }.start()
    }

    @MainThread fun pause() { session?.player?.pause() }
    @MainThread fun resume() { session?.player?.play() }
    @MainThread fun stop() { session?.end(PlaybackEnd.STOPPED) }
    @MainThread fun seekTo(positionMs: Long) { session?.run { player?.seekTo(positionMs); show() } }
    @MainThread fun setMuted(muted: Boolean) { session?.run { player?.volume = if (muted) 0f else 1f; show() } }

    /** Where the picture goes; null takes it away. The same playback goes on in another view. */
    @MainThread fun setView(view: SurfaceView?) { session?.player?.setVideoSurfaceView(view) }

    /** Closes the file at once, whatever the main thread is doing, and waits a moment for the player to be released there. */
    override fun letGo(why: MediaStop) {
        val ending = session ?: return
        ending.closeFile()
        if (Looper.myLooper() == main.looper) return ending.end(PlaybackEnd.STOPPED)
        val released = CountDownLatch(1)
        main.post { ending.end(PlaybackEnd.STOPPED); released.countDown() }
        if (!released.await(RELEASE_WAIT_MS, TimeUnit.MILLISECONDS)) Log.w(TAG, "the player was still there after $RELEASE_WAIT_MS ms; its file is closed")
    }

    /** One tap's playback. */
    private inner class Session(private val ready: MediaOutcome.Ready, private val lifecycle: Lifecycle) : Player.Listener, LifecycleEventObserver, ComponentCallbacks2 {
        private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
        private val watch = PlaybackWatch(clockMs, heap)
        private val source = OneFileSource(ready.file, ready.media.start)
        private var over = false
        var player: ExoPlayer? = null
            private set

        fun closeFile() = source.letGo()

        fun start() {
            if (!AssetMediaStores.register(this@AssetMediaPlayer, walletId)) return end(PlaybackEnd.STOPPED)
            context.registerComponentCallbacks(this)
            lifecycle.addObserver(this)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return end(PlaybackEnd.STOPPED)
            scope.launch {
                walletState.first { it !is WalletState.Unlocked }
                end(PlaybackEnd.STOPPED)
            }
            if (over) return
            player = build(ready.media.container, source).also {
                it.addListener(this)
                it.playWhenReady = true
                it.prepare()
            }
            scope.launch {
                while (true) {
                    delay(CHECK_MS)
                    val at = player
                    val why = watch.check(at?.isReady() == true, at?.isPlaying == true, at?.currentPosition ?: 0)
                    if (why != null) end(why) else show()
                }
            }
        }

        fun show() {
            val at = player ?: return
            if (over || !at.isReady()) return
            val size = at.videoSize
            _state.value = PlaybackState.Ready(
                playing = at.isPlaying,
                positionMs = at.currentPosition,
                durationMs = at.duration.takeIf { it != C.TIME_UNSET },
                canSeek = at.isCurrentMediaItemSeekable,
                muted = at.volume == 0f,
                width = MediaLimits.shownWidth(size.width, size.pixelWidthHeightRatio),
                height = size.height,
                hasPicture = at.currentTracks.containsType(C.TRACK_TYPE_VIDEO),
            )
        }

        fun end(why: PlaybackEnd, cause: Throwable? = null) {
            if (over) return
            over = true
            scope.cancel()
            closeFile()
            player?.release()
            player = null
            lifecycle.removeObserver(this)
            context.unregisterComponentCallbacks(this)
            AssetMediaStores.remove(this@AssetMediaPlayer)
            if (session === this) session = null
            _state.value = PlaybackState.Over(why)
            Log.i(TAG, "over: $why${cause?.let { " (${it.javaClass.simpleName})" } ?: ""}")
        }

        override fun onEvents(player: Player, events: Player.Events) = show()

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) end(PlaybackEnd.FINISHED)
        }

        override fun onPlayerError(error: PlaybackException) {
            end(reason(error), causes(error).last())
        }

        /** Every track here is one [TrackRules] let through. One that is left out has no decoder on this phone. */
        override fun onTracksChanged(tracks: Tracks) {
            val out = tracks.groups.firstOrNull { !it.isSelected && !tracks.isTypeSelected(it.type) } ?: return
            val format = out.getTrackFormat(0)
            end(if (out.type == C.TRACK_TYPE_VIDEO) notTaken(decodersFor(format), format) else PlaybackEnd.CANNOT_PLAY_FORMAT)
        }

        /** Behind [H264Sizes] and [VpSizes]: a picture they did not see. The decoder has met it by now; it gets no more. */
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize != VideoSize.UNKNOWN && !MediaLimits.fits(videoSize.width, videoSize.height)) end(PlaybackEnd.PICTURE_TOO_LARGE)
        }

        /** Another app has the sound, or a call does. It is not taken back when they are done. */
        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) player?.pause()
        }

        override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) end(PlaybackEnd.STOPPED)
        }

        @Suppress("DEPRECATION")
        override fun onTrimMemory(level: Int) {
            when {
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> end(PlaybackEnd.LOW_MEMORY)
                // These say where the app is, and not that it is short of memory: hidden, which comes just before its
                // screen stops, and then how far down the list of apps to end.
                level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> end(PlaybackEnd.STOPPED)
            }
        }

        @Deprecated("the older form of onTrimMemory")
        override fun onLowMemory() = end(PlaybackEnd.LOW_MEMORY)
        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }

    private fun decodersFor(format: Format): List<MediaCodecInfo> = try {
        TrackRules.decoders(decoders).getDecoderInfos(format.sampleMimeType.orEmpty(), false, false)
    } catch (_: MediaCodecUtil.DecoderQueryException) {
        emptyList()
    }

    private fun Player.isReady() = playbackState == Player.STATE_READY || (playbackState == Player.STATE_BUFFERING && !currentTracks.isEmpty)

    /** Every part is named here. None is Media3's default set, which can open addresses, licences and every container. */
    private fun build(container: MediaContainer, source: OneFileSource): ExoPlayer {
        // Its messages repeat what a file says about itself, and its paths.
        Media3Log.setLogLevel(Media3Log.LOG_LEVEL_OFF)
        val allocator = DefaultAllocator(/* trimOnReset = */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
        val sources = ProgressiveMediaSource.Factory(
            source,
            { BundledExtractorsAdapter { parsers(container, allocator::getTotalBytesAllocated) } },
            { DrmSessionManager.DRM_UNSUPPORTED },
            NoSecondTry,
            LOAD_CHECK_BYTES,
        )
        return builder(sources, allocator).build().apply { setMediaSource(sources.createMediaSource(MediaItem.fromUri(OneFileSource.URI))) }
    }

    /**
     * No second decoder is tried when the phone's first choice does not start: it would be one more piece of
     * vendor code for a stranger's file to reach, picked by the file's own failure. It ends with [PlaybackEnd.PHONE_FAILED].
     */
    internal fun builder(sources: MediaSource.Factory, allocator: DefaultAllocator): ExoPlayer.Builder {
        val selector = TrackRules.decoders(decoders)
        val renderers = RenderersFactory { handler, video, audio, _, _ ->
            arrayOf<Renderer>(
                MediaCodecVideoRenderer.Builder(context).setMediaCodecSelector(selector).setEventHandler(handler).setEventListener(video).build(),
                MediaCodecAudioRenderer(context, selector, handler, audio),
            )
        }
        val load = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .setTargetBufferBytes(MediaLimits.BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(0, false)
            .build()
        val tracks = DefaultTrackSelector(context).apply {
            setParameters(buildUponParameters().setExceedRendererCapabilitiesIfNecessary(false))
        }
        return ExoPlayer.Builder(context, renderers, sources)
            .setLooper(main.looper)
            .setLoadControl(load)
            .setTrackSelector(tracks)
            .setBandwidthMeter(NoMeter)
            .setUsePlatformDiagnostics(false)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setStuckBufferingDetectionTimeoutMs(MediaLimits.NO_PROGRESS_MS)
            .setStuckPlayingDetectionTimeoutMs(MediaLimits.NO_PROGRESS_MS)
    }

    /** Media3's own listens to the phone's network. */
    private object NoMeter : BandwidthMeter by BandwidthMeter.NO_OP

    /** A local file that failed once fails again. */
    private object NoSecondTry : DefaultLoadErrorHandlingPolicy(0) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long = C.TIME_UNSET
    }

    companion object {
        private const val TAG = "AssetMediaPlayer"
        private const val CHECK_MS = 250L

        /** Media3's codes for a decoder (4001 to 4999) and for the phone's sound output (5001 to 5999). */
        private val PHONE_ERRORS = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..5_999
        private const val RELEASE_WAIT_MS = 2_000L

        /** How much is read between two looks at what is buffered. */
        private const val LOAD_CHECK_BYTES = 64 * 1024

        /**
         * Android 9's decoders get no more security fixes. It plays only once the measurement of the design's 4.6
         * has passed on the Note 8 (owner, 2026-12-31). Android 8 never does: nothing there has been measured.
         */
        private const val ANDROID_9_MEASURED = false

        private fun causes(error: Throwable) = generateSequence(error) { it.cause }.take(16).toList()

        /**
         * A file is called broken only for what the file did. Running out of memory comes here from the loading thread;
         * on the playback thread Media3 does not catch an Error, and it ends the app.
         */
        internal fun reason(error: PlaybackException): PlaybackEnd {
            val causes = causes(error)
            return causes.firstNotNullOfOrNull { (it as? MediaRefused)?.why } ?: when {
                tooSmall(causes, error) -> PlaybackEnd.PICTURE_TOO_SMALL
                causes.any { it is OutOfMemoryError } -> PlaybackEnd.LOW_MEMORY
                // The timeout is Media3's, when nothing has moved for a while, and the runtime check is whatever the
                // playback thread ran into, a decoder that is gone among them. Who is to blame is not known.
                error.errorCode in PHONE_ERRORS || error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK -> PlaybackEnd.PHONE_FAILED
                else -> PlaybackEnd.BROKEN
            }
        }

        /**
         * Why none of this phone's [decoders] takes [format]. Its size, when all of them say that it is too large, or
         * all that it is too small; one that takes the size, and not as many pictures a second, has no say. Anything
         * else, and what is not clear, is a format it cannot play.
         */
        internal fun notTaken(decoders: List<MediaCodecInfo>, format: Format): PlaybackEnd =
            decoders.filterNot { tooSlow(it, format) }.map { sizeSaid(it, format) }.distinct().singleOrNull() ?: PlaybackEnd.CANNOT_PLAY_FORMAT

        private fun tooSlow(decoder: MediaCodecInfo, format: Format): Boolean {
            fun takes(rate: Float) = decoder.isVideoSizeAndRateSupported(format.width, format.height, rate.toDouble())
            return takes(Format.NO_VALUE.toFloat()) && !takes(format.frameRate)
        }

        /** What [decoder] says of the size of [format], either way up; null when that is not what it does not take, or not clear. */
        private fun sizeSaid(decoder: MediaCodecInfo, format: Format): PlaybackEnd? {
            val sizes = decoder.capabilities?.videoCapabilities ?: return null
            val wide = sizes.supportedWidths; val high = sizes.supportedHeights
            val long = max(format.width, format.height); val short = min(format.width, format.height)
            var large = long > max(wide.upper, high.upper) || short > min(wide.upper, high.upper)
            var small = long < max(wide.lower, high.lower) || short < min(wide.lower, high.lower)
            // Each side can be within its range and the two together over the whole: a decoder's level says so.
            if (!large && !small) try {
                val left = sizes.getSupportedHeightsFor(format.width)
                large = format.height > left.upper
                small = format.height < left.lower
            } catch (_: IllegalArgumentException) {
                return null
            }
            return if (large == small) null else if (large) PlaybackEnd.PICTURE_TOO_LARGE_FOR_PHONE else PlaybackEnd.PICTURE_TOO_SMALL
        }

        /**
         * A decoder refused what it was told of the picture, and says that it takes none as small: Media3 goes by
         * another measure on some phones, and tries it all the same. When it says that the picture is too large, another
         * decoder of this phone, or that other measure, has said that it is not, or it would not have come to this: so
         * nothing is said of the size.
         */
        private fun tooSmall(causes: List<Throwable>, error: PlaybackException): Boolean {
            val decoder = causes.firstNotNullOfOrNull { (it as? MediaCodecRenderer.DecoderInitializationException)?.codecInfo } ?: return false
            val format = (error as? ExoPlaybackException)?.rendererFormat ?: return false
            return causes.any { it is IllegalArgumentException } && sizeSaid(decoder, format) == PlaybackEnd.PICTURE_TOO_SMALL
        }

        fun playsOn(android: Int): Boolean = android >= Build.VERSION_CODES.Q || (ANDROID_9_MEASURED && android == Build.VERSION_CODES.P)

        /** The app's one player, for the wallet this process runs. */
        fun create(context: Context, walletManager: WalletManager) =
            AssetMediaPlayer(context, ActiveWallet.scope(context).walletId, walletManager.walletState)
    }
}
