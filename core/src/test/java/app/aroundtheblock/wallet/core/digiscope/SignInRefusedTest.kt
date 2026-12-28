package app.aroundtheblock.wallet.core.digiscope

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.db.dao.DigiIdHistoryDao
import app.aroundtheblock.wallet.core.digiid.DigiIdManager
import app.aroundtheblock.wallet.core.digiid.DigiIdSigner
import app.aroundtheblock.wallet.core.digiid.FakeDigiIdNatives
import app.aroundtheblock.wallet.core.digiid.authenticateAsShown
import app.aroundtheblock.wallet.core.digiscope.ScriptedServer.Answer
import app.aroundtheblock.wallet.core.digiscope.ScriptedServer.Companion.CHALLENGE_PATH
import app.aroundtheblock.wallet.core.digiscope.ScriptedServer.Companion.DIGISCOPE_CHALLENGE
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/** DIGIID-403-WORDS: a 403 to a sign-in is told apart, DigiScope's from any other site's, and never ends a session. */
class SignInRefusedTest {

    @Before fun silenceLog() = ScriptedServer.silenceLog()
    @After fun restoreLog() = unmockkStatic(Log::class)

    private val serverText = "server words"

    private fun hub(server: ScriptedServer) = DigiScopeClient(
        server.client(), mockk<Context>(relaxed = true), signAsDigiScope = { "Didentity|c2lnbmF0dXJl" },
    )

    /** Issues a challenge unless [challenge] says otherwise, and answers the signed login with [login]. */
    private fun server(challenge: Int = 200, login: Int = 200) = ScriptedServer { r ->
        if (r.url.encodedPath == CHALLENGE_PATH) Answer(challenge, """{"uri":"$DIGISCOPE_CHALLENGE"}""")
        else Answer(login, """{"error":"$serverText"}""")
    }

    private fun approve(uri: String, code: Int): Pair<DigiIdResult.Error, DigiScopeClient> {
        val server = ScriptedServer { Answer(code, """{"error":"$serverText"}""") }
        val hub = hub(server).apply { setToken("session") }
        val manager = DigiIdManager(server.client(), mockk<DigiIdHistoryDao>(relaxed = true), hub,
            DigiIdSigner(FakeDigiIdNatives.UPGRADE_ROW, FakeDigiIdNatives()))
        val result = runBlocking { manager.authenticateAsShown(DigiIdRequest.parse(uri)!!) } as DigiIdResult.Error
        assertEquals("$uri: more was sent after the $code", 1, server.seen.size)
        return result to hub
    }

    @Test fun `a 403 to quick login's signed login is refused, and no session is kept`() {
        val hub = hub(server(login = 403))
        assertEquals(HubLogin.REFUSED, runBlocking { hub.signIn() })
        assertFalse(hub.isLoggedIn())
    }

    /** GUARD: the challenge request carries no address, so its 403 says nothing about an account. */
    @Test fun `GUARD a 403 to the challenge is a failed login`() {
        val server = server(challenge = 403)
        assertEquals(HubLogin.FAILED, runBlocking { hub(server).signIn() })
        assertEquals(1, server.seen.size)
    }

    @Test fun `quick login's 403 keeps a session the phone already holds`() {
        val hub = hub(server(login = 403)).apply { setToken("session") }
        assertEquals(HubLogin.REFUSED, runBlocking { hub.signIn() })
        assertEquals("session", hub.getToken())
    }

    @Test fun `an approved login's 403 has its own code at DigiScope's hosts`() {
        for (uri in listOf(DIGISCOPE_CHALLENGE, "digiid://digiscope.me/login?x=n0nce")) {
            val (result, hub) = approve(uri, 403)
            assertEquals(uri, DigiIdResult.Error.DIGISCOPE_REFUSED, result.code)
            assertFalse(uri, serverText in result.message)
            assertEquals("$uri: the Hub session was dropped", "session", hub.getToken())
        }
    }

    /** GUARD: only DigiScope's own hosts get DigiScope's words, and only for a 403. */
    @Test fun `GUARD another site's 403 and any 401 keep their status`() {
        for (uri in listOf("digiid://site.example/login?x=n0nce", "digiid://digiscope.me.site.example/login?x=n0nce")) {
            val (result, hub) = approve(uri, 403)
            assertEquals(uri, DigiIdResult.Error.FORBIDDEN, result.code)
            assertEquals("session", hub.getToken())
        }
        for (uri in listOf(DIGISCOPE_CHALLENGE, "digiid://site.example/login?x=n0nce")) {
            assertEquals(uri, DigiIdResult.Error.UNAUTHORIZED, approve(uri, 401).first.code)
        }
    }
}
