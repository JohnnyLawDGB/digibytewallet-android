package app.aroundtheblock.wallet.media

import android.app.Application
import android.content.ComponentCallbacks
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.media.MediaCodecInfo.CodecProfileLevel
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.wav.WavExtractor
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.media.AssetMediaStores
import app.aroundtheblock.wallet.core.media.FileRefusal
import app.aroundtheblock.wallet.core.media.MediaCheck
import app.aroundtheblock.wallet.core.media.MediaContainer
import app.aroundtheblock.wallet.core.media.MediaFile
import app.aroundtheblock.wallet.core.media.MediaFileCheck
import app.aroundtheblock.wallet.core.media.MediaOutcome
import app.aroundtheblock.wallet.core.media.MediaStop
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The real player, with Media3's own code from the file to the decoder. The phone's decoders are stand-ins that
 * hand silence back, and note when one is made.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [PacedSound::class], manifest = Config.NONE)
class AssetMediaPlayerTest {
    @get:Rule(order = -1) val limit = PlayingTestLimit()
    @get:Rule val tmp = TemporaryFolder()

    private class Screen : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private val wallet = MutableStateFlow<WalletState>(WalletState.Unlocked)
    private var screen = Screen()
    private val heap = PlaybackWatchTest.FakeHeap()
    private var clock = 0L
    private val decoders = StandInDecoders()
    private val made get() = decoders.made
    private val asked get() = decoders.asked
    private var without by decoders::without
    private var profiles by decoders::profiles
    private val decoded get() = decoders.decoded

    private fun player(
        android: Int = 34, walletId: String = "legacy", context: Context = RuntimeEnvironment.getApplication(), clockMs: () -> Long = { clock },
        parsers: (MediaContainer, () -> Int) -> Array<Extractor> = HeldExtractor::of,
    ) = AssetMediaPlayer(context, walletId, wallet, android, decoders.selector, heap, clockMs, parsers).also { players += it }
    private val players = ArrayList<AssetMediaPlayer>()

    @After fun tearDown() {
        PacedSound.works()
        players.forEach { it.stop() }
        decoders.clear()
    }

    private fun ready(name: String, container: MediaContainer? = null): MediaOutcome.Ready {
        // A name of its own, as the cache gives it one.
        val file = tmp.newFile("bafySECRETCID-$name").apply { writeBytes(mediaBytes(name)) }
        return MediaOutcome.Ready(file, if (container != null) MediaFile(container) else MediaFileCheck.read(file) as MediaFile, MediaCheck.BY_SERVER)
    }

    /** 100 seconds of silence, 19 MB: more than the player reads ahead, so it holds the file open. */
    private fun long(): MediaOutcome.Ready {
        val file = tmp.newFile("bafySECRETCID-long").apply { writeBytes(silentWav(100)) }
        return MediaOutcome.Ready(file, MediaFile(MediaContainer.WAV), MediaCheck.BY_SERVER)
    }

    private fun until(what: String, done: () -> Boolean) = waitOnMain({ what }, done)

    private fun AssetMediaPlayer.over(): PlaybackEnd {
        until("over") { state.value is PlaybackState.Over }
        return (state.value as PlaybackState.Over).why
    }

    private fun AssetMediaPlayer.playing() = apply {
        play(long(), screen)
        until("playing") { (state.value as? PlaybackState.Ready)?.playing == true }
        assertEquals("precondition: its file is open", 1, openHere().size)
    }

    private fun openHere() = File("/proc/self/fd").listFiles().orEmpty()
        .mapNotNull { runCatching { Files.readSymbolicLink(it.toPath()).toString() }.getOrNull() }.filter { "SECRETCID" in it }

