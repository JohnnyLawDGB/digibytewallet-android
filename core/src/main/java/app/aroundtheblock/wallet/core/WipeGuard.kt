package app.aroundtheblock.wallet.core

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Whether a wallet wipe has begun in this process. `WalletManager.wipeWallet` says so before it stops or erases
 * anything, and then waits (bounded) for whoever holds a save lock ([WalletTxPersister.drainForWipe]). Every write
 * of the wallet's saved transactions and of what is known about its sends asks here, under that lock, so a step
 * that was under way cannot put a wiped store back.
 *
 * An operation of several steps takes [stopSince] at its start: it also stops when a wipe ran and ended meanwhile.
 */
object WipeGuard {
    private val running = AtomicInteger(0)
    private val begun = AtomicLong(0L)

    fun begin() { begun.incrementAndGet(); running.incrementAndGet() }
    fun end() { running.decrementAndGet() }

    /** A wipe is running now. */
    val wiping: Boolean get() = running.get() > 0

    /** True once a wipe runs, or has run since this call. */
    fun stopSince(): () -> Boolean {
        val at = begun.get()
        return { wiping || begun.get() != at }
    }
}
