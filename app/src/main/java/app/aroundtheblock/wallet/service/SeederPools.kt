package app.aroundtheblock.wallet.service

/**
 * How a fresh seeder answer joins a cached pool that merges answers over time (SEEDER-PEER-CAP).
 *
 * The numbers are the core's (BRSeederPeers.h: BRSeederPeersAccepted, BRSeederPoolDrop), handed in
 * as functions so this stays plain Kotlin that a unit test can run without the native library.
 * Until 2026-11 the pool only grew: every address not seen before was appended and written back,
 * and nothing was ever dropped, so whoever answers as the seeder could grow it without limit.
 */
internal object SeederPools {

    /**
     * [pool] after a fresh answer: the first [maxAdd] distinct entries of [fresh] become the pool's
     * NEWEST entries (its end), and as many of its OLDEST (its front) are dropped as [poolDrop]
     * says are needed to make room.
     *
     * Same [key] = same peer. A peer the answer lists again is not kept twice: its old entry is
     * removed and the answer's entry goes to the end, so a peer the seeder still serves is never
     * the one dropped for being old, and it carries the answer's services.
     *
     * [poolDrop] is `NativeBridge::seederPoolDrop`: (pooled, adding) -> how many to drop, at most
     * `pooled`. [maxAdd] is `NativeBridge.seederPeersAccepted(fresh.size)`; below 1 nothing is
     * added and an oversized pool is still brought back to the limit.
     */
    fun <T> merged(
        pool: List<T>,
        fresh: List<T>,
        maxAdd: Int,
        key: (T) -> Any,
        poolDrop: (pooled: Int, adding: Int) -> Int,
    ): List<T> {
        val taken = LinkedHashMap<Any, T>()
        for (p in fresh) {
            if (taken.size >= maxAdd.coerceAtLeast(0)) break
            taken.putIfAbsent(key(p), p)
        }
        val kept = pool.filter { key(it) !in taken }
        val drop = poolDrop(kept.size, taken.size).coerceIn(0, kept.size)
        return kept.drop(drop) + taken.values
    }
}
