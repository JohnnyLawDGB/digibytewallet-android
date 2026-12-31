package app.aroundtheblock.wallet.core.media

import app.aroundtheblock.wallet.core.media.MediaTestFiles.box
import app.aroundtheblock.wallet.core.media.MediaTestFiles.cat
import app.aroundtheblock.wallet.core.media.MediaTestFiles.ftyp
import app.aroundtheblock.wallet.core.media.MediaTestFiles.lying
import app.aroundtheblock.wallet.core.media.MediaTestFiles.mdat
import app.aroundtheblock.wallet.core.media.MediaTestFiles.mp4
import app.aroundtheblock.wallet.core.media.MediaTestFiles.repeated
import app.aroundtheblock.wallet.core.media.MediaTestFiles.stbl
import app.aroundtheblock.wallet.core.media.MediaTestFiles.stsz
import app.aroundtheblock.wallet.core.media.MediaTestFiles.table
import app.aroundtheblock.wallet.core.media.MediaTestFiles.trak
import app.aroundtheblock.wallet.core.media.MediaTestFiles.u32
import app.aroundtheblock.wallet.core.media.MediaTestFiles.u64
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * What a stranger's file is decided to be, from its bytes, before a player exists. The good files are real
 * encoder output (`resources/media/make.sh`), so a check that is too strict fails here too.
 */
class MediaFileCheckTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun check(bytes: ByteArray): MediaContainer? = MediaFileCheck.containerOf(tmp.newFile().apply { writeBytes(bytes) })
    private fun resource(name: String) = javaClass.getResourceAsStream("/media/$name")!!.readBytes()

    private fun refused(vararg files: Pair<String, ByteArray>) =
        assertEquals("accepted", emptyList<String>(), files.filter { check(it.second) != null }.map { it.first })

    @Test fun `real files of every allowed container pass`() {
        val expected = mapOf(
            "plain.mp4" to MediaContainer.MP4, "tagged.mp4" to MediaContainer.MP4, "fragmented.mp4" to MediaContainer.MP4,
            "quicktime.mov" to MediaContainer.MP4, "sound.m4a" to MediaContainer.MP4, "protected.mp4" to MediaContainer.MP4,
            "vp9.webm" to MediaContainer.WEBM, "tagged.mp3" to MediaContainer.MP3, "bare.mp3" to MediaContainer.MP3,
            "sound.ogg" to MediaContainer.OGG, "sound.wav" to MediaContainer.WAV, "sound.flac" to MediaContainer.FLAC,
        )
        assertEquals(expected, expected.keys.associateWith { check(resource(it)) })
        assertEquals("the hostile files' base", MediaContainer.MP4, check(MediaTestFiles.good))
    }

    @Test fun `what is not media is refused, whatever it is called`() = refused(
        "PNG" to cat(byteArrayOf(0x89.toByte()), "PNG\r\n\u001a\n".toByteArray(), ByteArray(64)),
        "HTML" to "<!doctype html><html><body>pay here</body></html>".toByteArray(),
        "playlist" to "#EXTM3U\n#EXTINF:1,\nhttp://example.com/x.ts\n".toByteArray(),
        "ZIP" to cat("PK".toByteArray(), byteArrayOf(3, 4), ByteArray(64)),
        "PDF" to "%PDF-1.7 and some more text".toByteArray(),
        "AVI" to "RIFF\u0010\u0000\u0000\u0000AVI LIST".toByteArray(),
        "empty" to ByteArray(0), "three bytes" to "ID3".toByteArray(), "zeros" to ByteArray(4_096),
    )

    @Test fun `HEIC and AVIF pictures are refused by brand`() =
        refused(*listOf("heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1", "avif", "avis")
            .map { it to cat(ftyp(it), box("moov", trak(stbl())), mdat) }.toTypedArray())

    @Test fun `MPEG sound needs two whole frame headers in a row`() {
        val real = resource("bare.mp3")
        val frame = 96 // 32 kbit/s at 48 kHz, layer III
        assertEquals("precondition: the second frame is where the test cuts", 0xFF, real[frame].toInt() and 0xFF)
        refused(
            "two bytes of sync, then noise" to cat(real.copyOf(2), ByteArray(4_000) { (it * 37).toByte() }),
            "one header, then noise" to cat(real.copyOf(frame), ByteArray(4_000)),
            "ends inside the second header" to real.copyOf(frame + 3),
            "second of another sample rate" to real.copyOf().also { it[frame + 2] = (it[frame + 2].toInt() and 0xF3).toByte() },
            "free bit rate" to real.copyOf().also { it[2] = (it[2].toInt() and 0x0F).toByte() },
        )
    }

    @Test fun `an ID3 tag must fit the file and the limit`() {
        assertEquals(MediaContainer.MP3, check(MediaTestFiles.id3(100, 100)))
        refused(
            "200 MB claimed in 1 KB" to MediaTestFiles.id3(200 shl 20, 1_000),
            "one byte past the end" to MediaTestFiles.id3(101, 100),
            "over 4 MiB, all of it there" to MediaTestFiles.id3(4 shl 20, 4 shl 20),
            "a length byte with its top bit set" to MediaTestFiles.id3(0, 1_000).also { it[9] = 0x80.toByte() },
        )
    }

    @Test fun `every MP4 box lies inside the file, and inside its parent`() = refused(
        "atom size 0xFFFFFFFF" to cat(ftyp(), lying("moov", 0xFFFFFFFFL, trak()), mdat),
        "one byte past the end" to cat(ftyp(), box("moov", trak()), lying("mdat", 9)),
        "64-bit size, negative as a Long" to cat(ftyp(), box("moov", trak()), u32(1), "mdat".toByteArray(), u64(-1), ByteArray(32)),
        "64-bit size that wraps round" to cat(ftyp(), box("moov", trak()), u32(1), "mdat".toByteArray(), u64(Long.MAX_VALUE), ByteArray(32)),
        "64-bit size smaller than its header" to cat(ftyp(), box("moov", trak()), u32(1), "mdat".toByteArray(), u64(8), ByteArray(32)),
        "a size smaller than the header" to cat(ftyp(), box("moov", trak()), lying("free", 4), mdat),
        "a child past its parent" to mp4(lying("trak", 60, ByteArray(8))),
        "a table of 2 GB inside stbl" to mp4(trak(stbl(lying("stsd", 0x7FFFFFFF, ByteArray(8))))),
        "to-the-end size inside a parent" to mp4(trak(stbl(lying("stsd", 0, ByteArray(8))))),
        "a stray box at the top that belongs inside" to cat(ftyp(), box("moov", trak()), box("stbl", lying("stts", 0x7FFFFFFF, ByteArray(8)))),
        "cut off in the middle" to MediaTestFiles.good.let { it.copyOf(it.size - 20) },
        "cut off inside the header" to MediaTestFiles.good.copyOf(40),
        "ftyp of 8 KB" to cat(box("ftyp", "isom".toByteArray(), ByteArray(8_192)), box("moov", trak()), mdat),
        "no movie" to cat(ftyp(), mdat), "two movies" to cat(ftyp(), box("moov", trak()), box("moov", trak())),
    )

    @Test fun `MP4 header boxes are bounded in size, number and depth`() {
        fun nested(n: Int): ByteArray = (1..n).fold(ByteArray(0)) { inner, _ -> box("trak", inner) }
        assertEquals("eight tracks", MediaContainer.MP4, check(mp4(*Array(8) { trak() })))
        refused(
            "moov over 4 MiB" to mp4(box("free", ByteArray(4 shl 20))),
            "moof over 1 MiB" to cat(ftyp(), box("moov", trak()), box("moof", box("free", ByteArray(1 shl 20)))),
            "another header box over 4 MiB" to cat(ftyp(), box("moov", trak()), box("sidx", ByteArray(4 shl 20))),
            "nested 10,000 deep" to mp4(nested(10_000)),
            "containers that count no tracks, ten deep" to mp4((1..10).fold(ByteArray(0)) { inner, _ -> box("edts", inner) }),
            "nine tracks" to mp4(*Array(9) { trak() }),
            "1,000 tracks" to mp4(*Array(1_000) { trak() }),
            "4,097 boxes in moov" to mp4(repeated(4_097, box("free"))),
            "4,097 top-level boxes" to cat(ftyp(), box("moov", trak()), repeated(4_097, box("free"))),
            "65,537 boxes in all" to cat(ftyp(), box("moov", trak()), repeated(17, box("moof", repeated(4_000, box("free"))))),
        )
    }

    @Test fun `a count in an MP4 table is held to the bytes behind it`() = refused(
        *listOf("stsd", "stts", "ctts", "stsc", "stco", "co64", "stss").map { it to mp4(trak(stbl(table(it, 1_000_000, ByteArray(16))))) }.toTypedArray(),
        "count with its top bit set" to mp4(trak(stbl(table("stts", 0xFFFFFFFFL, ByteArray(16))))),
        "elst" to mp4(box("trak", box("edts", table("elst", 100_000_000, ByteArray(12))))),
        "stsz, a size each" to mp4(trak(stbl(stsz(0, 900_000, ByteArray(16))))),
        "keys" to mp4(box("meta", u32(0), table("keys", 0x7FFFFFFF, ByteArray(8)))),
        "keys, QuickTime meta" to mp4(box("meta", box("hdlr", ByteArray(24)), table("keys", 0x7FFFFFFF, ByteArray(8)))),
        "pssh key IDs" to mp4(box("pssh", u32(0x01000000), ByteArray(16), u32(0x7FFFFFFF), ByteArray(16))),
    )

    @Test fun `both ways a meta box is written are read`() {
        val inside = arrayOf(box("hdlr", ByteArray(24)), table("keys", 1, ByteArray(8)))
        assertEquals("QuickTime's", MediaContainer.MP4, check(mp4(trak(), box("meta", *inside))))
        assertEquals("a full box", MediaContainer.MP4, check(mp4(trak(), box("meta", u32(0), *inside))))
    }

    @Test fun `samples are bounded when nothing stands behind them`() {
        assertEquals("a long real track", MediaContainer.MP4, check(mp4(trak(stbl(stsz(4, 500_000))))))
        refused(
            "one fixed size, 100 million samples" to mp4(trak(stbl(stsz(1, 100_000_000)))),
            "a million in each of two tracks" to mp4(trak(stbl(stsz(1, 600_000))), trak(stbl(stsz(1, 600_000)))),
            "stz2" to mp4(trak(stbl(box("stz2", u32(0), u32(8), u32(100_000_000))))),
            "a fragment run" to cat(ftyp(), box("moov", trak()), box("moof", box("traf", table("trun", 100_000_000)))),
            "runs over many fragments" to cat(ftyp(), box("moov", trak()), repeated(3, box("moof", box("traf", table("trun", 400_000))))),
            "samples multiplied by edits" to
                mp4(box("trak", box("edts", table("elst", 100, ByteArray(1_200))), box("mdia", box("minf", stbl(stsz(1, 500_000)))))),
            "samples first, edits after" to
                mp4(box("trak", box("mdia", box("minf", stbl(stsz(1, 500_000)))), box("edts", table("elst", 100, ByteArray(1_200))))),
        )
    }

    @Test fun `what a sample entry and a tag declare is held to their boxes`() = refused(
        "Opus setup of 2 GB" to mp4(trak(stbl(MediaTestFiles.audioEntry(lying("dOps", 0x7FFFFFFF, ByteArray(8)), type = "Opus")))),
        "AV1 setup of 2 GB" to mp4(trak(stbl(MediaTestFiles.videoEntry(lying("av1C", 0x7FFFFFFF, ByteArray(8)), type = "av01")))),
        "a box of no size, which a parser would circle" to mp4(trak(stbl(MediaTestFiles.videoEntry(box("sv3d", lying("svhd", 0, ByteArray(8))))))),
        "decoder setup of 200 MB" to mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(200 shl 20))))),
        "decoder setup one byte too long" to mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(6))))),
        "an entry shorter than its fixed fields" to mp4(trak(stbl(table("stsd", 1, box("avc1", ByteArray(20)))))),
        "a tag's value of 2 GB" to mp4(box("udta", box("meta", u32(0), box("ilst", box("tag1", lying("data", 0x7FFFFFFF, ByteArray(8))))))),
        *listOf("lpcm", "sowt", "twos", "ipcm", "fpcm", "alaw", "ulaw", "iamf")
            .map { it to mp4(trak(stbl(MediaTestFiles.audioEntry(type = it)))) }.toTypedArray(),
        "uncompressed sound behind a protected entry" to
            mp4(trak(stbl(MediaTestFiles.audioEntry(box("sinf", box("frma", "lpcm".toByteArray())), type = "enca")))),
    )
}
