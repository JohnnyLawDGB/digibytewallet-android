package app.aroundtheblock.wallet.service

import android.content.Context
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.WaitingSendStore
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.core.send.WalletSends
import app.aroundtheblock.wallet.core.wallets.ActiveWallet

/**
 * TX-QUEUE PR 6 (design 5.3): the waiting send of the wallet this process runs, as the screens read it. Every read
 * here touches natives or files: never on the main thread. Nothing here builds, signs or publishes anything.
 */
object WaitingSendWatch {

    /** The store, opened for the wallet this process runs; [openedFor]: refuse writes once that is another wallet. */
    fun store(context: Context, openedFor: String? = null): WaitingSendStore {
        val app = context.applicationContext
        return WaitingSendStore(app, ActiveWallet.scope(app), openedFor)
    }

    /** The identity of the wallet this process runs, as a screen sees it when it opens (design 7.2). */
    fun identity(context: Context): String? {
        val app = context.applicationContext
        return runCatching { SendMarks.recordIdentity(app, ActiveWallet.scope(app)) }.getOrNull()
    }

    /** The waiting send now, settled by the restart table of 5.3; null when none is waiting. */
    fun now(context: Context): WaitingSends.Status? = try {
        val app = context.applicationContext
        val scope = ActiveWallet.scope(app)
        WaitingSends.now(app, scope, SendGate.read(), SyncService.atSendTip(app, scope), fee = ::feeOf)
    } catch (e: Exception) {
        null
    } catch (e: LinkageError) {
        null
    }

    /**
     * One look of the "checking" count (design 5.3: 20 blocks at the tip in this process), from the process's look
     * ([UnconfirmedSendsWatch.look]), then the request is settled. Nothing to look at when no request carries a txid.
     */
    fun look(context: Context, nowMs: Long) {
        try {
            val app = context.applicationContext
            val scope = ActiveWallet.scope(app)
            val request = WaitingSendStore(app, scope).read().request ?: return
            if (!request.signed) return
            val checking = if (HeldTx.provenAbsent(HeldTx.read(request.signedTxid))) setOf(request.signedTxid) else emptySet()
            val header = NativeBridge.getLastBlockHeight()
            val frontier = NativeBridge.getLowestNeededHeight()
            val atTip = SyncService.atSendTip(app, scope) && frontier > 0L
            WaitingSends.Check.PROCESS.look(nowMs, atTip, minOf(header, frontier - 1L), checking)
            now(app)
        } catch (e: Exception) {
            android.util.Log.w("WaitingSend", "look failed", e)
        } catch (e: LinkageError) {
            android.util.Log.w("WaitingSend", "look failed", e)
        }
    }

    /** The fee the wallet has for [txid], for a record written by the restart table; 0 when it does not know. */
    private fun feeOf(txid: String): Long =
        runCatching { WalletSends.rows(WalletSends.Bridge.details())?.firstOrNull { it.txid == txid }?.fee }
            .getOrNull()?.takeIf { it >= 0L } ?: 0L
}
