package app.aroundtheblock.wallet.core.media

import java.io.File
import java.io.RandomAccessFile

/** The containers the wallet opens. */
enum class MediaContainer { MP4, WEBM, MP3, WAV, OGG, FLAC }

/**
 * What a downloaded file is, read from its own bytes before a player exists: never from the metadata's type,
 * the server's or a name. A file that is none of [MediaContainer] is not opened.
 *
 * For MP4 and MP3 it also checks the sizes and counts the file declares. A container parser makes its buffers
 * and tables from those, so a small file can ask for gigabytes. The checks follow what Media3 1.11.1's two MP4
 * extractors and its ID3 reader allocate from (read from the published sources). They read box headers, not
 * media. The other containers are told by their first bytes only.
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
    /** Samples of all tracks, times the edits of the most edited one. 30 minutes of 60 fps video with sound is about 200,000. */
    const val MAX_SAMPLES = 1_000_000L

    /** The container of [file], or null when it is not one this wallet opens or its structure is refused. */
    fun containerOf(file: File): MediaContainer? = try {
        RandomAccessFile(file, "r").use { containerOf(Bytes(it)) }
    } catch (_: Refused) {
        null
    }

    private fun containerOf(b: Bytes): MediaContainer? = when {
        b.text(4) == "ftyp" -> MediaContainer.MP4.also { Mp4(b).check() }
        b.u32(0) == 0x1A45DFA3L -> MediaContainer.WEBM
        b.text(0) == "RIFF" && b.text(8) == "WAVE" -> MediaContainer.WAV
        b.text(0) == "OggS" -> MediaContainer.OGG
        b.text(0) == "fLaC" -> MediaContainer.FLAC
        b.text(0).startsWith("ID3") -> MediaContainer.MP3.also { checkId3(b) }
        twoMpegFrames(b) -> MediaContainer.MP3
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
        private val buffer = ByteArray(8)

        private fun load(at: Long, count: Int) {
            need(at >= 0 && at <= size - count)
            file.seek(at)
            file.readFully(buffer, 0, count)
        }

        fun u8(at: Long): Int = number(at, 1).toInt()
        fun u16(at: Long): Int = number(at, 2).toInt()
        fun u32(at: Long): Long = number(at, 4)
        /** Negative for a value over the largest Long. */
        fun u64(at: Long): Long = number(at, 8)
        fun text(at: Long): String { load(at, 4); return String(buffer, 0, 4, Charsets.ISO_8859_1) }

        private fun number(at: Long, count: Int): Long {
            load(at, count)
            var value = 0L
            for (i in 0 until count) value = (value shl 8) or (buffer[i].toLong() and 0xFF)
            return value
        }
    }

    // ── MP3 ──────────────────────────────────────────────────────────────────

    private fun checkId3(b: Bytes) {
        need(b.u8(3) != 0xFF && b.u8(4) != 0xFF)
        var length = 0L
        for (at in 6L..9L) {
            val seven = b.u8(at)
            need(seven < 0x80)
            length = (length shl 7) or seven.toLong()
        }
        val whole = 10 + length + if (b.u8(5) and 0x10 != 0) 10 else 0
        need(whole <= b.size && whole <= MAX_HEADER_BYTES)
    }

    /** Two whole MPEG audio frame headers, the second where the first says its frame ends. */
    private fun twoMpegFrames(b: Bytes): Boolean {
        val first = b.u32(0)
        val length = frameLength(first) ?: return false
        if (length + 4 > b.size) return false
        val second = b.u32(length)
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

    // ── MP4 ──────────────────────────────────────────────────────────────────

    /** Brands of HEIC and AVIF pictures, which are MP4 files too. */
    private val PICTURE_BRANDS = setOf("heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1", "avif", "avis")

    /** Boxes a parser goes into, wherever they stand: also ones at the top level that belong inside another. */
    private val CONTAINERS = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "edts", "tref", "axte", "udta", "mvex", "moof", "traf",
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

        fun check() {
            need(b.u32(0) in 16..4_096 && b.text(8) !in PICTURE_BRANDS)
            var at = 0L
            var top = 0
            var movies = 0
            // Fewer than eight bytes at the end hold no box; no parser reads them.
            while (b.size - at >= 8) {
                need(++top <= MAX_TOP_BOXES)
                val box = box(at, b.size, topLevel = true)
                if (box.type == "moov") movies++
                if (box.type == "moof") need(box.end - at <= MAX_MOOF_BYTES)
                if (box.type !in SKIPPED) need(box.end - at <= MAX_HEADER_BYTES)
                inner = 0
                inside(box, depth = 1)
                at = box.end
            }
            need(movies == 1)
        }

        /** The box at [at], which must end by [limit]. */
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
            return Box(b.text(at + 4), at + header, at + size)
        }

        private fun children(from: Long, end: Long, depth: Int, visit: (Box) -> Unit = { inside(it, depth + 1) }) {
            need(depth <= MAX_DEPTH)
            var at = from
            while (end - at >= 8) {
                need(++inner <= MAX_INNER_BOXES && ++allInner <= MAX_ALL_INNER_BOXES)
                val child = box(at, end)
                visit(child)
                at = child.end
            }
        }

        private fun inside(box: Box, depth: Int) {
            when (box.type) {
                // A full box, or QuickTime's plain one, told apart as the parser does.
                "meta" -> if (box.end - box.body >= 8) {
                    children(if (b.text(box.body + 4) == "hdlr") box.body else box.body + 4, box.end, depth)
                }
                // Its items are named by number or tag; the values in them are boxes too.
                "ilst" -> children(box.body, box.end, depth) { item -> children(item.body, item.end, depth + 1) }
                "stsd" -> {
                    table(box, 8)
                    children(box.body + 8, box.end, depth) { entry -> sampleEntry(entry, depth + 1) }
                }
                "elst" -> {
                    table(box, if (b.u8(box.body) == 1) 20 else 12)
                    edits = maxOf(edits, b.u32(box.body + 4))
                    countSamples(0)
                }
                "stsz" -> {
                    val count = b.u32(box.body + 8)
                    if (b.u32(box.body + 4) == 0L) fits(count, 4, box.body + 12, box)
                    countSamples(count)
                }
                "stz2" -> countSamples(b.u32(box.body + 8))
                "trun" -> countSamples(b.u32(box.body + 4))
                "pssh" -> if (b.u8(box.body) == 1) fits(b.u32(box.body + 20), 16, box.body + 24, box)
                "esds" -> decoderSetup(box)
                "frma" -> need(b.text(box.body) !in REFUSED_ENTRIES)
                in TABLES -> table(box, TABLES.getValue(box.type))
                in CONTAINERS -> {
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
            val fixed = when (entry.type) {
                in VIDEO_ENTRIES -> 78
                in AUDIO_ENTRIES -> if (!quickTime) 28 else when (b.u16(entry.body + 8)) { 0 -> 28; 1 -> 44; else -> 64 }
                else -> return
            }
            need(entry.end - entry.body >= fixed)
            children(entry.body + fixed, entry.end, depth)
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
            need(at + setup <= box.end)
        }
    }
}
