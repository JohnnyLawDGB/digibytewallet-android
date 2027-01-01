package app.aroundtheblock.wallet.media

import android.app.Application
import android.content.ComponentCallbacks2
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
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
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowMediaCodec
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The real player, with Media3's own code from the file to the decoder. The phone's decoders are stand-ins that
 * hand silence back, and note when one is made.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class AssetMediaPlayerTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Screen : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private val wallet = MutableStateFlow<WalletState>(WalletState.Unlocked)
    private var screen = Screen()
    private val heap = PlaybackWatchTest.FakeHeap()
    private var clock = 0L
    /** Codecs a decoder was made for. */
    private val made: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val asked: MutableList<String> = Collections.synchronizedList(ArrayList())
    private var without = emptySet<String>()
    /** The H.264 profiles the phone's decoder says it has. */
    private var profiles = listOf(CodecProfileLevel.AVCProfileBaseline, CodecProfileLevel.AVCProfileMain, CodecProfileLevel.AVCProfileHigh)

    private val phone = MediaCodecSelector { mime, _, _ ->
        asked += mime
        if (mime in without) return@MediaCodecSelector emptyList()
        val name = "test.$mime"
        ShadowMediaCodec.addDecoder(name, ShadowMediaCodec.CodecConfig(1 shl 20, 1 shl 20, object : ShadowMediaCodec.CodecConfig.Codec {
            override fun process(input: java.nio.ByteBuffer, output: java.nio.ByteBuffer) {
                input.position(input.limit())
                output.put(ByteArray(4_096)) // silence, in whole frames
            }
            override fun onConfigured(format: MediaFormat?, surface: android.view.Surface?, crypto: android.media.MediaCrypto?, flags: Int) { made += mime }
        }))
        val format = if (MimeTypes.isVideo(mime)) MediaFormat.createVideoFormat(mime, 4_096, 4_096) else MediaFormat.createAudioFormat(mime, 48_000, 2)
        val levels = if (mime == MimeTypes.VIDEO_H264) profiles.map { it to CodecProfileLevel.AVCLevel62 } else listOf(CodecProfileLevel.AACObjectLC to 0)
        val capabilities: CodecCapabilities = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setMediaFormat(format)
            .setProfileLevels(levels.map { (profile, level) -> CodecProfileLevel().also { it.profile = profile; it.level = level } }.toTypedArray())
            .apply { if (MimeTypes.isVideo(mime)) setColorFormats(intArrayOf(CodecCapabilities.COLOR_FormatYUV420Flexible)) }.build()
        listOf(MediaCodecInfo.newInstance(name, mime, mime, capabilities, false, true, false, false, false))
    }

    private fun player(android: Int = 34, parsers: (MediaContainer, () -> Int) -> Array<Extractor> = HeldExtractor::of) =
        AssetMediaPlayer(RuntimeEnvironment.getApplication(), "legacy", wallet, android, phone, heap, { clock }, parsers).also { players += it }
    private val players = ArrayList<AssetMediaPlayer>()

    @After fun tearDown() {
        players.forEach { it.stop() }
        ShadowMediaCodec.clearCodecs()
    }

    private fun ready(name: String, container: MediaContainer? = null): MediaOutcome.Ready {
        // A name of its own, as the cache gives it one.
        val file = tmp.newFile("bafySECRETCID-$name").apply { writeBytes(mediaBytes(name)) }
        return MediaOutcome.Ready(file, if (container != null) MediaFile(container) else MediaFileCheck.read(file) as MediaFile, MediaCheck.BY_SERVER)
    }

    /** 100 seconds of silence, 19 MB: more than the player reads ahead, so it holds the file open. */
    private fun long(): MediaOutcome.Ready {
        fun le(v: Int, bytes: Int = 4) = ByteArray(bytes) { (v shr (8 * it)).toByte() }
        val size = 100 * 192_000
        val file = tmp.newFile("bafySECRETCID-long").apply {
            writeBytes(cat("RIFF".toByteArray(), le(size + 36), "WAVEfmt ".toByteArray(), le(16), le(1, 2), le(2, 2), le(48_000), le(192_000), le(4, 2), le(16, 2),
                "data".toByteArray(), le(size), ByteArray(size)))
        }
        return MediaOutcome.Ready(file, MediaFile(MediaContainer.WAV), MediaCheck.BY_SERVER)
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) {
            assertTrue("never: $what", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(2)
        }
    }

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
            "portrait.mp4" to setOf("video/avc"), "sound.m4a" to setOf("audio/mp4a-latm"), "bare.mp3" to setOf("audio/mpeg"),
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
            "hevc.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT, "ac3.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT,
            "two-videos.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT, "90fps.mp4" to PlaybackEnd.CANNOT_PLAY_FORMAT, "4k.mp4" to PlaybackEnd.PICTURE_TOO_LARGE,
        )
        for ((name, why) in expected) {
            val player = player()
            // Given as if the check before opening had let it through: it refuses some of these itself.
            player.play(ready(name, MediaContainer.MP4), screen)
            assertEquals(name, why, player.over())
            assertEquals("$name: asked for", emptyList<String>(), asked.toList())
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
    }

    @Test fun `whatever a parser throws reads as could not be opened`() {
        for (thrown in listOf(IllegalStateException("x"), ArrayIndexOutOfBoundsException(), OutOfMemoryError("x"), IOException("x"))) {
            val player = player(parsers = { container, buffered ->
                arrayOf(object : Extractor by HeldExtractor.of(container, buffered)[0] {
                    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = throw thrown
                })
            })
            player.play(ready("sound.wav").also { it.file.deleteOnExit() }, screen)
            assertEquals(thrown.javaClass.simpleName, PlaybackEnd.BROKEN, player.over())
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
        assertTrue("within the limit", player.state.value is PlaybackState.Ready)
        player.listener!!.onPlaybackSuppressionReasonChanged(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
        player.listener!!.onPlaybackSuppressionReasonChanged(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
        until("paused") { (player.state.value as? PlaybackState.Ready)?.playing == false }
        player.listener!!.onVideoSizeChanged(VideoSize(3_840, 2_160))
        assertEquals(PlaybackEnd.PICTURE_TOO_LARGE, (player.state.value as PlaybackState.Over).why)
    }

    @Test fun `30 minutes on the clock is the end`() {
        val player = player().playing()
        clock += 31L * 60_000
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
