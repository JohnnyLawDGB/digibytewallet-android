package app.aroundtheblock.wallet.core.digiid

import app.aroundtheblock.wallet.core.wallets.WatchedAccount

/**
 * The BIP32 master-key constant a wallet's per-site Digi-ID identities derive from
 * (COINOMI-DIGIID-APP; `docs/superpowers/specs/2026-11-17-coinomi-digiid-design.md`).
 *
 * [storedName] is what the seed record holds. The core's `BR_DIGIID_ROOT_*` numbers exist at the
 * bridge call only, never on disk.
 */
enum class SiteKeyRoot(val storedName: String) {
    /** `"DigiByte seed"`: the bread-wallet tree every HoldFast wallet has signed per-site sites with. */
    DIGIBYTE("digibyte"),

    /** `"Bitcoin seed"`: the standard BIP32 constant, as Coinomi signs. */
    STANDARD("standard");

    companion object {
        fun ofStoredName(name: String): SiteKeyRoot? = entries.firstOrNull { it.storedName == name }
    }
}

/** What DigiScope is signed with. [storedName] is what the seed record holds. */
enum class DigiScopeIdentityKind(val storedName: String) {
    /** The shared `m/0'/0/0` identity, as every wallet has signed DigiScope until now. */
    SHARED("shared"),

    /** The per-site key of DigiScope's one login callback, under the wallet's [SiteKeyRoot]. */
    SITE("site");

    companion object {
        fun ofStoredName(name: String): DigiScopeIdentityKind? = entries.firstOrNull { it.storedName == name }
    }
}

/**
 * The two properties that decide which key signs a Digi-ID login, and nothing else: what [DigiIdSigner]
 * reads on every call (`WalletIdentityStore.readSignIn`). The watched account trees and the saved previous
 * root are not part of it, so a value of theirs this build cannot read does not stop the wallet signing in.
 */
data class DigiIdSignIn(val siteKeyRoot: SiteKeyRoot, val digiScopeIdentity: DigiScopeIdentityKind) {
    /** Coinomi-compatible sign-in, as [WalletIdentityProperties.coinomiSignIn] defines it. */
    val coinomiSignIn: Boolean
        get() = siteKeyRoot == SiteKeyRoot.STANDARD && digiScopeIdentity == DigiScopeIdentityKind.SITE
}

/** The restore question's four answers ("Where is this phrase from?"). Never stored. */
enum class PhraseSource { HOLDFAST, COINOMI, OTHER_WALLET, NOT_SURE }

/**
 * One wallet's Digi-ID properties and the account trees it watches, as its seed record holds them.
 *
 * "Coinomi-compatible sign-in" is the pair [SiteKeyRoot.STANDARD] + [DigiScopeIdentityKind.SITE]
 * ([coinomiSignIn]). [previousSiteKeyRoot] is set only while that is on: the root to go back to when
 * it is turned off.
 *
 * [watchedAccounts] is NATIVE-FOREIGN-FAMILIES' `watched_accounts` ([app.aroundtheblock.wallet.core.wallets.WatchedAccounts]),
 * carried here so a restore's one answer names the whole row. It only grows: nothing here removes
 * an account, and the sign-in toggle never touches it.
 */
data class WalletIdentityProperties(
    val siteKeyRoot: SiteKeyRoot,
    val digiScopeIdentity: DigiScopeIdentityKind,
    val watchedAccounts: Set<WatchedAccount>,
    val previousSiteKeyRoot: SiteKeyRoot? = null,
) {
    /** Coinomi-compatible sign-in, as the UI names it: exactly `STANDARD` + `SITE`. */
    val coinomiSignIn: Boolean
        get() = siteKeyRoot == SiteKeyRoot.STANDARD && digiScopeIdentity == DigiScopeIdentityKind.SITE

    /** The two properties a signature depends on. */
    val signIn: DigiIdSignIn
        get() = DigiIdSignIn(siteKeyRoot, digiScopeIdentity)

    /**
     * Turn Coinomi-compatible sign-in [on] or off (the plan's toggle table). On saves the root it
     * replaces; off goes back to the saved root, or keeps the root when none is saved, and DigiScope
     * goes back to the shared identity. [watchedAccounts] is never changed. Turning on what is on
     * changes nothing; turning off what is off only drops a stray saved root.
     */
    fun withCoinomiSignIn(on: Boolean): WalletIdentityProperties = when {
        on && coinomiSignIn -> this
        on -> copy(
            siteKeyRoot = SiteKeyRoot.STANDARD,
            digiScopeIdentity = DigiScopeIdentityKind.SITE,
            previousSiteKeyRoot = siteKeyRoot,
        )
        coinomiSignIn -> copy(
            siteKeyRoot = previousSiteKeyRoot ?: siteKeyRoot,
            digiScopeIdentity = DigiScopeIdentityKind.SHARED,
            previousSiteKeyRoot = null,
        )
        else -> copy(previousSiteKeyRoot = null)
    }

    /**
     * The Settings row "Site sign-in keys" (the plan's question 5): the site-key root alone, so a
     * wrong restore answer has a way back to the app's own keys. Only while DigiScope is signed with
     * the shared identity, which is every wallet whose Coinomi-compatible sign-in is off: the root
     * moves, DigiScope's identity does not, and no previous root is kept (there is none to go back
     * to; a stray one is dropped).
     *
     * Null, a refusal, while DigiScope is signed per-site. With the switch on the root is `STANDARD`
     * by definition, and the design names no pair of `DIGIBYTE` + `SITE`: nothing here makes one.
     */
    fun withSiteKeyRoot(root: SiteKeyRoot): WalletIdentityProperties? =
        if (digiScopeIdentity != DigiScopeIdentityKind.SHARED) null
        else copy(siteKeyRoot = root, previousSiteKeyRoot = null)

    companion object {
        /**
         * What a record with none of the keys reads as: every wallet from before this work (4.1.4,
         * 4.1.5), so an old record never changes identity.
         */
        val UPGRADE_ROW = WalletIdentityProperties(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED, emptySet())

        /** A wallet created on this device. */
        fun forCreated(): WalletIdentityProperties = UPGRADE_ROW

        /** A restore, by the answer to "Where is this phrase from?" (the design's table, amended 2026-12-01). */
        fun forRestored(source: PhraseSource): WalletIdentityProperties = when (source) {
            PhraseSource.HOLDFAST, PhraseSource.NOT_SURE -> UPGRADE_ROW
            PhraseSource.COINOMI ->
                WalletIdentityProperties(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, WatchedAccount.entries.toSet())
            PhraseSource.OTHER_WALLET ->
                WalletIdentityProperties(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED, WatchedAccount.entries.toSet())
        }

        /**
         * A restore that was not asked where the phrase is from (every build before task U1): it signs
         * as the app always has, and watches what the restore's account-tree choice named. Since U1 the
         * app asks and calls [forRestored]; nothing shipped calls this, and the tests that need the
         * upgrade row with account trees still do.
         */
        fun forRestoredUnasked(watchedAccounts: Set<WatchedAccount>): WalletIdentityProperties =
            UPGRADE_ROW.copy(watchedAccounts = watchedAccounts)
    }
}
