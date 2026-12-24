package app.aroundtheblock.wallet.core.digiid

import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore.SignInRead

/**
 * The one place Kotlin asks the native library for a Digi-ID identity (COINOMI-DIGIID-APP task A3). Every
 * Digi-ID signature the app makes goes through here: an approved login (DigiIdManager, which the Market's
 * sign-in on id.digistamp.co is too), Hub quick login and Hub posts (both through DigiScopeIdentity).
 *
 * WHICH KEY SIGNS is not decided here. The natives take the request's host and callback and the wallet's two
 * properties, and the C core makes the choice (BRDigiIdChooseIdentity, the one copy of the DigiScope list) and
 * signs in the same call. A request's host and callback are always taken from the same parsed [DigiIdRequest]
 * ([signRequest], [addressFor], [kindFor]); the C side refuses a pair whose callback does not name the host.
 *
 * The wallet's properties are read on every call ([signIn]), never kept: the Settings toggle changes them
 * without a restart. A value this build cannot read signs nothing ([Signed.Unreadable], question 7): a
 * default could move a Coinomi wallet's identity without a word. Only the two Digi-ID keys are read
 * ([WalletIdentityStore.readSignIn][app.aroundtheblock.wallet.core.wallets.WalletIdentityStore.readSignIn]):
 * an unreadable `watched_accounts` does not stop the wallet signing in.
 *
 * It never reads the process's active wallet: [signIn] is built from the session's scope by its provider.
 */
