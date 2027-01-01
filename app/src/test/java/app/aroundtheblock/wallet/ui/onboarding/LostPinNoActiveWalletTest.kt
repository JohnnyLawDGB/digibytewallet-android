package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.WalletSwitcher
import app.aroundtheblock.wallet.core.security.LostPinOutcome
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * LOST-PIN-PHRASE-FIRST, the screen wiring of 4c and of the switch (design §6, `LostPinNoActiveWalletTest`
 * and the screen half of `LostPinOtherWalletUnreadableTest`). The decisions themselves are proved in
 * core (`LostPinRecoveryTest`, `LostPinPhraseCheckTest`); this pins that the screens act on them.
 *
 * 4c: the phrase matched a wallet of the other network and the selected one holds none. `pin_setup` in
 * PIN-only mode stores the PIN, creates nothing, never shows `pin_err_wallet`, and goes to that
 * network's first-run onboarding, which sets no PIN now that one is stored (INT-2026-11-19-B,
 * `OnboardingKeepsPinTest`).
 */
class LostPinNoActiveWalletTest {

    private val screen = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/ui/onboarding/PinSetupScreen.kt").readText())

    @Test fun `PIN-only mode never refuses the PIN over the wallet's state`() {
        for (stored in listOf(true, false)) for (ready in listOf(true, false)) {
            assertFalse("pinOnly stored=$stored ready=$ready", pinStoreRefused(pinOnly = true, hasSavedWallet = stored, walletReady = ready))
        }
    }

    @Test fun `outside PIN-only mode a stored wallet that is not open refuses the PIN`() {
        assertTrue(pinStoreRefused(pinOnly = false, hasSavedWallet = true, walletReady = false))
        assertFalse(pinStoreRefused(pinOnly = false, hasSavedWallet = true, walletReady = true))
        assertFalse(pinStoreRefused(pinOnly = false, hasSavedWallet = false, walletReady = false))
    }

    @Test fun `the PIN confirm asks the refusal with the route's pinOnly`() {
        val asks = screen.calls("pinStoreRefused")
        assertEquals("PIN setup no longer asks whether the PIN is refused", 1, asks.size)
        assertEquals("pinOnly", asks.single().arguments.first())
        val guarded = screen.guardedBy(asks.single()) ?: error("the refusal guards nothing")
        val shown = screen.code.substring(guarded)
        assertTrue("the refusal does not show pin_err_wallet", "walletFailedMsg" in shown)
        val save = screen.calls("viewModel.setPin")
        assertEquals(1, save.size)
        assertFalse("the PIN is stored inside the refusal", save.single().range.first in guarded)
    }

    /** In PIN-only mode what follows the PIN is the first-run onboarding, and nothing is created. */
    @Test fun `PIN-only mode goes to onboarding before any wallet is created`() {
        val branches = screen.branchesOn("pinOnly")
        assertEquals("PIN setup no longer branches on pinOnly", 1, branches.size)
        val branch = branches.single()
        val body = screen.code.substring(branch)
        assertTrue("PIN-only mode does not go where afterPinOnly says: $body", "afterPinOnly(openAfter, viewModel::openWallet)" in body)
        assertEquals(onboardingRoute(OnboardingMode.FIRST_RUN), afterPinOnly(null) { error("nothing to open") })
        assertTrue("PIN-only mode falls through to the wallet creation", Regex("""return@createThenGoOn\s*\}\s*$""").containsMatchIn(body))
        val creates = screen.calls("viewModel.createWallet")
        assertEquals(1, creates.size)
        assertTrue("the wallet is created before the PIN-only branch", creates.single().range.first > branch.last)
        assertFalse("PIN-only mode creates a wallet", "createWallet" in body || "recoverWallet" in body)
    }

    // ── LostPinOtherWalletUnreadable, the screen half: a switch that did not happen says so ─────

    @Test fun `a switch that restarts shows nothing, any other answer says the wallet could not be read`() {
        val switch = LostPinOutcome.SwitchTo("w1")
        assertEquals(switch, afterSwitch(switch, WalletSwitcher.Result.RESTARTING))
        for (r in listOf(WalletSwitcher.Result.ALREADY_ACTIVE, WalletSwitcher.Result.UNKNOWN_WALLET, WalletSwitcher.Result.NOT_SAVED, null)) {
            assertEquals("$r", LostPinOutcome.ActiveUnreadable, afterSwitch(switch, r))
        }
    }

    @Test fun `the phrase screen's ViewModel acts on the switcher's answer`() {
        val vm = File("src/main/java/app/aroundtheblock/wallet/ui/onboarding/LostPinPhraseViewModel.kt").readText()
        assertTrue("the switch's answer is dropped", Regex("""afterSwitch\(\s*outcome\s*,\s*runCatching\s*\{\s*switcher\.switchTo\(""").containsMatchIn(vm))
    }
}
