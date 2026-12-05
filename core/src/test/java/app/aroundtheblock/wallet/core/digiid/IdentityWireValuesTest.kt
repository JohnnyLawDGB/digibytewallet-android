package app.aroundtheblock.wallet.core.digiid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The numbers Kotlin passes the choice-driven Digi-ID natives (COINOMI-DIGIID-APP task A2) are the
 * core's own: `BR_DIGIID_ROOT_*`, `BR_DIGIID_SCOPE_*` and `BR_DIGIID_IDENTITY_*` as the pinned
 * `BRDigiId.h` writes them. A number that drifts would sign with another root or another DigiScope
 * identity without a word, so the header is read, not remembered; a header or enum member this
 * cannot find is a failure, never a skip.
 */
class IdentityWireValuesTest {

    private val header = File("../native/src/main/jni/digibytewallet-core/BRDigiId.h")

    private fun enumValue(text: String, name: String): Int =
        Regex("""(?m)^\s*$name\s*=\s*(\d+)\s*,?""").find(text)?.groupValues?.get(1)?.toInt()
            ?: error("scanner is blind: no $name = <n> in BRDigiId.h")

    private fun headerText(): String {
        assertTrue("scanner is blind: the pinned core's BRDigiId.h is not checked out (${header.absolutePath})", header.exists())
        return header.readText()
    }

    @Test fun `the roots are BR_DIGIID_ROOT_DIGIBYTE and BR_DIGIID_ROOT_STANDARD`() {
        val text = headerText()
        assertEquals(enumValue(text, "BR_DIGIID_ROOT_DIGIBYTE"), DigiIdWire.ROOT_DIGIBYTE)
        assertEquals(enumValue(text, "BR_DIGIID_ROOT_STANDARD"), DigiIdWire.ROOT_STANDARD)
        assertEquals("0 is the core's no-root, which it refuses", 0, enumValue(text, "BR_DIGIID_ROOT_NONE"))
    }

    @Test fun `the DigiScope identities are BR_DIGIID_SCOPE_SHARED and BR_DIGIID_SCOPE_SITE`() {
        val text = headerText()
        assertEquals(enumValue(text, "BR_DIGIID_SCOPE_SHARED"), DigiIdWire.SCOPE_SHARED)
        assertEquals(enumValue(text, "BR_DIGIID_SCOPE_SITE"), DigiIdWire.SCOPE_SITE)
        assertEquals("0 is the core's no-value, which it refuses", 0, enumValue(text, "BR_DIGIID_SCOPE_NONE"))
    }

    @Test fun `the kinds digiIdIdentityKind answers are BR_DIGIID_IDENTITY_*`() {
        val text = headerText()
        assertEquals(enumValue(text, "BR_DIGIID_IDENTITY_NONE"), DigiIdWire.KIND_REFUSED)
        assertEquals(enumValue(text, "BR_DIGIID_IDENTITY_SHARED"), DigiIdWire.KIND_SHARED)
        assertEquals(enumValue(text, "BR_DIGIID_IDENTITY_SITE"), DigiIdWire.KIND_SITE)
    }

    @Test fun `the scanner reads a planted value, so it is not blind`() {
        val planted = "typedef enum {\n    BR_DIGIID_ROOT_NONE = 0,\n    BR_DIGIID_ROOT_DIGIBYTE = 7,  // c\n} X;"
        assertEquals(7, enumValue(planted, "BR_DIGIID_ROOT_DIGIBYTE"))
        val missing = runCatching { enumValue(planted, "BR_DIGIID_ROOT_STANDARD") }.exceptionOrNull()
        assertTrue("a member the header does not have fails the test", missing is IllegalStateException)
    }
}
