package app.aroundtheblock.wallet.core.digiid

import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore

/**
 * A stand-in for the four Digi-ID natives, for driving the Kotlin without the library. It models THE CHOICE
 * as the core makes it (BRDigiIdChooseIdentity; digiid_core_kat holds the real bridge to it, NATIVES leg):
 *
 *  - refused: a property but 1 or 2, an empty host, a callback that does not name the host, or a host off
 *    DigiScope's list with no callback;
 *  - on DigiScope's list: SHARED gives the shared identity whatever the root, SITE the per-site identity of
 *    DigiScope's login URL under the root (never the request's own callback);
 *  - off the list: the per-site identity of the request's callback under the root, whatever digiScopeIdentity.
 *
 * Each identity gets a stand-in address of its own, so a test sees which identity signed. Every call is
 * recorded with the arguments it was given.
 */
class FakeDigiIdNatives(var locked: Boolean = false) : DigiIdNatives {

    data class Call(val native: String, val message: String?, val host: String, val callbackUri: String?, val scope: Int, val root: Int)

    val calls = mutableListOf<Call>()
    val signCalls: List<Call> get() = calls.filter { it.native == "sign" }

    override fun isDigiScopeHost(host: String): Boolean = host in DIGISCOPE

    /** The identity THE CHOICE names, as a name ("shared", or "site/<root>/<uri>"), or null when it refuses. */
    fun chosen(host: String, callbackUri: String?, scope: Int, root: Int): String? {
        if (scope !in 1..2 || root !in 1..2 || host.isEmpty()) return null
        if (!callbackUri.isNullOrEmpty() && !namesHost(callbackUri, host)) return null
        if (isDigiScopeHost(host)) return if (scope == DigiIdWire.SCOPE_SHARED) SHARED else "site/$root/$LOGIN_URI"
        if (callbackUri.isNullOrEmpty()) return null
        return "site/$root/$callbackUri"
    }

    override fun sign(message: String, host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String? {
        calls += Call("sign", message, host, callbackUri, digiScopeIdentity, siteKeyRoot)
        if (locked) return null
        return chosen(host, callbackUri, digiScopeIdentity, siteKeyRoot)?.let { "${addressOf(it)}|sig:$message" }
    }

    override fun address(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String? {
        calls += Call("address", null, host, callbackUri, digiScopeIdentity, siteKeyRoot)
        if (locked) return null
        return chosen(host, callbackUri, digiScopeIdentity, siteKeyRoot)?.let(::addressOf)
    }

    override fun identityKind(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): Int {
        calls += Call("kind", null, host, callbackUri, digiScopeIdentity, siteKeyRoot)
        val c = chosen(host, callbackUri, digiScopeIdentity, siteKeyRoot) ?: return DigiIdWire.KIND_REFUSED
        return if (c == SHARED) DigiIdWire.KIND_SHARED else DigiIdWire.KIND_SITE
    }

    companion object {
        const val SHARED = "shared"
        const val LOGIN_URI = "https://api.digiscope.me/api/auth/digiid/callback"
        val DIGISCOPE = setOf("digiscope.me", "api.digiscope.me")

        /** The stand-in address of an identity [chosen] names. */
        fun addressOf(identity: String): String = "D" + identity.hashCode().toUInt().toString(16).padStart(8, '0')

        /** The address the shared identity signs with here. */
        val SHARED_ADDRESS: String = addressOf(SHARED)

        private fun namesHost(callbackUri: String, host: String): Boolean {
            val rest = when {
                callbackUri.startsWith("https://") -> callbackUri.substring(8)
                callbackUri.startsWith("http://") -> callbackUri.substring(7)
                else -> return false
            }
            val authority = rest.substringBefore('/').lowercase()
            return authority == host || (authority.startsWith("$host:") && authority.length > host.length + 1 &&
                authority.substring(host.length + 1).all { it.isDigit() })
        }

        fun signIn(root: SiteKeyRoot, scope: DigiScopeIdentityKind): () -> WalletIdentityStore.SignInRead =
            { WalletIdentityStore.SignInRead.Known(DigiIdSignIn(root, scope)) }

        val UPGRADE_ROW = signIn(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED)
        val COINOMI = signIn(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE)
    }
}
