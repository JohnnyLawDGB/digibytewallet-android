package app.aroundtheblock.wallet.core.reconcile

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-parser coverage for the address-history backstop (build #1): the JSON
 * shapes the (now taproot-capable) node returns, decoded with no network. The
 * suspend network wrappers [DgbNodeClient.addressHistory]/[DgbNodeClient.fetchRawTx]
 * are thin over these + the existing httpGetJson and are verified on-device.
 */
class AddressHistoryParseTest {

    // ── parseAddressHistory (Task 1) ──────────────────────────────────────────

    @Test fun parses_transactions_with_txid_and_height() {
        val json = JSONObject(
            """
            {"address":"dgb1plr8","txCount":2,"transactions":[
              {"txid":"8096148944b5c4d136d62d6521ae7f85283dce1656de991a77b8faf1b2973a63","height":23877512,"confirmations":2919},
              {"txid":"b42c76de310f5b3fee6d115bcaf2410c844a665d7c5eb2d7f0ecc31a22511636","height":23874652,"confirmations":5779}
            ]}
            """.trimIndent()
        )
        val result = parseAddressHistory(json)!!
        assertEquals(2, result.size)
        assertEquals("8096148944b5c4d136d62d6521ae7f85283dce1656de991a77b8faf1b2973a63", result[0].txid)
        assertEquals(23877512L, result[0].height)
        assertEquals(23874652L, result[1].height)
    }

    /**
     * DS-FAIL-NOT-EMPTY: an answer that carries no `transactions` array is not an answer. The
     * server sends the array on every answer it means (`[]` for an unused address, see
     * controllers/rpc.js), so a body without it is an error page, a proxy's "temporarily
     * unavailable" or a truncated reply. This test used to assert an empty history for it, and
     * an empty history marks the pass as covering the owned set (HistoryImportCoverageTest), which
     * clears an abandoned compact-filter band over history nobody read.
     */
    @Test fun missing_transactions_array_is_no_answer_not_an_empty_history() {
        assertNull(parseAddressHistory(JSONObject("""{"address":"x","txCount":0}""")))
        assertNull(parseAddressHistory(JSONObject("""{"error":"temporarily unavailable"}""")))
        assertNull(parseAddressHistory(JSONObject("""{"transactions":"none"}""")))
    }

    /** An error beside an array, or the single-address route's "too large to list" answer, is not a
     *  complete history either: its empty array lists nothing it looked at. */
    @Test fun an_error_or_a_too_large_answer_is_no_answer() {
        assertNull(parseAddressHistory(JSONObject("""{"error":"rpc down","transactions":[]}""")))
        assertNull(parseAddressHistory(JSONObject("""{"tooLarge":true,"txCount":90000,"transactions":[]}""")))
    }

    /** The live empty answer is still an answer: nothing touched these addresses. */
    @Test fun an_empty_array_is_an_empty_history() {
        assertEquals(0, parseAddressHistory(JSONObject("""{"transactions":[],"addressCount":3,"txCount":0}"""))!!.size)
    }

    @Test fun blank_txid_entries_skipped() {
        val json = JSONObject("""{"transactions":[{"txid":"","height":1},{"txid":"aa","height":2}]}""")
        val r = parseAddressHistory(json)!!
        assertEquals(1, r.size)
        assertEquals("aa", r[0].txid)
    }

    // ── parseRawTxResponse (Task 2) ───────────────────────────────────────────

    @Test fun parses_raw_tx_hex_and_time_with_supplied_height() {
        val json = JSONObject(
            """{"txid":"8096","hex":"07700001aabb","blocktime":1784416468,"confirmations":2919,"blockhash":"00044c37"}"""
        )
        val entry = parseRawTxResponse(json, height = 23877512L)!!
        assertEquals("07700001aabb", entry.hex)
        assertEquals(23877512L, entry.blockHeight)
        assertEquals(1784416468L, entry.blockTime)
    }

    @Test fun blank_hex_yields_null() {
        assertNull(parseRawTxResponse(JSONObject("""{"txid":"x"}"""), 1L))
    }

    @Test fun falls_back_to_time_when_blocktime_absent() {
        val entry = parseRawTxResponse(JSONObject("""{"hex":"aa","time":123}"""), 5L)!!
        assertEquals(123L, entry.blockTime)
    }
}
