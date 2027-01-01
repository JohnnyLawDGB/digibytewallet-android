package app.aroundtheblock.wallet.ui.navigation

import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.ui.onboarding.OnboardingMode
import app.aroundtheblock.wallet.ui.onboarding.RESTORE_SOURCE_ROUTE
import app.aroundtheblock.wallet.ui.onboarding.onboardingRoute

/**
 * Routes that belong to the onboarding / first-unlock graph. "unlock" and the store-unavailable
 * screen are never re-gated; the setup routes among them are re-gated when a wallet is stored
 * ([SETUP_ROUTES]).
 */
private val PRE_WALLET_ROUTES = setOf(
    "onboarding", "seed_display", "seed_verify", "seed_passphrase", "mnemonic_input",
    "recovery_scan", "recovery_date", "pin_setup", "unlock",
    // COINOMI-DIGIID-APP U1: the restore's question, a restore step like the two above.
    RESTORE_SOURCE_ROUTE,
    // LOST-PIN-PHRASE-FIRST: the phrase screen of a wallet record with no PIN (a setup route).
    LOST_PIN_PHRASE_ROUTE,
    // PIN-LAYER: a wallet's phrase asked for from the unlock screen, over a locked wallet with a PIN.
    WALLET_PHRASE_ROUTE,
    // Shows no wallet, and with the store unreadable the lock counts a PIN as set (pinAssumedForLock): re-gated
    // to unlock, whose PIN reads throw on that store, it crashed every launch (4.1.2 row 23).
    PIN_STORE_UNAVAILABLE_ROUTE,
)

/**
 * The setup routes: onboarding, restore and PIN setup. Over a locked wallet that has a PIN, one is
 * allowed only while no wallet is stored. The app opens them only with no wallet (first run, after a
 * wipe; a restore stores its PIN before its record, RESTORE-PIN-FIRST) or with no PIN (the lost-PIN
 * branch). So a setup screen never
 * changes the PIN or the seed of a stored wallet that is locked behind its PIN, however it was reached
 * (NAV-DEEPLINK). A lock on the biometric opt-in that follows a new PIN therefore goes to unlock: the
 * PIN just set opens the wallet, and biometrics can be turned on in Settings. After a restore that
 * found funds elsewhere, that unlock lands on the wallet rather than Recover funds (Settings has it).
 */
private val SETUP_ROUTES = PRE_WALLET_ROUTES - setOf("unlock", WALLET_PHRASE_ROUTE, PIN_STORE_UNAVAILABLE_ROUTE)

/**
 * Should a [WalletState.Locked] wallet be navigated to the "unlock" route right now?
 *
 * This is the reactive half of the app's lock. `MainActivity.onStop()` calls
 * `WalletManager.lockUi()` (state → Locked, native seed deliberately kept so SyncService
 * keeps syncing), but `AppNavigation` computes its start destination once, so without this
 * decision a warm resume of the same Activity instance returned to the live wallet graph
 * with no PIN (measured on the Note 8, v4.0.75).
 *
 * Guards, each tied to a flow that must not be bounced:
 *  - only [WalletState.Locked] routes; Unlocked / NoWallet never do.
 *  - `hasPin == false` is the lost-PIN branch — startDestination routes it to the phrase screen
 *    (LOST-PIN-PHRASE-FIRST; [shouldRouteToLostPinPhrase] pulls a wallet route back there); a PIN
 *    prompt there can never be satisfied.
 *  - `currentRoute == null` means the NavHost has no graph yet; the start destination is
 *    authoritative on cold start and navigating here is the "double PIN prompt".
 *  - unlock itself and the store-unavailable screen are never re-gated; the setup routes only
 *    when [walletStored] ([SETUP_ROUTES]) — with nothing stored there is nothing to unlock
 *    (e.g. the owed wipe that ends with no wallet left hands over to onboarding).
 *  - PIN setup stays while a stored wallet's phrase was proven in place of a forgotten PIN
 *    ([pinReplacementProved]; it ends when the app is left): the wallet in use may still be locked there.
 */
