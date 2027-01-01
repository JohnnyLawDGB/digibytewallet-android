package app.aroundtheblock.wallet.core.reconcile

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.digiscope.ScriptedServer
import app.aroundtheblock.wallet.core.reconcile.ChainReconciliationService.Closing
import app.aroundtheblock.wallet.core.reconcile.ChainReconciliationService.HistoryHalf
import app.aroundtheblock.wallet.core.reconcile.ChainReconciliationService.State
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * "Scan for missing funds" has two halves: unspent outputs, and address history. SCAN-HISTORY-UNSAID: a
 * history half that was refused or failed is said, never "No missing funds found". SCAN-413-WORDS: the
 * server's 413 is told apart from a network fault.
 */
class ScanSaysWhatItReadTest {

    @Before fun quiet() = ScriptedServer.silenceLog()
    @After fun tearDown() = unmockkAll()

    private fun node(code: Int, body: String): DgbNodeClient {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getBoolean(any(), any()) } returns false
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.applicationContext } returns context
        return DgbNodeClient(context, ScriptedServer { ScriptedServer.Answer(code, body) }.client())
    }

    private val addresses = listOf("dgb1qaaa")
    private val tooMany = """{"error":"too many unspent outputs","code":"TOO_MANY_UNSPENT_OUTPUTS"}"""

    @Test fun `a 413 is the wallet's size, on both halves, and any other refusal is not`() = runBlocking {
        assertEquals(NodeAnswer.TooLarge, node(413, tooMany).reconcileAnswer(addresses))
        assertEquals(NodeAnswer.TooLarge, node(413, tooMany).addressHistoryAnswer(addresses))
        assertEquals(NodeAnswer.TooLarge, node(200, """{"tooLarge":true,"transactions":[]}""").addressHistoryAnswer(addresses))
        for (code in listOf(400, 429, 500, 503)) {
            assertEquals("$code", NodeAnswer.Failed, node(code, tooMany).reconcileAnswer(addresses))
            assertEquals("$code", NodeAnswer.Failed, node(code, tooMany).addressHistoryAnswer(addresses))
        }
        // The other callers (Recover funds, quick start) read what they read before.
        assertNull(node(413, tooMany).reconcileAddresses(addresses))
        assertNull(node(413, tooMany).addressHistoryBatch(addresses))
    }

    private suspend fun done(history: HistoryHalf, notInWallet: Boolean = false, compared: Boolean = true, unprovableFrom: Long = 0L): State.Done {
        val coin = UtxoEntry("a".repeat(64), 0, 5L, "addr", 100L)
        val code = if (notInWallet) WalletOutpointCode.NOT_HELD else WalletOutpointCode.IN_BALANCE
        val partition = partitionScan(listOf(coin), intArrayOf(code), { HeldKind.ASSET }, ClassTotal(), 5L)
        return State.Done(1, 1, 0, 0, 5L, partition = partition.takeIf { compared }, unprovableFromHeight = unprovableFrom, history = history)
    }

    @Test fun `no missing funds is said only when the history was read too`() = runTest {
        assertEquals(Closing.NO_MISSING_FUNDS, done(HistoryHalf.READ).closing)
        assertEquals(Closing.HISTORY_NOT_READ, done(HistoryHalf.NOT_READ).closing)
        assertEquals(Closing.HISTORY_PARTIAL, done(HistoryHalf.PARTIAL).closing)
        assertEquals(Closing.HISTORY_TOO_LARGE, done(HistoryHalf.TOO_LARGE).closing)
    }

    /** The same scan would find them again: only the rescan the result offers helps. */
    @Test fun `with transactions the wallet cannot check, a partial history does not say try again`() = runTest {
        assertEquals(Closing.HISTORY_PARTIAL_RESCAN, done(HistoryHalf.PARTIAL, unprovableFrom = 9L).closing)
        assertEquals(Closing.HISTORY_NOT_READ, done(HistoryHalf.NOT_READ, unprovableFrom = 9L).closing)
    }

    @Test fun `an unread history is said whatever the other half found`() = runTest {
        assertEquals(Closing.NOTHING, done(HistoryHalf.READ, notInWallet = true).closing)
        assertEquals(Closing.NOTHING, done(HistoryHalf.READ, compared = false).closing)
        assertEquals(Closing.HISTORY_NOT_READ, done(HistoryHalf.NOT_READ, notInWallet = true).closing)
        assertEquals(Closing.HISTORY_TOO_LARGE, done(HistoryHalf.TOO_LARGE, compared = false).closing)
    }

    /** The pass runs the native bridge, so what it notes for the result is read from the source. */
    @Test fun `the pass notes what it came to, and both results carry it`() {
        val file = File("src/main/java/app/aroundtheblock/wallet/core/reconcile/ChainReconciliationService.kt")
        val code = file.readLines().map { it.substringBefore("//") }.joinToString("\n")
        val pass = code.substringAfter("suspend fun reconcileAddressHistory(): Int {").substringBefore("return outcome.imported")
        val notes = Regex("""lastHistoryHalf = ([^\n;]+)""").findAll(pass).map { it.groupValues[1].trim() }.toList()
        assertEquals(
            listOf("HistoryHalf.NOT_READ", "HistoryHalf.TOO_LARGE",
                "if (lastHistoryPassCovered) HistoryHalf.READ else HistoryHalf.PARTIAL"),
            notes,
        )
        assertTrue("noted before anything that can throw", pass.indexOf("lastHistoryHalf") < pass.indexOf("NativeBridge."))
        assertEquals(2, Regex("""history = lastHistoryHalf,""").findAll(code).count())
        assertEquals(2, Regex("""State\.Done\(""").findAll(code).count())
        assertTrue("if (answer == NodeAnswer.TooLarge) Failure.TOO_LARGE else Failure.NODE_REQUEST" in code)
    }
}
