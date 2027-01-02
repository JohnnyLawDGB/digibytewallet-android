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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * KOMODO-PHRASE: one address can hold thousands of coins, and the lookup answers all of them with every parent
 * transaction. The client reads such an answer whole, or reads nothing: never a part of it.
 */
class BigReconcileAnswerTest {

    @Before fun quiet() = ScriptedServer.silenceLog()
    @After fun tearDown() = unmockkAll()

    private fun node(answer: ScriptedServer.Answer): DgbNodeClient {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getBoolean(any(), any()) } returns false
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.applicationContext } returns context
        return DgbNodeClient(context, ScriptedServer { answer }.client())
    }

    /** [coins] coins on one address, each with a parent of its own, [hexChars] of parents' hex in all. */
    private fun answer(coins: Int, hexChars: Int): String = buildString(hexChars + coins * 400) {
        val each = hexChars / coins / 2 * 2
        append("""{"utxos":[""")
        for (i in 0 until coins) {
            if (i > 0) append(',')
            append("""{"txid":"${"%064x".format(i + 1)}","vout":0,"amountSatoshi":${260_000L + i},"address":"D1","height":${i + 1},"scriptPubKey":"76a914${"41".repeat(20)}88ac"}""")
        }
        append("""],"rawTxs":{""")
        for (i in 0 until coins) {
            if (i > 0) append(',')
            append("\"${"%064x".format(i + 1)}\":{\"hex\":\"")
            repeat(each / 2) { append("ab") }
            append("\",\"height\":${i + 1},\"time\":1}")
        }
        append("""},"height":24000000}""")
    }

    @Test fun `1,612 coins with 14 MiB of parents are read whole`() = runBlocking {
        check(1_612, 14_840_000)
    }

    @Test fun `5,000 coins at the server's own limit of 28 MiB are read whole`() = runBlocking {
        check(5_000, 26_500_000)
    }

    private suspend fun check(coins: Int, hexChars: Int) {
        val body = answer(coins, hexChars)
        val read = node(ScriptedServer.Answer(200, body)).reconcileAnswer(listOf("D1")) as NodeAnswer.Read
        assertEquals(coins, read.value.utxos.size)
        assertEquals(coins, read.value.rawTxs.size)
        assertEquals((0 until coins).sumOf { 260_000L + it }, read.value.utxos.sumOf { it.amountSatoshi })
        assertTrue(read.value.utxos.all { it.txid in read.value.rawTxs })
    }

    @Test fun `an answer cut short, or over the cap, is no answer`() = runBlocking {
        val body = answer(2_000, 4_000_000)
        assertEquals(NodeAnswer.Failed, node(ScriptedServer.Answer(200, body.dropLast(3))).reconcileAnswer(listOf("D1")))
        assertEquals(NodeAnswer.Failed, node(ScriptedServer.Answer(200, body.take(body.length / 2))).reconcileAnswer(listOf("D1")))
        val over = answer(1_000, DgbNodeClient.RECONCILE_BODY_BYTES.toInt() + 2_000)
        assertEquals(NodeAnswer.Failed, node(ScriptedServer.Answer(200, over)).reconcileAnswer(listOf("D1")))
    }

    /** What the recovery scan is told: the server's 413 is its size, every other refusal a failure. */
    @Test fun `the recovery's own source passes the refusal for size on`() = runBlocking {
        fun source(code: Int) = app.aroundtheblock.wallet.core.recovery.ReconcileBackendUtxoSource(
            node(ScriptedServer.Answer(code, """{"error":"x","code":"TOO_LARGE_TO_RECOVER"}""")))
        assertEquals(NodeAnswer.TooLarge, source(413).fetchUtxosAnswer(listOf("D1")))
        for (code in listOf(429, 503, 504)) assertEquals(NodeAnswer.Failed, source(code).fetchUtxosAnswer(listOf("D1")))
    }

    /** The caps and the client's time-outs leave room for what the server may send (28 MiB, 80 s). */
    @Test fun `the client waits longer and takes more than the server's limits`() {
        assertTrue(DgbNodeClient.RECONCILE_BODY_BYTES > 28L * 1024 * 1024)
        val source = java.io.File("src/main/java/app/aroundtheblock/wallet/core/reconcile/DgbNodeClient.kt").readText()
        assertEquals(2, Regex("""\.readTimeout\(90, TimeUnit\.SECONDS\)""").findAll(source).count())
        assertEquals(2, Regex("""\.callTimeout\(120, TimeUnit\.SECONDS\)""").findAll(source).count())
    }
}
