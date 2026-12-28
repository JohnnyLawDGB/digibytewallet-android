package app.aroundtheblock.wallet.core.reconcile

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.digiscope.ScriptedServer
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * DS-FAIL-NOT-EMPTY: what [DgbNodeClient.addressHistoryBatch], the reconcile's history backstop,
 * makes of DigiScope's answers. A 200 that is not a history (an empty object, an error body, a
 * proxy's HTML page, an unreadable count) is null, "could not be read", never an empty history: an
 * empty one marks the owned set covered (HistoryImportCoverageTest) and clears an abandoned
 * compact-filter band over history nobody read.
 *
 * Runs the real client against [ScriptedServer]; no socket is opened.
 */
class AddressHistoryBatchAnswerTest {

    @Before fun quiet() = ScriptedServer.silenceLog()
    @After fun tearDown() = unmockkAll()

    private val addresses = listOf("dgb1qaaa", "dgb1qbbb", "DLegacy1")

    private fun batch(body: String, code: Int = 200, sent: List<String> = addresses): HistoryBatch? {
        val server = ScriptedServer { ScriptedServer.Answer(code, body) }
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getBoolean(any(), any()) } returns false
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.applicationContext } returns context
        val out = runBlocking { DgbNodeClient(context, server.client()).addressHistoryBatch(sent) }
        assertEquals("one POST per chunk", 1, server.seen.size)
        return out
    }

    @Test fun an_empty_object_is_no_answer() = assertNull(batch("{}"))

    @Test fun an_error_body_is_no_answer() {
        assertNull(batch("""{"error":"x"}"""))
        assertNull(batch("""{"error":"temporarily unavailable","transactions":[]}"""))
    }

    @Test fun an_html_page_is_no_answer() =
        assertNull(batch("<html><body>503 Service Temporarily Unavailable</body></html>"))

    @Test fun a_non_2xx_is_no_answer() = assertNull(batch("""{"error":"temporarily unavailable"}""", code = 503))

    /** A count that is not a whole number is no answer. */
    @Test fun an_unreadable_count_is_no_answer() {
        assertNull(batch("""{"transactions":[],"addressCount":"3","txCount":0}"""))
        assertNull(batch("""{"transactions":[],"addressCount":2.5,"txCount":0}"""))
    }

    /**
     * The server counts the addresses it looked at. A count other than what was sent (its validator
     * dropped some: a new format, a tree it does not know yet, the other network) is SHORT: what
     * came back is real and is imported, but the pass does not cover the owned set (#355 second
     * review: returning null here stopped every import for up to 500 addresses).
     */
    @Test fun a_short_answer_keeps_its_transactions_and_is_not_complete() {
        val b = batch("""{"transactions":[{"txid":"AA","height":7}],"addressCount":2,"txCount":1}""")!!
        assertEquals(listOf(AddressTx("aa", 7L)), b.transactions)
        assertFalse(b.complete)
        assertFalse("a short answer never covers the pass", historyPassCovered(importCovered = true, batch = b, confirmedTxids = emptySet()))
    }

    @Test fun a_matching_count_is_complete_and_covers_the_pass() {
        val b = batch("""{"transactions":[{"txid":"AA","height":7}],"addressCount":3,"txCount":1}""")!!
        assertTrue(b.complete)
        assertTrue(historyPassCovered(importCovered = true, batch = b, confirmedTxids = setOf("aa", "bb")))
        // An import that did not land still sinks it, as before.
        assertFalse(historyPassCovered(importCovered = false, batch = b, confirmedTxids = emptySet()))
    }

    /** BAND-RECHECK: until 2026-12-23 the default server answered "nothing" without looking. */
    @Test fun an_answer_that_names_nothing_the_wallet_has_covers_nothing() {
        val empty = batch("""{"transactions":[],"addressCount":3,"txCount":0}""")!!
        assertFalse(historyPassCovered(importCovered = true, batch = empty, confirmedTxids = setOf("bb")))
        val other = batch("""{"transactions":[{"txid":"AA","height":7}],"addressCount":3}""")!!
        assertFalse(historyPassCovered(importCovered = true, batch = other, confirmedTxids = setOf("bb")))
        assertTrue("a wallet with no history", historyPassCovered(importCovered = true, batch = empty, confirmedTxids = emptySet()))
    }

    @Test fun the_confirmed_set_leaves_out_what_has_no_height() {
        assertEquals(setOf("aa"), confirmedTxids("AA|-1|1|7|100|1|0\nbb|-1|1|${Int.MAX_VALUE}|100|1|0\ncc|-1|1|0|100|1|0\n\nbroken"))
        assertEquals(emptySet<String>(), confirmedTxids(""))
    }

    /** The live answer for addresses never used: a checked, empty history. */
    @Test fun the_live_empty_answer_is_an_empty_history() {
        assertEquals(HistoryBatch(emptyList(), complete = true), batch("""{"transactions":[],"addressCount":3,"txCount":0}"""))
        // A null error is no error (DS-FAIL-NOT-EMPTY review: `has("error")` read it as one).
        assertEquals(HistoryBatch(emptyList(), complete = true), batch("""{"error":null,"transactions":[],"addressCount":3}"""))
        // An answer without the count (an older server, an own node) is taken as it is.
        assertEquals(HistoryBatch(emptyList(), complete = true), batch("""{"transactions":[]}"""))
    }

    @Test fun a_full_answer_is_read() {
        val h = batch("""{"transactions":[{"txid":"AA","height":7}],"addressCount":3,"txCount":1}""")
        assertEquals(HistoryBatch(listOf(AddressTx("aa", 7L)), complete = true), h)
    }

    /** The pass reads its coverage through [historyPassCovered]: the history pass runs the native
     *  bridge, so its wiring is read from the source. */
    @Test fun the_history_pass_takes_coverage_from_the_one_predicate() {
        val file = java.io.File("..").canonicalFile
            .resolve("core/src/main/java/app/aroundtheblock/wallet/core/reconcile/ChainReconciliationService.kt")
        assertTrue("${file.path} is missing", file.exists())
        val code = file.readLines().map { it.substringBefore("//") }
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }.joinToString("\n")
        val sets = Regex("""lastHistoryPassCovered\s*=\s*([^\n]+)""").findAll(code).map { it.groupValues[1].trim() }.toList()
        // The pass's reset, its one verdict, and the field's declaration.
        assertEquals(listOf("false", "historyPassCovered(outcome.covered, history, confirmedTxids(details))", "false"), sets)
        assertTrue("planHistoryImport(listOf(history.transactions), known)" in code)
    }
}
