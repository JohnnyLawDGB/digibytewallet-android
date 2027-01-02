package app.aroundtheblock.wallet.core.db

import android.content.Context

/**
 * How many starts in a row ended while the wallet database was being opened: the one sign, on every Android version,
 * that a death with no exception behind it was the database's own (BOOTGUARD-NO-EXIT-REASON). The count is on disk
 * before the open begins and is zero again as soon as the open answers, whatever it answers. The crash-loop breaker
 * (`BootGuard`, app), whose store this is, acts on it at [DEATHS_THAT_POINT_HERE].
 */
class DatabaseOpenMark(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun deaths(): Int = prefs.getInt(KEY, 0)

    fun clear() {
        if (deaths() != 0) prefs.edit().putInt(KEY, 0).commit()
    }

    /** Runs [open]. A process that ends inside it leaves the count one higher. */
    fun <T> around(open: () -> T): T {
        prefs.edit().putInt(KEY, deaths() + 1).commit()
        try {
            return open()
        } finally {
            clear()
        }
    }

    companion object {
        const val PREFS = "dgb_boot_guard"
        internal const val KEY = "database_open_deaths"

        /** An open takes a fraction of a second: one kill can fall inside it by chance, not three starts running. */
        const val DEATHS_THAT_POINT_HERE = 3
    }
}
