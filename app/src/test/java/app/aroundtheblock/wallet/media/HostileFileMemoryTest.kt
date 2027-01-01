package app.aroundtheblock.wallet.media

import android.app.Application
import androidx.media3.common.C
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.wav.WavExtractor
import app.aroundtheblock.wallet.core.media.MediaContainer
import app.aroundtheblock.wallet.core.media.MediaFile
import app.aroundtheblock.wallet.core.media.MediaFileCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Random

/**
 * A small file cannot make the wallet allocate for the sizes it names: the check before opening, or the guarded
 * parser, ends it first. Measured, not argued: the bytes the thread allocated while the real parser ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class HostileFileMemoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Run(val end: String, val bytes: Long)

    private fun measure(work: () -> String): Run {
        val before = allocated()
        val end = try { work() } catch (t: Throwable) { t.javaClass.simpleName }
        return Run(end, allocated() - before)
    }

    /** As the wallet opens it. */
    private fun held(file: File): Run = measure {
        val found = MediaFileCheck.read(file)
        if (found !is MediaFile) "refused" else { parse(HeldExtractor.of(found.container) { 0 }, OneFileSource(file, found.start)); "played" }
    }

    /** With Media3's own parsers and no check. */
    private fun bare(file: File, parser: Extractor): Run = measure { parse(arrayOf(parser), OneFileSource(file, 0)); "played" }

    private fun file(bytes: ByteArray) = tmp.newFile().apply { writeBytes(bytes) }

    /** Each file with Media3's parser for it. Under 1 KB unless it says otherwise, and naming about 100 MB. */
    private val hostile: Map<String, Pair<ByteArray, () -> Extractor>> = run {
        val much = 100L shl 20
        mapOf(
            "WAV: format" to (cat("RIFF".toByteArray(), ByteArray(4), "WAVEfmt ".toByteArray(), byteArrayOf(0, 0, 0x40, 6), ByteArray(64)) to { WavExtractor() }),
            "MP3: a table of one bit an entry, 1 MB" to run {
                // MLLT: 1 bit of bytes and 1 bit of time for each entry.
                val body = byteArrayOf(0, 1, 0, 0, 1, 0, 0, 1, 1, 1) + ByteArray(1 shl 20)
                fun seven(n: Int) = byteArrayOf((n shr 21 and 0x7F).toByte(), (n shr 14 and 0x7F).toByte(), (n shr 7 and 0x7F).toByte(), (n and 0x7F).toByte())
                val frame = "MLLT".toByteArray() + seven(body.size) + ByteArray(2) + body
                cat("ID3".toByteArray(), byteArrayOf(4, 0, 0), seven(frame.size), frame, mediaBytes("bare.mp3")) to { Mp3Extractor(Mp3Extractor.FLAG_DISABLE_ID3_METADATA) }
            },
            "MP4: a fragment index into the media" to run {
                // sidx sends the parser into mdat, where a box of 100 MB stands.
                val file = mediaBytes("fragmented.mp4")
                fun u32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
                fun box(type: String, body: ByteArray) = u32(body.size + 8L) + type.toByteArray() + body
                val firstMoof = String(file, Charsets.ISO_8859_1).indexOf("moof") - 4
                // One reference of a second each; the second starts at the trap.
                fun sidx(toTrap: Long) = box("sidx", u32(0) + u32(1) + u32(1_000) + u32(0) + u32(0) + byteArrayOf(0, 0, 0, 2) +
                    u32(toTrap) + u32(1_000) + u32(0) + u32(8) + u32(1_000) + u32(0))
                val trap = box("mdat", u32(much) + "sidx".toByteArray() + ByteArray(64))
                val rest = file.copyOfRange(firstMoof, file.size)
                cat(file.copyOf(firstMoof), sidx(rest.size + 8L), rest, trap) to { FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED) }
            },
        )
    }

    @Test fun `each hostile file makes Media3 alone allocate, and the wallet not`() {
        val bare = hostile.mapValues { (_, made) -> bare(file(made.first), made.second()) }
        val held = hostile.mapValues { (_, made) -> held(file(made.first)) }
        hostile.keys.forEach { println("$it: alone ${bare.getValue(it).bytes shr 20} MB (${bare.getValue(it).end}), held ${held.getValue(it).bytes shr 10} KB (${held.getValue(it).end})") }
        assertEquals("not hostile to Media3 alone, so this shows nothing", emptyList<String>(), hostile.keys.filter { bare.getValue(it).bytes < 60 shl 20 })
        assertEquals("allocated for what a file only names", emptyList<String>(), hostile.keys.filter { held.getValue(it).bytes > MOST })
    }

    @Test fun `the good files come through whole`() {
        val expected = mapOf(
            "plain.mp4" to 2, "tagged.mp4" to 2, "fragmented.mp4" to 2, "quicktime.mov" to 2, "sound.m4a" to 1, 
            "portrait.mp4" to 1, "tagged.mp3" to 1, "bare.mp3" to 1, "sound.wav" to 1, "chapters.m4b" to 1,
        )
        for ((name, tracks) in expected) {
            val found = MediaFileCheck.read(mediaFile(name)) as MediaFile
            val out = parse(HeldExtractor.of(found.container) { 0 }, OneFileSource(mediaFile(name), found.start))
            assertEquals("$name: tracks with a format and samples", tracks, out.tracks.values.count { it.formats.isNotEmpty() && it.samples > 0 })
            val text = out.tracks.values.flatMap { it.formats }.filter { it.metadata != null || it.label != null || it.language != null }
            assertEquals("$name: text from the file", emptyList<Any>(), text)
            assertEquals("$name: can be moved in", name != "fragmented.mp4", out.seekMap!!.isSeekable)
        }
    }

    /**
     * The check reads a file from the front, and a user moves about in it. So each container is moved about in
     * while its media holds the header that is hostile at the front: nothing there may be read as one.
     */
    @Test fun `moving about in a file does not read its media as headers`() {
        val traps = cat(
            hostile.getValue("WAV: format").first,
            // A tag, an MP4 fragment and an MP4 movie of 100 MB.
            "ID3".toByteArray(), byteArrayOf(4, 0, 0, 0x32, 0, 0, 0), byteArrayOf(6, 0x40, 0, 0), "moof".toByteArray(), byteArrayOf(6, 0x40, 0, 0), "sidx".toByteArray(),
        )
        fun filled(size: Int) = ByteArray(size) { traps[it % traps.size] }
        fun le(v: Int) = ByteArray(4) { (v shr (8 * it)).toByte() }
        val wav = mediaBytes("sound.wav").let { good -> // its last chunk is the sound; made longer
            val data = String(good, Charsets.ISO_8859_1).indexOf("data")
            cat(good.copyOf(data + 4), le(200_000), filled(200_000))
        }
        val mp3 = mediaBytes("bare.mp3").let { good -> (0 until 40).fold(good) { all, _ -> cat(all, good, filled(300)) } }
        val mp4 = mediaBytes("sound.m4a").let { good -> // its samples are the traps
            val at = String(good, Charsets.ISO_8859_1).indexOf("mdat") + 4
            val size = good.sliceArray(at - 8 until at - 4).fold(0) { v, b -> (v shl 8) or (b.toInt() and 0xFF) } - 8
            cat(good.copyOf(at), filled(size), good.copyOfRange(at + size, good.size))
        }
        for ((name, bytes) in mapOf("WAV" to wav, "MP3" to mp3, "MP4" to mp4)) {
            val file = file(bytes)
            val found = MediaFileCheck.read(file)
            assertTrue("$name: precondition: the check lets it through", found is MediaFile)
            val moves = moveAbout(HeldExtractor.of((found as MediaFile).container) { 0 }, OneFileSource(file, found.start), Received())
            println("$name: moved ${moves.size} times, at most ${(moves.maxOrNull() ?: 0) shr 10} KB")
            assertTrue("$name: moved ${moves.size} times", moves.size >= 40)
            assertTrue("$name: allocated ${moves.max() shr 20} MB", moves.max() < MOST)
        }
    }

    /** As an MP4's track of chapter titles does: it can name one place a million times, and all of it is read before anything plays. */
    @Test fun `a parser that reads on and on before it has anything to play is ended`() {
        var read = 0L
        val endless = object : Extractor by WavExtractor() {
            override fun init(output: ExtractorOutput) { output.track(0, C.TRACK_TYPE_AUDIO); output.endTracks() }
            override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                input.readFully(ByteArray(1 shl 20), 0, 1 shl 20)
                read += 1 shl 20
                seekPosition.position = 0
                return Extractor.RESULT_SEEK
            }
        }
        val run = measure { parse(arrayOf(HeldExtractor(endless, MediaContainer.WAV, { 0 })), OneFileSource(file(ByteArray(1 shl 20)), 0)); "never ended" }
        assertEquals("MediaRefused", run.end)
        assertEquals("twice the largest header", 8L shl 20, read)
    }

    /** Broken a few bytes at a time, with the values that make sizes large. Seeded, so a failure repeats. */
    @Test fun `files broken at random stay within the bound`() {
        val rounds = 150
        val worst = HashMap<String, Long>()
        val over = ArrayList<String>()
        val broken = tmp.newFile()
        for (name in listOf("plain.mp4", "tagged.mp4", "fragmented.mp4", "sound.m4a", "tagged.mp3", "sound.wav", "chapters.m4b")) {
            val good = mediaBytes(name)
            val random = Random(name.hashCode().toLong())
            repeat(rounds) { round ->
                val bytes = good.copyOf()
                repeat(1 + random.nextInt(3)) {
                    // Headers are at the front in most files, and at the end in an MP4.
                    val at = if (random.nextBoolean()) random.nextInt(minOf(600, bytes.size - 4)) else random.nextInt(bytes.size - 4)
                    when (random.nextInt(4)) {
                        0 -> bytes[at] = random.nextInt(256).toByte()
                        1 -> bytes[at] = -1
                        2 -> { bytes[at] = 0x7F; bytes[at + 1] = -1; bytes[at + 2] = -1; bytes[at + 3] = -1 }
                        else -> { bytes[at] = 0x06; bytes[at + 1] = 0x40; bytes[at + 2] = 0; bytes[at + 3] = 0 }
                    }
                }
                broken.writeBytes(bytes)
                val run = held(broken)
                worst.merge(name, run.bytes, ::maxOf)
                if (run.bytes > MOST) over += "$name, round $round: ${run.bytes shr 20} MB (${run.end})"
            }
        }
        println("most allocated: ${worst.mapValues { "${it.value shr 10} KB" }}")
        assertEquals(emptyList<String>(), over)
        assertTrue(worst.isNotEmpty())
    }

    private companion object {
        /** A buffer of 16 MiB from a declared size is what the design takes a container off the list for. */
        const val MOST = 16L shl 20
    }
}
