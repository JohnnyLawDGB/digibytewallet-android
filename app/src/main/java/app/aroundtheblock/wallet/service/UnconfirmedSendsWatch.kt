package app.aroundtheblock.wallet.service

import android.content.Context
import android.os.SystemClock
import app.aroundtheblock.wallet.core.RolledBackSends
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.UnconfirmedSends
import app.aroundtheblock.wallet.core.send.WalletSends
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TX-QUEUE PR 7 (design 6.2): this process's one [UnconfirmedSends], over the wallet it runs, and what drives its
 * clocks: [whileOpen] for as long as the app is open, and the sync service's poll ([look]), which also counts blocks
 * with the app in the background. In the process and not in the service: a service whose loop has died is one
 * of the things the clock is there to notice.
 */
object UnconfirmedSendsWatch {

    const val PERIOD_MS = 5_000L

    @Volatile private var instance: UnconfirmedSends? = null
    private val looking = AtomicBoolean(false)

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
            tip = { UnconfirmedSends.Tip.of(SyncService.atSendTip(app, wallet), NativeBridge.getLastBlockHeight(), NativeBridge.getLowestNeededHeight()) },
        )
    }

    /** One look, now, on the caller's thread; nothing while another is under way. */
    fun look(context: Context) {
        if (!looking.compareAndSet(false, true)) return
        try {
            of(context).look(SystemClock.elapsedRealtime())
        } catch (e: Exception) {
            android.util.Log.w("UnconfirmedSends", "look failed", e)
        } catch (e: LinkageError) {
            android.util.Log.w("UnconfirmedSends", "look failed", e)
        } finally {
            looking.set(false)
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
