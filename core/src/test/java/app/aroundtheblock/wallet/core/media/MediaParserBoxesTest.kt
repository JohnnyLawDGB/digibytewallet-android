package app.aroundtheblock.wallet.core.media

import androidx.media3.common.MediaLibraryInfo
import androidx.media3.container.Mp4Box
import app.aroundtheblock.wallet.core.media.MediaTestFiles.box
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

    @Test fun `what the list says is refused is refused`() {
        fun read(bytes: ByteArray) = MediaFileCheck.read(tmp.newFile().apply { writeBytes(bytes) })
        fun entry(type: String) = read(mp4(trak(stbl(table("stsd", 1, box(type, ByteArray(if (type[0] in "av") 78 else 28)))))))
        fun setup(type: String) = read(mp4(trak(stbl(MediaTestFiles.audioEntry(box(type, ByteArray(100)))))))
        fun anywhere(type: String) = read(mp4(trak(), box(type, ByteArray(100))))
        val words = mapOf<String, (String) -> List<Any>>(
            "refused, an entry" to { listOf(entry(it), FileRefusal.FORMAT_NOT_PLAYED) },
            "refused, a setup" to { listOf(setup(it), FileRefusal.FORMAT_NOT_PLAYED) },
            "refused, an encrypted entry" to { listOf(entry(it), FileRefusal.PROTECTED) },
            "refused, encryption" to { listOf(anywhere(it), FileRefusal.PROTECTED) },
            "refused" to { listOf(anywhere(it), FileRefusal.NOT_MEDIA) },
            "played" to { listOf(entry(it), MediaFile(MediaContainer.MP4)) },
        )
        val wrong = listed.filterValues { it in words }.mapValues { (type, word) -> words.getValue(word)(type) }.filterValues { it[0] != it[1] }
        assertEquals(emptyMap<String, List<Any>>(), wrong)
        for (word in words.keys) assertTrue("no row says '$word'", word in listed.values)
        assertEquals("every other row says what it is", emptySet<String>(), listed.values.toSet() - words.keys - setOf("checked", "walked", "fixed", "beside", "not read"))
    }
}
