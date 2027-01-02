package app.aroundtheblock.wallet.ui.navigation

import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.ui.onboarding.ADD_COMMIT_ROUTE
import app.aroundtheblock.wallet.ui.onboarding.ONBOARDING_ROUTE
import app.aroundtheblock.wallet.ui.onboarding.OnboardingMode
import app.aroundtheblock.wallet.ui.onboarding.onboardingRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic coverage for [shouldRouteToUnlock] — the decision that turns a
 * [WalletState.Locked] transition into a navigation to the "unlock" route.
 *
 * ## Why this gate exists
 *
 * `MainActivity.onStop()` calls `walletManager.lockUi()`, which flips the state to Locked
 * and — by design — keeps the native seed loaded so SyncService keeps syncing. But
 * `AppNavigation` computes its start destination ONCE, so on a warm resume of the same
 * Activity instance (launcher tap, Recents, returning from the Market browser) the
 * NavHost was still sitting on the wallet graph: balance, Send, Receive, Assets, the
 * DigiAsset send confirm, the foreign-seed sweep and Hub login were all reachable with no
 * PIN. Measured on the Note 8 (v4.0.75): HOME → 6 s → launcher tap → full Wallet screen.
 * A fresh instance (`am start -n` stacks a new Activity) DOES prompt — which is why casual
 * testing missed it.
 *
 * The routing itself lives in a `LaunchedEffect(walletState)` in AppNavigation; this
 * function is the part that can be proven on the JVM. Each guard below corresponds to a
 * flow that must NOT be bounced to the PIN screen.
 */
class LockGatePolicyTest {

    @Test
    fun `locked with a PIN on any wallet route routes to unlock`() {
        for (route in listOf("wallet", "send", "receive", "assets", "asset_send/abc",
                "settings", "settings_security", "recover_funds", "hub", "digistamp",
                "digiid_confirm/x", "node_pair_confirm/x", "qr_scanner", "transaction_detail/t")) {
            assertTrue(route, shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = route, walletStored = true))
        }
    }

    @Test
    fun `already on unlock never re-navigates`() {
        // Re-navigating onto "unlock" is the "double PIN prompt" the once-only start
        // destination was introduced to avoid.
        assertFalse(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = "unlock", walletStored = true))
    }

    @Test
    fun `unlocked or no wallet never routes`() {
        assertFalse(shouldRouteToUnlock(WalletState.Unlocked, hasPin = true, currentRoute = "wallet", walletStored = true))
        assertFalse(shouldRouteToUnlock(WalletState.NoWallet, hasPin = true, currentRoute = "onboarding", walletStored = true))
        assertFalse(shouldRouteToUnlock(WalletState.NoWallet, hasPin = false, currentRoute = "wallet", walletStored = true))
    }

    @Test
    fun `lost-PIN branch is left to pin_setup`() {
        // Locked && !hasPin is the lost-PIN path: startDestination routes it to pin_setup,
        // which restores the wallet from disk off the main thread. Sending it to "unlock"
        // would present a PIN prompt that no PIN can satisfy.
        assertFalse(shouldRouteToUnlock(WalletState.Locked, hasPin = false, currentRoute = "wallet", walletStored = true))
        assertFalse(shouldRouteToUnlock(WalletState.Locked, hasPin = false, currentRoute = "pin_setup", walletStored = true))
    }

    @Test
    fun `before the NavHost has a graph the start destination is authoritative`() {
        // currentRoute is null until NavHost sets its graph. Cold start already lands on
        // "unlock" via startDestination; navigating here would be a second prompt.
        assertFalse(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = null, walletStored = true))
    }

    @Test
    fun `a setup route over a stored wallet locked behind its PIN routes to unlock`() {
        // NAV-DEEPLINK: however a setup screen was reached, it never sets a new PIN or replaces the
        // seed of a stored wallet that is locked behind its PIN. Includes BACK from a finished create
        // flow to onboarding, and a lock on the biometric opt-in after the PIN was set.
        for (route in SETUP) {
            assertTrue(route, shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = route, walletStored = true))
        }
    }

    @Test
    fun `with no wallet stored the setup routes are never re-gated`() {
        // First run, after a wipe, and the owed wipe that ends with nothing left: the state can still
        // read Locked and the PIN store still answers "set" (review R1), but there is nothing to unlock,
        // and unlock would send the user straight back to onboarding.
        for (route in SETUP) {
            assertFalse(route, shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = route, walletStored = false))
        }
    }

    @Test
    fun `with no PIN the setup routes are never re-gated`() {
        // The lost-PIN branch, and a restore between storing the phrase and setting its PIN.
        for (route in SETUP) {
            assertFalse(route, shouldRouteToUnlock(WalletState.Locked, hasPin = false, currentRoute = route, walletStored = true))
        }
    }

    @Test
    fun `unlock and the store-unavailable screen are never re-gated`() {
        for (stored in listOf(true, false)) {
            assertFalse(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = "unlock", walletStored = stored))
            assertFalse(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = PIN_STORE_UNAVAILABLE_ROUTE, walletStored = stored))
        }
    }

    @Test
    fun `wallet routes are gated whatever the disk says`() {
        for (stored in listOf(true, false)) {
            assertTrue(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = "send", walletStored = stored))
        }
    }

    // PIN-LAYER: the phrase screen over a locked wallet is not pulled back to the PIN; PIN setup stays
    // there only while a phrase was proven in place of the PIN.
    @Test fun `a forgotten PIN's screens are left alone only while they may be`() {
        val locked = { route: String, proved: Boolean ->
            shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = route, walletStored = true) { proved }
        }
        assertFalse(locked("wallet_phrase?forgotten={forgotten}", false))
        assertFalse(locked(PIN_SETUP_PATTERN, true))
        assertTrue("PIN setup over a stored PIN with nothing proven", locked(PIN_SETUP_PATTERN, false))
        for (route in listOf("wallet", "send", "onboarding", "settings_security")) assertTrue(route, locked(route, true))
    }

    @Test fun `the wallet to open after the PIN survives the route`() {
        for (w in listOf(WalletToOpen("abc123", true), WalletToOpen("legacy", false))) assertEquals(w, WalletToOpen.decode(w.encode()))
        for (bad in listOf(null, "", "x", ":true", "a:maybe", "a:b:c")) assertNull(bad, WalletToOpen.decode(bad))
    }

    private companion object {
        val SETUP = listOf("onboarding", "seed_display/12", "seed_verify", "seed_passphrase",
            "mnemonic_input", "restore_source", "recovery_scan", "recovery_date", "pin_setup")
    }

    /**
     * A PIN of today's behaviour, green before and after the add flow landed: `add_wallet_commit`
     * is not a pre-wallet route, so a lock while a wallet is being added goes to unlock like any
     * wallet screen. It guards against a later edit adding the add routes to PRE_WALLET_ROUTES,
     * which would leave the add flow open on a locked app (F21).
     */
    @Test fun `a lock during an add routes to unlock`() {
        assertTrue(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = "add_wallet_commit", walletStored = true))
        assertTrue(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = ADD_COMMIT_ROUTE, walletStored = true))
        assertTrue(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = ONBOARDING_ROUTE, walletStored = true))
    }
}

