package app.aroundtheblock.wallet.core.db

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How many starts in a row ended while the wallet database was being opened: the one sign, on every Android version,
 * that a death with no exception behind it was the database's own (BOOTGUARD-NO-EXIT-REASON). The count is on disk
 * before the open begins and is zero again as soon as Room's first open answers, whatever it answers. The crash-loop breaker
 * (`BootGuard`, app), whose store this is, acts on it at [DEATHS_THAT_POINT_HERE].
 */
class DatabaseOpenMark(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun deaths(): Int = prefs.getInt(KEY, 0)

    fun clear() {
        if (deaths() != 0) prefs.edit().putInt(KEY, 0).commit()
    }

    /** Runs Room's first [open]: once it has answered, whatever it answered, the count is zero. */
    fun <T> around(open: () -> T): T = marked(open) { 0 }

    /** Runs a [probe] of the file. One that answers puts the earlier count back: the open itself is still to come. */
    fun <T> aroundProbe(probe: () -> T): T = marked(probe) { earlier -> earlier }

    /**
     * A process that ends inside [work] leaves the count one higher. Within another marked call this only runs
     * [work]: the outermost call owns the count, so a start counts once, and until that call has answered.
     */
    private fun <T> marked(work: () -> T, answered: (earlier: Int) -> Int): T {
        if (!running.compareAndSet(false, true)) return work()
        try {
            val earlier = deaths()
            prefs.edit().putInt(KEY, earlier + 1).commit()
            try {
                return work()
            } finally {
                prefs.edit().putInt(KEY, answered(earlier)).commit()
            }
        } finally {
            running.set(false)
        }
    }

    companion object {
        /** One for the process: every caller makes a mark of its own. */
        private val running = AtomicBoolean(false)

        const val PREFS = "dgb_boot_guard"
        internal const val KEY = "database_open_deaths"

        /** An open takes a fraction of a second: one kill can fall inside it by chance, not three starts running. */
        const val DEATHS_THAT_POINT_HERE = 3
    }
}
