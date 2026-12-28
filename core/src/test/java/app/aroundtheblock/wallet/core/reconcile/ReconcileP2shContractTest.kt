package app.aroundtheblock.wallet.core.reconcile

import android.util.Log
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.wipeTestContext
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * NATIVE-FOREIGN-FAMILIES task P4-6: with the account trees on, "Scan for missing funds" sends the
 * wallet's `S…` (BIP49, P2SH-P2WPKH) addresses with the others, in the same batch.
 *
 * The answers below are the live endpoint's, recorded on 2026-12-05 with one request each for the
 * public test address [P2SH] (`POST https://api.digiscope.me/api/wallet/reconcile` and
 * `POST …/rpc/address-history`, body `{"addresses":["SZZTyPZE…"]}`): HTTP 200 both times. Before the
 * backend's address allowlist learned `S…` the reconcile answered HTTP 400 `invalid address` and
 * failed the whole batch (docs/RESTORE-VERIFICATION.md, Run H). This test replays those recorded
 * answers: it fails when the client drops or splits off `S…` addresses, or cannot read the answer.
 * It does not ask the server, so it cannot see the server change; a device run or a new manual
 * request can.
 */
class ReconcileP2shContractTest {

    @get:Rule val tmp = TemporaryFolder()

    private val ctx by lazy { wipeTestContext(InMemoryPrefsFactory(), tmp.root) }

    @Before fun setUp() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    private companion object {
        const val P2SH = "SZZTyPZELUMDbvo2mrjRfjmKCsjsWYQcU3"
        const val RECORDED_RECONCILE = """{"utxos":[],"rawTxs":{},"height":24682940}"""
        const val RECORDED_HISTORY = """{"transactions":[],"addressCount":1,"txCount":0}"""
    }

    /** Answers each route with its recorded body and keeps every request's path and addresses. */
    private fun recorded(seen: MutableList<Pair<String, List<String>>>) = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val req = chain.request()
        val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
        val arr = JSONObject(body).getJSONArray("addresses")
        seen += req.url.encodedPath to List(arr.length()) { arr.getString(it) }
        // The history answer was recorded for one address; the server counts the addresses it looked
        // at (`addressCount`), and the client reads a count short of what it sent as no answer
        // (DS-FAIL-NOT-EMPTY). So the replay carries the count of this request, as the server would.
        val answer = if (req.url.encodedPath.endsWith("/wallet/reconcile")) RECORDED_RECONCILE
            else RECORDED_HISTORY.replace("\"addressCount\":1", "\"addressCount\":${arr.length()}")
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(answer.toResponseBody("application/json".toMediaType())).build()
    }).build()

    private val walletAddresses = listOf(
        "dgb1qxyz0000000000000000000000000000000000",
        "D8Lh2ryQ5n7tBNkUkB6SG8DsgEQ8Lyyo8H",
        P2SH,
    )

    @Test fun `an S address goes in the same reconcile batch and its recorded answer reads as an answer`() {
        val seen = mutableListOf<Pair<String, List<String>>>()
        val node = DgbNodeClient.digiScopeOnly(ctx, recorded(seen))
        val answer = runBlocking { node.reconcileAddresses(distinctAddresses(walletAddresses)) }
        assertNotNull("the recorded answer read as a failure", answer)
        assertEquals(0, answer!!.utxos.size)
        assertEquals(24_682_940L, answer.chainHeight)
        assertEquals(1, seen.size)
        assertTrue(seen.single().first.endsWith("/api/wallet/reconcile"))
        assertEquals(walletAddresses, seen.single().second)
    }

    @Test fun `the history pass sends the S address too, and its recorded answer reads as an answer`() {
        val seen = mutableListOf<Pair<String, List<String>>>()
        val node = DgbNodeClient.digiScopeOnly(ctx, recorded(seen))
        val history = runBlocking { node.addressHistoryBatch(distinctAddresses(walletAddresses)) }
        assertNotNull(history)
        assertEquals(0, history!!.transactions.size)
        assertTrue("the replay's count matches what was sent", history.complete)
        assertEquals(walletAddresses, seen.single().second)
    }
}
