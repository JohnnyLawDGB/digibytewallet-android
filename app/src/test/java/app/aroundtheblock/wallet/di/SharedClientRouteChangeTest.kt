package app.aroundtheblock.wallet.di

import app.aroundtheblock.wallet.core.tor.TorNotReadyException
import app.aroundtheblock.wallet.core.tor.TorRoute
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * TOR-POOL-REUSE: after the route changes, no HTTP request travels on a connection opened on an
 * earlier route, whatever that connection was doing at the change; and while Tor is starting
 * nothing goes out. A request that meets such a connection is made again on a new one, unless it
 * may already have been sent and is not safe to repeat.
 *
 * The client under test is the real [NetworkModule.buildSharedClient], used through a client
 * derived with `newBuilder()`, against a server and a SOCKS proxy on loopback. Each step waits for
 * an event (a request reaching the server, a call ending), never for time to pass.
 */
class SharedClientRouteChangeTest {

    private val route = AtomicReference<TorRoute>(TorRoute.Direct)
    private val server = MockWebServer()
    private val tor = SocksRelay()

    /** Held requests: "/held" is answered only once this opens. */
    private val release = CountDownLatch(1)
    private val heldArrived = CountDownLatch(1)
    private val served = Collections.synchronizedList(ArrayList<String>())

    /** What each request was written to, in order: "GET /path DIRECT" or "GET /path SOCKS". */
    private val wire = Collections.synchronizedList(ArrayList<String>())

