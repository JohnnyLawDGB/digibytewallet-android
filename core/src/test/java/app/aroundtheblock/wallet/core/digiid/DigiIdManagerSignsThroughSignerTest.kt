package app.aroundtheblock.wallet.core.digiid

import android.util.Log
import app.aroundtheblock.wallet.core.db.dao.DigiIdHistoryDao
import app.aroundtheblock.wallet.core.db.entity.DigiIdHistoryEntity
import app.aroundtheblock.wallet.core.digiid.FakeDigiIdNatives.Companion.COINOMI
import app.aroundtheblock.wallet.core.digiid.FakeDigiIdNatives.Companion.SHARED_ADDRESS
import app.aroundtheblock.wallet.core.digiid.FakeDigiIdNatives.Companion.UPGRADE_ROW
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.flowOf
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
 * DigiIdManager signs through the one signer and decides nothing (COINOMI-DIGIID-APP A3): it hands the request's
 * own host and callback, and this wallet's properties as they are at that moment, to the natives, which make the
 * choice. The history row says `legacy` exactly when the shared identity signed. A wallet whose Digi-ID setting
 * cannot be read signs nothing and says so (question 7).
 *
 * The natives are [FakeDigiIdNatives], which model the core's choice; digiid_core_kat holds the real bridge to it.
 * Replaces DigiIdIdentityChoiceTest, whose cases tested a Kotlin list that no longer exists.
 */
class DigiIdManagerSignsThroughSignerTest {

    // The request digiid_core_kat holds the two identities of (sign_site_request).
    private val request = DigiIdRequest.parse("digiid://example.com/callback?x=abc123")!!
    private val dao = mockk<DigiIdHistoryDao>(relaxed = true)
    private val natives = FakeDigiIdNatives()
    private val recorded = mutableListOf<DigiIdHistoryEntity>()
    private val posted = mutableListOf<JSONObject>()

    // Every request is answered here, without a network: the tests look at what was signed, posted and written.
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
        coEvery { dao.insert(capture(recorded)) } just runs
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    @Test fun `the natives get the request's own host and callback, and the wallet's properties`() = runBlocking {
        assertTrue(manager().authenticateAsShown(request) is DigiIdResult.Success)
        assertEquals(
            listOf(FakeDigiIdNatives.Call("sign", request.rawUri, "example.com", "https://example.com/callback",
                DigiIdWire.SCOPE_SHARED, DigiIdWire.ROOT_DIGIBYTE)),
            natives.signCalls,
        )
        natives.calls.clear()
        manager(COINOMI).authenticateAsShown(request)
        assertEquals(
            listOf(FakeDigiIdNatives.Call("sign", request.rawUri, "example.com", "https://example.com/callback",
                DigiIdWire.SCOPE_SITE, DigiIdWire.ROOT_STANDARD)),
            natives.signCalls,
        )
    }

    @Test fun `the host handed over is always the callback's host, as the one parse reads it`() = runBlocking {
        for (uri in listOf(
            "digiid://API.DigiScope.me/api/auth/digiid/callback?x=n",
            "digiid://Example.COM:8443/cb?x=n",
            "digiid://id.digistamp.co/api/auth/digiid/callback?x=n",
        )) {
            val r = DigiIdRequest.parse(uri)!!
            manager().authenticateAsShown(r)
            val call = natives.signCalls.last()
            assertEquals(r.callbackHttpUrl.host, call.host)
            assertEquals(r.callbackUrl, call.callbackUri)
        }
    }

    @Test fun `the address posted is the address the signature is by`() = runBlocking {
        manager(COINOMI).authenticateAsShown(DigiIdRequest.parse("digiid://digiscope.me/api/digiid-probe/callback?x=n")!!)
        val body = posted.single()
        assertEquals(natives.address("digiscope.me", null, DigiIdWire.SCOPE_SITE, DigiIdWire.ROOT_STANDARD), body.getString("address"))
        assertTrue(body.getString("signature").isNotEmpty())
    }

    /** The properties are read at every login: the Settings toggle changes them without a restart. */
    @Test fun `the properties are read on every login, never kept`() = runBlocking {
        var current = UPGRADE_ROW
        val m = manager { current() }
        m.authenticateAsShown(request)
        current = COINOMI
        m.authenticateAsShown(request)
        assertEquals(listOf(DigiIdWire.ROOT_DIGIBYTE, DigiIdWire.ROOT_STANDARD), natives.signCalls.map { it.root })
        assertNotEquals("a toggle moves the site's identity", posted[0].getString("address"), posted[1].getString("address"))
    }

    /** The history's words for the two identities, which iOS records too (`DigiIdIdentity` raw values). */
    @Test fun `the history says legacy exactly when the shared identity signed`() = runBlocking {
        manager().authenticateAsShown(request)
        manager().authenticateAsShown(DigiIdRequest.parse("digiid://digiscope.me/api/digiid/callback?x=n")!!)
        manager(COINOMI).authenticateAsShown(DigiIdRequest.parse("digiid://digiscope.me/api/digiid/callback?x=n")!!)
        assertEquals(listOf("site", "legacy", "site"), recorded.map { it.derivation })
        assertEquals(listOf("example.com", "digiscope.me", "digiscope.me"), recorded.map { it.domain })
        assertEquals(SHARED_ADDRESS, recorded[1].address)
    }

    /**
     * The user impact Q4 A intends: a site that io.digibyte <= 4.0.76 signed in with the shared key (every site,
     * then) gets its per-site identity, and the history saying so changes nothing, because nothing reads it.
     */
    @Test fun `the history is written and never read`() = runBlocking {
        every { dao.getHistory() } returns flowOf(
            listOf(DigiIdHistoryEntity(domain = "example.com", callbackUrl = "https://example.com/callback",
                address = SHARED_ADDRESS, timestamp = 1L, success = true, derivation = "legacy")),
        )

        manager().authenticateAsShown(request)

        assertEquals("site", recorded.single().derivation)
        coVerify(exactly = 1) { dao.insert(any()) }
        confirmVerified(dao)
    }

    /** Question 7: a stored value this build cannot read signs nothing, posts nothing, records nothing, and says so. */
    @Test fun `an unreadable Digi-ID setting signs nothing and says so`() = runBlocking {
        val result = manager { WalletIdentityStore.SignInRead.Unreadable(setOf("digiid_site_key_root")) }.authenticateAsShown(request)
        assertEquals(DigiIdResult.Error.IDENTITY_UNREADABLE, (result as DigiIdResult.Error).code)
        assertTrue("nothing reached the natives: ${natives.calls}", natives.calls.isEmpty())
        assertTrue(posted.isEmpty())
        coVerify(exactly = 0) { dao.insert(any()) }
    }

    @Test fun `a locked wallet signs nothing and records nothing`() = runBlocking {
        natives.locked = true
        val result = manager().authenticateAsShown(request)
        assertEquals(1, (result as DigiIdResult.Error).code)
        assertTrue(posted.isEmpty())
        coVerify(exactly = 0) { dao.insert(any()) }
    }
}
