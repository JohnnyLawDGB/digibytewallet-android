package app.aroundtheblock.wallet

import android.content.Intent
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.media.AssetMediaPlayer
import app.aroundtheblock.wallet.media.PlaybackActivity
import app.aroundtheblock.wallet.media.PlaybackState
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.reconcile.PostUpgradeReconciler
import okhttp3.OkHttpClient
import app.aroundtheblock.wallet.core.db.dao.WalletConfigDao
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.KeyStoreManager
import app.aroundtheblock.wallet.core.security.OwnCredentialPromptExemption
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.settings.AutoLockPrefs
import app.aroundtheblock.wallet.core.tor.TorManager
import app.aroundtheblock.wallet.core.tor.TorState
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.service.SyncService
import app.aroundtheblock.wallet.ui.navigation.AppNavigation
import app.aroundtheblock.wallet.ui.navigation.autoLockTimeoutOrDefault
import app.aroundtheblock.wallet.ui.navigation.shouldAutoLock
import app.aroundtheblock.wallet.ui.theme.DigiByteTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    private companion object {
        /** Poll interval for the inactivity lock. Bounds the overshoot past the configured
         *  timeout (shortest option is 60 s, so at most ~8%) without waking every second. */
        const val AUTO_LOCK_TICK_MS = 5_000L

        /** KS-LOCK-WARN: how long the no-screen-lock warning waits for a PIN to exist (10 min), then gives
         *  up for this unlock; the next unlock asks again. */
        const val NO_LOCK_NOTICE_PIN_CHECK_MS = 2_000L
        const val NO_LOCK_NOTICE_PIN_CHECKS = 300
    }

    /**
     * Applies the chosen language before anything else exists.
     *
     * Resources are resolved from the context they are read through, so the language has to be in
     * place here — before the activity, before Compose. LocaleController.wrap is total: an
     * unreadable stored value yields the system language rather than an exception, because a
     * wallet that cannot start is one its owner cannot fix, and the setting that broke it is
     * exactly the one they would need to reach.
     */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(app.aroundtheblock.wallet.ui.locale.LocaleController.wrap(newBase))
    }

    @Inject lateinit var walletManager: WalletManager
    @Inject lateinit var pinManager: PinManager
    @Inject lateinit var foregroundVisits: ForegroundVisits
    @Inject lateinit var biometricAuth: BiometricAuth
    @Inject lateinit var keyStoreManager: KeyStoreManager
    @Inject lateinit var torManager: TorManager
    @Inject lateinit var walletConfigDao: WalletConfigDao
    /** The active wallet's database: its name and its own config row go to the auto-lock's one-time move. */
    @Inject lateinit var walletDatabase: app.aroundtheblock.wallet.core.db.WalletDatabase
    @Inject lateinit var digiScopeClient: DigiScopeClient
    @Inject lateinit var okHttpClient: OkHttpClient
    @Inject lateinit var assetManager: app.aroundtheblock.wallet.core.asset.AssetManager
    /** Asked at each auto-lock tick whether a file is playing. */
    @Inject lateinit var mediaPlayer: AssetMediaPlayer
    /** The reconcile client, built by Hilt on [okHttpClient] (Tor routing and DigiScope pins). */
    @Inject lateinit var dgbNodeClient: app.aroundtheblock.wallet.core.reconcile.DgbNodeClient

    @Inject lateinit var historyExport: app.aroundtheblock.wallet.ui.export.HistoryExport

    /**
     * The system's save dialog for "Export history". Registered here and not on the screen: opening it stops this
     * activity, which locks, and the lock takes the screen away before the answer comes.
     */
    private val exportFilePicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument(app.aroundtheblock.wallet.ui.export.HistoryCsv.MIME),
    ) { uri -> historyExport.picked(uri?.toString()) }

    /** Opens the dialog, with [name] offered, for an export the wallet may make now. */
    fun chooseExportFile(name: String) {
        if (!historyExport.asked()) return
        try {
            exportFilePicker.launch(name)
        } catch (e: android.content.ActivityNotFoundException) {
            historyExport.noPicker()
        }
    }

    /**
     * Pending Digi-ID URI from a deep link — opened once the wallet screen is showing. Snapshot
     * state, so a link that arrives while the wallet screen is already up opens at once instead of
     * waiting for the next route change (4.1.2 row 36); see [digiIdLinkToOpen].
     */
    var pendingDigiIdUri: String? by mutableStateOf(null)

    /**
     * Last touch/key, in `SystemClock.elapsedRealtime()` ms. Monotonic on purpose: wall time
     * moves under NTP/user edits and a jump would either lock instantly or never.
     * @Volatile because onUserInteraction stamps on the main thread and the tick reads it
     * after a Dispatchers.IO hop.
     */
    @Volatile private var lastInteractionMs: Long = android.os.SystemClock.elapsedRealtime()

    /**
     * When walletState last became Unlocked, same clock. A fingerprint unlock never reaches
     * onUserInteraction, so without this the idle clock kept running from the last touch and
     * the first tick after the unlock locked again — the Moto's endless sign-on loop.
     */
    @Volatile private var unlockedAtMs: Long = 0L

    /** A video or song that plays counts as using the wallet; main thread. */
    private val playbackActivity = PlaybackActivity()

    override fun onUserInteraction() {
        super.onUserInteraction()
        lastInteractionMs = android.os.SystemClock.elapsedRealtime()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // After a process death the saved navigation state would reopen the last screen with the
        // wallet locked underneath; only state this process wrote is restored (LOCK-PD).
        super.onCreate(
            ProcessRestorePolicy.stateToRestore(
                savedInstanceState,
                savedInstanceState?.getString(ProcessRestorePolicy.KEY),
            )
        )
        enableEdgeToEdge()
        // Before anything reads the intent, and before the NavHost exists: no launching intent
        // chooses a screen (NAV-DEEPLINK).
        app.aroundtheblock.wallet.ui.navigation.NavIntentExtras.strip(intent)
        // SEED-VIEW-AUTH: recreated (rotation) while a stop lock was deferred: re-arm its deadline.
        if (OwnCredentialPromptExemption.isDeferred()) scheduleDeferredStopLock()

        // Wipe-after-N backstop: if a prior wipe-after-N was interrupted (process
        // killed between PinManager returning ShouldWipe and the wallet wipe
        // completing) or could not be verified, run it again now — BEFORE any unlock
        // UI is shown — so we never present an unlock screen over a half-wiped wallet.
        // Rare recovery path; at cold start the native peer manager isn't running yet
        // so this is quick.
        //
        // The PIN store (hash, counters) is released by wipeThenReleasePin only after the
        // wipe verified, and the owed-wipe flag as soon as the seed is verifiably gone. No
        // loop follows from keeping them: this runs once per launch. Until the seed is gone
        // the wallet is still behind its PIN, and the unlock screen retries the wipe instead
        // of taking one.
        //
        // The same backstop finishes an erasure a fresh start left owed: a wipe that removed the seed
        // but not everything else ends its process, and this launch runs the wipe again before
        // anything else — never over a wallet stored since. It is asked at every launch for that.
        //
        // Once a wipe here has removed the seed it does not come back from the hand-over: this
        // process ends and a fresh one starts on onboarding — except in the launch that restart
        // itself made, which runs on whatever its own wipe found (FreshStartAfterWipe). The one
        // message is shown at most once per launch, including the one the restart carried.
        val incomplete = FreshStartAfterWipe.atLaunch(
            this,
            wipeOwed = pinManager.wipeOwedAtLaunch(),
            walletStored = walletManager.hasSavedWallet(),
            launch = intent,
            recreated = savedInstanceState != null,
            wipe = { kotlinx.coroutines.runBlocking { walletManager.wipeThenReleasePin(pinManager) } },
        )
        if (incomplete) {
            android.util.Log.e("MainActivity", "the wipe owed at this launch did not complete")
            app.aroundtheblock.wallet.ui.components.showWipeIncompleteNotice(this)
        }
        if (FreshStartAfterWipe.exportLeft(intent, recreated = savedInstanceState != null)) {
            app.aroundtheblock.wallet.ui.components.showAfterWipeNotice(this, R.string.export_may_be_left_unnamed)
        }

        // Capture digiid:// deep link from launching intent
        handleDigiIdIntent(intent)

        // App-wide settings are decided from the install's own state, never from a wallet's
        // database: since multi-wallet step 1 every wallet has its own, and one just added holds no
        // config row. Tor: a new install is one whose Tor setting was never written, so adding,
        // switching or removing a wallet cannot change it.
        torManager.applyNewInstallDefaults()
        // Auto-lock: one value for every wallet, moved once out of the legacy wallet's database.
        lifecycleScope.launch(Dispatchers.IO) { moveLegacyAutoLockTimeout() }

        // If the wallet is already unlocked at launch (e.g. biometric kept the
        // session alive), start the foreground sync service immediately so the
        // user sees live sync progress as soon as the wallet screen renders.
        if (walletManager.walletState.value is WalletState.Unlocked) {
            startSyncService()
        }

        // Silently run post-upgrade reconcile once per version bump.
        // Waits for the first Unlocked state (biometric auto-unlock or PIN),
        // then hands off to PostUpgradeReconciler which internally debounces
        // for peer connectivity before hitting the node.
        //
        // hydrateFailedFlag here so the UI banner reflects a prior-process
        // failure even before this new attempt has had time to resolve.
        PostUpgradeReconciler.hydrateFailedFlag(applicationContext)
        lifecycleScope.launch {
            walletManager.walletState
                .filterIsInstance<WalletState.Unlocked>()
                .first()
            // Tor on and still starting: its requests would be held and then refused, which this
            // reconcile reports as a failed balance refresh. Wait for Tor (or the announced
            // clearnet fallback, or Tor turned off) first.
            while (app.aroundtheblock.wallet.di.NetworkModule.torRoute(torManager) is app.aroundtheblock.wallet.core.tor.TorRoute.Blocked) {
                delay(2_000L)
            }
            PostUpgradeReconciler.runIfNeeded(applicationContext, dgbNodeClient, assetManager)
        }

        // In-foreground inactivity lock. Settings → Security's auto-lock timeout was stored
        // in WalletConfigEntity and read by nothing (2026-08-30 external audit): onStop()
        // covers backgrounding, but a phone left unlocked face-up stayed on the wallet
        // graph indefinitely. RESUMED-scoped so the loop is suspended while backgrounded
        // (onStop already locked) and cannot fire during the PIN screen's own lifecycle
        // churn. The timeout is the app-wide one (AutoLockPrefs, the same for every wallet), read
        // on every tick, on IO, so a change in Settings takes effect without a restart.
        // lockUi() is state-only — the existing LaunchedEffect(walletState) in AppNavigation
        // routes Locked → "unlock"; nothing here navigates and nothing here touches native.
        // No stored timeout (nothing is stored until one is chosen) means the default, not
        // "no lock"; a failed read is the only thing that skips a tick.
        // Every unlock path — PIN, fingerprint, restore — ends in this state, so stamp it here
        // rather than in each screen. Not lifecycle-scoped: an unlock that lands while the
        // biometric sheet has us paused must still count.
        lifecycleScope.launch {
            walletManager.walletState.collect { state ->
                if (state is WalletState.Unlocked) unlockedAtMs = android.os.SystemClock.elapsedRealtime()
            }
        }
        // TX-QUEUE PR 7: the clock of "Cannot check yet" counts time with the app open, so it runs here.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.aroundtheblock.wallet.service.UnconfirmedSendsWatch.whileOpen(applicationContext)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(AUTO_LOCK_TICK_MS)
                    if (walletManager.walletState.value !is WalletState.Unlocked) continue
                    val (timeoutMs, hasPin) = withContext(Dispatchers.IO) {
                        runCatching {
                            autoLockTimeoutOrDefault(AutoLockPrefs.storedTimeoutMs(applicationContext)) to pinManager.pinAssumedForLock()
                        }
                            .onFailure { android.util.Log.w("MainActivity", "auto-lock: config read failed, skipping tick", it) }
                            .getOrNull()
                    } ?: continue
                    val now = android.os.SystemClock.elapsedRealtime()
                    val last = playbackActivity.lastUsedAt(
                        touchedAt = maxOf(lastInteractionMs, unlockedAtMs),
                        playing = (mediaPlayer.state.value as? PlaybackState.Ready)?.playing == true,
                        now = now,
                    )
                    if (shouldAutoLock(walletManager.walletState.value, hasPin, last, unlockedAtMs, now, timeoutMs)) {
                        android.util.Log.i("MainActivity", "auto-lock: idle ${(now - maxOf(last, unlockedAtMs)) / 1000}s >= ${timeoutMs / 1000}s — locking UI")
                        walletManager.lockUi()
                    }
                }
            }
        }

        setContent {
            DigiByteTheme {
                // One-time upgrade dialog: shown only when a Phase 1 wallet is
                // first opened after the Phase 2 update.
                var showTorPrompt by remember { mutableStateOf(false) }
                val promptCallback: (Boolean) -> Unit = { enabled ->
                    // The answer is the install's Tor setting (TorManager); the wallet database
                    // gets no copy of it, only the "prompt shown" mark its own row carries.
                    torManager.isEnabled = enabled
                    torManager.upgradePromptShown = true
                    lifecycleScope.launch(Dispatchers.IO) {
                        val cfg = walletConfigDao.get()
                        if (cfg != null) {
                            walletConfigDao.upsert(cfg.copy(torPromptShown = true))
                        }
                    }
                    showTorPrompt = false
                }

                // Tor is disabled by default and no longer promoted — its no-exec
                // SOCKS peer-routing is broken (roadmapped). Suppress the legacy
                // "enable Tor?" first-launch prompt for upgrading Phase-1 wallets:
                // mark it shown WITHOUT offering it, so nobody is nudged into a
                // non-functional feature. Tor remains an opt-in in Settings.
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    val cfg = withContext(Dispatchers.IO) { walletConfigDao.get() }
                    if (cfg != null && !cfg.torPromptShown) {
                        torManager.upgradePromptShown = true
                        withContext(Dispatchers.IO) {
                            walletConfigDao.upsert(cfg.copy(torPromptShown = true))
                        }
                    }
                }

                if (showTorPrompt) {
                    AlertDialog(
                        onDismissRequest = { promptCallback(false) },
                        title = { Text(stringResource(R.string.tor_title)) },
                        text = {
                            Text(
                                stringResource(R.string.tor_body)
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { promptCallback(true) }) {
                                Text(stringResource(R.string.tor_enable))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { promptCallback(false) }) {
                                Text(stringResource(R.string.common_not_now))
                            }
                        }
                    )
                }

                // Self-update from GitHub: sideload builds only. The play flavor's version is empty —
                // Play updates the app itself and forbids any other way (see src/play).
                app.aroundtheblock.wallet.update.SelfUpdatePrompt(okHttpClient, torManager)

                // Background-sync (battery optimization) nudge. Doze / One UI suspends the
                // whole process when the screen is off, dropping peers to 0 until the app is
                // reopened. Battery-exempting the app is the single biggest prevention lever.
                // Show ONCE, only for an unlocked-and-not-yet-exempt wallet; a Settings entry
                // re-opens it anytime. Uses the Play-safe settings-list intent (no permission).
                // Notification permission (Android 13+). Without it the sync service still runs but its
                // ongoing notification is hidden, so the user cannot see that sync is working or stop
                // it — and a foreground service is meant to be visible. Asked ONCE, after the PIN exists
                // (same reason as the battery prompt below).
                val notificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
                ) { }
                val walletStateForNotif by walletManager.walletState.collectAsState()
                androidx.compose.runtime.LaunchedEffect(walletStateForNotif) {
                    if (android.os.Build.VERSION.SDK_INT < 33) return@LaunchedEffect
                    if (walletStateForNotif !is app.aroundtheblock.wallet.core.WalletState.Unlocked) return@LaunchedEffect
                    while (!pinManager.pinKnownToExist()) kotlinx.coroutines.delay(500)
                    val prefs = this@MainActivity.getSharedPreferences("dgb_settings", android.content.Context.MODE_PRIVATE)
                    val granted = ContextCompat.checkSelfPermission(
                        this@MainActivity, android.Manifest.permission.POST_NOTIFICATIONS
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (!granted && !prefs.getBoolean("notification_permission_asked", false)) {
                        prefs.edit().putBoolean("notification_permission_asked", true).apply()
                        notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                }

                var showBatteryPrompt by remember { mutableStateOf(false) }
                var batteryPromptChecked by remember { mutableStateOf(false) }
                // OBSERVE the wallet state (don't snapshot it once): at app launch the wallet
                // is Locked on the PIN screen, so we must wait until it becomes Unlocked.
                // Check once per app session, respect a permanent "Not now" pref.
                val walletState by walletManager.walletState.collectAsState()
                androidx.compose.runtime.LaunchedEffect(walletState) {
                    if (walletState is app.aroundtheblock.wallet.core.WalletState.Unlocked && !batteryPromptChecked) {
                        // Never before the PIN exists. Since RESTORE-PIN-FIRST no setup unlocks a
                        // wallet before its PIN (a restore used to, on the date screen, which put
                        // this dialog on top of PIN setup); the wait stays as the guard.
                        while (!pinManager.pinKnownToExist()) kotlinx.coroutines.delay(500)
                        batteryPromptChecked = true
                        val prefs = this@MainActivity.getSharedPreferences(
                            "dgb_settings", android.content.Context.MODE_PRIVATE)
                        if (!prefs.getBoolean("battery_prompt_dismissed", false) &&
                            !app.aroundtheblock.wallet.util.BatteryOptimization.isExempt(this@MainActivity)
                        ) {
                            showBatteryPrompt = true
                        }
                    }
                }
                if (showBatteryPrompt) {
                    AlertDialog(
                        onDismissRequest = { showBatteryPrompt = false },
                        title = { Text(stringResource(R.string.battery_title)) },
                        text = {
                            Text(
                                stringResource(R.string.battery_body) +
                                (if (app.aroundtheblock.wallet.util.BatteryOptimization.isSamsung)
                                    stringResource(R.string.battery_body_samsung)
                                 else "")
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                app.aroundtheblock.wallet.util.BatteryOptimization.openBatterySettings(this@MainActivity)
                                showBatteryPrompt = false
                            }) { Text(stringResource(R.string.battery_open_settings)) }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                this@MainActivity.getSharedPreferences(
                                    "dgb_settings", android.content.Context.MODE_PRIVATE)
                                    .edit().putBoolean("battery_prompt_dismissed", true).apply()
                                showBatteryPrompt = false
                            }) { Text(stringResource(R.string.common_not_now)) }
                        }
                    )
                }

                // KS-LOCK-WARN: a phone with no secure screen lock is warned at every cold start,
                // once the wallet is unlocked behind its PIN, existing wallets included, until it
                // has one. "Not now" quiets it for this process only. When the user comes back from
                // Android's lock settings with a lock set, the open wallet's seed key is bound now.
                var showNoLockNotice by remember { mutableStateOf(false) }
                androidx.compose.runtime.LaunchedEffect(walletState) {
                    if (walletState !is app.aroundtheblock.wallet.core.WalletState.Unlocked) return@LaunchedEffect
                    val deviceSecure = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { keyStoreManager.isDeviceSecure() }.getOrDefault(false)
                    }
                    if (app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.consumeSentToSettings() && deviceSecure) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            walletManager.bindSeedKeyNowIfPending()
                        }
                    }
                    // Cheap check first: a phone with a lock owes nothing and pays nothing more here.
                    if (!app.aroundtheblock.wallet.ui.onboarding.noScreenLockWarningOwed(
                            deviceSecure = deviceSecure,
                            dismissedThisProcess = app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.dismissedThisProcess,
                            onScreen = app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.onScreen,
                        )
                    ) return@LaunchedEffect
                    // Only behind a PIN. PIN setup saves the PIN before the wallet opens, so this
                    // nearly always answers at once; the wait is bounded and off the main thread.
                    var pinChecks = 0
                    while (!kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { pinManager.pinKnownToExist() }.getOrDefault(false) }) {
                        if (++pinChecks > NO_LOCK_NOTICE_PIN_CHECKS) return@LaunchedEffect
                        kotlinx.coroutines.delay(NO_LOCK_NOTICE_PIN_CHECK_MS)
                    }
                    val status = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { walletManager.seedKeyStatus() }.getOrNull()
                    }
                    if (status == app.aroundtheblock.wallet.core.security.SeedKeyStatus.NO_LOCK_SCREEN &&
                        !app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.onScreen &&
                        !app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.dismissedThisProcess
                    ) {
                        showNoLockNotice = true
                    }
                }
                // Decided again as it is drawn (the flags are snapshot state): a create or a first-run restore runs this
                // effect and PIN setup's check together, and this one can decide before setup's copy
                // is up. It yields to that copy, never outlives a "Not now", and never draws over a
                // locked wallet.
                if (showNoLockNotice && !showBatteryPrompt &&
                    walletState is app.aroundtheblock.wallet.core.WalletState.Unlocked &&
                    !app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.onScreen &&
                    !app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.dismissedThisProcess
                ) {
                    app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNotice(
                        onSetLock = {
                            app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.markSentToSettings()
                            showNoLockNotice = false
                            app.aroundtheblock.wallet.ui.onboarding.openScreenLockSettings(this@MainActivity)
                        },
                        onDismiss = {
                            app.aroundtheblock.wallet.ui.onboarding.NoScreenLockNoticeFlags.notNow()
                            showNoLockNotice = false
                        },
                    )
                }

                // 4.1.7: a CSV file an earlier process left incomplete. Named only behind the lock.
                if (walletState is app.aroundtheblock.wallet.core.WalletState.Unlocked) {
                    app.aroundtheblock.wallet.ui.export.LeftBeforeNotice(historyExport)
                }

                AppNavigation(
                    walletManager = walletManager,
                    pinManager = pinManager,
                    biometricAuth = biometricAuth,
                    keyStoreManager = keyStoreManager,
                    digiScopeClient = digiScopeClient
                )
            }
        }
    }

    /**
     * Lock the wallet UI when the activity goes to background.
     * SyncService continues running but the user must re-enter PIN/biometric
     * when they return to the app. This prevents unauthorized access if
     * someone picks up an unlocked phone.
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(ProcessRestorePolicy.KEY, ProcessRestorePolicy.processToken)
    }

    override fun onStop() {
        super.onStop()
        // INT-2026-11-19-B: a PIN entered for a first-run setup is held for this stay in the
        // foreground only. With no wallet on the selected network there is no lock below to re-gate
        // it. A rotation or a language change is not leaving.
        if (!isChangingConfigurations) foregroundVisits.left()
        // Every wallet, PIN or not, as iOS's enterBackground: the "reached Synced this session"
        // latch must be earned again after a resume.
        walletManager.enterBackground()
        // UI-only lock — requires PIN/biometric to re-enter the app.
        // Does NOT call NativeBridge.lockSession() — the native seed stays
        // in memory so SyncService can continue syncing in the background.
        // SEED-VIEW-AUTH: only the stop caused by our own confirm activity is deferred
        // (OwnCredentialPromptExemption); any other stop locks now. A deferral is resolved at the
        // next resume, by the deadline timer, a user-leave hint or onDestroy, and keeps the UI
        // unlocked only on proof the confirm succeeded.
        if (OwnCredentialPromptExemption.consumeForStop(android.os.SystemClock.elapsedRealtime())) {
            scheduleDeferredStopLock()
        } else if (walletManager.walletState.value is WalletState.Unlocked) {
            walletManager.lockUi()
        }
    }

    private val stopLockHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** The deadline: still stopped when the bound runs out, so the deferred stop locks. */
    private val deferredStopLock = Runnable {
        if (OwnCredentialPromptExemption.resolveOnTimer()) lockUiIfUnlocked()
    }

    private fun scheduleDeferredStopLock() {
        stopLockHandler.removeCallbacks(deferredStopLock)
        stopLockHandler.postDelayed(deferredStopLock,
            OwnCredentialPromptExemption.remainingMs(android.os.SystemClock.elapsedRealtime()))
    }

    private fun lockUiIfUnlocked() {
        if (walletManager.walletState.value is WalletState.Unlocked) walletManager.lockUi()
    }

    /** Resume decision for a deferred stop; API 29 posts it, so the queued success callback runs first. */
    private fun resolveDeferredStopOnResume() {
        if (!OwnCredentialPromptExemption.isDeferred()) return
        stopLockHandler.removeCallbacks(deferredStopLock)
        val decide = Runnable {
            if (OwnCredentialPromptExemption.resolveOnResume(android.os.SystemClock.elapsedRealtime())) lockUiIfUnlocked()
        }
        if (OwnCredentialPromptExemption.deferredVia() == OwnCredentialPromptExemption.Via.API29_FRAMEWORK) {
            stopLockHandler.post(decide)
        } else {
            decide.run()
        }
    }

    /**
     * API <= 28: androidx.biometric launches the confirm through here; arms only for that intent.
     * Overrides the deprecated platform pair androidx.biometric 1.1.0 still uses (a compiler warning).
     */
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        OwnCredentialPromptExemption.onActivityLaunch(
            android.os.SystemClock.elapsedRealtime(), android.os.Build.VERSION.SDK_INT, intent.action, requestCode)
        super.startActivityForResult(intent, requestCode, options)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        OwnCredentialPromptExemption.onActivityResult(requestCode, resultCode)
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (OwnCredentialPromptExemption.onUserLeaveHint()) {
            stopLockHandler.removeCallbacks(deferredStopLock)
            lockUiIfUnlocked()
        }
    }

    override fun onDestroy() {
        stopLockHandler.removeCallbacks(deferredStopLock)
        // A rotation keeps the deferral for the recreated activity (onCreate re-arms the deadline);
        // any other destroy means the confirm's answer can no longer come back here.
        if (!isChangingConfigurations && OwnCredentialPromptExemption.resolveOnDestroy()) lockUiIfUnlocked()
        super.onDestroy()
    }

    /**
     * Defensive reconnect on foreground return.
     *
     * The SyncService runs a 10s peer-keepalive loop that should already
     * re-inject bloom peers and call startSync when peerCount drops to 0
     * (commit b1d26f2f). In practice users have hit a state where the app
     * has been backgrounded for hours, returns with 0 peers, and doesn't
     * recover on its own — likely the keepalive coroutine stalling through
     * Doze or dying silently on an uncaught throwable.
     *
     * As a user-visible recovery path: any time the activity comes to
     * foreground with the wallet unlocked and peerCount == 0, call
     * startSync() directly. The native bridge's startSync re-injects the
     * priority peer list and invokes BRPeerManagerConnect, which is
     * idempotent — safe to call when already connected. This gives the
     * user "reopen the app to reconnect" as a reliable escape hatch
     * alongside the keepalive's try/catch hardening in SyncService.
     */
    override fun onResume() {
        super.onResume()
        resolveDeferredStopOnResume()
        // Returning to the foreground is the interaction: without this, an unlock after a
        // long background sits on a stale stamp and the very first tick locks the wallet
        // the user just opened.
        lastInteractionMs = android.os.SystemClock.elapsedRealtime()
        if (walletManager.walletState.value !is WalletState.Unlocked) return
        // getPeerCount() takes the native peer-manager lock (PEER_GUARD), which the
        // keepalive sweep can hold for up to ~K×10s while pinging half-dead peer
        // sockets. Reading it — and the follow-up reconnect decision — must happen
        // off the main thread so onResume always returns immediately; it must NEVER
        // call getPeerCount() directly here (that's the ANR).
        lifecycleScope.launch(Dispatchers.IO) {
            val peers = try { NativeBridge.getPeerCount() } catch (_: Throwable) { -1 }
            // Don't kick a direct startSync while Tor is enabled and still
            // bootstrapping — peers would dial direct before the SOCKS proxy is wired,
            // leaking the IP. Once Tor reaches Connected (bootstrap 100%) or fails, the
            // proxy is set / we've degraded, and this kick connects through Tor / direct.
            val torState = torManager.state.value
            val torComingUp = torManager.isEnabled &&
                (torState is TorState.Connecting || torState is TorState.Starting)
            if (peers == 0 && !torComingUp) {
                android.util.Log.i("MainActivity", "onResume with peerCount=0 — re-kicking SyncService for full recovery")
                // Route through the service (onStartCommand re-kick) so it re-arms its
                // watchdogs AND runs the FULL recovery: recreate the manager, re-inject the
                // canon filter peers, then restart. A bare forceReconnect+startSync here
                // omits re-injecting the canon set, so the fresh manager can come up with
                // no good CF peers and re-wedge. This is the OS-background-freeze 0-peer
                // dead-loop revival — onResume is the reliable trigger the frozen watchdogs lost.
                runCatching { startSyncService() }
            }
        }
    }

    /**
     * The auto-lock timeout's one-time move out of the legacy wallet's database into [AutoLockPrefs],
     * where every wallet reads it (multi-wallet step 1: one PIN, one lock policy). Which database may
     * answer it is decided in core, by [AutoLockPrefs.readLegacy], where it is tested: only legacy's
     * mainnet `wallet.db` from disk holds the 4.1.4 timeout, and another wallet's, testnet's or this
     * session's temporary database says nothing about it. This hands that decision the facts about
     * the database this process has open, and nothing else: the wallet it was opened for, its name
     * (null for the temporary one) and its own config row. Until the move is answered the lock
     * enforces the default (60 s, the shortest option). A timeout chosen since the update is never
     * overwritten.
     *
     * The Tor defaults need no such step: the Tor setting was always the install's (TorManager).
     */
    private suspend fun moveLegacyAutoLockTimeout() {
        AutoLockPrefs.migrateFromLegacy(applicationContext) {
            AutoLockPrefs.readLegacy(
                ActiveWallet.scope(applicationContext),
                walletDatabase.openHelper.databaseName,
                walletDatabase.walletConfigDao(),
            )
        }
    }

    /**
     * Start the SPV sync foreground service.
     * Safe to call multiple times — the service is START_STICKY and Android
     * delivers subsequent starts as additional onStartCommand calls which the
     * service ignores once already running.
     */
    internal fun startSyncService() {
        // Same crash class as DGB-1006: a caller-side FGS start can be denied with
        // ForegroundServiceStartNotAllowedException on Android 12+ (dataSync budget spent), which
        // here would crash the app on launch. Swallow it — the service is START_STICKY and
        // onResume / the keepalive watchdog re-kick it once the budget resets.
        try {
            val intent = Intent(this, SyncService::class.java)
            ContextCompat.startForegroundService(this, intent)
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "startSyncService: startForegroundService threw", t)
        }
    }

    override fun onNewIntent(intent: Intent) {
        // Before any listener sees it (NAV-DEEPLINK).
        app.aroundtheblock.wallet.ui.navigation.NavIntentExtras.strip(intent)
        super.onNewIntent(intent)
        handleDigiIdIntent(intent)
    }

    private fun handleDigiIdIntent(intent: Intent?) {
        // MSG-LEN: a digiid:// link over DigiIdRequest.MAX_URI_LENGTH is not taken in.
        val uri = DigiIdDeepLink.accepted(intent?.data?.toString())
        if (uri != null) {
            pendingDigiIdUri = uri
            // Host only, never the URI. The URI carries the challenge nonce, and a logged
            // nonce is a replayable authentication for anything able to read logcat.
            // DigiIdManager already logs only request.domain; this is the same rule. The host
            // comes from whoever sent the link, so it is logged as printable ASCII only.
            android.util.Log.i("MainActivity", "Captured Digi-ID deep link for ${DigiIdDeepLinkLog.host(intent?.data?.host)}")
        }
    }
}
