package app.aroundtheblock.wallet.core.digiscope

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.core.wallets.prefsFileOnDisk

/**
 * Persistence for the Hub session JWT.
 *
 * The token used to sit as plaintext in the `dgb_digiscope` SharedPreferences. It is a bearer
 * credential for the user's Hub identity and, unlike the seed / PIN / DB-key blobs, was not
 * Keystore-wrapped — the one secret in the app that a backup or a root shell could lift and
 * replay. It now lives in the hardware-keyed `dgb_hub_session` EncryptedSharedPreferences,
 * built the way `PinManager` built `dgb_pin_store` before PIN-STORE moved the PIN to a sealed file.
 *
 * An existing plaintext token is migrated exactly once on first [load]: copied into the
 * encrypted store and removed from the plaintext one, so an upgrade does not log the user out
 * of the Hub and does not leave the old copy behind.
 *
 * Nothing here may throw. [load] runs from `DigiScopeClient`'s init, which Hilt executes while
 * injecting `MainActivity`; EncryptedSharedPreferences throws when its Tink keyset or a stored
 * value fails AEAD (a known failure class after OS upgrades and Keystore hiccups), and a throw
 * at that point is a crash before `onCreate` that no wiper clears — a permanent crash loop for
 * a wallet holder over the least valuable secret in the app. A broken store reads as
 * logged-out and is deleted so the next launch starts clean.
 *
 * Opening the encrypted store writes its file (the keyset), so it is opened only when it can hold
 * something or is about to: a store that was never written is not created by a [load], a [stored],
 * a [clear] or a [clearConfirmed], only by a [save] or by the one-time move of a plaintext token.
 * A wipe asks [stored] for the revoke, [clearConfirmed] for the erase and [clear] at logout, and a
 * wipe creates no file (WIPE-WRITES-NOTHING). It does not ask [load] while there is a plaintext
 * token to move: the revoke does not build the Hub client (`StoredHubSessionRevoke`), and the
 * logout that may build it runs after the token is erased.
 */
