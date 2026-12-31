package app.aroundtheblock.wallet.core.media

import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Log
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.flac.FlacExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ogg.OggExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.wav.WavExtractor
import app.aroundtheblock.wallet.core.media.MediaTestFiles.box
import app.aroundtheblock.wallet.core.media.MediaTestFiles.cat
import app.aroundtheblock.wallet.core.media.MediaTestFiles.chunk
import app.aroundtheblock.wallet.core.media.MediaTestFiles.ftyp
import app.aroundtheblock.wallet.core.media.MediaTestFiles.le32
import app.aroundtheblock.wallet.core.media.MediaTestFiles.mdat
import app.aroundtheblock.wallet.core.media.MediaTestFiles.stsz
import app.aroundtheblock.wallet.core.media.MediaTestFiles.table
import app.aroundtheblock.wallet.core.media.MediaTestFiles.u32
import app.aroundtheblock.wallet.core.media.MediaTestFiles.u64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.File
import java.util.Random

/**
 * [MediaFileCheck] against the parsers it guards: Media3's own extractors, at the version of the design, run
 * here over crafted and mutated files. Whatever the check lets through, a parser may not allocate more than
 * [MOST] for, name a sample over the limit, or spend [LONGEST_MS] on. So a place where the check's walk and a
 * parser read one file in two ways is found here, and not on a phone.
 */
class MediaParserOracleTest {
    @get:Rule val tmp = TemporaryFolder()
    private val file by lazy { tmp.newFile() }

    /** As on a phone: the parsers read on past a limit, and say nothing. */
    @Before fun asOnAPhone() { ParsableByteArray.setShouldEnforceLimitOnLegacyMethods(false); Log.setLogLevel(Log.LOG_LEVEL_OFF) }
    @After fun asItWas() { ParsableByteArray.setShouldEnforceLimitOnLegacyMethods(null); Log.setLogLevel(Log.LOG_LEVEL_ALL) }

    // ── running a parser ───────────────────────────────────────────────────────

    private class Run(val allocated: Long, val cpuMs: Long, val formats: List<Format>, val error: Throwable?, val endless: Boolean) {
        /** What is wrong with it, or null. An exception is not: a parser that gives up has done its work. */
        val fault: String? get() {
            val sample = formats.filter { it.sampleMimeType != MimeTypes.AUDIO_TRUEHD }.maxOfOrNull { it.maxInputSize } ?: 0
            return when {
                error is OutOfMemoryError -> "out of memory"
                allocated > MOST -> "${allocated shr 20} MB"
                sample > MediaFileCheck.MAX_SAMPLE_BYTES + 100 -> "a sample of ${sample shr 20} MB"
                cpuMs > LONGEST_MS -> "$cpuMs ms"
                endless -> "no end"
                else -> null
            }?.let { "$it (${error?.toString()?.take(100)} at ${error?.stackTrace?.firstOrNull { frame -> "media3" in frame.className }})" }
        }
    }