    private fun playbackThreads() = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("ExoPlayer:Playback") }

    @Test fun `every good file plays to its end, and nothing of it is left open`() {
        val expected = mapOf(
            "plain.mp4" to setOf("video/avc", "audio/mp4a-latm"), "fragmented.mp4" to setOf("video/avc", "audio/mp4a-latm"),
            "portrait.mp4" to setOf("video/avc"), "tall.mp4" to setOf("video/avc"), "sound.m4a" to setOf("audio/mp4a-latm"), "bare.mp3" to setOf("audio/mpeg"),
            "sound.wav" to emptySet(), "chapters.m4b" to setOf("audio/mp4a-latm"),
        )
        for ((name, decoders) in expected) {
            made.clear()
            val player = player()
            player.play(ready(name), screen)
            player.setView(android.view.SurfaceView(RuntimeEnvironment.getApplication()))
            var seen: PlaybackState.Ready? = null
            until("$name over") { (player.state.value as? PlaybackState.Ready)?.let { seen = it }; player.state.value is PlaybackState.Over }
            assertEquals(name, PlaybackEnd.FINISHED, player.over())
            assertTrue("$name: a state while it played", seen != null)
            assertEquals("$name: can be moved in", name != "fragmented.mp4", seen!!.canSeek)
            // Without a surface no picture is decoded; the sound is what must have been.
            assertEquals("$name: decoders", decoders.filter { it.startsWith("audio") }.toSet(), made.filter { it.startsWith("audio") }.toSet())
            assertEquals("$name: still open", emptyList<String>(), openHere())
        }
        assertEquals("players left running", 0, playbackThreads())
    }

    @Test fun `a refused track ends it before any decoder is asked for`() {
        val expected = mapOf(
            "hevc.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT, "ac3.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT, "cropped.mp4" to PlaybackEnd.PICTURE_TOO_LARGE,
            // No description in the setup; a large one, cropped, inside the only sample.
            "inband.mp4" to PlaybackEnd.PICTURE_TOO_LARGE,
            "two-videos.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT, "90fps.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT, "4k.mp4" to PlaybackEnd.PICTURE_TOO_LARGE,
        )
        for ((name, why) in expected) {
            val player = player()
            // Given as if the check before opening had let it through: it refuses some of these itself.
            player.play(ready(name, MediaContainer.MP4), screen)
            assertEquals(name, why, player.over())
            // What only a sample says is found on the way to the decoder, which is chosen by then, and has been given nothing.
            if (name == "inband.mp4") { asked.clear(); made.clear() }
            assertEquals("$name: asked for", emptyList<String>(), asked.toList())
            assertEquals("$name: given to a decoder", 0, decoded.get())
            assertEquals("$name: made", emptyList<String>(), made.toList())
        }
    }

    @Test fun `a track its parser calls protected is refused before any decoder is asked for`() {
        val drm = DrmInitData(DrmInitData.SchemeData(C.UUID_NIL, MimeTypes.VIDEO_MP4, ByteArray(4)))
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setChannelCount(1).setSampleRate(48_000).setDrmInitData(drm).build()
        // The check before opening refuses an encrypted file, so the parser here is one that found what it did not.
        val player = player(parsers = { container, buffered ->
            arrayOf(HeldExtractor(object : Extractor by WavExtractor() {
                override fun init(output: ExtractorOutput) {
                    output.track(0, C.TRACK_TYPE_AUDIO).format(format)
                    output.endTracks()
                    output.seekMap(SeekMap.Unseekable(1_000_000))
                }
                override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = Extractor.RESULT_END_OF_INPUT
            }, container, buffered))
        })
        player.play(ready("sound.m4a"), screen)
        assertEquals(PlaybackEnd.PROTECTED, player.over())
        assertEquals(emptyList<String>(), asked.toList() + made)
        assertEquals(FileRefusal.PROTECTED, MediaFileCheck.read(mediaFile("protected.mp4")))
    }

    @Test fun `only the parser for the container it was told is used`() {
        // Every one of these is a good file, given as something else.
        val containers = MediaContainer.entries
        for ((name, own) in listOf("bare.mp3" to MediaContainer.MP3, "sound.m4a" to MediaContainer.MP4, "sound.wav" to MediaContainer.WAV)) {
            for (container in containers - own) {
                val player = player()
                player.play(ready(name, container).also { tmp.root.listFiles()!!.filter { f -> f != it.file }.forEach(File::delete) }, screen)
                val why = player.over()
                assertTrue("$name as $container: $why", why == PlaybackEnd.BROKEN || why == PlaybackEnd.CANNOT_PLAY_FORMAT || (container == MediaContainer.MP3 && why == PlaybackEnd.FINISHED))
                File(tmp.root, "bafySECRETCID-$name").delete()
            }
        }
    }

    @Test fun `a codec this phone has no decoder for is said, not skipped`() {
        without = setOf(MimeTypes.VIDEO_H264)
        val player = player()
        player.play(ready("plain.mp4"), screen)
        assertEquals("sound without the picture", PlaybackEnd.CANNOT_PLAY_FORMAT, player.over())
        without = emptySet()
        profiles = listOf(CodecProfileLevel.AVCProfileBaseline)
        tmp.root.listFiles()!!.forEach { it.delete() }
        val other = player()
        other.play(ready("plain.mp4"), screen)
        assertEquals("a profile its decoder does not have", PlaybackEnd.CANNOT_PLAY_FORMAT, other.over())
        profiles = listOf(CodecProfileLevel.AVCProfileHigh)
        decoders.highest = CodecProfileLevel.AVCLevel42 // 1080p at 60 pictures a second, and no larger picture
        val third = player()
        third.play(ready("tall.mp4"), screen)
        assertEquals("a picture too tall for its decoder", PlaybackEnd.PICTURE_TOO_LARGE_FOR_PHONE, third.over())
    }

    @Test fun `whatever a parser throws ends playback, and the file is called bad only for what the file did`() {
        for (thrown in listOf(IllegalStateException("x"), ArrayIndexOutOfBoundsException(), OutOfMemoryError("x"), IOException("x"))) {
            val player = player(parsers = { container, buffered ->
                arrayOf(object : Extractor by HeldExtractor.of(container, buffered)[0] {
                    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = throw thrown
                })
            })
            player.play(ready("sound.wav").also { it.file.deleteOnExit() }, screen)
            assertEquals(thrown.javaClass.simpleName, if (thrown is OutOfMemoryError) PlaybackEnd.LOW_MEMORY else PlaybackEnd.BROKEN, player.over())
            assertEquals(emptyList<String>(), openHere())
            tmp.root.listFiles()!!.forEach { it.delete() }
        }
        // And for real: a file cut off in its header.
        val cut = ready("sound.m4a").also { it.file.writeBytes(it.file.readBytes().copyOf(600)) }
        val player = player()
        player.play(cut, screen)
        assertEquals(PlaybackEnd.BROKEN, player.over())
        assertEquals(emptyList<String>(), openHere())
    }

    @Test fun `the player is gone and its file closed on every way out`() {
        val ways = mapOf<String, (AssetMediaPlayer) -> Unit>(
            "lock" to { wallet.value = WalletState.Locked },
            "screen stopped" to { screen.registry.currentState = Lifecycle.State.CREATED },
            "screen gone" to { screen.registry.currentState = Lifecycle.State.DESTROYED },
            "the user" to { it.stop() },
            "a fetch, a wipe, a removal" to { it.letGo(MediaStop.CLOSED) },
            "its store closed" to { AssetMediaStores.close("another") },
            "low memory" to { RuntimeEnvironment.getApplication().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) },
            // Each of these only says that the app is no longer in front. The first comes before the screen stops.
            "the app is hidden" to { RuntimeEnvironment.getApplication().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) },
            "the app is in the background" to { RuntimeEnvironment.getApplication().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) },
            "the app is next to go" to { RuntimeEnvironment.getApplication().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE) },
        )
        for ((name, leave) in ways) {
            wallet.value = WalletState.Unlocked
            screen = Screen()
            val player = player().playing()
            tmp.root.listFiles()!!.forEach { it.delete() }
            leave(player)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(name, if (name == "low memory") PlaybackEnd.LOW_MEMORY else PlaybackEnd.STOPPED, (player.state.value as? PlaybackState.Over)?.why)
            until("$name: its thread is gone") { playbackThreads() == 0 }
            assertEquals(name, emptyList<String>(), openHere())
        }
    }

    @Test fun `from another thread the file is closed at once, even while the main thread is busy`() {
        val player = player().playing()
        val other = thread { player.letGo(MediaStop.CLOSED) }
        val end = System.nanoTime() + 1_000_000_000
        // The main thread is this one, and does nothing.
        while (openHere().isNotEmpty() && System.nanoTime() < end) Thread.sleep(5)
        assertEquals(emptyList<String>(), openHere())
        until("released on the main thread") { !other.isAlive }
        assertEquals(PlaybackEnd.STOPPED, player.over())
    }

    @Test fun `it does not start for a locked wallet, a stopped screen, a small heap or an old Android`() {
        fun tried(player: AssetMediaPlayer) = player.also { it.play(ready("sound.wav"), screen) }.over().also { tmp.root.listFiles()!!.forEach { f -> f.delete() } }
        assertEquals(PlaybackEnd.CANNOT_PLAY_FORMAT, tried(player(android = 28)))
        assertEquals(listOf(false, false, false, true), listOf(26, 27, 28, 29).map(AssetMediaPlayer::playsOn))
        wallet.value = WalletState.Locked
        assertEquals(PlaybackEnd.STOPPED, tried(player()))
        wallet.value = WalletState.Unlocked
        screen.registry.currentState = Lifecycle.State.CREATED
        assertEquals(PlaybackEnd.STOPPED, tried(player()))
        screen.registry.currentState = Lifecycle.State.RESUMED
        heap.free = 80L shl 20
        assertEquals(PlaybackEnd.LOW_MEMORY, player().refusal())
        assertEquals(PlaybackEnd.LOW_MEMORY, tried(player()))
        assertEquals(0, playbackThreads())
    }

    @Test fun `a second tap ends the first, and pause, move and mute do what they say`() {
        val player = player().playing()
        player.pause()
        until("paused") { (player.state.value as PlaybackState.Ready).run { !playing } }
        player.setMuted(true)
        player.seekTo(0)
        assertEquals(true to 0L, (player.state.value as PlaybackState.Ready).run { muted to positionMs })
        player.play(ready("bare.mp3"), screen)
        assertEquals(PlaybackState.Opening, player.state.value)
        until("one player") { playbackThreads() <= 1 }
        assertEquals(PlaybackEnd.FINISHED, player.over())
    }

    @Test fun `a picture that grows while it plays ends it, and lost sound pauses it for good`() {
        val player = player().playing()
        player.listener!!.onVideoSizeChanged(VideoSize(1_080, 1_920))
        player.listener!!.onVideoSizeChanged(VideoSize(1_080, 2_400))
        assertTrue("within the limit", player.state.value is PlaybackState.Ready)
        player.listener!!.onVideoSizeChanged(VideoSize.UNKNOWN)
        assertTrue("no picture at the moment", player.state.value is PlaybackState.Ready)
        player.listener!!.onPlaybackSuppressionReasonChanged(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
        player.listener!!.onPlaybackSuppressionReasonChanged(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
        until("paused") { (player.state.value as? PlaybackState.Ready)?.playing == false }
        player.listener!!.onVideoSizeChanged(VideoSize(1_440, 2_400))
        assertEquals(PlaybackEnd.PICTURE_TOO_LARGE, (player.state.value as PlaybackState.Over).why)
    }

    @Test fun `a decoder that does not start is the phone's failure, and no second one is tried`() {
        decoders.fails = IllegalStateException("the codec service said no")
        val player = player()
        player.play(ready("bare.mp3"), screen)
        assertEquals(PlaybackEnd.PHONE_FAILED, player.over())
        assertEquals(listOf(MimeTypes.AUDIO_MPEG), made.toList())
    }

    @Test fun `no file of a closed store is opened`() {
        AssetMediaStores.close("gone")
        val player = player(walletId = "gone")
        player.play(ready("sound.wav"), screen)
        assertEquals("at once", PlaybackState.Over(PlaybackEnd.STOPPED), player.state.value)
        assertEquals(0, playbackThreads())
    }

    @Test fun `heap that runs short while it plays ends it`() {
        val player = player().playing()
        heap.free = 10L shl 20
        assertEquals(PlaybackEnd.LOW_MEMORY, player.over())
    }

    @Test fun `a file that does not open within ten seconds is given up`() {
        val player = player(parsers = { container, buffered ->
            arrayOf(HeldExtractor(object : Extractor by WavExtractor() {
                override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int { Thread.sleep(5); return Extractor.RESULT_CONTINUE }
            }, container, buffered))
        })
        player.play(ready("sound.wav"), screen)
        fun aMoment() = repeat(60) { shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS) }
        aMoment()
        clock += 9_900
        aMoment()
        assertEquals("precondition: still opening", PlaybackState.Opening, player.state.value)
        clock += 101
        // Media3's own limit is 5 seconds by its own clock, of which 2 have gone by here.
        aMoment()
        assertEquals(PlaybackState.Over(PlaybackEnd.BROKEN), player.state.value)
    }

    @Test fun `a file that stops giving anything while it plays is not called damaged`() {
        val player = player(parsers = { container, buffered ->
            arrayOf(object : Extractor by HeldExtractor.of(container, buffered)[0] {
                private val parser = HeldExtractor.of(container, buffered)[0]
                private var turns = 0
                override fun init(output: ExtractorOutput) = parser.init(output)
                override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
                    if (turns++ < 40) parser.read(input, seekPosition) else { Thread.sleep(2); Extractor.RESULT_CONTINUE }
            })
        })
        player.play(long(), screen)
        until("playing") { player.state.value is PlaybackState.Ready }
        assertEquals(PlaybackEnd.PHONE_FAILED, player.over())
    }

    @Test fun `each error says what is known of it`() {
        fun why(code: Int, cause: Throwable? = null) = AssetMediaPlayer.reason(PlaybackException(null, cause, code))
        val phone = listOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED, PlaybackException.ERROR_CODE_TIMEOUT,
            // What the playback thread ran into, as a decoder that is gone: a file is read on another one.
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
        )
        assertEquals(phone.associateWith { PlaybackEnd.PHONE_FAILED }, phone.associateWith { why(it) })
        val file = listOf(
            PlaybackException.ERROR_CODE_UNSPECIFIED, PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_DRM_UNSPECIFIED,
        )
        assertEquals(file.associateWith { PlaybackEnd.BROKEN }, file.associateWith { why(it) })
        assertEquals("short memory", PlaybackEnd.LOW_MEMORY, why(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, IOException(OutOfMemoryError())))
        assertEquals("the wallet's own refusal comes first", PlaybackEnd.PROTECTED, why(PlaybackException.ERROR_CODE_DECODING_FAILED, IOException(MediaRefused(PlaybackEnd.PROTECTED))))
    }

    /** What ffmpeg, and most editors, write for more than 16 bits. Android takes no list of speakers for one channel. */
    @Test fun `a WAV of one channel with a list of speakers plays`() {
        val player = player()
        player.play(ready("mono24.wav"), screen)
        assertEquals(PlaybackEnd.FINISHED, player.over())
    }

    @Test fun `a picture too large for this phone is said to be, and no other track it leaves out`() {
        decoders.largest = 1_920 to 1_088
        val player = player()
        player.play(ready("tall.mp4"), screen)
        assertEquals(PlaybackEnd.PICTURE_TOO_LARGE_FOR_PHONE, player.over())
        decoders.smallest = 96
        val small = player()
        small.play(ready("plain.mp4"), screen)
        assertEquals("one it says is too small", PlaybackEnd.PICTURE_TOO_SMALL, small.over())
        File(tmp.root, "bafySECRETCID-plain.mp4").delete()
        decoders.smallest = 2
        profiles = listOf(CodecProfileLevel.AVCProfileBaseline)
        val other = player()
        other.play(ready("plain.mp4"), screen)
        assertEquals("a profile it does not have, in a size it has", PlaybackEnd.CANNOT_PLAY_FORMAT, other.over())
    }

    @Test fun `a size this phone does not take is called what its decoders say of it, and a format when they do not`() {
        fun decoder(smallest: Int, largest: Pair<Int, Int>) = decoders.run {
            this.smallest = smallest; this.largest = largest
            selector.getDecoderInfos(MimeTypes.VIDEO_VP8, false, false).single()
        }
        fun size(width: Int, height: Int) = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_VP8).setWidth(width).setHeight(height).build()
        fun said(width: Int, height: Int, smallest: Int, largest: Pair<Int, Int>) = AssetMediaPlayer.notTaken(listOf(decoder(smallest, largest)), size(width, height))
        val small = PlaybackEnd.PICTURE_TOO_SMALL; val large = PlaybackEnd.PICTURE_TOO_LARGE_FOR_PHONE; val unclear = PlaybackEnd.CANNOT_PLAY_FORMAT
        assertEquals("160x120, from 144 on", small, said(160, 120, 144, 1_920 to 1_088))
        assertEquals("64x48, as on the Moto G 5G", small, said(64, 48, 128, 1_920 to 1_088))
        assertEquals("a flat one", large, said(2_400, 90, 2, 1_920 to 1_088))
        assertEquals("upright", large, said(1_080, 2_220, 128, 1_920 to 1_088))
        val from200 = decoder(200, 1_920 to 1_088); val to96 = decoder(2, 96 to 96)
        assertEquals("one says small", small, AssetMediaPlayer.notTaken(listOf(from200, from200), size(160, 120)))
        assertEquals("and another large", unclear, AssetMediaPlayer.notTaken(listOf(from200, to96), size(160, 120)))
        assertEquals("a size it takes", unclear, said(640, 480, 2, 1_920 to 1_088))
        // A second decoder, in software, takes the size, and not as many pictures a second.
        val hardware = decoder(2, 1_920 to 1_088)
        decoders.blocksASecond = 150_000
        val software = decoder(2, 2_048 to 2_048)
        decoders.blocksASecond = null
        fun both(rate: Float) = AssetMediaPlayer.notTaken(listOf(hardware, software), size(1_080, 2_000).buildUpon().setFrameRate(rate).build())
        assertEquals("at 24 a second", large, both(24f))
        assertEquals("one of them would take it", unclear, both(10f))
        assertEquals("only too fast", unclear, AssetMediaPlayer.notTaken(listOf(software), size(1_080, 2_000).buildUpon().setFrameRate(24f).build()))
        assertEquals("no decoder", unclear, AssetMediaPlayer.notTaken(emptyList(), size(64, 48)))
    }

    @Test fun `a phone that cannot say what it has does not take the app down`() {
        decoders.largest = 1_920 to 1_088
        val player = player()
        player.play(ready("tall.mp4"), screen)
        assertEquals("precondition", PlaybackEnd.PICTURE_TOO_LARGE_FOR_PHONE, player.over())
        File(tmp.root, "bafySECRETCID-tall.mp4").delete()
        decoders.answers = asked.size * 2 - 1 // all but the last, which asks about the size
        val other = player()
        other.play(ready("tall.mp4"), screen)
        assertEquals(PlaybackEnd.CANNOT_PLAY_FORMAT, other.over())
    }

    @Test fun `a picture is too small when the decoder refused it and says so, and not when it failed otherwise`() {
        fun ended(why: RuntimeException, smallest: Int): PlaybackEnd {
            decoders.fails = why; decoders.smallest = smallest
            val info = decoders.selector.getDecoderInfos(MimeTypes.VIDEO_H264, false, false).single()
            val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(64).setHeight(48).build()
            val failed = MediaCodecRenderer.DecoderInitializationException(format, why, false, info)
            return AssetMediaPlayer.reason(ExoPlaybackException.createForRenderer(failed, "video", 0, format, C.FORMAT_HANDLED, null, false, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        }
        assertEquals(PlaybackEnd.PICTURE_TOO_SMALL, ended(IllegalArgumentException(), 128))
        assertEquals("it takes that size", PlaybackEnd.PHONE_FAILED, ended(IllegalArgumentException(), 2))
        decoders.largest = 32 to 32
        assertEquals("too large for it, and another may take it", PlaybackEnd.PHONE_FAILED, ended(IllegalArgumentException(), 2))
        decoders.largest = 4_096 to 4_096
        assertEquals("the codec service, not the size", PlaybackEnd.PHONE_FAILED, ended(IllegalStateException(), 128))
    }

    private fun watched() = player(clockMs = android.os.SystemClock::elapsedRealtime)

    /** With the place as the player works it out of the output's reports, which trembles. */
    @Test fun `a sound output that stands still ends it after five seconds`() {
        val player = watched().playing()
        PacedSound.stopsAtMs = 1_000.0
        until("at the place") { (player.state.value as PlaybackState.Ready).positionMs >= 990 }
        val from = android.os.SystemClock.elapsedRealtime()
        assertEquals(PlaybackEnd.PHONE_FAILED, player.over())
        val took = android.os.SystemClock.elapsedRealtime() - from
        assertTrue("$took ms", took in 4_500..6_500)
    }

    @Test fun `a playback thread that hangs ends it`() {
        val player = watched().playing()
        val before = (player.state.value as PlaybackState.Ready).positionMs
        val hang = CountDownLatch(1)
        PacedSound.hangs = hang
        // The player's own release waits for that thread, by a clock that stands still then: so it comes back, later than the limit.
        thread { Thread.sleep(12_000); hang.countDown() }
        until("over, or no longer hung") { player.state.value is PlaybackState.Over || hang.count == 0L }
        assertEquals(PlaybackState.Over(PlaybackEnd.PHONE_FAILED), player.state.value)
        assertTrue("precondition", before < 5_000)
    }

    @Test fun `VP9 plays in its plain profile, and another is a format that is not played`() {
        for ((name, why) in listOf("vp9.mp4" to PlaybackEnd.FINISHED, "vp9-444.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT, "vp9-ten.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT)) {
            made.clear()
            val player = player()
            player.play(ready(name).also { it.file.deleteOnExit() }, screen)
            assertEquals(name, why, player.over())
            File(tmp.root, "bafySECRETCID-$name").delete()
            if (why != PlaybackEnd.FINISHED) assertEquals("$name: made", emptyList<String>(), made.toList())
        }
        // The file says the plain profile, and its pictures are another.
        val lying = ready("vp9-444.mp4").also { ready ->
            val bytes = ready.file.readBytes()
            val at = String(bytes, Charsets.ISO_8859_1).indexOf("vpcC") + 8
            assertEquals("precondition: the profile", 1, bytes[at].toInt())
            bytes[at] = 0
            ready.file.writeBytes(bytes)
        }
        val player = player()
        player.play(lying, screen)
        assertEquals(PlaybackEnd.CANNOT_PLAY_FORMAT, player.over())
    }

    /** As when the card is scrolled away: nobody is told of a size then, and the decoder would go on. */
    @Test fun `a picture that grows is stopped although there is nowhere to show it`() {
        for (name in listOf("vp8-grows.mp4", "vp9-grows.mp4")) {
            val player = player()
            player.play(ready(name), screen)
            assertEquals(name, PlaybackEnd.PICTURE_TOO_LARGE, player.over())
        }
    }

    @Test fun `what is buffered is the player's own count`() {
        var seen: (() -> Int)? = null
        player(parsers = { container, buffered -> seen = buffered; HeldExtractor.of(container, buffered) }).playing()
        until("bytes are held") { seen!!() > 1 shl 20 }
    }

    /** What has no effect a test on a desk can see is read back from the parts. The names are Media3 1.11.1's. */
    @Test fun `the player is set up with its limits, and with nothing that reports about it`() {
        fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).run { isAccessible = true; get(this@field) }
        val allocator = DefaultAllocator(true, 1 shl 16)
        val builder = player().builder(ProgressiveMediaSource.Factory { error("not opened") }, allocator)
        assertEquals(
            listOf(5_000, 5_000, false, true, true, false),
            listOf("stuckBufferingDetectionTimeoutMs", "stuckPlayingDetectionTimeoutMs", "usePlatformDiagnostics", "handleAudioFocus", "handleAudioBecomingNoisy", "wakeModeSet").map(builder::field),
        )
        val load = (builder.field("loadControlSupplier") as com.google.common.base.Supplier<*>).get()!!
        assertEquals(
            listOf(allocator, 16 shl 20, false, 0L),
            listOf("allocator", "targetBufferBytesOverwrite", "prioritizeTimeOverSizeThresholds", "backBufferDurationUs").map(load::field),
        )
    }

    @Test fun `sound another app takes, and headphones pulled out, pause it`() {
        val app = RuntimeEnvironment.getApplication()
        val player = player().playing()
        val focus = shadowOf(app.getSystemService(android.media.AudioManager::class.java)).lastAudioFocusRequest
        assertTrue("it asked for the sound", focus != null)
        app.sendBroadcast(android.content.Intent(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        until("paused") { (player.state.value as? PlaybackState.Ready)?.playing == false }
    }

    @Test fun `the picture goes to the view it is given, and is taken off it`() {
        val view = android.view.SurfaceView(RuntimeEnvironment.getApplication())
        fun watched() = shadowOf(view).fakeSurfaceHolder.callbacks.toList().size
        val before = watched()
        val player = player().playing()
        player.setView(view)
        assertEquals(before + 1, watched())
        player.setView(null)
        assertEquals(before, watched())
    }

    @Test fun `every low memory call ends it, and a mild one does not`() {
        val app = RuntimeEnvironment.getApplication()
        val calls = mapOf<String, () -> Unit>(
            "critical" to { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) },
            "the older form" to { app.onLowMemory() },
        )
        for ((name, call) in calls) {
            val player = player().playing()
            app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            assertTrue("$name: a mild one", player.state.value is PlaybackState.Ready)
            call()
            assertEquals(name, PlaybackState.Over(PlaybackEnd.LOW_MEMORY), player.state.value)
            tmp.root.listFiles()!!.forEach { it.delete() }
        }
    }

    @Test fun `an ended player is held by nobody, and its file is closed whatever its parser is doing`() {
        val callbacks = ArrayList<ComponentCallbacks>()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun registerComponentCallbacks(callback: ComponentCallbacks) { callbacks += callback }
            override fun unregisterComponentCallbacks(callback: ComponentCallbacks) { callbacks -= callback }
        }
        fun readers() = AssetMediaStores::class.java.getDeclaredField("readers").run { isAccessible = true; get(AssetMediaStores) as Collection<*> }.size
        val before = readers()
        val reading = CountDownLatch(1)
        val goOn = AtomicBoolean()
        val player = player(context = context, parsers = { container, buffered ->
            arrayOf(HeldExtractor(object : Extractor by WavExtractor() {
                // Deaf to the interrupt a release sends it.
                override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                    reading.countDown()
                    while (!goOn.get()) runCatching { Thread.sleep(5) }
                    return Extractor.RESULT_END_OF_INPUT
                }
            }, container, buffered))
        })
        player.play(ready("sound.wav"), screen)
        until("reading") { reading.count == 0L }
        assertEquals("precondition: held by the app, the store and the screen", listOf(1, before + 1, 1, 1), listOf(callbacks.size, readers(), screen.registry.observerCount, openHere().size))
        player.stop()
        try {
            assertEquals(listOf(0, before, 0, 0), listOf(callbacks.size, readers(), screen.registry.observerCount, openHere().size))
        } finally {
            goOn.set(true)
        }
    }

    @Test fun `30 minutes on the clock is the end`() {
        val player = player().playing()
        // In steps: time that passes while a loaded machine has the player waiting for data does not count as played.
        until("over") { clock += 60_000; player.state.value is PlaybackState.Over }
        assertEquals(PlaybackEnd.TIME_LIMIT, player.over())
    }

    @Test fun `nothing of the file, its name or its text reaches the log`() {
        ShadowLog.clear()
        for (name in listOf("chapters.m4b", "tagged.mp4", "tagged.mp3", "hevc.mp4")) {
            player().also { it.play(ready(name, if (name == "hevc.mp4") MediaContainer.MP4 else null), screen) }.over()
        }
        val gone = ready("sound.wav").also { it.file.delete() }
        player().also { it.play(gone, screen) }.over()
        val lines = ShadowLog.getLogs().map { "${it.tag}: ${it.msg} ${it.throwable ?: ""}" }
        assertTrue("our own line is there", lines.any { "over:" in it })
        assertEquals("Media3 says nothing at all", emptyList<String>(), lines.filter { it.startsWith("ExoPlayer") })
        assertEquals(emptyList<String>(), lines.filter { "SECRET" in it || tmp.root.path in it || "title" in it.lowercase() })
    }

    @Test fun `the source opens its own file and nothing else`() {
        val file = ready("sound.wav").file
        val source = OneFileSource(file, 4)
        for (uri in listOf("http://example.com/a", "https://example.com/a", "file://${file.path}", "content://x/y", "rtsp://h/x", "asset-media:other", "data:audio/wav;base64,AAAA")) {
            assertThrows(uri, IOException::class.java) { source.createDataSource().open(DataSpec(android.net.Uri.parse(uri))) }
        }
        val data = source.createDataSource()
        assertEquals(file.length() - 4, data.open(DataSpec(OneFileSource.URI)))
        val buffer = ByteArray(4)
        data.read(buffer, 0, 4)
        assertEquals("from the start it was given", mediaBytes("sound.wav").copyOfRange(4, 8).toList(), buffer.toList())
        source.letGo()
        assertThrows(IOException::class.java) { data.read(buffer, 0, 4) }
        assertThrows(IOException::class.java) { source.createDataSource().open(DataSpec(OneFileSource.URI)) }
    }
}
