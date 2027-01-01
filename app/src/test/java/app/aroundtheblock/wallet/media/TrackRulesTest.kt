package app.aroundtheblock.wallet.media

import android.app.Application
import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.CodecSpecificDataUtil
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.wav.WavExtractor
import app.aroundtheblock.wallet.core.media.MediaContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
            video(), video(MimeTypes.VIDEO_VP8), video(MimeTypes.VIDEO_H264), video(width = 1_080, height = 1_920), video(width = 1_920, height = 1_088),
            video(width = 1_080, height = 2_220), video(MimeTypes.VIDEO_H264, 1_080, 2_400), video(MimeTypes.VIDEO_VP8, 1_088, 2_400), video(width = 2_400, height = 1_080), video { setFrameRate(60.02f) },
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
            video(width = 2_402, height = 100) to PlaybackEnd.PICTURE_TOO_LARGE, video(width = 1_440, height = 2_400) to PlaybackEnd.PICTURE_TOO_LARGE,
            video(width = 1_089, height = 2_400) to PlaybackEnd.PICTURE_TOO_LARGE, video(width = 1_440, height = 1_440) to PlaybackEnd.PICTURE_TOO_LARGE, video(width = Format.NO_VALUE) to PlaybackEnd.BROKEN,
            video { setFrameRate(61f) } to PlaybackEnd.CANNOT_PLAY_FORMAT,
            audio(channels = 9) to PlaybackEnd.CANNOT_PLAY_FORMAT, audio(channels = Format.NO_VALUE) to PlaybackEnd.CANNOT_PLAY_FORMAT,
            audio(rate = 192_001) to PlaybackEnd.CANNOT_PLAY_FORMAT, audio(rate = Format.NO_VALUE) to PlaybackEnd.CANNOT_PLAY_FORMAT,
            video { setDrmInitData(drm) } to PlaybackEnd.PROTECTED, audio { setDrmInitData(drm) } to PlaybackEnd.PROTECTED,
            audio { setMaxInputSize(MediaLimits.MAX_SAMPLE_BYTES + 1) } to PlaybackEnd.BROKEN,
        )
        assertEquals(expected, expected.mapValues { refusal(it.key) })
    }

    @Test fun `VP9 is held to the plain profile, by what the file says and by the pictures themselves`() {
        fun named(profile: Int) = refusal(video { setInitializationData(CodecSpecificDataUtil.buildVp9CodecPrivateInitializationData(profile.toByte(), 31, 8, 1)) })
        assertEquals("nothing said", null, refusal(video { setInitializationData(listOf(ByteArray(2))) }))
        assertEquals(listOf(null, PlaybackEnd.CANNOT_PLAY_FORMAT, PlaybackEnd.CANNOT_PLAY_FORMAT, PlaybackEnd.CANNOT_PLAY_FORMAT), (0..3).map(::named))
        for (profile in 1..3) assertEquals("picture of $profile", PlaybackEnd.CANNOT_PLAY_FORMAT, pictures(MimeTypes.VIDEO_VP9, vp9(64, 48, profile = profile)))
        assertEquals("in the second sample", PlaybackEnd.CANNOT_PLAY_FORMAT, pictures(MimeTypes.VIDEO_VP9, vp9(64, 48), vp9(64, 48, profile = 1)))
    }

    /** What [samples] of [mime] come to, each fed in pieces of every length. */
    private fun pictures(mime: String, vararg samples: ByteArray): PlaybackEnd? = listOf(1, 3, 7, 4_096).map { piece ->
        val track = HeldOutput(Received(), MediaContainer.MP4, { 0 }, canSeek = true).track(0, C.TRACK_TYPE_VIDEO)
        track.format(video(mime, 640, 360))
        why {
            samples.forEach { sample ->
                sample.toList().chunked(piece).forEach { track.sampleData(ParsableByteArray(it.toByteArray()), it.size) }
                track.sampleMetadata(0, 0, sample.size, 0, null)
            }
        }
    }.distinct().single()

    private fun bits(vararg parts: Pair<Int, Int>): ByteArray = parts.joinToString("") { (value, length) -> value.toString(2).padStart(length, '0') }
        .let { it.padEnd((it.length + 7) / 8 * 8, '0') }.chunked(8).map { it.toInt(2).toByte() }.toByteArray() + ByteArray(20) { 0x55 }

    /** RFC 6386, 9.1: three bytes, the lowest bit 0 for a key picture; 9D 01 2A; then each side in 14 bits, and how it is scaled. */
    private fun vp8(width: Int, height: Int, key: Boolean = true, mark: Int = 0x9D, scale: Int = 0) =
        byteArrayOf(if (key) 0x10 else 0x11, 2, 0, mark.toByte(), 1, 0x2A, width.toByte(), (width shr 8 or (scale shl 6)).toByte(), height.toByte(), (height shr 8 or (scale shl 6)).toByte()) + ByteArray(20)

    private val profileBits = listOf(0, 2, 1, 3)
    /** The VP9 bitstream specification, 6.2, of a key picture. */
    private fun vp9(width: Int, height: Int, profile: Int = 0, sync: Int = 0x498342, colour: Int = 2) =
        bits(2 to 2, profileBits[profile] to 2, 0 to 1, 0 to 1, 1 to 1, 0 to 1, sync to 24, colour to 3, 0 to 1, width - 1 to 16, height - 1 to 16)
    /** Of one that is a whole picture and not a key one, hidden. */
    private fun vp9Intra(width: Int, height: Int, resilient: Int) =
        if (resilient == 1) bits(2 to 2, 0 to 2, 0 to 1, 1 to 1, 0 to 1, 1 to 1, 1 to 1, 0x498342 to 24, 255 to 8, width - 1 to 16, height - 1 to 16)
        else bits(2 to 2, 0 to 2, 0 to 1, 1 to 1, 0 to 1, 0 to 1, 1 to 1, 0 to 2, 0x498342 to 24, 255 to 8, width - 1 to 16, height - 1 to 16)
    /** Of one that is built from others: its size is that of the [same]th of three, or its own. */
    private fun vp9Inter(width: Int, height: Int, same: Int? = null, shown: Int = 1): ByteArray {
        val front = listOfNotNull(2 to 2, 0 to 2, 0 to 1, 1 to 1, shown to 1, 0 to 1, (0 to 1).takeIf { shown == 0 }, 0 to 2, 1 to 8, 0 to 4, 2 to 4, 4 to 4)
        val size = if (same != null) List(same) { 0 to 1 } + (1 to 1) else List(3) { 0 to 1 } + (width - 1 to 16) + (height - 1 to 16)
        return bits(*(front + size).toTypedArray())
    }

    @Test fun `the size in the pictures themselves is held to the limit before the decoder has them`() {
        val kinds = mapOf<String, Pair<String, (Int, Int) -> ByteArray>>(
            "VP8" to (MimeTypes.VIDEO_VP8 to { w, h -> vp8(w, h) }), "VP8, scaled" to (MimeTypes.VIDEO_VP8 to { w, h -> vp8(w, h, scale = 3) }),
            "VP9" to (MimeTypes.VIDEO_VP9 to { w, h -> vp9(w, h) }),
            "VP9, whole" to (MimeTypes.VIDEO_VP9 to { w, h -> vp9Intra(w, h, 0) }), "VP9, whole, resilient" to (MimeTypes.VIDEO_VP9 to { w, h -> vp9Intra(w, h, 1) }),
            "VP9, built" to (MimeTypes.VIDEO_VP9 to { w, h -> vp9Inter(w, h) }), "VP9, built and hidden" to (MimeTypes.VIDEO_VP9 to { w, h -> vp9Inter(w, h, shown = 0) }),
        )
        for ((kind, made) in kinds) {
            val (mime, picture) = made
            for ((w, h) in listOf(640 to 360, 1_088 to 2_400, 2_400 to 1_088)) assertEquals("$kind ${w}x$h", null, pictures(mime, picture(w, h)))
            for ((w, h) in listOf(3_840 to 2_160, 1_089 to 2_400, 2_401 to 64)) assertEquals("$kind ${w}x$h", PlaybackEnd.PICTURE_TOO_LARGE, pictures(mime, picture(w, h)))
            assertEquals("$kind, later", PlaybackEnd.PICTURE_TOO_LARGE, pictures(mime, picture(640, 360), picture(3_840, 2_160)))
        }
        assertEquals("a picture built from others has no size of its own", null, pictures(MimeTypes.VIDEO_VP8, vp8(640, 360), vp8(3_840, 2_160, key = false)))
        for (same in 0..2) assertEquals("the size of another", null, pictures(MimeTypes.VIDEO_VP9, vp9(640, 360), vp9Inter(3_840, 2_160, same)))
        assertEquals("one shown again", null, pictures(MimeTypes.VIDEO_VP9, vp9(640, 360), byteArrayOf(0x88.toByte())))
        assertEquals("an empty sample", null, pictures(MimeTypes.VIDEO_VP8, vp8(640, 360), ByteArray(0)))
    }

    @Test fun `a picture whose size cannot be read is refused`() {
        for (length in 1..9) assertEquals("VP8, $length bytes", PlaybackEnd.BROKEN, pictures(MimeTypes.VIDEO_VP8, vp8(640, 360).copyOf(length)))
        for (length in 1..8) assertEquals("VP9, $length bytes", PlaybackEnd.BROKEN, pictures(MimeTypes.VIDEO_VP9, vp9(640, 360).copyOf(length)))
        assertEquals("VP8, another mark", PlaybackEnd.BROKEN, pictures(MimeTypes.VIDEO_VP8, vp8(640, 360, mark = 0x9E)))
        assertEquals("VP8, no width", PlaybackEnd.BROKEN, pictures(MimeTypes.VIDEO_VP8, vp8(0, 360)))
        assertEquals("VP9, another mark", PlaybackEnd.BROKEN, pictures(MimeTypes.VIDEO_VP9, vp9(640, 360, sync = 0x498343)))
        assertEquals("VP9, colours that profile 0 does not have", PlaybackEnd.CANNOT_PLAY_FORMAT, pictures(MimeTypes.VIDEO_VP9, vp9(640, 360, colour = 7)))
        assertEquals("no VP9", PlaybackEnd.BROKEN, pictures(MimeTypes.VIDEO_VP9, byteArrayOf(0x40, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10)))
    }

    /** The masks are Android's, as Media3 makes them of a file's. */
    @Test fun `a list of speakers is kept when Android takes it, and else left to Android`() {
        fun speakers(channels: Int, mask: Int) = TrackRules.speakers(audio(MimeTypes.AUDIO_RAW, channels) { setChannelMask(mask) })
        val front = AudioFormat.CHANNEL_OUT_STEREO; val middle = AudioFormat.CHANNEL_OUT_FRONT_CENTER
        val kept = listOf(
            1 to AudioFormat.CHANNEL_OUT_MONO, 2 to front, 3 to (front or AudioFormat.CHANNEL_OUT_LOW_FREQUENCY),
            6 to AudioFormat.CHANNEL_OUT_5POINT1, 6 to (front or middle or AudioFormat.CHANNEL_OUT_LOW_FREQUENCY or AudioFormat.CHANNEL_OUT_SIDE_LEFT or AudioFormat.CHANNEL_OUT_SIDE_RIGHT),
            8 to AudioFormat.CHANNEL_OUT_7POINT1_SURROUND,
        )
        for ((channels, mask) in kept) assertEquals("$channels: $mask", mask, speakers(channels, mask))
        val left = listOf(1 to middle, 2 to (AudioFormat.CHANNEL_OUT_BACK_LEFT or AudioFormat.CHANNEL_OUT_BACK_RIGHT), 3 to (middle or AudioFormat.CHANNEL_OUT_BACK_LEFT or AudioFormat.CHANNEL_OUT_BACK_RIGHT), 2 to Format.NO_VALUE)
        for ((channels, mask) in left) assertEquals("$channels: $mask", Format.NO_VALUE, speakers(channels, mask))
    }

    /** What was worked out from the largest picture, worked out again. */
    @Test fun `the limits that hang on the size of a picture hold for the largest one`() {
        val pixels = MediaLimits.LONG_SIDE * MediaLimits.SHORT_SIDE
        val blocks = pixels / 256
        assertEquals("1088x2400", 2_611_200, pixels)
        // 400 bytes a block is what H.264 allows at most by its A.3.1; 384 bytes are a block not compressed at all. Not a ceiling: near-lossless noise can be larger, and is refused by the sample cap.
        assertTrue("one H.264 picture at 400 bytes a block: ${blocks * 400}", blocks * 400 <= MediaLimits.MAX_SAMPLE_BYTES)
        assertTrue("one VP8 or VP9 picture, not compressed", pixels * 3 / 2 <= MediaLimits.MAX_SAMPLE_BYTES)
        assertTrue("some pictures at their largest are read ahead", MediaLimits.BUFFER_BYTES >= 4 * MediaLimits.MAX_SAMPLE_BYTES)
        assertTrue("and one more on top", MediaLimits.MAX_BUFFERED_BYTES >= MediaLimits.BUFFER_BYTES + 2 * MediaLimits.MAX_SAMPLE_BYTES)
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

    /** The bits of an H.264 picture description, one field after another. */
    private class Fields {
        private val bits = StringBuilder()
        fun raw(v: String) = apply { bits.append(v) }
        fun byte(v: Int) = raw(v.toString(2).padStart(8, '0'))
        /** A number with no sign, as `ue(v)`; [signed] is `se(v)`. */
        fun number(v: Long) = (v + 1).toString(2).let { raw("0".repeat(it.length - 1)).raw(it) }
        fun signed(v: Long) = number(if (v > 0) 2 * v - 1 else -2 * v)

        /** With its start code, the bit that ends it, and a 3 wherever a start code could be read into it. */
        fun unit(ended: Boolean = true): ByteArray {
            val payload = (bits.toString() + if (ended) "1" else "").chunked(8).map { it.padEnd(8, '0').toInt(2).toByte() }
            val escaped = ArrayList<Byte>()
            for (b in payload) { if (escaped.takeLast(2) == listOf<Byte>(0, 0) && b in 0..3) escaped += 3; escaped += b }
            return byteArrayOf(0, 0, 0, 1, 0x67) + escaped
        }
    }

    /** A description, by default one of the plain profile with nothing unusual; each part can be replaced. */
    private fun description(
        across: Long = 120, down: Long = 68, crop: List<Long>? = null, whole: Boolean = true, profile: Int = 66, id: Long = 0, high: Fields.() -> Unit = {},
        frames: Long = 0, order: Fields.() -> Unit = { number(2) }, references: Long = 1, more: Fields.() -> Unit = {},
    ): Fields = Fields().apply {
        byte(profile); byte(0); byte(40); number(id)
        high()
        number(frames); order(); number(references); raw("0")
        number(across - 1); number(down - 1); raw(if (whole) "1" else "00"); raw("1")
        raw(if (crop == null) "0" else "1"); crop?.forEach { number(it) }
        raw("0"); more()
    }

    /** What the High profile adds: colour, two depths, lossless, and the scaling lists if there are any. */
    private fun colour(chroma: Long = 1, luma: Long = 0, chromaDepth: Long = 0, lists: Fields.() -> Unit = { raw("0") }): Fields.() -> Unit =
        { number(chroma); number(luma); number(chromaDepth); raw("0"); lists() }

    private fun judged(vararg setup: ByteArray) = refusal(video(MimeTypes.VIDEO_H264) { setInitializationData(setup.toList()) })

    @Test fun `the size that counts is the coded one, in front of any crop`() {
        val large = description(256, 144).unit()
        assertEquals("1080 lines are coded as 1088", null, judged(description(crop = listOf(0, 0, 0, 4)).unit()))
        assertEquals("upright", null, judged(description(68, 120).unit()))
        assertEquals("in fields", null, judged(description(120, 34, whole = false).unit()))
        assertEquals("4096x2304 cropped to 1920x1080", PlaybackEnd.PICTURE_TOO_LARGE, judged(description(256, 144, listOf(0, 1_088, 0, 612)).unit()))
        assertEquals("1080x2400, as a phone records its screen", null, judged(description(68, 150, listOf(0, 4, 0, 0)).unit()))
        assertEquals("1080x2220", null, judged(description(68, 139, listOf(0, 4, 0, 2)).unit()))
        assertEquals("on its side", null, judged(description(150, 68).unit()))
        assertEquals("one block more across", PlaybackEnd.PICTURE_TOO_LARGE, judged(description(151, 68).unit()))
        assertEquals("one block more down", PlaybackEnd.PICTURE_TOO_LARGE, judged(description(150, 69).unit()))
        assertEquals("taller", PlaybackEnd.PICTURE_TOO_LARGE, judged(description(68, 151).unit()))
        assertEquals("1440x2400", PlaybackEnd.PICTURE_TOO_LARGE, judged(description(90, 150).unit()))
        assertEquals("cropped to 1080x2400", PlaybackEnd.PICTURE_TOO_LARGE, judged(description(90, 150, listOf(0, 180, 0, 0)).unit()))
        assertEquals("fields count double", PlaybackEnd.PICTURE_TOO_LARGE, judged(description(120, 68, whole = false).unit()))
        assertEquals("nothing left behind the crop", PlaybackEnd.BROKEN, judged(description(crop = listOf(0, 960, 0, 0)).unit()))
        assertEquals("a crop larger than the picture", PlaybackEnd.BROKEN, judged(description(crop = listOf(0, 0, 2_000, 0)).unit()))
        assertEquals("the second one counts too", PlaybackEnd.PICTURE_TOO_LARGE, judged(description().unit(), large))
        assertEquals("behind another unit in one piece", PlaybackEnd.PICTURE_TOO_LARGE, judged(byteArrayOf(0, 0, 0, 1, 0x68, 1, 2) + large))
    }

    @Test fun `every part a real description has is read`() {
        val flat: Fields.() -> Unit = { raw("1"); repeat(8) { raw("0") } }
        // The first list is sent, each step the same; the second says at once that the standard's own is used; the last is long.
        val sent: Fields.() -> Unit = { raw("1").raw("1"); repeat(16) { signed(0) }; raw("1").signed(-8); repeat(5) { raw("0") }; raw("1"); repeat(64) { signed(1) } }
        val good = mapOf(
            "Main" to description(profile = 77), "Extended" to description(profile = 88),
            "High" to description(profile = 100, high = colour()), "High, grey" to description(profile = 100, high = colour(chroma = 0)),
            "scaling lists, none sent" to description(profile = 100, high = colour(lists = flat)), "scaling lists" to description(profile = 100, high = colour(lists = sent)),
            "the largest of everything" to description(id = 31, frames = 12, order = { number(0).number(12) }, references = 16),
            "pictures in a cycle" to description(order = { number(1).raw("1").signed(-2_147_483_647).signed(2_147_483_647).number(255); repeat(255) { signed(-3) } }),
            "something about how it is shown" to description(more = { raw("1011") }),
        )
        assertEquals(emptyMap<String, Any>(), good.mapValues { judged(it.value.unit()) }.filterValues { it != null })
        // What is read in front of the size is stepped over exactly: a size one block too large is still found behind it.
        for (high in listOf(colour(lists = flat), colour(lists = sent))) assertEquals(PlaybackEnd.PICTURE_TOO_LARGE, judged(description(151, profile = 100, high = high).unit()))
        for (cycle in listOf(0L, 1L, 7L, 255L)) assertEquals("a cycle of $cycle", PlaybackEnd.PICTURE_TOO_LARGE,
            judged(description(151, order = { number(1).raw("0").signed(5).signed(-5).number(cycle); repeat(cycle.toInt()) { signed(it.toLong()) } }).unit()))
        assertEquals("zeros behind it", null, judged(description().unit() + ByteArray(5), byteArrayOf(0, 0, 0, 1, 0x68, 1)))
    }

    @Test fun `a description two readers could read in two ways is refused`() {
        fun zeros(n: Int): Fields.() -> Unit = { raw("0".repeat(n) + "1" + "0".repeat(n)) }
        val broken = mapOf(
            "offset_for_non_ref_pic with 33 zeros" to description(order = { number(1).raw("0"); zeros(33)(); signed(0).number(0) }),
            "with 32" to description(order = { number(1).raw("0"); zeros(32)(); signed(0).number(0) }),
            "with 64, which wrap round to nought" to description(order = { number(1).raw("0").raw("0".repeat(64) + "1" + "0".repeat(63) + "1").signed(0).number(0) }),
            "the offset between fields" to description(order = { number(1).raw("0").signed(0); zeros(32)(); number(0) }),
            "an offset in the cycle" to description(order = { number(1).raw("0").signed(0).signed(0).number(1); zeros(32)() }),
            "a step of a scaling list" to description(profile = 100, high = colour(lists = { raw("1").raw("1"); zeros(32)() })),
            "id 32" to description(id = 32), "frame numbers of 17 bits" to description(frames = 13),
            "order of pictures 3" to description(order = { number(3) }), "order in 17 bits" to description(order = { number(0).number(13) }),
            "a cycle of 256" to description(order = { number(1).raw("0").signed(0).signed(0).number(256); repeat(256) { signed(0) } }),
            "17 references" to description(references = 17),
            "colour 4" to description(profile = 100, high = colour(chroma = 4)), "15 bits" to description(profile = 100, high = colour(luma = 7)),
            "15 bits of colour" to description(profile = 100, high = colour(chromaDepth = 7)),
            "a step of 128" to description(profile = 100, high = colour(lists = { raw("1").raw("1").signed(128); repeat(15) { signed(0) }; repeat(7) { raw("0") } })),
            "a step of -129" to description(profile = 100, high = colour(lists = { raw("1").raw("1").signed(-129); repeat(15) { signed(0) }; repeat(7) { raw("0") } })),
            "4097 blocks" to description(across = 4_097), "a crop of 65521" to description(crop = listOf(0, 65_521, 0, 0)),
        )
        assertEquals(emptyMap<String, Any>(), broken.mapValues { judged(it.value.unit()) }.filterValues { it != PlaybackEnd.BROKEN })

        val whole = description(crop = listOf(0, 0, 0, 4)).unit()
        for (length in 5 until whole.size) assertEquals("ends after $length bytes", PlaybackEnd.BROKEN, judged(whole.copyOf(length)))
        assertEquals("the flag behind the crop is missing", PlaybackEnd.BROKEN, judged(Fields().apply {
            byte(66); byte(0); byte(40); number(0).number(0).number(2).number(1).raw("0").number(119).number(67).raw("1").raw("1").raw("0")
        }.unit()))
        assertEquals("two zeros and a 2", PlaybackEnd.BROKEN, judged(byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 0, 2, 40)))
        assertEquals("a 3 in front of a 4", PlaybackEnd.BROKEN, judged(byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 0, 3, 4)))
        assertEquals("5 KB", PlaybackEnd.BROKEN, judged(whole + ByteArray(5_000) { 1 }))
    }

    @Test fun `only the profiles that are played pass`() {
        // 139, 134 and 135 name a colour format too. To a reader that does not know them, the size stands elsewhere.
        for (profile in listOf(0, 44, 83, 86, 110, 118, 122, 128, 134, 135, 138, 139, 144, 244, 255)) for (high in listOf(colour(), {})) {
            assertEquals("profile $profile", PlaybackEnd.CANNOT_PLAY_FORMAT, judged(description(profile = profile, high = high).unit()))
        }
        assertEquals("4:2:2 under the name of High", PlaybackEnd.CANNOT_PLAY_FORMAT, judged(description(profile = 100, high = colour(chroma = 2)).unit()))
        assertEquals("10 bits under the name of High", PlaybackEnd.CANNOT_PLAY_FORMAT, judged(description(profile = 100, high = colour(luma = 2, chromaDepth = 2)).unit()))
        fun second(of: Fields) = of.unit().also { it[4] = 0x6F }
        assertEquals("a second view's", PlaybackEnd.CANNOT_PLAY_FORMAT, judged(second(description(profile = 118, high = colour()))))
        assertEquals("a second view's is held to the size too", PlaybackEnd.PICTURE_TOO_LARGE, judged(second(description(151))))
    }

    @Test fun `the reviewer's cropped file is refused`() {
        val out = Received()
        parse(arrayOf(Mp4Extractor(androidx.media3.extractor.text.SubtitleParser.Factory.UNSUPPORTED)), OneFileSource(mediaFile("cropped.mp4"), 0), out)
        val format = out.tracks.values.first().formats.first()
        assertEquals("precondition: Media3 tells what is left of it", 1_920 to 1_080, format.width to format.height)
        assertEquals(PlaybackEnd.PICTURE_TOO_LARGE, refusal(format))
    }

    @Test fun `a description inside a sample is read before the decoder has it, however it is cut up`() {
        val good = description().unit()
        val large = description(256, 144).unit()
        fun sample(bytes: ByteArray, piece: Int): PlaybackEnd? {
            val track = HeldOutput(Received(), MediaContainer.MP4, { 0 }, canSeek = true).track(0, C.TRACK_TYPE_VIDEO)
            track.format(video(MimeTypes.VIDEO_H264))
            return why {
                var at = 0
                val reader = androidx.media3.common.DataReader { to, offset, most ->
                    minOf(piece, most, bytes.size - at).also { System.arraycopy(bytes, at, to, offset, it); at += it }
                }
                while (at < bytes.size) track.sampleData(reader, bytes.size - at, false)
                track.sampleMetadata(0, 0, bytes.size, 0, null)
            }
        }
        val picture = byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(300) { 5 }
        for (piece in listOf(1, 2, 3, 7, 4_096)) {
            assertEquals("in pieces of $piece", null, sample(good + picture, piece))
            assertEquals("in pieces of $piece", PlaybackEnd.PICTURE_TOO_LARGE, sample(picture + large + picture, piece))
            assertEquals("last, in pieces of $piece", PlaybackEnd.PICTURE_TOO_LARGE, sample(picture + large, piece))
        }
    }

    @Test fun `a start code that comes another way than the picture behind it is a start code`() {
        // As the MP4 parser does it: it writes the start code itself, and the unit from the file.
        val unit = description(256, 144).unit()
        val track = HeldOutput(Received(), MediaContainer.MP4, { 0 }, canSeek = true).track(0, C.TRACK_TYPE_VIDEO)
        track.format(video(MimeTypes.VIDEO_H264))
        track.sampleData(ParsableByteArray(unit.copyOf(4)), 4)
        var at = 4
        val file = androidx.media3.common.DataReader { to, offset, most -> minOf(most, unit.size - at).also { System.arraycopy(unit, at, to, offset, it); at += it } }
        track.sampleData(file, unit.size - 4, false)
        assertEquals(PlaybackEnd.PICTURE_TOO_LARGE, why { track.sampleMetadata(0, 0, unit.size, 0, null) })
    }

    @Test fun `a move forgets a description it cut off`() {
        val output = HeldOutput(Received(), MediaContainer.MP4, { 0 }, canSeek = true)
        val track = output.track(0, C.TRACK_TYPE_VIDEO)
        track.format(video(MimeTypes.VIDEO_H264))
        fun add(bytes: ByteArray) = track.sampleData(ParsableByteArray(bytes), bytes.size)
        val picture = byteArrayOf(0, 0, 0, 1, 0x65, 9, 9)
        for (cut in listOf(2, 3, 4, 5, 9)) {
            add(description(256, 144).unit().copyOf(cut))
            output.restarted()
            add(picture)
            assertEquals("cut after $cut", null, why { track.sampleMetadata(0, 0, picture.size, 0, null) })
        }
    }

    @Test fun `pictures are read on after a move`() {
        val large = description(256, 144).unit()
        for ((mime, sample, why) in listOf(Triple(MimeTypes.VIDEO_H264, large, PlaybackEnd.PICTURE_TOO_LARGE), Triple(MimeTypes.VIDEO_VP9, vp9(64, 48, profile = 1), PlaybackEnd.CANNOT_PLAY_FORMAT), Triple(MimeTypes.VIDEO_VP8, vp8(3_840, 2_160), PlaybackEnd.PICTURE_TOO_LARGE))) {
            val output = HeldOutput(Received(), MediaContainer.MP4, { 0 }, canSeek = true)
            val track = output.track(0, C.TRACK_TYPE_VIDEO)
            track.format(video(mime))
            output.restarted()
            assertEquals(mime, why, why { track.sampleData(ParsableByteArray(sample), sample.size); track.sampleMetadata(0, 0, sample.size, 0, null) })
        }
    }

    @Test fun `a sample accounts for every byte written for it`() {
        for ((size, offset, expected) in listOf(Triple(100, 0, null), Triple(60, 40, null), Triple(99, 0, PlaybackEnd.BROKEN), Triple(50, 40, PlaybackEnd.BROKEN), Triple(101, 0, PlaybackEnd.BROKEN))) {
            held.restarted()
            val track = track()
            track.sampleData(ParsableByteArray(100), 100)
            assertEquals("$size and $offset of 100", expected, why { track.sampleMetadata(0, 0, size, offset, null) })
        }
    }

    @Test fun `the shape of a pixel is believed up to four to one`() {
        val shown = listOf(1f, 2f, 0.5f, 4f, 0.25f, 4.1f, 0.2f, 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, 4.656613E-10f).map { MediaLimits.shownWidth(64, it) }
        assertEquals(listOf(64, 128, 32, 256, 16, 64, 64, 64, 64, 64, 64, 64), shown)
    }

    // ── What a parser may ask for ────────────────────────────────────────────

    private class Asking(private val ask: (ExtractorInput) -> Unit) : Extractor by WavExtractor() {
        override fun init(output: ExtractorOutput) = Unit
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int { ask(input); return Extractor.RESULT_END_OF_INPUT }
    }

    private fun asking(ask: (ExtractorInput) -> Unit): PlaybackEnd? {
        val parser = HeldExtractor(Asking(ask), MediaContainer.WAV, { 0 })
        parser.init(Received())
        val endless = androidx.media3.common.DataReader { _, _, most -> most }
        return why { parser.read(DefaultExtractorInput(endless, 0, 1L shl 30), PositionHolder()) }
    }

    @Test fun `a parser looks at most 1 MiB ahead, and never skips backwards`() {
        val mib = 1 shl 20
        val ways = mapOf<String, (ExtractorInput, Int) -> Unit>(
            "peek" to { i, n -> i.peek(ByteArray(maxOf(n, 0)), 0, n) },
            "peekFully" to { i, n -> i.peekFully(ByteArray(maxOf(n, 0)), 0, n) },
            "peekFully to the end" to { i, n -> i.peekFully(ByteArray(maxOf(n, 0)), 0, n, true) },
            "advancePeekPosition" to { i, n -> i.advancePeekPosition(n) },
            "advancePeekPosition to the end" to { i, n -> i.advancePeekPosition(n, true) },
        )
        for ((way, look) in ways) {
            assertEquals(way, null, asking { look(it, mib) })
            assertEquals("$way: one more", PlaybackEnd.BROKEN, asking { look(it, mib + 1) })
            assertEquals("$way: in two steps", PlaybackEnd.BROKEN, asking { it.advancePeekPosition(mib); look(it, 1) })
            assertEquals("$way: negative", PlaybackEnd.BROKEN, asking { look(it, -1) })
        }
        for ((way, skip) in mapOf<String, (ExtractorInput) -> Unit>("skip" to { it.skip(-1) }, "skipFully" to { it.skipFully(-1) }, "skipFully to the end" to { it.skipFully(-1, true) })) {
            assertEquals(way, PlaybackEnd.BROKEN, asking(skip))
        }
    }

    @Test fun `samples are counted from each place anew`() {
        var out: TrackOutput? = null
        val parser = HeldExtractor(object : Extractor by WavExtractor() {
            override fun init(output: ExtractorOutput) { out = output.track(0, C.TRACK_TYPE_AUDIO).apply { format(audio(MimeTypes.AUDIO_RAW)) } }
            override fun seek(position: Long, timeUs: Long) = Unit
        }, MediaContainer.WAV, { 0 })
        parser.init(Received())
        fun many() = why { repeat(40_000) { out!!.sampleMetadata(0, 0, 0, 0, null) } }
        assertEquals("in one go they are allowed", null, many())
        parser.seek(0, 0)
        assertEquals("and again after a move", null, many())
        assertEquals("not twice as many without one", PlaybackEnd.BROKEN, many())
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
