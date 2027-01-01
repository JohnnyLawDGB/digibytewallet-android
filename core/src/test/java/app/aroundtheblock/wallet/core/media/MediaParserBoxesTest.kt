package app.aroundtheblock.wallet.core.media

import androidx.media3.common.MediaLibraryInfo
import androidx.media3.container.Mp4Box
import app.aroundtheblock.wallet.core.media.MediaTestFiles.box
import app.aroundtheblock.wallet.core.media.MediaTestFiles.cat
import app.aroundtheblock.wallet.core.media.MediaTestFiles.lying
import app.aroundtheblock.wallet.core.media.MediaTestFiles.mp4
import app.aroundtheblock.wallet.core.media.MediaTestFiles.stbl
import app.aroundtheblock.wallet.core.media.MediaTestFiles.table
import app.aroundtheblock.wallet.core.media.MediaTestFiles.trak
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier

/**
 * Section 13 of the media player's design lists every box Media3's MP4 parsers know, and what bounds it in
 * [MediaFileCheck]. The list was made by reading the parsers. This holds it to the parsers' own constants, so
 * that a version which reads a box the list does not have fails here, before a stranger's file finds it.
 */
class MediaParserBoxesTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A box to the word its row begins with. */
    private val listed: Map<String, String> by lazy {
        val design = File("..").canonicalFile.resolve("docs/superpowers/specs/2026-11-22-asset-media-player-design.md").readText()
        val rows = design.substringAfter("<!-- parser boxes: begin -->", "").substringBefore("<!-- parser boxes: end -->", "").lines()
            .filter { it.startsWith("| `") }.map { it.split(" | ") }
        assertTrue("the table is gone from the design", rows.size > 10)
        rows.flatMap { row -> Regex("`([^`]+)`").findAll(row[0]).map { it.groupValues[1].padEnd(4) to row[1].substringBefore(':') } }
            .also { all -> assertEquals("listed twice", emptyList<String>(), all.groupBy { it.first }.filter { it.value.size > 1 }.keys.toList()) }.toMap()
    }

    /** The four letters of each constant of [owner] whose name begins with `TYPE_`. */
    private fun constantsOf(owner: Class<*>): Set<String> = owner.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType && it.name.startsWith("TYPE_") && !it.name.startsWith("TYPE_TOP_BYTE") }
        .map { it.isAccessible = true; String(MediaTestFiles.u32(it.getInt(null).toLong()), Charsets.ISO_8859_1) }
        .filter { it[0] != '\u0000' }.toSet()

    @Test fun `every box the parsers know is listed, and nothing else`() {
        val known = constantsOf(Mp4Box::class.java) + listOf("BoxParser", "MetadataUtil").flatMap { constantsOf(Class.forName("androidx.media3.extractor.mp4.$it")) }
        assertTrue("only ${known.size} constants found: the gate is blind", known.size > 170)
        assertEquals("the parsers know a box that section 13 does not bound", emptySet<String>(), known - listed.keys)
        assertEquals("section 13 lists a box the parsers do not know", emptySet<String>(), listed.keys - known)
    }

    /** The parsers can change how they read a box without a new name for it. */
    @Test fun `the parsers are the ones that were read`() =
        assertEquals("read the MP4, ID3, MP3 and WAV parsers again, and section 13 of the design with them", "1.11.1", MediaLibraryInfo.VERSION)

    /** Each word is a claim about the check, and every box that carries it is tried. There is no other word. */
    @Test fun `the check does what the list says of each box`() {
        fun read(bytes: ByteArray) = MediaFileCheck.read(tmp.newFile().apply { writeBytes(bytes) })
        fun entry(type: String) = read(mp4(trak(stbl(table("stsd", 1, box(type, ByteArray(if (type[0] in "av") 78 else 28)))))))
        fun subtitles(type: String, setup: Int) = read(mp4(trak(stbl(table("stsd", 1, box(type, ByteArray(8), MediaTestFiles.esds(setup, format = 0xE0)))))))
        /** What the check says of a movie with this box in each place where a parser reads one. */
        fun placed(box: ByteArray): Set<FileCheck> = setOf(
            mp4(trak(), box), mp4(trak(), box("udta", box)), mp4(box("trak", box)), mp4(box("trak", box("tref", box), box("edts", box))), mp4(trak(stbl(box))),
            mp4(trak(stbl(MediaTestFiles.audioEntry(box)))), mp4(trak(stbl(MediaTestFiles.videoEntry(box)))),
            cat(MediaTestFiles.good, box("moof", box("traf", box))), cat(MediaTestFiles.good, box),
        ).map(::read).toSet()
        /** No count, size or version in it is right. */
        fun senseless(type: String) = placed(box(type, ByteArray(100) { 0x7F }))
        fun tagged(vararg inside: ByteArray) = read(mp4(trak(), box("udta", box("meta", ByteArray(4), box("ilst", *inside)))))

        val fine = setOf<FileCheck>(MediaFile(MediaContainer.MP4))
        val looked: (String) -> Boolean = { FileRefusal.NOT_MEDIA in senseless(it) }
        val words = mapOf<String, (String) -> Boolean>(
            "walked" to { type -> looked(type) },
            "checked" to { type -> looked(type) },
            "a tag" to { type -> tagged(box(type, box("data", ByteArray(9)))) in fine && tagged(box(type, lying("data", 0x7FFFFFFF, ByteArray(9)))) !in fine },
            "in a tag" to { type -> tagged(box("----", box(type, ByteArray(9)))) in fine && tagged(box("----", lying(type, 0x7FFFFFFF, ByteArray(9)))) !in fine },
            "fixed" to { type -> senseless(type) == fine },
            "compared" to { type -> senseless(type) == fine },
            "not read" to { type -> senseless(type) == fine },
            "beside" to { type -> entry(type) in fine },
            "beside, checked" to { type -> subtitles(type, 5) in fine && subtitles(type, 200 shl 20) !in fine },
            "played" to { type -> entry(type) in fine },
            "refused, an entry" to { type -> entry(type) == FileRefusal.FORMAT_NOT_PLAYED },
            "refused, a setup" to { type -> FileRefusal.FORMAT_NOT_PLAYED in senseless(type) },
            "refused, an encrypted entry" to { type -> entry(type) == FileRefusal.PROTECTED },
            "refused, encryption" to { type -> senseless(type) == setOf<FileCheck>(FileRefusal.PROTECTED) },
            "refused" to { type -> placed(box(type, ByteArray(100))) == setOf<FileCheck>(FileRefusal.NOT_MEDIA) },
        )
        assertEquals("a word that says nothing the test can hold", emptySet<String>(), listed.values.toSet() - words.keys)
        assertEquals("a word that no box has", emptySet<String>(), words.keys - listed.values.toSet())
        assertEquals("not so", emptyMap<String, String>(), listed.filterNot { (type, word) -> words.getValue(word)(type) })
    }
}
