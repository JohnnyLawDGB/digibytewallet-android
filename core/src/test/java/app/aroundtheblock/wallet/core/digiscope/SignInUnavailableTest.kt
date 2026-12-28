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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A 503 means sign-in is off at the server: it is told apart from every failure, and never ends a session. */
class SignInUnavailableTest {

    @Before fun silenceLog() = ScriptedServer.silenceLog()
    @After fun restoreLog() = unmockkStatic(Log::class)

    private fun hub(server: ScriptedServer) = DigiScopeClient(
        server.client(), mockk<Context>(relaxed = true), signAsDigiScope = { "Didentity|c2lnbmF0dXJl" },
    )

    /** Issues a challenge unless [challenge] says otherwise, and answers the signed login with [login]. */
    private fun server(challenge: Int = 200, login: Int = 200) = ScriptedServer { r ->
        if (r.url.encodedPath == CHALLENGE_PATH) Answer(challenge, """{"uri":"$DIGISCOPE_CHALLENGE"}""")
        else Answer(login, """{"sessionToken":"session"}""")
    }

    @Test fun `a 503 to the challenge is unavailable, and nothing more is asked`() {
        val server = server(challenge = 503)
        assertEquals(HubLogin.UNAVAILABLE, runBlocking { hub(server).signIn() })
        assertEquals(1, server.seen.size)
    }

    @Test fun `a 503 to the signed login is unavailable, and no session is kept`() {
        val hub = hub(server(login = 503))
        assertEquals(HubLogin.UNAVAILABLE, runBlocking { hub.signIn() })
        assertFalse(hub.isLoggedIn())
    }

    /** GUARD: only 503 says "unavailable" and only 403 "refused"; a login that works, and every other answer, read as before. */
    @Test fun `GUARD other answers are not called unavailable`() {
        assertEquals(HubLogin.SIGNED_IN, runBlocking { hub(server()).signIn() })
        for (code in listOf(400, 401, 404, 429, 500, 502, 504)) {
            assertEquals("challenge $code", HubLogin.FAILED, runBlocking { hub(server(challenge = code)).signIn() })
            assertEquals("login $code", HubLogin.FAILED, runBlocking { hub(server(login = code)).signIn() })
        }
    }

    @Test fun `a 503 to the profile is unavailable and keeps the session, a 401 ends it`() {
        var code = 503
        val hub = hub(ScriptedServer { Answer(code, "{}") }).apply { setToken("session") }
        assertEquals(ProfileLoad.Unavailable, runBlocking { hub.loadProfile() })
        assertEquals("a 503 dropped the session", "session", hub.getToken())
        code = 401
        assertEquals(ProfileLoad.Failed, runBlocking { hub.loadProfile() })
        assertFalse("a 401 no longer ends the session", hub.isLoggedIn())
    }

    /** GUARD: no other Hub request ends the session on a 503 either. */
    @Test fun `GUARD a 503 to any other Hub request keeps the session`() {
        val hub = hub(ScriptedServer { Answer(503) }).apply { setToken("session") }
        runBlocking {
            assertTrue(hub.getMessages(1).isEmpty())
            assertEquals(null, hub.getDigiRunnerStats())
            assertTrue(hub.getDigiRunnerLeaderboard().isEmpty())
            hub.startDigiRunnerRun()
            hub.registerHandle("handle")
        }
        assertEquals("session", hub.getToken())
    }

    /** The status means the same at every site, so any site's 503 is reported the same way. */
    @Test fun `a 503 to an approved login is not called a rejection, at DigiScope or any other site`() {
        for (uri in listOf(DIGISCOPE_CHALLENGE, "digiid://digiscope.me/login?x=n0nce", "digiid://site.example/login?x=n0nce")) {
            val server = ScriptedServer { Answer(503) }
            val hub = hub(server).apply { setToken("session") }
            val manager = DigiIdManager(server.client(), mockk<DigiIdHistoryDao>(relaxed = true), hub,
                DigiIdSigner(FakeDigiIdNatives.UPGRADE_ROW, FakeDigiIdNatives()))
            val result = runBlocking { manager.authenticateAsShown(DigiIdRequest.parse(uri)!!) } as DigiIdResult.Error
            assertEquals(uri, DigiIdResult.Error.SERVICE_UNAVAILABLE, result.code)
            assertFalse("$uri: ${result.message}", "reject" in result.message)
            assertEquals("$uri: more was sent after the 503", 1, server.seen.size)
            assertEquals("$uri: the Hub session was dropped", "session", hub.getToken())
        }
    }
}
