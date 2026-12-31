package app.aroundtheblock.wallet.core.media

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** The containers the wallet opens. WebM is not one: its index can send a parser to any byte, so no walk from the front covers it. */
enum class MediaContainer { MP4, MP3, WAV, OGG, FLAC }

/** What [MediaFileCheck.read] found in a file. */
data class MediaFile(
    val container: MediaContainer,
    /** Where the player starts to read. Over 0 only for an MP3 with tags in front, which no parser may see. */
    val start: Long = 0,
    /** An MP4 with an encrypted track. The parser does not always say so. */
    val isProtected: Boolean = false,
)

/**
 * What a downloaded file is, read from its own bytes before a player exists: never from the metadata's type,
 * the server's or a name. A file that is none of [MediaContainer] is not opened.
 *
 * It also checks the sizes and counts the file declares. A container parser makes its buffers and tables from
 * those, so a small file can ask for gigabytes. The checks follow what Media3 1.11.1's extractors allocate from
 * (read from the published sources), and `MediaParserOracleTest` runs those extractors over what passes here.
 * They read headers, not media. Where the parser and this walk could read one box in two ways, the file is refused.
 */
object MediaFileCheck {

    private const val MIB = 1024L * 1024

    /** The most an ID3 tag, and any box a parser may read whole, can be. */
    const val MAX_HEADER_BYTES = 4 * MIB
    const val MAX_MOOF_BYTES = 1 * MIB
    const val MAX_TOP_BOXES = 4_096
    /** Boxes inside one top-level box, and inside all of them. */
    const val MAX_INNER_BOXES = 4_096
    const val MAX_ALL_INNER_BOXES = 65_536
    const val MAX_DEPTH = 9
    const val MAX_TRACKS = 8
    /** Samples of all tracks, times the edits of the most edited one: a parser's tables take 32 to 56 bytes for each.
     *  30 minutes of 60 fps video with sound is about 200,000. */
    const val MAX_SAMPLES = 250_000L
    /** One sample, or one FLAC frame: a decoder's input buffer is made as large as the largest named. */
    const val MAX_SAMPLE_BYTES = 4 * MIB
    /** A decoder's setup in an MP4. A parser adds up lengths written in it, so its buffer can be 255 times as large. */
    const val MAX_SETUP_BYTES = 64 * 1024L
    /** Text comments in an Ogg or FLAC header. */
    const val MAX_COMMENTS = 4_096
    /** RIFF chunks before the sound, FLAC blocks, and packets of an Ogg header. */
    const val MAX_CHUNKS = 1_024
    const val MAX_WAV_FORMAT_BYTES = 4_096L
    /** How far behind an MP3's tags its first frame is looked for. */
    const val MAX_FRAME_SEARCH = 128 * 1024L

    /** The container of [file], or null when it is not one this wallet opens or its structure is refused. */
    fun containerOf(file: File): MediaContainer? = read(file)?.container

    /** What [file] is, or null as for [containerOf]. */
    fun read(file: File): MediaFile? = try {
        RandomAccessFile(file, "r").use { read(Bytes(it)) }
    } catch (_: Refused) {
        null
    }

    private fun read(b: Bytes): MediaFile? = when {
        b.text(4) == "ftyp" -> Mp4(b).let { it.check(); MediaFile(MediaContainer.MP4, isProtected = it.isProtected) }
        b.text(0) == "RIFF" && b.text(8) == "WAVE" -> { checkWav(b); MediaFile(MediaContainer.WAV) }
        b.text(0) == "OggS" -> { checkOgg(b); MediaFile(MediaContainer.OGG) }
        b.text(0) == "fLaC" -> { checkFlac(b); MediaFile(MediaContainer.FLAC) }
        b.text(0).startsWith("ID3") -> MediaFile(MediaContainer.MP3, start = behindTags(b))
        twoMpegFrames(b, 0) -> MediaFile(MediaContainer.MP3)
        else -> null
    }

    /** Refuses the file. No stack trace: a stranger's file can cause it at will. */
    private class Refused : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    private fun need(ok: Boolean) { if (!ok) throw Refused() }

    /** Big-endian reads at a place in the file. One outside it refuses the file. */
    private class Bytes(private val file: RandomAccessFile) {
        val size: Long = file.length()
        private val buffer = ByteArray(4_096)
        private var from = 0L
        private var held = 0

