package app.aroundtheblock.wallet.service

import android.content.Context
import android.os.SystemClock
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.send.HeaderClimb
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.CancelPreflight
import app.aroundtheblock.wallet.core.send.CancelSend
import app.aroundtheblock.wallet.core.send.CancelSendFlow
import app.aroundtheblock.wallet.ui.settings.ReconcileScreenEntryPoint
import dagger.hilt.android.EntryPointAccessors
import app.aroundtheblock.wallet.core.send.ReportedConfirmations
import app.aroundtheblock.wallet.core.send.UserRescan
import app.aroundtheblock.wallet.core.send.Rescan
import app.aroundtheblock.wallet.core.send.SendActions
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.TryAgain
import app.aroundtheblock.wallet.core.send.UnconfirmedSends
import app.aroundtheblock.wallet.core.send.WalletSends
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.ui.settings.requestSyncResumeNearTip
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * TX-QUEUE PR 7 (design 6.2): this process's one [UnconfirmedSends], over the wallet it runs, and what drives its
 * clocks: [whileOpen] for as long as the app is open, and the sync service's poll ([look]), which also counts blocks
 * with the app in the background. In the process and not in the service: a service whose loop has died is one
 * of the things the clock is there to notice.
 */
object UnconfirmedSendsWatch {

    const val PERIOD_MS = 5_000L
    private const val PREFLIGHT_EVERY = 12L
    private const val LOOK_ONCE_MS = 2_000L

    @Volatile private var instance: UnconfirmedSends? = null
    @Volatile private var runner: SendActions? = null
    @Volatile private var cancelFlow: CancelSendFlow? = null

    /** Its own scope: a look stuck on a native lock must not hold up the clock or the screen that started it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun of(context: Context): UnconfirmedSends = instance ?: synchronized(this) {
        instance ?: build(context.applicationContext).also { instance = it }
    }

    private fun build(app: Context): UnconfirmedSends {
        val wallet = ActiveWallet.scope(app)
        return UnconfirmedSends(
            wallet = WalletSends.Bridge,
            marks = SendMarks(app, wallet),
            rolledBack = { RolledBackSends(app, wallet).all() },
            gate = { SendGate.read() },
            climb = HeaderClimb(UserRescan.PROCESS),
            tip = {
                UnconfirmedSends.Tip.of(
                    atTip = SyncService.atSendTip(app, wallet),
                    headerHeight = NativeBridge.getLastBlockHeight(),
                    scanFrontier = NativeBridge.getLowestNeededHeight(),
                    mark = NativeBridge.getSendGateVerifiedMark(),
                    peers = NativeBridge.getHandshakedPeerCount(),
                    peerHeight = NativeBridge.getEstimatedBlockHeight(),
                    manager = runCatching { NativeBridge.peerManagerGeneration() }.getOrNull(),
                )
            },
            // Asked with the cancel preflight's last answer, as the call itself will be (review H1).
            cancelOffer = { CancelSend.offer(it, SendMarks(app, wallet).read()) },
        )
    }

    /** TX-QUEUE PR 8: "Cancel this send", one for the process, so a cancel under way outlives the screen it began on. */
    fun cancels(context: Context): CancelSendFlow = cancelFlow ?: synchronized(this) {
        cancelFlow ?: buildCancels(context.applicationContext).also { cancelFlow = it }
    }

    private fun buildCancels(ctx: Context): CancelSendFlow {
        val wallet = ActiveWallet.scope(ctx)
        return CancelSendFlow(
            scope = scope,
            // The pre-spend pass holds every asset output out first (SpendPreflight): the core needs to be told it ran.
            // The cancel preflight, not SpendPreflight.completed(): that one asks the send gate, which waits on the very
            // send being cancelled, and would never run the pass (review H1).
            prepare = { txid -> CancelSend.prepare(ctx, wallet, txid, CancelPreflight.run()) },
            run = { plan ->
                val outcome = CancelSend.run(ctx, wallet, plan, CancelPreflight.run())
                clearAssetRows(ctx, outcome)
                look(ctx)
                outcome
            },
        )
    }

