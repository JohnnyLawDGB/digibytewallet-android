package app.aroundtheblock.wallet.core.settings

import android.content.Context
import app.aroundtheblock.wallet.core.WipeGuard

/**
 * The name of a history export's file (Settings, "Export history") from the moment something is written to it until it
 * is whole or gone. A name found at a start is that of a file the last process left incomplete, and the user is told.
 * The document's address is not kept: nothing may delete a file by a mark, which can be older than what is in the file.
 *
 * One file for the device, in no wallet's scope: a wallet switch is one of the ways a process ends in the middle, and
 * the next wallet is the one that must say it. It names no wallet. The full wipe erases it (`eraseLeftoverState`).
 */
object UnfinishedExport {
    const val PREFS = "dgb_unfinished_export"
    const val KEY_NAME = "file_name"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The name, "" for a file that has none to show, or null when no file is unfinished. */
    fun name(ctx: Context): String? = runCatching { prefs(ctx).getString(KEY_NAME, null) }.getOrNull()

    /** commit(): true when it is on the disk. Never once a wipe has begun, which would find it written back. */
    fun set(ctx: Context, name: String): Boolean =
        !WipeGuard.wiping && runCatching { prefs(ctx).edit().putString(KEY_NAME, name).commit() }.getOrDefault(false)

    fun clear(ctx: Context): Boolean = runCatching {
        val p = prefs(ctx)
        // No commit to a store that holds nothing: it would write a file.
        !p.contains(KEY_NAME) || p.edit().remove(KEY_NAME).commit()
    }.getOrDefault(false)
}
