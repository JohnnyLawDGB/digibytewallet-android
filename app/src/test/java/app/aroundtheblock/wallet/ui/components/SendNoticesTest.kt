package app.aroundtheblock.wallet.ui.components

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.SendMarks.Kind
import app.aroundtheblock.wallet.core.send.SendMarks.Mark
import app.aroundtheblock.wallet.core.send.SendMarks.What
import app.aroundtheblock.wallet.core.send.SendNotice
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TX-QUEUE PR 5 (design 5.7): the notices before a send, in words, and that no prompt opens before them. */
class SendNoticesTest {

    private val context = mockk<Context> {
        every { getString(any()) } answers { "s${firstArg<Int>()}" }
        every { getString(any(), *anyVararg()) } answers { "s${firstArg<Int>()}:" + secondArg<Array<Any>>().joinToString("/") }
    }
    private val payee = "dgb1q0123456789abcdefghijklmnopqrstuvwxyz"
    private fun mark(what: What, sats: Long = 0L, to: String = payee) = Mark(Kind.NOTE, "a".repeat(64), what, sats, to)

    @Test fun `the amount is exact, and a token is named without one`() {
        assertEquals("50 DGB", sentWhat(mark(What.DGB, 5_000_000_000L)))
        assertEquals("0.00000001 DGB", sentWhat(mark(What.DGB, 1L)))
        assertEquals("DigiDollar", sentWhat(mark(What.DIGIDOLLAR)))
        assertEquals("DigiAsset", sentWhat(mark(What.ASSET)))
        assertNull(sentWhat(mark(What.DGB, 0L)))
        assertNull(sentWhat(mark(What.UNKNOWN)))
    }

    @Test fun `each notice has its own words, and one that cannot name the payee does not try`() {
        val known = mark(What.DGB, 5_000_000_000L)
        val named = "50 DGB/dgb1q01234\u2026uvwxyz"
        assertEquals("s${R.string.send_notice_missing}:$named", sendNoticeText(context, SendNotice.Missing(known)))
        assertEquals("s${R.string.send_notice_removed}:$named", sendNoticeText(context, SendNotice.Removed(known)))
        assertEquals("s${R.string.send_notice_looking}:$named", sendNoticeText(context, SendNotice.Missing(known), rebuilding = true))
        for (m in listOf(mark(What.UNKNOWN), mark(What.ASSET, to = ""))) {
            assertEquals("s${R.string.send_notice_missing_unnamed}", sendNoticeText(context, SendNotice.Missing(m)))
            assertEquals("s${R.string.send_notice_removed_unnamed}", sendNoticeText(context, SendNotice.Removed(m)))
        }
        assertEquals("s${R.string.send_notice_restored}", sendNoticeText(context, SendNotice.Restored))
        assertEquals("s${R.string.send_notice_unreadable}", sendNoticeText(context, SendNotice.Unreadable))
    }

    @Test fun `a transfer into this wallet does not send the user to ask another person`() {
        val self = mark(What.DGB, 1L).copy(toSelf = true)
        assertEquals("s${R.string.send_notice_missing_self}", sendNoticeText(context, SendNotice.Missing(self)))
        assertEquals("s${R.string.send_notice_removed_self}", sendNoticeText(context, SendNotice.Removed(self)))
    }

    private val owed = listOf(SendNotice.Restored, SendNotice.Missing(mark(What.UNKNOWN)), SendNotice.Unreadable)

    /** The real entry of every spend over a view model that owes [notices]. [answer] is what the user does. */
    private fun spend(notices: List<SendNotice>, answer: (NoticeRequest) -> Unit): Triple<Boolean, Int, List<SendNotice>> = runBlocking {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        try {
            var prompts = 0
            val told = mutableListOf<SendNotice>()
            val vm = mockk<AuthGateViewModel>()
            every { vm.spendMayStart(any()) } returns true
            coEvery { vm.sendNotices() } returns notices
            coEvery { vm.understoodSendNotices(any()) } answers { told += firstArg<List<SendNotice>>() }
            every { vm.hasPin() } answers { prompts++; false }   // asked by the prompt, and by nothing before it
            val auth = SpendAuth(vm)
            val job = async { auth.authorizeSpend(null, "t", "s") }
            yield()
            if (notices.isNotEmpty()) {
                assertEquals("the prompt opened before the user answered", 0, prompts)
                val request = auth.noticeStep.pending!!
                assertEquals("every notice is shown, in order", notices.map { sendNoticeText(context, it) }, request.texts(context))
                answer(request)
            }
            job.await()
            assertNull(auth.noticeStep.pending)
            Triple(prompts > 0, prompts, told)
        } finally { unmockkStatic(Log::class) }
    }

