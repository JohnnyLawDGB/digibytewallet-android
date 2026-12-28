package app.aroundtheblock.wallet.core.digiscope

import app.aroundtheblock.wallet.core.digiid.DigiIdSigner
import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind
import app.aroundtheblock.wallet.core.digiid.FakeDigiIdNatives
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * One DigiScope identity (COINOMI-DIGIID-APP A3): a QR login to digiscope.me, a QR login to api.digiscope.me, Hub
 * quick login and a chat post all sign as the one address [DigiScopeIdentity.address] gives, for every value of the
 * wallet's properties. Before A3 the first three were wired to the shared identity in three places and the chat's
 * own-message address was a receive address; a SITE wallet would have signed in as one account and posted as another.
 *
 * The natives are [FakeDigiIdNatives] (the core's choice, modelled); digiid_core_kat holds the real bridge to it.
 */
class DigiScopeIdentityTest {

    private val qrDigiScope = DigiIdRequest.parse("digiid://digiscope.me/api/digiid-probe/callback?x=1")!!
    private val qrApi = DigiIdRequest.parse("digiid://api.digiscope.me/api/auth/digiid/callback?x=2")!!
    private val challenge = "digiid://api.digiscope.me/api/auth/digiid/callback?x=00112233445566778899aabbccddeeff"

    private fun addressesSignedWith(root: SiteKeyRoot, scope: DigiScopeIdentityKind): Map<String, String?> {
        val signer = DigiIdSigner(FakeDigiIdNatives.signIn(root, scope), FakeDigiIdNatives())
        val identity = DigiScopeIdentity(signer)
        fun of(answer: DigiIdSigner.Signed) = (answer as? DigiIdSigner.Signed.Answer)?.address
        return mapOf(
            "the identity's address" to identity.address(),
            "QR login to digiscope.me" to of(signer.signRequest(qrDigiScope)),
            "the address shown for it" to signer.addressFor(qrDigiScope),
            "QR login to api.digiscope.me" to of(signer.signRequest(qrApi)),
            "quick login" to identity.sign(challenge)?.substringBefore('|'),
            "a chat post" to identity.sign("chat|1|gm")?.substringBefore('|'),
        )
    }

    @Test fun `every DigiScope signature is the one identity, for every value of the properties`() {
        val seen = mutableSetOf<String>()
        for (root in SiteKeyRoot.entries) for (scope in DigiScopeIdentityKind.entries) {
            val signed = addressesSignedWith(root, scope)
            val one = signed.getValue("the identity's address")
            assertNotNull("$root + $scope: no address", one)
            for ((what, address) in signed) assertEquals("$root + $scope: $what", one, address)
            seen += one!!
        }
        // SHARED is one identity whatever the root; SITE is DigiScope's login URL's per-site identity under each root.
        assertEquals("three DigiScope identities in all: shared, and SITE under each root", 3, seen.size)
    }

    @Test fun `a SITE wallet is not the shared identity at DigiScope`() {
        val shared = addressesSignedWith(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED).getValue("the identity's address")
        val site = addressesSignedWith(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE).getValue("the identity's address")
        assertEquals(FakeDigiIdNatives.SHARED_ADDRESS, shared)
        assertNotEquals(shared, site)
    }

    @Test fun `an unreadable setting gives no address and signs nothing`() {
        val natives = FakeDigiIdNatives()
        val identity = DigiScopeIdentity(DigiIdSigner({ WalletIdentityStore.SignInRead.Unreadable(setOf("digiid_digiscope_identity")) }, natives))
        assertNull(identity.address())
        assertNull(identity.sign("chat|1|gm"))
        assertEquals("nothing reached the natives", emptyList<FakeDigiIdNatives.Call>(), natives.calls)
    }

    @Test fun `a locked wallet gives no address and signs nothing`() {
        val identity = DigiScopeIdentity(DigiIdSigner(FakeDigiIdNatives.UPGRADE_ROW, FakeDigiIdNatives(locked = true)))
        assertNull(identity.address())
        assertNull(identity.sign("chat|1|gm"))
    }

    /** The request-less path signs only for a DigiScope host: it is not a way to sign for another site. */
    @Test fun `the request-less path refuses a host that is not DigiScope's`() {
        val signer = DigiIdSigner(FakeDigiIdNatives.UPGRADE_ROW, FakeDigiIdNatives())
        assertEquals(DigiIdSigner.Signed.Refused, signer.signForDigiScope("x", "example.com"))
        assertNull(signer.digiScopeAddress("example.com"))
    }
}
