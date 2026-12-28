package app.aroundtheblock.wallet.core.send

/**
 * TX-QUEUE PR 10: what is stored of a notification, beside its cause ([SendMarks], [WaitingSendStore]): how many times
 * it was shown, as an Int. Above 0: it was shown, and what it said has not been known to be untrue since. Below 0: it was
 * shown that many times, and it stopped being so: it may be shown again. After [MAX_TIMES] it stays shown for good, so
 * a cause that comes and goes (a reorg, a gate, a server's answer) is said [MAX_TIMES] times at most, over every restart.
 */
internal object Told {
    const val MAX_TIMES = 3

    fun stands(stored: Any?): Boolean = (stored as? Int ?: 0) > 0

    fun said(stored: Any?): Int = kotlin.math.abs(stored as? Int ?: 0) + 1

    /** The value once it is known to be so no more; null when there is nothing to change. */
    fun notSo(stored: Any?): Int? = (stored as? Int)?.takeIf { it in 1 until MAX_TIMES }?.let { -it }
}
