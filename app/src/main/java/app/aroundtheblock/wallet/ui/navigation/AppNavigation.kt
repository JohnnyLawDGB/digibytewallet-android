package app.aroundtheblock.wallet.ui.navigation

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import app.aroundtheblock.wallet.ui.onboarding.PhraseAsk
import app.aroundtheblock.wallet.BootGuard
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiByteUri
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.KeyStoreManager
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.game.DigiRunnerGame
import app.aroundtheblock.wallet.service.SyncService
import app.aroundtheblock.wallet.ui.asset.*
import app.aroundtheblock.wallet.ui.components.QrScannerScreen
import app.aroundtheblock.wallet.ui.digiid.DigiIdConfirmScreen
import app.aroundtheblock.wallet.ui.digiid.DigiIdScreen
import app.aroundtheblock.wallet.ui.hub.DigiRunnerLeaderboardScreen
import app.aroundtheblock.wallet.ui.onboarding.*
import app.aroundtheblock.wallet.ui.settings.*
import androidx.compose.runtime.saveable.rememberSaveable
import app.aroundtheblock.wallet.ui.hub.ChatScreen
import app.aroundtheblock.wallet.ui.hub.HubScreen
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.ui.res.stringResource
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.ui.wallet.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class Screen(val route: String, val labelRes: Int, val icon: ImageVector) {
    data object Wallet : Screen("wallet", R.string.nav_wallet, Icons.Default.Home)
    data object Hub : Screen("hub", R.string.nav_hub, Icons.AutoMirrored.Filled.Chat)
    data object DigiId : Screen("digiid", R.string.nav_digiid, Icons.Default.Fingerprint)
    // NOT "Assets" — the wallet already has an assets screen (route "assets", AssetListScreen),
    // and two things called Assets in one app is a coin flip for the user. This one is the
    // digistamp marketplace; the other is what you own.
    data object Digistamp : Screen("digistamp", R.string.nav_market, Icons.Default.Storefront)
    data object Settings : Screen("settings", R.string.nav_settings, Icons.Default.Settings)
}

val bottomNavScreens =
    listOf(Screen.Wallet, Screen.Hub, Screen.Digistamp, Screen.DigiId, Screen.Settings)

/** TX-QUEUE PR 6: the send route's argument for a waiting send's review, and the route that opens it. */
internal const val WAITING_ARG = "waiting"
internal const val WAITING_REVIEW_ROUTE = "send?waiting=1"   // the send route with WAITING_ARG

/** The screen that reviews [r] (PR 9): the asset send screen for an asset, with its form filled as a transfer request
 *  fills it; the Send screen for DGB and DigiDollar. The review itself is made from the stored request, not from these. */
internal fun waitingReviewRoute(r: WaitingSend): String =
    if (r.kind == WaitingSend.Kind.ASSET) "asset_send/${r.assetId}?address=${r.payee}&units=${r.amount}&$WAITING_ARG=1"
    else WAITING_REVIEW_ROUTE

/** Routes that should NOT show the bottom navigation bar. */
private val fullScreenRoutes = setOf(
    PIN_STORE_UNAVAILABLE_ROUTE,
    ONBOARDING_ROUTE,
    ADD_COMMIT_ROUTE,
    QUICK_START_ROUTE,
    "seed_display/{wordCount}",
    "seed_verify",
    "seed_passphrase",
    "mnemonic_input",
    RESTORE_SOURCE_ROUTE,
    "recovery_scan",
    "recovery_date",
    PIN_SETUP_PATTERN,
    LOST_PIN_PHRASE_ROUTE,
    "$WALLET_PHRASE_ROUTE?$WALLET_PHRASE_FORGOTTEN_ARG={$WALLET_PHRASE_FORGOTTEN_ARG}",
    "unlock",
    "send",
    "receive",
    "receive_dd",
    "transaction_detail/{txid}",
    "settings_security",
    "settings_digiid",
    "settings_network",
    "settings_display",
    "settings_about",
    "settings_reconcile",
    "settings_view_seed",
    "assets",
    "asset_detail/{assetId}",
    "asset_send/{assetId}",
    "qr_scanner",
    "digiid_confirm/{uri}",
    "node_pair_confirm/{uri}",
    "digirunner",
    "digirunner_leaderboard",
    "recover_funds",
    "watch_accounts",
    "settings_contacts",
    "settings_export"
)

