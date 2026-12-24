package app.aroundtheblock.wallet.service

import android.content.Context
import android.os.SystemClock
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.send.HeaderClimb
import app.aroundtheblock.wallet.core.send.HeldTx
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

/**
 * TX-QUEUE PR 7 (design 6.2): this process's one [UnconfirmedSends], over the wallet it runs, and what drives its
 * clocks: [whileOpen] for as long as the app is open, and the sync service's poll ([look]), which also counts blocks
 * with the app in the background. In the process and not in the service: a service whose loop has died is one
 * of the things the clock is there to notice.
 */
object UnconfirmedSendsWatch {

    const val PERIOD_MS = 5_000L

    @Volatile private var instance: UnconfirmedSends? = null
    @Volatile private var runner: SendActions? = null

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
        )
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
        } catch (e: Exception) {
            android.util.Log.w("UnconfirmedSends", "look failed", e)
        } catch (e: LinkageError) {
            android.util.Log.w("UnconfirmedSends", "look failed", e)
        }
    }

    /** Runs until cancelled: the activity is started, so the app is open. */
    suspend fun whileOpen(context: Context) {
        val sends = of(context)
        try {
            while (true) {
                scope.launch { look(context) }
                sends.tick(SystemClock.elapsedRealtime(), appOpen = true)
                delay(PERIOD_MS)
            }
        } finally {
            sends.tick(SystemClock.elapsedRealtime(), appOpen = false)
        }
    }
}
