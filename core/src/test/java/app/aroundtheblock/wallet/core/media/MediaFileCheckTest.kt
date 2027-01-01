package app.aroundtheblock.wallet.core.media

import app.aroundtheblock.wallet.core.media.MediaTestFiles.box
import app.aroundtheblock.wallet.core.media.MediaTestFiles.cat
import app.aroundtheblock.wallet.core.media.MediaTestFiles.chunk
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
import app.aroundtheblock.wallet.core.media.MediaTestFiles.wav
import app.aroundtheblock.wallet.core.media.MediaTestFiles.waveFormat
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

    private fun read(bytes: ByteArray): FileCheck = MediaFileCheck.read(tmp.newFile().apply { writeBytes(bytes) })
    private fun check(bytes: ByteArray): MediaContainer? = (read(bytes) as? MediaFile)?.container
    private fun resource(name: String) = javaClass.getResourceAsStream("/media/$name")!!.readBytes()

    private fun refused(vararg files: Pair<String, ByteArray>) =
        assertEquals("not refused as not media", emptyMap<String, FileCheck>(), files.toMap().mapValues { read(it.value) }.filterValues { it != FileRefusal.NOT_MEDIA })

    @Test fun `real files of every allowed container pass`() {
        val expected = mapOf(
            "plain.mp4" to MediaContainer.MP4, "tagged.mp4" to MediaContainer.MP4, "fragmented.mp4" to MediaContainer.MP4,
            "quicktime.mov" to MediaContainer.MP4, "sound.m4a" to MediaContainer.MP4,
            "tagged.mp3" to MediaContainer.MP3, "bare.mp3" to MediaContainer.MP3,
            "sound.wav" to MediaContainer.WAV, "chapters.m4b" to MediaContainer.MP4,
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
        // Media, and not opened by this wallet (section 12 of the design).
        "WebM" to resource("vp9.webm"), "Ogg" to resource("sound.ogg"), "FLAC" to resource("sound.flac"),
        "empty" to ByteArray(0), "three bytes" to "ID3".toByteArray(), "zeros" to ByteArray(4_096),
    )

    @Test fun `HEIC and AVIF pictures are refused by brand`() =
        refused(*listOf("heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1", "avif", "avis")
            .map { it to cat(ftyp(it), box("moov", trak(stbl())), mdat) }.toTypedArray())

    /** Where the player starts in [bytes], or null when they are refused. */
    private fun start(bytes: ByteArray): Long? = (read(bytes) as? MediaFile)?.start

    @Test fun `MPEG sound needs two whole frame headers in a row`() {
        val real = resource("bare.mp3").copyOf(2 * 96) // Two frames, of 32 kbit/s at 48 kHz, layer III.
        assertEquals("precondition: the second frame is where the test cuts", 0xFF, real[96].toInt() and 0xFF)
        assertEquals(0L, start(real))
        refused(
            "two bytes of sync, then noise" to cat(real.copyOf(2), ByteArray(4_000) { (it * 37).toByte() }),
            "one header, then noise" to cat(real.copyOf(96), ByteArray(4_000)),
            "ends inside the second header" to real.copyOf(96 + 3),
            "second of another sample rate" to real.copyOf().also { it[96 + 2] = (it[96 + 2].toInt() and 0xF3).toByte() },
            "free bit rate" to real.copyOf().also { it[2] = (it[2].toInt() and 0x0F).toByte() },
        )
    }

    @Test fun `an MP3 cut from a stream starts at its first whole frame`() {
        val cut = resource("bare.mp3").let { it.copyOfRange(30, it.size) }
        assertEquals(66L, start(cut))
        assertEquals("the last place looked at", 4_096L, start(ByteArray(4_096) + MediaTestFiles.frames))
        assertEquals("one further", null, start(ByteArray(4_097) + MediaTestFiles.frames))
    }

    @Test fun `an ID3 tag must fit the file, and its size is no matter`() {
        assertEquals(MediaContainer.MP3, check(cat(MediaTestFiles.id3(100, 100), MediaTestFiles.frames)))
        assertEquals("16 tags", 320L, start(cat(repeated(16, MediaTestFiles.id3(10, 10)), MediaTestFiles.frames)))
        assertEquals("a cover of 5 MB", (5L shl 20) + 10, start(cat(MediaTestFiles.id3(5 shl 20, 5 shl 20), MediaTestFiles.frames)))
        refused(
            "200 MB claimed in 1 KB" to cat(MediaTestFiles.id3(200 shl 20, 1_000), MediaTestFiles.frames),
            "a length byte with its top bit set" to cat(MediaTestFiles.id3(0, 1_000).also { it[9] = 0x80.toByte() }, MediaTestFiles.frames),
            "a second tag of 200 MB" to cat(MediaTestFiles.id3(100, 100), MediaTestFiles.id3(200 shl 20, 1_000), MediaTestFiles.frames),
            "17 tags" to cat(repeated(17, MediaTestFiles.id3(10, 10)), MediaTestFiles.frames),
            "a tag and no sound" to MediaTestFiles.id3(100, 5_000),
        )
    }

    @Test fun `the player starts behind an MP3's tags`() {
        val two = cat(MediaTestFiles.id3(100, 100), MediaTestFiles.id3(50, 50))
        assertEquals(0L, start(resource("bare.mp3")))
        assertEquals("ffmpeg's tag", 0xFF, resource("tagged.mp3")[start(resource("tagged.mp3"))!!.toInt()].toInt() and 0xFF)
        assertEquals(two.size.toLong(), start(cat(two, MediaTestFiles.frames)))
        assertEquals("padding the tag does not count", two.size + 700L, start(cat(two, ByteArray(700), MediaTestFiles.frames)))
        val footed = MediaTestFiles.id3(20, 30).also { it[5] = 0x10 }
        val soundInATag = MediaTestFiles.id3(MediaTestFiles.frames.size, 0) + MediaTestFiles.frames
        assertEquals("a footer is part of its tag, and the next tag stands behind it",
            40L + soundInATag.size, start(cat(footed, soundInATag, MediaTestFiles.frames)))
        assertEquals("too far", null, start(cat(two, ByteArray(200_000), MediaTestFiles.frames)))
    }

    @Test fun `a video or a song in another format says so`() {
        fun video(type: String, vararg inside: ByteArray) = mp4(trak(stbl(MediaTestFiles.videoEntry(*inside, type = type))))
        fun audio(type: String, vararg inside: ByteArray) = mp4(trak(stbl(MediaTestFiles.audioEntry(*inside, type = type))))
        val files = mapOf("HEVC, as a phone records it" to resource("hevc.mp4")) +
            listOf("hvc1", "hev1", "av01", "dvh1", "mp4v", "s263", "vvc1", "xyz1").associateWith { video(it) } +
            listOf("ac-3", "ec-3", "alac", "fLaC", "mha1", "lpcm", "sowt", "twos", "ipcm", "alaw", "iamf").associateWith { audio(it) } +
            listOf("hvcC", "lhvC", "vvcC", "dvcC", "vexu", "av1C").associate { "$it in an H.264 entry" to video("avc1", box(it, ByteArray(20))) } +
            listOf("mhaC", "dac3", "dfLa", "alac", "iacb").associate { "$it in an AAC entry" to audio("mp4a", box(it, ByteArray(20))) } +
            mapOf(
                "an AAC entry whose setup is DTS" to audio("mp4a", MediaTestFiles.esds(5, format = 0xA9)),
            )
        assertEquals(emptyMap<String, FileCheck>(), files.mapValues { read(it.value) }.filterValues { it != FileRefusal.FORMAT_NOT_PLAYED })
    }

    @Test fun `every format that is played passes, and tracks beside it stop nothing`() {
        val files = listOf("avc1", "avc3", "vp08", "vp09").associateWith { MediaTestFiles.videoEntry(type = it) } +
            listOf("mp4a", ".mp3", "Opus").associateWith { MediaTestFiles.audioEntry(type = it) } +
            listOf(0x40, 0x66, 0x67, 0x68, 0x69, 0x6B, 0xAD, 0xDD).associate { "esds $it" to MediaTestFiles.audioEntry(MediaTestFiles.esds(5, format = it)) }
        assertEquals(emptyMap<String, FileCheck>(), files.mapValues { read(mp4(trak(stbl(it.value)))) }.filterValues { it !is MediaFile })
        assertEquals("a Samsung recording", MediaContainer.MP4,
            check(mp4(trak(), box("udta", box("smta", u32(0), box("mdln", ByteArray(4)), box("saut", ByteArray(8)), ByteArray(3))))))
        val beside = listOf("text", "tx3g", "wvtt", "stpp", "c608", "jpeg", "tmcd", "mebx", "mett", "camm", "gpmd", "djmd", "dbgi", "mp4s", "apac").map {
            trak(stbl(table("stsd", 1, if (it == "mp4s") box(it, ByteArray(8), MediaTestFiles.esds(5, format = 1)) else box(it, ByteArray(40)))))
        }
        for (track in beside) assertEquals("a phone's or a camera's file", MediaContainer.MP4,
            check(mp4(trak(stbl(MediaTestFiles.videoEntry())), trak(stbl(MediaTestFiles.audioEntry())), track)))
        assertEquals("spatial sound alone", FileRefusal.FORMAT_NOT_PLAYED, read(mp4(trak(stbl(MediaTestFiles.videoEntry())), beside.last())))
        fun notes(bytes: Int) = mp4(trak(stbl(table("stsd", 2, box("mett", ByteArray(8)), box("tmcd", ByteArray(bytes))))))
        assertEquals("a camera's notes", MediaContainer.MP4, check(notes(1_000)))
        refused("texts read to the end of 64 KiB, and more" to notes(65_536))
        refused("a subtitle's setup of 200 MB" to mp4(trak(stbl(table("stsd", 1, box("mp4s", ByteArray(8), MediaTestFiles.esds(200 shl 20, format = 0xE0)))))))
    }

    @Test fun `a movie longer than 30 minutes says so`() {
        fun lasting(scale: Long, length: Long) = read(mp4(MediaTestFiles.mvhd(scale, length), trak()))
        fun lasting64(length: Long) = read(mp4(box("mvhd", u32(0x01000000), ByteArray(16), u32(1_000), u64(length), ByteArray(80)), trak()))
        val fine = MediaFile(MediaContainer.MP4)
        assertEquals(listOf(fine, FileRefusal.TOO_LONG), listOf(1_800_000L, 1_800_001).map { lasting(1_000, it) })
        assertEquals(listOf(fine, FileRefusal.TOO_LONG, FileRefusal.TOO_LONG, fine), listOf(1_800_000L, 1_800_001, Long.MAX_VALUE, -1).map(::lasting64))
        assertEquals("a length not known, or of no scale", listOf(fine, fine), listOf(lasting(1_000, 0xFFFFFFFF), lasting(0, 5)))
    }

    @Test fun `an encrypted MP4 says so, and is not opened`() {
        val files = mapOf("ffmpeg's" to resource("protected.mp4"),
            "an entry" to mp4(trak(stbl(MediaTestFiles.videoEntry(type = "encv")))),
            "an ordinary entry with the box" to mp4(trak(stbl(MediaTestFiles.audioEntry(box("sinf"))))),
            "keys" to mp4(box("pssh", ByteArray(28)), trak()),
            "a fragment" to cat(ftyp(), box("moov", trak()), box("moof", box("traf", box("saiz", ByteArray(9))))))
        assertEquals(files.mapValues { FileRefusal.PROTECTED }, files.mapValues { read(it.value) })
    }

    @Test fun `what a WAV declares before its sound is held to the file`() {
        val sound = chunk("data", 0xFFFFFFFFL, ByteArray(32))
        val extensible = cat(waveFormat(0xFFFE), ByteArray(8), byteArrayOf(1, 0), ByteArray(14))
        assertEquals("a length of sound past the end is the parser's to cut", MediaContainer.WAV, check(wav(chunk("fmt ", 16, waveFormat(1)), sound)))
        assertEquals("an odd chunk in front", MediaContainer.WAV, check(wav(chunk("LIST", 3, ByteArray(4)), chunk("fmt ", 16, waveFormat(3)), sound)))
        assertEquals("the longer format", MediaContainer.WAV, check(wav(chunk("fmt ", 40, extensible), sound)))
        refused(
            "2 GB of format" to wav(chunk("fmt ", 0x7FFFFFFF, waveFormat(1)), sound),
            "a format past the end" to wav(chunk("fmt ", 4_000, waveFormat(1)), sound),
            "a format too short" to wav(chunk("fmt ", 4, ByteArray(4)), sound),
            "300 channels" to wav(chunk("fmt ", 16, waveFormat(1).also { it[3] = 1 }), sound),
            "no channel" to wav(chunk("fmt ", 16, waveFormat(1).also { it[2] = 0 }), sound),
            "2 billion samples a second" to wav(chunk("fmt ", 16, waveFormat(1).also { it[7] = 0x7F }), sound),
            "2,000 bits" to wav(chunk("fmt ", 16, waveFormat(1).also { it[15] = 8 }), sound),
            "compressed" to wav(chunk("fmt ", 16, waveFormat(0x11)), sound),
            "compressed, the longer way" to wav(chunk("fmt ", 40, extensible.copyOf().also { it[24] = 0x11 }), sound),
            "sizes for 4 GB" to wav(chunk("ds64", 28, ByteArray(28)), chunk("fmt ", 16, waveFormat(1)), sound),
            "no sound" to wav(chunk("fmt ", 16, waveFormat(1))),
            "2,000 chunks" to wav(repeated(2_000, chunk("junk", 0)), chunk("fmt ", 16, waveFormat(1)), sound),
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
        "stsz, a size each" to mp4(trak(stbl(stsz(0, 200_000, ByteArray(16))))),
        "keys" to mp4(box("meta", u32(0), table("keys", 0x7FFFFFFF, ByteArray(8)))),
        "keys, QuickTime meta" to mp4(box("meta", box("hdlr", ByteArray(24)), table("keys", 0x7FFFFFFF, ByteArray(8)))),
        "keys, all there, over 512" to mp4(box("meta", u32(0), table("keys", 513, ByteArray(8 * 513)))),
        "513 tags" to mp4(box("udta", box("meta", u32(0), box("ilst", repeated(513, box("tag1")))))),
        "17 sample entries" to mp4(trak(stbl(table("stsd", 17, repeated(17, box("mp4a", ByteArray(28))))))),
        "sidx" to cat(ftyp(), box("moov", trak()), box("sidx", ByteArray(22), byteArrayOf(-1, -1), ByteArray(24))),
        "H.264's pieces" to mp4(trak(stbl(MediaTestFiles.videoEntry(box("avcC", byteArrayOf(1, 66, 0, 10, -1, -1, -1, -1), ByteArray(40))), box("free", ByteArray(70_000))))),
    )

    @Test fun `both ways a meta box is written are read`() {
        val inside = arrayOf(box("hdlr", ByteArray(24)), table("keys", 1, ByteArray(8)))
        assertEquals("QuickTime's", MediaContainer.MP4, check(mp4(trak(), box("meta", *inside))))
        assertEquals("a full box", MediaContainer.MP4, check(mp4(trak(), box("meta", u32(0), *inside))))
    }

    @Test fun `an address in a decoder's setup is stepped over`() =
        assertEquals(MediaContainer.MP4, check(mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(5, address = 9)))))))

    @Test fun `boxes are counted for each top-level box, and then for all`() {
        val moof = box("moof", repeated(4_000, box("free")))
        assertEquals(MediaContainer.MP4, check(cat(ftyp(), box("moov", trak()), moof, moof)))
    }

    /** Where the parser would read the same bytes as other boxes than the walk does. */
    @Test fun `what the parser could read in another way is refused`() {
        val moov = box("moov", trak())
        refused(
            *(1..7).map { "meta of $it bytes" to mp4(box("meta", ByteArray(it)), box("free", ByteArray(64))) }.toTypedArray(),
            "a rest in a box the parser walks" to mp4(box("trak", box("mdia"), ByteArray(4)), box("free")),
            "a rest in a sample entry" to mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(5), byteArrayOf(0, 0, 0, 9))))),
            "a 64-bit size inside" to mp4(trak(cat(u32(1), "free".toByteArray(), u64(32), ByteArray(16)))),
            "a 64-bit size at the top, not the media's" to cat(ftyp(), cat(u32(1), "free".toByteArray(), u64(32), ByteArray(16)), moov, mdat),
            "a second ftyp" to cat(ftyp(), ftyp("qt  "), moov, mdat),
            "an ftyp inside" to mp4(trak(), ftyp("qt  ")),
            "QuickTime by a later brand" to cat(box("ftyp", "zzzz".toByteArray(), u32(0), "isomqt  ".toByteArray()), moov, mdat),
            "QuickTime in fragments" to cat(ftyp("qt  "), moov, box("moof"), mdat),
        )
        assertEquals("64-bit media", MediaContainer.MP4, check(cat(ftyp(), moov, cat(u32(1), "mdat".toByteArray(), u64(32), ByteArray(16)))))
        assertEquals("QuickTime's zero at the end of an entry and of udta", MediaContainer.MP4,
            check(mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(5), u32(0)))), box("udta", u32(0)))))
    }

    @Test fun `samples are held to the file, and to what a parser's tables may take`() {
        fun file(media: Int, vararg tracks: ByteArray) = cat(ftyp(), box("moov", *tracks), box("mdat", ByteArray(media)))
        fun edited(edits: Int, samples: Long, empty: Int = 0) = box("trak",
            box("edts", table("elst", edits + empty.toLong(), *Array(empty) { cat(u32(9), u32(-1), u32(0x10000)) }, ByteArray(12 * edits))),
            box("mdia", box("minf", stbl(stsz(1, samples)))))
        val mb = 1 shl 20
        assertEquals("30 minutes of 60 fps, three edits", MediaContainer.MP4, check(file(mb, edited(3, 108_000), edited(3, 84_375))))
        assertEquals("the edits of one track are not the other's", MediaContainer.MP4, check(file(mb, edited(1, 200_000), edited(20, 2_000))))
        assertEquals("an empty edit shows nothing", MediaContainer.MP4, check(file(mb, edited(1, 400_000, empty = 5))))
        refused(
            "100 million samples of one byte" to mp4(trak(stbl(stsz(1, 100_000_000)))),
            "more bytes in one track than the file has" to file(1_000, trak(stbl(stsz(0, 3, u32(500), u32(500), u32(500))))),
            "more than the tables may take, in two tracks" to file(mb, edited(1, 250_000), edited(1, 250_000)),
            "samples multiplied by edits" to file(mb, edited(100, 100_000)),
            "samples of no bytes" to file(4 * mb, *Array(3) { trak(stbl(stsz(0, 200_000, ByteArray(800_000)))) }),
            "samples to start from, which a parser lists as objects" to file(4 * mb, trak(stbl(stsz(1, 250_000), table("stss", 250_000, ByteArray(1_000_000))))),
            "an index that grows with each sidx" to cat(ftyp(), box("moov", trak()), repeated(1_500, box("sidx", ByteArray(22), byteArrayOf(0, 1), ByteArray(12)))),
            "the short table of sizes" to mp4(trak(stbl(box("stz2", u32(0), u32(8), u32(1), ByteArray(1))))),
            "a track inside a track" to mp4(box("trak", trak())),
            "a track beside the movie" to cat(ftyp(), box("moov", trak()), trak(), mdat), "a track in a fragment" to cat(ftyp(), box("moov", trak()), box("moof", trak()), mdat),
            "a fragment run" to cat(ftyp(), box("moov", trak()), box("moof", box("traf", table("trun", 100_000_000)))),
            "runs over many fragments" to cat(ftyp(), box("moov", trak()), repeated(3, box("moof", box("traf", table("trun", 100_000))))),
        )
    }

    @Test fun `the check stops when it is told to, and says nothing of a file that the memory is short for`() {
        val large = tmp.newFile().apply { writeBytes(cat(ftyp(), box("moov", trak()), repeated(900, box("free", ByteArray(8_000))))) }
        var asked = 0
        val stopped = runCatching { MediaFileCheck.read(large) { ++asked == 5 } }.exceptionOrNull()
        assertEquals("java.io.IOException: stopped", stopped.toString())
        assertEquals("it went on", 5, asked)
        val short = runCatching { MediaFileCheck.read(large) { throw OutOfMemoryError("short") } }
        assertEquals("an answer about the file", "java.lang.OutOfMemoryError: short", short.exceptionOrNull().toString())
    }

    @Test fun `a track of chapters is short, whatever track it is`() {
        fun file(chapters: Int, edits: List<Long> = emptyList(), named: Long = 2, entry: ByteArray = table("stsd", 1, box("text", ByteArray(60)))) = MediaTestFiles.movie(
            MediaTestFiles.track(1, "soun", MediaTestFiles.audioEntry(MediaTestFiles.esds(5)), 2, stsz(4, 2), extra = arrayOf(box("tref", box("chap", u32(9), u32(named))))),
            MediaTestFiles.track(2, "text", entry, chapters, stsz(2, chapters.toLong()), edits = edits),
            media = 100_000,
        )
        assertEquals(MediaContainer.MP4, check(file(4_096)))
        assertEquals("not the chapters of any track", MediaContainer.MP4, check(file(5_000, named = 3)))
        val head = box("tkhd", u32(0), u32(0), u32(0), u32(2), ByteArray(68))
        refused("two numbers of one track" to mp4(box("trak", head, head)), "two chapter references" to mp4(box("trak", box("tref", box("chap", u32(2)), box("chap", u32(3))))),
            "nine chapter tracks" to mp4(box("trak", box("tref", box("chap", ByteArray(36))))))
        refused("too many" to file(4_097), "shown twice" to file(20, edits = listOf(0, 0)))
        assertEquals("a second sound as chapters", FileRefusal.FORMAT_NOT_PLAYED, read(file(20, entry = MediaTestFiles.audioEntry())))
    }

    /** Where the parser reads one width for a version the check reads another for, a track's number is read elsewhere. */
    @Test fun `a version nobody writes is refused`() {
        val boxes = mapOf<String, (Long) -> ByteArray>(
            "mvhd" to { v -> mp4(box("mvhd", u32(v shl 24), ByteArray(104)), trak()) },
            "tkhd" to { v -> mp4(box("trak", box("tkhd", u32(v shl 24), ByteArray(92)))) },
            "mdhd" to { v -> mp4(box("trak", box("mdia", box("mdhd", u32(v shl 24), ByteArray(32))))) },
            "elst" to { v -> mp4(box("trak", box("edts", box("elst", u32(v shl 24), u32(1), ByteArray(20))))) },
            "tfdt" to { v -> cat(ftyp(), box("moov", trak()), box("moof", box("traf", box("tfdt", u32(v shl 24), ByteArray(8))))) },
            "sidx" to { v -> cat(ftyp(), box("moov", trak()), box("sidx", u32(v shl 24), ByteArray(40))) },
        )
        val right = listOf(MediaFile(MediaContainer.MP4), MediaFile(MediaContainer.MP4), FileRefusal.NOT_MEDIA, FileRefusal.NOT_MEDIA)
        assertEquals(boxes.mapValues { right }, boxes.mapValues { (_, file) -> listOf(0L, 1, 2, 255).map { read(file(it)) } })
    }

    @Test fun `a list of chapters stays in its box`() {
        fun file(count: Long, vararg inside: ByteArray, more: ByteArray = ByteArray(0)) = mp4(trak(), box("udta", box("chpl", ByteArray(5), u32(count), *inside), more))
        val one = cat(ByteArray(8), byteArrayOf(3), "One".toByteArray())
        assertEquals(MediaContainer.MP4, check(file(2, one, one)))
        assertEquals("255", MediaContainer.MP4, check(file(255, repeated(255, one))))
        assertEquals("a chapter list for each track's udta stops nothing", MediaContainer.MP4, check(mp4(box("trak", box("udta", box("chpl", ByteArray(9)))), box("udta", box("chpl", ByteArray(9))))))
        refused(
            "one more than is there" to file(2, one, more = box("free", ByteArray(100))),
            "a title past the end" to file(1, ByteArray(8), byteArrayOf(4), "One".toByteArray(), more = box("free", ByteArray(100))),
            "256" to file(256, repeated(256, one)), "2 billion" to file(0x7FFFFFFF, one), "too short for a count" to mp4(box("udta", box("chpl", ByteArray(8)))),
            "two lists" to file(1, one, more = box("chpl", ByteArray(9))),
            "two places" to mp4(box("udta", box("\u00a9xyz", ByteArray(8)), box("\u00a9xyz", ByteArray(8)))),
        )
    }

    @Test fun `what a sample entry and a tag declare is held to their boxes`() = refused(
        "Opus setup of 2 GB" to mp4(trak(stbl(MediaTestFiles.audioEntry(lying("dOps", 0x7FFFFFFF, ByteArray(8)), type = "Opus")))),
        "H.264 setup of 2 GB" to mp4(trak(stbl(MediaTestFiles.videoEntry(lying("avcC", 0x7FFFFFFF, ByteArray(8)))))),
        "a box of no size, which a parser would circle" to mp4(trak(stbl(MediaTestFiles.videoEntry(box("sv3d", lying("svhd", 0, ByteArray(8))))))),
        "decoder setup of 200 MB" to mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(200 shl 20))))),
        "decoder setup of 40 KB, all there" to mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(40 shl 10, held = 40 shl 10))))),
        "decoder setup one byte too long" to mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(6))))),
        "a Samsung note of no size, which a parser would circle" to mp4(box("udta", box("smta", u32(0), lying("mdln", 0, ByteArray(8))))),
        "a Samsung note past its end" to mp4(box("udta", box("smta", u32(0), lying("mdln", 40, ByteArray(8))))),
        "an entry shorter than its fixed fields" to mp4(trak(stbl(table("stsd", 1, box("avc1", ByteArray(20)))))),
        "a sample size of 1.6 GB, for all" to mp4(trak(stbl(stsz(0x60000000, 2)))),
        "a sample size of 1.6 GB, for one" to mp4(trak(stbl(stsz(0, 2, u32(10), u32(0x60000000))))),
        "a sample one byte over 4 MiB" to mp4(trak(stbl(stsz(0, 1, u32((4L shl 20) + 1))))),
        "decoder setup of 200 MB behind an address" to mp4(trak(stbl(MediaTestFiles.audioEntry(MediaTestFiles.esds(200 shl 20, address = 9))))),
        "a tag's value of 2 GB" to mp4(box("udta", box("meta", u32(0), box("ilst", box("tag1", lying("data", 0x7FFFFFFF, ByteArray(8))))))),
    )
}
