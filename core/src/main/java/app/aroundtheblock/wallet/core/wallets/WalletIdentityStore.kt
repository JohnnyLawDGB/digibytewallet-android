package app.aroundtheblock.wallet.core.wallets

import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.digiid.DigiIdSignIn
import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties

/**
 * One wallet's Digi-ID properties in its own seed-record prefs file (`dgb_wallet_seed`,
 * `dgb_wallet_seed_<id>`; COINOMI-DIGIID-APP task A1). No new store: every shipped build's wipe and
 * wallet removal already erase the file, and the record's writer puts them in its one commit.
 *
 * This store owns three keys ([KEYS]). The fourth property, `watched_accounts`, is
 * [WatchedAccounts]'s: it is read here so a read answers the whole row, and written only there or by
 * the record's writer. A write here never touches a key it does not own.
 *
 * Values are stored as names ([SiteKeyRoot.storedName], [DigiScopeIdentityKind.storedName]), never
 * as the core's numbers. Every function takes the prefs it acts on; none reads the process's active
 * wallet.
 */
object WalletIdentityStore {
    const val KEY_SITE_KEY_ROOT = "digiid_site_key_root"
    const val KEY_DIGISCOPE_IDENTITY = "digiid_digiscope_identity"
    const val KEY_PREVIOUS_SITE_KEY_ROOT = "digiid_previous_site_key_root"

    /** The keys this store owns. */
    val KEYS: List<String> = listOf(KEY_SITE_KEY_ROOT, KEY_DIGISCOPE_IDENTITY, KEY_PREVIOUS_SITE_KEY_ROOT)

    sealed class Read {
        /** What the record says; a key that is absent reads as [WalletIdentityProperties.UPGRADE_ROW]'s value. */
        data class Known(val properties: WalletIdentityProperties) : Read()

        /**
         * [keys] are there and cannot be read by this build. NEVER taken for a default: a default
         * could change which key signs. Nothing signs for the wallet, and no writer overwrites them.
         */
        data class Unreadable(val keys: Set<String>) : Read()
    }

    fun read(prefs: SharedPreferences): Read {
        val all = try {
            prefs.all
        } catch (e: Exception) {
            return Read.Unreadable(KEYS.toSet() + WatchedAccounts.KEY)
        }
        val bad = LinkedHashSet<String>()
        val root = all.nameOf(KEY_SITE_KEY_ROOT, SiteKeyRoot.DIGIBYTE.storedName)?.let { SiteKeyRoot.ofStoredName(it) }
        if (root == null) bad += KEY_SITE_KEY_ROOT
        val scope = all.nameOf(KEY_DIGISCOPE_IDENTITY, DigiScopeIdentityKind.SHARED.storedName)?.let { DigiScopeIdentityKind.ofStoredName(it) }
        if (scope == null) bad += KEY_DIGISCOPE_IDENTITY
        var previous: SiteKeyRoot? = null
        if (all.containsKey(KEY_PREVIOUS_SITE_KEY_ROOT)) {
            previous = (all[KEY_PREVIOUS_SITE_KEY_ROOT] as? String)?.let { SiteKeyRoot.ofStoredName(it) }
            if (previous == null) bad += KEY_PREVIOUS_SITE_KEY_ROOT
        }
        val watched = (WatchedAccounts.read(prefs) as? WatchedAccounts.Read.Known)?.accounts
        if (watched == null) bad += WatchedAccounts.KEY
        if (root == null || scope == null || watched == null || bad.isNotEmpty()) return Read.Unreadable(bad)
        return Read.Known(WalletIdentityProperties(root, scope, watched, previous))
    }

    /** What [readSignIn] answers: the two properties that decide which key signs, or the keys that cannot be read. */
    sealed class SignInRead {
        data class Known(val signIn: DigiIdSignIn) : SignInRead()

        /** Signing is refused for the wallet; the keys named are the ones this build cannot read. */
        data class Unreadable(val keys: Set<String>) : SignInRead()
    }

