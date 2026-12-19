package app.aroundtheblock.wallet.core.digiid

import android.util.Log
import app.aroundtheblock.wallet.core.db.dao.DigiIdHistoryDao
import app.aroundtheblock.wallet.core.digiid.FakeDigiIdNatives.Companion.COINOMI
import app.aroundtheblock.wallet.core.digiid.FakeDigiIdNatives.Companion.UPGRADE_ROW
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The approval screen shows the address a login will sign in as, and a login that would sign as another
 * address posts nothing (COINOMI-DIGIID-APP U3, question 14).
 *
 * The natives are [FakeDigiIdNatives], which model the core's choice; digiid_core_kat holds the real bridge.
 */
class DigiIdShownAddressTest {

    private val request = DigiIdRequest.parse("digiid://example.com/callback?x=abc123")!!
    private val dao = mockk<DigiIdHistoryDao>(relaxed = true)
    private val natives = FakeDigiIdNatives()
    private val posted = mutableListOf<JSONObject>()

    private val answering = OkHttpClient.Builder().addInterceptor { chain ->
        chain.request().body?.let { b -> posted += JSONObject(okio.Buffer().also { b.writeTo(it) }.readUtf8()) }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("".toResponseBody(null)).build()
    }.build()

    private fun manager(signIn: () -> WalletIdentityStore.SignInRead = UPGRADE_ROW) =
        DigiIdManager(answering, dao, mockk(relaxed = true), DigiIdSigner(signIn, natives))

    @Before fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    private fun shownAddress(m: DigiIdManager, r: DigiIdRequest = request): String =
        (runBlocking { m.shownIdentity(r) } as DigiIdSigner.Shown.Address).address

    @Test fun `the address shown is the address the login is posted with`() = runBlocking {
        for (signIn in listOf(UPGRADE_ROW, COINOMI)) {
            posted.clear()
            val m = manager(signIn)
            val shown = shownAddress(m)
            assertTrue(m.authenticate(request, shown) is DigiIdResult.Success)
            assertEquals(shown, posted.single().getString("address"))
        }
    }

    /** Question 14. The setting moved between the screen and the approval: the site's identity is another one. */
    @Test fun `a login whose signing address differs from the shown one posts nothing`() = runBlocking {
        var current = UPGRADE_ROW
        val m = manager { current() }
        val shown = shownAddress(m)
        current = COINOMI

        val result = m.authenticate(request, shown)

        assertEquals(DigiIdResult.Error.ADDRESS_CHANGED, (result as DigiIdResult.Error).code)
        assertTrue("nothing is posted: $posted", posted.isEmpty())
        coVerify(exactly = 0) { dao.insert(any()) }
        assertNotEquals("the case is live: the two rows sign this site differently", shown, shownAddress(m))
    }

    @Test fun `any other shown address is refused too, not only one of this wallet's`() = runBlocking {
        val result = manager().authenticate(request, "DNotThisWalletsAddress")
        assertEquals(DigiIdResult.Error.ADDRESS_CHANGED, (result as DigiIdResult.Error).code)
        assertTrue(posted.isEmpty())
    }

    /** A caller that showed no address (none today on the approval screen once it has loaded) is not checked. */
    @Test fun `a login with no shown address is posted as before`() = runBlocking {
        assertTrue(manager().authenticate(request) is DigiIdResult.Success)
        assertEquals(1, posted.size)
    }

    @Test fun `what is shown says whether Coinomi-compatible sign-in is on, from the same read as the address`() = runBlocking {
        for (root in SiteKeyRoot.entries) for (scope in DigiScopeIdentityKind.entries) {
            val shown = manager(FakeDigiIdNatives.signIn(root, scope)).shownIdentity(request) as DigiIdSigner.Shown.Address
            assertEquals("$root+$scope", root == SiteKeyRoot.STANDARD && scope == DigiScopeIdentityKind.SITE, shown.coinomiSignIn)
        }
        var reads = 0
        manager { reads++; UPGRADE_ROW() }.shownIdentity(request)
        assertEquals("one read of the properties for the address and the line", 1, reads)
    }

    @Test fun `a locked wallet, an unreadable setting and a request the core does not sign show no address`() = runBlocking {
        natives.locked = true
        assertEquals(DigiIdSigner.Shown.Locked, manager().shownIdentity(request))
        natives.locked = false
        assertEquals(
            DigiIdSigner.Shown.Unreadable,
            manager { WalletIdentityStore.SignInRead.Unreadable(setOf("digiid_site_key_root")) }.shownIdentity(request),
        )
        // A callback that does not name the host: the core refuses it locked or not, so it is not "locked".
        val off = request.copy(domain = "other.example")
        assertEquals(DigiIdSigner.Shown.NotSigned, manager().shownIdentity(off))
        assertTrue("showing an address signs nothing", natives.signCalls.isEmpty())
    }
}