class DigiIdSigner(
    private val signIn: () -> SignInRead,
    private val natives: DigiIdNatives = NativeDigiIdNatives,
) {
    /** Which identity signed, as the history's `derivation` column records it. */
    enum class Kind { SHARED, SITE }

    /** What a signing call answers. */
    sealed class Signed {
        data class Answer(val address: String, val signature: String, val kind: Kind) : Signed()

        /** A stored Digi-ID property cannot be read: nothing was signed, and the caller says so. */
        object Unreadable : Signed()

        /** The wallet is locked or not loaded, or the request is not one the core signs. */
        object Refused : Signed()
    }

    /** The login URI of [request], signed with the identity the choice names for this wallet. */
    fun signRequest(request: DigiIdRequest): Signed = sign(request.rawUri, request.domain, request.callbackUrl)

    /** The address [signRequest] would sign [request] with, nothing signed; null when it would not sign. */
    fun addressFor(request: DigiIdRequest): String? = address(request.domain, request.callbackUrl)

    /** What the approval screen shows of the identity a request would be signed with (U3). Nothing is signed. */
    sealed class Shown {
        /**
         * [address] is the one [signRequest] signs with. [coinomiSignIn] is whether Coinomi-compatible
         * sign-in is on for this wallet (exactly STANDARD + SITE, question 6), from the same read of the
         * properties as the address.
         */
        data class Address(val address: String, val coinomiSignIn: Boolean) : Shown()

        /**
         * The core would sign this request and no address can be derived now: the wallet is locked, is
         * not initialised, or the derivation failed (the native answers null for all three).
         */
        object NoAddress : Shown()

        /** A stored Digi-ID property cannot be read: nothing would be signed ([Signed.Unreadable]). */
        object Unreadable : Shown()

        /** Not a request the core signs (its callback does not name its host), locked or not. */
        object NotSigned : Shown()
    }

    /**
     * What to show for [request]: the address it would be signed with and whether Coinomi-compatible
     * sign-in is on, from ONE read of the properties, so the two cannot disagree. It is an address, never
     * a signature. The kind is asked first because it needs no seed: it tells a request the core refuses
     * from a wallet that has no address to give now.
     */
    fun shownFor(request: DigiIdRequest): Shown {
        val known = signIn() as? SignInRead.Known ?: return Shown.Unreadable
        val wire = wireOf(known) ?: return Shown.Unreadable
        kindOf(natives.identityKind(request.domain, request.callbackUrl, wire.first, wire.second)) ?: return Shown.NotSigned
        val address = natives.address(request.domain, request.callbackUrl, wire.first, wire.second)
        if (address.isNullOrEmpty()) return Shown.NoAddress
        return Shown.Address(address, known.signIn.coinomiSignIn)
    }

    /** Which identity [signRequest] would use for [request]; null when it would not sign. Needs no seed. */
    fun kindFor(request: DigiIdRequest): Kind? {
        val wire = wireOf(signIn()) ?: return null
        return kindOf(natives.identityKind(request.domain, request.callbackUrl, wire.first, wire.second))
    }

    /** Whether [domain], a request's parsed host, is one of DigiScope's (the core's list). Needs no seed. */
    fun isDigiScopeHost(domain: String): Boolean = natives.isDigiScopeHost(domain)

    /**
     * [text] signed as this wallet's DigiScope identity, with no request: the Hub's own login challenge and
     * its posts (DigiScopeIdentity). The host is DigiScope's, no callback; the core signs DigiScope with the
     * shared identity or with the per-site identity of DigiScope's one login URL, as the properties say.
     */
    internal fun signForDigiScope(text: String, digiScopeHost: String): Signed =
        if (natives.isDigiScopeHost(digiScopeHost)) sign(text, digiScopeHost, null) else Signed.Refused

    /** The address [signForDigiScope] signs with; null when it would not sign. */
    internal fun digiScopeAddress(digiScopeHost: String): String? =
        if (natives.isDigiScopeHost(digiScopeHost)) address(digiScopeHost, null) else null

    private fun sign(message: String, host: String, callbackUri: String?): Signed {
        val wire = wireOf(signIn()) ?: return Signed.Unreadable
        // One read of the properties for both calls, so the kind recorded is the kind signed with.
        val kind = kindOf(natives.identityKind(host, callbackUri, wire.first, wire.second)) ?: return Signed.Refused
        val answer = natives.sign(message, host, callbackUri, wire.first, wire.second) ?: return Signed.Refused
        val parts = answer.split("|", limit = 2)
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return Signed.Refused
        return Signed.Answer(parts[0], parts[1], kind)
    }

    private fun address(host: String, callbackUri: String?): String? {
        val wire = wireOf(signIn()) ?: return null
        return natives.address(host, callbackUri, wire.first, wire.second)
    }

    private companion object {
        /** (digiScopeIdentity, siteKeyRoot) as the natives take them, or null when a value cannot be read. */
        fun wireOf(read: SignInRead): Pair<Int, Int>? = when (read) {
            is SignInRead.Unreadable -> null
            is SignInRead.Known -> Pair(
                when (read.signIn.digiScopeIdentity) {
                    DigiScopeIdentityKind.SHARED -> DigiIdWire.SCOPE_SHARED
                    DigiScopeIdentityKind.SITE -> DigiIdWire.SCOPE_SITE
                },
                when (read.signIn.siteKeyRoot) {
                    SiteKeyRoot.DIGIBYTE -> DigiIdWire.ROOT_DIGIBYTE
                    SiteKeyRoot.STANDARD -> DigiIdWire.ROOT_STANDARD
                },
            )
        }

        fun kindOf(wire: Int): Kind? = when (wire) {
            DigiIdWire.KIND_SHARED -> Kind.SHARED
            DigiIdWire.KIND_SITE -> Kind.SITE
            else -> null
        }
    }
}

/** The four choice-driven natives, behind an interface only so the Kotlin above can be driven without the library. */
interface DigiIdNatives {
    fun sign(message: String, host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String?
    fun address(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String?
    fun identityKind(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): Int
    fun isDigiScopeHost(host: String): Boolean
}

/** The native library's. The only Kotlin that calls the Digi-ID natives (IdentitySigningSitesGateTest). */
object NativeDigiIdNatives : DigiIdNatives {
    override fun sign(message: String, host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String? =
        NativeBridge.digiIdSign(message, host, callbackUri, digiScopeIdentity, siteKeyRoot)

    override fun address(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String? =
        NativeBridge.digiIdAddress(host, callbackUri, digiScopeIdentity, siteKeyRoot)

    override fun identityKind(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): Int =
        NativeBridge.digiIdIdentityKind(host, callbackUri, digiScopeIdentity, siteKeyRoot)

    override fun isDigiScopeHost(host: String): Boolean = NativeBridge.isDigiScopeHost(host)
}
