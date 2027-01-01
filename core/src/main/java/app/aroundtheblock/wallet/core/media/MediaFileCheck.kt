package app.aroundtheblock.wallet.core.media

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** The containers the wallet opens. The design's section 12 says why WebM, Ogg and FLAC are not among them. */
enum class MediaContainer { MP4, MP3, WAV }

/** What [MediaFileCheck.read] says of a file. */
sealed interface FileCheck

enum class FileRefusal : FileCheck {
    /** Not one of [MediaContainer], or one whose structure is refused. */
    NOT_MEDIA,

    /** An MP4 with sound or pictures in a format this wallet does not play, as HEVC, which phones record. */
    FORMAT_NOT_PLAYED,

    /** An encrypted MP4. The parser does not always say so. */
    PROTECTED,

    /** Says that it is longer than [MediaFileCheck.MAX_PLAY_SECONDS]. */
    TOO_LONG,
}

/** A file the player may be given. */
data class MediaFile(
    val container: MediaContainer,
    /** Where the player starts to read. Over 0 only for an MP3 with tags in front, which no parser may see. */
    val start: Long = 0,
) : FileCheck

/**
 * What a downloaded file is, read from its own bytes before a player exists: never from the metadata's type,
 * the server's or a name. A file that is none of [MediaContainer] is not opened.
 *
 * It also checks the sizes and counts the file declares. A container parser makes its buffers and tables from
 * those, so a small file can ask for gigabytes. The checks follow what Media3 1.11.1's extractors allocate from
 * (read from the published sources), and `MediaParserOracleTest` runs those extractors over what passes here.
 * Section 13 of the design lists every box those parsers know, and what bounds each here; `MediaParserBoxesTest`
 * holds that list to the parsers' own. They read headers, not media. Where the parser and this walk could read one box in two ways, the file is refused.
 */
object MediaFileCheck {

    private const val MIB = 1024L * 1024

    /** Longer files are not played. */
    const val MAX_PLAY_SECONDS = 30 * 60

    /** The most any box a parser may read whole can be. */
    const val MAX_HEADER_BYTES = 4 * MIB
    const val MAX_MOOF_BYTES = 1 * MIB
    const val MAX_TOP_BOXES = 4_096
    /** Boxes inside one top-level box, and inside all of them. */
    const val MAX_INNER_BOXES = 4_096
    const val MAX_ALL_INNER_BOXES = 65_536
    const val MAX_DEPTH = 8
    const val MAX_TRACKS = 8
    /** One sample of any container: the player's own limit too. A decoder's input buffer is as large as the largest named. */
    const val MAX_SAMPLE_BYTES = 4 * MIB
    /**
     * A parser's tables: 24 bytes for each sample of a track, 32 more for each time an edit shows it, and as many
     * for each sample named as one to start from. 30 minutes
     * of 60 fps video with 48 kHz AAC and three edits in each take 22 MiB.
     */
    const val MAX_TABLE_BYTES = 24 * MIB
    /** Sample entries of one track. The parser reads the setup in each. */
    const val MAX_ENTRIES = 16L
    /** The entries of a track that has a `mett`: the parser reads two texts in each, to the end of them all. */
    const val MAX_METT_BYTES = 64 * 1024L
    /** Tags, and keys of tags. The parser copies its list for each one it adds. */
    const val MAX_TAGS = 512
    /** The parser copies its whole index of a fragmented file for each `sidx`: their number, times the entries of all. */
    const val MAX_INDEX_WORK = 1_000_000L
    /** Samples in fragments, whose table is thrown away with each. The same 30 minutes have 192,000. */
    const val MAX_FRAGMENT_SAMPLES = 250_000L
    /** The parser reads a chapter's title from the file before anything else, one by one. */
    const val MAX_CHAPTERS = 4_096L
    /** Chapters in the other form, a list. It has one byte for their number in the tools that write it. */
    const val MAX_LISTED_CHAPTERS = 255L
    /** A decoder's setup in an MP4. A parser adds up lengths written in it, so its buffer can be 255 times as large. */
    const val MAX_SETUP_BYTES = 32 * 1024L
    /** RIFF chunks before the sound. */
    const val MAX_CHUNKS = 1_024
    const val MAX_WAV_FORMAT_BYTES = 4_096L
    /** Tags in front of an MP3. Most have one. */
    const val MAX_TAGS_IN_FRONT = 16
    /** How far behind an MP3's tags its first frame is looked for, and how far in a file with none: one cut from a stream begins inside a frame. */
    const val MAX_SEARCH_BEHIND_TAGS = 128 * 1024L
    const val MAX_SEARCH = 4 * 1024L

