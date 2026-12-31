package app.aroundtheblock.wallet.ui.wallet

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import app.aroundtheblock.wallet.core.model.DigiDollarEvent
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.TransactionRows
import app.aroundtheblock.wallet.core.PriceData
import app.aroundtheblock.wallet.core.PriceProvider
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.UtxoManager
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.db.dao.TransactionDao
import app.aroundtheblock.wallet.core.db.dao.WalletConfigDao
import app.aroundtheblock.wallet.core.db.entity.TransactionEntity
import app.aroundtheblock.wallet.ui.components.TxKind
import app.aroundtheblock.wallet.ui.components.TypedAmount
import app.aroundtheblock.wallet.ui.components.classifyTxKind
import app.aroundtheblock.wallet.core.model.SyncProgressInfo
import app.aroundtheblock.wallet.core.model.SyncStage
import app.aroundtheblock.wallet.core.model.SyncState
import app.aroundtheblock.wallet.core.model.deriveSyncFrontier
import app.aroundtheblock.wallet.core.sync.AbandonedBand
import app.aroundtheblock.wallet.core.sync.CfAbandonmentStore
import app.aroundtheblock.wallet.core.sync.ChainTipPolicy
import app.aroundtheblock.wallet.core.sync.ChainTipStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.aroundtheblock.wallet.core.tor.TorManager
import app.aroundtheblock.wallet.core.tor.TorState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.text.NumberFormat
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class WalletViewModel @Inject constructor(
    private val application: Application,
    private val utxoManager: UtxoManager,
    private val transactionDao: TransactionDao,
    private val walletManager: WalletManager,
    private val priceProvider: PriceProvider,
    private val torManager: TorManager,
    private val walletConfigDao: WalletConfigDao,
    private val assetManager: app.aroundtheblock.wallet.core.asset.AssetManager,
    private val outgoingTxStore: OutgoingTxStore,
    /** The reconcile client, built by Hilt on the shared client (Tor routing and DigiScope pins). */
    private val dgbNodeClient: app.aroundtheblock.wallet.core.reconcile.DgbNodeClient,
) : ViewModel() {

    /** The wallet this process runs. */
    private val activeScope = app.aroundtheblock.wallet.core.wallets.ActiveWallet.scope(application)

    private val prefs = application.getSharedPreferences(
        app.aroundtheblock.wallet.core.wallets.WalletStores.prefsName("dgb_sync_data", activeScope),
        0,
    )

    /**
     * What a restored wallet's opt-in quick start found, until its own sync has finished once.
     * DISPLAY ONLY, shown beneath the balance as "not yet verified": it is never added to [balance],
     * never stored as `last_balance`, and never reaches the send path. The only reader of
     * QuickStartStore (QuickStartGateTest).
     */
    private val _unverified = MutableStateFlow<app.aroundtheblock.wallet.core.wallets.QuickStart?>(null)
    val unverified: StateFlow<app.aroundtheblock.wallet.core.wallets.QuickStart?> = _unverified.asStateFlow()

    private val userRecordsStore = app.aroundtheblock.wallet.core.records.UserRecordsStore(application, activeScope)

    /** The user's own notes on this wallet's payments, as last read; null until the first read. */
    private val _userRecords = MutableStateFlow<app.aroundtheblock.wallet.core.records.UserRecordsStore.Read?>(null)
    val userRecords: StateFlow<app.aroundtheblock.wallet.core.records.UserRecordsStore.Read?> = _userRecords.asStateFlow()

    /** Reads them again. A read and the publishing of it are one step, so an older read never replaces a newer one. */
    private val userRecordsLock = kotlinx.coroutines.sync.Mutex()

    suspend fun refreshUserRecords() = withContext(Dispatchers.IO) {
        userRecordsLock.withLock { _userRecords.value = userRecordsStore.read() }
    }

    /** Sets, or with no text removes, the note on [txid]. A save that has begun ends, whatever becomes of the screen. */
    suspend fun savePaymentNote(txid: String, text: String): app.aroundtheblock.wallet.core.records.UserRecordsStore.Save =
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            userRecordsStore.setNote(txid, text).also { refreshUserRecords() }
        }

    /** Clears the quick start once this wallet has synced; otherwise publishes what is stored. */
    private fun refreshUnverified() {
        val store = app.aroundtheblock.wallet.core.wallets.QuickStartStore
        _unverified.value = runCatching {
            if (store.clearIfSynced(application, activeScope)) null else store.read(application, activeScope)
        }.getOrNull()
    }

    /**
     * Whether the "restored, but no funds found?" card shows ([RestoreNudge]): this wallet was made
     * by a restore, its own sync has finished, and it holds no transaction and no balance. The card
     * only offers the other-formats check; nothing here runs it.
     */
    private val _restoreNudge = MutableStateFlow(false)
    val restoreNudge: StateFlow<Boolean> = _restoreNudge.asStateFlow()

    /**
     * The server the card names for its other-formats check: the one Recover funds would ask
     * (`DgbNodeClient.endpoint()`), as RF-SCAN-NOTICE names it. Read when the card is shown.
     */
    private val _restoreNudgeServer = MutableStateFlow(
        app.aroundtheblock.wallet.ui.recovery.LookupServer.of(app.aroundtheblock.wallet.core.reconcile.DgbNodeClient.DEFAULT_BASE_URL).name,
    )
    val restoreNudgeServer: StateFlow<String> = _restoreNudgeServer.asStateFlow()

    /** The card offers "Look in this wallet": the account trees are off (design 9.4). */
    private val _restoreNudgeLookHere = MutableStateFlow(false)
    val restoreNudgeLookHere: StateFlow<Boolean> = _restoreNudgeLookHere.asStateFlow()

    /** The card's answer is final for this wallet (stored, or not a restored wallet); null until first asked. */
    @Volatile private var restoreNudgeClosed: Boolean? = null

    /** Guards [restoreNudgeClosed] with [_restoreNudge]: once closed, no poll's answer shows the card again. */
    private val restoreNudgeLock = Any()

    /**
     * The stored "closed": owed from the moment the card closes until its write has landed, and
     * tried again on every poll until then, so a close whose write failed is not forgotten by a restart.
     */
    private val restoreNudgeCloseWrite = OwedWrite {
        app.aroundtheblock.wallet.core.wallets.RestoreNudgeStore.close(application, activeScope)
    }

    /** Whether the native wallet is loaded; false when it cannot be asked. */
    private fun nativeWalletLoaded(): Boolean = runCatching { NativeBridge.isWalletLoaded() }.getOrDefault(false)

    /**
     * One poll's decision. [syncedBefore] and [loadedBefore] must have been read BEFORE the poll's
     * balance and rows: a wallet that finishes loading or syncing while the poll runs would
     * otherwise have that poll's zeros judged as its own. The wallet is asked again here, after
     * the counts, so a wallet unloaded mid-poll is not judged either.
     */
    private fun updateRestoreNudge(syncedBefore: Boolean, loadedBefore: Boolean, transactionCount: Int, balanceSat: Long, digiDollarCents: Long) {
        val store = app.aroundtheblock.wallet.core.wallets.RestoreNudgeStore
        // A close whose write has not landed yet: once more, whatever this poll decides.
        restoreNudgeCloseWrite.attemptIfOwed()
        if (restoreNudgeClosed == null) {
            val stored = runCatching { !walletManager.wasRestored() || store.isClosed(application, activeScope) }.getOrDefault(true)
            synchronized(restoreNudgeLock) { if (restoreNudgeClosed == null) restoreNudgeClosed = stored }
        }
        val decision = if (restoreNudgeClosed == true) RestoreNudge.CLOSED else RestoreNudge.of(
            restored = true,
            synced = syncedBefore,
            walletLoaded = loadedBefore && nativeWalletLoaded(),
            transactionCount = transactionCount,
            balanceSat = balanceSat,
            digiDollarCents = digiDollarCents,
            closed = false,
        )
        // The server the check would ask, as configured now, and whether "Look in this wallet" is
        // offered: only with the account trees off (a setting that cannot be read offers nothing).
        if (decision == RestoreNudge.SHOW) {
            _restoreNudgeServer.value = app.aroundtheblock.wallet.ui.recovery.LookupServer.of(dgbNodeClient.endpoint()).name
            _restoreNudgeLookHere.value = runCatching {
                (walletManager.watchedAccounts() as? app.aroundtheblock.wallet.core.wallets.WatchedAccounts.Read.Known)
                    ?.accounts?.isEmpty() == true
            }.getOrDefault(false)
        }
        synchronized(restoreNudgeLock) {
            // A Dismiss that landed while this poll ran stands: closed always leaves the card hidden.
            val wasClosed = restoreNudgeClosed == true
            if (wasClosed || decision == RestoreNudge.CLOSED) {
                restoreNudgeClosed = true
                _restoreNudge.value = false
                if (!wasClosed) restoreNudgeCloseWrite.owe()
            } else {
                _restoreNudge.value = decision == RestoreNudge.SHOW
            }
        }
        restoreNudgeCloseWrite.attemptIfOwed()
    }

    /** The card's Dismiss: it does not come back for this wallet. */
    fun dismissRestoreNudge() {
        synchronized(restoreNudgeLock) {
            restoreNudgeClosed = true
            _restoreNudge.value = false
            restoreNudgeCloseWrite.owe()
        }
        // Hidden for this session whatever the write does; a write that fails is retried by the poll.
        viewModelScope.launch(Dispatchers.IO) { restoreNudgeCloseWrite.attemptIfOwed() }
    }

    /** Live balance in satoshis — polls C core every 5 seconds.
     *  Initialized from last-known snapshot so the UI isn't blank on restart. */
    private val _balance = MutableStateFlow(prefs.getLong("last_balance", 0L))
    val balance: StateFlow<Long> = _balance.asStateFlow()

    /** Live DigiDollar balance in cents — polled alongside the DGB balance. */
    private val _ddBalance = MutableStateFlow(prefs.getLong("last_dd_balance", 0L))
    val ddBalance: StateFlow<Long> = _ddBalance.asStateFlow()

    // Privacy toggle: hide the hero balances behind a mask. Persisted per-device
    // (BalancePrivacyPrefs), so the choice survives an app restart.
    private val _balanceHidden = MutableStateFlow(
        app.aroundtheblock.wallet.core.settings.BalancePrivacyPrefs.isHidden(application)
    )
    val balanceHidden: StateFlow<Boolean> = _balanceHidden.asStateFlow()

    fun toggleBalanceHidden() {
        val next = !_balanceHidden.value
        app.aroundtheblock.wallet.core.settings.BalancePrivacyPrefs.setHidden(application, next)
        _balanceHidden.value = next
    }

    /** Live transaction list from C core, most-recent first. */
    private val _transactions = MutableStateFlow<List<TransactionEntity>>(emptyList())
    val transactions: StateFlow<List<TransactionEntity>> = _transactions.asStateFlow()

    /** Per-txid display kind (DGB / DigiDollar / DigiAsset) for the activity list,
     *  computed alongside each tx poll. Rows default to DGB when a txid is absent. */
    private val _txKinds = MutableStateFlow<Map<String, TxKind>>(emptyMap())
    val txKinds: StateFlow<Map<String, TxKind>> = _txKinds.asStateFlow()

    // Type-appropriate amount per non-DGB tx: DigiDollar → "$X.XX", DigiAsset → the
    // units moved and the asset's name, worded by the UI. Absent → the row shows DGB.
    private val _txTypedAmounts = MutableStateFlow<Map<String, TypedAmount>>(emptyMap())
    val txTypedAmounts: StateFlow<Map<String, TypedAmount>> = _txTypedAmounts.asStateFlow()

    /** Per DigiDollar txid, what the transaction did (minted, sent, received, moved to the wallet itself,
     *  redeemed), read natively from the transaction itself: a DigiDollar row is labelled from this,
     *  never from the sign of the transaction's DGB movement. */
    private val _txDdEvents = MutableStateFlow<Map<String, DigiDollarEvent>>(emptyMap())
    val txDdEvents: StateFlow<Map<String, DigiDollarEvent>> = _txDdEvents.asStateFlow()

    /** TX-QUEUE PR 7 (design 6.2): the sends that have not confirmed and need a word, by txid. */
    val unconfirmedSends: StateFlow<Map<String, app.aroundtheblock.wallet.core.send.UnconfirmedSends.Shown>> by lazy {
        app.aroundtheblock.wallet.service.UnconfirmedSendsWatch.of(application).shown
    }

    /** What the last tap on such a send came to, by txid; shared by every screen that shows it. */
    val sendActions: StateFlow<Map<String, app.aroundtheblock.wallet.core.send.SendActions.Status>> by lazy {
        app.aroundtheblock.wallet.service.UnconfirmedSendsWatch.actions(application).status
    }

    fun onSendAction(txid: String, action: app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action) {
        // TX-QUEUE PR 8: Cancel opens its dialog (CancelSendDialogs); it asks for the PIN before anything is made.
        if (action == app.aroundtheblock.wallet.core.send.UnconfirmedSendState.Action.CANCEL) {
            val cannotCheck = unconfirmedSends.value[txid]?.state == app.aroundtheblock.wallet.core.send.UnconfirmedSendState.CANNOT_CHECK
            app.aroundtheblock.wallet.service.UnconfirmedSendsWatch.cancels(application).ask(txid, cannotCheck)
            return
        }
        app.aroundtheblock.wallet.service.UnconfirmedSendsWatch.actions(application).run(txid, action)
    }

    /** Pull-to-refresh spinner state for the wallet screen. */
    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    /** Pull-to-refresh "wake up": if disconnected, ask SyncService to rebuild the
     *  peer manager (recovers a manager stuck after long idle); either way kick
     *  startSync to catch up to the tip. Holds the spinner until peers reconnect
     *  or ~8s elapse. The rebuild is SyncService's, never done here: it reloads the
     *  recent saved headers first, where a bare forceReconnect() from this layer
     *  would rebuild from an empty saved set and re-sync from the birth checkpoint. */
    fun refresh() {
        if (_isRefreshing.value) return
        _isRefreshing.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val peers = runCatching { NativeBridge.getPeerCount() }.getOrDefault(0)
                if (peers == 0) requestRecreateNearTip()
                runCatching { NativeBridge.startSync() }
                var waited = 0
                while (waited < 8000 &&
                       runCatching { NativeBridge.getPeerCount() }.getOrDefault(0) == 0) {
                    delay(500); waited += 500
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    /** Hand a stuck manager to SyncService's reload-first rebuild. A caller-side foreground
     *  start can be refused (Android 12+ budgets); the keepalive's own zero-peer recovery then
     *  performs the same rebuild on its next cycle, so a refused start only delays it. */
    private fun requestRecreateNearTip() {
        try {
            val intent = android.content.Intent(application, app.aroundtheblock.wallet.service.SyncService::class.java)
                .setAction(app.aroundtheblock.wallet.service.SyncService.ACTION_RECREATE_NEAR_TIP)
            androidx.core.content.ContextCompat.startForegroundService(application, intent)
        } catch (t: Throwable) {
            android.util.Log.w("WalletVM", "pull-to-refresh: rebuild request not delivered", t)
        }
    }

    /** The SHOWN peer count: peers that have completed the handshake
     *  ([NativeBridge.getHandshakedPeerCount]), never ones still connecting
     *  (PEER-COUNT-HANDSHAKED). Updated on the same 5s cadence as balance/tx
     *  polling. SendScreen uses this to gate the Review & Send button
     *  (broadcasting with no peer to carry it silently strands the tx locally)
     *  and ReceiveScreen shows a soft warning. The recovery decisions in this
     *  class read [NativeBridge.getPeerCount] instead: a dial in flight is not
     *  a dead connection. */
    private val _peerCount = MutableStateFlow(0)
    val peerCount: StateFlow<Int> = _peerCount.asStateFlow()

    /** SPV sync state propagated from WalletManager. */
    val syncState: StateFlow<SyncState> = walletManager.syncState

    /** The wallet's stored creation/recovery timestamp. Null until loaded
     *  (or when the wallet was created on this device fresh, not recovered).
     *  Drives the scan-window honesty banner — if non-null and we're still
     *  syncing, the UI tells the user explicitly that transactions older
     *  than this date are not being recovered. */
    private val _recoveryFromTimestamp = MutableStateFlow<Long?>(null)
    val recoveryFromTimestamp: StateFlow<Long?> = _recoveryFromTimestamp.asStateFlow()

    /** Live block height — polled in pollNativeBalance. */
    private val _currentBlock = MutableStateFlow(0L)
    private val _targetBlock = MutableStateFlow(0L)

    /** Compact-filter chain tip (getCFChainTipHeight) — the FUNCTIONAL sync frontier in
     *  CF-only mode: tx/deposit detection only reaches this height. Polled in
     *  pollNativeBalance; 0 until the first cfheaders response. Gates the sync state so the
     *  wallet never shows "Synced" while cfheaders lags the (fast) header chain. */
    private val _cfTip = MutableStateFlow(0L)

    /** Compact-filter SCAN frontier (`getLowestNeededHeight()`) — under the paced
     *  convoy this is the ONLY height that indicates progress. The convoy
     *  deliberately holds the block-header and cfheader frontiers within
     *  CF_CONVOY_WINDOW (10000) of it, so on a deep restore both of those report
     *  ~100% while millions of blocks are still unscanned. 0 before the native
     *  ledger exists; [deriveSyncFrontier] then falls back to cfTip/header height.
     *  Deliberately NOT `getCfScanLedgerCounts()[0]` — that index is
     *  `scannedThrough`, which LAGS after a B2 abandonment. */
    private val _scanFrontier = MutableStateFlow(0L)

    /** The abandoned compact-filter band still awaiting recovery, or null. Read
     *  from [CfAbandonmentStore] on each poll so a reconcile that sets the
     *  recovered signal clears the banner within one tick. */
    private val _abandonedBand = MutableStateFlow<AbandonedBand?>(null)

    /** BAND-RECHECK: a band an earlier version marked recovered on an answer that may have been empty
     *  ([CfAbandonmentStore.recheckBand]). Its banner only: nothing about sync or sending reads it. */
    private val _recheckBand = MutableStateFlow<AbandonedBand?>(null)
    val recheckBand: StateFlow<AbandonedBand?> = _recheckBand.asStateFlow()

    /** Last CF scan frontier observed while the B2 valve was mid-decision
     *  (`getConvoyAbandonmentPending() > 0`) — i.e. the height the valve had the
     *  frontier PINNED at. That height is the bottom of the band it is about to
     *  abandon, and native keeps no record of it (`getAbandonedCount()` is
     *  `abandonedBelow - start`, the whole scanned range, NOT the abandoned
     *  heights). Captured here so the banner can name a real range instead of a
     *  misleading count. 0 = never observed → the band records low-unknown. */
    @Volatile private var pendingAbandonmentLowHint: Long = 0L

    /** Stable sync-target tip, used as the progress denominator so the UI
     *  percent anchors to a stable value rather than peer-quorum
     *  estimated_height (which churns as peers come and go with different tip
     *  claims mid-sync). Now derived NATIVELY — a monotonic high-water mark of
     *  the validated header height and the peer estimate, updated in
     *  [pollNativeBalance]'s height poll — with no api.digiscope.me HTTP call.
     *  0 means unknown; callers fall back to [_targetBlock] in that case. */
    private val _externalTip = MutableStateFlow(0L)

    /** Rolling samples of (timestamp_ms, blockHeight) for ETA computation.
     *  Capped at 24 entries (~2 minutes at 5s cadence), oldest evicted.
     *
     *  CROSSES THREADS — every access must hold [scanSamplesLock]. The writer runs on
     *  Dispatchers.IO (the height poll loop); the reader, [computeEta], runs from the
     *  `combine` flow on Dispatchers.Main.immediate. ArrayDeque is NOT thread-safe, and
     *  `toList()` allocates an array of the CURRENT size then copies into it — so a
     *  concurrent `removeFirst()` can null a slot mid-copy and return a list whose `size`
     *  is >= 2 while `first()` is null.
     *
     *  MEASURED (Note 8, 2026-08-03, mid deep-restore) — it killed the wallet on the UI thread:
     *    FATAL EXCEPTION: main
     *    java.lang.NullPointerException: Attempt to invoke virtual method
     *    'java.lang.Object kotlin.Pair.getFirst()' on a null object reference
     *      at WalletViewModel.computeEta(WalletViewModel.kt:301)
     *  ...with the `samples.size < 2` guard on the preceding line having just passed.
     *
     *  Do NOT "fix" a recurrence with firstOrNull(): that hides the race instead of removing
     *  it, and the same torn read can silently corrupt the ETA arithmetic without crashing. */
    private val scanSamplesLock = Any()
    private val scanSamples = ArrayDeque<Pair<Long, Long>>()

    /** The wall-clock time we last observed the wallet's block height
     *  advance. SyncService can prematurely mark state=Complete when
     *  connected peers briefly agree on a stale tip (they've all seen
     *  the same height during an initial announce burst). The bloom
     *  filter rescan keeps running in the background past that point
     *  and eventually finds the user's real history — but our UI had
     *  already hidden the progress indicator because stage=Synced.
     *  Tracking "last advancement time" lets us surface Syncing as long
     *  as blocks are still being processed, regardless of what
     *  SyncState says. */
    @Volatile private var lastBlockAdvanceTs: Long = 0L

    /** Latched "we were Complete at some point" flag. Gates the
     *  anti-flash balance guard: before first Complete we protect the
     *  UI from flashing to 0 during initial discovery; after first
     *  Complete we always trust the native balance so sends actually
     *  debit the displayed amount. Process-wide, shared with Network Info:
     *  [WalletManager.syncFrontierSession] latches it from the derived frontier. */
    private val hasReachedSyncedOnce: Boolean get() = walletManager.syncFrontierSession.reachedSynced

    /** First wall-clock time we observed peers=0 in the current stall.
     *  0 means "not currently stalled". Set to `now` on the first zero,
     *  reset to 0 when peers recover. */
    @Volatile private var peersZeroSinceMs: Long = 0L

    /** Last time we poked SyncService because of a stall. Rate-limits
     *  watchdog-triggered restarts to avoid a hot loop when the service
     *  keeps dying. */
    @Volatile private var lastWatchdogKickMs: Long = 0L

    /** True while the wallet Activity is in the RESUMED lifecycle state — the
     *  user is actively looking at this screen, not backgrounded and not behind
     *  a pushed-over destination. Drives the active-screen connection-readiness
     *  nudge in [pollNativeBalance]; see [shouldWakePeers]. Reported from
     *  WalletScreen via a lifecycle observer. */
    @Volatile private var screenActive: Boolean = false

    /** Reports the wallet screen's RESUMED state into the poll loop. */
    fun setScreenActive(active: Boolean) {
        screenActive = active
        // Notes that could not be read are asked for again each time the screen comes back.
        if (active && _userRecords.value !is app.aroundtheblock.wallet.core.records.UserRecordsStore.Read.Known) {
            viewModelScope.launch { refreshUserRecords() }
        }
    }

    /** Composite UI-facing sync progress object — consumed by WalletScreen
     *  to render the verbose during-scan UI (stage / progress / ETA /
     *  match count / running balance / scan-window banner). */
    val syncProgressInfo: StateFlow<SyncProgressInfo> = combine(
        syncState,
        _peerCount,
        _balance,
        _transactions,
        _currentBlock,
        _targetBlock,
        _recoveryFromTimestamp,
        _externalTip,
        _cfTip,
        _scanFrontier,
        _abandonedBand
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val state = values[0] as SyncState
        val peers = values[1] as Int
        val balance = values[2] as Long
        val txs = values[3] as List<TransactionEntity>
        val current = values[4] as Long
        val target = values[5] as Long
        val recoveryTs = values[6] as Long?
        val externalTip = values[7] as Long
        val cfTip = values[8] as Long
        val scanFrontier = values[9] as Long
        val abandonedBand = values[10] as AbandonedBand?

        // CF-gated sync frontier — the single source of truth shared with the
        // Network Info screen and the DigiRunner overlay (see deriveSyncFrontier
        // in core.model). Keeping this derivation in one place is what stops the
        // main screen and Network Info from disagreeing about "Synced".
        //
        // Derived through the process-wide session, which hands deriveSyncFrontier the
        // previous derivation's "reached Synced this session" latch and latches it from
        // this one (Synced, or an un-recovered band as the only hold). Network Info derives
        // through the same session, so the two cannot disagree on the lead rule. The latch
        // also gates the anti-flash balance guard in pollNativeBalance, so post-sync sends
        // correctly debit the shown balance (the "4 DGB shown but all spent" symptom).
        val frontier = walletManager.syncFrontierSession.derive(
            state = state,
            peerCount = peers,
            currentHeight = current,
            targetHeight = target,
            externalTip = externalTip,
            cfTip = cfTip,
            scanFrontier = scanFrontier,
            abandonedBandUnrecovered = abandonedBand != null,
        )

        // ETA and blocks-remaining from the SAME frontier the bar uses (the CF scan
        // frontier under the convoy), so "% · N remaining" can't be three different
        // heights' opinions. etaReference MUST mirror the sampler in
        // pollNativeBalance exactly — a rate computed from scan-frontier samples but
        // projected from the header height is meaningless.
        val etaReference = when {
            scanFrontier > 0 -> scanFrontier
            cfTip > 0 -> cfTip
            else -> current
        }
        val eta: Long? = computeEta(etaReference, frontier.targetBlock)
        val behind = (frontier.targetBlock - frontier.currentBlock).coerceAtLeast(0L)

        SyncProgressInfo(
            stage = frontier.stage,
            currentBlock = frontier.currentBlock,
            targetBlock = frontier.targetBlock,
            progressFraction = frontier.progressFraction,
            matchCount = txs.size,
            runningBalanceSat = balance,
            etaSeconds = eta,
            peerCount = peers,
            recoveryFromTimestamp = recoveryTs,
            blocksBehind = behind,
            abandonedBand = abandonedBand,
            abandonedBandHolding = frontier.abandonedBandHolding,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly,
        SyncProgressInfo(SyncStage.Connecting, 0, 0, 0f, 0, 0, null, 0, null))

    /** Linear-projection ETA from rolling block-rate. Null when we don't
     *  have enough data (less than two samples > 10s apart, or rate
     *  trending zero). */
    private fun computeEta(current: Long, target: Long): Long? {
        if (target <= 0 || current <= 0 || current >= target) return null
        val now = System.currentTimeMillis()
        val samples = synchronized(scanSamplesLock) { scanSamples.toList() }
        if (samples.size < 2) return null
        val first = samples.first()
        val elapsedMs = now - first.first
        if (elapsedMs < 10_000L) return null
        val blocksAdvanced = current - first.second
        if (blocksAdvanced <= 0) return null
        val blocksPerMs = blocksAdvanced.toDouble() / elapsedMs
        if (blocksPerMs <= 0) return null
        val remaining = (target - current).toDouble()
        val msRemaining = remaining / blocksPerMs
        return (msRemaining / 1000.0).toLong()
    }

    /** Live Tor state — used by WalletScreen to show the Tor indicator badge. */
    val torState: StateFlow<TorState> = torManager.state

    /** True iff the most recent post-upgrade reconcile attempt failed.
     *  WalletScreen renders an amber banner with a Retry button when set —
     *  surfaces silent reconcile failures (network down, backend overloaded,
     *  endpoint stripped by a redeploy) that would otherwise leave the user
     *  staring at a wrong/zero balance with no idea why. */
    val postUpgradeReconcileFailed: StateFlow<Boolean> =
        app.aroundtheblock.wallet.core.reconcile.PostUpgradeReconciler.lastAttemptFailed

    /** True iff the Tor watchdog gave up this session and forced a clearnet
     *  fallback. Tells the UI to surface a "Tor unavailable" banner. Resets
     *  on every process start so each launch re-tries Tor. */
    val torFailureActive: StateFlow<Boolean> =
        app.aroundtheblock.wallet.service.SyncService.torFailureActive

    /** Own-node pairing health (own-node-pairing track), as last observed by
     *  SyncService's ~30s keepalive-tick poll. UNPAIRED when the own-node
     *  toggle is off; DARK drives the dark-node banner below. */
    val ownNodeHealth: StateFlow<app.aroundtheblock.wallet.service.SyncService.Companion.OwnNodeHealth> =
        app.aroundtheblock.wallet.service.SyncService.ownNodeHealth

    /** What was last decided about the own node: why it is not dialled, and whether others are. */
    val ownNodePlan: StateFlow<app.aroundtheblock.wallet.service.OwnNodePlan?> =
        app.aroundtheblock.wallet.service.SyncService.ownNodePlan

    /** Whether the configured own node is currently the EXCLUSIVE peer (all
     *  public peers refused). Read fresh from prefs each access rather than a
     *  dedicated StateFlow — Settings is the only place this changes, and this
     *  screen recomposes periodically anyway (ownNodeHealth ticks ~30s), so a
     *  plain re-check on render is simple and sufficient. Gates the dark-node
     *  banner's "Use public peers" action: it's meaningless in additive mode,
     *  where the wallet already has public peers alongside the own node. */
    val customNodeExclusive: Boolean
        get() = app.aroundtheblock.wallet.core.settings.CustomNodePrefs.isExclusive(application)

    /** Session escape: temporarily use public peers (exclusive OFF this run;
     *  the persisted exclusive pref is untouched, so the next launch honors
     *  the user's saved choice again). Routed through SyncService — mirrors
     *  the watchdog kick above and Settings' applyOwnNodeNow — so no native
     *  peer calls happen directly from the VM. */
    fun temporarilyUsePublicPeers() {
        try {
            val intent = android.content.Intent(
                application,
                app.aroundtheblock.wallet.service.SyncService::class.java
            ).setAction(app.aroundtheblock.wallet.service.SyncService.ACTION_OWN_NODE_ADDITIVE_SESSION)
            androidx.core.content.ContextCompat.startForegroundService(application, intent)
        } catch (t: Throwable) {
            android.util.Log.e("WalletVM", "temporarilyUsePublicPeers: startForegroundService threw", t)
        }
    }

    /** Tor banner "Retry now" - one user-initiated Tor restart, routed through
     *  SyncService (mirrors temporarilyUsePublicPeers: the VM never touches
     *  TorManager or native directly). Success clears the banner via the
     *  service's Tor-state observer. */
    fun retryTor() {
        try {
            val intent = android.content.Intent(
                application,
                app.aroundtheblock.wallet.service.SyncService::class.java
            ).setAction(app.aroundtheblock.wallet.service.SyncService.ACTION_RETRY_TOR)
            androidx.core.content.ContextCompat.startForegroundService(application, intent)
        } catch (t: Throwable) {
            android.util.Log.e("WalletVM", "retryTor: startForegroundService threw", t)
        }
    }

    /** Manually retry the post-upgrade reconcile from the banner's button.
     *  Same code path as the auto trigger — if it succeeds, the flag clears
     *  and the banner disappears. */
    fun retryPostUpgradeReconcile() {
        viewModelScope.launch {
            app.aroundtheblock.wallet.core.reconcile.PostUpgradeReconciler.runIfNeeded(
                application, dgbNodeClient, assetManager,
            )
        }
    }

    /** Dismiss the banner without running reconcile — user explicitly
     *  acknowledges the warning. Won't suppress future failures. */
    fun dismissReconcileFailedBanner() {
        app.aroundtheblock.wallet.core.reconcile.PostUpgradeReconciler.clearFailedFlag(application)
    }

    /** Latest price data from PriceProvider (null until first fetch, and while prices are off). */
    private val _price = MutableStateFlow<PriceData?>(null)

    /**
     * The price the hero and the price card show. It ages in memory between fetches, so the hour
     * ([PriceProvider.MAX_AGE_MS]) is checked here too, against a wall clock read every 5 s (as iOS): once
     * the price is too old (or dated in the future) it reads as "unavailable", no fiat figure.
     */
    val price: StateFlow<PriceData?> = combine(
        _price,
        flow { while (true) { emit(System.currentTimeMillis()); delay(5_000L) } },
    ) { p, now ->
        p?.let { if (PriceProvider.isFresh(it, now)) it else PriceData(0.0, 0.0, "unavailable", it.updatedAt) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Settings → Display → Show prices. Off: no fiat line on the hero and no price card. */
    val pricesShown: StateFlow<Boolean> =
        app.aroundtheblock.wallet.core.settings.PricePrefs.enabled(application)

    /**
     * Display currency for the hero's "≈ …" line. Persisted to SharedPreferences BY NAME, which
     * is why app/proguard-rules.pro keeps this class: a renamed constant would not crash, it
     * would silently stop matching what is stored.
     *
     * [code] is the CoinGecko / ISO-4217 key; [label] is what the picker shows. Order here is
     * the order the picker lists them in.
     */
    enum class DisplayCurrency(val code: String, val label: String) {
        USD("usd", "US Dollar"),
        BTC("btc", "Bitcoin"),
        EUR("eur", "Euro"),
        INR("inr", "Indian Rupee"),
        CNY("cny", "Chinese Yuan"),
        JPY("jpy", "Japanese Yen"),
        BRL("brl", "Brazilian Real"),
        NGN("ngn", "Nigerian Naira"),
        PHP("php", "Philippine Peso"),
        IDR("idr", "Indonesian Rupiah"),
        RUB("rub", "Russian Ruble"),
        GBP("gbp", "British Pound"),
        KRW("krw", "South Korean Won"),
        VND("vnd", "Vietnamese Dong"),
        TRY("try", "Turkish Lira"),
        MXN("mxn", "Mexican Peso"),
        CAD("cad", "Canadian Dollar"),
        AUD("aud", "Australian Dollar"),
        ZAR("zar", "South African Rand"),
        CHF("chf", "Swiss Franc"),
        SEK("sek", "Swedish Krona"),
        NOK("nok", "Norwegian Krone"),
    }
    /**
     * Preference only, resolved synchronously — the hero renders during startup, before the
     * database is necessarily open, so this cannot wait on a query. The one-time migration from
     * the old Settings store happens in [adoptLegacyCurrencyIfUnset] just after.
     */
    val displayCurrency = MutableStateFlow(
        DisplayCurrencyStore.resolve(pref = DisplayCurrencyStore.storedPref(application), legacy = null)
    )

    /**
     * Adopt a currency chosen in Settings → Display before that picker was wired to anything.
     *
     * It wrote WalletConfig.fiatCurrency, which nothing read. Someone who picked EUR there made a
     * real choice into a control that looked like it worked; resetting them to USD now would be
     * the wallet overriding a decision they believe they already made. Runs once — the value is
     * written to the preference, so the next start needs no database read at all.
     */
    private fun adoptLegacyCurrencyIfUnset() {
        if (DisplayCurrencyStore.storedPref(application) != null) return
        viewModelScope.launch {
            val legacy = withContext(Dispatchers.IO) {
                runCatching { walletConfigDao.get()?.fiatCurrency }.getOrNull()
            }
            val resolved = DisplayCurrencyStore.resolve(pref = null, legacy = legacy)
            if (resolved != displayCurrency.value) displayCurrency.value = resolved
            DisplayCurrencyStore.save(application, resolved)
        }
    }

    /** Set from either picker — the hero's or Settings → Display. Both write the same key, so
     *  the two screens can no longer disagree about what the user chose. */
    fun selectCurrency(currency: DisplayCurrency) {
        displayCurrency.value = currency
        DisplayCurrencyStore.save(application, currency)
    }

    /**
     * Fiat balance string for the hero.
     *
     * Formatting and the rate lookup both live outside this flow — in [app.aroundtheblock.wallet.core.FiatDisplay]
     * and [app.aroundtheblock.wallet.core.PriceData.rateFor] — so both are unit-tested. The version this
     * replaces computed Bitcoin as `dgbUsd / 60000.0` against a hardcoded price that never
     * updated, and it survived for months because nothing checked it and nobody can eyeball a
     * conversion.
     */
    val fiatBalance: StateFlow<String> = combine(balance, price, displayCurrency) { sats, priceData, currency ->
        val dgb = sats / 100_000_000.0
        app.aroundtheblock.wallet.core.FiatDisplay.format(
            dgb = dgb,
            code = currency.code,
            rate = priceData?.rateFor(currency.code) ?: 0.0,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "$ --")

    init {
        adoptLegacyCurrencyIfUnset()
        fetchPricePeriodically()
        viewModelScope.launch(Dispatchers.IO) { refreshUnverified() }
        viewModelScope.launch { refreshUserRecords() }
        pollNativeBalance()
        loadRecoveryTimestamp()
        // The stable sync-target tip ([_externalTip]) is now derived natively in
        // pollNativeBalance()'s height poll (a monotonic max of the validated
        // header height and the peer estimate) — no digiscope.me /api/chain/tip
        // HTTP call. See the tipCandidate latch there.
    }

    /** One-shot fetch of the wallet's stored creation/recovery timestamp,
     *  feeding the scan-window banner. */
    private fun loadRecoveryTimestamp() {
        viewModelScope.launch {
            val cfg = withContext(Dispatchers.IO) { walletConfigDao.get() }
            // creationTimestamp is the value the user picked on the
            // recovery date screen (or "now" for fresh wallets). For a
            // fresh wallet, treat values within the last few minutes as
            // "no scan window concern" — the wallet doesn't have older
            // history that would be missed.
            val ts = cfg?.creationTimestamp ?: 0L
            val nowSec = System.currentTimeMillis() / 1000
            _recoveryFromTimestamp.value = if (ts > 0 && (nowSec - ts) > 600) ts else null
        }
    }

    /** Process-death watchdog. Poked on every balance-poll tick. If the
     *  peer count has been 0 for [STALL_THRESHOLD_MS] continuously we
     *  assume SyncService has been reaped (OOM kill, aggressive OEM task
     *  manager, etc.) and kick startForegroundService to bring it back.
     *
     *  The UI process is clearly alive when this runs — it's the one
     *  polling — so even if the service is dead this call can still
     *  schedule its recreation. SyncService.onStartCommand is idempotent
     *  (the early-return on `syncAlreadyLaunched` is per-instance, so a
     *  fresh instance will re-wire everything).
     *
     *  Rate-limited by [WATCHDOG_COOLDOWN_MS] so that if the service keeps
     *  dying we don't hot-loop. */
    private fun checkPeerWatchdog(peers: Int) {
        val now = System.currentTimeMillis()
        if (peers > 0) {
            if (peersZeroSinceMs != 0L) peersZeroSinceMs = 0L
            return
        }
        if (peersZeroSinceMs == 0L) {
            peersZeroSinceMs = now
            return
        }
        val stalledMs = now - peersZeroSinceMs
        val cooledDown = now - lastWatchdogKickMs > WATCHDOG_COOLDOWN_MS
        if (stalledMs >= STALL_THRESHOLD_MS && cooledDown) {
            lastWatchdogKickMs = now
            android.util.Log.w(
                "WalletVM",
                "watchdog: peers=0 for ${stalledMs / 1000}s — kicking SyncService"
            )
            try {
                val intent = android.content.Intent(
                    application,
                    app.aroundtheblock.wallet.service.SyncService::class.java
                )
                androidx.core.content.ContextCompat
                    .startForegroundService(application, intent)
            } catch (t: Throwable) {
                android.util.Log.e("WalletVM", "watchdog: startForegroundService threw", t)
            }
        }
    }

    /** Poll the C core for balance and transactions every 5 seconds.
     *  The C core tracks these from SPV sync — Room DB is secondary. */
    private fun pollNativeBalance() {
        // MUST run off the main thread. The native reads below (getPeerCount,
        // getBalance, getTransactionDetails, …) take the v3.7.1 PEER_GUARD
        // mutex. During a send the broadcast/Dandelion-stem path holds that
        // mutex while writing to peers; a main-thread getPeerCount() then
        // blocks behind it and ANRs the UI (observed: ~52s input stall on a
        // test send, v3.7.2). Dispatchers.IO turns that contention into a
        // harmless background wait — matches refresh()'s dispatcher.
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                // The quick start's line goes once this wallet's own sync has finished.
                if (_unverified.value != null) refreshUnverified()

                // Both read before this poll's balance and rows: see updateRestoreNudge.
                val nudgeOpen = restoreNudgeClosed != true
                val loadedBeforePoll = nudgeOpen && nativeWalletLoaded()
                val syncedBeforePoll = nudgeOpen && prefs.getBoolean("has_synced", false)

                // Poll balance
                val nativeBalance = NativeBridge.getBalance()
                if (nativeBalance != _balance.value) {
                    // Anti-flash guard — ONLY during the initial rescan
                    // before we've ever been synced. The C core can
                    // briefly report balance=0 while merkleblocks are
                    // still in-flight during the very first load; we
                    // don't want the UI to blink from the persisted
                    // last_balance down to 0 and back up.
                    //
                    // But once the wallet has reached Complete at least
                    // once, trust the native balance authoritatively —
                    // otherwise a genuine send whose inputs correctly
                    // reduce the UTXO set gets stuck at the old (higher)
                    // value forever, making balance look permanently
                    // inflated. That was the original user's "4 DGB
                    // shown but all spent" symptom.
                    val hasBeenSynced = hasReachedSyncedOnce
                    val guardBlocks = !hasBeenSynced && nativeBalance == 0L && _balance.value > 0
                    if (!guardBlocks) {
                        _balance.value = nativeBalance
                        prefs.edit().putLong("last_balance", nativeBalance).apply()
                    }
                }

                // Poll DigiDollar balance (cents). DigiDollar is live on both
                // networks (mainnet softfork activated 2026-07-18); this is nonzero
                // once the wallet syncs real DD txs on whichever network it's on.
                val ddCents = NativeBridge.getDigiDollarBalance()
                if (ddCents != _ddBalance.value) {
                    _ddBalance.value = ddCents
                    prefs.edit().putLong("last_dd_balance", ddCents).apply()
                }

                // Poll the shown peer count — publish to the StateFlow so the status
                // line shows it and Send/Receive can gate their UI on live connectivity.
                // Handshaken peers only: a peer that is still connecting is not shown as
                // a peer and cannot carry a send.
                val shownPeers = NativeBridge.getHandshakedPeerCount()
                if (shownPeers != _peerCount.value) _peerCount.value = shownPeers

                // The recovery decisions below ask a different question, "is any socket
                // open or opening?", so they keep the count that includes connecting
                // peers: while a dial is in flight there is nothing to wake or kick.
                val peers = NativeBridge.getPeerCount()

                // Process-death watchdog — see docs/bugs/peer-keepalive-proc-death.md.
                // If peers has been 0 for a sustained window, SyncService may have
                // been OOM-reaped while the UI process stayed alive (confirmed via
                // am_finish_activity "proc died" logs). Poke the service via
                // startForegroundService so Android recreates it; the service is
                // idempotent so this is a no-op if it's already running.
                checkPeerWatchdog(peers)

                // Active-screen connection readiness. While the user is actively
                // on this screen, gently wake a dormant (0-peer) SPV manager on
                // this ~5s tick instead of waiting on the 10s SyncService
                // keepalive — so a send/receive isn't left waiting on a cold
                // connection. startSync() only (no forceReconnect): the keepalive
                // and onResume own the heavier recreate, and keeping this layer
                // gentle means it can't add broadcast latency or re-open the
                // v3.7.1 recreate race. Tor-guarded so we never dial direct while
                // the SOCKS proxy is still wiring up (would leak our IP). The C
                // core self-heals nonzero counts on its own, and startSync no-ops
                // above 0 peers, so this only fires at exactly 0.
                val torState = torManager.state.value
                val torComingUp = torManager.isEnabled &&
                    (torState is TorState.Starting || torState is TorState.Connecting)
                if (shouldWakePeers(screenActive, torComingUp, peers, ownNodePlan.value?.nobodyDialled == true)) {
                    android.util.Log.i("WalletVM", "active screen + 0 peers — gentle startSync wake")
                    try {
                        NativeBridge.startSync()
                    } catch (t: Throwable) {
                        android.util.Log.w("WalletVM", "active-screen wake startSync threw", t)
                    }
                }

                // Poll transactions
                var currentHeight = NativeBridge.getLastBlockHeight()
                val estHeight = NativeBridge.getEstimatedBlockHeight()
                // Do NOT clamp currentHeight up to estHeight. During catch-up est
                // is always ahead of the real last block, so clamping pinned the
                // displayed "Block X of Y" to the network tip — the UI showed a
                // frozen "23,637,113 of 23,637,113 / 100%" while the real scan
                // climbed underneath, making sync look locked up. It also flat-lined
                // the ETA samples. Publish the true last-block height so the bar,
                // percent, and ETA all move honestly. (Completion shows 100% via
                // SyncState.Complete, not via current==target.)

                // Publish raw block heights for the verbose sync UI, and
                // record a rolling sample for ETA computation. Cap at 24
                // entries (~2 minutes of history at the 5s poll cadence).
                _currentBlock.value = currentHeight
                _targetBlock.value = if (estHeight > 0) estHeight else currentHeight
                // Sovereign stable tip (replaces the removed digiscope.me
                // /api/chain/tip HTTP call): a MONOTONIC high-water mark of ONLY
                // the PoW-validated header height (getLastBlockHeight). Headers
                // carry proof-of-work and only grow, so this is genuinely
                // monotonic AND un-inflatable by a peer — it gives
                // deriveSyncFrontier a stable floor so the denominator can't
                // churn downward ("99% -> 60% -> 99%") without any external call.
                // The peer estimate (estHeight, published live as _targetBlock /
                // targetHeight) is deliberately NOT latched: it is a single-peer
                // CLAIM the native core flags as inflatable, so latching it would
                // let one transient inflated estimate pin the bar below 100%
                // forever. Left live, deriveSyncFrontier maxes against it and a
                // spike self-heals on the next poll.
                if (currentHeight > _externalTip.value) _externalTip.value = currentHeight
                // CF frontier (functional sync height in CF-only). Poll every cycle so the
                // honesty gate un-latches when cfheaders catches up (must keep polling post-Complete).
                _cfTip.value = runCatching { NativeBridge.getCFChainTipHeight().toLong() }.getOrDefault(0L)

                // ── Paced-convoy progress + abandonment surfacing (spec Part E) ──
                // The CF SCAN frontier is the only honest progress signal under the
                // convoy (it holds the header/cfheader frontiers a full window ahead
                // on purpose). NOT getCfScanLedgerCounts()[0] — that is
                // scannedThrough, which LAGS after a B2 abandonment.
                val scanFrontier =
                    runCatching { NativeBridge.getLowestNeededHeight() }.getOrDefault(0L)
                _scanFrontier.value = scanFrontier

                // Capture the bottom of a band the valve is ABOUT to abandon. While
                // getConvoyAbandonmentPending() > 0 the valve owns the hole that PINS
                // the frontier, and it holds it there across CF_CONVOY_REARM_MAX
                // re-arm cycles (~22 min) before deciding — so a 5s poll sees it. This
                // is the only way to name the range: native exposes abandonedBelow
                // (the top) but nothing for the bottom, and getAbandonedCount() is
                // abandonedBelow - ledger.start, i.e. the whole scanned range rather
                // than the heights actually abandoned.
                val abandonPending =
                    runCatching { NativeBridge.getConvoyAbandonmentPending() }.getOrDefault(0)
                if (abandonPending > 0 && scanFrontier > 0) {
                    pendingAbandonmentLowHint = scanFrontier
                }
                val abandonedBelow =
                    runCatching { NativeBridge.getAbandonedBelow() }.getOrDefault(0L)
                if (abandonedBelow > 0) {
                    val recorded = CfAbandonmentStore.noteAbandonment(
                        application, abandonedBelow, pendingAbandonmentLowHint,
                    )
                    if (recorded) {
                        android.util.Log.w("WalletVM",
                            "CF band abandoned — abandonedBelow=$abandonedBelow " +
                                "lowHint=$pendingAbandonmentLowHint; surfacing recover-me banner")
                    }
                } else if (CfAbandonmentStore.noteScanCoverage(
                        application, abandonedBelow, scanFrontier,
                    ) || run {
                        // FOURTH path, for the case the two-phase witness structurally
                        // cannot reach. Observed on a Note 8 (v4.0.44): the banner showing
                        // while native reported abandonedBelow == 0. The band is a persisted
                        // Kotlin record; the native ledger had been re-initialised, so
                        // nothing was clamping — but the scan sat far ABOVE the band, so
                        // Phase 1 could never fire again and Phase 2 refuses without it.
                        // Stuck forever, on a range that had in fact been scanned.
                        //
                        // scannedThrough settles it directly: contiguous over evaluated
                        // heights, never past an outstanding or given-up hole. Qualified by
                        // the ledger's START, because contiguity is measured from there and a
                        // ledger re-initialised above the band proves nothing about it.
                        // A band to be checked again (BAND-RECHECK) is settled by the same proof, when its low
                        // edge is known: with an unknown one only "Scan for missing funds" or a rebuild settles it.
                        val band = CfAbandonmentStore.unrecoveredBand(application)
                            ?: CfAbandonmentStore.recheckBand(application)?.takeIf { it.lowKnown }
                        val counts = runCatching { NativeBridge.getCfScanLedgerCounts() }
                            .getOrDefault(LongArray(0))
                        val ledgerStart = runCatching { NativeBridge.getScanLedgerStart() }
                            .getOrDefault(0L)
                        band != null && counts.size >= 4 &&
                            CfAbandonmentStore.coverageIsProven(
                                bandLow = band.low,
                                bandHigh = band.high,
                                ledgerStart = ledgerStart,
                                scannedThrough = counts[0],
                                abandonedBelow = abandonedBelow,
                                gaveUp = counts[2],
                                lowKnown = band.lowKnown,
                            ) && CfAbandonmentStore.markRecovered(application)
                    }
                ) {
                    // THIRD recovery path, and the only unattended one. SyncService's
                    // frozen-CF recovery / corrupt-chain heal / post-timeout re-anchor
                    // each delete CfScanLedgerStore and re-Init the native ledger at
                    // the floor, so abandonedBelow returns to 0 and the ORDINARY scan
                    // re-covers the band — no reconcile, no rescan, nothing on either
                    // of those paths called. Without this the wallet would nag
                    // "History gap" and refuse Synced forever over a gap that has
                    // already closed. TWO-PHASE inside noteScanCoverage (fix wave R1):
                    // a floor that lands ABOVE the band must NOT clear it, and for a
                    // resume-surfaced band (top == floor-1) that is exactly what an
                    // ordinary reconnect produces — so clearing also requires having
                    // OBSERVED the frontier inside the band first.
                    android.util.Log.i("WalletVM",
                        "abandoned CF band re-covered by the ordinary scan " +
                            "(abandonedBelow=0, scanFrontier=$scanFrontier) — banner cleared")
                }
                // Re-read every tick (in-memory prefs map): a reconcile that sets the
                // recovered signal must clear the banner within one poll.
                _abandonedBand.value = CfAbandonmentStore.unrecoveredBand(application)
                _recheckBand.value = CfAbandonmentStore.recheckBand(application)

                // ETA samples ride the SAME frontier the bar shows, so "% · N
                // remaining" is internally consistent. Falls back exactly as
                // deriveSyncFrontier does when the scan frontier isn't up yet.
                val etaSample = when {
                    scanFrontier > 0 -> scanFrontier
                    _cfTip.value > 0 -> _cfTip.value
                    else -> currentHeight
                }
                if (etaSample > 0) {
                    synchronized(scanSamplesLock) {
                        scanSamples.addLast(System.currentTimeMillis() to etaSample)
                        while (scanSamples.size > 24) scanSamples.removeFirst()
                    }
                }
                // The activity list: the shared core's rows (BRTxRows.h), in its order. Display only;
                // the amount, fee and date are the core's and the list is never re-sorted here.
                // One line, so LogRedactionSourceGateTest marks txRows as transaction data.
                val nowSecs = System.currentTimeMillis() / 1000L
                val txRows = TransactionRows.parse(NativeBridge.getTransactionRows(nowSecs, TransactionRows.LIMIT))
                updateRestoreNudge(syncedBeforePoll, loadedBeforePoll, txRows.size, nativeBalance, ddCents)
                // Log every ~60s for debugging. Heights and peers only: a transaction row (txid, amounts,
                // addresses) never goes to logcat (4.1.2 row 7, K1).
                if (System.currentTimeMillis() % 60000 < 5000) {
                    android.util.Log.d("WalletVM", "heights: last=$currentHeight est=$estHeight peers=$peers")
                }
                if (txRows.isNotEmpty()) {
                    // Exclude unconfirmed txs: their blockHeight is TX_UNCONFIRMED
                    // (native INT32_MAX = 2_147_483_647). A pending send would
                    // otherwise poison this floor and the height/progress readout
                    // would jump to ~2.1 billion. Real block heights are ~23M.
                    val maxTxHeight = txRows.map { it.blockHeight }
                        .filter { it > 0 && it < Int.MAX_VALUE.toLong() }
                        .maxOrNull() ?: 0L

                    // Confirmations are measured against their OWN tip, deliberately kept separate
                    // from `currentHeight`. `currentHeight` is the PoW-validated native height that
                    // drives the progress bar, the ETA samples and the monotonic _externalTip that
                    // deriveSyncFrontier uses as its denominator; a remembered value must never
                    // reach any of those, because a tip read back from prefs is not something this
                    // session verified against the chain.
                    //
                    // This used to floor `currentHeight` itself to maxTxHeight, which is where the
                    // "newest transaction always shows 1 confirmation on open" bug came from: for
                    // the newest tx, maxTxHeight IS its own height, so the count collapsed to
                    // maxTxHeight - maxTxHeight + 1 = 1 until the real tip loaded. Users read that
                    // as the wallet re-verifying their transaction on every launch; nothing was
                    // re-verified, the tip it was measured against was simply wrong.
                    if (currentHeight > 0) ChainTipStore.record(application, currentHeight)
                    val confTip = ChainTipPolicy.effectiveChainTip(
                        nativeTip = currentHeight,
                        persistedTip = ChainTipStore.read(application),
                        maxTxHeight = maxTxHeight,
                    )

                    // Each row as the core gives it: a send is its payee amount, the fee its own
                    // line (unknown when the wallet lacks a parent: no fee shown). The only thing
                    // read from the app's own record of a broadcast is who a payee row paid.
                    val shown = txRows.map { row ->
                        TransactionRows.entity(row, confTip, outgoingTxStore.lookup(row.txid)?.toAddress)
                    }
                    if (shown != _transactions.value) {
                        _transactions.value = shown
                    }

                    // Classify each visible tx for the activity list: DigiAsset if
                    // the wallet tracks an asset output for it, else DigiDollar per
                    // the native classifier, else plain DGB. Cheap — one DB read
                    // plus a hash lookup per row (list is display-capped).
                    val assetTxids = runCatching { assetManager.assetTxids() }.getOrDefault(emptySet())
                    val kinds = shown.associate { tx ->
                        val ddType = runCatching { NativeBridge.digiDollarTxType(tx.txid) }.getOrDefault(0)
                        tx.txid to classifyTxKind(tx.txid in assetTxids, ddType)
                    }
                    if (kinds != _txKinds.value) _txKinds.value = kinds

                    // What each DigiDollar transaction did, read from the transaction itself (its
                    // DigiDollar type, and whose outputs it pays and spends): a mint, a transfer sent or
                    // received, a transfer to the wallet itself, a redemption. The DGB movement is not
                    // read for it — a mint sends DGB away while dollars arrive, a redemption brings DGB
                    // back while dollars are burned.
                    val ddEvents = shown.mapNotNull { tx ->
                        if (kinds[tx.txid] != TxKind.DIGIDOLLAR) return@mapNotNull null
                        DigiDollarEvent.of(runCatching { NativeBridge.digiDollarEvent(tx.txid) }.getOrNull())
                            ?.takeIf { it.kind != DigiDollarEvent.Kind.NONE }
                            ?.let { tx.txid to it }
                    }.toMap()
                    if (ddEvents != _txDdEvents.value) _txDdEvents.value = ddEvents

                    // Type-appropriate amount per non-DGB row: DigiDollar → the dollars its event
                    // moved, DigiAsset → the token count moved (ownership-bucketed, direction-aware).
                    // Owned-script set built once here, not per row. Absent entry → row shows plain DGB.
                    val ownedScripts = runCatching { assetManager.buildOwnedScriptHexes() }
                        .getOrDefault(emptySet())
                    val typedAmounts = shown.mapNotNull { tx ->
                        val display: TypedAmount? = when (kinds[tx.txid]) {
                            TxKind.DIGIDOLLAR -> ddEvents[tx.txid]?.cents?.takeIf { it > 0L }
                                ?.let { TypedAmount.Formatted(formatDigiDollar(it)) }
                            TxKind.DIGIASSET -> runCatching {
                                assetManager.assetAmountForTx(tx.txid, tx.amount < 0, ownedScripts)
                            }.getOrNull()?.let { TypedAmount.Asset(it) }
                            else -> null
                        }
                        display?.let { tx.txid to it }
                    }.toMap()
                    if (typedAmounts != _txTypedAmounts.value) _txTypedAmounts.value = typedAmounts
                }

                delay(5_000L)
            }
        }
    }

    /**
     * Fetch price now and then every 5 minutes, while Show prices is on. Turning it off cancels the
     * loop and drops the price held here; turning it on fetches at once.
     */
    private fun fetchPricePeriodically() {
        viewModelScope.launch {
            pricesShown.collectLatest { on ->
                if (!on) {
                    _price.value = null
                    return@collectLatest
                }
                while (true) {
                    runCatching { _price.value = priceProvider.fetchPrice() }
                    delay(5 * 60 * 1000L)
                }
            }
        }
    }

    /** Get a receive address for [index]. Delegates to WalletManager (bech32 by default). */
    fun getReceiveAddress(index: Int = 0, format: Int = 2): String? =
        walletManager.getReceiveAddress(index, format = format)

    /** The wallet's DigiDollar receive address (TD… testnet / DD… mainnet). Null if locked. */
    fun getDigiDollarReceiveAddress(): String? =
        walletManager.getDigiDollarReceiveAddress()

    companion object {
        /** Peer-count=0 must persist this long before the watchdog fires. */
        private const val STALL_THRESHOLD_MS = 60_000L

        /** Minimum gap between consecutive watchdog kicks. */
        private const val WATCHDOG_COOLDOWN_MS = 90_000L

        /**
         * Format satoshis to a human-readable DGB string with up to 8 decimal places.
         * Example: 123456789012 → "1,234.56789012 DGB"
         */
        fun formatSatoshis(satoshis: Long): String = "${formatSatoshisBare(satoshis)} DGB"

        /** The same figure without the " DGB" suffix, for places that show the DigiByte mark
         *  instead of the word — currently the hero balance. Kept separate rather than made a
         *  flag on [formatSatoshis] so the two call sites that still want the text ticker
         *  cannot lose it by accident. */
        fun formatSatoshisBare(satoshis: Long): String {
            val dgb = satoshis / 100_000_000.0
            val fmt = NumberFormat.getNumberInstance(Locale.US).apply {
                minimumFractionDigits = 2
                maximumFractionDigits = 8
            }
            return fmt.format(dgb)
        }

        /** DigiDollar cents → USD string. Example: 5000 → "$50.00" */
        fun formatDigiDollar(cents: Long): String {
            val dollars = cents / 100.0
            val fmt = NumberFormat.getNumberInstance(Locale.US).apply {
                minimumFractionDigits = 2
                maximumFractionDigits = 2
            }
            return "$" + fmt.format(dollars)
        }
    }
}