    @Test fun `the prompt opens only when every notice was understood`() {
        assertEquals(Triple(true, 1, owed), spend(owed) { it.understood() })
        assertEquals("with nothing owed there is nothing to ask", Triple(true, 1, emptyList<SendNotice>()), spend(emptyList()) {})
    }

    @Test fun `each kind of notice is asked about when it is the only one`() {
        for (one in listOf(SendNotice.Restored, SendNotice.Unreadable, SendNotice.Missing(mark(What.UNKNOWN)), SendNotice.Removed(mark(What.UNKNOWN)))) {
            assertEquals(Triple(false, 0, emptyList<SendNotice>()), spend(listOf(one)) { it.dismiss() })
            assertEquals(Triple(true, 1, listOf(one)), spend(listOf(one)) { it.understood() })
        }
    }

    @Test fun `a swipe away or cancel stops the send and acknowledges nothing`() {
        assertEquals(Triple(false, 0, emptyList<SendNotice>()), spend(owed) { it.dismiss() })
        assertEquals("a late tap does not count", Triple(false, 0, emptyList<SendNotice>()), spend(owed) { it.dismiss(); it.understood() })
    }

    @Test fun `a second send dismisses the first one's notices`() = runBlocking {
        val step = SendNoticeStep()
        val first = async { step.pass({ owed }, {}) }; yield()
        val second = async { step.pass({ owed }, {}) }; yield()
        step.pending!!.understood()
        assertEquals(false to true, first.await() to second.await())
    }

    /** The view model reads what the stores owe: a wallet with a record it does not hold (no bridge on the JVM). */
    @Test fun `the notices are read from the wallet's own stores`() = runBlocking {
        ActiveWallet.resetForTest()
        val txid = "a".repeat(64)
        fun prefs(held: Map<String, Any?>) = mockk<SharedPreferences>(relaxed = true) {
            every { all } returns HashMap(held)
            every { contains(any()) } answers { firstArg<String>() in held }
            every { getString(any(), any()) } answers { held[firstArg()] as? String ?: secondArg() }
            every { getLong(any(), any()) } answers { held[firstArg()] as? Long ?: secondArg() }
            every { getBoolean(any(), any()) } answers { held[firstArg()] as? Boolean ?: secondArg() }
            every { getStringSet(any(), any()) } returns emptySet()
        }
        val stores = mapOf(
            "dgb_wallet_seed" to prefs(mapOf("seed_fingerprint_v2" to "me")),
            "dgb_outgoing_tx" to prefs(mapOf("$txid.sent" to 5L, "$txid.to" to "dgb1qa", "$txid.testnet" to false)),
        )
        val app = mockk<Context>(relaxed = true)
        every { app.applicationContext } returns app
        every { app.getSharedPreferences(any(), any()) } answers { stores[firstArg()] ?: prefs(emptyMap()) }
        try {
            val vm = AuthGateViewModel(app, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
            assertEquals(listOf(txid), vm.sendNotices().map { (it as SendNotice.Missing).send.txid })
        } finally { ActiveWallet.resetForTest() }
    }

    /** What a JVM test cannot drive: the composables' own lines. */
    @Test fun `the dialog's buttons, and the screens that say more`() {
        val ui = File("src/main/java/app/aroundtheblock/wallet/ui")
        val code = KotlinSourceGate.of(File(ui, "components/SendNotices.kt").readText()).code
        assertTrue("onDismissRequest = request::dismiss," in code)
        assertEquals("only the one button says understood", 1, code.split("request::understood").size - 1)
        assertTrue("texts = request.texts(context)," in code)
        // PR 6 review: the notices are taken in the sensitive dialog (own window, no screenshots, obscured touches refused).
        assertTrue("SensitiveChoiceDialog(" in code)
        val auth = KotlinSourceGate.of(File(ui, "components/SpendAuth.kt").readText()).code
        assertTrue("noticeStep.pending?.let { SendNoticesDialog(it) }" in auth)
        // The card is cleared by its own button, never by "I understand" before a send.
        assertTrue("SendNotices.clearCard(" in code); assertTrue("clearCard" !in auth)
        assertTrue("R.string.restore_unconfirmed_notice" in File(ui, "onboarding/RecoveryDateScreen.kt").readText())
        val reconcile = File(ui, "settings/ReconcileScreen.kt").readText()
        assertTrue("R.string.reconcile_stuck_not_stopped" in reconcile)
        // "No stuck sends" only when the list was read and none was left behind.
        assertTrue(Regex("if \\(result\\.unreadable\\)\\s+context\\.getString\\(R\\.string\\.reconcile_stuck_unreadable\\)").containsMatchIn(reconcile))
        assertTrue("if (result.notRemoved > 0) R.string.reconcile_stuck_not_removed else R.string.reconcile_stuck_none" in reconcile)
        assertTrue("SendNoticesCard(" in File(ui, "wallet/WalletScreen.kt").readText())
    }
}