        /** The place in [buffer] of the [count] bytes at [at]. */
        private fun load(at: Long, count: Int): Int {
            need(at >= 0 && at <= size - count)
            if (at < from || at + count > from + held) {
                held = 0
                file.seek(at)
                val wanted = minOf(buffer.size.toLong(), size - at).toInt()
                file.readFully(buffer, 0, wanted)
                from = at
                held = wanted
            }
            return (at - from).toInt()
        }

        fun bytes(at: Long, count: Int): ByteArray {
            need(at >= 0 && at <= size - count)
            file.seek(at)
            return ByteArray(count).also(file::readFully)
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
     * Where the first frame behind the ID3 tags is. The player starts there: a table inside a tag (MLLT) can
     * name one entry for every two bits, and the ID3 reader makes eight bytes of each.
     */
    private fun behindTags(b: Bytes): Long {
        var at = 0L
        while (b.size - at >= 10 && b.text(at).startsWith("ID3")) at += tagLength(b, at)
        need(at <= MAX_HEADER_BYTES)
        val last = minOf(at + MAX_FRAME_SEARCH, b.size - 8)
        while (at <= last) {
            if (twoMpegFrames(b, at)) return at
            at++
        }
        throw Refused()
    }

    private fun tagLength(b: Bytes, tag: Long): Long {
        need(b.u8(tag + 3) != 0xFF && b.u8(tag + 4) != 0xFF)
        var length = 0L
        for (at in tag + 6..tag + 9) {
            val seven = b.u8(at)
            need(seven < 0x80)
            length = (length shl 7) or seven.toLong()
        }
        val whole = 10 + length + if (b.u8(tag + 5) and 0x10 != 0) 10 else 0
        need(whole <= b.size - tag && whole <= MAX_HEADER_BYTES)
        return whole
    }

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
        throw Refused()
    }

    // ── FLAC and Ogg ─────────────────────────────────────────────────────────

    /** The blocks before the first frame. The parser skips the kinds it does not know and reads the others whole. */
    private fun checkFlac(b: Bytes) {
        var at = 4L
        var whole = 0L
        for (index in 0 until MAX_CHUNKS) {
            val header = b.u32(at)
            val type = (header shr 24 and 0x7F).toInt()
            val length = header and 0xFFFFFF
            // The parser takes the first block's length for granted.
            need((type == 0) == (index == 0) && (type != 0 || length == 34L))
            need(at + 4 + length <= b.size)
            if (type == 0) need(b.u32(at + 11) ushr 8 <= MAX_SAMPLE_BYTES)
            if (type == 3 || type == 4 || type == 6) {
                whole += length
                need(whole <= MAX_HEADER_BYTES)
            }
            if (type == 4) checkComments(b.bytes(at + 4, length.toInt()), 0)
            if (type == 6) checkPicture(ByteBuffer.wrap(b.bytes(at + 4, length.toInt())))
            if (header ushr 31 == 1L) return
            at += 4 + length
        }
        throw Refused()
    }

    /** The header packets, put together the way the parser does it. Vorbis and Opus only. */
    private fun checkOgg(b: Bytes) {
        val packets = OggPackets(b)
        val first = packets.next()
        val vorbis = first.startsWith("\u0001vorbis")
        need(vorbis || first.startsWith("OpusHead"))
        repeat(MAX_CHUNKS) { index ->
            val packet = packets.next()
            if (vorbis) {
                // Comments, then the setup, then sound.
                if (index == 1) return
                need(packet.startsWith("\u0003vorbis"))
                checkComments(packet, 7)
            } else when {
                packet.startsWith("OpusHead") -> Unit
                packet.startsWith("OpusTags") -> checkComments(packet, 8)
                else -> return
            }
        }
        throw Refused()
    }

    private fun ByteArray.startsWith(text: String) = size >= text.length && text.indices.all { this[it].toInt() == text[it].code }

    private class OggPackets(private val b: Bytes) {
        private var at = 0L
        /** The lengths of the page's segments, and the first one not yet read. */
        private var laces = IntArray(0)
        private var segment = 0
        private var pages = 0
        private var total = 0L

        fun next(): ByteArray {
            val parts = ArrayList<ByteArray>()
            while (true) {
                if (segment == laces.size) openPage(inPacket = parts.isNotEmpty())
                var size = 0
                var ends = false
                while (segment < laces.size && !ends) {
                    size += laces[segment]
                    ends = laces[segment++] != 255
                }
                if (size > 0) {
                    total += size
                    need(total <= MAX_HEADER_BYTES)
                    parts += b.bytes(at, size)
                    at += size
                    if (ends) return ByteArray(parts.sumOf { it.size }).also { whole ->
                        parts.fold(0) { to, part -> part.copyInto(whole, to); to + part.size }
                    }
                }
            }
        }