    private class Tracks : ExtractorOutput {
        val formats = ArrayList<Format>()
        private val sink = ByteArray(8_192)
        override fun track(id: Int, type: Int) = object : TrackOutput {
            override fun format(format: Format) { formats += format }
            override fun sampleData(input: DataReader, length: Int, allowEnd: Boolean, part: Int): Int =
                input.read(sink, 0, minOf(length, sink.size)).also { if (it < 0 && !allowEnd) throw EOFException() }
            override fun sampleData(data: ParsableByteArray, length: Int, part: Int) = data.skipBytes(length)
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, crypto: TrackOutput.CryptoData?) = Unit
        }
        override fun endTracks() = Unit
        override fun seekMap(map: SeekMap) = Unit
    }

    /** The JVM's own counters, by name: android.jar, which the tests compile against, has no `java.lang.management`. */
    private val threads = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val counters = Class.forName("com.sun.management.ThreadMXBean")
    private val bytesOf = counters.getMethod("getThreadAllocatedBytes", Long::class.java)
    private val cpuTime = counters.getMethod("getCurrentThreadCpuTime")
    private fun allocated() = bytesOf.invoke(threads, Thread.currentThread().id) as Long
    private fun cpuNanos() = cpuTime.invoke(threads) as Long

    private fun parse(extractor: Extractor, bytes: ByteArray, start: Int): Run {
        val length = (bytes.size - start).toLong()
        val tracks = Tracks()
        var error: Throwable? = null
        var reads = 0
        val allocated = allocated()
        val cpu = cpuNanos()
        try {
            extractor.init(tracks)
            val seek = PositionHolder()
            var position = 0L
            var result = Extractor.RESULT_SEEK
            while (result == Extractor.RESULT_SEEK && position in 0..length && reads < MOST_READS) {
                var at = start + position.toInt()
                val input = DefaultExtractorInput({ into, offset, count ->
                    if (at >= bytes.size) -1 else minOf(count, bytes.size - at).also { bytes.copyInto(into, offset, at, at + it); at += it }
                }, position, length)
                do result = extractor.read(input, seek) while (result == Extractor.RESULT_CONTINUE && ++reads < MOST_READS)
                position = seek.position
                reads++
            }
        } catch (t: Throwable) {
            error = t
        }
        return Run(allocated() - allocated, (cpuNanos() - cpu) / 1_000_000, tracks.formats, error, reads >= MOST_READS)
    }

    /** Every parser that could be given the container. */
    private fun parsersOf(container: MediaContainer): List<Extractor> = when (container) {
        MediaContainer.MP4 -> listOf(Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
        MediaContainer.MP3 -> listOf(Mp3Extractor())
        MediaContainer.WAV -> listOf(WavExtractor())
        MediaContainer.OGG -> listOf(OggExtractor())
        MediaContainer.FLAC -> listOf(FlacExtractor())
    }

    private fun check(bytes: ByteArray): MediaFile? = MediaFileCheck.read(file.apply { writeBytes(bytes) })

    /** What the parsers do that they may not, with a file the check lets through. */
    private fun faults(bytes: ByteArray): List<String> {
        val media = check(bytes) ?: return emptyList()
        return parsersOf(media.container).mapNotNull { parser -> parse(parser, bytes, media.start.toInt()).fault?.let { "${parser.javaClass.simpleName}: $it" } }
    }

    // ── files ──────────────────────────────────────────────────────────────────

    private fun resource(name: String) = javaClass.getResourceAsStream("/media/$name")!!.readBytes()
    private val good = listOf("plain.mp4", "tagged.mp4", "fragmented.mp4", "quicktime.mov", "protected.mp4", "sound.m4a",
        "tagged.mp3", "bare.mp3", "sound.ogg", "sound.wav", "sound.flac")

    /** A whole one-track movie around [stbl]'s first box and its sample sizes, so that the parser gets as far as reading them. */
    private fun movie(entry: ByteArray, sizes: ByteArray = stsz(0, 2, u32(10), u32(20)), brand: ByteArray = ftyp()) = cat(brand, box("moov",
        box("mvhd", ByteArray(100)),
        box("trak", box("tkhd", u32(0), u32(0), u32(0), u32(1), ByteArray(68)), box("mdia",
            box("mdhd", u32(0), u32(0), u32(0), u32(1_000), u32(1_000), u32(0)),
            box("hdlr", u32(0), u32(0), "soun".toByteArray(), ByteArray(13)),
            box("minf", MediaTestFiles.stbl(entry, table("stts", 1, u32(2), u32(1)), table("stsc", 1, u32(1), u32(2), u32(1)), table("stco", 1, u32(40)), sizes))))), mdat)

    /** Each names 200 MB or more in under 1.5 KB, to the parser given here. */
    private fun hostile(): Map<String, Pair<Extractor, ByteArray>> {
        fun mp4() = parsersOf(MediaContainer.MP4)[0]
        val big = MediaTestFiles.esds(200 shl 20)
        // The parser takes the first four bytes, a size of 1, for the length of the box, and so reads the next one from its second byte.
        val behind = 1 + 0x166
        val hidden = cat(u32(1), "free".toByteArray(), u64((behind + big.size).toLong()), ByteArray(behind - 16), big)
        // Sound of QuickTime's version 1 has 16 more fixed bytes. To the walk they begin a box that covers the rest.
        val fixed = ByteArray(28).also { it[9] = 1 }
        val quickTime = table("stsd", 1, box("mp4a", fixed, u32(16L + big.size), "free".toByteArray(), ByteArray(8), big))
        // The parser steps over four of the five bytes. With the size 0x73 of the box behind, the fifth says `stsz`, of 251 MB.
        val endsEarly = cat(box("meta", byteArrayOf(0, 0, 0, 0, 0x0F)), box("tszA", ByteArray(0x73 - 8)))
        val opusTags = resource("sound.ogg").also { ogg ->
            val at = String(ogg, Charsets.ISO_8859_1).indexOf("OpusTags") + 8
            le32(250_000_000).copyInto(ogg, at + 4 + ogg[at])
        }
        val picture = cat(u32(3), u32(0), u32(0), ByteArray(16), u32(200L shl 20), ByteArray(8))
        val sound = byteArrayOf(0x10, 0, 0x10, 0, 0, 0, 0, 0, 0, 0, 0x0A, 0xC4.toByte(), 0x42, 0xF0.toByte()) + ByteArray(20)
        val end = MediaTestFiles.block(1, 0, ByteArray(0), last = true)
        val format = MediaTestFiles.waveFormat(1)
        return mapOf(
            "meta that ends inside a header" to (mp4() to cat(ftyp(), endsEarly, box("moov", MediaTestFiles.trak()), mdat)),
            "a 64-bit size that hides a box" to (mp4() to movie(MediaTestFiles.audioEntry(hidden))),
            "QuickTime by a second ftyp" to (mp4() to movie(quickTime, brand = cat(ftyp(), ftyp("qt  ")))),
            "QuickTime by a later brand" to (mp4() to movie(quickTime, brand = box("ftyp", "zzzz".toByteArray(), u32(0), "qt  ".toByteArray()))),
            "a sample size for all" to (mp4() to movie(MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), sizes = stsz(0x60000000, 2))),
            "a WAV format" to (WavExtractor() to MediaTestFiles.wav(chunk("fmt ", 200L shl 20, format, ByteArray(64)))),
            "WAV ADPCM" to (WavExtractor() to MediaTestFiles.wav(
                chunk("fmt ", 20, byteArrayOf(0x11, 0, 1, 0), le32(0x7FFFFFFF), le32(0), byteArrayOf(4, 0, 4, 0, 2, 0, 1, 0)), chunk("data", 64, ByteArray(64)))),
            "a FLAC picture" to (FlacExtractor() to cat("fLaC".toByteArray(), MediaTestFiles.block(0, 34, sound), MediaTestFiles.block(6, picture.size, picture), end)),
            "a FLAC picture in a comment" to (FlacExtractor() to cat("fLaC".toByteArray(), MediaTestFiles.block(0, 34, sound),
                MediaTestFiles.comments(1, MediaTestFiles.pictureComment(200L shl 20)).let { MediaTestFiles.block(4, it.size, it) }, end)),
            "Opus comments" to (OggExtractor() to opusTags),
        )
    }

    // ── the tests ──────────────────────────────────────────────────────────────

    @Test fun `the parsers read every good file, within the bounds`() {
        for (name in good) {
            val bytes = resource(name)
            val media = check(bytes)!!
            val runs = parsersOf(media.container).map { parse(it, bytes, media.start.toInt()) }
            assertTrue("$name: no track, so nothing was tested", runs.any { it.formats.any { format -> format.sampleMimeType != null } })
            assertEquals(name, emptyList<String>(), runs.mapNotNull { it.fault })
        }
    }

    @Test fun `a file that makes a parser run wild is refused`() {
        val files = hostile()
        val tame = files.filterValues { (parser, bytes) -> parse(parser, bytes, 0).fault == null }.keys
        assertEquals("precondition: the parser does run wild", emptySet<String>(), tame)
        assertEquals("accepted", emptySet<String>(), files.filterValues { (_, bytes) -> check(bytes) != null }.keys)
    }

    /**
     * Mutations of the good and the hostile files, always the same ones. `MEDIA_FUZZ_INPUTS` and `MEDIA_FUZZ_SEED`
     * run others; what is found is kept in the directory `MEDIA_FUZZ_FINDS`.
     */
    @Test(timeout = 3_600_000) fun `no mutated file the check accepts makes a parser run wild`() {
        val inputs = System.getenv("MEDIA_FUZZ_INPUTS")?.toInt() ?: 30_000
        val random = Random(System.getenv("MEDIA_FUZZ_SEED")?.toLong() ?: 417)
        val seeds = good.map(::resource) + hostile().values.map { it.second } +
            MediaTestFiles.vorbis(MediaTestFiles.comments(2, "A=b".toByteArray(), MediaTestFiles.pictureComment(0)))
        val found = LinkedHashMap<String, Int>()
        val accepted = HashMap<MediaContainer, Int>()
        repeat(inputs) {
            var bytes = seeds[random.nextInt(seeds.size)]
            repeat(1 + random.nextInt(4)) { bytes = mutated(bytes, seeds, random) }
            val media = check(bytes) ?: return@repeat
            accepted.merge(media.container, 1, Int::plus)
            for (fault in faults(bytes)) if (found.merge(fault.replace(Regex("[0-9]{2,}"), "N"), 1, Int::plus) == 1) {
                System.getenv("MEDIA_FUZZ_FINDS")?.let { File(it, "find${found.size}.bin").writeBytes(bytes) }
            }
        }
        println("media fuzz: $inputs inputs, accepted $accepted")
        assertEquals(emptyMap<String, Int>(), found)
        for (container in MediaContainer.entries) assertTrue("$container: hardly any reached a parser: $accepted", (accepted[container] ?: 0) > inputs / 200)
    }

    private val names = ("moov trak mdia minf stbl stsd stts ctts stsc stco co64 stss stsz stz2 edts elst udta meta ilst keys hdlr mvex moof traf " +
        "trun tfhd tfdt trex sidx senc saio saiz sgpd sbgp pssh sinf schm schi tenc frma esds avcC hvcC av1C dOps dfLa alac wave mp4a avc1 encv " +
        "enca Opus fLaC av01 vp09 free mdat ftyp tref chap axte sv3d svhd proj vexu uuid emsg tx3g colr clli mdcv dvcC btrt vpcC data mean name " +
        "smta chpl fmt  LIST OggS").chunked(5).map { it.take(4) }
    private val numbers = longArrayOf(0, 1, 2, 7, 8, 9, 16, 0xFF, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF, 0x20000000, 0x10000000, 999_999, 65_535)

    /** One change to a copy, more often than not at something that looks like the head of a box. */
    private fun mutated(from: ByteArray, seeds: List<ByteArray>, random: Random): ByteArray {
        val bytes = from.copyOf(maxOf(from.size, 32))
        val heads = (4 until bytes.size - 4).filter { at -> (at until at + 4).all { bytes[it] in 0x20..0x7A } }
        val at = if (heads.isNotEmpty() && random.nextInt(4) != 0) heads[random.nextInt(heads.size)] - 4 else random.nextInt(bytes.size - 8)
        fun write(what: ByteArray, to: Int) = bytes.also { what.copyInto(it, to, 0, minOf(what.size, it.size - to)) }
        fun number() = if (random.nextInt(4) == 0) random.nextInt(70_000).toLong() else numbers[random.nextInt(numbers.size)]
        return when (random.nextInt(10)) {
            0 -> write(byteArrayOf(random.nextInt().toByte()), random.nextInt(bytes.size))
            1 -> write(names[random.nextInt(names.size)].toByteArray(), at + 4)
            2 -> write(u32(number()), at)
            3 -> write(u32(number()), minOf(bytes.size - 4, at + 8 + 4 * random.nextInt(8)))
            4 -> write(le32(number()), minOf(bytes.size - 4, at + 8 + 4 * random.nextInt(8)))
            5 -> { // the box a little longer or shorter
                val size = (0..3).fold(0L) { size, i -> size shl 8 or (bytes[at + i].toLong() and 0xFF) }
                write(u32(size + random.nextInt(17) - 8), at)
            }
            6 -> { // a piece of another file
                val other = seeds[random.nextInt(seeds.size)]
                val start = random.nextInt(other.size)
                write(other.copyOfRange(start, minOf(other.size, start + 1 + random.nextInt(64))), random.nextInt(bytes.size))
            }
            7 -> cat(bytes.copyOf(at), ByteArray(random.nextInt(24)) { random.nextInt().toByte() }, bytes.copyOfRange(at, bytes.size))
            8 -> cat(bytes.copyOf(at), bytes.copyOfRange(minOf(bytes.size, at + random.nextInt(24)), bytes.size))
            else -> write(ByteArray(8) { if (random.nextBoolean()) 0 else -1 }, at + 8)
        }
    }

    private companion object {
        /** What a parser may allocate in all for one of these small files: 4.2 of the design. */
        const val MOST = 16L * 1024 * 1024
        const val LONGEST_MS = 2_000L
        const val MOST_READS = 5_000
    }
}