class HubTokenStore internal constructor(
    private val legacy: SharedPreferences,
    secureProvider: () -> SharedPreferences,
    private val resetSecure: () -> Unit = {},
    /** Whether the encrypted store's file is on the device. What cannot be looked for counts as there. */
    private val secureOnDisk: () -> Boolean = { true },
    /** The same for the plain store ([eraseLanded] asks it). */
    private val legacyOnDisk: () -> Boolean = { true },
) {
    /** One wallet's Hub session: its own plain and encrypted stores, never another wallet's. */
    constructor(context: Context, scope: WalletScope) : this(
        context,
        scope,
        { name -> encryptedPrefs(context.applicationContext, name) },
    )

    internal constructor(
        context: Context,
        scope: WalletScope,
        secureFactory: (String) -> SharedPreferences,
    ) : this(
        context.applicationContext.getSharedPreferences(
            WalletStores.prefsName(LEGACY_PREFS_NAME, scope), Context.MODE_PRIVATE,
        ),
        { secureFactory(WalletStores.prefsName(SECURE_PREFS_NAME, scope)) },
        { context.applicationContext.deleteSharedPreferences(WalletStores.prefsName(SECURE_PREFS_NAME, scope)) },
        { prefsFileOnDisk(context.applicationContext, WalletStores.prefsName(SECURE_PREFS_NAME, scope)) },
        { prefsFileOnDisk(context.applicationContext, WalletStores.prefsName(LEGACY_PREFS_NAME, scope)) },
    )

    constructor(context: Context) : this(context, ActiveWallet.scope(context))

    private val secureOpened = lazy(secureProvider)
    private val secure: SharedPreferences by secureOpened

    /**
     * The encrypted store holds nothing and need not be asked: this object has not opened it and its
     * file is not on the device. Asking it would open it, and opening it writes its file.
     */
    private fun secureNeverWritten(): Boolean =
        !secureOpened.isInitialized() && !runCatching(secureOnDisk).getOrDefault(true)

    fun load(): String? = guarded("load") {
        val plaintext = legacy.getString(KEY_JWT, null)
        if (plaintext == null && secureNeverWritten()) return@guarded null
        if (plaintext != null) {
            // An encrypted copy already present is the newer session and is never overwritten
            // by the leftover. The plaintext copy is dropped only once the encrypted store
            // actually holds a token — a failed first write must not lose the session from both.
            val migrated = secure.contains(KEY_JWT) || secure.edit().putString(KEY_JWT, plaintext).commit()
            if (migrated) legacy.edit().remove(KEY_JWT).commit()
        }
        secure.getString(KEY_JWT, null)
    }

    /**
     * The token this wallet's stores hold, read where it is: nothing is moved, written or reset.
     * For the wipe's revoke, which only needs the token and must not make a file on its way
     * ([load] moves a plaintext token into the encrypted store, which creates that store's file).
     * The encrypted copy is the newer session, as in [load]. Never throws.
     */
    fun stored(): String? {
        val sealed = try {
            if (secureNeverWritten()) null else secure.getString(KEY_JWT, null)
        } catch (e: Exception) {
            Log.w(TAG, "stored: encrypted Hub session store unusable (${e.javaClass.simpleName})")
            null
        }
        return sealed ?: runCatching { legacy.getString(KEY_JWT, null) }.getOrNull()
    }

    fun save(token: String) {
        guarded("save") { secure.edit().putString(KEY_JWT, token).commit() }
    }

    /**
     * A store whose view holds neither the token nor a leftover erase mark is not written: a commit to
     * a store whose file is gone (a wipe deleted it) writes an empty file back under that wallet's name.
     *
     * True when the removal landed and reads back gone IN THE VIEW. It is no proof about the file: a
     * removal another instance was refused leaves the token in the file and out of the view, and this
     * then answers true. [eraseLanded] is the one that does not trust the view.
     */
    fun clear(): Boolean {
        // An encrypted store that cannot be used is discarded whole (its file removed), which counts
        // as landed here as it does in [clearConfirmed].
        val secureLanded = guarded("clear") {
            if (!secureNeverWritten() && holdsOurs(secure)) {
                // Opened by this object while its file has since gone from the device: the removal's
                // commit writes the file back, with a keyset and no token. That file is this clear's,
                // so it goes again.
                val fileWasThere = runCatching(secureOnDisk).getOrDefault(true)
                val landed = removeOurs(secure)
                if (!fileWasThere) resetSecure()
                landed
            } else {
                true
            }
        } ?: true
        val legacyLanded = runCatching { !holdsOurs(legacy) || removeOurs(legacy) }.getOrDefault(false)
        return secureLanded && legacyLanded
    }

    /** Whether [store] holds anything this class put there: the token, or the mark a failed [eraseLanded] left. */
    private fun holdsOurs(store: SharedPreferences): Boolean = store.contains(KEY_JWT) || store.contains(KEY_ERASE_MARK)

    /**
     * Remove the token from [store], and in the same edit the mark of a failed [eraseLanded] when
     * one is there: otherwise a store that held both would keep a file with one meaningless value
     * after a wipe that reports clean. Nothing is put in. True when the commit landed and neither
     * reads back.
     */
    private fun removeOurs(store: SharedPreferences): Boolean {
        val edit = store.edit().remove(KEY_JWT)
        if (store.contains(KEY_ERASE_MARK)) edit.remove(KEY_ERASE_MARK)
        return edit.commit() && !holdsOurs(store)
    }

    /**
     * [clear] for a caller that has to know: true only when the token is gone for certain. Both
     * stores are always attempted.
     *
     * An encrypted store that cannot be used is discarded as everywhere else in this class — the
     * whole `dgb_hub_session` file is removed — so that case is the token at its most thoroughly
     * gone and it counts as cleared. Reporting it as "not confirmed" would be a whole class of
     * device, the one this class exists to keep working, on which a wipe could never say it
     * finished. "Not confirmed" is kept for what it describes: a store that answered and whose
     * removal did not land.
     */
    fun clearConfirmed(): Boolean {
        // As [clear]: a store without the token is not written, and one never written is not opened.
        val secureCleared = guarded("clear") {
            secureNeverWritten() || !holdsOurs(secure) || removeOurs(secure)
        } ?: runCatching { !secure.contains(KEY_JWT) }.getOrDefault(true)
        val legacyCleared = runCatching {
            !holdsOurs(legacy) || removeOurs(legacy)
        }.getOrDefault(false)
        return secureCleared && legacyCleared
    }

    /**
     * The erase a change of the wallet's signing identity rests on (COINOMI-DIGIID-APP U2): true only
     * when a write that removes the token LANDED in each store that can hold it, and it reads back gone.
     *
     * It never takes the in-memory view's word that there is no token. A removal whose commit did not
     * land stays in that view while the file keeps the token, and the paths that can leave one there
     * record nothing: [clear] at an ordinary logout or a 401, [clearConfirmed] of another instance of
     * this class (the wipe builds its own), or anything written later. So whenever a store's file is
     * on the device, the removal is ISSUED and read back, whatever the view shows ([eraseKey]).
     *
     * A store whose file is not on the device and whose view holds no token is not written: there is
     * nothing durable to remove, and a write would make the file (the "never written, not opened"
     * rule of this class). A failed erase also stays owed ([eraseOwed]) until one lands, as a second
     * line only: an owed store is written even when its file cannot be seen.
     *
     * Not [clearConfirmed], which the wipe keeps as it is: a token put back into the view there would
     * be moved into the encrypted store by the next [load], which makes a file (WIPE-WRITES-NOTHING).
     */
    fun eraseLanded(): Boolean {
        val secureGone = guarded("erase") {
            val nothingDurable = !secureOwed && (secureNeverWritten() ||
                (!runCatching(secureOnDisk).getOrDefault(true) && !secure.contains(KEY_JWT)))
            nothingDurable || eraseKey(secure)
        } ?: runCatching { !secure.contains(KEY_JWT) }.getOrDefault(true)
        secureOwed = !secureGone
        val legacyGone = runCatching {
            val nothingDurable = !legacyOwed && !runCatching(legacyOnDisk).getOrDefault(true) && !legacy.contains(KEY_JWT)
            nothingDurable || eraseKey(legacy)
        }.getOrDefault(false)
        legacyOwed = !legacyGone
        return secureGone && legacyGone
    }

    /** Whether an [eraseLanded] failed and none has landed since. This process only. */
    val eraseOwed: Boolean get() = secureOwed || legacyOwed

    @Volatile private var secureOwed = false
    @Volatile private var legacyOwed = false

    /**
     * Remove the token from [store] by writes that cannot be no-ops; true only when both landed and
     * the token reads back gone.
     *
     * Why two writes. A `remove(key).commit()` for a key the in-memory map no longer holds changes
     * nothing in that map, and whether the platform then writes the file at all is its own business
     * (it depends on the store's record of earlier failed writes, which a second store object or a
     * different implementation need not share). So the first write puts a value the map does not
     * hold, a mark that is new each time: a real change, which the platform must write, and it writes
     * the WHOLE map, so a file that kept a token the map had lost no longer has it. The second write
     * removes the token and the mark together: also a real change, since the mark is there. Each must
     * land. Nothing is left behind by an erase that lands.
     *
     * When a write does not land, the token is put back into this process's view if the view held one
     * (as `WalletIdentityStore.write` puts a refused write back), and the mark is taken out of the
     * view again, best effort. A mark that outlives a failed attempt is a meaningless value under
     * [KEY_ERASE_MARK], overwritten and removed by the next erase.
     */
    private fun eraseKey(store: SharedPreferences): Boolean {
        val held = store.getString(KEY_JWT, null)
        val marked = try {
            store.edit().putString(KEY_ERASE_MARK, java.util.UUID.randomUUID().toString()).commit()
        } catch (e: Exception) { false }
        if (!marked) {
            runCatching { store.edit().remove(KEY_ERASE_MARK).commit() }
            return false
        }
        val removed = try {
            store.edit().remove(KEY_JWT).remove(KEY_ERASE_MARK).commit()
        } catch (e: Exception) { false }
        if (removed) return !store.contains(KEY_JWT) && !store.contains(KEY_ERASE_MARK)
        if (held != null) runCatching { store.edit().putString(KEY_JWT, held).commit() }
        return false
    }

    /**
     * Runs [block] against the encrypted store; a failure to open it or to read/write a value
     * is logged by exception class only and the store is discarded. The Hub session is
     * re-established by logging in again; wallet access must never depend on it.
     */
    private fun <T> guarded(op: String, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        Log.w(TAG, "$op: encrypted Hub session store unusable (${e.javaClass.simpleName}); discarding it")
        runCatching { resetSecure() }
        null
    }

    companion object {
        private const val TAG = "HubTokenStore"

        /** Pre-migration plaintext store; kept only so the one-time migration can find it. */
        const val LEGACY_PREFS_NAME = "dgb_digiscope"
        const val SECURE_PREFS_NAME = "dgb_hub_session"
        const val KEY_JWT = "dgb_jwt"

        /** The value [eraseLanded] writes and removes so its writes are real changes. Never read for anything. */
        const val KEY_ERASE_MARK = "dgb_jwt_erase_mark"

        private fun encryptedPrefs(context: Context, fileName: String): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                fileName,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
    }
}