fun shouldRouteToUnlock(
    state: WalletState,
    hasPin: Boolean,
    currentRoute: String?,
    walletStored: Boolean,
    pinReplacementProved: () -> Boolean = { false },
): Boolean {
    if (state !is WalletState.Locked) return false
    if (!hasPin) return false
    if (currentRoute == null) return false
    val base = currentRoute.substringBefore("?").substringBefore("/")
    if (base == "pin_setup" && walletStored && pinReplacementProved()) return false
    if (base in SETUP_ROUTES) return walletStored
    return base !in PRE_WALLET_ROUTES
}

/**
 * LOST-PIN-PHRASE-FIRST: should the app be navigated to the phrase screen right now? A wallet route
 * (anything outside onboarding / first unlock) shown while the wallet is [WalletState.Locked], the PIN
 * store holds no PIN and the phrase is owed ([phraseOwed]: a record is stored and no process mark
 * lets PIN setup go on) is pulled back to [LOST_PIN_PHRASE_ROUTE]. A null route means the start
 * destination, which already chose, is still authoritative.
 */
fun shouldRouteToLostPinPhrase(
    state: WalletState,
    hasPin: Boolean,
    currentRoute: String?,
    phraseOwed: Boolean,
): Boolean {
    if (state is WalletState.Unlocked || hasPin || !phraseOwed) return false
    if (currentRoute == null) return false
    val base = currentRoute.substringBefore("?").substringBefore("/")
    return base !in PRE_WALLET_ROUTES
}

/**
 * Should a wallet that has just been wiped be navigated to "onboarding" right now?
 *
 * Wipe-after-N can trip inside the spend gate's PIN dialog (Send, sweep, Digi-ID, …), and
 * those screens hold no NavController — UnlockScreen and Security settings navigate
 * themselves, everything else relies on this. Only [WalletState.NoWallet] on a wallet route
 * qualifies: the onboarding graph is NoWallet by definition and must never be bounced, and a
 * null route means the start destination is still authoritative.
 */
fun shouldRouteToOnboardingAfterWipe(state: WalletState, currentRoute: String?): Boolean {
    if (state !is WalletState.NoWallet) return false
    if (currentRoute == null) return false
    val base = currentRoute.substringBefore("?").substringBefore("/")
    return base !in PRE_WALLET_ROUTES
}

/**
 * Screens a lock may interrupt that the wallet reopens once the user has unlocked (B230).
 *
 * A system credential prompt (the device-lock refresh Recover funds and the seed screens ask for)
 * is another activity: it stops MainActivity, which locks, and the unlock then lands on the wallet
 * home — the user had to find their way back to the screen they were using. Only argument-free
 * settings-side screens are listed: the route is reopened as a pattern, and anything typed on the
 * screen before the lock is gone either way. The user has just authenticated, so reopening the
 * screen shows nothing the unlock did not already open.
 */
private val RESUMABLE_AFTER_UNLOCK = setOf(
    "recover_funds", "settings_security", "settings_network",
    "settings_display", "settings_about", "settings_reconcile",
    // COINOMI-DIGIID-APP U2: a "not changed" notice there is still to be read after the unlock.
    "settings_digiid",
    // 4.1.7: the system's save dialog locks the wallet; what became of the export is read here after the unlock.
    "settings_export",
)

/**
 * The route to reopen after the unlock that followed a lock on [interrupted], or null.
 *
 * The recovery phrase is the exception to "the unlock already opened it": the unlock takes the PIN
 * OR a biometric, while the phrase takes the PIN AND a biometric. A lock on the phrase therefore
 * returns to Security settings, where the phrase must be asked for again (BB-2026-10-08-dino).
 */
fun routeToResumeAfterUnlock(interrupted: String?): String? = when (interrupted) {
    "settings_view_seed" -> "settings_security"
    else -> interrupted?.takeIf { it in RESUMABLE_AFTER_UNLOCK }
}

