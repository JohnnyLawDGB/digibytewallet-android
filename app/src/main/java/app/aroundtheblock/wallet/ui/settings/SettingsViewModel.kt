package app.aroundtheblock.wallet.ui.settings

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.dandelion.Broadcaster
import app.aroundtheblock.wallet.core.db.dao.WalletConfigDao
import app.aroundtheblock.wallet.core.db.entity.WalletConfigEntity
import app.aroundtheblock.wallet.core.isTestnet
import app.aroundtheblock.wallet.core.model.SyncFrontier
import app.aroundtheblock.wallet.core.model.SyncStage
import app.aroundtheblock.wallet.core.model.SyncState
import app.aroundtheblock.wallet.core.model.deriveSyncFrontier
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinVerifyResult
import app.aroundtheblock.wallet.core.settings.AutoLockPrefs
import app.aroundtheblock.wallet.core.settings.CustomNode
import app.aroundtheblock.wallet.core.settings.CustomNodePrefs
import app.aroundtheblock.wallet.core.settings.OwnNodeUri
import app.aroundtheblock.wallet.core.tor.TorManager
import app.aroundtheblock.wallet.core.tor.TorState
import app.aroundtheblock.wallet.service.OwnNodePlan
import app.aroundtheblock.wallet.service.SyncService
import app.aroundtheblock.wallet.ui.navigation.autoLockTimeoutOrDefault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val walletManager: WalletManager,
    private val pinManager: PinManager,
    private val walletConfigDao: WalletConfigDao,
    private val torManager: TorManager,
    private val priceProvider: app.aroundtheblock.wallet.core.PriceProvider,
) : ViewModel() {

    // ── Sync / network state ──────────────────────────────────────────────────
    val syncState: StateFlow<SyncState> = walletManager.syncState

    private val _peerCount = MutableStateFlow(0)
    val peerCount: StateFlow<Int> = _peerCount.asStateFlow()

    private val _lastBlockHeight = MutableStateFlow(0L)
    val lastBlockHeight: StateFlow<Long> = _lastBlockHeight.asStateFlow()

    private val _estimatedHeight = MutableStateFlow(0L)
    val estimatedHeight: StateFlow<Long> = _estimatedHeight.asStateFlow()

    /** Compact-filter chain tip — the FUNCTIONAL sync frontier in CF-only mode.
     *  Polled alongside the other network stats in [refreshNetworkStats]. */
    private val _cfTip = MutableStateFlow(0L)

    /** CF scan-ledger counters (Phase-1 observe-only): scanned-through height,
     *  outstanding, gave-up, and pending. Polled in [refreshNetworkStats]. */
    private val _cfLedgerCounts = MutableStateFlow(CfLedgerCounts())
    val cfLedgerCounts: StateFlow<CfLedgerCounts> = _cfLedgerCounts.asStateFlow()

    /** CF scan-ledger hole ranges as "start–end" strings (Phase-1 observe-only). */
    private val _cfLedgerHoles = MutableStateFlow<List<String>>(emptyList())
    val cfLedgerHoles: StateFlow<List<String>> = _cfLedgerHoles.asStateFlow()

    /** Stable sync-target tip: a native monotonic high-water mark of the header
     *  height + peer estimate (see [deriveStableTipPeriodically]) — no HTTP tip
     *  call. 0 until first poll; matches the main wallet screen's denominator. */
    private val _externalTip = MutableStateFlow(0L)

    /** CF SCAN frontier (`getLowestNeededHeight()`) — the only honest progress
     *  signal under the paced convoy, which deliberately holds the header/cfheader
     *  frontiers a full CF_CONVOY_WINDOW ahead of it. 0 before the ledger exists. */
    private val _scanFrontier = MutableStateFlow(0L)

    /** True while an abandoned compact-filter band awaits recovery — withholds
     *  "Synced" here exactly as it does on the main screen. */
    private val _abandonedBandUnrecovered = MutableStateFlow(false)

    /** CF-gated sync frontier — the SAME derivation ([deriveSyncFrontier]) the
     *  main wallet screen uses, through the same process-wide session (its
     *  "reached Synced this session" latch), so the Network Info screen shares its
     *  CF-gated STAGE and can't categorically diverge (e.g. show "Synced" while
     *  cfheaders lags, or "Syncing" while the main card shows Synced). Inputs are polled per-VM, so the exact block number can differ by
     *  a poll interval during active sync; it converges in steady state. */
    val syncFrontier: StateFlow<SyncFrontier> = combine(
        syncState, _peerCount, _lastBlockHeight, _estimatedHeight, _externalTip, _cfTip,
        _scanFrontier, _abandonedBandUnrecovered,
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        // Through the process-wide session, as the main card does: the same
        // "reached Synced this session" latch, so the lead rule reads the same here.
        walletManager.syncFrontierSession.derive(
            state = values[0] as SyncState,
            peerCount = values[1] as Int,
            currentHeight = values[2] as Long,
            targetHeight = values[3] as Long,
            externalTip = values[4] as Long,
            cfTip = values[5] as Long,
            // Same convoy re-key + band gate as the main wallet screen. If only one
            // of the two surfaces took these, Network Info would go back to claiming
            // "Synced" while the main card honestly showed a scan still descending —
            // the exact categorical divergence deriveSyncFrontier exists to prevent.
            scanFrontier = values[6] as Long,
            abandonedBandUnrecovered = values[7] as Boolean,
        )
    }.stateIn(
        viewModelScope, SharingStarted.Eagerly,
        SyncFrontier(stage = SyncStage.Connecting, currentBlock = 0L, targetBlock = 0L, progressFraction = 0f)
    )

    // ── Wallet config ─────────────────────────────────────────────────────────
    private val _config = MutableStateFlow(WalletConfigEntity())
    val config: StateFlow<WalletConfigEntity> = _config.asStateFlow()

    /** Legacy, unread by any screen — see the note where setFiatCurrency used to be. */
    @Deprecated("The display currency lives in DisplayCurrencyStore; this is migration-only state.")
    val fiatCurrency: StateFlow<String> = _config.map { it.fiatCurrency }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "USD")

    /**
     * Settings → Security → Auto-lock: the app-wide value ([AutoLockPrefs]), the one the inactivity
     * lock enforces in every wallet. Not the wallet database's column, which is the active wallet's
     * since multi-wallet step 1.
     *
     * Observed, never copied: the launch's one-time move lands off the main thread and can land after
     * this screen has opened, and a copy taken here would show the default while the lock enforces
     * the moved value. The stored value as the screen opens, then each change
     * [AutoLockPrefs.timeoutFlow] hears: the move, the setter below, the wipe.
     */
    val autoLockTimeout: StateFlow<Long> = AutoLockPrefs.timeoutFlow(context)
        .map(::autoLockTimeoutOrDefault)
        .stateIn(viewModelScope, SharingStarted.Eagerly, autoLockTimeoutOrDefault(AutoLockPrefs.storedTimeoutMs(context)))

    // ── Tor state ─────────────────────────────────────────────────────────────
    /** Live Tor state from TorManager. */
    val torState: StateFlow<TorState> = torManager.state

    /** Whether Tor routing is currently enabled in user preferences. */
    private val _torEnabled = MutableStateFlow(torManager.isEnabled)
    val torEnabled: StateFlow<Boolean> = _torEnabled.asStateFlow()

    // ── Dandelion broadcast privacy ───────────────────────────────────────────
    /** Whether Dandelion stem submission is enabled (default OFF / opt-in). Persisted to
     *  the dgb_dandelion pref so SyncService.injectDandelionPeers reads it on sync start. */
    private val _dandelionEnabled = MutableStateFlow(
        context.getSharedPreferences("dgb_dandelion", Context.MODE_PRIVATE)
            .getBoolean("enabled", false)
    )
    val dandelionEnabled: StateFlow<Boolean> = _dandelionEnabled.asStateFlow()

    /** Toggle Dandelion stem submission: apply it to the broadcaster (Kotlin mirror +
     *  C-core gate) and persist the pref that sync start re-applies. */
    fun setDandelionEnabled(enabled: Boolean) {
        _dandelionEnabled.value = enabled
        Broadcaster.applySetting(enabled)
        context.getSharedPreferences("dgb_dandelion", Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", enabled).apply()
    }

    // ── Beta update channel ──────────────────────────────────────────────────
    /** Whether the update check may offer PRERELEASES (default OFF / opt-in).
     *
     *  GitHub's /releases/latest excludes prereleases, so a `-beta` tag notifies nobody.
     *  That is deliberate — a build with unverified surface must not be pushed to every
     *  user — but it leaves testers with no way to be told a beta exists. This opt-in
     *  switches UpdateChecker to the full /releases list for people who asked for it. */
    private val _betaUpdatesEnabled = MutableStateFlow(
        context.getSharedPreferences("dgb_settings", Context.MODE_PRIVATE)
            .getBoolean("beta_updates", false)
    )
    val betaUpdatesEnabled: StateFlow<Boolean> = _betaUpdatesEnabled.asStateFlow()

    fun setBetaUpdatesEnabled(enabled: Boolean) {
        _betaUpdatesEnabled.value = enabled
        context.getSharedPreferences("dgb_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("beta_updates", enabled).apply()
    }

    // ── Show prices (Settings → Display; owner decision for both apps, 2026-11-09) ──
    /** Off: no price request anywhere and no fiat figure anywhere. Default on. */
    val pricesShown: StateFlow<Boolean> = app.aroundtheblock.wallet.core.settings.PricePrefs.enabled(context)

    fun setPricesShown(on: Boolean) {
        // The switch first: a fetch already out checks it before it writes the cache.
        app.aroundtheblock.wallet.core.settings.PricePrefs.setEnabled(context, on)
        // Off drops the cached price. Not cancelled by leaving the screen.
        if (!on) viewModelScope.launch(kotlinx.coroutines.NonCancellable) { runCatching { priceProvider.clearCache() } }
    }

    // ── Network selection (dev-gated Advanced section; Task 6) ───────────────
    /**
     * Whether the persisted network selection is testnet. Read from the SAME
     * network-independent `dgb_settings` store that DigiByteApp.onCreate()'s
     * applyNetworkSelection() consults at process start (see
     * app.aroundtheblock.wallet.core.NetworkState) — this VM never touches the per-network
     * suffixed prefs/DB, only the selector pref itself.
     */
    private val _networkTestnetEnabled = MutableStateFlow(
        context.getSharedPreferences("dgb_settings", Context.MODE_PRIVATE)
            .getBoolean("dgb_network_testnet", false)
    )
    val networkTestnetEnabled: StateFlow<Boolean> = _networkTestnetEnabled.asStateFlow()

    /**
     * Persist the network selection and restart the app so DigiByteApp
     * .onCreate() re-reads the pref and calls NativeBridge.setNetwork()
     * before any wallet/peer-manager state is created. A live in-place
     * switch is out of scope (design doc §7.2 — restart-to-apply chosen).
     *
     * Uses commit() (not apply()) so the write is guaranteed durable on disk
     * before Runtime.exit(0) tears down the process — apply()'s async write
     * could otherwise race the exit and silently not persist.
     */
    fun setNetworkTestnet(enabled: Boolean) {
        context.getSharedPreferences("dgb_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("dgb_network_testnet", enabled).commit()
        app.aroundtheblock.wallet.AppRestart.restart(context)
    }

    // ── Custom / own node (Advanced section) ──────────────────────────────────
    private val _customNodeEnabled = MutableStateFlow(CustomNodePrefs.isEnabled(context))
    val customNodeEnabled: StateFlow<Boolean> = _customNodeEnabled.asStateFlow()

    private val _customNodeHostPort = MutableStateFlow(CustomNodePrefs.hostPort(context) ?: "")
    val customNodeHostPort: StateFlow<String> = _customNodeHostPort.asStateFlow()

    private val _customNodeLabel = MutableStateFlow(CustomNodePrefs.label(context))
    val customNodeLabel: StateFlow<String?> = _customNodeLabel.asStateFlow()

    private val _customNodeExclusive = MutableStateFlow(CustomNodePrefs.isExclusive(context))
    val customNodeExclusive: StateFlow<Boolean> = _customNodeExclusive.asStateFlow()

    /** Outcome of [pairFromUri]. NET_MISMATCH is a soft warning — the pairing is still
     *  persisted + enabled; the caller decides whether to surface a confirmation prompt. */
    enum class PairResult { OK, INVALID, NET_MISMATCH }

    fun setCustomNodeEnabled(enabled: Boolean) {
        CustomNodePrefs.setEnabled(context, enabled)
        _customNodeEnabled.value = enabled
        // Applies immediately: SyncService's ACTION_APPLY_OWN_NODE reruns the exact
        // keepalive reconnect triple (forceReconnect → re-inject → startSync), so
        // injectCustomNode() picks up the fresh isEnabled() and either pins the node
        // (true) or clears the pinned peer (false) without an app restart.
        applyOwnNodeNow()
    }

    /** Validate + persist the host:port. Returns false (persists nothing) if invalid. */
    fun saveCustomNodeHostPort(raw: String): Boolean {
        val defaultPort = if (isTestnet(context)) CustomNode.TESTNET_DEFAULT_PORT
                          else CustomNode.MAINNET_DEFAULT_PORT
        val parsed = CustomNode.parse(raw, defaultPort) ?: return false
        CustomNodePrefs.setHostPort(context, parsed.asHostPort())
        _customNodeHostPort.value = parsed.asHostPort()
        return true
    }

    /** Parse a dgbnode:// URI (or raw host:port), persist + enable it as the pinned
     *  own node. NET_MISMATCH is a soft warning — the pairing is still persisted
     *  since [OwnNodeUri.net] is caller-declared metadata, not verified on-wire. */
    fun pairFromUri(raw: String): PairResult {
        val defaultPort = if (isTestnet(context)) CustomNode.TESTNET_DEFAULT_PORT
                          else CustomNode.MAINNET_DEFAULT_PORT
        val uri = OwnNodeUri.parse(raw, defaultPort) ?: return PairResult.INVALID
        CustomNodePrefs.setHostPort(context, uri.node.asHostPort())
        CustomNodePrefs.setLabel(context, uri.label)
        CustomNodePrefs.setEnabled(context, true)
        _customNodeHostPort.value = uri.node.asHostPort()
        _customNodeLabel.value = uri.label
        _customNodeEnabled.value = true
        val mismatch = uri.net != null && (uri.net == "testnet") != isTestnet(context)
        return if (mismatch) PairResult.NET_MISMATCH else PairResult.OK
    }

    /** Persist the exclusive-peer toggle (own node becomes the ONLY peer dialed). */
    fun setCustomNodeExclusive(exclusive: Boolean) {
        CustomNodePrefs.setExclusive(context, exclusive)
        _customNodeExclusive.value = exclusive
    }

    /** Apply the current own-node prefs immediately (no app restart) via SyncService's
     *  ACTION_APPLY_OWN_NODE — the same forceReconnect → re-inject → startSync triple
     *  the keepalive coroutine uses to recover a stalled peer pool. */
    fun applyOwnNodeNow() {
        // Said to the core here too, so "Only my node" holds from the tap even when the service start
        // below is refused. Off the main thread: it takes the native peer lock.
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                NativeBridge.setOwnNodeOnly(OwnNodePlan.only(context, publicPeersThisSession = false))
            }
        }
        // Caller-side FGS starts can throw ForegroundServiceStartNotAllowedException on Android
        // 12+ — e.g. the dataSync 6h/24h budget is spent on a long-syncing device — which crashed
        // the app when the user flicked "Use my own node" (DGB-1006, Pixel 10 / Android 17). The
        // service's own startForeground() try/catch never runs because the throw is caller-side,
        // before onStartCommand. Swallow it: the own-node pref is already persisted, so it applies
        // on the next service kick (onResume / the keepalive watchdog) — the same recovery
        // WalletViewModel's guarded starts rely on. Better a delayed apply than a crash.
        try {
            val intent = Intent(context, SyncService::class.java).setAction(SyncService.ACTION_APPLY_OWN_NODE)
            ContextCompat.startForegroundService(context, intent)
        } catch (t: Throwable) {
            android.util.Log.e("SettingsVM", "applyOwnNodeNow: startForegroundService threw", t)
        }
    }

    // ── Action results ────────────────────────────────────────────────────────
    private val _wipeResult = MutableStateFlow<WipeResult?>(null)
    val wipeResult: StateFlow<WipeResult?> = _wipeResult.asStateFlow()

    init {
        refreshNetworkStats()
        loadConfig()
        deriveStableTipPeriodically()
    }

    /** Maintain the stable sync-target tip natively (mirrors WalletViewModel) so
     *  the Network Info progress denominator matches the main screen — a
     *  MONOTONIC high-water mark of ONLY the PoW-validated header height, with no
     *  digiscope.me /api/chain/tip HTTP call. The peer estimate is NOT latched
     *  (it flows live as [_estimatedHeight]/targetHeight, which deriveSyncFrontier
     *  maxes against) so a transient inflated single-peer estimate can't pin the
     *  bar below 100% forever. Both screens latch the same header height, so they
     *  converge. */
    private fun deriveStableTipPeriodically() {
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                val header = runCatching { NativeBridge.getLastBlockHeight() }.getOrDefault(0L)
                if (header > _externalTip.value) _externalTip.value = header
                delay(30_000L)
            }
        }
    }

    /**
     * READ-ONLY network stats for the Network Info screen. MUST NOT mutate sync
     * state.
     *
     * This previously called forceReconnect()+startSync() whenever it read 0
     * peers, so merely opening (or auto-refreshing) the Network Info screen could
     * tear down a working/recovering peer manager. Worse, that uncoordinated
     * startSync bypasses SyncService's saved-block-header load path, so the
     * recreated manager could come up with an empty chain — block height 0, and
     * an incoming tx unable to confirm (observed on-device, v3.10.1). A display
     * screen must never drive sync; reconnect is the wallet screen's
     * pull-to-refresh (the coordinated, on-device-proven path).
     */
    fun refreshNetworkStats() {
        viewModelScope.launch(Dispatchers.IO) {
            // Shown on Network Info: handshaken peers only (PEER-COUNT-HANDSHAKED).
            _peerCount.value = runCatching { NativeBridge.getHandshakedPeerCount() }.getOrDefault(0)
            _lastBlockHeight.value = runCatching { NativeBridge.getLastBlockHeight() }.getOrDefault(0L)
            _estimatedHeight.value = runCatching { NativeBridge.getEstimatedBlockHeight() }.getOrDefault(0L)
            _cfTip.value = runCatching { NativeBridge.getCFChainTipHeight().toLong() }.getOrDefault(0L)
            _scanFrontier.value =
                runCatching { NativeBridge.getLowestNeededHeight() }.getOrDefault(0L)
            _abandonedBandUnrecovered.value =
                app.aroundtheblock.wallet.core.sync.CfAbandonmentStore.unrecoveredBand(context) != null
            // CF scan ledger (Phase-1 observe-only). Guarded like the other native
            // reads — native returns empty/short arrays before startSync.
            runCatching {
                val c = NativeBridge.getCfScanLedgerCounts()
                if (c.size >= 4) _cfLedgerCounts.value = CfLedgerCounts(c[0], c[1], c[2], c[3])
            }
            runCatching {
                val flat = NativeBridge.getCfScanLedgerHoleRanges()
                val holes = ArrayList<String>(flat.size / 2)
                var i = 0
                while (i + 1 < flat.size) {
                    holes.add("${flat[i]}–${flat[i + 1]}") // en-dash between start–end
                    i += 2
                }
                _cfLedgerHoles.value = holes
            }
        }
    }

    private fun loadConfig() {
        viewModelScope.launch {
            val cfg = withContext(Dispatchers.IO) {
                walletConfigDao.get() ?: WalletConfigEntity()
            }
            _config.value = cfg
        }
    }

    // ── PIN management ────────────────────────────────────────────────────────
    /** Verify a PIN through the rate-limited [PinManager]. Returns the full
     *  [PinVerifyResult] so Settings re-auth gates enforce the SAME lockout the
     *  unlock screen does — a brute-forcer can't bypass the limit via Settings. */
    suspend fun verifyPin(pin: String): PinVerifyResult = app.aroundtheblock.wallet.ui.components.PinCheck.verifyPin(pinManager, pin)

    /** One PIN check at a time on this screen. */
    val pinCheck = app.aroundtheblock.wallet.ui.components.SinglePinCheck(viewModelScope)

    // ── The fingerprint (#217) ────────────────────────────────────────────────
    private val _fingerprintOn = MutableStateFlow(pinManager.fingerprintOn())
    val fingerprintOn: StateFlow<Boolean> = _fingerprintOn.asStateFlow()

    /** No PIN was entered since the update from 4.1.6: turning the fingerprint off would leave only a PIN
     *  the user may not know, so it is asked for first. */
    fun pinNeededToTurnFingerprintOff(): Boolean = pinManager.awaitingFirstPin()

    /** Stores the choice and shows what is stored. False when the write did not land. Turned on only by a
     *  caller that took the PIN and then a successful prompt; off works at once. */
    fun setFingerprint(on: Boolean): Boolean {
        val landed = runCatching { pinManager.setFingerprint(on) }.onFailure {
            android.util.Log.e("SettingsViewModel", "the fingerprint choice did not persist (${it.javaClass.simpleName})")
        }.isSuccess
        _fingerprintOn.value = pinManager.fingerprintOn()
        return landed
    }

    /** Sets [newPin]. True only when it landed on disk; false leaves the old PIN active (a
     *  PinStoreWriteException, or a store that cannot be used), and the screen says so. */
    suspend fun changePin(newPin: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { pinManager.changePin(newPin) }.onFailure {
            android.util.Log.e("SettingsViewModel", "PIN change did not persist (${it.javaClass.simpleName}); the old PIN stays")
        }.isSuccess
    }

    // ── Wipe-after-N (destructive, opt-in, default OFF) ───────────────────────
    private val _wipeAfterNEnabled = MutableStateFlow(pinManager.isWipeAfterNEnabled())
    val wipeAfterNEnabled: StateFlow<Boolean> = _wipeAfterNEnabled.asStateFlow()

    /** Enable/disable "wipe wallet after N failed PIN attempts". Enabling is gated
     *  by an explicit backup acknowledgement in the UI (irreversible on-device). */
    fun setWipeAfterN(enabled: Boolean) {
        // The toggle shows what is on disk: a write that did not land leaves it as it was.
        runCatching { pinManager.setWipeAfterN(enabled) }.onFailure {
            android.util.Log.e("SettingsViewModel", "wipe-after-N did not persist (${it.javaClass.simpleName})")
        }
        _wipeAfterNEnabled.value = runCatching { pinManager.isWipeAfterNEnabled() }.getOrDefault(_wipeAfterNEnabled.value)
    }

    // ── Display preferences ───────────────────────────────────────────────────
    /**
     * REMOVED — the display currency now has one home, [app.aroundtheblock.wallet.ui.wallet.DisplayCurrencyStore].
     *
     * This wrote WalletConfig.fiatCurrency, which nothing read except the screen that wrote it,
     * so Settings could show USD while the wallet showed BTC. The Room column stays for one
     * reason only: WalletViewModel reads it once, to adopt a currency someone chose here before
     * the control was wired to anything. Writing it again would resurrect the second source of
     * truth this deleted.
     */

    /**
     * Store the auto-lock timeout app-wide, for every wallet. It only writes: [autoLockTimeout] hears
     * the write and shows what the inactivity lock reads. A write that did not land is logged.
     */
    fun setAutoLockTimeout(ms: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!AutoLockPrefs.setTimeoutMs(context, ms)) android.util.Log.w("SettingsViewModel", "auto-lock timeout write did not land")
        }
    }

    // ── Tor management ────────────────────────────────────────────────────────
    /**
     * Toggle Tor on or off. The setting is TorManager's, in the install's own `dgb_tor` file: one
     * setting for every wallet, the one the sync service, the shared HTTP client and the core read.
     * It is not copied into the wallet database: since multi-wallet step 1 that database is the
     * active wallet's, so a copy there could only disagree, and nothing ever read it. Its
     * `torEnabled` column stays, unwritten, so the schema does not change.
     */
    fun setTorEnabled(enabled: Boolean) {
        torManager.isEnabled = enabled
        _torEnabled.value = enabled
        if (enabled) {
            // Use startAsync() — TorManager's own scope survives ViewModel
            // destruction. Bootstrap takes 10-30s; viewModelScope would cancel
            // it if the user navigates away from Settings.
            torManager.startAsync()
        } else {
            torManager.stop()
            // Clear SOCKS proxy immediately so the C core reconnects directly.
            // Without this, peer connections keep trying the dead proxy until restart.
            NativeBridge.clearSocksProxy()
        }
    }

    // ── Wallet wipe ───────────────────────────────────────────────────────────
    /**
     * Both the deliberate wipe and a wipe-after-N that trips in one of this screen's PIN
     * dialogs. The PIN store is released by [WalletManager.wipeThenReleasePin], only after a
     * verified wipe. Off the main thread (the native quiesce can wait on the peer-manager lock)
     * and NonCancellable: the wipe flips the wallet state, navigation then pops this screen and
     * its ViewModel scope, and the sequence — the verdict and the message it owes included —
     * must still run to its end. `WipeCallSiteGateTest` keeps the reporting inside that block.
     *
     * Once the wipe has removed the seed it does not come back: [app.aroundtheblock.wallet.FreshStartAfterWipe]
     * ends this process and starts a fresh one on onboarding, which finishes and reports whatever
     * the wipe left undone. This screen reports a wipe only when the seed is still on the device.
     */
    fun wipeWallet() {
        viewModelScope.launch {
            // The verdict is read AND reported inside the block that runs to its end. The wipe
            // flips the wallet state, navigation pops this screen and with it this scope, so
            // anything left outside would be resumed as cancelled — and the one message a wipe
            // that could not be verified owes its user would be the thing that went missing.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                val incomplete = app.aroundtheblock.wallet.FreshStartAfterWipe.afterWipe(context, walletManager.wipeThenReleasePin(pinManager))
                if (incomplete) {
                    val localized = app.aroundtheblock.wallet.ui.locale.LocaleController.wrap(context)
                    _wipeResult.value = WipeResult.Error(localized.getString(app.aroundtheblock.wallet.R.string.wipe_incomplete))
                    app.aroundtheblock.wallet.ui.components.showWipeIncompleteNotice(context)
                } else {
                    _wipeResult.value = WipeResult.Success
                }
            }
        }
    }

    fun clearWipeResult() { _wipeResult.value = null }
}

sealed class WipeResult {
    data object Success : WipeResult()
    data class Error(val message: String) : WipeResult()
}

/** CF scan-ledger counters surfaced to the Network Info screen (Phase-1 observe-only). */
data class CfLedgerCounts(
    val scannedThrough: Long = 0L,
    val outstanding: Long = 0L,
    val gaveUp: Long = 0L,
    val pending: Long = 0L,
)
