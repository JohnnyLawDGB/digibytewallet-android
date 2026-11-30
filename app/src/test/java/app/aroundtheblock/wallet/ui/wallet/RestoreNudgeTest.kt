package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The "restored, but no funds found?" card: shown to a restored wallet that has synced and holds
 * nothing, to no other wallet, and never again once dismissed or once the wallet has shown funds.
 * And it only offers the other-formats check: no code of the card starts it.
 */
class RestoreNudgeTest {

    private fun decide(
        restored: Boolean = true,
        synced: Boolean = true,
        walletLoaded: Boolean = true,
        transactionCount: Int = 0,
        balanceSat: Long = 0L,
        digiDollarCents: Long = 0L,
        closed: Boolean = false,
    ) = RestoreNudge.of(restored, synced, walletLoaded, transactionCount, balanceSat, digiDollarCents, closed)

    @Test fun `a restored wallet that synced and holds nothing is shown the card`() {
        assertEquals(RestoreNudge.SHOW, decide())
    }

    @Test fun `a created wallet never sees it`() {
        assertEquals(RestoreNudge.CLOSED, decide(restored = false))
    }

    @Test fun `not before the wallet's own sync has finished`() {
        assertEquals(RestoreNudge.HIDE, decide(synced = false))
    }

    @Test fun `not while the native wallet is not loaded, whose zero counts say nothing`() {
        assertEquals(RestoreNudge.HIDE, decide(walletLoaded = false))
        // And an unloaded wallet's zeros do not close the card either way.
        assertEquals(RestoreNudge.HIDE, decide(walletLoaded = false, synced = false))
    }

    @Test fun `a dismissed card stays away`() {
        assertEquals(RestoreNudge.CLOSED, decide(closed = true))
    }

    @Test fun `a wallet that shows a transaction closes the card for good`() {
        assertEquals(RestoreNudge.CLOSED, decide(transactionCount = 1))
        // Also one that was spent back to nothing, and one found before the sync finished.
        assertEquals(RestoreNudge.CLOSED, decide(transactionCount = 2, balanceSat = 0L))
        assertEquals(RestoreNudge.CLOSED, decide(transactionCount = 1, synced = false))
    }

    @Test fun `a balance of either kind closes it for good`() {
        assertEquals(RestoreNudge.CLOSED, decide(balanceSat = 1L))
        assertEquals(RestoreNudge.CLOSED, decide(digiDollarCents = 100L))
    }

    @Test fun `once closed, an empty wallet does not bring it back`() {
        // The ViewModel stores CLOSED; the next decision reads it back as closed.
        val afterFunds = decide(transactionCount = 1)
        assertEquals(RestoreNudge.CLOSED, afterFunds)
        assertEquals(RestoreNudge.CLOSED, decide(transactionCount = 0, closed = afterFunds == RestoreNudge.CLOSED))
    }

    // ── Wiring and the privacy rule (source gates: no Compose harness in this repo) ──

    private val main = File("src/main/java/app/aroundtheblock/wallet")
    private val viewModel = KotlinSourceGate.of(File(main, "ui/wallet/WalletViewModel.kt").readText())
    private val screen = KotlinSourceGate.of(File(main, "ui/wallet/WalletScreen.kt").readText())

    @Test fun `the wallet screen shows one card, from the ViewModel's decision`() {
        assertEquals(1, viewModel.calls("RestoreNudge.of").size)
        assertEquals(1, screen.calls("RestoreNudgeBanner").size)
        val banner = screen.calls("RestoreNudgeBanner").single()
        assertEquals("onNavigateRecoverFunds", banner.named["onCheck"])
        assertEquals("viewModel::dismissRestoreNudge", banner.named["onDismiss"])
    }

    /** The check sends the phrase's derived addresses to the lookup service: only the user starts it. */
    @Test fun `nothing on the wallet screen or in its ViewModel runs the other-formats check`() {
        val policy = KotlinSourceGate.of(File(main, "ui/wallet/RestoreNudge.kt").readText())
        for ((name, source) in listOf("WalletViewModel" to viewModel, "WalletScreen" to screen, "RestoreNudge" to policy)) {
            for (word in listOf("RecoveryScanService", "scanFromSeed", "RecoverFundsViewModel", "classifyForeign", "runRecoveryScan")) {
                assertFalse("$name reaches the other-formats check ($word)", source.code.contains(word))
            }
        }
    }

    @Test fun `every language names Securus and keeps the disclosure, on the card and on the restore screen`() {
        val files = File("src/main/res").listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!
            .map { File(it, "strings_wallet.xml") }.filter { it.isFile && it.readText().contains("restore_other_body") }
        assertTrue("expected every supported language, saw ${files.size}", files.size >= 13)
        for (file in files) {
            val text = file.readText()
            for (key in listOf("restore_other_body", "restore_nudge_body")) {
                val value = Regex("""<string name="$key">([^<]*)</string>""").find(text)?.groupValues?.get(1)
                    ?: error("${file.parentFile.name}: no $key")
                assertTrue("${file.parentFile.name}/$key does not name Securus", value.contains("Securus"))
                assertTrue("${file.parentFile.name}/$key lost the disclosure", value.contains("DigiScope") && value.contains("api.digiscope.me"))
            }
        }
    }
}
