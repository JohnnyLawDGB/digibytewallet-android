package app.aroundtheblock.wallet.core.hub

import android.util.Log
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.tor.TorRoute
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * TOR-POOL-REUSE, the Hub socket's half. OkHttp runs no network interceptor for a WebSocket's
 * upgrade, so the shared client's check of a connection's route does not cover it. The Hub socket
 * holds the invariant another way: every upgrade is made on a connection opened for it.
 */
class HubSocketFreshConnectionTest {

    private val server = MockWebServer()
    private val digiScope = mockk<DigiScopeClient>().also { every { it.getToken() } returns "token" }

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any()) } returns 0
    }

    @After fun tearDown() {
        server.shutdown()
        unmockkStatic(Log::class)
    }

    @Test fun `an upgrade is never made on the connection an earlier one was refused on`() {
        // Refused with an answer that leaves the connection open and reusable.
        repeat(2) { server.enqueue(MockResponse().setResponseCode(503).setBody("busy")) }
        val ended = Semaphore(0)
        // Idle once a refused upgrade is wholly over, its connection given back included.
        val shared = OkHttpClient.Builder().dispatcher(Dispatcher().apply { idleCallback = Runnable { ended.release() } }).build()
        val hub = HubWebSocket(shared, digiScope, route = { TorRoute.Direct }, url = "ws://${server.hostName}:${server.port}/hub")

        repeat(2) {
            assertTrue(hub.connect())
            assertTrue("the refused upgrade did not end", ended.tryAcquire(20, TimeUnit.SECONDS))
        }

        val requests = List(2) { server.takeRequest(20, TimeUnit.SECONDS)!! }
        assertEquals("an upgrade was made on a used connection", listOf(0, 0), requests.map { it.sequenceNumber })
        hub.disconnect()
    }
}
