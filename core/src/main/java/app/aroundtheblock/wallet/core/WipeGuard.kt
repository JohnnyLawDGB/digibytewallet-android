package app.aroundtheblock.wallet.core

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Whether a wallet wipe has begun in this process. `WalletManager.wipeWallet` says so before it stops or erases
 * anything, and then waits (bounded) for whoever holds a save lock ([WalletTxPersister.drainForWipe]). Every write
 * of the wallet's saved transactions and of what is known about its sends asks here, under that lock, so a step
 * that was under way cannot put a wiped store back.
 *
 * It stays set after a wipe that erased the seed: that process is about to end, and until it does nothing of the
 * wiped wallet may be written. One case runs on, the launch that finishes an erasure left owed and never loaded a
 * wallet; the next wallet made in it releases the guard ([newWallet]). A wipe that left the wallet on the device
 * releases it itself.
 *
 * An operation of several steps takes [stopSince] at its start: it also stops when a wipe ran and ended meanwhile.
 */
object WipeGuard {
    private val running = AtomicInteger(0)
    private val begun = AtomicLong(0L)

    @Volatile private var erased = false

    fun begin() { begun.incrementAndGet(); running.incrementAndGet() }
    /** [seedGone]: the wallet is erased, and the guard stands. */
    fun end(seedGone: Boolean) {
        if (seedGone) erased = true
        running.decrementAndGet()
    }

    /** A wallet is about to be made here: what it writes is its own. Nothing while a wipe is running. */
    fun newWallet() { if (running.get() == 0) erased = false }

    /** A wipe is running, or has erased the wallet this process held. */
    val wiping: Boolean get() = running.get() > 0 || erased

    /** For the `@After` of a test that wipes: the guard outlives the test in its JVM. */
    fun resetForTest() { running.set(0); erased = false }

    /** True once a wipe runs, or has run since this call. */
    fun stopSince(): () -> Boolean {
        val at = begun.get()
        return { wiping || begun.get() != at }
    }
}
