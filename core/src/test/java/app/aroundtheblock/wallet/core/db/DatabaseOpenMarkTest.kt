package app.aroundtheblock.wallet.core.db

import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import app.aroundtheblock.wallet.core.filePrefsContext
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A start that ends while the database opens is known for that at the next one (BOOTGUARD-NO-EXIT-REASON). */
class DatabaseOpenMarkTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context by lazy { filePrefsContext(tmp.root).first }
    private fun mark() = DatabaseOpenMark(context)

    private fun helper(opens: () -> SupportSQLiteDatabase): SupportSQLiteOpenHelper {
        val inner = mockk<SupportSQLiteOpenHelper>(relaxed = true)
        every { inner.writableDatabase } answers { opens() }
        return FirstOpenRecovery({ inner }, mark(), { false }).create(mockk(relaxed = true))
    }

    @Test fun `the first open is counted while it runs, and not after it`() {
        val seen = ArrayList<Int>()
        val helper = helper { seen += mark().deaths(); mockk(relaxed = true) }
        helper.writableDatabase
        assertEquals(0, mark().deaths())
        helper.writableDatabase
        assertEquals("the first open under the mark, later ones not", listOf(1, 0), seen)
    }

    @Test fun `an open that fails with an answer is no death`() {
        val helper = helper { throw SQLiteException("disk I/O error") }
        assertThrows(SQLiteException::class.java) { helper.writableDatabase }
        assertEquals(0, mark().deaths())
    }

    @Test fun `deaths add up until an open answers`() {
        context.getSharedPreferences(DatabaseOpenMark.PREFS, 0).edit().putInt(DatabaseOpenMark.KEY, 2).commit()
        var during = 0
        mark().around { during = mark().deaths() }
        assertEquals(3, during)
        assertEquals(0, mark().deaths())
    }

    /** SQLCipher does not load on a plain JVM, so that the real open and the real probe go through the mark is read here. */
    @Test fun `the wallet database is opened and probed under the mark`() {
        fun source(name: String) = listOf("", "core/", "../core/")
            .map { File("${it}src/main/java/app/aroundtheblock/wallet/core/db/$name") }.first { it.exists() }.readText()
        assertTrue(source("WalletDatabase.kt").contains("FirstOpenRecovery(cipher, DatabaseOpenMark(context), "))
        assertTrue(source("DatabaseKeyProvisioner.kt").contains("DatabaseOpenMark(context).around { cipher.probe(password) }"))
    }
}