/**
 * The wipe-after-N backstop reached through the spend gate: a wrong-PIN streak inside the
 * Send / sweep / Digi-ID PIN dialog wipes the wallet exactly as the unlock screen does, but
 * those screens hold no NavController — so the navigation to onboarding is driven from the
 * wallet state instead.
 */
class WipeRouteGatePolicyTest {

    @Test
    fun `a wiped wallet on any wallet route routes to onboarding`() {
        for (route in listOf("wallet", "send", "asset_send/abc", "recover_funds", "hub",
                "digiid_confirm/x", "node_pair_confirm/x", "settings_security")) {
            assertTrue(route, shouldRouteToOnboardingAfterWipe(WalletState.NoWallet, route))
        }
    }

    @Test
    fun `the onboarding graph itself is NoWallet by definition and never bounces`() {
        for (route in listOf("onboarding", "seed_display/12", "seed_verify", "seed_passphrase",
                "mnemonic_input", "restore_source", "recovery_scan", "recovery_date", "pin_setup", "unlock")) {
            assertFalse(route, shouldRouteToOnboardingAfterWipe(WalletState.NoWallet, route))
        }
    }

    @Test
    fun `no graph yet and non-NoWallet states never route`() {
        assertFalse(shouldRouteToOnboardingAfterWipe(WalletState.NoWallet, null))
        assertFalse(shouldRouteToOnboardingAfterWipe(WalletState.Locked, "wallet"))
        assertFalse(shouldRouteToOnboardingAfterWipe(WalletState.Unlocked, "wallet"))
    }

    // ── B230: return to the screen the lock interrupted ────────────────────────────────────

    @Test
    fun `a credential prompt from Recover funds returns there after the unlock`() {
        // Note 8 2026-09-23: the system credential activity stopped MainActivity, which locked;
        // after the PIN the user landed on wallet home and had to open Recover funds again.
        assertEquals("recover_funds", routeToResumeAfterUnlock("recover_funds"))
        for (route in listOf("settings_security", "settings_network",
                "settings_display", "settings_about", "settings_digiid", "settings_export")) {
            assertEquals(route, routeToResumeAfterUnlock(route))
        }
    }