        private fun openPage(inPacket: Boolean) {
            need(++pages <= MAX_CHUNKS)
            need(b.text(at) == "OggS" && b.u8(at + 4) == 0)
            // The parser drops the rest of a packet it has not seen the start of.
            need(inPacket || b.u8(at + 5) and 1 == 0)
            laces = IntArray(b.u8(at + 26)) { b.u8(at + 27 + it) }
            segment = 0
            at += 27 + laces.size
        }
    }

    /** A list of comments, as Vorbis writes it: the parser makes a table of the count it names. */
    private fun checkComments(b: ByteArray, from: Int) {
        val text = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        text.position(from)
        fun length(): Int {
            need(text.remaining() >= 4)
            return text.getInt().also { need(it in 0..text.remaining()) }
        }
        val vendor = length()
        text.position(text.position() + vendor)
        need(text.remaining() >= 4)
        val count = text.getInt()
        need(count in 0..MAX_COMMENTS)
        repeat(count) {
            val length = length()
            val start = text.position()
            text.position(start + length)
            if (length >= PICTURE_KEY.length && String(b, start, PICTURE_KEY.length, Charsets.ISO_8859_1) == PICTURE_KEY) {
                val base64 = b.copyOfRange(start + PICTURE_KEY.length, start + length)
                checkPicture(try { ByteBuffer.wrap(Base64.getDecoder().decode(base64)) } catch (_: IllegalArgumentException) { throw Refused() })
            }
        }
    }

    private const val PICTURE_KEY = "METADATA_BLOCK_PICTURE="

    /** A cover picture. The parser reads it whether or not it is shown, and makes a buffer of the size it names. */
    private fun checkPicture(picture: ByteBuffer) {
        fun skip(count: Int) { need(count in 0..picture.remaining()); picture.position(picture.position() + count) }
        fun length(): Int { need(picture.remaining() >= 4); return picture.getInt() }
        skip(4)
        skip(length())
        skip(length())
        skip(16)
        skip(length())
    }

    // ── MP4 ──────────────────────────────────────────────────────────────────

    /** Brands of HEIC and AVIF pictures, which are MP4 files too. */
    private val PICTURE_BRANDS = setOf("heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1", "avif", "avis")

    /** Boxes a parser goes into, wherever they stand: also ones at the top level that belong inside another. */
    private val CONTAINERS = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "edts", "tref", "axte", "mvex", "moof", "traf",
        "sinf", "schi", "sv3d", "vexu", "wave",
    )

    /** Top-level boxes a parser steps over, or reads as media: the only ones that may be large. */
    private val SKIPPED = setOf("mdat", "free", "skip", "wide", "idat")

    /** Boxes with an entry count at offset 4 of their body, and the bytes each entry takes at least. */
    private val TABLES = mapOf("stts" to 8, "ctts" to 8, "stsc" to 12, "stco" to 4, "co64" to 8, "stss" to 4, "keys" to 8)

    private val VIDEO_ENTRIES = setOf(
        "avc1", "avc3", "encv", "m1v ", "mp4v", "hvc1", "hev1", "vvc1", "vvi1", "s263", "H263", "h263", "vp08", "vp09",
        "av01", "dvav", "dva1", "dvhe", "dvh1", "apv1", "dav1",
    )
    private val AUDIO_ENTRIES = setOf(
        "mp4a", "enca", "ac-3", "ec-3", "ac-4", "mlpa", "dtsc", "dtse", "dtsh", "dtsl", "dtsx", "samr", "sawb",
        ".mp2", ".mp3", "mha1", "mhm1", "alac", "Opus", "fLaC",
    )

    /** Uncompressed sound in MP4, and IAMF: not played from an MP4, and their tables are sized by fields no box bounds. */
    private val REFUSED_ENTRIES = setOf("lpcm", "sowt", "twos", "ipcm", "fpcm", "alaw", "ulaw", "iamf")

    /** The `esds` object types (MPEG audio, DTS) after which the parser reads no further. */
    private val NO_SETUP_TYPES = setOf(0x69, 0x6B, 0xA9, 0xAA, 0xAB, 0xAC)

    private class Box(val type: String, val body: Long, val end: Long)

