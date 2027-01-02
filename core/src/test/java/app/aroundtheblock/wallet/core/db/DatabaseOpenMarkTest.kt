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

    /** A first open that fails, whose recovery probes the file ([inProbe]), goes on ([afterProbe]) and opens again ([again]). */
    private fun recoveredOpen(inProbe: () -> Unit = {}, afterProbe: () -> Unit = {}, again: () -> Unit = {}) {
        val inner = mockk<SupportSQLiteOpenHelper>(relaxed = true)
        var opens = 0
        every { inner.writableDatabase } answers {
            if (opens++ == 0) throw SQLiteException("file is not a database (code 26)")
            again()
            mockk<SupportSQLiteDatabase>(relaxed = true)
        }
        val recover = { _: SQLiteException -> mark().aroundProbe { inProbe() }; afterProbe(); true }
        FirstOpenRecovery({ inner }, mark(), recover).create(mockk(relaxed = true)).writableDatabase
    }

    @Test fun `a death in a probe inside the first open counts once`() {
        var during = -1
        recoveredOpen(inProbe = { during = mark().deaths() })
        assertEquals(1, during)
    }

    @Test fun `what follows a probe inside the first open is still under the mark`() {
        val during = ArrayList<Int>()
        recoveredOpen(afterProbe = { during += mark().deaths() }, again = { during += mark().deaths() })
        assertEquals("the re-key, then the second open", listOf(1, 1), during)
        assertEquals(0, mark().deaths())
    }

    @Test fun `a probe that answers, or fails, keeps the deaths of earlier starts for the open that follows`() {
        context.getSharedPreferences(DatabaseOpenMark.PREFS, 0).edit().putInt(DatabaseOpenMark.KEY, 2).commit()
        var inProbe = -1
        mark().aroundProbe { inProbe = mark().deaths() }
        runCatching { mark().aroundProbe { error("probe") } }
        var inOpen = -1
        mark().around { inOpen = mark().deaths() }
        assertEquals(listOf(3, 3, 0), listOf(inProbe, inOpen, mark().deaths()))
    }

    /** SQLCipher does not load on a plain JVM, so that the real open and the real probe go through the mark is read here. */
    @Test fun `the wallet database is opened and probed under the mark`() {
        fun source(name: String) = listOf("", "core/", "../core/")
            .map { File("${it}src/main/java/app/aroundtheblock/wallet/core/db/$name") }.first { it.exists() }.readText()
        assertTrue(source("WalletDatabase.kt").contains("FirstOpenRecovery(cipher, DatabaseOpenMark(context), "))
        assertTrue(source("DatabaseKeyProvisioner.kt").contains("DatabaseOpenMark(context).aroundProbe { cipher.probe(password) }"))
    }
}