    @Test
    fun `a lock on the recovery phrase returns to Security settings, never to the phrase`() {
        // BB-2026-10-08-dino: the unlock takes one factor, the phrase takes two.
        assertEquals("settings_security", routeToResumeAfterUnlock("settings_view_seed"))
    }

    @Test
    fun `routes with arguments, the wallet itself and the pre-wallet graph are not resumed`() {
        for (route in listOf(null, "wallet", "unlock", "onboarding", "pin_setup", "send",
                "asset_detail/{assetId}", "transaction_detail/{txid}", "digiid_confirm/{uri}",
                "node_pair_confirm/{uri}", "qr_scanner")) {
            assertNull(route.toString(), routeToResumeAfterUnlock(route))
        }
    }

    // ── 4.1.2 row 35: a Digi-ID link that meets the lock is kept through the unlock ───────────────

    @Test fun `a Digi-ID login interrupted by the lock is kept`() {
        val uri = "digiid://example.com/callback?x=abc123"
        org.junit.Assert.assertEquals(uri, digiIdLinkToKeep(DIGIID_CONFIRM_ROUTE, uri, usedUp = false, pending = null))
    }

    @Test fun `nothing is kept from any other screen or for anything but a digiid link`() {
        org.junit.Assert.assertNull(digiIdLinkToKeep("send", "digiid://example.com/callback?x=1", usedUp = false, pending = null))
        org.junit.Assert.assertNull(digiIdLinkToKeep(null, "digiid://example.com/callback?x=1", usedUp = false, pending = null))
        org.junit.Assert.assertNull(digiIdLinkToKeep(DIGIID_CONFIRM_ROUTE, "https://example.com/callback?x=1", usedUp = false, pending = null))
        org.junit.Assert.assertNull(digiIdLinkToKeep(DIGIID_CONFIRM_ROUTE, null, usedUp = false, pending = null))
    }

    /** DIGIID-403-WORDS: the site took or refused it, so opened again it could only fail. */
    @Test fun `a used-up Digi-ID login is not kept`() {
        assertNull(digiIdLinkToKeep(DIGIID_CONFIRM_ROUTE, "digiid://example.com/callback?x=1", usedUp = true, pending = null))
    }

    /** DIGIID-403-WORDS: the user came back through a new link; the one on screen must not replace it. */
    @Test fun `a login on screen never replaces a link that is already pending`() {
        for (usedUp in listOf(true, false)) {
            assertNull(digiIdLinkToKeep(DIGIID_CONFIRM_ROUTE, "digiid://example.com/callback?x=old", usedUp,
                pending = "digiid://example.com/callback?x=new"))
        }
    }

    @Test fun `the confirm screen itself is never reopened as a pattern`() {
        // Kept as the pending link instead: the route needs its argument.
        org.junit.Assert.assertNull(routeToResumeAfterUnlock(DIGIID_CONFIRM_ROUTE))
    }

    // ── 4.1.2 row 23: a PIN store that cannot be read is never "no PIN" ─────────────────────────

    @Test fun `a locked wallet whose PIN store did not open starts on the unavailable screen`() {
        org.junit.Assert.assertEquals(PIN_STORE_UNAVAILABLE_ROUTE,
            startDestinationFor(WalletState.Locked, storeAvailable = false) { error("must not be asked") }.route)
    }

    @Test fun `a PIN store that throws when asked is not read as no PIN`() {
        // Before: hasPin() throwing counted as false and sent a locked wallet to pin_setup, where
        // anyone holding the phone could set a new PIN.
        val d = startDestinationFor(WalletState.Locked, storeAvailable = true) { throw IllegalStateException("keyset") }
        org.junit.Assert.assertEquals(PIN_STORE_UNAVAILABLE_ROUTE, d.route)
        org.junit.Assert.assertFalse(d.restoreForLostPin)
    }

    @Test fun `the ordinary starts are unchanged`() {
        org.junit.Assert.assertEquals("unlock", startDestinationFor(WalletState.Locked, true) { true }.route)
        org.junit.Assert.assertEquals(
            onboardingRoute(OnboardingMode.FIRST_RUN),
            startDestinationFor(WalletState.NoWallet, false) { error("no") }.route,
        )
    }