    /** An asset send's rows are cleaned as for a dead send (design 6.4); a re-send then reads the attempt as CONFLICTED. */
    private suspend fun clearAssetRows(ctx: Context, outcome: CancelSend.Outcome) {
        val gone = when (outcome) {
            is CancelSend.Outcome.Sent -> outcome.gone
            is CancelSend.Outcome.Saving -> outcome.gone
            else -> return
        }
        runCatching {
            val assets = EntryPointAccessors.fromApplication(ctx, ReconcileScreenEntryPoint::class.java).assetManager()
            val owned = assets.buildOwnedScriptHexes()
            if (owned.isNotEmpty()) gone.forEach { (txid, outputs) -> assets.clearDeadAssetSend(txid, owned, outputs) }
        }.onFailure { android.util.Log.w("UnconfirmedSends", "asset rows not cleaned after a cancel", it) }
    }

    /** What the user taps on such a send, one for the process. */
    fun actions(context: Context): SendActions = runner ?: synchronized(this) {
        runner ?: buildActions(context.applicationContext).also { runner = it }
    }

    private fun buildActions(app: Context): SendActions {
        val wallet by lazy { ActiveWallet.scope(app) }
        val sends by lazy { of(app) }
        return SendActions(
            scope = scope,
            tryAgain = { txid -> TryAgain.run(app, wallet, txid) },
            rescan = {
                Rescan.start(
                    peers = { NativeBridge.getHandshakedPeerCount() },
                    verifiedMark = { NativeBridge.getSendGateVerifiedMark() },
                    running = { sends.fetchingHeaders(SystemClock.elapsedRealtime()) },
                    rescan = { NativeBridge.rescan() },
                    reconnect = { requestSyncResumeNearTip(app) },
                    started = { from ->
                        sends.rescanStarted(from, runCatching { NativeBridge.peerManagerGeneration() }.getOrNull(), SystemClock.elapsedRealtime())
                    },
                )
            },
            checkAgain = { txid ->
                ReportedConfirmations.checkAgain(
                    txid,
                    reportedHeight = { SendMarks(app, wallet).read().reportedHeight(it) },
                    peers = { NativeBridge.getHandshakedPeerCount() },
                    verifiedMark = { NativeBridge.getSendGateVerifiedMark() },
                    recheck = { id, height -> NativeBridge.recheckServerHeight(id, height) },
                    held = { HeldTx.read(it) },
                )
            },
        )
    }

    /** The headers a rescan would fetch again: from the checkpoint it returns to, up to the tip. 0: not known. Reads
     *  natives (one under the wallet's lock): never on the main thread. */
    fun rescanHeaders(): Long = runCatching {
        HeaderClimb.rescanHeaders(NativeBridge.getWalletBirthCheckpointHeight(), NativeBridge.getEstimatedBlockHeight())
    }.getOrDefault(0L)

    /** One look, now, on the caller's thread. */
    fun look(context: Context) {
        try {
            of(context).look(SystemClock.elapsedRealtime())
            WaitingSendWatch.look(context, SystemClock.elapsedRealtime())   // TX-QUEUE PR 6: the waiting send's count
            SendNotifications.look(context)   // TX-QUEUE PR 10: says it outside the app, from the same look
        } catch (e: Exception) {
            android.util.Log.w("UnconfirmedSends", "look failed", e)
        } catch (e: LinkageError) {
            android.util.Log.w("UnconfirmedSends", "look failed", e)
        }
    }

    /**
     * TX-QUEUE PR 10: one look at the end of the background worker's catch-up, for a process whose sync service is gone:
     * what a notification said may have stopped being so. Waits [LOOK_ONCE_MS] at most: a look stuck on a native lock is
     * left to end by itself.
     */
    suspend fun lookOnce(context: Context) {
        val look = scope.launch { look(context) }
        withTimeoutOrNull(LOOK_ONCE_MS) { look.join() }
    }

    /** Runs until cancelled: the activity is started, so the app is open. */
    suspend fun whileOpen(context: Context) = SendNotifications.whileOnScreen(context) {
        val sends = of(context)
        var ticks = PREFLIGHT_EVERY - 1L
        try {
            while (true) {
                scope.launch { look(context) }
                sends.tick(SystemClock.elapsedRealtime(), appOpen = true)
                // The offer asks the cancel preflight's last answer: keep it current while a send needs a word.
                if (++ticks % PREFLIGHT_EVERY == 0L && sends.shown.value.isNotEmpty()) scope.launch { runCatching { CancelPreflight.run() } }
                delay(PERIOD_MS)
            }
        } finally {
            sends.tick(SystemClock.elapsedRealtime(), appOpen = false)
        }
    }
}