@Composable
fun AppNavigation(
    walletManager: WalletManager,
    pinManager: PinManager,
    biometricAuth: BiometricAuth,
    keyStoreManager: KeyStoreManager,
    digiScopeClient: DigiScopeClient
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val currentBackStack by navController.currentBackStackEntryAsState()
    val currentRoute = currentBackStack?.destination?.route

    // Observe wallet state to gate navigation
    val walletState by walletManager.walletState.collectAsStateWithLifecycle()

    // COINOMI-DIGIID-APP U2: a "not changed" notice on Settings → Digi-ID lives only along the lock's
    // own way back to that screen; any other destination, by any route, drops it.
    var digiIdNoticeLeg by remember { mutableStateOf<app.aroundtheblock.wallet.ui.settings.DigiIdNoticeLeg?>(null) }
    LaunchedEffect(currentRoute) {
        digiIdNoticeLeg = app.aroundtheblock.wallet.ui.settings.digiIdNoticeLeg(
            digiIdNoticeLeg, currentRoute, digiIdRoute = "settings_digiid", unlockRoute = "unlock", homeRoute = Screen.Wallet.route,
        )
        if (digiIdNoticeLeg == null) app.aroundtheblock.wallet.ui.settings.DigiIdSettingsNotices.current.value = null
    }

    // The screen a lock interrupted, reopened once the unlock has landed on the wallet (B230).
    var resumeAfterUnlock by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(walletState, currentRoute) {
        val resume = resumeAfterUnlock ?: return@LaunchedEffect
        if (walletState !is WalletState.Unlocked || currentRoute != Screen.Wallet.route) return@LaunchedEffect
        resumeAfterUnlock = null
        android.util.Log.i("AppNavigation", "unlocked — reopening $resume, which the lock interrupted")
        navController.navigate(resume) { launchSingleTop = true }
    }

    // Reactive lock. MainActivity.onStop() → lockUi() flips the state to Locked, but the
    // start destination below is computed once, so on a warm resume of the same Activity
    // instance the NavHost was still on the wallet graph — balance, Send, Assets, the
    // foreign-seed sweep and Hub login all reachable with no PIN (Note 8, v4.0.75). Keyed on
    // walletState only: it fires on the Unlocked→Locked transition and never recomputes the
    // start destination, so the "double PIN prompt" the remember{} guards against cannot
    // recur. popUpTo(0) clears the wallet graph so BACK from the PIN screen leaves the app
    // instead of revealing the screen underneath; UnlockScreen's existing success path then
    // navigates to "wallet" exactly as on a cold start. See shouldRouteToUnlock for the
    // flows deliberately left alone (lost-PIN → pin_setup, setup routes with no wallet stored,
    // cold start).
    // Also keyed on the route: a wallet screen that appears while the state is already Locked (no
    // Unlocked→Locked change to react to) is routed to unlock too (LOCK-PD).
    // LOST-PIN-PHRASE-FIRST: with a wallet record and no PIN, a wallet's phrase comes before a new PIN.
    val lostPin = remember {
        dagger.hilt.android.EntryPointAccessors
            .fromApplication(context.applicationContext, LostPinEntryPoint::class.java)
            .lostPinRecovery()
    }

    LaunchedEffect(walletState, currentRoute) {
        // A store that cannot be read counts as PIN-protected: routed to unlock, never left open (row 23, R10).
        val hasPin = pinManager.pinAssumedForLock()
        // A wallet route under a stored record with no PIN and no phrase proved: back to the phrase.
        if (!hasPin && walletState !is WalletState.Unlocked &&
            shouldRouteToLostPinPhrase(walletState, hasPin, currentRoute, lostPin.phraseOwed())
        ) {
            android.util.Log.w("AppNavigation", "no PIN on route=$currentRoute — routing to the lost-PIN check")
            navController.navigate(LOST_PIN_PHRASE_ROUTE) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
        // Read here, not a key: every path that stores or erases a wallet also navigates, which re-runs this.
        if (shouldRouteToUnlock(walletState, hasPin, currentRoute, walletManager.hasSavedWallet(), lostPin::forgottenPinProved)) {
            android.util.Log.i("AppNavigation", "wallet locked on route=$currentRoute — routing to unlock")
            SeedViewGate.revoke()
            resumeAfterUnlock = routeToResumeAfterUnlock(currentRoute)
            val loginUri = currentBackStack?.arguments?.getString("uri")   // decoded once, by Navigation
            val mainActivity = context as? app.aroundtheblock.wallet.MainActivity
            val usedUp = currentRoute == DIGIID_CONFIRM_ROUTE &&
                currentBackStack?.savedStateHandle?.get<Boolean>(DIGIID_USED_UP_KEY) == true
            digiIdLinkToKeep(currentRoute, loginUri, usedUp, mainActivity?.pendingDigiIdUri)?.let { kept ->
                mainActivity?.pendingDigiIdUri = kept
                android.util.Log.i("AppNavigation", "keeping the Digi-ID login through the unlock")
            }
            navController.navigate("unlock") {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
        // The spend gate's wipe-after-N has no NavController of its own; see
        // shouldRouteToOnboardingAfterWipe.
        if (shouldRouteToOnboardingAfterWipe(walletState, currentRoute)) {
            android.util.Log.w("AppNavigation", "wallet wiped on route=$currentRoute — routing to onboarding")
            navController.navigate(onboardingRoute(OnboardingMode.FIRST_RUN)) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    // Set (once, below) when the lost-PIN branch is taken: wallet exists on
    // disk but PIN was lost. Consumed by the pin_setup composable, which
    // performs the actual restoreFromDisk() call off the main thread — see
    // the comment there for why it can't happen synchronously here.
    val lostPinRestorePending = remember { mutableStateOf(false) }

    // Determine start destination ONCE at launch — do not recompute
    // when walletState changes mid-session (causes double PIN prompt).
    val startDestination = remember {
        val walletState = walletManager.walletState.value
        // A PIN store that cannot be read is never "no PIN" (4.1.2 row 23): see startDestinationFor.
        // The lost-PIN branch (wallet on disk, store readable, no PIN set) still routes to pin_setup,
        // whose composable restores the wallet off the main thread -- restoreFromDisk() takes the
        // native PEER_GUARD lock and must not run during composition (the ANR this once was).
        val decision = startDestinationFor(
            walletState,
            pinManager.storeAvailable,
            anyRecord = runCatching { lostPin.anyRecordExists() }.getOrDefault(true),
            markHonoured = { lostPin.markHonoured() },
        ) { pinManager.hasPin() }
        if (decision.restoreForLostPin) {
            android.util.Log.w("AppNavigation", "Wallet exists but no PIN, proved in this process — routing to pin_setup, restore deferred off-main")
            lostPinRestorePending.value = true
        }
        android.util.Log.i("AppNavigation", "startDestination=${decision.route} walletState=$walletState pinStore=${pinManager.storeAvailable}")
        decision.route
    }

    // Helper: start SPV sync foreground service whenever the wallet is unlocked.
    val startSyncService: () -> Unit = {
        // Same crash class as DGB-1006: startForegroundService can throw
        // ForegroundServiceStartNotAllowedException on Android 12+ (dataSync budget spent),
        // crashing the app on unlock. Swallow it — the service is START_STICKY and onResume / the
        // keepalive watchdog re-kick it once the budget resets.
        try {
            val intent = Intent(context, SyncService::class.java)
            ContextCompat.startForegroundService(context, intent)
        } catch (t: Throwable) {
            android.util.Log.e("AppNavigation", "startSyncService: startForegroundService threw", t)
        }
    }

    val layerNotice: app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel = hiltViewModel()
    val layerNoticeShown by layerNotice.shown.collectAsStateWithLifecycle()
    LaunchedEffect(walletState, currentRoute) { layerNotice.arrivedAt(currentRoute, walletState) }
    val firstPinAuth = app.aroundtheblock.wallet.ui.components.rememberSpendAuth()
    val firstPinScope = rememberCoroutineScope()
    val firstPinSubtitle = stringResource(R.string.first_pin_title)
    when (layerNoticeShown) {
        app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown.NOTICE ->
            app.aroundtheblock.wallet.ui.components.PinLayerNotice(
                onViewPhrase = {
                    layerNotice.viewingPhrase()
                    app.aroundtheblock.wallet.ui.settings.PhraseViewRequest.ask()
                    navController.navigate("settings_security") { launchSingleTop = true }
                },
                onHaveIt = layerNotice::answered,
            )
        app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown.ENTER_PIN_OR_SEND,
        app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown.ENTER_PIN_OR_NEW_WALLET ->
            app.aroundtheblock.wallet.ui.components.FirstPinPrompt(
                offerNewWallet = layerNoticeShown == app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown.ENTER_PIN_OR_NEW_WALLET,
                onEnterPin = {
                    layerNotice.notNow()
                    firstPinScope.launch { if (firstPinAuth.authorizeWithPin(firstPinSubtitle)) layerNotice.pinEntered() }
                },
                onNotNow = layerNotice::notNow,
            )
        app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown.WALLET_NOT_ADDED,
        app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown.WALLET_NOT_RESTORED ->
            app.aroundtheblock.wallet.ui.components.WalletNotAddedNotice(
                created = layerNoticeShown == app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown.WALLET_NOT_ADDED,
                onRead = { firstPinScope.launch { layerNotice.notAddedRead() } },
            )
        app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown.NOTHING -> Unit
    }
    // The app's one PIN keypad: a wrong PIN here counts, cools down and wipes as anywhere else.
    firstPinAuth.Dialogs()

    val showBottomNav = currentRoute !in fullScreenRoutes

    Scaffold(
        bottomBar = {
            if (showBottomNav) {
                NavigationBar {
                    bottomNavScreens.forEach { screen ->
                        NavigationBarItem(
                            icon = { Icon(screen.icon, contentDescription = stringResource(screen.labelRes)) },
                            label = { Text(stringResource(screen.labelRes)) },
                            selected = currentRoute == screen.route,
                            onClick = {
                                navController.navigate(screen.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }
                }
            }
        }
    ) { padding ->
        // Start sync service when wallet screen is reached — from any path
        var syncStarted by remember { mutableStateOf(false) }
        LaunchedEffect(currentRoute) {
            if (currentRoute == Screen.Wallet.route && !syncStarted) {
                syncStarted = true
                startSyncService()
            }
        }
        // Open a pending Digi-ID deep link on the wallet screen. Keyed on the link as well as the
        // route: one that arrives while the wallet screen is already up opens at once (row 36).
        val activity = context as? app.aroundtheblock.wallet.MainActivity
        val pendingDigiIdUri = activity?.pendingDigiIdUri
        LaunchedEffect(currentRoute, pendingDigiIdUri, walletState) {
            digiIdLinkToOpen(currentRoute, pendingDigiIdUri, walletState is WalletState.Unlocked)?.let { link ->
                activity?.pendingDigiIdUri = null
                navController.navigate(digiIdConfirmRoute(link))
            }
        }

        NavHost(
            navController = navController,
            startDestination = startDestination,
            modifier = Modifier.padding(padding)
        ) {
            // ── Onboarding flow ───────────────────────────────────────────────
            // FIRST_RUN sets the app up; ADD adds a wallet beside the ones it holds (no PIN setup).
            composable(
                ONBOARDING_ROUTE,
                arguments = listOf(navArgument(ONBOARDING_MODE_ARG) { defaultValue = ONBOARDING_MODE_DEFAULT }),
            ) {
                OnboardingScreen(navController = navController)
            }

            composable("seed_display/{wordCount}") { backStackEntry ->
                val wordCount = backStackEntry.arguments?.getString("wordCount")?.toIntOrNull() ?: 12
                // Share ViewModel across onboarding flow so mnemonic persists between screens
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                SeedDisplayScreen(
                    navController = navController,
                    wordCount = wordCount,
                    viewModel = sharedViewModel
                )
            }

            composable("seed_verify") { backStackEntry ->
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                SeedVerifyScreen(navController = navController, viewModel = sharedViewModel)
            }

            composable("seed_passphrase") { backStackEntry ->
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                app.aroundtheblock.wallet.ui.onboarding.PassphraseScreen(
                    navController = navController,
                    viewModel = sharedViewModel,
                )
            }

            composable("mnemonic_input") { backStackEntry ->
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                MnemonicInputScreen(navController = navController, viewModel = sharedViewModel)
            }

            // COINOMI-DIGIID-APP U1: "Where is this phrase from?", between the phrase and the rest of the restore.
            composable(RESTORE_SOURCE_ROUTE) { backStackEntry ->
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                PhraseSourceScreen(navController = navController, viewModel = sharedViewModel)
            }

            composable("recovery_scan") { backStackEntry ->
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                app.aroundtheblock.wallet.ui.onboarding.RecoveryScanScreen(
                    navController = navController, viewModel = sharedViewModel
                )
            }

            composable("recovery_date") { backStackEntry ->
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                RecoveryDateScreen(navController = navController, viewModel = sharedViewModel)
            }

            composable(QUICK_START_ROUTE) { backStackEntry ->
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                app.aroundtheblock.wallet.ui.onboarding.QuickStartScreen(navController = navController, viewModel = sharedViewModel)
            }

            composable(ADD_COMMIT_ROUTE) { backStackEntry ->
                val parentEntry = remember(backStackEntry) {
                    navController.getBackStackEntry(ONBOARDING_ROUTE)
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(parentEntry)
                AddWalletCommitScreen(navController = navController, viewModel = sharedViewModel)
            }

            // LOST-PIN-PHRASE-FIRST: the recovery phrase of a wallet on the phone before a new PIN.
            composable(LOST_PIN_PHRASE_ROUTE) {
                LostPinPhraseScreen(
                    navController = navController,
                    biometricAuth = biometricAuth,
                )
            }

            // PIN-LAYER: "Forgot PIN?", or the phrase of a wallet the right PIN does not open.
            composable(
                "wallet_phrase?$WALLET_PHRASE_FORGOTTEN_ARG={$WALLET_PHRASE_FORGOTTEN_ARG}",
                arguments = listOf(navArgument(WALLET_PHRASE_FORGOTTEN_ARG) { type = NavType.BoolType; defaultValue = false }),
            ) { backStackEntry ->
                LostPinPhraseScreen(
                    navController = navController,
                    biometricAuth = biometricAuth,
                    asks = if (backStackEntry.arguments?.getBoolean(WALLET_PHRASE_FORGOTTEN_ARG) == true) PhraseAsk.FORGOT_PIN else PhraseAsk.REPAIR,
                )
            }

            composable(
                "pin_setup?$PIN_ONLY_ARG={$PIN_ONLY_ARG}&$PIN_OPEN_ARG={$PIN_OPEN_ARG}",
                arguments = listOf(
                    navArgument(PIN_ONLY_ARG) { type = NavType.BoolType; defaultValue = false },
                    navArgument(PIN_OPEN_ARG) { type = NavType.StringType; defaultValue = "" },
                ),
            ) { backStackEntry ->
                // PIN-LAYER: a phrase proven in place of a forgotten PIN is good for this stay in the app
                // only. Left, whoever opens it next is asked for the PIN.
                EndForgottenPinProofOnLeave(
                    proved = lostPin::forgottenPinProved,
                    forget = lostPin::forgetForgottenPinProof,
                    toUnlock = {
                        navController.navigate("unlock") {
                            popUpTo(0) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                )
                // Store the PIN only: the phrase matched a wallet of the other network and this one
                // holds none (design §3, 4c). A route argument, never inferred.
                val pinOnly = backStackEntry.arguments?.getBoolean(PIN_ONLY_ARG) == true
                // Get the shared onboarding ViewModel if we came from the onboarding
                // flow. If pin_setup is the startDestination (wallet exists but no PIN),
                // the onboarding entry won't be on the back stack — use own entry instead.
                val hasOnboarding = remember(backStackEntry) {
                    runCatching { navController.getBackStackEntry(ONBOARDING_ROUTE) }.isSuccess
                }
                val vmEntry = remember(backStackEntry) {
                    if (hasOnboarding) navController.getBackStackEntry(ONBOARDING_ROUTE)
                    else backStackEntry
                }
                val sharedViewModel: app.aroundtheblock.wallet.ui.onboarding.OnboardingViewModel = hiltViewModel(vmEntry)

                // Lost-PIN path (see startDestination above): wallet exists on disk
                // but PIN was lost. Perform the restore off the main thread here —
                // restoreFromDisk() calls NativeBridge.stopSync(), which takes the
                // native PEER_GUARD lock and can block for seconds inside the
                // keepalive sweep (the confirmed ANR trace). A brief loading state
                // is shown instead of PinSetupScreen until the restore completes,
                // so PinSetupScreen's own isWalletLoaded() check (which decides
                // "wallet already exists, skip creation" vs. "create a new wallet")
                // can never race an in-flight restore and create a duplicate wallet.
                var restoring by remember { mutableStateOf(lostPinRestorePending.value) }
                // The wallet's key is gone (device lock removed): the record is still stored, so
                // PinSetupScreen would only fail with pin_err_wallet. Say what recovers it instead.
                var keyGone by rememberSaveable { mutableStateOf<app.aroundtheblock.wallet.ui.onboarding.KeyGone?>(null) }
                val gone = keyGone
                if (gone != null) {
                    app.aroundtheblock.wallet.ui.onboarding.KeyGonePage(gone, onBack = null)
                } else if (restoring) {
                    LaunchedEffect(Unit) {
                        // Restore-crash bracket (see UnlockScreen's unlock path for the
                        // same pattern + rationale): BootGuard (app module) isn't importable
                        // from core, so the arming is handed to restoreFromDisk, which runs it
                        // at the start of the post-unlock (lost-PIN) restore's native window.
                        val armBracket = { BootGuard.beginRestore(context) }
                        try {
                            withContext(Dispatchers.IO) { walletManager.restoreFromDisk(beforeNative = armBracket) }
                        } catch (e: app.aroundtheblock.wallet.core.security.KeystoreUserAuthRequiredException) {
                            // Auth-bound seed key outside its window (docs/specs/
                            // keystore-auth-binding.md): device-credential prompt, one retry.
                            val act = context as? androidx.fragment.app.FragmentActivity
                            if (act != null &&
                                biometricAuth.authenticateDeviceCredential(act)
                                    is app.aroundtheblock.wallet.core.security.BiometricResult.Success
                            ) {
                                try {
                                    withContext(Dispatchers.IO) { walletManager.restoreFromDisk(beforeNative = armBracket) }
                                } catch (e2: Exception) {
                                    android.util.Log.e("AppNavigation", "lost-PIN restore retry failed", e2)
                                }
                            } else {
                                android.util.Log.e("AppNavigation", "lost-PIN restore needs device auth", e)
                            }
                        } catch (e: app.aroundtheblock.wallet.core.security.KeystoreKeyInvalidatedException) {
                            // Device lock removed — only the recovery phrase recovers this wallet.
                            // The record is still stored, so PinSetupScreen is NOT shown (it would
                            // report pin_err_wallet): the restore message is, as at unlock.
                            android.util.Log.e("AppNavigation", "wallet key permanently invalidated", e)
                            keyGone = app.aroundtheblock.wallet.ui.onboarding.KeyGone.of(e.proven, onlyWallet = withContext(Dispatchers.IO) { lostPin.onlyOneWallet() })
                        } catch (e: app.aroundtheblock.wallet.core.security.PinLayerLockedException) {
                            // PIN-LAYER: the proven phrase was another wallet's and this one is closed
                            // (the app was recreated before its PIN was set): back to the phrase, below.
                            android.util.Log.w("AppNavigation", "lost-PIN restore: the wallet in use needs its own phrase")
                        }
                        lostPinRestorePending.value = false
                        // No PIN is stored over a wallet that did not open: back to the phrase.
                        if (keyGone == null && !walletManager.isWalletReady()) {
                            android.util.Log.w("AppNavigation", "lost-PIN restore did not open the wallet — back to the check")
                            navController.navigate(LOST_PIN_PHRASE_ROUTE) {
                                popUpTo(0) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                        restoring = false
                    }
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    PinSetupScreen(
                        navController = navController,
                        biometricAuth = biometricAuth,
                        viewModel = sharedViewModel,
                        pinOnly = pinOnly,
                        openAfter = WalletToOpen.decode(backStackEntry.arguments?.getString(PIN_OPEN_ARG)),
                    )
                }
            }

            // ── Unlock (returning users) ──────────────────────────────────────
            composable(PIN_STORE_UNAVAILABLE_ROUTE) {
                app.aroundtheblock.wallet.ui.settings.PinStoreUnavailableScreen()
            }

            composable("unlock") {
                UnlockScreen(
                    navController = navController,
                    pinManager = pinManager,
                    biometricAuth = biometricAuth,
                    walletManager = walletManager
                )
            }

            // ── Main wallet tabs ──────────────────────────────────────────────
            composable(Screen.Wallet.route) {
                WalletScreen(
                    onNavigateSend = { navController.navigate("send") },
                    onReviewWaitingSend = { navController.navigate(waitingReviewRoute(it)) },
                    onNavigateReceive = { navController.navigate("receive") },
                    onNavigateReceiveDigiDollar = { navController.navigate("receive_dd") },
                    onNavigateScan = { navController.navigate("qr_scanner") },
                    onNavigateTx = { txid ->
                        navController.navigate("transaction_detail/${txid}")
                    },
                    onNavigateAssets = { navController.navigate("assets") },
                    onNavigateNetworkInfo = { navController.navigate("settings_network") },
                    // Abandoned-band banner action — the reconcile screen hosts BOTH
                    // recovery paths ("Scan for missing transactions" and "Full
                    // rebuild from chain").
                    // autostart=true: the banner's button is labelled "Scan for missing
                    // transactions", so tapping it must START the scan, not just open the
                    // screen that has another button on it.
                    onNavigateReconcile = { navController.navigate("settings_reconcile?autostart=true") },
                    onNavigateAddWallet = { navController.navigate(onboardingRoute(OnboardingMode.ADD)) },
                    onNavigateManageWallets = { navController.navigate("manage_wallets") },
                    // Single top: a double tap on the card's button opens the screen (and its check) once.
                    onNavigateRecoverFunds = { navController.navigate("recover_funds") { launchSingleTop = true } },
                    onNavigateWatchAccounts = { navController.navigate("watch_accounts") { launchSingleTop = true } },
                )
            }

            composable("manage_wallets") {
                app.aroundtheblock.wallet.ui.wallets.ManageWalletsScreen(onBack = { navController.popBackStack() })
            }

            composable(Screen.Digistamp.route) {
                app.aroundtheblock.wallet.ui.digistamp.DigistampScreen(
                    // A page can ask for a wallet SCREEN; it cannot ask for an action. This
                    // routes to the same Digi-ID confirmation a scanned QR code reaches, so the
                    // user sees which domain they are authenticating to and approves it — the
                    // page supplies a destination, never a decision.
                    //
                    // DigiStamp's sign-in page (id.digistamp.co) offers "Open my DigiByte wallet"
                    // beside its QR code, which is a digiid:// link. In-app that is the only
                    // usable option: you cannot scan your own screen. The confirmation shows the
                    // host the link names, and Back from it returns here with the page intact.
                    onWalletAction = { uri ->
                        val raw = uri.toString()
                        if (uri.scheme == "digiid") {
                            navController.navigate(digiIdConfirmRoute(raw))
                        } else {
                            // Nothing else is wired yet. Say so rather than failing silently —
                            // mint needs the unsigned-transaction inspector first.
                            android.util.Log.i(
                                "Digistamp",
                                "unhandled wallet action: ${uri.scheme} (only digiid is wired)"
                            )
                        }
                    },
                    // Cancel on the "not routed through Tor" notice: leave the Market unloaded.
                    onCancel = {
                        if (!navController.popBackStack()) navController.navigate(Screen.Wallet.route)
                    },
                )
            }

            composable(Screen.Hub.route) {
                HubScreen(
                    onPlayDigiRunner = { navController.navigate("digirunner") },
                    onViewLeaderboard = { navController.navigate("digirunner_leaderboard") },
                    digiScopeClient = digiScopeClient
                )
            }

            // ── DigiRunner: standalone game ───────────────────────────────
            composable("digirunner") {
                val gameContext = LocalContext.current
                val coroutineScope = rememberCoroutineScope()
                // DIGIRUNNER-RUNID: each run (the first, every Play Again) asks the server for its
                // runId, and the score submit carries it; a failed run call never holds up play.
                // Known, accepted: a rotation recreates this screen and starts a new run, leaving the
                // old one open on the server; enough of them (MAX_OPEN_RUNS within MAX_RUN_SECONDS)
                // and /run answers 429, so the score goes out without a runId, stored unverified.
                val runs = remember(coroutineScope) {
                    app.aroundtheblock.wallet.core.hub.DigiRunnerRuns(
                        scope = coroutineScope,
                        startRun = { digiScopeClient.startDigiRunnerRun() },
                        submitScore = { score, distance, coins, livesRemaining, runId ->
                            digiScopeClient.submitDigiRunnerScore(score, distance, coins, livesRemaining, runId)
                        },
                    )
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    DigiRunnerGame(
                        standalone = true,
                        onRunStart = { runs.onRunStarted() },
                        onScoreSubmit = { score, distance, coins, livesRemaining ->
                            // Taken in the tap, before a Play Again can start the next run.
                            val run = runs.capture()
                            coroutineScope.launch {
                                val ok = runs.submit(run, score, distance, coins, livesRemaining)
                                val msg = if (ok) context.getString(R.string.game_score_submitted) else context.getString(R.string.game_score_failed)
                                Toast.makeText(gameContext, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onShowLeaderboard = {
                            navController.navigate("digirunner_leaderboard")
                        },
                        modifier = Modifier.fillMaxSize()
                    )

                    // Close button overlay
                    IconButton(
                        onClick = { navController.popBackStack() },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.game_close),
                            tint = Color.White
                        )
                    }
                }
            }

            // ── DigiRunner: leaderboard ───────────────────────────────────
            composable("digirunner_leaderboard") {
                DigiRunnerLeaderboardScreen(
                    digiScopeClient = digiScopeClient,
                    onNavigateBack = { navController.popBackStack() }
                )
            }

            composable(Screen.DigiId.route) {
                DigiIdScreen(
                    onNavigateScan = { navController.navigate("qr_scanner") }
                )
            }

            composable(Screen.Settings.route) {
                SettingsScreen(navController = navController)
            }

            // ── Settings sub-screens ──────────────────────────────────────────
            composable("settings_security") {
                SecuritySettingsScreen(
                    navController = navController,
                    pinManager = pinManager,
                    biometricAuth = biometricAuth,
                    walletManager = walletManager
                )
            }

            composable("settings_digiid") {
                app.aroundtheblock.wallet.ui.settings.DigiIdSettingsScreen(navController)
            }

            composable("settings_network") {
                NetworkInfoScreen(
                    navController = navController,
                    onScanNode = { navController.navigate("qr_scanner") }
                )
            }

            composable("settings_contacts") {
                app.aroundtheblock.wallet.ui.contacts.ContactsScreen(onNavigateBack = { navController.popBackStack() })
            }

            composable("settings_export") {
                app.aroundtheblock.wallet.ui.export.HistoryExportScreen(onNavigateBack = { navController.popBackStack() })
            }

            composable("settings_display") {
                DisplaySettingsScreen(navController = navController)
            }

            composable("settings_about") {
                AboutScreen(navController = navController)
            }

            composable(
                "settings_reconcile?autostart={autostart}",
                arguments = listOf(navArgument("autostart") {
                    type = NavType.BoolType; defaultValue = false
                }),
            ) { backStackEntry ->
                app.aroundtheblock.wallet.ui.settings.ReconcileScreen(
                    navController = navController,
                    autoStart = backStackEntry.arguments?.getBoolean("autostart") ?: false,
                )
            }

            composable("watch_accounts") {
                app.aroundtheblock.wallet.ui.settings.WatchAccountsScreen(navController)
            }

            composable("recover_funds") {
                app.aroundtheblock.wallet.ui.recovery.RecoverFundsScreen(navController)
            }

            composable("settings_view_seed") {
                // Spent once per visit; saveable so a rotation does not spend it twice, and bound to
                // this process so state restored after a process death never shows it (LOCK-PD).
                val passToken = rememberSaveable { SeedViewGate.spend() }
                // And only while the wallet is unlocked (the collected state: it is current at the first composition
                // and recomposes this on a lock): a recreate while locked restores this route, and the lock's
                // reroute comes a frame later (4.1.3, review R18).
                val passed = SeedViewGate.mayShow(passToken, walletState is WalletState.Unlocked)
                if (passed) {
                    SeedViewScreen(
                        navController = navController,
                        walletManager = walletManager,
                        keyStoreManager = keyStoreManager,
                        biometricAuth = biometricAuth,
                        onPhraseShown = pinManager::layerNoticeAnswered,
                    )
                } else {
                    LaunchedEffect(Unit) {
                        android.util.Log.w("AppNavigation", "recovery phrase opened without the PIN + biometric check — back to Security settings")
                        navController.navigate("settings_security") {
                            popUpTo("settings_view_seed") { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                }
            }

            // ── Send flow ─────────────────────────────────────────────────────
            // Share the Wallet route's WalletViewModel so peerCount/syncState
            // are live on entry — preventing the "not connected" banner from
            // flashing while a fresh VM's 5s poll catches up.
            composable(
                "send?address={address}&amount={amount}&$WAITING_ARG={$WAITING_ARG}",
                arguments = listOf(
                    navArgument("address") { defaultValue = "" },
                    // TX-QUEUE PR 6: "1" when opened from the waiting send's Review.
                    navArgument(WAITING_ARG) { defaultValue = "" },
                    // Satoshis, as text. Carried from the QR scanner so a payment request's
                    // amount survives the hop — it used to be dropped here (2026-09-07 report).
                    navArgument("amount") { defaultValue = "" },
                )
            ) { backStackEntry ->
                val prefillAddress = backStackEntry.arguments?.getString("address") ?: ""
                val prefillAmountSats = backStackEntry.arguments?.getString("amount") ?: ""
                val walletEntry = remember(backStackEntry) {
                    runCatching { navController.getBackStackEntry(Screen.Wallet.route) }
                        .getOrDefault(backStackEntry)
                }
                val sharedWalletVm: WalletViewModel = hiltViewModel(walletEntry)
                SendScreen(
                    onNavigateBack = { navController.popBackStack() },
                    prefillAddress = prefillAddress,
                    prefillAmountSats = prefillAmountSats,
                    onScanQr = { callback ->
                        navController.navigate("qr_scanner")
                    },
                    reviewWaiting = backStackEntry.arguments?.getString(WAITING_ARG) == "1",
                    // G1: a fresh screen and view model, in place of this one, as from the home row and the asset screen.
                    onReviewWaitingSend = {
                        navController.popBackStack()
                        navController.navigate(waitingReviewRoute(it))
                    },
                    walletViewModel = sharedWalletVm
                )
            }

            // ── Receive flow ──────────────────────────────────────────────────
            composable("receive") { backStackEntry ->
                val walletEntry = remember(backStackEntry) {
                    runCatching { navController.getBackStackEntry(Screen.Wallet.route) }
                        .getOrDefault(backStackEntry)
                }
                val sharedWalletVm: WalletViewModel = hiltViewModel(walletEntry)
                ReceiveScreen(
                    onNavigateBack = { navController.popBackStack() },
                    viewModel = sharedWalletVm
                )
            }

            // DigiDollar receive: the home screen's DigiDollar balance opens it (B236).
            composable("receive_dd") { backStackEntry ->
                val walletEntry = remember(backStackEntry) {
                    runCatching { navController.getBackStackEntry(Screen.Wallet.route) }
                        .getOrDefault(backStackEntry)
                }
                val sharedWalletVm: WalletViewModel = hiltViewModel(walletEntry)
                ReceiveScreen(
                    onNavigateBack = { navController.popBackStack() },
                    viewModel = sharedWalletVm,
                    initialFormat = 3,
                )
            }

            // ── Transaction detail ────────────────────────────────────────────
            composable("transaction_detail/{txid}") { backStackEntry ->
                val txid = backStackEntry.arguments?.getString("txid") ?: ""
                val walletEntry = remember(backStackEntry) {
                    runCatching { navController.getBackStackEntry(Screen.Wallet.route) }
                        .getOrDefault(backStackEntry)
                }
                val sharedWalletVm: WalletViewModel = hiltViewModel(walletEntry)
                TransactionDetailScreen(
                    txid = txid,
                    onNavigateBack = { navController.popBackStack() },
                    viewModel = sharedWalletVm
                )
            }

            // ── Asset screens ─────────────────────────────────────────────────
            composable("assets") {
                AssetListScreen(
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToAsset = { assetId ->
                        navController.navigate("asset_detail/${assetId}")
                    }
                )
            }

            composable("asset_detail/{assetId}") { backStackEntry ->
                val assetId = backStackEntry.arguments?.getString("assetId") ?: ""
                AssetDetailScreen(
                    assetId = assetId,
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateSend = { id ->
                        navController.navigate("asset_send/${id}")
                    },
                    // Opens the asset's page INSIDE the Market section rather than handing it to
                    // an external browser. Falls back to the marketplace root if the id is not
                    // one explorerUrlFor will put in a URL.
                    onNavigateMarketplace = { id ->
                        app.aroundtheblock.wallet.ui.digistamp.DigistampWebViewHost.pendingUrl =
                            app.aroundtheblock.wallet.core.digistamp.DigistampUris.explorerUrlFor(id)
                                ?: "${app.aroundtheblock.wallet.core.digistamp.DigistampUris.BASE_URL}/marketplace"
                        navController.navigate(Screen.Digistamp.route)
                    }
                )
            }

            composable(
                "asset_send/{assetId}?address={address}&units={units}&$WAITING_ARG={$WAITING_ARG}",
                arguments = listOf(
                    navArgument("address") { defaultValue = "" },
                    // Whole units of the asset named by a transfer request — an integer, never
                    // text to be read at some scale. 0 is a route that names none.
                    navArgument("units") { type = NavType.LongType; defaultValue = 0L },
                    // TX-QUEUE PR 9: "1" when opened from the waiting send's Review.
                    navArgument(WAITING_ARG) { defaultValue = "" },
                )
            ) { backStackEntry ->
                val assetId = backStackEntry.arguments?.getString("assetId") ?: ""
                val prefillAddress = backStackEntry.arguments?.getString("address") ?: ""
                val requestedUnits = backStackEntry.arguments?.getLong("units")?.takeIf { it > 0L }
                AssetSendScreen(
                    assetId = assetId,
                    onNavigateBack = { navController.popBackStack() },
                    onReviewWaitingSend = { navController.navigate(waitingReviewRoute(it)) },
                    prefillAddress = prefillAddress,
                    requestedUnits = requestedUnits,
                    reviewWaiting = backStackEntry.arguments?.getString(WAITING_ARG) == "1",
                    onScanQr = {
                        navController.navigate(
                            "qr_scanner?returnTo=" + Uri.encode("asset_send/$assetId")
                        )
                    }
                )
            }

            // ── QR Scanner (shared) ───────────────────────────────────────
            composable(
                "qr_scanner?returnTo={returnTo}",
                arguments = listOf(navArgument("returnTo") { defaultValue = "" })
            ) { backStackEntry ->
                val localContext = LocalContext.current
                val returnTo = backStackEntry.arguments?.getString("returnTo") ?: ""
                QrScannerScreen(
                    onDigiId = { request ->
                        navController.navigate(digiIdConfirmRoute(request.rawUri)) {
                            popUpTo("qr_scanner") { inclusive = true }
                        }
                    },
                    onDigiByteUri = { uri ->
                        // Route the scan back to the caller: the asset send screen when
                        // returnTo is set, else the DGB send flow — WITH the amount, which
                        // this hand-off used to drop. The rule lives in ScanDestination so
                        // the JVM can prove it.
                        val dest = ScanDestination.forDigiByteUri(uri, returnTo) { Uri.encode(it) }
                        navController.navigate(dest) {
                            popUpTo("qr_scanner") { inclusive = true }
                        }
                    },
                    onNode = { raw ->
                        navController.navigate(nodePairConfirmRoute(raw)) {
                            popUpTo("qr_scanner") { inclusive = true }
                        }
                    },
                    onInvalidQr = { reason ->
                        Toast.makeText(localContext, reason, Toast.LENGTH_SHORT).show()
                        navController.popBackStack()
                    },
                    onCancel = { navController.popBackStack() }
                )
            }

            // ── Digi-ID confirm (after scan) ──────────────────────────────
            composable(DIGIID_CONFIRM_ROUTE) { backStackEntry ->
                // Navigation has already decoded the argument once; decoding it again respelled any
                // %xx the scanned URI carried before it was shown, signed and posted (4.1.2 row 30).
                val rawUri = backStackEntry.arguments?.getString("uri") ?: ""
                val request = DigiIdRequest.parse(rawUri)
                if (request == null) {
                    // Malformed — go back
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    // Taken here, not in the callback: the answer can come after this activity was recreated, and
                    // the handle's first use on a destroyed entry throws. The recreated entry has the same handle.
                    val marks = backStackEntry.savedStateHandle
                    DigiIdConfirmScreen(
                        request = request,
                        // Read by the lock above: a used-up request is not opened again after the unlock.
                        onUsedUp = { marks[DIGIID_USED_UP_KEY] = true },
                        // Not while it is already leaving: a second tap would take the screen below with it.
                        onNavigateBack = {
                            if (backStackEntry.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) navController.popBackStack()
                        }
                    )
                }
            }

            // ── Own-node pairing confirm (after scanning dgbnode://) ──────
            composable("node_pair_confirm/{uri}") { backStackEntry ->
                val rawUri = backStackEntry.arguments?.getString("uri") ?: ""   // decoded once, by Navigation
                NodePairConfirmScreen(
                    rawUri = rawUri,
                    onDone = { navController.popBackStack() },
                    onCancel = { navController.popBackStack() }
                )
            }
        }
    }
}

@Composable
fun PlaceholderScreen(title: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center
        )
    }
}

/** The Digi-ID confirm route for [rawUri]: percent-encoded once here, decoded once by Navigation, so the
 *  screen sees exactly the scanned URI (4.1.2 row 30). URLEncoder is not used: it writes a space as '+',
 *  which Navigation's decode leaves as '+'. */
internal fun digiIdConfirmRoute(rawUri: String): String = "digiid_confirm/" + Uri.encode(rawUri)

/** The own-node pairing confirm route for [raw], encoded the same way. */
internal fun nodePairConfirmRoute(raw: String): String = "node_pair_confirm/" + Uri.encode(raw)

/** See its call: [toUnlock] runs when the app is back after [forget] took the proof. A rotation is not leaving. */
@Composable
private fun EndForgottenPinProofOnLeave(proved: () -> Boolean, forget: () -> Unit, toUnlock: () -> Unit) {
    val activity = LocalContext.current as? androidx.activity.ComponentActivity ?: return
    DisposableEffect(activity) {
        var left = false
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> if (!activity.isChangingConfigurations && proved()) {
                    forget()
                    left = true
                }
                androidx.lifecycle.Lifecycle.Event.ON_START -> if (left) {
                    left = false
                    toUnlock()
                }
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
}