    /** Review of the repairs: with the store unreadable the lock counts a PIN as set (R10), so the store-unavailable
     *  screen must not count as a wallet screen -- routed to unlock, whose PIN reads throw, it crashed every launch. */
    @Test fun `the store-unavailable screen is never routed to unlock`() {
        assertFalse(
            "a Locked wallet on the store-unavailable screen was routed to unlock",
            shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = PIN_STORE_UNAVAILABLE_ROUTE, walletStored = true),
        )
    }

    // ── LOST-PIN-PHRASE-FIRST ────────────────────────────────────────────────────────────────────

    @Test fun `a locked wallet with no PIN starts on the phrase, never pin_setup`() {
        val d = startDestinationFor(WalletState.Locked, true) { false }
        org.junit.Assert.assertEquals(StartDecision(LOST_PIN_PHRASE_ROUTE, false), d)
    }

    @Test fun `an unlocked wallet with no PIN and no proof starts on the phrase`() {
        org.junit.Assert.assertEquals(LOST_PIN_PHRASE_ROUTE, startDestinationFor(WalletState.Unlocked, true) { false }.route)
    }

    @Test fun `a selected network with no wallet beside another network's record starts on the phrase`() {
        val d = startDestinationFor(WalletState.NoWallet, true, anyRecord = true) { false }
        org.junit.Assert.assertEquals(LOST_PIN_PHRASE_ROUTE, d.route)
    }

    @Test fun `the process mark for that record starts on pin_setup, as before`() {
        org.junit.Assert.assertEquals(
            StartDecision(pinSetupRoute(pinOnly = false), true),
            startDestinationFor(WalletState.Locked, true, markHonoured = { true }) { false },
        )
        org.junit.Assert.assertEquals(
            StartDecision(pinSetupRoute(pinOnly = true), false),
            startDestinationFor(WalletState.NoWallet, true, anyRecord = true, markHonoured = { true }) { false },
        )
    }

    @Test fun `a mark that is not honoured (another record, or one whose identity changed) starts on the phrase`() {
        org.junit.Assert.assertEquals(LOST_PIN_PHRASE_ROUTE, startDestinationFor(WalletState.Locked, true, markHonoured = { false }) { false }.route)
        org.junit.Assert.assertEquals(LOST_PIN_PHRASE_ROUTE, startDestinationFor(WalletState.Locked, true, markHonoured = { throw IllegalStateException() }) { false }.route)
    }

    /** Lockout cannot be bypassed: with a PIN set, neither the phrase nor PIN setup is ever the start. */
    @Test fun `a stored PIN always starts on unlock, whatever the mark`() {
        org.junit.Assert.assertEquals("unlock", startDestinationFor(WalletState.Locked, true, markHonoured = { true }) { true }.route)
        org.junit.Assert.assertEquals(
            onboardingRoute(OnboardingMode.FIRST_RUN),
            startDestinationFor(WalletState.NoWallet, true, anyRecord = true, markHonoured = { true }) { true }.route,
        )
    }

    @Test fun `a record beside an unreadable store is never no PIN`() {
        org.junit.Assert.assertEquals(PIN_STORE_UNAVAILABLE_ROUTE,
            startDestinationFor(WalletState.NoWallet, false, anyRecord = true) { error("must not be asked") }.route)
    }

    @Test fun `with no record anywhere the first run is unchanged`() {
        org.junit.Assert.assertEquals(onboardingRoute(OnboardingMode.FIRST_RUN),
            startDestinationFor(WalletState.NoWallet, true, anyRecord = false) { error("must not be asked") }.route)
    }

    @Test fun `the phrase screen is never routed to unlock and is a setup route`() {
        assertFalse(shouldRouteToUnlock(WalletState.Locked, hasPin = false, currentRoute = LOST_PIN_PHRASE_ROUTE, walletStored = true))
        // Once a PIN is stored over a stored wallet, a setup route is re-gated to unlock.
        assertTrue(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = LOST_PIN_PHRASE_ROUTE, walletStored = true))
    }

    @Test fun `a tab route under Locked with no PIN goes back to the phrase`() {
        for (route in listOf("wallet", "send", "settings", "settings_view_seed", "digiid")) {
            assertTrue(route, shouldRouteToLostPinPhrase(WalletState.Locked, hasPin = false, currentRoute = route, phraseOwed = true))
        }
        assertFalse(shouldRouteToLostPinPhrase(WalletState.Locked, hasPin = false, currentRoute = LOST_PIN_PHRASE_ROUTE, phraseOwed = true))
        assertFalse(shouldRouteToLostPinPhrase(WalletState.Locked, hasPin = false, currentRoute = "pin_setup?pinOnly={pinOnly}", phraseOwed = true))
        assertFalse(shouldRouteToLostPinPhrase(WalletState.Locked, hasPin = true, currentRoute = "wallet", phraseOwed = true))
        assertFalse(shouldRouteToLostPinPhrase(WalletState.Locked, hasPin = false, currentRoute = "wallet", phraseOwed = false))
        assertFalse(shouldRouteToLostPinPhrase(WalletState.Unlocked, hasPin = false, currentRoute = "wallet", phraseOwed = true))
        assertFalse(shouldRouteToLostPinPhrase(WalletState.Locked, hasPin = false, currentRoute = null, phraseOwed = true))
    }
}