    /** What [file] is, and why not when it is refused. Throws an [IOException] soon after [stopped] says so. */
    fun read(file: File, stopped: () -> Boolean = { false }): FileCheck = try {
        RandomAccessFile(file, "r").use { read(Bytes(it, stopped)) }
    } catch (e: Refused) {
        e.why
    } catch (_: OutOfMemoryError) {
        // The limits below keep the check far from this. The memory may be short for another reason, and the file goes, not the app.
        FileRefusal.NOT_MEDIA
    }

    private fun read(b: Bytes): MediaFile = when {
        b.text(4) == "ftyp" -> { Mp4(b).check(); MediaFile(MediaContainer.MP4) }
        b.text(0) == "RIFF" && b.text(8) == "WAVE" -> { checkWav(b); MediaFile(MediaContainer.WAV) }
        b.text(0).startsWith("ID3") -> MediaFile(MediaContainer.MP3, firstFrame(b, behindTags(b), MAX_SEARCH_BEHIND_TAGS))
        else -> MediaFile(MediaContainer.MP3, firstFrame(b, 0, MAX_SEARCH))
    }

    /** No stack trace: a stranger's file can cause it at will. */
    private class Refused(val why: FileRefusal) : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    private fun need(ok: Boolean, why: FileRefusal = FileRefusal.NOT_MEDIA) { if (!ok) throw Refused(why) }

    /** Big-endian reads at a place in the file. One outside it refuses the file. */
    private class Bytes(private val file: RandomAccessFile, private val stopped: () -> Boolean) {
        val size: Long = file.length()
        private val buffer = ByteArray(4_096)
        private var from = 0L
        private var held = 0

        /** The place in [buffer] of the [count] bytes at [at]. */
        private fun load(at: Long, count: Int): Int {
            need(at >= 0 && at <= size - count)
            if (at < from || at + count > from + held) {
                if (stopped()) throw IOException("stopped")
                held = 0
                file.seek(at)
                val wanted = minOf(buffer.size.toLong(), size - at).toInt()
                file.readFully(buffer, 0, wanted)
                from = at
                held = wanted
            }
            return (at - from).toInt()
        }

        fun u8(at: Long): Int = number(at, 1).toInt()
        fun u16(at: Long): Int = number(at, 2).toInt()
        fun u32(at: Long): Long = number(at, 4)
        /** Negative for a value over the largest Long. */
        fun u64(at: Long): Long = number(at, 8)
        fun text(at: Long): String = String(buffer, load(at, 4), 4, Charsets.ISO_8859_1)
        /** Little-endian. */
        fun le16(at: Long): Int = Integer.reverseBytes(u16(at)) ushr 16
        fun le32(at: Long): Long = Integer.reverseBytes(u32(at).toInt()).toLong() and 0xFFFFFFFFL

        private fun number(at: Long, count: Int): Long {
            val place = load(at, count)
            var value = 0L
            for (i in place until place + count) value = (value shl 8) or (buffer[i].toLong() and 0xFF)
            return value
        }
    }

    // ── MP3 ──────────────────────────────────────────────────────────────────

    /**
     * The end of the ID3 tags at the front. The player starts behind them, and so no tag's size matters: a table
     * inside one (MLLT) can name an entry for every two bits, and the parser makes eight bytes of each.
     */
    private fun behindTags(b: Bytes): Long {
        var at = 0L
        var tags = 0
        while (b.size - at >= 10 && b.text(at).startsWith("ID3")) {
            need(++tags <= MAX_TAGS_IN_FRONT)
            need(b.u8(at + 3) != 0xFF && b.u8(at + 4) != 0xFF)
            var length = 0L
            for (place in at + 6..at + 9) {
                val seven = b.u8(place)
                need(seven < 0x80)
                length = (length shl 7) or seven.toLong()
            }
            at += 10 + length + if (b.u8(at + 5) and 0x10 != 0) 10 else 0
        }
        return at
    }