    private class Mp4(private val b: Bytes) {
        private val quickTime = b.text(8) == "qt  "
        private var inner = 0
        private var allInner = 0
        private var tracks = 0
        private var samples = 0L
        private var edits = 1L
        var isProtected = false
            private set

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
                inside(box, depth = 1)
                at = box.end
            }
            need(movies == 1)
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
            when (box.type) {
                // A full box, or QuickTime's plain one, told apart as the parser does.
                "meta" -> if (box.end != box.body) {
                    need(box.end - box.body >= 8)
                    children(if (b.text(box.body + 4) == "hdlr") box.body else box.body + 4, box.end, depth)
                }
                // The parser stops at a rest too short for a box.
                "udta" -> children(box.body, box.end, depth, tail = { true })
                // Its items are named by number or tag; the values in them are boxes too.
                "ilst" -> children(box.body, box.end, depth) { item: Box -> children(item.body, item.end, depth + 1) }
                "stsd" -> {
                    table(box, 8)
                    children(box.body + 8, box.end, depth) { entry: Box -> sampleEntry(entry, depth + 1) }
                }
                "elst" -> {
                    table(box, if (b.u8(box.body) == 1) 20 else 12)
                    edits = maxOf(edits, b.u32(box.body + 4))
                    countSamples(0)
                }
                "stsz" -> {
                    val count = b.u32(box.body + 8)
                    val each = b.u32(box.body + 4)
                    need(each <= MAX_SAMPLE_BYTES)
                    countSamples(count)
                    if (each == 0L) {
                        fits(count, 4, box.body + 12, box)
                        for (i in 0 until count) need(b.u32(box.body + 12 + 4 * i) <= MAX_SAMPLE_BYTES)
                    }
                }
                "stz2" -> countSamples(b.u32(box.body + 8))
                "trun" -> countSamples(b.u32(box.body + 4))
                "pssh" -> if (b.u8(box.body) == 1) fits(b.u32(box.body + 20), 16, box.body + 24, box)
                "esds" -> decoderSetup(box)
                "frma" -> need(b.text(box.body) !in REFUSED_ENTRIES)
                in TABLES -> table(box, TABLES.getValue(box.type))
                in CONTAINERS -> {
                    if (box.type == "sinf") isProtected = true
                    if (box.type == "trak") need(++tracks <= MAX_TRACKS)
                    children(box.body, box.end, depth)
                }
            }
        }

        private fun table(box: Box, entry: Int) = fits(b.u32(box.body + 4), entry, box.body + 8, box)

        /** [count] entries of [each] bytes from [from] lie inside [box]. */
        private fun fits(count: Long, each: Int, from: Long, box: Box) = need(from <= box.end && count <= (box.end - from) / each)

        private fun countSamples(more: Long) {
            samples += more
            need(samples <= MAX_SAMPLES / edits)
        }

        /** The boxes after a sample entry's fixed fields, whose length QuickTime sound has three of. */
        private fun sampleEntry(entry: Box, depth: Int) {
            need(entry.type !in REFUSED_ENTRIES)
            if (entry.type == "encv" || entry.type == "enca") isProtected = true
            val fixed = when (entry.type) {
                in VIDEO_ENTRIES -> 78
                in AUDIO_ENTRIES -> if (!quickTime) 28 else when (b.u16(entry.body + 8)) { 0 -> 28; 1 -> 44; else -> 64 }
                else -> return
            }
            need(entry.end - entry.body >= fixed)
            // QuickTime may end the list with a size of zero.
            children(entry.body + fixed, entry.end, depth, tail = { at -> at + 4 == entry.end && b.u32(at) == 0L })
        }

        /** An `esds` body as the parser steps through it: the decoder's setup bytes it copies must lie inside the box. */
        private fun decoderSetup(box: Box) {
            var at = box.body + 5 // version, flags, descriptor tag
            fun length(): Long {
                var value = 0L
                repeat(4) {
                    val byte = b.u8(at++)
                    value = (value shl 7) or (byte and 0x7F).toLong()
                    if (byte and 0x80 == 0) return value
                }
                throw Refused()
            }
            length()
            val flags = b.u8(at + 2)
            at += 3
            if (flags and 0x80 != 0) at += 2
            if (flags and 0x40 != 0) at += 1 + b.u8(at)
            if (flags and 0x20 != 0) at += 2
            at += 1
            length()
            if (b.u8(at) in NO_SETUP_TYPES) return
            at += 14 // object type, stream type, buffer size, two bit rates, descriptor tag
            val setup = length()
            need(setup <= MAX_SETUP_BYTES && at + setup <= box.end)
        }
    }
}
