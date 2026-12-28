package app.aroundtheblock.wallet.core.digiscope

import app.aroundtheblock.wallet.core.digiid.DigiIdSigner

/**
 * The identity this wallet has at DigiScope, where there is no Digi-ID request to sign: the Hub's quick login
 * (DigiScopeClient) and its posts (the chat). One identity for all of them and for a QR login to either
 * DigiScope host (DigiIdManager), so the Hub token, the account a login lands in and the address the chat
 * shows as the user's own are one account's.
 *
 * Which identity that is, the shared `m/0'/0/0` or the per-site identity of DigiScope's login URL under the
 * wallet's root, is the core's choice (BRDigiIdChooseIdentity) for DigiScope's host with no callback, made on
 * every call from the wallet's properties as [DigiIdSigner] reads them.
 */
class DigiScopeIdentity(private val signer: DigiIdSigner) {

    /** The address DigiScope knows this wallet by, or null while it cannot be derived (locked, no wallet, unreadable). */
    fun address(): String? = signer.digiScopeAddress(HOST)

    /** "address|signature" over [text], or null when nothing was signed. */
    fun sign(text: String): String? =
        (signer.signForDigiScope(text, HOST) as? DigiIdSigner.Signed.Answer)?.let { "${it.address}|${it.signature}" }

    private companion object {
        /** DigiScope's login host: where quick login's challenge comes from and is answered. */
        val HOST: String = QuickLoginChallengePolicy.LOGIN_CALLBACK.host
    }
}
