package app.aroundtheblock.wallet.ui.digiid

import app.aroundtheblock.wallet.core.db.dao.DigiIdHistoryDao
import app.aroundtheblock.wallet.core.digiid.DigiIdManager
import app.aroundtheblock.wallet.core.digiid.DigiIdNatives
import app.aroundtheblock.wallet.core.digiid.DigiIdSignIn
import app.aroundtheblock.wallet.core.digiid.DigiIdSigner
import app.aroundtheblock.wallet.core.digiid.DigiIdWire
import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot
import app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore.SignInRead
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The approval screen's "Signs in as" row (COINOMI-DIGIID-APP U3): the real ViewModel and the real
 * DigiIdSigner, with a stand-in for the four natives that models the core's choice (as core's
 * FakeDigiIdNatives does; digiid_core_kat holds the real bridge). The row itself is [addressRowFor],
 * the one decision the screen draws from.
 *
 * DigiIdManager is a mock that hands `shownIdentity` to the signer: the manager builds its POST with
 * org.json, which an app unit test has no implementation of. Its own half of question 14 (a login that
 * would sign as another address posts nothing) is core's DigiIdShownAddressTest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DigiIdConfirmAddressRowTest {

    /** The choice, as the core makes it: an identity by name, and a stand-in address for each. */
    private class Natives(var locked: Boolean = false) : DigiIdNatives {
        var signed = 0
        fun chosen(host: String, callbackUri: String?, scope: Int, root: Int): String? = when {
            !callbackUri.isNullOrEmpty() && !callbackUri.startsWith("https://$host/") -> null
            isDigiScopeHost(host) -> if (scope == DigiIdWire.SCOPE_SHARED) "shared" else "site/$root/$LOGIN_URI"
            callbackUri.isNullOrEmpty() -> null
            else -> "site/$root/$callbackUri"
        }
        override fun sign(message: String, host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String? {
            signed++
            return if (locked) null else chosen(host, callbackUri, digiScopeIdentity, siteKeyRoot)?.let { "${addressOf(it)}|sig" }
        }
        override fun address(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String? =
            if (locked) null else chosen(host, callbackUri, digiScopeIdentity, siteKeyRoot)?.let(::addressOf)
        override fun identityKind(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): Int =
            when (chosen(host, callbackUri, digiScopeIdentity, siteKeyRoot)) {
                null -> DigiIdWire.KIND_REFUSED
                "shared" -> DigiIdWire.KIND_SHARED
                else -> DigiIdWire.KIND_SITE
            }
        override fun isDigiScopeHost(host: String) = host == "digiscope.me" || host == "api.digiscope.me"
    }

    private companion object {
        const val LOGIN_URI = "https://api.digiscope.me/api/auth/digiid/callback"
        fun addressOf(identity: String) = "D" + identity.hashCode().toUInt().toString(16).padStart(8, '0')
    }

    private val natives = Natives()
    private var signIn: SignInRead = known(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED)
    private val signer = DigiIdSigner({ signIn }, natives)
    private val dao = mockk<DigiIdHistoryDao>(relaxed = true).also { every { it.getHistory() } returns flowOf(emptyList()) }
    private val manager = mockk<DigiIdManager>().also { m ->
        coEvery { m.shownIdentity(any()) } answers { signer.shownFor(firstArg()) }
    }

    private fun known(root: SiteKeyRoot, scope: DigiScopeIdentityKind) = SignInRead.Known(DigiIdSignIn(root, scope))

    private val site = DigiIdRequest.parse("digiid://example.com/callback?x=abc123")!!

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!test() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(what, test())
    }

    private fun vm() = DigiIdViewModel(manager, dao)

    /** The row the screen draws for [request], once the ViewModel has loaded it. */
    private fun rowFor(request: DigiIdRequest, v: DigiIdViewModel = vm()): AddressRow? {
        v.loadIdentity(request)
        until("the identity was loaded") { v.identity.value != null }
        return addressRowFor(v.identity.value)
    }

    @Test fun `a DigiScope host shows the DigiScope identity's address`() {
        for (scope in DigiScopeIdentityKind.entries) for (root in SiteKeyRoot.entries) {
            signIn = known(root, scope)
            val digiScope = DigiScopeIdentity(signer).address()!!
            for (uri in listOf("digiid://digiscope.me/api/digiid/callback?x=n", "digiid://api.digiscope.me/api/auth/digiid/callback?x=n")) {
                assertEquals("$uri $root+$scope", digiScope, rowFor(DigiIdRequest.parse(uri)!!)!!.address)
            }
        }
    }

    @Test fun `any other host shows the per-site address of the request's callback under the wallet's root`() {
        signIn = known(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED)
        val underDigiByte = rowFor(site)!!.address
        assertEquals(addressOf("site/${DigiIdWire.ROOT_DIGIBYTE}/https://example.com/callback"), underDigiByte)

        signIn = known(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED)
        val underStandard = rowFor(site)!!.address
        assertEquals(addressOf("site/${DigiIdWire.ROOT_STANDARD}/https://example.com/callback"), underStandard)
        assertNotEquals(underDigiByte, underStandard)

        // Another callback on the same host is another identity, and DigiScope's is not this one.
        val other = rowFor(DigiIdRequest.parse("digiid://example.com/other?x=abc123")!!)!!.address
        assertNotEquals(underStandard, other)
        assertNotEquals(DigiScopeIdentity(signer).address(), underStandard)
    }

    @Test fun `a locked session shows the placeholder and no address`() {
        natives.locked = true
        val row = rowFor(site)!!
        assertNull(row.address)
        assertTrue(row.locked)
        assertTrue(!row.coinomiLine)
    }

    @Test fun `the Coinomi line shows exactly when the pair is STANDARD and SITE`() {
        for (root in SiteKeyRoot.entries) for (scope in DigiScopeIdentityKind.entries) {
            signIn = known(root, scope)
            val on = root == SiteKeyRoot.STANDARD && scope == DigiScopeIdentityKind.SITE
            for (request in listOf(site, DigiIdRequest.parse("digiid://digiscope.me/api/digiid/callback?x=n")!!)) {
                assertEquals("$root+$scope at ${request.domain}", on, rowFor(request)!!.coinomiLine)
            }
        }
        // A Coinomi wallet that is locked says nothing about Coinomi: there is no address for it to be about.
        signIn = known(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE)
        natives.locked = true
        assertTrue(!rowFor(site)!!.coinomiLine)
    }

    @Test fun `before the address is loaded the row is empty, and a setting that cannot be read shows no row`() {
        assertEquals(AddressRow(address = null, locked = false, coinomiLine = false), addressRowFor(null))
        signIn = SignInRead.Unreadable(setOf("digiid_site_key_root"))
        assertNull(rowFor(site))
    }

    @Test fun `showing the address signs nothing`() {
        rowFor(site)
        rowFor(DigiIdRequest.parse("digiid://digiscope.me/api/digiid/callback?x=n")!!)
        assertEquals(0, natives.signed)
    }

    /** Question 14, from the screen's side: the approval carries the address that was on the screen. */
    @Test fun `an approval hands the manager the address shown, and a refused one reloads the row`() {
        val v = vm()
        val shown = rowFor(site, v)!!.address!!
        signIn = known(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE)   // the setting moved under the screen
        val refused = DigiIdResult.Error(DigiIdResult.Error.ADDRESS_CHANGED, "changed")
        coEvery { manager.authenticate(site, shown) } returns refused

        v.authenticate(site, shown)
        until("the login ended") { v.authResult.value != null && !v.isLoading.value }

        coVerify(exactly = 1) { manager.authenticate(site, shown) }
        assertEquals(refused, v.authResult.value)
        // The screen then shows the address the wallet signs as now, so a second approval is about that one.
        until("the row was reloaded") { addressRowFor(v.identity.value)?.address.let { it != null && it != shown } }
        assertTrue(addressRowFor(v.identity.value)!!.coinomiLine)
    }

    /** The screen as code: it draws the row from the one decision, with the three strings, and approves what it showed. */
    @Test fun `the screen draws the row and hands the shown address to the approval`() {
        val screen = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/ui/digiid/DigiIdConfirmScreen.kt").readText())
        for (key in listOf("did_signs_in_as", "did_address_locked", "did_coinomi_signin_on")) {
            assertTrue("R.string.$key is not used", Regex("""R\.string\.$key(?!\w)""").containsMatchIn(screen.code))
        }
        assertTrue(screen.calls("addressRowFor").isNotEmpty())
        assertTrue(screen.calls("viewModel.loadIdentity").isNotEmpty())
        val approvals = screen.calls("viewModel.authenticate")
        assertEquals(1, approvals.size)
        assertEquals("the approval names the request and the address shown", 2, approvals.single().arguments.size)
    }
}
