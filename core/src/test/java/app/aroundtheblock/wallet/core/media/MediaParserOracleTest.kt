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
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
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

    private class Run(val allocated: Long, val cpuMs: Long, val formats: List<Format>, val error: Throwable?, val endless: Boolean,
        /** The bytes it read, when they are many times the file. */ val taken: Long?,
    ) {
        /** What is wrong with it, or null. An exception is not: a parser that gives up has done its work. */
        val fault: String? get() {
            val sample = formats.filter { it.sampleMimeType != MimeTypes.AUDIO_TRUEHD }.maxOfOrNull { it.maxInputSize } ?: 0
            return when {
                error is OutOfMemoryError -> "out of memory"
                allocated > MOST -> "${allocated shr 20} MB"
                sample > MediaFileCheck.MAX_SAMPLE_BYTES + 100 -> "a sample of ${sample shr 20} MB"
                cpuMs > LONGEST_MS -> "$cpuMs ms"
                endless -> "no end"
                taken != null -> "$taken bytes read"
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
        var map: SeekMap? = null
        override fun seekMap(map: SeekMap) { this.map = map }
    }

    /** The JVM's own counters, by name: android.jar, which the tests compile against, has no `java.lang.management`. */
    private val threads = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val counters = Class.forName("com.sun.management.ThreadMXBean")
    private val bytesOf = counters.getMethod("getThreadAllocatedBytes", Long::class.java)
    private val cpuTime = counters.getMethod("getCurrentThreadCpuTime")
    private fun allocated() = bytesOf.invoke(threads, Thread.currentThread().id) as Long
    private fun cpuNanos() = cpuTime.invoke(threads) as Long

    /** Reads the whole file, then what a player reads after each of a few seeks. */
    private fun parse(extractor: Extractor, bytes: ByteArray, start: Int, mostReads: Int = MOST_READS): Run {
        val length = (bytes.size - start).toLong()
        val tracks = Tracks()
        var error: Throwable? = null
        var reads = 0
        var opened = 0
        var taken = 0L
        fun readFrom(place: Long, limit: Int) {
            var position = place
            var result = Extractor.RESULT_SEEK
            val seek = PositionHolder()
            while (result == Extractor.RESULT_SEEK && position in 0..length && reads < limit) {
                var at = start + position.toInt()
                opened++
                val input = DefaultExtractorInput({ into, offset, count ->
                    if (at >= bytes.size) -1 else minOf(count, bytes.size - at).also { bytes.copyInto(into, offset, at, at + it); at += it; taken += it }
                }, position, length)
                do result = extractor.read(input, seek) while (result == Extractor.RESULT_CONTINUE && ++reads < limit)
                position = seek.position
                reads++
            }
        }
        val allocated = allocated()
        val cpu = cpuNanos()
        try {
            extractor.init(tracks)
            readFrom(0, mostReads)
        } catch (t: Throwable) {
            error = t
        }
        val endless = reads >= mostReads
        val takenAtFirst = taken
        val map = tracks.map
        // The player does not seek in fragments (section 12 of the design).
        if (map != null && map.isSeekable && extractor !is FragmentedMp4Extractor && error !is OutOfMemoryError) {
            val random = Random(length)
            for (time in listOf(0L, map.durationUs) + List(3) { (random.nextDouble() * map.durationUs).toLong() }) {
                try {
                    for (point in map.getSeekPoints(maxOf(0, time)).let { setOf(it.first, it.second) }) {
                        extractor.seek(point.position, maxOf(0, time))
                        readFrom(point.position, reads + 400)
                    }
                } catch (t: Throwable) {
                    if (t is OutOfMemoryError) error = t
                }
            }
        }
        // Opening the file at another place costs the test's own input a buffer each time, not the parser.
        return Run(allocated() - allocated - opened * OPENING, (cpuNanos() - cpu) / 1_000_000, tracks.formats, error,
            endless, takenAtFirst.takeIf { it > 10 * length + (1 shl 20) })
    }

    /** Every parser that could be given the container. */
    private fun parsersOf(container: MediaContainer): List<Extractor> = when (container) {
        MediaContainer.MP4 -> listOf(Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
        MediaContainer.MP3 -> listOf(Mp3Extractor())
        MediaContainer.WAV -> listOf(WavExtractor())
    }

    private fun check(bytes: ByteArray): MediaFile? = MediaFileCheck.read(file.apply { writeBytes(bytes) }) as? MediaFile

    /** What the check itself may not do with a stranger's file, or null. It is held to what it holds the parsers to. */
    private fun faultOfCheck(bytes: ByteArray): String? {
        file.writeBytes(bytes)
        val allocated = allocated()
        val cpu = cpuNanos()
        val error = runCatching { MediaFileCheck.read(file) }.exceptionOrNull()
        val ms = (cpuNanos() - cpu) / 1_000_000
        val took = allocated() - allocated
        return when {
            error != null -> "the check threw $error"
            took > MOST -> "the check allocated ${took shr 20} MB"
            ms > LONGEST_MS -> "the check took $ms ms"
            else -> null
        }
    }

    /** What the parsers do that they may not, with a file the check lets through. */
    private fun faults(bytes: ByteArray): List<String> {
        val media = check(bytes) ?: return emptyList()
        return parsersOf(media.container).mapNotNull { parser -> parse(parser, bytes, media.start.toInt()).fault?.let { "${parser.javaClass.simpleName}: $it" } }
    }

    // ── files ──────────────────────────────────────────────────────────────────

    private fun resource(name: String) = javaClass.getResourceAsStream("/media/$name")!!.readBytes()
    private val good = listOf("plain.mp4", "tagged.mp4", "fragmented.mp4", "quicktime.mov", "sound.m4a",
        "chapters.m4b", "tagged.mp3", "bare.mp3", "sound.wav")

    /** A movie of two samples of sound in [entry]. */
    private fun sound(entry: ByteArray, sizes: ByteArray = stsz(0, 2, u32(10), u32(20)), brand: ByteArray = ftyp()) =
        MediaTestFiles.movie(MediaTestFiles.track(1, "soun", entry, 2, sizes), brand = brand)

    /** An `hvcC` whose video parameter set names [layerSets]: under 100 bytes, from which the parser builds that many lists. */
    private fun hevcSetup(layerSets: Long): ByteArray {
        val bits = StringBuilder()
        fun put(value: Long, count: Int) { for (i in count - 1 downTo 0) bits.append(value shr i and 1) }
        fun exp(value: Long) { val length = 64 - java.lang.Long.numberOfLeadingZeros(value + 1); put(0, length - 1); put(value + 1, length) }
        put(0, 4); put(3, 2); put(1, 6); put(0, 3); put(0x1FFFF, 17); put(1, 8); put(0xFFFFFFFF, 32); put(0, 48); put(93, 8); put(1, 1)
        repeat(3) { exp(1) }
        put(63, 6); exp(layerSets); put(0, 48); put(0, 48)
        val plain = bits.toString().padEnd((bits.length + 7) / 8 * 8, '0').chunked(8).map { it.toInt(2).toByte() }
        // Two zeros may not be followed by a small byte: a three is put between.
        val escaped = ArrayList<Byte>()
        for (byte in plain) { if (byte in 0..3 && escaped.takeLast(2) == listOf<Byte>(0, 0)) escaped += 3; escaped += byte }
        val set = byteArrayOf(0x40, 1) + escaped
        return box("hvcC", ByteArray(21), byteArrayOf(3, 1, 0x20, 0, 1, 0, set.size.toByte()), set)
    }

    /** A song whose [count] chapter titles are all the same [size] bytes. */
    private fun chapters(count: Int, size: Int): ByteArray {
        fun build(at: Long) = MediaTestFiles.movie(
            MediaTestFiles.track(1, "soun", MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), 2, stsz(4, 2), { at }, extra = arrayOf(box("tref", box("chap", u32(2))))),
            MediaTestFiles.track(2, "text", table("stsd", 1, box("text", ByteArray(60))), count, stsz(size.toLong(), count.toLong()), { at + it % 2 }),
            media = size + 8)
        return build(build(0).size - size - 8L)
    }

    /** Chapters again, in a track whose version hides its number, and shown by [edits] edits. */
    private fun hiddenChapters(version: Long, edits: Int): ByteArray {
        val track = MediaTestFiles.track(2, "text", table("stsd", 1, box("text", ByteArray(60))), 8, stsz(1 shl 20, 8), { 40 }, edits = List(edits) { 0L })
        // The parser reads the number where a wide header has it, the check of a narrow one reads another.
        val wide = box("tkhd", u32(version shl 24), ByteArray(16), u32(2), ByteArray(72))
        val narrow = 8 + 84
        val renumbered = box("trak", wide, track.copyOfRange(8 + narrow, track.size))
        return MediaTestFiles.movie(MediaTestFiles.track(1, "soun", MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), 2, stsz(4, 2), extra = arrayOf(box("tref", box("chap", u32(2))))),
            renumbered, media = 8 shl 20)
    }

    /** A protected song in a fragment whose [samples] each have 255 bytes of keys, says one number. */
    private fun fragmentKeys(samples: Long): ByteArray {
        val keys = box("sinf", box("frma", "mp4a".toByteArray()), box("schm", u32(0), "cenc".toByteArray(), u32(0x10000)),
            box("schi", box("tenc", u32(0), byteArrayOf(0, 0, 1, 8), ByteArray(16))))
        return cat(ftyp(), box("moov", MediaTestFiles.mvhd(1_000, 0),
            MediaTestFiles.track(1, "soun", MediaTestFiles.audioEntry(keys, MediaTestFiles.esds(5), type = "enca"), 0, stsz(0, 0)),
            box("mvex", box("trex", u32(0), u32(1), u32(1), u32(20), u32(4), u32(0)))),
            box("moof", box("traf", box("tfhd", u32(0x20000), u32(1)), table("trun", samples), box("saiz", u32(0), byteArrayOf(-1), u32(samples)))), mdat)
    }

    /** Each makes the parser given here run wild. */
    private fun hostile(): Map<String, Pair<Extractor, ByteArray>> {
        fun mp4() = parsersOf(MediaContainer.MP4)[0]
        fun fragmented() = parsersOf(MediaContainer.MP4)[1]
        fun song(vararg more: ByteArray) = MediaTestFiles.movie(MediaTestFiles.track(1, "soun", MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), 2, stsz(4, 2)), *more)
        // 255 pieces in 40 bytes, sixteen times. The lengths are read from what stands behind: 8,738 bytes each.
        val setups = table("stsd", 17, MediaTestFiles.repeated(16, box("avc1", ByteArray(78) { 0x22 }, box("avcC", byteArrayOf(1, 66, 0, 10, -1, 0xE0.toByte(), -1)))),
            box("tmcd", ByteArray(2_400_000) { 0x22 }))
        val big = MediaTestFiles.esds(200 shl 20)
        // The parser takes the first four bytes, a size of 1, for the length of the box, and so reads the next one from its second byte.
        val behind = 1 + 0x166
        val hidden = cat(u32(1), "free".toByteArray(), u64((behind + big.size).toLong()), ByteArray(behind - 16), big)
        // Sound of QuickTime's version 1 has 16 more fixed bytes. To the walk they begin a box that covers the rest.
        val fixed = ByteArray(28).also { it[9] = 1 }
        val quickTime = table("stsd", 1, box("mp4a", fixed, u32(16L + big.size), "free".toByteArray(), ByteArray(8), big))
        // The parser steps over four of the five bytes. With the size 0x73 of the box behind, the fifth says `stsz`, of 251 MB.
        val endsEarly = cat(box("meta", byteArrayOf(0, 0, 0, 0, 0x0F)), box("tszA", ByteArray(0x73 - 8)))
        val format = MediaTestFiles.waveFormat(1)
        return mapOf(
            "meta that ends inside a header" to (mp4() to cat(ftyp(), endsEarly, box("moov", MediaTestFiles.trak()), mdat)),
            "a 64-bit size that hides a box" to (mp4() to sound(MediaTestFiles.audioEntry(hidden))),
            "QuickTime by a second ftyp" to (mp4() to sound(quickTime, brand = cat(ftyp(), ftyp("qt  ")))),
            "QuickTime by a later brand" to (mp4() to sound(quickTime, brand = box("ftyp", "zzzz".toByteArray(), u32(0), "qt  ".toByteArray()))),
            "a sample size for all" to (mp4() to sound(MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), sizes = stsz(0x60000000, 2))),
            "a WAV format" to (WavExtractor() to MediaTestFiles.wav(chunk("fmt ", 200L shl 20, format, ByteArray(64)))),
            "WAV ADPCM" to (WavExtractor() to MediaTestFiles.wav(
                chunk("fmt ", 20, byteArrayOf(0x11, 0, 1, 0), le32(0x7FFFFFFF), le32(0), byteArrayOf(4, 0, 4, 0, 2, 0, 1, 0)), chunk("data", 64, ByteArray(64)))),
            "HEVC" to (mp4() to MediaTestFiles.movie(MediaTestFiles.track(1, "vide", MediaTestFiles.videoEntry(hevcSetup(1_000_000), type = "hvc1"), 2, stsz(4, 2)))),
            "HEVC's setup in an H.264 entry" to (mp4() to MediaTestFiles.movie(MediaTestFiles.track(1, "vide", MediaTestFiles.videoEntry(hevcSetup(1_000_000)), 2, stsz(4, 2)))),
            "lists of chapters read past their boxes" to (mp4() to song(box("udta",
                MediaTestFiles.repeated(50, box("chpl", ByteArray(5), u32(10_000))), box("free", ByteArray(100_000))))),
            "chapters of a track with a version nobody writes" to (mp4() to hiddenChapters(2, 30)),
            "H.264 pieces read past their box" to (mp4() to MediaTestFiles.movie(MediaTestFiles.track(1, "vide", setups, 2, stsz(4, 2)))),
            "keys in a fragment" to (fragmented() to fragmentKeys(249_000)),
            "an index for each fragment" to (fragmented() to cat(ftyp(), box("moov", MediaTestFiles.mvhd(1_000, 0), box("mvex")),
                *Array(1_500) { box("sidx", u32(0), u32(1), u32(1_000), u32(it.toLong()), u32(it * 100L), byteArrayOf(0, 0, 0, 1), u32(100), u32(1), u32(0)) })),
            "samples to start from" to (mp4() to MediaTestFiles.movie(MediaTestFiles.track(1, "soun", MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), 300_000,
                stsz(1, 300_000), { 40L }, extraTable = table("stss", 300_000, MediaTestFiles.numbers(300_000) { it + 1L })), media = 300_000)),
            "chapters that are all one place" to (mp4() to chapters(1_000, 65_537)),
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

    /** 30 minutes of 60 fps video and 48 kHz AAC, with three edits in each that show nearly all of it: the most that the check lets through. */
    @Test fun `the longest ordinary recording passes, and its tables stay under the limit`() {
        fun track(id: Long, handler: String, entry: ByteArray, samples: Int, size: Long) =
            MediaTestFiles.track(id, handler, entry, samples, stsz(0, samples.toLong(), MediaTestFiles.numbers(samples) { size }), { 40L + it }, edits = listOf(1, 2, 3))
        val recording = MediaTestFiles.movie(track(1, "vide", MediaTestFiles.videoEntry(box("vpcC", ByteArray(12)), type = "vp09"), 108_000, 40), track(2, "soun", MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), 84_375, 20),
            media = 5_000_000)
        assertEquals(MediaFile(MediaContainer.MP4), check(recording))
        // Read far enough for all tables to stand, and not to the end.
        val run = parse(parsersOf(MediaContainer.MP4)[0], recording, 0, mostReads = 200)
        println("30 minutes: ${run.allocated shr 20} MiB, ${run.formats.size} tracks, error ${run.error}")
        assertTrue("the parser did not get as far as its tables", run.formats.size == 2)
        // The header is read too, once as it stands and once as boxes.
        assertTrue("${run.allocated} bytes", run.allocated <= MediaFileCheck.MAX_TABLE_BYTES + (8 shl 20))
    }

    @Test fun `a file that makes a parser run wild is refused`() {
        val files = hostile()
        val tame = files.filterValues { (parser, bytes) -> parse(parser, bytes, 0).fault == null }.keys
        assertEquals("precondition: the parser does run wild", emptySet<String>(), tame)
        assertEquals("accepted", emptySet<String>(), files.filterValues { (_, bytes) -> check(bytes) != null }.keys)
    }

    /** Files as large as they may be, each with as much of one thing as the check might look at. */
    @Test fun `the check itself stays within the bounds`() {
        fun heads(count: Int) = MediaTestFiles.repeated(count, box("tkhd", ByteArray(12), u32(7), ByteArray(4)))
        val named = box("trak", box("tref", box("chap", MediaTestFiles.numbers(1_040_000) { it + 1_000_000L })))
        val moov = box("moov", MediaTestFiles.trak())
        val nearly = ByteArray(200_000) { byteArrayOf(-1, -5, 0x94.toByte(), 0)[it % 4] }
        val files = mapOf(
            "chapter numbers, and many numbers of the track" to cat(ftyp(), box("moov", box("trak", heads(1_000))), *Array(7) { named }, mdat),
            "the same inside the movie" to cat(ftyp(), box("moov", box("trak", heads(100), box("tref", box("chap", MediaTestFiles.numbers(900_000) { it + 1_000_000L })))), mdat),
            "boxes" to cat(ftyp(), moov, MediaTestFiles.repeated(16, box("moof", MediaTestFiles.repeated(4_000, box("free"))))),
            "boxes far apart" to cat(ftyp(), moov, MediaTestFiles.repeated(4_000, box("free", ByteArray(8_000)))),
            "sizes of samples" to cat(ftyp(), moov, MediaTestFiles.repeated(7, stsz(0, 1_040_000, ByteArray(4_160_000)))),
            "edits" to cat(ftyp(), moov, MediaTestFiles.repeated(7, table("elst", 340_000, ByteArray(340_000 * 12)))),
            "tags in front of an MP3" to cat(MediaTestFiles.repeated(3_200_000, MediaTestFiles.id3(0, 0)), MediaTestFiles.frames),
            "an MP3 that nearly begins, behind a tag" to cat(MediaTestFiles.id3(0, 0), nearly), "an MP3 that nearly begins" to nearly,
            "chunks of a WAV" to MediaTestFiles.wav(MediaTestFiles.repeated(1_023, chunk("LIST", 30_000, ByteArray(30_000))),
                chunk("fmt ", 16, MediaTestFiles.waveFormat(1)), chunk("data", 4, ByteArray(4))),
        )
        faultOfCheck(MediaTestFiles.good)
        assertEquals(emptyMap<String, String>(), (files + hostile().mapValues { it.value.second }).mapNotNull { (name, bytes) -> faultOfCheck(bytes)?.let { name to it } }.toMap())
    }

    /**
     * A parser that circles for ever ends this test by its time limit, with the parser's place in the trace.
     * Mutations of the good and the hostile files, always the same ones. `MEDIA_FUZZ_INPUTS` and `MEDIA_FUZZ_SEED`
     * run others; what is found is kept in the directory `MEDIA_FUZZ_FINDS`.
     */
    @Test(timeout = 1_800_000) fun `no mutated file the check accepts makes a parser run wild`() {
        val inputs = System.getenv("MEDIA_FUZZ_INPUTS")?.toInt() ?: 30_000
        val random = Random(System.getenv("MEDIA_FUZZ_SEED")?.toLong() ?: 417)
        val seeds = good.map(::resource) + hostile().values.map { it.second }.filter { it.size < 10_000 } + chapters(20, 200) +
            MediaTestFiles.movie(MediaTestFiles.track(1, "soun", MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), 2, stsz(4, 2), edits = listOf(-1, 1)),
                box("udta", box("smta", u32(0), box("mdln", ByteArray(8)), box("saut", ByteArray(8))), box("chpl", ByteArray(5), u32(1), ByteArray(8), byteArrayOf(1, 65))))
        val found = LinkedHashMap<String, Int>()
        val accepted = HashMap<MediaContainer, Int>()
        var grownAccepted = 0
        repeat(inputs) {
            val whole = random.nextInt(3) == 0
            var bytes = if (whole) grown(random) else seeds[random.nextInt(seeds.size)]
            // A grown file is tried as it is, or with one change.
            repeat(if (whole) random.nextInt(2) else 1 + random.nextInt(4)) { bytes = mutated(bytes, seeds, random) }
            faultOfCheck(bytes)?.let { found.merge(it.replace(Regex("[0-9]{2,}"), "N"), 1, Int::plus) }
            val media = check(bytes) ?: return@repeat
            accepted.merge(media.container, 1, Int::plus)
            if (whole) grownAccepted++
            for (fault in faults(bytes)) if (found.merge(fault.replace(Regex("[0-9]{2,}"), "N"), 1, Int::plus) == 1) {
                System.getenv("MEDIA_FUZZ_FINDS")?.let { File(it, "find${found.size}.bin").writeBytes(bytes) }
            }
        }
        println("media fuzz: $inputs inputs, accepted $accepted, $grownAccepted of them grown")
        assertTrue("hardly any grown file reached a parser: $grownAccepted", grownAccepted > inputs / 100)
        assertEquals(emptyMap<String, Int>(), found)
        for (container in MediaContainer.entries) assertTrue("$container: hardly any reached a parser: $accepted", (accepted[container] ?: 0) > inputs / 200)
    }

    private val names = ("moov trak mdia minf stbl stsd stts ctts stsc stco co64 stss stsz stz2 edts elst udta meta ilst keys hdlr mvex moof traf " +
        "trun tfhd tfdt trex sidx senc saio saiz sgpd sbgp pssh sinf schm schi tenc frma esds avcC hvcC av1C dOps dfLa alac wave mp4a avc1 encv " +
        "enca Opus fLaC av01 vp09 free mdat ftyp tref chap axte sv3d svhd proj vexu uuid emsg tx3g colr clli mdcv dvcC btrt vpcC data mean name " +
        "smta chpl fmt  LIST OggS").chunked(5).map { it.take(4) }
    private val numbers = longArrayOf(0, 1, 2, 7, 8, 9, 16, 0xFF, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF, 0x20000000, 0x10000000, 999_999, 65_535)

    /**
     * A movie that is well formed as boxes go, with something random in the places a parser reads: any box in any of
     * them, with any version, counts and lengths. A mutated file mostly breaks the sizes around the change, and never gets there.
     */
    private fun grown(random: Random): ByteArray {
        fun number() = if (random.nextBoolean()) random.nextInt(6).toLong() else numbers[random.nextInt(numbers.size)]
        val tags = listOf("covr", "----", "trkn", "gnre", "tmpo", "disk", "\u00a9nam", "\u0000\u0000\u0000\u0001")
        /** What stands in each box that holds others. */
        val within = tags.associateWith { listOf("data", "mean", "name") } + mapOf(
            "ilst" to tags, "tref" to listOf("chap"), "edts" to listOf("elst"), "wave" to listOf("esds", "frma"), "sv3d" to listOf("proj", "svhd"),
            "udta" to listOf("chpl", "smta", "meta", "\u00a9xyz", "free", "ilst"), "meta" to listOf("hdlr", "keys", "ilst", "ilst"))
        fun leaf(): ByteArray = cat(byteArrayOf(random.nextInt(4).toByte()), ByteArray(3 + random.nextInt(3)),
            *Array(random.nextInt(8)) { if (random.nextBoolean()) u32(number()) else ByteArray(random.nextInt(12)) { random.nextInt().toByte() } })
        /** What a box of this name holds when it is right, or nearly: else most files end at the first count. */
        fun right(name: String): ByteArray? = when (name) {
            "chpl" -> cat(ByteArray(5), u32(2), *Array(2) { cat(u64(number()), byteArrayOf(2, 65, 66)) })
            "smta" -> cat(u32(0), box("mdln", ByteArray(4)), box("saut", ByteArray(random.nextInt(12))), box("srfr", ByteArray(4)))
            "hdlr" -> cat(ByteArray(8), "mdta".toByteArray(), ByteArray(13))
            "keys" -> cat(u32(0), u32(2), *Array(2) { cat(u32(8L + random.nextInt(3)), "mdta".toByteArray(), ByteArray(2)) })
            "esds" -> MediaTestFiles.esds(random.nextInt(6), format = listOf(0x40, 0x69, 0xAD, 0xDD)[random.nextInt(4)]).let { it.copyOfRange(8, it.size) }
            "avcC" -> cat(byteArrayOf(1, 66, 0, 10, -1, 0xE1.toByte(), 0, 4, 0x67, 66, random.nextInt().toByte(), 10, 1, 0, 1, 0x68))
            "tkhd" -> cat(u32(0), ByteArray(8), u32(1L + random.nextInt(3)), ByteArray(68))
            "stss", "ctts", "co64", "stsc" -> cat(u32(0), u32(1), u32(1), u32(number()), u32(1))
            "elst" -> cat(u32(0), u32(1), u32(40), u32(number()), u32(0x10000))
            "sidx" -> cat(ByteArray(8), u32(1_000), ByteArray(10), byteArrayOf(0, 1), u32(number()), u32(number()), u32(0))
            "trun" -> cat(u32(0), u32(random.nextInt(9).toLong()))
            "tfdt", "mehd" -> cat(u32(0), u32(number()))
            else -> null
        }
        fun some(names: List<String>, most: Int, depth: Int = 0): ByteArray = cat(*Array(random.nextInt(most + 1)) {
            val name = names[random.nextInt(names.size)]
            val inner = within[name]?.takeIf { depth < 4 && random.nextInt(8) != 0 }
            val inside = when {
                inner != null -> cat(if (name == "meta") u32(0) else ByteArray(0), some(inner, 3, depth + 1))
                random.nextInt(5) == 0 -> leaf()
                else -> right(name) ?: leaf()
            }
            box(name, inside)
        })
        val entry = listOf("esds", "avcC", "vpcC", "dOps", "wave", "sv3d", "proj", "st3d", "colr", "btrt", "pasp", "clli", "mdcv", "frma") +
            if (random.nextInt(8) == 0) listOf("hvcC", "sinf") else emptyList()
        fun track(id: Long): ByteArray {
            val sound = random.nextBoolean()
            val kinds = if (sound) listOf("mp4a", "Opus", ".mp3") else listOf("avc1", "vp09", "vp08")
            val kind = if (random.nextInt(4) == 0) listOf("text", "tx3g", "mp4s", "mett", "c608", "camm", "wvtt")[random.nextInt(7)] else kinds[random.nextInt(3)]
            val fixed = ByteArray(if (kind == "mp4s") 8 else if (kind in kinds) (if (sound) 28 else 78) else 20)
            return MediaTestFiles.track(id, if (kind in kinds) (if (sound) "soun" else "vide") else "text", table("stsd", 1, box(kind, fixed, if (kind in kinds || kind == "mp4s") some(entry, 3) else leaf())),
                2, stsz(4, 2), edits = if (random.nextBoolean()) emptyList() else List(random.nextInt(4)) { it - 1L },
                extra = arrayOf(some(listOf("udta", "tref", "chap", "edts", "elst", "tkhd", "meta"), 2), if (random.nextBoolean()) box("tref", box("chap", u32(1L + random.nextInt(3)))) else ByteArray(0)),
                extraTable = some(listOf("stss", "ctts", "co64", "stsc", "stz2", "sbgp", "sgpd"), 1))
        }
        val fragments = if (random.nextInt(3) != 0) ByteArray(0) else cat(some(listOf("sidx", "emsg", "pssh", "mfra", "uuid"), 2),
            box("moof", some(listOf("mfhd", "pssh"), 1), box("traf", box("tfhd", u32(0x20000), u32(1)), some(listOf("trun", "tfdt", "saiz", "saio", "senc", "uuid", "sbgp", "sgpd"), 4))))
        val more = if (fragments.isEmpty()) ByteArray(0) else box("mvex", box("trex", u32(0), u32(1), u32(1), u32(20), u32(4), u32(0)), some(listOf("trex", "mehd"), 1))
        return cat(MediaTestFiles.movie(track(1), if (random.nextBoolean()) track(2) else ByteArray(0), some(listOf("udta", "meta", "udta"), 2), more), fragments, if (fragments.isEmpty()) fragments else mdat)
    }

    /** One change to a copy, more often than not at something that looks like the head of a box. */
    private fun mutated(from: ByteArray, seeds: List<ByteArray>, random: Random): ByteArray {
        val bytes = from.copyOf(maxOf(from.size, 32))
        val heads = (4 until bytes.size - 4).filter { at -> (at until at + 4).all { bytes[it] in 0x20..0x7A } }
        val at = if (heads.isNotEmpty() && random.nextInt(4) != 0) heads[random.nextInt(heads.size)] - 4 else random.nextInt(bytes.size - 8)
        fun write(what: ByteArray, to: Int) = bytes.also { what.copyInto(it, to, 0, minOf(what.size, it.size - to)) }
        fun number() = if (random.nextInt(4) == 0) random.nextInt(70_000).toLong() else numbers[random.nextInt(numbers.size)]
        return when (random.nextInt(11)) {
            0 -> write(byteArrayOf(random.nextInt().toByte()), random.nextInt(bytes.size))
            // the version of a box, or its flags
            10 -> write(byteArrayOf(random.nextInt(4).toByte()), minOf(bytes.size - 1, at + 8 + random.nextInt(4)))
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
        const val LONGEST_MS = 1_500L
        /** What a [DefaultExtractorInput] allocates for itself. */
        const val OPENING = 68L * 1024
        const val MOST_READS = 5_000
    }
}