    private fun firstFrame(b: Bytes, from: Long, within: Long): Long =
        (from..minOf(from + within, b.size - 8)).firstOrNull { twoMpegFrames(b, it) } ?: throw Refused(FileRefusal.NOT_MEDIA)

    /** Two whole MPEG audio frame headers, one at [at] and the second where that says its frame ends. */
    private fun twoMpegFrames(b: Bytes, at: Long): Boolean {
        val first = b.u32(at)
        val length = frameLength(first) ?: return false
        if (at + length + 4 > b.size) return false
        val second = b.u32(at + length)
        // The same version, layer and sample rate; bit rate and padding may change from frame to frame.
        return frameLength(second) != null && ((first xor second) and 0xFFFE0C00L) == 0L
    }

    /** The length of the frame [header] opens, or null when it is not a valid frame header. */
    private fun frameLength(header: Long): Long? {
        if (header ushr 21 != 0x7FFL) return null
        val version = (header shr 19 and 3).toInt() // 0: 2.5, 2: 2, 3: 1
        val layer = 4 - (header shr 17 and 3).toInt() // 4: reserved
        val rateIndex = (header shr 12 and 15).toInt()
        val sampleIndex = (header shr 10 and 3).toInt()
        if (version == 1 || layer == 4 || rateIndex == 0 || rateIndex == 15 || sampleIndex == 3) return null
        val sampleRate = intArrayOf(44_100, 48_000, 32_000)[sampleIndex] shr when (version) { 3 -> 0; 2 -> 1; else -> 2 }
        val rates = when {
            version == 3 && layer == 1 -> V1_L1
            version == 3 && layer == 2 -> V1_L2
            version == 3 -> V1_L3
            layer == 1 -> V2_L1
            else -> V2_L23
        }
        val bitRate = rates[rateIndex - 1] * 1_000L
        val padding = header shr 9 and 1
        return when {
            layer == 1 -> (12 * bitRate / sampleRate + padding) * 4
            layer == 3 && version != 3 -> 72 * bitRate / sampleRate + padding
            else -> 144 * bitRate / sampleRate + padding
        }
    }

