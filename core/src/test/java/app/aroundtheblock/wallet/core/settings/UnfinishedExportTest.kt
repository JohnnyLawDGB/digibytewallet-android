package app.aroundtheblock.wallet.core.settings

import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.filePrefsContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The name of a CSV file an export left unfinished. That the wipe erases it is `WipeWritesNothingTest` and `WalletWipeTest`. */
class UnfinishedExportTest {
    @get:Rule val tmp = TemporaryFolder()
    @After fun release() = WipeGuard.resetForTest()

    private val root by lazy { tmp.newFolder() }
    private val ctx by lazy { filePrefsContext(root).first }
    private val file get() = File(root, "shared_prefs/${UnfinishedExport.PREFS}.xml")

    @Test fun `it is there until it is cleared, and clearing nothing writes no file`() {
        assertTrue(UnfinishedExport.clear(ctx))
        assertFalse(file.exists())
        assertTrue(UnfinishedExport.set(ctx, "a.csv"))
        assertEquals("a.csv", UnfinishedExport.name(ctx))
        assertTrue(file.exists())
        assertTrue(UnfinishedExport.clear(ctx))
        assertNull(UnfinishedExport.name(ctx))
    }

    @Test fun `once a wipe has begun none is written, and one can still go`() {
        assertTrue(UnfinishedExport.set(ctx, "a.csv"))
        WipeGuard.begin()
        assertFalse(UnfinishedExport.set(ctx, "b.csv"))
        assertTrue(UnfinishedExport.clear(ctx))
        assertNull(UnfinishedExport.name(ctx))
    }
}