/** The Digi-ID confirm route; its one argument is the login URI. */
const val DIGIID_CONFIRM_ROUTE = "digiid_confirm/{uri}"

/**
 * The Digi-ID login to keep through an unlock, or null (4.1.2 row 35). A digiid:// link opened from a
 * website or another app while the wallet is locked lands on the confirm screen, which the lock then
 * replaced with the unlock screen: the login was dropped and the user had to open the link again.
 * Kept, it is handed back as the pending link and opens once the unlock reaches the wallet. Nothing
 * is signed on the way: the confirm screen still needs Approve and the spend check.
 *
 * Not kept (DIGIID-403-WORDS): a login whose request is [usedUp], succeeded or refused, which could only
 * fail if it opened again; and any login while another link is already [pending]: that one arrived later.
 * This decides the link alone, never whether the app locks.
 */
fun digiIdLinkToKeep(interrupted: String?, loginUri: String?, usedUp: Boolean, pending: String?): String? =
    loginUri?.takeIf { interrupted == DIGIID_CONFIRM_ROUTE && it.startsWith("digiid://") && !usedUp && pending == null }

/** The confirm destination's own mark that its request is used up, in its back stack entry's saved state. */
const val DIGIID_USED_UP_KEY = "digiid_used_up"

/**
 * The pending Digi-ID link to open now, or null (4.1.2 row 36). A link opens on the wallet screen
 * only. It used to be looked at only when the route changed to the wallet, so a link that arrived
 * while the wallet screen was already showing -- a login QR scanned with the camera while the app
 * sat on its home screen -- waited, unopened, until the user left the screen and came back. The
 * caller therefore keys on the pending link as well as the route. Only an unlocked wallet opens it
 * (review R11): on a warm resume the link and the lock arrive together, and the confirm screen was
 * pushed over the unlock screen for a frame before the lock pulled it back.
 */
fun digiIdLinkToOpen(route: String?, pending: String?, unlocked: Boolean): String? =
    pending?.takeIf { unlocked && route == WALLET_ROUTE && it.startsWith("digiid://") }

/** The wallet's home route ([Screen.Wallet]). */
const val WALLET_ROUTE = "wallet"

/** The route shown when the PIN store cannot be opened (4.1.2 row 23). */
const val PIN_STORE_UNAVAILABLE_ROUTE = "pin_store_unavailable"

/** LOST-PIN-PHRASE-FIRST: a wallet's recovery phrase before a new PIN can be set. */
const val LOST_PIN_PHRASE_ROUTE = "lost_pin_phrase"

/**
 * PIN-LAYER: a wallet's phrase, asked for from the unlock screen. [WALLET_PHRASE_FORGOTTEN_ARG] true:
 * "Forgot PIN?", the phrase in place of the PIN, then a new PIN. False: the right PIN was entered and a
 * wallet is sealed under another key, which its own phrase repairs.
 */
const val WALLET_PHRASE_ROUTE = "wallet_phrase"
const val WALLET_PHRASE_FORGOTTEN_ARG = "forgotten"
/** Set on the unlock entry when [WALLET_PHRASE_ROUTE] accepted a wallet's phrase. */
const val WALLET_PHRASE_DONE_KEY = "wallet_phrase_done"
fun walletPhraseRoute(forgotten: Boolean): String = "wallet_phrase?$WALLET_PHRASE_FORGOTTEN_ARG=$forgotten"

/** The pin_setup destination's argument: the wallet to restart into once the PIN is stored ([WalletToOpen]); empty for none. */
const val PIN_OPEN_ARG = "open"

/** A wallet of either network, as a route argument. */
data class WalletToOpen(val id: String, val testnet: Boolean) {
    fun encode(): String = "$id:$testnet"

    companion object {
        fun decode(arg: String?): WalletToOpen? = arg?.split(':')?.takeIf { it.size == 2 && it[0].isNotEmpty() }
            ?.let { (id, net) -> net.toBooleanStrictOrNull()?.let { WalletToOpen(id, it) } }
    }
}

