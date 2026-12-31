package app.aroundtheblock.wallet

import android.content.Context
import app.aroundtheblock.wallet.ui.export.HistoryExport

/**
 * The one restart path outside the wipe hand-over: the counter is reset durably (the process is
 * about to end and an apply() could be lost), then the shared main-thread relaunch-then-kill
 * routine runs with no hand-over extras.
 */
fun interface AppRestart {
    fun restart(context: Context)

    companion object : AppRestart {
        override fun restart(context: Context) {
            // A history export under way ends first, bounded: its file is deleted, or the next start names it.
            runCatching { HistoryExport.current?.endNow() }
            val app = context.applicationContext ?: context
            BootGuard.markBootHealthy(app, sync = true)
            RelaunchInFreshProcess.startFreshWithoutHandOver(app)
        }
    }
}
