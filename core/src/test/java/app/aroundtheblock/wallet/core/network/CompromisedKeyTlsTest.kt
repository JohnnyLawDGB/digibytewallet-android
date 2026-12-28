package app.aroundtheblock.wallet.core.network

import android.util.Log
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.digiscope.ScriptedServer
import app.aroundtheblock.wallet.core.hub.HubWebSocket
import app.aroundtheblock.wallet.core.tor.TorRoute
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkStatic
import okhttp3.CertificatePinner
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * A server that holds a compromised key is refused BEFORE anything is sent to it, over real TLS on the
 * loopback interface. The server's certificate is trusted and names the host, so nothing but the key
 * can refuse it; the server records every byte it receives once the handshake is done.
 */
class CompromisedKeyTlsTest {

    /** What one connection did: whether its handshake completed, the protocol agreed and every byte that came after. */
    private class Connection(val handshake: Boolean, val protocol: String, val received: ByteArray)

    private inner class Server(held: HeldKey, private val alpn: Array<String> = arrayOf("http/1.1")) {
        private val socket = held.serverContext().serverSocketFactory
            .createServerSocket(0, 50, InetAddress.getByName("localhost")) as SSLServerSocket
        val url get() = "https://localhost:${socket.localPort}"
        private val ended = LinkedBlockingQueue<Connection>()

        init {
            socket.sslParameters = socket.sslParameters.apply { applicationProtocols = alpn }
            servers += this
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val s = try { socket.accept() as SSLSocket } catch (e: Exception) { break }
                    thread(isDaemon = true) { s.use(::serve) }
                }
            }
        }

        private fun serve(s: SSLSocket) {
            s.soTimeout = 5_000
            val received = ByteArrayOutputStream()
            var shaken = false
            try {
                s.startHandshake()
                shaken = true
                while (true) {
                    val b = s.inputStream.read()
                    if (b < 0) break
                    received.write(b)
                    if (received.toString("ISO-8859-1").endsWith("\r\n\r\n") && s.applicationProtocol != "h2") {
                        s.outputStream.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
                        s.outputStream.flush()
                        break
                    }
                }
            } catch (e: Exception) {
                // The client hung up: what it had sent by then is what counts.
            }
            ended += Connection(shaken, s.applicationProtocol.orEmpty(), received.toByteArray())
        }

        fun connection(): Connection = checkNotNull(ended.poll(10, TimeUnit.SECONDS)) { "no connection reached the server" }
        fun noMore() = assertEquals("another connection was made", null, ended.poll(300, TimeUnit.MILLISECONDS))
        fun close() = socket.close()
    }

    private val servers = ArrayList<Server>()

    @Before fun silenceLog() = ScriptedServer.silenceLog()

    @After fun tearDown() {
        servers.forEach { it.close() }
        unmockkStatic(Log::class)
    }

    /** The shared client's part that matters here: the check, with the retired test key on its list. */
    private fun client(vararg protocols: Protocol = arrayOf(Protocol.HTTP_1_1)): OkHttpClient {
        val trust = trusting(retired.certificate, good.certificate)
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(tls.socketFactory, trust)
            .protocols(protocols.toList())
            .hostnameVerifier(CompromisedKeys.refusing(setOf(CertificatePinner.pin(retired.certificate))))
            .build()
    }

    private fun post(url: String) = Request.Builder().url("$url/api/auth/digiid/callback")
        .header("Authorization", "Bearer session-token").post("signed".toRequestBody("text/plain".toMediaType())).build()

    private fun assertNothingWasSent(server: Server) {
        val c = server.connection()
        assertTrue("the handshake did not complete, so this shows nothing about the key check", c.handshake)
        assertEquals("bytes reached a server with a compromised key", "", c.received.toString(Charsets.ISO_8859_1))
        server.noMore()
    }

    @Test fun `a server with a compromised key receives no byte of a request`() {
        val server = Server(retired)
        val refused = assertThrows(SSLPeerUnverifiedException::class.java) { client().newCall(post(server.url)).execute().close() }
        assertTrue(refused.message.orEmpty(), "compromised" in refused.message.orEmpty())
        assertNothingWasSent(server)
    }

    /** Over HTTP/2 the client speaks first (its preface), so the check must come before that too. */
    @Test fun `a server with a compromised key receives no byte over HTTP 2`() {
        val server = Server(retired, arrayOf("h2", "http/1.1"))
        assertThrows(SSLPeerUnverifiedException::class.java) {
            client(Protocol.HTTP_2, Protocol.HTTP_1_1).newCall(post(server.url)).execute().close()
        }
        assertNothingWasSent(server)
    }

    /** OkHttp runs no network interceptor for a WebSocket: this is why the check is not one. */
    @Test fun `the Hub socket sends nothing to a server with a compromised key`() {
        val server = Server(retired)
        val digiScope = mockk<DigiScopeClient> { every { getToken() } returns "session-token" }
        val hub = HubWebSocket(client(), digiScope, route = { TorRoute.Direct }, url = server.url.replace("https", "wss") + "/api/hub/ws")
        assertTrue("no socket was started", hub.connect())
        assertNothingWasSent(server)
    }

    /** A client derived from the shared one, with a pinner of its own, as every DigiScope client is. */
    @Test fun `a derived client refuses it too`() {
        val server = Server(retired)
        val derived = DigiScopeClient.pinned(client())
        assertThrows(SSLPeerUnverifiedException::class.java) { derived.newCall(post(server.url)).execute().close() }
        assertNothingWasSent(server)
    }

    /** GUARD: the same set-up with another key is served, so the key is what refuses the connections above. */
    @Test fun `GUARD a server with any other key is served`() {
        val server = Server(good)
        client().newCall(post(server.url)).execute().use { assertEquals(200, it.code) }
        val c = server.connection()
        assertTrue(c.received.toString(Charsets.ISO_8859_1), "Bearer session-token" in c.received.toString(Charsets.ISO_8859_1))
    }

    companion object {
        @ClassRule @JvmField val tmp = TemporaryFolder()
        private val retired by lazy { HeldKey(tmp.root, "retired") }
        private val good by lazy { HeldKey(tmp.root, "good") }
    }
}
