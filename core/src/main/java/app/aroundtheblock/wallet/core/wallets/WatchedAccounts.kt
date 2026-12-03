package app.aroundtheblock.wallet.core.wallets

import android.content.SharedPreferences

/**
 * An account tree a restored wallet counts as its own beside the three every wallet has
 * (NATIVE-FOREIGN-FAMILIES; `docs/superpowers/specs/2026-12-01-native-foreign-families-design.md`).
 *
 * [storedName] is what the seed record holds; [bit] is the core's `BR_WALLET_ACCOUNT_*` value and
 * exists at the bridge call only. The names say "coinomi" because that is where the work began:
 * the same two paths are what Ledger, Trezor and Securus use.
 */
enum class WatchedAccount(val storedName: String, val bit: Int) {
    /** `m/44'/20'/0'`, P2PKH (`D…`): `BR_WALLET_ACCOUNT_COINOMI_44`. */
    COINOMI_BIP44("coinomi_bip44", 0x1),

    /** `m/49'/20'/0'`, P2SH-P2WPKH (`S…`): `BR_WALLET_ACCOUNT_COINOMI_49`. */
    COINOMI_BIP49("coinomi_bip49", 0x2);

    companion object {
        fun ofStoredName(name: String): WatchedAccount? = entries.firstOrNull { it.storedName == name }

        /** The bridge's `accounts` argument for [accounts]: 0 for none. */
        fun bits(accounts: Set<WatchedAccount>): Int = accounts.fold(0) { acc, a -> acc or a.bit }

        fun storedNames(accounts: Set<WatchedAccount>): Set<String> = accounts.mapTo(LinkedHashSet()) { it.storedName }

        /** The accounts [names] spell; a name this build does not know is left out. */
        fun known(names: Set<String>): Set<WatchedAccount> = names.mapNotNullTo(LinkedHashSet()) { ofStoredName(it) }
    }
}

/**
 * The `watched_accounts` setting of one wallet: a string set in the wallet's own seed-record prefs
 * file (`dgb_wallet_seed`, `dgb_wallet_seed_<id>`), so every shipped build's wipe and wallet removal
 * already erase it. Absent means none.
 *
 * Add-only: nothing here removes an account, and there is no "off". Every function takes the prefs
 * it acts on; none reads the process's active wallet.
 */
object WatchedAccounts {
    const val KEY = "watched_accounts"

    /** Written with [KEY] when an account is turned on after the restore, so a lost floor is never taken for the wallet's birth. */
    const val ADDED_LATER_KEY = "watched_accounts_added_later"

    /** The seed record's origin field and the value a restore writes (the one copy; `WalletManager` reads these). */
    const val ORIGIN_KEY = "wallet_origin"
    const val ORIGIN_RESTORED = "restored"

    sealed class Read {
        /** What the record says; empty when the key is absent. */
        data class Known(val accounts: Set<WatchedAccount>) : Read()

        /**
         * The key is there and cannot be read as a set of names this build knows. NEVER treated as
         * empty by a writer: the wallet opens with its three trees and says the setting could not be
         * read, and nothing overwrites the value.
         */
        data object Unreadable : Read()
    }

    fun read(prefs: SharedPreferences): Read {
        // Read as the raw value: getStringSet answers its default for a value of another type on some
        // implementations and throws on others, and "another type" must read as Unreadable on both.
        val raw = try {
            if (!prefs.contains(KEY)) return Read.Known(emptySet())
            prefs.all[KEY]
        } catch (e: Exception) {
            return Read.Unreadable
        }
        val names = (raw as? Set<*>) ?: return Read.Unreadable
        val accounts = LinkedHashSet<WatchedAccount>()
        for (name in names) {
            accounts += (name as? String)?.let { WatchedAccount.ofStoredName(it) } ?: return Read.Unreadable
        }
        return Read.Known(accounts)
    }

    /** The bridge's `accounts` argument for what [read] answered: 0 for none and for [Read.Unreadable]. */
    fun bits(read: Read): Int = when (read) {
        is Read.Known -> WatchedAccount.bits(read.accounts)
        Read.Unreadable -> 0
    }

    /**
     * Add [accounts] to the record in [prefs]: one checked `commit()`, read back. True when the record
     * then holds them (also when it already did, with nothing written). False, and this process put
     * back to what the store held, when the write did not land.
     *
     * Internal: `WalletManager.addWatchedAccounts` is the way in, because the scan floor must be stored first.
     *
     * Refused, with nothing written:
     *  - for a record that does not say it was made by a restore (a created wallet can never have the
     *    setting, and a record from before the origin field does not say);
     *  - for a value that is there and cannot be read ([Read.Unreadable]): it is not overwritten.
     */
    internal fun add(prefs: SharedPreferences, accounts: Set<WatchedAccount>): Boolean {
        if (accounts.isEmpty()) return true
        if (prefs.getString(ORIGIN_KEY, null) != ORIGIN_RESTORED) return false
        val current = (read(prefs) as? Read.Known)?.accounts ?: return false
        val merged = current + accounts
        if (merged == current) return true
        val had = prefs.contains(KEY)
        val hadMarker = prefs.contains(ADDED_LATER_KEY)
        val landed = prefs.edit().putStringSet(KEY, WatchedAccount.storedNames(merged)).putBoolean(ADDED_LATER_KEY, true).commit()
        if (landed && read(prefs) == Read.Known(merged)) return true
        // The file never took the write; this process must not go on reading it as taken.
        val back = prefs.edit()
        if (had) back.putStringSet(KEY, WatchedAccount.storedNames(current)) else back.remove(KEY)
        if (!hadMarker) back.remove(ADDED_LATER_KEY)
        back.commit()
        return false
    }
}
