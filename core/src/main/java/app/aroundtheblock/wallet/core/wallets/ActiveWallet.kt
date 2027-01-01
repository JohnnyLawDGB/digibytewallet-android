package app.aroundtheblock.wallet.core.wallets

import android.content.Context
import androidx.annotation.VisibleForTesting
import app.aroundtheblock.wallet.core.KEY_LAYER_KEY_ID
import app.aroundtheblock.wallet.core.isTestnet
import java.io.File

/** Which wallet this process is using. Resolved once, then fixed until the process ends. */
object ActiveWallet {
    private val lock = Any()
    private var cached: Pair<Context, WalletScope>? = null

    /** Resolved once per application context (by identity), then cached. */
    fun scope(context: Context): WalletScope {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            cached?.let { (ctx, scope) -> if (ctx === app) return scope }
            val testnet = isTestnet(app)
            val scope = WalletScope(registry(app).activeId(testnet), testnet)
            cached = app to scope
            return scope
        }
    }

    fun registry(context: Context): WalletRegistry {
        val app = context.applicationContext ?: context
        return WalletRegistry(
            prefs = app.getSharedPreferences(WalletRegistry.PREFS, Context.MODE_PRIVATE),
            recordExists = { scope ->
                val p = app.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE)
                p.contains("encrypted_seed") || p.contains("encrypted_seed_v2")
            },
            recordsOnDisk = { recordsOnDisk(app) },
        )
    }

    /**
     * Every wallet id on this device, legacy first, each once: the registry's entries in any state,
     * the seed records on disk ([WalletStores.walletIdOfSeedPrefsFile]), the wallets whose seed
     * key alias the Keystore holds ([WalletStores.walletIdOfAlias]), the wallets an earlier wipe
     * still owes a store erase ([WipeOwedStores]) and the wallets a reserved key record on disk
     * names ([WalletStores.walletIdOfKeyRecordPrefsFile]). What the wipe removes, so a wallet the registry
     * lost is still found, and so is one whose entry, record and key a wipe has already removed.
     * A Keystore that cannot list its aliases adds no id here; the wipe deletes and reads back the
     * aliases themselves, so it cannot miss one.
     */
    fun everyWalletId(context: Context, aliases: () -> List<String>): List<String> {
        val app = context.applicationContext ?: context
        val registry = registry(app)
        // Every entry, its record present or not (list() shows only wallets whose record exists).
        val registered = registry.allEntryIds() + registry.incomplete().map { it.id }
        val onDisk = recordsOnDisk(app).map { it.first }
        val keyed = runCatching { aliases() }.getOrDefault(emptyList()).mapNotNull(WalletStores::walletIdOfAlias)
        // A reserved key record names its wallet too (WIPE-RESERVED-NAMES): after a rollback it can
        // be all a wallet left, and the wipe must still find that wallet to erase it.
        val keyRecords = runCatching { File(app.dataDir, "shared_prefs").list() }.getOrNull().orEmpty()
            .mapNotNull(WalletStores::walletIdOfKeyRecordPrefsFile)
        return (listOf(WalletIds.LEGACY) + registered + onDisk + keyed + WipeOwedStores.ids(app) + keyRecords).distinct()
    }

    /**
     * PIN-LAYER: the IDs of the data keys the wallets' stored seeds on this phone are sealed under, of
     * either network and in any registry state; empty when none is layered. Plain fields: no key is asked.
     * THROWS when the records cannot be listed: a caller about to make or drop a data key must not take
     * that for "no other wallets".
     */
    fun layerKeyIds(context: Context): Set<String> {
        val app = context.applicationContext ?: context
        val dir = File(app.dataDir, "shared_prefs")
        val files = dir.list() ?: if (dir.exists()) throw java.io.IOException("the seed records could not be listed") else emptyArray()
        val ids = files.mapNotNull(WalletStores::walletIdOfSeedPrefsFile) + registry(app).allEntryIds()
        val names = ids.map { id -> WalletStores.seedRecordPrefs(WalletScope(id, false)) } +
            WalletStores.seedRecordPrefs(WalletScope.legacy(false))
        return names.distinct().mapNotNullTo(HashSet()) { name ->
            val p = app.getSharedPreferences(name, Context.MODE_PRIVATE)
            p.getString(KEY_LAYER_KEY_ID, null)?.takeIf { p.contains("encrypted_seed") || p.contains("encrypted_seed_v2") }
        }
    }

    private fun recordsOnDisk(app: Context): List<Pair<String, Boolean?>> {
        val files = runCatching { File(app.dataDir, "shared_prefs").listFiles() }.getOrNull() ?: return emptyList()
        return files.mapNotNull { f ->
            val id = WalletStores.walletIdOfSeedPrefsFile(f.name) ?: return@mapNotNull null
            val prefs = app.getSharedPreferences(WalletStores.seedRecordPrefs(WalletScope(id, false)), Context.MODE_PRIVATE)
            id to when (val v = prefs.all[WalletStores.NETWORK_KEY]) {
                is Boolean -> v
                is String -> when (v.lowercase()) {
                    WalletStores.NETWORK_TESTNET -> true
                    WalletStores.NETWORK_MAINNET -> false
                    else -> null
                }
                else -> null
            }
        }.sortedBy { it.first }
    }

    @VisibleForTesting
    fun resetForTest() {
        synchronized(lock) { cached = null }
    }
}
