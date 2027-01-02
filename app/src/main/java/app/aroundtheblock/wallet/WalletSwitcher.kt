package app.aroundtheblock.wallet

import android.util.Log
import app.aroundtheblock.wallet.core.wallets.EntryState
import app.aroundtheblock.wallet.core.wallets.WalletRegistry

/**
 * Switches the wallet by persisting the active id, ending the DigiStamp web session and restarting.
 * Hub logout is deliberately not called: wallet A's server session stays valid for A and its token
 * is in A's store.
 */
class WalletSwitcher internal constructor(
    private val registry: WalletRegistry,
    private val testnet: () -> Boolean,
    /** The wallet THIS process runs, not the registry's active id (an add already made the new one active). */
    private val currentId: () -> String,
    private val endWebSession: () -> Boolean,
    private val restart: () -> Unit,
    /** Stores the selected network; true when it landed. It takes effect with the restart. */
    private val selectNetwork: (testnet: Boolean) -> Boolean = { false },
) {
    enum class Result { RESTARTING, ALREADY_ACTIVE, UNKNOWN_WALLET, NOT_SAVED }

    /**
     * [switchTo], for a wallet of either network ([onTestnet]): the way to a wallet that opens from one
     * that does not (PIN-LAYER). The wallet is made active on its network before the network is selected.
     */
    fun open(id: String, onTestnet: Boolean): Result {
        if (onTestnet == testnet()) return switchTo(id)
        val entry = registry.find(id)
        if (entry == null || entry.state != EntryState.READY || (entry.testnet != null && entry.testnet != onTestnet)) return Result.UNKNOWN_WALLET
        if (!registry.setActive(onTestnet, id) || !selectNetwork(onTestnet)) return Result.NOT_SAVED
        endSessionAndRestart()
        return Result.RESTARTING
    }

    fun switchTo(id: String): Result {
        val net = testnet()
        val entry = registry.find(id)
        if (entry == null || entry.state != EntryState.READY || (entry.testnet != null && entry.testnet != net)) return Result.UNKNOWN_WALLET
        if (id == currentId()) return Result.ALREADY_ACTIVE
        if (!registry.setActive(net, id)) return Result.NOT_SAVED
        endSessionAndRestart()
        return Result.RESTARTING
    }

    private fun endSessionAndRestart() {
        val ended = try { endWebSession() } catch (t: Throwable) { false }
        runCatching { Log.i("WalletSwitcher", "web session end confirmed=$ended") }
        restart()
    }
}
