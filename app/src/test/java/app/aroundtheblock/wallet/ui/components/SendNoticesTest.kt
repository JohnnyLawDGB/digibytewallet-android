package app.aroundtheblock.wallet.ui.components

import android.content.Context
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.send.SendMarks.Kind
import app.aroundtheblock.wallet.core.send.SendMarks.Mark
import app.aroundtheblock.wallet.core.send.SendMarks.What
import app.aroundtheblock.wallet.core.send.SendNotice
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import io.mockk.every
import io.mockk.mockk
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

    /** `authorizeSpend` is the one entry of every spend (AccountScanSpendEntryTest): the notices stand in it. */
    @Test fun `no spend reaches its prompt past a notice that was not acknowledged`() {
        val gate = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/ui/components/SpendAuth.kt").readText())
        val entry = gate.code.substring(gate.range("suspend fun authorizeSpend(", "\n    }\n")!!)
        val read = entry.indexOf("val notices = vm.sendNotices()")
        val refused = entry.indexOf("if (!awaitNotices(notices)) return false")
        val prompt = entry.indexOf("return authorize(activity, title, subtitle)")
        assertTrue("$entry", read in 0 until refused && refused < prompt)
        assertEquals("a cancel or a swipe away is not an acknowledgement", 1, gate.code.split("onCancel = { asked.outcome.complete(false) }").size - 1)
        // The screens that can say so before a restore and beside a removal do.
        val ui = File("src/main/java/app/aroundtheblock/wallet/ui")
        assertTrue("R.string.restore_unconfirmed_notice" in File(ui, "onboarding/RecoveryDateScreen.kt").readText())
        assertTrue("R.string.reconcile_stuck_not_stopped" in File(ui, "settings/ReconcileScreen.kt").readText())
        assertTrue("SendNoticesCard(" in File(ui, "wallet/WalletScreen.kt").readText())
    }
}