    private val V1_L1 = intArrayOf(32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448)
    private val V1_L2 = intArrayOf(32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
    private val V1_L3 = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    private val V2_L1 = intArrayOf(32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256)
    private val V2_L23 = intArrayOf(8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)

    // ── WAV ──────────────────────────────────────────────────────────────────

    /** The parser copies the whole format chunk, whatever length it names, and skips the others. */
    private fun checkWav(b: Bytes) {
        val format = chunk(b, 12, "fmt ")
        val length = b.le32(format + 4)
        need(length in 16..MAX_WAV_FORMAT_BYTES && format + 8 + length <= b.size)
        var kind = b.le16(format + 8)
        if (kind == 0xFFFE) {
            need(length == 40L)
            kind = b.le16(format + 32)
        }
        // Whole numbers or floating point. A compressed kind has tables of its own, and none is played.
        need(kind == 1 || kind == 3)
        // A tenth of a second of sound is one sample to the parser: 8 channels of 192 kHz, at most 32 bits each.
        need(b.le16(format + 10) in 1..8 && b.le32(format + 12) in 1..192_000 && b.le16(format + 22) in 1..32)
        chunk(b, format + 8 + length, "data")
    }

    /** Where the first [type] chunk at or behind [from] stands. */
    private fun chunk(b: Bytes, from: Long, type: String): Long {
        var at = from
        repeat(MAX_CHUNKS) {
            val name = b.text(at)
            if (name == type) return at
            // Sizes for a file over 4 GiB.
            need(name != "ds64")
            val length = b.le32(at + 4)
            at += 8 + length + length % 2
        }
        throw Refused(FileRefusal.NOT_MEDIA)
    }

    // ── MP4 ──────────────────────────────────────────────────────────────────

    /** Brands of HEIC and AVIF pictures, which are MP4 files too. */
    private val PICTURE_BRANDS = setOf("heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1", "avif", "avis")

    /** Boxes a parser goes into, wherever they stand: also ones at the top level that belong inside another. */
    private val CONTAINERS = setOf(
        "moov", "mdia", "minf", "stbl", "edts", "tref", "axte", "mvex", "moof", "traf", "sv3d", "wave",
    )

    /** Top-level boxes a parser steps over, or reads as media: the only ones that may be large. */
    private val SKIPPED = setOf("mdat", "free", "skip", "wide", "idat")

    /** Boxes whose version says how wide their fields are. The parser takes any but 0, or any but 1, for one of the two: no other is written. */
    private val VERSIONED = setOf("mvhd", "tkhd", "mdhd", "elst", "mehd", "tfdt", "sidx")

    /** What only an encrypted file has. */
    private val PROTECTION = setOf("sinf", "schm", "schi", "tenc", "pssh", "saiz", "saio", "senc")

    /** What the parser reads in `udta`, beside chapters. It adds each to its list by copying it: one of a kind. */
    private val ONCE_IN_UDTA = setOf("meta", "smta", "chpl", "\u00a9xyz")

    /** Boxes with an entry count at offset 4 of their body, and the bytes each entry takes at least. */
    private val TABLES = mapOf("stts" to 8, "ctts" to 8, "stsc" to 12, "stco" to 4, "co64" to 8)

    /** The sample entries that are played: H.264, VP8 and VP9; AAC, MP3, Opus and Vorbis. */
    private val VIDEO_ENTRIES = setOf("avc1", "avc3", "vp08", "vp09")
    private val AUDIO_ENTRIES = setOf("mp4a", ".mp3", "Opus")
    private val PROTECTED_ENTRIES = setOf("encv", "enca")

    /** Entries of tracks beside the sound and the picture, which are not played and stop nothing: chapters with their pictures, subtitles, timecode, what cameras note, and spatial sound (`apac`) beside the ordinary. */
    private val SIDE_ENTRIES = setOf(
        "text", "tx3g", "wvtt", "stpp", "c608", "mp4s", "jpeg", "png ", "tmcd", "mebx", "mett", "camm", "gpmd", "fdsc", "djmd", "dbgi", "rtp ", "apac",
    )

    /**
     * Setups of formats that are not played. The parser reads one in any entry of its kind, and some make it work for
     * minutes or allocate gigabytes for a few hundred bytes.
     */
    private val OTHER_SETUPS = setOf(
        "hvcC", "lhvC", "vvcC", "dvcC", "dvvC", "dvwC", "vexu", "av1C", "apvC", "d263",
        "mhaC", "mhaP", "dac3", "dec3", "dac4", "dmlp", "ddts", "udts", "dfLa", "alac", "iacb", "pcmC",
    )

    /** The `esds` object types that are played. After MPEG audio the parser reads no setup. */
    private val AAC_OPUS_VORBIS = setOf(0x40, 0x66, 0x67, 0x68, 0xAD, 0xDD)
    private val MPEG_AUDIO = setOf(0x69, 0x6B)

    private class Box(val type: String, val body: Long, val end: Long)

    /** What one `trak` declares. Tables that should be there once are added up: the parser takes one of them. */
    private class Track {
        var id: Long? = null
        var chapterTracks: List<Long>? = null
        var samples = 0L
        var bytes = 0L
        /** Edits that show something. An empty one only delays. */
        var edits = 0L
        /** Samples named as ones to start from. */
        var starts = 0L
        val entries = HashSet<String>()
        val shown get() = samples * maxOf(1, edits)
        val tableBytes get() = 24 * samples + 32 * shown + if (starts == 0L) 0 else 32 * starts * (1 + maxOf(1, edits))
        val isSound get() = entries.any(AUDIO_ENTRIES::contains)
        val isPlayed get() = isSound || entries.any(VIDEO_ENTRIES::contains)
    }

    private class Mp4(private val b: Bytes) {
        private val quickTime = b.text(8) == "qt  "
        private var inner = 0
        private var allInner = 0
        private val tracks = ArrayList<Track>()
        private var track: Track? = null
        private var inMovie = false
        private var fragmentSamples = 0L
        private var indexes = 0L
        private var indexEntries = 0L

        fun check() {
            need(b.u32(0) in 16..4_096 && b.text(8) !in PICTURE_BRANDS)
            // The parser reads a file as QuickTime for any one of its brands. Files that are say so first.
            if (!quickTime) for (at in 16 until b.u32(0) - 3 step 4) need(b.text(at) != "qt  ")
            var at = 0L
            var top = 0
            var movies = 0
            // Fewer than eight bytes at the end of the file hold no box; the parser ends there.
            while (b.size - at >= 8) {
                need(++top <= MAX_TOP_BOXES)
                val box = box(at, b.size, topLevel = true)
                if (box.type == "moov") movies++
                // The parser for fragments knows no QuickTime, and reads its sound entries another way.
                if (box.type == "moof") need(!quickTime && box.end - at <= MAX_MOOF_BYTES)
                if (box.type !in SKIPPED) need(box.end - at <= MAX_HEADER_BYTES)
                inner = 0
                inMovie = box.type == "moov"
                inside(box, depth = 1)
                at = box.end
            }
            need(movies == 1)
            need(tracks.sumOf { it.tableBytes } <= MAX_TABLE_BYTES)
            val named = tracks.flatMapTo(HashSet()) { it.chapterTracks.orEmpty() }
            val chapters = tracks.filter { it.id in named }
            need(chapters.none { it.isPlayed }, FileRefusal.FORMAT_NOT_PLAYED)
            need(chapters.sumOf { it.shown } <= MAX_CHAPTERS && chapters.all { it.edits <= 1 })
            // Alone it would be a file of silence.
            need(tracks.none { "apac" in it.entries } || tracks.any { it.isSound }, FileRefusal.FORMAT_NOT_PLAYED)
        }

        /**
         * The box at [at], which must end by [limit]. A 64-bit size is the media's to use: the parser reads some
         * nested boxes without knowing of it. So is a second `ftyp`, wherever it stands, refused: it would change
         * how the boxes behind it are read.
         */
        private fun box(at: Long, limit: Long, topLevel: Boolean = false): Box {
            val declared = b.u32(at)
            val header = if (declared == 1L) 16 else 8
            val size = when (declared) {
                // "To the end of the file": only the last top-level box can mean that.
                0L -> { need(topLevel); limit - at }
                1L -> b.u64(at + 8)
                else -> declared
            }
            need(size >= header && size <= limit - at)
            val type = b.text(at + 4)
            need((declared != 1L || (topLevel && type == "mdat")) && (type != "ftyp" || at == 0L))
            return Box(type, at + header, at + size)
        }

        /**
         * The boxes from [from] to [end], which they fill: the parser would read the header of a further one out of
         * the bytes behind [end]. [tail] says which rests it does not.
         */
        private fun children(from: Long, end: Long, depth: Int, tail: (Long) -> Boolean = { false }, visit: (Box) -> Unit = { inside(it, depth + 1) }) {
            need(depth <= MAX_DEPTH)
            var at = from
            while (end - at >= 8) {
                need(++inner <= MAX_INNER_BOXES && ++allInner <= MAX_ALL_INNER_BOXES)
                val child = box(at, end)
                visit(child)
                at = child.end
            }
            need(at == end || tail(at))
        }

        private fun inside(box: Box, depth: Int) {
            if (box.type in VERSIONED) need(b.u8(box.body) <= 1)
            when (box.type) {
                // A full box, or QuickTime's plain one, told apart as the parser does.
                "meta" -> if (box.end != box.body) {
                    need(box.end - box.body >= 8)
                    children(if (b.text(box.body + 4) == "hdlr") box.body else box.body + 4, box.end, depth)
                }
                // The parser stops at a rest too short for a box.
                "udta" -> {
                    val seen = HashSet<String>()
                    children(box.body, box.end, depth, tail = { true }) {
                        need(it.type !in ONCE_IN_UDTA || seen.add(it.type))
                        if (it.type == "chpl") listedChapters(it) else inside(it, depth + 1)
                    }
                }
                "smta" -> slowMotion(box)
                // Its items are named by number or tag; the values in them are boxes too.
                "ilst" -> {
                    var tags = 0
                    children(box.body, box.end, depth) { item: Box ->
                        need(++tags <= MAX_TAGS)
                        children(item.body, item.end, depth + 1)
                    }
                }
                "keys" -> {
                    need(b.u32(box.body + 4) <= MAX_TAGS)
                    table(box, 8)
                }
                "stsd" -> {
                    need(b.u32(box.body + 4) <= MAX_ENTRIES)
                    table(box, 8)
                    children(box.body + 8, box.end, depth) { entry: Box ->
                        need(entry.type != "mett" || box.end - box.body <= MAX_METT_BYTES)
                        sampleEntry(entry, depth + 1)
                    }
                }
                "elst" -> {
                    val wide = b.u8(box.body) == 1
                    table(box, if (wide) 20 else 12)
                    for (i in 0 until b.u32(box.body + 4)) {
                        val empty = if (wide) b.u64(box.body + 16 + 20 * i) == -1L else b.u32(box.body + 12 + 12 * i) == 0xFFFFFFFFL
                        if (!empty) track?.let { it.edits++ }
                    }
                }
                "mvhd" -> checkLength(box)
                "tkhd" -> track?.let {
                    need(it.id == null)
                    it.id = b.u32(box.body + if (b.u8(box.body) == 1) 20 else 12)
                }
                "chap" -> track?.let {
                    need(it.chapterTracks == null && box.end - box.body <= 4 * MAX_TRACKS)
                    it.chapterTracks = (box.body..box.end - 4 step 4).map(b::u32)
                }
                "stss" -> {
                    table(box, 4)
                    track?.let { it.starts += b.u32(box.body + 4) }
                }
                "sidx" -> {
                    val at = box.body + if (b.u8(box.body) == 1) 30 else 22
                    fits(b.u16(at).toLong(), 12, at + 2, box)
                    indexes++
                    indexEntries += b.u16(at)
                    need(indexes * indexEntries <= MAX_INDEX_WORK)
                }
                "avcC" -> parameterSets(box)
                "stsz" -> {
                    val count = b.u32(box.body + 8)
                    val each = b.u32(box.body + 4)
                    need(each <= MAX_SAMPLE_BYTES)
                    var bytes = each * count
                    if (each == 0L) {
                        fits(count, 4, box.body + 12, box)
                        for (i in 0 until count) bytes += b.u32(box.body + 12 + 4 * i).also { need(it <= MAX_SAMPLE_BYTES) }
                    }
                    countSamples(count, bytes)
                }
                // The short form of the same table. No common tool writes it.
                "stz2" -> need(false)
                "trun" -> {
                    fragmentSamples += b.u32(box.body + 4)
                    need(fragmentSamples <= MAX_FRAGMENT_SAMPLES)
                }
                "esds" -> decoderSetup(box)
                in PROTECTION -> need(false, FileRefusal.PROTECTED)
                in OTHER_SETUPS -> need(false, FileRefusal.FORMAT_NOT_PLAYED)
                in TABLES -> table(box, TABLES.getValue(box.type))
                "trak" -> {
                    // One inside another would be counted as both, and the parser reads none that is not the movie's own.
                    need(inMovie && depth == 2 && tracks.size < MAX_TRACKS)
                    track = Track().also(tracks::add)
                    children(box.body, box.end, depth)
                    track = null
                }
                in CONTAINERS -> children(box.body, box.end, depth)
            }
        }

        /** A list of chapters, as the parser steps through it. It would read on behind the box, up to the end of `udta`. */
        private fun listedChapters(box: Box) {
            val count = b.u32(box.body + 5)
            need(box.end - box.body >= 9 && count <= MAX_LISTED_CHAPTERS)
            var at = box.body + 9
            for (i in 0 until count) {
                need(at + 9 <= box.end)
                at += 9 + b.u8(at + 8)
            }
            need(at <= box.end)
        }

        /** H.264's: two lists of pieces, each with its length in front. The parser copies them, and does not look where the box ends. */
        private fun parameterSets(box: Box) {
            var at = box.body + 5
            for (mask in intArrayOf(0x1F, 0xFF)) {
                val count = b.u8(at++) and mask
                repeat(count) {
                    at += 2 + b.u16(at)
                    need(at <= box.end)
                }
            }
        }

        /** What a Samsung phone notes of a recording. The parser steps through it up to `saut`, and circles for ever on a size of zero. */
        private fun slowMotion(box: Box) {
            var at = box.body + 4
            while (at < box.end) {
                need(++inner <= MAX_INNER_BOXES && ++allInner <= MAX_ALL_INNER_BOXES)
                val inside = box(at, box.end)
                if (inside.type == "saut") return
                at = inside.end
            }
        }

        private fun table(box: Box, entry: Int) = fits(b.u32(box.body + 4), entry, box.body + 8, box)

        /** [count] entries of [each] bytes from [from] lie inside [box]. */
        private fun fits(count: Long, each: Int, from: Long, box: Box) = need(from <= box.end && count <= (box.end - from) / each)

        /** [more] samples of [bytes] together. Samples may lie over each other, but no ordinary track names more than the file holds. */
        private fun countSamples(more: Long, bytes: Long) {
            val of = track ?: return
            of.samples += more
            of.bytes += bytes
            need(of.bytes <= b.size)
        }

        /** The length the movie says it has. All ones is "not known". */
        private fun checkLength(box: Box) {
            val wide = b.u8(box.body) == 1
            val scale = b.u32(box.body + if (wide) 20 else 12)
            val length = if (wide) b.u64(box.body + 24) else b.u32(box.body + 16)
            val known = if (wide) length >= 0 else length != 0xFFFFFFFFL
            need(!known || scale == 0L || length / scale < MAX_PLAY_SECONDS || length == scale * MAX_PLAY_SECONDS, FileRefusal.TOO_LONG)
        }

        /** The boxes after a sample entry's fixed fields, whose length QuickTime sound has three of. */
        private fun sampleEntry(entry: Box, depth: Int) {
            need(entry.type !in PROTECTED_ENTRIES, FileRefusal.PROTECTED)
            track?.entries?.add(entry.type)
            if (entry.type in SIDE_ENTRIES) {
                // Subtitles as pictures. The parser reads their setup as it does that of sound.
                if (entry.type == "mp4s") children(entry.body + 8, entry.end, depth) { if (it.type == "esds") decoderSetup(it, ofSubtitles = true) }
                return
            }
            val fixed = when (entry.type) {
                in VIDEO_ENTRIES -> 78
                in AUDIO_ENTRIES -> if (!quickTime) 28 else when (b.u16(entry.body + 8)) { 0 -> 28; 1 -> 44; else -> 64 }
                else -> throw Refused(FileRefusal.FORMAT_NOT_PLAYED)
            }
            need(entry.end - entry.body >= fixed)
            // QuickTime may end the list with a size of zero.
            children(entry.body + fixed, entry.end, depth, tail = { at -> at + 4 == entry.end && b.u32(at) == 0L })
        }

        /** An `esds` body as the parser steps through it: the decoder's setup bytes it copies must lie inside the box. */
        private fun decoderSetup(box: Box, ofSubtitles: Boolean = false) {
            var at = box.body + 5 // version, flags, descriptor tag
            fun length(): Long {
                var value = 0L
                repeat(4) {
                    val byte = b.u8(at++)
                    value = (value shl 7) or (byte and 0x7F).toLong()
                    if (byte and 0x80 == 0) return value
                }
                throw Refused(FileRefusal.NOT_MEDIA)
            }
            length()
            val flags = b.u8(at + 2)
            at += 3
            if (flags and 0x80 != 0) at += 2
            if (flags and 0x40 != 0) at += 1 + b.u8(at)
            if (flags and 0x20 != 0) at += 2
            at += 1
            length()
            val format = b.u8(at)
            if (format in MPEG_AUDIO) return
            need(ofSubtitles || format in AAC_OPUS_VORBIS, FileRefusal.FORMAT_NOT_PLAYED)
            at += 14 // object type, stream type, buffer size, two bit rates, descriptor tag
            val setup = length()
            need(setup <= MAX_SETUP_BYTES && at + setup <= box.end)
        }
    }
}