    /**
     * The two properties a Digi-ID signature depends on, [KEY_SITE_KEY_ROOT] and [KEY_DIGISCOPE_IDENTITY],
     * and nothing else (COINOMI-DIGIID-APP A3, review note (a) on A1). Deliberately not [read]: a
     * `watched_accounts` value or a saved previous root this build cannot read says nothing about which key
     * signs, so it does not stop the wallet signing in. An absent key reads as the upgrade row's value; a
     * value that is there and cannot be read answers [SignInRead.Unreadable], never a default (question 7).
     */
    fun readSignIn(prefs: SharedPreferences): SignInRead {
        val all = try {
            prefs.all
        } catch (e: Exception) {
            return SignInRead.Unreadable(setOf(KEY_SITE_KEY_ROOT, KEY_DIGISCOPE_IDENTITY))
        }
        val root = all.nameOf(KEY_SITE_KEY_ROOT, SiteKeyRoot.DIGIBYTE.storedName)?.let { SiteKeyRoot.ofStoredName(it) }
        val scope = all.nameOf(KEY_DIGISCOPE_IDENTITY, DigiScopeIdentityKind.SHARED.storedName)
            ?.let { DigiScopeIdentityKind.ofStoredName(it) }
        if (root == null || scope == null) {
            return SignInRead.Unreadable(
                setOfNotNull(KEY_SITE_KEY_ROOT.takeIf { root == null }, KEY_DIGISCOPE_IDENTITY.takeIf { scope == null }),
            )
        }
        return SignInRead.Known(DigiIdSignIn(root, scope))
    }

    /** The stored name under [key]; [absent] when there is none; null when the value is not a string. */
    private fun Map<String, *>.nameOf(key: String, absent: String): String? =
        if (!containsKey(key)) absent else this[key] as? String

    /**
     * Stage [properties]' three keys into [edit], removing whatever they held: for a NEW record, in the
     * record's one commit, so nothing of an earlier wallet's survives. `watched_accounts` is left to
     * the caller.
     */
    internal fun stage(edit: SharedPreferences.Editor, properties: WalletIdentityProperties) {
        KEYS.forEach { edit.remove(it) }
        edit.putString(KEY_SITE_KEY_ROOT, properties.siteKeyRoot.storedName)
            .putString(KEY_DIGISCOPE_IDENTITY, properties.digiScopeIdentity.storedName)
        properties.previousSiteKeyRoot?.let { edit.putString(KEY_PREVIOUS_SITE_KEY_ROOT, it.storedName) }
    }

    /** Whether [prefs] reads back [properties]' three keys exactly as [stage] wrote them. */
    internal fun readsBack(prefs: SharedPreferences, properties: WalletIdentityProperties): Boolean = try {
        prefs.getString(KEY_SITE_KEY_ROOT, null) == properties.siteKeyRoot.storedName &&
            prefs.getString(KEY_DIGISCOPE_IDENTITY, null) == properties.digiScopeIdentity.storedName &&
            prefs.getString(KEY_PREVIOUS_SITE_KEY_ROOT, null) == properties.previousSiteKeyRoot?.storedName &&
            (properties.previousSiteKeyRoot != null || !prefs.contains(KEY_PREVIOUS_SITE_KEY_ROOT))
    } catch (e: Exception) {
        false
    }

    /**
     * Change the sign-in properties of the record in [prefs] to [properties]: one checked `commit()`
     * of this store's three keys, read back. Every other key, `watched_accounts` included, is left as
     * it is, and [properties]' watched set is not written. True when the record then holds them.
     *
     * Refused, with nothing written:
     *  - when the record holds no wallet ([holdsRecord] false);
     *  - when any value is there and cannot be read: it is not overwritten.
     *
     * When the write does not land or does not read back, this store's three keys are put back to what
     * they held, in this process and (if that write lands) on disk, and the answer is false.
     */
    internal fun write(prefs: SharedPreferences, properties: WalletIdentityProperties, holdsRecord: Boolean): Boolean {
        if (!holdsRecord) return false
        if (read(prefs) !is Read.Known) return false
        val held = KEYS.associateWith { prefs.getString(it, null) }
        val edit = prefs.edit()
        stage(edit, properties)
        val landed = try { edit.commit() } catch (e: Exception) { false }
        if (landed && readsBack(prefs, properties)) return true
        // The file never took the write; this process must not go on reading it as taken.
        val back = prefs.edit()
        held.forEach { (key, value) -> if (value == null) back.remove(key) else back.putString(key, value) }
        try { back.commit() } catch (e: Exception) { /* the process's view is put back either way */ }
        return false
    }
}
