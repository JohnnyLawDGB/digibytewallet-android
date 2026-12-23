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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * DS-FAIL-NOT-EMPTY: what [DgbNodeClient.addressHistoryBatch], the reconcile's history backstop,
 * makes of DigiScope's answers. A 200 that is not a history (an empty object, an error body, a
 * proxy's HTML page, a short answer) is null, "could not be read", never an empty history: an
 * empty one marks the owned set covered (HistoryImportCoverageTest) and clears an abandoned
 * compact-filter band over history nobody read.
 *
 * Runs the real client against [ScriptedServer]; no socket is opened.
 */
class AddressHistoryBatchAnswerTest {

    @Before fun quiet() = ScriptedServer.silenceLog()
    @After fun tearDown() = unmockkAll()

    private val addresses = listOf("dgb1qaaa", "dgb1qbbb", "DLegacy1")

    private fun batch(body: String, code: Int = 200, sent: List<String> = addresses): List<AddressTx>? {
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

    /** The server counts the addresses it looked at; fewer than were sent is a short answer. */
    @Test fun a_short_answer_is_no_answer() {
        assertNull(batch("""{"transactions":[],"addressCount":2,"txCount":0}"""))
        assertNull(batch("""{"transactions":[],"addressCount":"3","txCount":0}"""))
    }

    /** The live answer for addresses never used: a checked, empty history. */
    @Test fun the_live_empty_answer_is_an_empty_history() {
        assertEquals(emptyList<AddressTx>(), batch("""{"transactions":[],"addressCount":3,"txCount":0}"""))
        // A null error is no error (DS-FAIL-NOT-EMPTY review: `has("error")` read it as one).
        assertEquals(emptyList<AddressTx>(), batch("""{"error":null,"transactions":[],"addressCount":3}"""))
        // An answer without the count (an older server, an own node) is taken as it is.
        assertEquals(emptyList<AddressTx>(), batch("""{"transactions":[]}"""))
    }

    @Test fun a_full_answer_is_read() {
        val h = batch("""{"transactions":[{"txid":"AA","height":7}],"addressCount":3,"txCount":1}""")
        assertEquals(listOf(AddressTx("aa", 7L)), h)
    }
}