/** The pin_setup destination's argument: store the PIN only, create and open nothing (design §3, 4c). */
const val PIN_ONLY_ARG = "pinOnly"

/** The pin_setup route to navigate to; [pinOnly] stores the PIN and neither creates nor requires a wallet. */
fun pinSetupRoute(pinOnly: Boolean): String = "pin_setup?$PIN_ONLY_ARG=$pinOnly"

/** PIN setup that stores the PIN only and then restarts into [then]: its phrase was proven, the wallet in use is closed. */
fun pinThenOpenRoute(then: WalletToOpen): String = "pin_setup?$PIN_ONLY_ARG=true&$PIN_OPEN_ARG=${then.encode()}"

/** The pin_setup destination's pattern. */
const val PIN_SETUP_PATTERN = "pin_setup?$PIN_ONLY_ARG={$PIN_ONLY_ARG}&$PIN_OPEN_ARG={$PIN_OPEN_ARG}"

/**
 * Where the app starts. A wallet whose PIN store cannot be read -- the store could not be opened, or
 * asking it whether a PIN is set throws -- starts on [PIN_STORE_UNAVAILABLE_ROUTE]: it is never read as
 * "no PIN", which routed a locked wallet to pin_setup, where anyone holding the phone could set a new one.
 * [hasPin] is asked only when the store is available; a throw counts as unreadable.
 *
 * LOST-PIN-PHRASE-FIRST: a wallet record of any wallet on either network ([anyRecord]) with a readable
 * store and no PIN starts on [LOST_PIN_PHRASE_ROUTE], never on pin_setup, also when the selected network
 * holds no wallet. Only the process mark ([markHonoured]: a restore or a phrase check in THIS process,
 * for a record that still holds that identity) starts on pin_setup instead, as before (the warm variant).
 * The defaults are the fail-safe answers: a Locked or Unlocked wallet has a record, and no mark is held.
 */
fun startDestinationFor(
    walletState: WalletState,
    storeAvailable: Boolean,
    anyRecord: Boolean = walletState !is WalletState.NoWallet,
    markHonoured: () -> Boolean = { false },
    hasPin: () -> Boolean,
): StartDecision {
    val onboarding = StartDecision(onboardingRoute(OnboardingMode.FIRST_RUN), restoreForLostPin = false)
    if (walletState is WalletState.NoWallet && !anyRecord) return onboarding
    val pinSet: Boolean? = if (!storeAvailable) null else try { hasPin() } catch (_: Exception) { null }
    val proved = pinSet == false && runCatching { markHonoured() }.getOrDefault(false)
    return when {
        pinSet == null -> StartDecision(PIN_STORE_UNAVAILABLE_ROUTE, restoreForLostPin = false)
        // The selected network holds no wallet; another's record and its PIN are stored: onboarding
        // keeps that PIN (INT-2026-11-19-B).
        walletState is WalletState.NoWallet -> when {
            pinSet -> onboarding
            proved -> StartDecision(pinSetupRoute(pinOnly = true), restoreForLostPin = false)
            else -> StartDecision(LOST_PIN_PHRASE_ROUTE, restoreForLostPin = false)
        }
        pinSet -> if (walletState is WalletState.Locked) StartDecision("unlock", false) else StartDecision(Screen.Wallet.route, false)
        !proved -> StartDecision(LOST_PIN_PHRASE_ROUTE, restoreForLostPin = false)
        walletState is WalletState.Locked -> StartDecision(pinSetupRoute(pinOnly = false), restoreForLostPin = true)
        else -> StartDecision(pinSetupRoute(pinOnly = false), restoreForLostPin = false)
    }
}

/** [route] to start on, and whether pin_setup must first restore the wallet from disk (the warm lost-PIN branch). */
data class StartDecision(val route: String, val restoreForLostPin: Boolean)