    /** Runs when a request for the key's path reaches the server, before it is answered. */
    private val onServed = HashMap<String, () -> MockResponse>()

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                served += "${request.method} $path"
                if (path.startsWith("/held")) {
                    heldArrived.countDown()
                    release.await(WAIT_S, TimeUnit.SECONDS)
                }
                val answer = onServed[path]?.invoke() ?: MockResponse().setBody("ok")
                // OkHttp counts an answer as over once Content-Length bytes are read, and closes a
                // retired connection then. This server ends an HTTP/2 stream in a frame of its own,
                // which that close can beat; with no length the answer is over when the stream is.
                if (Protocol.H2_PRIOR_KNOWLEDGE in server.protocols) answer.removeHeader("Content-Length")
                return answer
            }
        }
    }

    @After fun stop() {
        release.countDown()
        runCatching { server.shutdown() }
        tor.close()
    }

    private fun client(
        protocol: Protocol,
        torWaitMs: Long = NetworkModule.TOR_WAIT_MS,
        routeNow: () -> TorRoute = { route.get() },
        more: OkHttpClient.Builder.() -> Unit = {},
    ): OkHttpClient {
        server.protocols = listOf(protocol)
        return NetworkModule.buildSharedClient(routeNow, torWaitMs).newBuilder()
            .protocols(listOf(protocol))
            // Last before the request is written, so it sees the connection the request goes on.
            .addNetworkInterceptor { chain ->
                wire += "${chain.request().method} ${chain.request().url.encodedPath} ${chain.connection()!!.route().proxy.type()}"
                chain.proceed(chain.request())
            }
            .apply(more)
            .build()
    }

    private fun get(path: String) = Request.Builder().url(server.url(path)).build()
    private fun post(path: String) = Request.Builder().url(server.url(path)).post("body".toRequestBody()).build()
    private fun OkHttpClient.body(request: Request): String = newCall(request).execute().use { it.body!!.string() }

    /** Starts [request] and returns once the server has it and is holding the answer. */
    private fun OkHttpClient.hold(request: Request): CompletableFuture<String> {
        val answer = CompletableFuture<String>()
        newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { answer.completeExceptionally(e) }
            override fun onResponse(call: Call, response: Response) {
                try { answer.complete(response.use { it.body!!.string() }) } catch (e: IOException) { answer.completeExceptionally(e) }
            }
        })
        assertTrue("the held request never reached the server", heldArrived.await(WAIT_S, TimeUnit.SECONDS))
        return answer
    }

    private fun socks() = TorRoute.Socks(tor.port)

    @Test fun `HTTP2 - a new request does not join a direct connection that is busy at the change`() {
        val client = client(Protocol.H2_PRIOR_KNOWLEDGE)
        val held = client.hold(get("/held"))

        route.set(socks())
        // On a client derived again: it shares the pool the busy connection is in.
        assertEquals("ok", client.newBuilder().build().body(get("/after")))

        assertEquals(listOf("GET /held DIRECT", "GET /after SOCKS"), wire.toList())
        assertEquals(1, tor.connections.get())
        // The request that was under way at the change keeps its answer.
        release.countDown()
        assertEquals("ok", held.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals("the old connection stayed in the pool after its last request", 1, client.connectionPool.connectionCount())
    }

    @Test fun `HTTP2 - a POST that was not sent is made again, and arrives once`() {
        val client = client(Protocol.H2_PRIOR_KNOWLEDGE)
        val held = client.hold(get("/held"))

        route.set(socks())
        assertEquals("ok", client.body(post("/after")))

        assertEquals(listOf("GET /held DIRECT", "POST /after SOCKS"), wire.toList())
        assertEquals(1, served.count { it == "POST /after" })
        release.countDown()
        held.get(WAIT_S, TimeUnit.SECONDS)
    }

    @Test fun `HTTP1 - a direct connection busy at the change is not used once it is idle again`() {
        val client = client(Protocol.HTTP_1_1)
        val held = client.hold(get("/held"))

        route.set(socks())
        assertEquals("ok", client.body(get("/first")))
        release.countDown()
        assertEquals("ok", held.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals("ok", client.body(get("/second")))

        assertEquals(listOf("GET /held DIRECT", "GET /first SOCKS", "GET /second SOCKS"), wire.toList())
    }

    @Test fun `a direct connection still being made at the change carries no request`() {
        val direct = AtomicInteger(0)
        val client = client(Protocol.HTTP_1_1) {
            eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    if (proxy == Proxy.NO_PROXY) { direct.incrementAndGet(); route.set(socks()) }
                }
            })
        }

        assertEquals("ok", client.body(post("/connecting")))

        assertEquals("the change did not fall inside a direct connect", 1, direct.get())
        assertEquals(listOf("POST /connecting SOCKS"), wire.toList())
        assertEquals(listOf("POST /connecting"), served.toList())
    }

    /** Accepts one connection and answers its first byte, or -1 if it ended without one. */
    private fun firstByteReceived(at: ServerSocket): CompletableFuture<Int> = CompletableFuture<Int>().also { first ->
        thread(isDaemon = true) {
            first.complete(try { at.accept().use { it.getInputStream().read() } } catch (_: IOException) { -1 })
        }
    }

    /** An https request whose route becomes [then] once its direct connect has begun: the first byte the host got. */
    private fun firstByteOfADirectConnectOvertakenBy(then: TorRoute): Int =
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { host ->
            val received = firstByteReceived(host)
            val client = client(Protocol.HTTP_1_1, torWaitMs = 0L) {
                eventListener(object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        if (proxy == Proxy.NO_PROXY) route.set(then)
                    }
                })
            }
            try {
                client.body(Request.Builder().url("https://127.0.0.1:${host.localPort}/").build())
                fail("no TLS is served here")
            } catch (_: IOException) {
            }
            received.get(WAIT_S, TimeUnit.SECONDS)
        }

    @Test fun `a direct connect overtaken by Tor sends no byte, the TLS greeting included, and Tor is used`() {
        assertEquals("the host was sent a byte directly", -1, firstByteOfADirectConnectOvertakenBy(socks()))
        assertTrue("the request was not made again through Tor", tor.connections.get() >= 1)
    }

    @Test fun `a direct connect overtaken by Tor starting sends no byte, the TLS greeting included`() {
        assertEquals("the host was sent a byte directly", -1, firstByteOfADirectConnectOvertakenBy(TorRoute.Blocked))
    }

    @Test fun `the address that stands in for a name while Tor is on is never dialled directly`() {
        val lookups = AtomicInteger(0)
        val client = client(Protocol.HTTP_1_1) {
            // Tor is on for the lookup alone; it is on again once the direct connect has failed.
            eventListener(object : EventListener() {
                override fun dnsStart(call: Call, domainName: String) { lookups.incrementAndGet(); route.set(socks()) }
                override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) = route.set(TorRoute.Direct)
                override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) =
                    route.set(socks())
            })
        }

        // The server is on loopback at this port, so a direct dial of the stand-in would reach it.
        assertEquals("ok", client.body(Request.Builder().url("http://wallet.invalid:${server.port}/named").build()))

        assertEquals(1, lookups.get())
        assertEquals(listOf("GET /named SOCKS"), wire.toList())
    }

    @Test fun `a request that failed unsent because the route changed is made again`() {
        val looksWhileBlocked = AtomicInteger(0)
        val client = client(Protocol.HTTP_1_1, routeNow = {
            val now = route.get()
            if (now is TorRoute.Blocked && looksWhileBlocked.incrementAndGet() >= 4) route.set(socks())
            now
        }) {
            // The lookup itself then fails, as every lookup does while Tor is starting.
            eventListener(object : EventListener() {
                override fun dnsStart(call: Call, domainName: String) = route.set(TorRoute.Blocked)
            })
        }

        assertEquals("ok", client.body(post("/lookup")))

        assertEquals(listOf("POST /lookup SOCKS"), wire.toList())
    }

    @Test fun `a request overtaken by more than one change is still made on the last route`() {
        SocksRelay().use { restarted ->
            val next = ArrayDeque(listOf(socks(), TorRoute.Socks(restarted.port)))
            val client = client(Protocol.HTTP_1_1) {
                eventListener(object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        next.removeFirstOrNull()?.let { route.set(it) }
                    }
                })
            }

            assertEquals("ok", client.body(post("/overtaken")))

            assertEquals(listOf("POST /overtaken SOCKS"), wire.toList())
            assertEquals(1, restarted.connections.get())
        }
    }

    @Test fun `a WebSocket upgrade that may have been sent is not sent again`() {
        val client = client(Protocol.HTTP_1_1)
        onServed["/ws"] = {
            route.set(socks())
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        val failed = CompletableFuture<Throwable>()
        client.newWebSocket(get("/ws"), object : WebSocketListener() {
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failed.complete(t) }
        })
        failed.get(WAIT_S, TimeUnit.SECONDS)
        assertEquals(listOf("GET /ws"), served.toList())
    }

    @Test fun `no direct connection is started after the change by a request that chose its route before it`() {
        val direct = AtomicInteger(0)
        val client = client(Protocol.HTTP_1_1) {
            // The proxy is chosen before the name is looked up, so this is a change in between.
            dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    route.set(socks())
                    return listOf(InetAddress.getByName(server.hostName))
                }
            })
            eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    if (proxy == Proxy.NO_PROXY) direct.incrementAndGet()
                }
            })
        }

        assertEquals("ok", client.body(get("/chosen")))

        assertEquals("a direct connection was started after the change", 0, direct.get())
        assertEquals(listOf("GET /chosen SOCKS"), wire.toList())
    }

    @Test fun `the reverse change - a new request does not join a Tor connection once the route is direct`() {
        route.set(socks())
        val client = client(Protocol.H2_PRIOR_KNOWLEDGE)
        val held = client.hold(get("/held"))

        // What turning Tor off does, and what the announced fallback does after Tor is lost.
        route.set(TorRoute.Blocked)
        route.set(TorRoute.Direct)
        assertEquals("ok", client.body(get("/after")))

        assertEquals(listOf("GET /held SOCKS", "GET /after DIRECT"), wire.toList())
        release.countDown()
        assertEquals("ok", held.get(WAIT_S, TimeUnit.SECONDS))
    }

    @Test fun `a new Tor port is a new route`() {
        SocksRelay().use { restarted ->
            route.set(socks())
            val client = client(Protocol.H2_PRIOR_KNOWLEDGE)
            val held = client.hold(get("/held"))

            route.set(TorRoute.Socks(restarted.port))
            assertEquals("ok", client.body(get("/after")))

            assertEquals("the request did not go through the Tor that is running", 1, restarted.connections.get())
            release.countDown()
            held.get(WAIT_S, TimeUnit.SECONDS)
        }
    }

    @Test fun `while Tor is starting a redirect is not followed on the old connection, and is once Tor connects`() {
        // Blocked from the redirect's answer on, for a few looks, then connected.
        val looksWhileBlocked = AtomicInteger(0)
        val client = client(Protocol.HTTP_1_1, routeNow = {
            val now = route.get()
            if (now is TorRoute.Blocked && looksWhileBlocked.incrementAndGet() >= 4) route.set(socks())
            now
        })
        onServed["/moved"] = {
            route.compareAndSet(TorRoute.Direct, TorRoute.Blocked)
            MockResponse().setResponseCode(302).setHeader("Location", "/target")
        }

        assertEquals("ok", client.body(get("/moved")))

        assertEquals(listOf("GET /moved DIRECT", "GET /moved SOCKS", "GET /target SOCKS"), wire.toList())
    }

    @Test fun `while Tor is starting nothing is sent on the old connection, and the wait ends as before`() {
        val client = client(Protocol.H2_PRIOR_KNOWLEDGE, torWaitMs = 0L)
        onServed["/moved"] = {
            route.set(TorRoute.Blocked)
            MockResponse().setResponseCode(302).setHeader("Location", "/target")
        }
        for (path in listOf("/moved", "/after")) {
            try {
                client.body(get(path))
                fail("$path was answered while Tor was starting")
            } catch (_: TorNotReadyException) {
            }
        }
        assertEquals(listOf("GET /moved DIRECT"), wire.toList())
    }

    @Test fun `a POST that was sent before the change is never sent again`() {
        val client = client(Protocol.HTTP_1_1)
        onServed["/post"] = {
            route.set(socks())
            MockResponse().setResponseCode(303).setHeader("Location", "/target")
        }
        try {
            client.body(post("/post"))
            fail("the redirect was followed on the earlier route's connection")
        } catch (_: IOException) {
        }
        assertEquals(listOf("POST /post"), served.toList())
        assertEquals(listOf("POST /post DIRECT"), wire.toList())
    }

    /** GUARD: with the route unchanged, a connection is used again as before. */
    @Test fun `a connection is reused while the route stays the same`() {
        for (now in listOf(TorRoute.Direct, socks())) {
            route.set(now)
            val client = client(Protocol.HTTP_1_1)
            client.body(get("/one"))
            client.body(get("/two"))
            assertEquals(1, client.connectionPool.connectionCount())
        }
        assertEquals(1, tor.connections.get())
    }

    /** A SOCKS5 proxy on loopback that connects every request to [server]. */
    private inner class SocksRelay : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val open = Collections.synchronizedList(ArrayList<Socket>())
        val connections = AtomicInteger(0)
        val port get() = socket.localPort

        init {
            thread(isDaemon = true) {
                while (true) {
                    val s = try { socket.accept() } catch (_: IOException) { break }
                    open += s
                    thread(isDaemon = true) { runCatching { relay(s) }; runCatching { s.close() } }
                }
            }
        }

        private fun relay(s: Socket) {
            val input = DataInputStream(s.getInputStream())
            val output = s.getOutputStream()
            check(input.readUnsignedByte() == 5) { "not SOCKS5" }
            input.readFully(ByteArray(input.readUnsignedByte()))
            output.write(byteArrayOf(5, 0))
            input.readFully(ByteArray(3))
            val length = when (input.readUnsignedByte()) { 1 -> 4; 3 -> input.readUnsignedByte(); else -> 16 }
            input.readFully(ByteArray(length + 2))
            connections.incrementAndGet()
            Socket(InetAddress.getByName(server.hostName), server.port).use { up ->
                open += up
                output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                thread(isDaemon = true) { runCatching { pump(up.getInputStream(), output) }; runCatching { s.close() } }
                pump(input, up.getOutputStream())
            }
        }

        private fun pump(from: InputStream, to: OutputStream) {
            val buffer = ByteArray(8192)
            while (true) {
                val n = from.read(buffer)
                if (n < 0) return
                to.write(buffer, 0, n)
                to.flush()
            }
        }

        override fun close() {
            socket.close()
            synchronized(open) { open.forEach { runCatching { it.close() } } }
        }
    }

    private companion object {
        /** A bound on a wait for something that must happen; reached only by a failing test. */
        const val WAIT_S = 20L
    }
}
