package app.aroundtheblock.wallet

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import java.io.File

/**
 * Keeps one wallet's DigiStamp/WebView session from greeting another. The switch's own clear of the
 * cookie jar is asynchronous and the process ends right after it, so isolation does not rest on it:
 * the owner wallet id of the web data is stored (shared, not per wallet, commit()ed) and every launch,
 * before any WebView or CookieManager exists, deletes the web data synchronously when the owner is
 * not the wallet this process runs. If the delete cannot be verified the owner is left as it was and
 * [verified] stays false, so the web entry refuses to start (fail closed).
 */
internal class WebSessionIsolation(
    private val readOwner: () -> String?,
    private val writeOwner: (String) -> Boolean,
    private val webDataDirs: () -> List<File>,
    private val activeId: String,
    /** True when no wallet other than legacy exists in any form (entries or records on disk). */
    private val onlyLegacyExists: () -> Boolean = { false },
) {
    /** True when the web data is known to belong to [activeId]. */
    fun run(): Boolean {
        val owner = readOwner()
        if (owner == activeId) return true
        // Upgrade: before multi-wallet only legacy could have made this session, so adopt it as
        // owner without a logout. Any other wallet present keeps the fail-closed clear below.
        if (owner == null && activeId == LEGACY && onlyLegacyExists()) return writeOwner(activeId)
        val dirs = webDataDirs()
        val gone = dirs.all { !it.exists() || (it.deleteRecursively() && !it.exists()) }
        if (!gone) {
            runCatching { Log.w(TAG, "web data of another wallet could not be removed; web entry refused") }
            return false
        }
        return writeOwner(activeId)
    }

    companion object {
        private const val TAG = "WebSessionIsolation"
        private const val LEGACY = app.aroundtheblock.wallet.core.wallets.WalletIds.LEGACY
        const val PREFS = "dgb_web_session_owner"
        const val KEY_OWNER = "owner_wallet_id"
        /**
         * The owner a full wipe leaves ([markWiped]). No wallet id is ever this, so the next launch
         * always clears the web data, even for a new seed made as `legacy` again. Not a removal: an
         * absent owner with only legacy is adopted without clearing (the upgrade rule above).
         */
        const val OWNER_WIPED = "wiped"

        /**
         * The owner a Tor change leaves while its reset of the Market runs (MARKET-WEBVIEW-TOR,
         * `MarketTorChange`). Like [OWNER_WIPED] it is no wallet id, so a process that dies before
         * the reset is confirmed leaves the web data to the next launch's delete. A confirmed reset
         * puts the active wallet back, if this launch had verified the web data ([restoreAfterTorChange]).
         */
        const val OWNER_TOR_CHANGED = "tor-changed"

        /** One lock for every owner write that can run after launch: a wipe's mark and the Tor
         *  reset's write-back must not interleave, or the write-back could replace `wiped`. */
        private val ownerLock = Any()

        /** The full wipe's part: the web data now belongs to no wallet. True only when the write landed. */
        fun markWiped(context: Context): Boolean = synchronized(ownerLock) {
            val app = context.applicationContext ?: context
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_OWNER, OWNER_WIPED).commit()
        }

        /**
         * The Tor reset's first write: the web data belongs to no wallet until the reset is confirmed.
         * Never over a wipe's mark: `wiped` already makes the next launch clear, and it must survive
         * until that launch (the write-back below only replaces `tor-changed`, so a `tor-changed`
         * written over `wiped` could later be turned into a wallet id). True when the owner reads a
         * mark that makes the next launch clear.
         */
        internal fun markTorChanged(readOwner: () -> String?, writeOwner: (String) -> Boolean): Boolean =
            synchronized(ownerLock) {
                if (readOwner() == OWNER_WIPED) true else writeOwner(OWNER_TOR_CHANGED)
            }

        fun markTorChanged(context: Context): Boolean {
            val app = context.applicationContext ?: context
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return markTorChanged(
                readOwner = { prefs.getString(KEY_OWNER, null) },
                writeOwner = { prefs.edit().putString(KEY_OWNER, it).commit() },
            )
        }

        /**
         * A confirmed Tor reset gives the web data back to [activeId], but only over its own mark:
         * any other owner (a wipe's `wiped` above all) was written after it and stands. [verified]: this
         * launch knew the web data to be [activeId]'s. When it did not, the mark stays, so the next launch
         * deletes the data itself: the reset is no proof for files the launch could not remove. False only
         * when the owner had to be written and the write did not land.
         */
        internal fun restoreAfterTorChange(
            readOwner: () -> String?,
            writeOwner: (String) -> Boolean,
            activeId: String,
            verified: Boolean,
        ): Boolean =
            synchronized(ownerLock) {
                if (!verified || readOwner() != OWNER_TOR_CHANGED) true else writeOwner(activeId)
            }

        fun restoreAfterTorChange(context: Context): Boolean {
            val app = context.applicationContext ?: context
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return restoreAfterTorChange(
                readOwner = { prefs.getString(KEY_OWNER, null) },
                writeOwner = { prefs.edit().putString(KEY_OWNER, it).commit() },
                activeId = ActiveWallet.scope(app).walletId,
                verified = verified,
            )
        }

        @Volatile
        var verified: Boolean = false
            internal set

        /**
         * THE list of where the platform keeps an app's WebView data: every profile directory,
         * including per-process suffixed ones, its caches and the HTTP auth database. The launch
         * isolation and the wipe's fallback file removal (IdentitySessionEraser) both use it. Named,
         * not asked for through getDir(), which would create the directory it is about to remove.
         */
        fun webDataDirs(dataDir: File, cacheDir: File): List<File> =
            (dataDir.listFiles { f -> f.name.startsWith("app_webview") }?.toList() ?: emptyList()) +
                listOf(
                    File(cacheDir, "WebView"),
                    File(cacheDir, "org.chromium.android_webview"),
                    File(dataDir, "databases/http_auth.db"),
                )

        fun isolateAtLaunch(context: Context) {
            val app = context.applicationContext ?: context
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            verified = WebSessionIsolation(
                readOwner = { prefs.getString(KEY_OWNER, null) },
                writeOwner = { prefs.edit().putString(KEY_OWNER, it).commit() },
                webDataDirs = { webDataDirs(app.dataDir, app.cacheDir) },
                activeId = ActiveWallet.scope(app).walletId,
                onlyLegacyExists = { !ActiveWallet.registry(app).hasNonLegacyWallet() },
            ).run()
        }
    }
}
