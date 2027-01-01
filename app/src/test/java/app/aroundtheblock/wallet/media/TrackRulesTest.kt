package app.aroundtheblock.wallet.media

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import app.aroundtheblock.wallet.core.media.MediaContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** What a track may be, and what gets past [HeldOutput] to the player. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class TrackRulesTest {
    private fun video(mime: String = MimeTypes.VIDEO_VP9, width: Int = 1_920, height: Int = 1_080, change: Format.Builder.() -> Unit = {}) =
        Format.Builder().setSampleMimeType(mime).setWidth(width).setHeight(height).apply(change).build()
    private fun audio(mime: String = MimeTypes.AUDIO_AAC, channels: Int = 2, rate: Int = 48_000, change: Format.Builder.() -> Unit = {}) =
        Format.Builder().setSampleMimeType(mime).setChannelCount(channels).setSampleRate(rate).apply(change).build()

    private fun refusal(format: Format, container: MediaContainer = MediaContainer.MP4) =
        TrackRules.refusal(container, if (MimeTypes.isVideo(format.sampleMimeType)) C.TRACK_TYPE_VIDEO else C.TRACK_TYPE_AUDIO, format)

    @Test fun `the listed codecs pass, up to the limits`() {
        val good = listOf(
            video(), video(MimeTypes.VIDEO_VP8), video(MimeTypes.VIDEO_H264), video(width = 1_080, height = 1_920), video { setFrameRate(60.02f) },
            audio(), audio(MimeTypes.AUDIO_MPEG), audio(MimeTypes.AUDIO_VORBIS), audio(MimeTypes.AUDIO_OPUS),
            audio(channels = 8, rate = 192_000), audio(channels = 1, rate = 8_000),
            audio { setMaxInputSize(MediaLimits.MAX_SAMPLE_BYTES) },
        )
        assertEquals(emptyList<Format>(), good.filter { refusal(it) != null })
        assertEquals("a WAV holds PCM", null, refusal(audio(MimeTypes.AUDIO_RAW), MediaContainer.WAV))
        assertEquals("an MP3 holds MP3", null, refusal(audio(MimeTypes.AUDIO_MPEG), MediaContainer.MP3))
        for (container in listOf(MediaContainer.WAV, MediaContainer.MP3)) assertEquals("$container", PlaybackEnd.CANNOT_PLAY_FORMAT, refusal(audio(), container))
    }

    @Test fun `everything else is refused, with the reason the user is told`() {
        val drm = DrmInitData(DrmInitData.SchemeData(UUID(1, 2), MimeTypes.VIDEO_MP4, ByteArray(4)))
        val expected = mapOf(
            video(MimeTypes.VIDEO_H265) to PlaybackEnd.CANNOT_PLAY_FORMAT, video(MimeTypes.VIDEO_AV1) to PlaybackEnd.CANNOT_PLAY_FORMAT,
            video(MimeTypes.VIDEO_DOLBY_VISION) to PlaybackEnd.CANNOT_PLAY_FORMAT, audio(MimeTypes.AUDIO_AC3) to PlaybackEnd.CANNOT_PLAY_FORMAT,
            audio(MimeTypes.AUDIO_ALAW) to PlaybackEnd.CANNOT_PLAY_FORMAT, audio(MimeTypes.AUDIO_FLAC) to PlaybackEnd.CANNOT_PLAY_FORMAT,
            audio(MimeTypes.AUDIO_RAW) to PlaybackEnd.CANNOT_PLAY_FORMAT, audio(MimeTypes.AUDIO_MPEG_L2) to PlaybackEnd.CANNOT_PLAY_FORMAT,
            video(width = 3_840, height = 2_160) to PlaybackEnd.PICTURE_TOO_LARGE, video(width = 1_920, height = 1_088 + 1) to PlaybackEnd.PICTURE_TOO_LARGE,
            video(width = 1_922, height = 100) to PlaybackEnd.PICTURE_TOO_LARGE, video(width = Format.NO_VALUE) to PlaybackEnd.BROKEN,
            video { setFrameRate(61f) } to PlaybackEnd.CANNOT_PLAY_FORMAT,
            audio(channels = 9) to PlaybackEnd.CANNOT_PLAY_FORMAT, audio(channels = Format.NO_VALUE) to PlaybackEnd.CANNOT_PLAY_FORMAT,
            audio(rate = 192_001) to PlaybackEnd.CANNOT_PLAY_FORMAT, audio(rate = Format.NO_VALUE) to PlaybackEnd.CANNOT_PLAY_FORMAT,
            video { setDrmInitData(drm) } to PlaybackEnd.PROTECTED, audio { setDrmInitData(drm) } to PlaybackEnd.PROTECTED,
            audio { setMaxInputSize(MediaLimits.MAX_SAMPLE_BYTES + 1) } to PlaybackEnd.BROKEN,
        )
        assertEquals(expected, expected.mapValues { refusal(it.key) })
    }

    @Test fun `H264 is held to the size its own setup says, not only the box around it`() {
        val out = Received()
        val bytes = mediaBytes("4k.mp4")
        // The two 16-bit fields of the sample entry: 24 bytes into its body.
        val text = String(bytes, Charsets.ISO_8859_1)
        val entry = text.indexOf("avc1", text.indexOf("avc1") + 1) + 4 + 24 // the first is a brand
        assertEquals("precondition: the width", 3_840, (bytes[entry].toInt() and 0xFF shl 8) or (bytes[entry + 1].toInt() and 0xFF))
        bytes[entry] = 0; bytes[entry + 1] = 64; bytes[entry + 2] = 0; bytes[entry + 3] = 48
        val file = java.io.File.createTempFile("small", null).apply { deleteOnExit(); writeBytes(bytes) }
        parse(arrayOf(Mp4Extractor(androidx.media3.extractor.text.SubtitleParser.Factory.UNSUPPORTED)), OneFileSource(file, 0), out)
        val format = out.tracks.values.first().formats.first()
        assertEquals("the box says it is small", 64 to 48, format.width to format.height)
        assertEquals(PlaybackEnd.PICTURE_TOO_LARGE, refusal(format))
    }

    /**
     * The check before opening bounds what Media3's MP4 parsers read as they are set up here. Closed captions, sample
     * dependencies, SEF data, auxiliary tracks, `emsg` and `mfra` each make them read more, which it does not.
     */
    @Test fun `the MP4 parsers are set up to read nothing the check does not bound`() {
        fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).run { isAccessible = true; get(this@field) }
        val (plain, fragmented) = HeldExtractor.of(MediaContainer.MP4) { 0 }.map { it.underlyingImplementation }
        assertEquals("plain: no flag but this", Mp4Extractor.FLAG_DISABLE_ARTWORK_METADATA, (plain as Mp4Extractor).field("flags"))
        assertEquals("fragmented: no flag but this", FragmentedMp4Extractor.FLAG_DISABLE_ARTWORK_METADATA, (fragmented as FragmentedMp4Extractor).field("flags"))
        assertEquals("closed captions", emptyList<Any>(), fragmented.field("closedCaptionFormats"))
    }

    @Test fun `a decoder is offered for the listed codecs only, and never a secure one`() {
        val asked = ArrayList<String>()
        val selector = TrackRules.decoders { mime, secure, tunneling -> asked += "$mime $secure $tunneling"; emptyList() }
        for (mime in listOf(MimeTypes.VIDEO_H265, MimeTypes.VIDEO_AV1, MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_RAW)) selector.getDecoderInfos(mime, false, false)
        selector.getDecoderInfos(MimeTypes.VIDEO_H264, true, false)
        selector.getDecoderInfos(MimeTypes.VIDEO_H264, false, true)
        assertEquals(emptyList<String>(), asked)
        selector.getDecoderInfos(MimeTypes.VIDEO_H264, false, false)
        assertEquals(listOf("video/avc false false"), asked)
    }

    // ── The guard in front of the player ─────────────────────────────────────

    private val player = Received()
    private var buffered = 0
    private val held = HeldOutput(player, MediaContainer.MP4, { buffered }, canSeek = true)
    private fun why(work: () -> Unit): PlaybackEnd? = try { work(); null } catch (e: MediaRefused) { e.why }
    private fun track() = held.track(0, C.TRACK_TYPE_AUDIO).apply { format(audio()) }
    private fun TrackOutput.sample(timeUs: Long, size: Int = 1, flags: Int = 0, crypto: TrackOutput.CryptoData? = null) {
        sampleData(ParsableByteArray(size), size)
        sampleMetadata(timeUs, flags, size, 0, crypto)
    }

    @Test fun `a refused format never reaches the player, the first time or later`() {
        val track = held.track(0, C.TRACK_TYPE_VIDEO)
        track.format(video(width = 640, height = 360))
        assertEquals(PlaybackEnd.PICTURE_TOO_LARGE, why { track.format(video(width = 3_840, height = 2_160)) })
        assertEquals(PlaybackEnd.CANNOT_PLAY_FORMAT, why { track.format(audio()) })
        assertEquals("what the player was given", listOf(640), player.tracks.getValue(0).formats.map { it.width })
    }

    @Test fun `text, pictures and tags do not reach the player, and a second picture track or a ninth track ends it`() {
        held.track(1, C.TRACK_TYPE_TEXT).format(Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).build())
        held.track(2, C.TRACK_TYPE_METADATA)
        assertEquals("nothing to play", PlaybackEnd.CANNOT_PLAY_FORMAT, why { held.endTracks() })
        held.track(3, C.TRACK_TYPE_VIDEO)
        held.endTracks()
        assertEquals(setOf(3), player.tracks.keys)
        assertEquals(PlaybackEnd.CANNOT_PLAY_FORMAT, why { held.track(4, C.TRACK_TYPE_VIDEO) })
        assertEquals(PlaybackEnd.CANNOT_PLAY_FORMAT, why { (5..12).forEach { held.track(it, C.TRACK_TYPE_AUDIO) } })
    }

    @Test fun `over 30 minutes is refused, whoever says it`() {
        val over = MediaLimits.MAX_PLAY_MS * 1_000 + 1
        assertEquals(PlaybackEnd.TOO_LONG, why { held.seekMap(SeekMap.Unseekable(over)) })
        assertEquals(PlaybackEnd.TOO_LONG, why { track().durationUs(over) })
        assertEquals(null, why { held.seekMap(SeekMap.Unseekable(over - 1)); held.seekMap(SeekMap.Unseekable(C.TIME_UNSET)) })
        HeldOutput(player, MediaContainer.MP4, { 0 }, canSeek = false).seekMap(object : SeekMap {
            override fun isSeekable() = true
            override fun getDurationUs() = 5L
            override fun getSeekPoints(timeUs: Long) = error("not asked")
        })
        assertEquals("a place the file names is not used", false to 5L, player.seekMap!!.let { it.isSeekable to it.durationUs })
    }

    @Test fun `samples are held in size, in number, and in what is buffered`() {
        assertEquals("encrypted", PlaybackEnd.PROTECTED, why { track().sample(0, flags = C.BUFFER_FLAG_ENCRYPTED) })
        assertEquals("with a key", PlaybackEnd.PROTECTED, why { track().sample(0, crypto = TrackOutput.CryptoData(1, ByteArray(16), 0, 0)) })
        assertEquals("over 4 MiB", PlaybackEnd.BROKEN, why { track().sample(0, MediaLimits.MAX_SAMPLE_BYTES + 1) })
        assertEquals("bytes that never become a sample", PlaybackEnd.BROKEN,
            why { track().run { repeat(100) { sampleData(ParsableByteArray(100_000), 100_000) } } })
        held.restarted()
        var taken = 0
        val large = androidx.media3.common.DataReader { _, _, length -> taken += length; length }
        assertEquals("a sample of a size over 4 MiB", PlaybackEnd.BROKEN, why { track().sampleData(large, MediaLimits.MAX_SAMPLE_BYTES + 1, false) })
        assertEquals("of which nothing was read", 0, taken)
        held.restarted()
        assertEquals("a sample larger than its bytes", PlaybackEnd.BROKEN, why { track().sampleMetadata(0, 0, 10, 0, null) })

        val much = track()
        assertEquals("30 minutes of the shortest sound there is", null, why { repeat(700_000) { much.sample(it * 2_500L) } })
        held.restarted()
        assertEquals("empty samples at one moment", PlaybackEnd.BROKEN, why { repeat(100_000) { much.sampleMetadata(0, 0, 0, 0, null) } })
        held.restarted()
        buffered = MediaLimits.MAX_BUFFERED_BYTES + 1
        assertEquals("more than the player may hold", PlaybackEnd.LOW_MEMORY, why { much.sample(0) })
        assertTrue(player.tracks.getValue(0).samples > 700_000)
    }
}
