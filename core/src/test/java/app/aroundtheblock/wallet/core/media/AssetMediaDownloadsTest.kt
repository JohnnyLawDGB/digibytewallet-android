package app.aroundtheblock.wallet.core.media

import android.util.Log
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.ipfs.CidVerifier
import app.aroundtheblock.wallet.core.tor.TorNotReadyException
import app.aroundtheblock.wallet.core.tor.TorRoute
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * One tap, one download: what is asked of the server, what is refused, what is kept, and what stops it.
 * Over real sockets on loopback; what was sent is read from the server's own log.
 */
class AssetMediaDownloadsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val media = MediaTestFiles.good
    private val dagPb = MediaTestFiles.cid(media)
    private val raw = MediaTestFiles.cid(media, 0x55)
    private val route = MutableStateFlow<TorRoute>(TorRoute.Direct)
    private val state = MutableStateFlow<WalletState>(WalletState.Unlocked)
    private var torOn = false
    private var free = Long.MAX_VALUE / 2
    private var now = 1_000_000L
    private val servers = ArrayList<AutoCloseable>()
    /** What a new connection is opened on; the route in force unless a test says otherwise. */
    private var proxy: () -> Proxy = {
        when (val r = route.value) {
            is TorRoute.Socks -> Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", r.port))
            else -> Proxy.NO_PROXY
        }
    }

    @Before fun setUp() {
        AssetMediaStores.resetForTest()
        mockkStatic(Log::class)
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
    }

    @Test fun `whatever plays lets go of its file before a fetch can delete one`() = runBlocking<Unit> {
        val downloads = downloads(serving())
        val first = downloads.fetch(dagPb, Asked()) as MediaOutcome.Ready
        first.file.appendBytes(byteArrayOf(0)) // changed on disk: the next fetch deletes it
        val seen = ArrayList<Pair<MediaStop, Boolean>>()
        assertTrue(AssetMediaStores.register({ why -> seen += why to first.file.exists() }, "legacy"))
        downloads.fetch(dagPb, Asked())
        assertEquals("asked to let go, while the file was there", listOf(MediaStop.REPLACED to true), seen)
    }

    @After fun tearDown() {
        servers.forEach { it.close() }
        unmockkStatic(Log::class)
        AssetMediaStores.resetForTest()
        WipeGuard.resetForTest()
    }

    private val shared by lazy {
        OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).proxySelector(object : ProxySelector() {
            override fun select(uri: URI?) = listOf(proxy())
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }).build()
    }

    private fun server(answer: MediaServer.(String, OutputStream) -> Unit) = MediaServer(answer).also { servers += it }

    /** Declares [size] and sends [body]. */
    private fun serving(body: ByteArray = media, size: Long = body.size.toLong()) = server { method, out ->
        out.head("200 OK", "Content-Length: $size")
        if (method == "GET") out.write(body)
    }

    private fun downloads(server: MediaServer, client: OkHttpClient = shared, routes: Flow<TorRoute> = route) = AssetMediaDownloads(
        "legacy", AssetMediaFetcher(client, server.gateway, { now }),
        AssetMediaCache(tmp.root, WalletScope.legacy(false), freeBytes = { free }),
        { route.value }, routes, { torOn }, state,
    )

    private inner class Asked(val direct: Boolean = true, val size: Boolean = true, val during: suspend () -> Unit = {}) : MediaConsent {
        val questions = ArrayList<String>()
        override suspend fun directWithTorOn(): Boolean { questions += "direct"; during(); return direct }
        override suspend fun download(size: AgreedSize, route: TorRoute): Boolean { questions += "size ${size.declared}"; during(); return this.size }
    }

    private fun AssetMediaDownloads.tap(cid: String = dagPb, consent: MediaConsent = Asked()): MediaOutcome =
        runBlocking { withTimeout(20_000) { fetch(cid, consent) } }

    private fun nothingKept() = assertEquals("something was kept", emptyList<String>(), tmp.root.everything().filter { "/" in it })

    // ── what is asked, and of whom ─────────────────────────────────────────────

    @Test fun `one tap is one HEAD and one GET, and the next is none`() {
        val server = serving()
        val downloads = downloads(server)
        val asked = Asked()
        val first = downloads.tap(consent = asked) as MediaOutcome.Ready
        assertArrayEquals(media, first.file.readBytes())
        assertEquals(MediaFile(MediaContainer.MP4), first.media)
        assertEquals(listOf("HEAD /api/ipfs/$dagPb HTTP/1.1", "GET /api/ipfs/$dagPb HTTP/1.1"), server.log)
        assertEquals("the size asked about is the server's; Tor is off, so nothing about Tor", listOf("size ${media.size}"), asked.questions)
        assertTrue(server.headers.count { it == "Accept-Encoding: identity" } == 2)
        assertEquals(emptyList<String>(), server.headers.filter { it.startsWith("Cookie") || it.startsWith("Referer") })

        assertEquals(first, downloads.tap())
        assertEquals("a kept file is opened without a request", 2, server.log.size)
    }

    @Test fun `the label follows the CID, and a raw file must hash to it`() {
        val server = serving()
        val downloads = downloads(server)
        assertEquals(MediaCheck.BY_SERVER, (downloads.tap(dagPb) as MediaOutcome.Ready).check)
        assertEquals(MediaCheck.BY_FILE_ID, (downloads.tap(raw) as MediaOutcome.Ready).check)
        val sha512 = MediaTestFiles.cid(media, 0x55, function = 0x13)
        assertEquals(MediaCheck.BY_FILE_ID, (downloads.tap(sha512) as MediaOutcome.Ready).check)
    }

    @Test fun `a file that does not hash to its raw CID is deleted, and not asked for again`() {
        val server = serving()
        assertEquals(MediaOutcome.WrongFile, downloads(server).tap(MediaTestFiles.cid("another".toByteArray(), 0x55)))
        assertEquals(listOf("HEAD", "GET"), server.methods)
        nothingKept()
    }

    @Test fun `a CID that cannot be checked, and what is not a CID, ask for nothing`() {
        val server = serving()
        val downloads = downloads(server)
        for (cid in listOf(MediaTestFiles.cid(media, 0x71), MediaTestFiles.cid(media, 0x55, function = 0), "null", "ipfs://$dagPb", "$dagPb/x.mp4", "https://example.com/a.mp4")) {
            assertEquals(cid, MediaOutcome.CannotCheck, downloads.tap(cid))
        }
        assertEquals(emptyList<String>(), server.log)
    }

    @Test fun `a redirect is a failed fetch, on the HEAD and on the GET`() {
        val elsewhere = serving()
        for (redirected in listOf("HEAD", "GET")) {
            val server = server { method, out ->
                if (method == redirected) out.head("302 Found", "Location: http://127.0.0.1:${elsewhere.port}/x", "Content-Length: 0")
                else out.head("200 OK", "Content-Length: ${media.size}")
            }
            assertEquals(MediaOutcome.Failed, downloads(server).tap())
        }
        assertEquals("the redirect was followed", emptyList<String>(), elsewhere.log)
        nothingKept()
    }

    @Test fun `the client is the shared one, but for redirects`() {
        val client = AssetMediaFetcher(shared).client
        assertSame(shared.proxySelector, client.proxySelector)
        assertSame(shared.dns, client.dns)
        assertSame(shared.certificatePinner, client.certificatePinner)
        assertSame(shared.connectionPool, client.connectionPool)
        assertSame(shared.hostnameVerifier, client.hostnameVerifier)
        assertFalse(client.followRedirects || client.followSslRedirects)
    }

    // ── size ───────────────────────────────────────────────────────────────────

    @Test fun `a file over 32 MiB is refused unread, on the HEAD and on the GET`() {
        for (size in listOf(AssetMediaFetcher.MAX_BYTES + 1, 40L shl 20, Long.MAX_VALUE)) {
            val server = serving(size = size)
            assertEquals(MediaOutcome.TooLarge(size), downloads(server).tap())
            assertEquals(listOf("HEAD"), server.methods)
        }
        val enormous = server { _, out -> out.head("200 OK", "Content-Length: 99999999999999999999999") }
        assertTrue(downloads(enormous).tap() is MediaOutcome.TooLarge)
        val silent = server { method, out -> if (method == "HEAD") out.head("200 OK") else out.head("200 OK", "Content-Length: ${40L shl 20}") }
        assertEquals(MediaOutcome.TooLarge(40L shl 20), downloads(silent).tap())
        nothingKept()
    }

    @Test fun `a file of exactly 32 MiB is kept`() {
        val file = MediaTestFiles.cat(media, MediaTestFiles.box("free", ByteArray((AssetMediaFetcher.MAX_BYTES - media.size - 8).toInt())))
        assertEquals(AssetMediaFetcher.MAX_BYTES, file.size.toLong())
        assertTrue(downloads(serving(file)).tap() is MediaOutcome.Ready)
    }

    /** Sends for as long as it is read; answers how much the other side took before it hung up. */
    private fun flooding(vararg getHeaders: String, headSize: Long?): Pair<MediaServer, CompletableDeferred<Long>> {
        val sent = CompletableDeferred<Long>()
        return server { method, out ->
            if (method == "HEAD") out.head("200 OK", *listOfNotNull(headSize?.let { "Content-Length: $it" }).toTypedArray())
            else {
                out.head("200 OK", *getHeaders)
                val chunk = ByteArray(8_192)
                var total = 0L
                try { while (total < 80L shl 20) { out.write(chunk); total += chunk.size } } catch (_: IOException) {}
                sent.complete(total)
                throw IOException("done")
            }
        } to sent
    }

    @Test fun `a server that declares 1 MB and sends 40 MB is stopped, and nothing is kept`() = runBlocking {
        val (server, sent) = flooding(headSize = 1 shl 20)
        var most = 0L
        val outcome = withTimeout(20_000) { downloads(server).fetch(dagPb, Asked()) { most = it } }
        assertEquals(MediaOutcome.LargerThanSaid, outcome)
        assertTrue("$most bytes taken of 1 MB agreed to", most <= 1 shl 20)
        assertTrue("the connection stayed open: ${sent.await()} bytes sent", sent.await() < 40L shl 20)
        nothingKept()
    }

    @Test fun `with no size declared the file stops at 32 MiB plus one byte`() = runBlocking {
        val (server, _) = flooding(headSize = null)
        val asked = Asked()
        var most = 0L
        assertEquals(MediaOutcome.TooLarge(null), withTimeout(20_000) { downloads(server).fetch(dagPb, asked) { most = it } })
        assertEquals("the user is told of no size", listOf("size null"), asked.questions)
        assertTrue("$most", most <= AssetMediaFetcher.MAX_BYTES)
        nothingKept()
    }

    @Test fun `a GET that declares another size than the HEAD is refused unread`() = runBlocking {
        for ((get, outcome) in listOf(media.size + 1L to MediaOutcome.LargerThanSaid, media.size - 1L to MediaOutcome.Failed)) {
            val server = server { method, out -> out.head("200 OK", "Content-Length: ${if (method == "HEAD") media.size.toLong() else get}"); if (method == "GET") out.write(media) }
            var most = 0L
            assertEquals(outcome, withTimeout(20_000) { downloads(server).fetch(dagPb, Asked()) { most = it } })
            assertEquals("bytes were taken", 0L, most)
        }
        nothingKept()
    }

    @Test fun `a cut answer is not the file`() {
        val short = server { method, out -> out.head("200 OK", "Content-Length: ${media.size}"); if (method == "GET") { out.write(media, 0, 50); out.flush(); throw IOException() } }
        assertEquals(MediaOutcome.Failed, downloads(short).tap())
        // Declared by the HEAD only; the GET just ends.
        val ends = server { method, out -> if (method == "HEAD") out.head("200 OK", "Content-Length: ${media.size}") else { out.head("200 OK"); out.write(media, 0, media.size - 9); out.flush(); throw IOException() } }
        assertEquals(MediaOutcome.Failed, downloads(ends).tap())
        // No size anywhere, and no marked end: it may have been cut.
        val unmarked = server { method, out -> out.head("200 OK"); if (method == "GET") { out.write(media); out.flush(); throw IOException() } }
        assertEquals(MediaOutcome.Failed, downloads(unmarked).tap())
        nothingKept()
        // No size, and the end is marked.
        val chunked = server { method, out ->
            if (method == "HEAD") out.head("200 OK")
            else { out.head("200 OK", "Transfer-Encoding: chunked"); out.write("${media.size.toString(16)}\r\n".toByteArray()); out.write(media); out.write("\r\n0\r\n\r\n".toByteArray()) }
        }
        assertTrue(downloads(chunked).tap() is MediaOutcome.Ready)
    }

    @Test fun `an encoded answer and a length that is no number are refused`() {
        for (header in listOf("Content-Encoding: gzip", "Content-Encoding: br", "Content-Length: -1", "Content-Length: 1e3", "Content-Length: 5\r\nContent-Length: 6")) {
            for (on in listOf("HEAD", "GET")) {
                val server = server { method, out ->
                    if (method == on) { out.head("200 OK", header); throw IOException() } else out.head("200 OK", "Content-Length: ${media.size}")
                }
                assertEquals("$header on $on", MediaOutcome.Failed, downloads(server).tap())
            }
        }
        nothingKept()
    }

    @Test fun `what is not media is deleted`() {
        for (body in listOf("<!doctype html><p>hello".toByteArray(), MediaTestFiles.ftyp("heic"), MediaTestFiles.id3(200 shl 20, 500))) {
            assertEquals(MediaOutcome.NotMedia, downloads(serving(body)).tap())
        }
        assertEquals("an empty file is not downloaded", MediaOutcome.NotMedia, downloads(serving(ByteArray(0))).tap())
        nothingKept()
    }

    @Test fun `a download the memory is short for is given up, and not the app`() = runBlocking {
        val downloads = downloads(serving())
        assertEquals(MediaOutcome.Failed, withTimeout(20_000) { downloads.fetch(dagPb, Asked()) { throw OutOfMemoryError() } })
        nothingKept()
        assertTrue("the next tap is served", downloads.fetch(dagPb, Asked()) is MediaOutcome.Ready)
    }

    @Test fun `a kept file the memory is short for is not fetched again, and not lost`() = runBlocking {
        val server = serving()
        var short = false
        val verifier = spyk(CidVerifier())
        every { verifier.codec(any()) } answers { if (short) throw OutOfMemoryError() else callOriginal() }
        val downloads = AssetMediaDownloads(
            "legacy", AssetMediaFetcher(shared, server.gateway, { now }),
            AssetMediaCache(tmp.root, WalletScope.legacy(false), freeBytes = { free }, verifier = verifier), { route.value }, route, { torOn }, state,
        )
        val first = downloads.fetch(dagPb, Asked())
        assertTrue("precondition: $first", first is MediaOutcome.Ready)
        short = true
        assertEquals(MediaOutcome.Failed, downloads.fetch(dagPb, Asked()))
        short = false
        assertEquals(first, downloads.fetch(dagPb, Asked()))
        assertEquals("one download in all", listOf("HEAD", "GET"), server.methods)
    }

    @Test fun `media this wallet does not play says why, and is deleted`() {
        val hevc = javaClass.getResourceAsStream("/media/hevc.mp4")!!.readBytes()
        val locked = javaClass.getResourceAsStream("/media/protected.mp4")!!.readBytes()
        val long = MediaTestFiles.mp4(MediaTestFiles.mvhd(1, 1_801), MediaTestFiles.trak())
        assertEquals(listOf(MediaOutcome.FormatNotPlayed, MediaOutcome.Protected, MediaOutcome.TooLong), listOf(hevc, locked, long).map { downloads(serving(it)).tap() })
        nothingKept()
    }

    // ── failures, and what is remembered ───────────────────────────────────────

    @Test fun `a failure makes no second request`() {
        val answers = listOf<(OutputStream) -> Unit>(
            { it.head("500 Oops", "Content-Length: 0") }, { throw IOException() },
            // OkHttp repeats these two by itself.
            { it.head("503 Busy", "Retry-After: 0", "Content-Length: 0") }, { it.head("408 Timeout", "Content-Length: 0") },
            { it.head("206 Partial Content", "Content-Length: ${media.size}"); it.write(media) },
        )
        for ((i, answer) in answers.withIndex()) for (failing in listOf("HEAD", "GET")) {
            val server = server { method, out -> if (method == failing) answer(out) else out.head("200 OK", "Content-Length: ${media.size}") }
            assertEquals("$i $failing", MediaOutcome.Failed, downloads(server).tap())
            assertEquals("$i", if (failing == "HEAD") listOf("HEAD") else listOf("HEAD", "GET"), server.methods)
        }
        nothingKept()
    }

    @Test fun `a 404 and a 400 are remembered, with the time they end`() {
        for (status in listOf("404 Not Found", "400 Bad Request")) {
            var there = false
            val server = server { method, out ->
                if (!there) out.head(status, "Content-Length: 0") else { out.head("200 OK", "Content-Length: ${media.size}"); if (method == "GET") out.write(media) }
            }
            val downloads = downloads(server)
            assertNull(downloads.askAgainAt(dagPb))
            val until = now + 10 * 60_000
            assertEquals(MediaOutcome.NotHere(until), downloads.tap())
            now += 60_000
            assertEquals("the same time, and no request", MediaOutcome.NotHere(until), downloads.tap())
            assertEquals(until, downloads.askAgainAt(dagPb))
            assertEquals(1, server.log.size)
            now = until
            there = true
            assertTrue(downloads.tap() is MediaOutcome.Ready)
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
        }
    }

    @Test fun `429 and 503 are not remembered`() {
        val server = server { _, out -> out.head(if (log.size == 1) "503 Down" else "429 Busy", "Retry-After: ${if (log.size == 2) "120" else "999999999"}", "Content-Length: 0") }
        val downloads = downloads(server)
        assertEquals(MediaOutcome.Failed, downloads.tap())
        assertEquals(MediaOutcome.Busy(120_000), downloads.tap())
        assertEquals("a server cannot ask for years", MediaOutcome.Busy(3_600_000), downloads.tap())
        assertNull(downloads.askAgainAt(dagPb))
    }

    @Test fun `without room on the disk nothing is asked`() {
        val server = serving()
        free = AssetMediaCache.FREE_FLOOR - 1
        assertEquals(MediaOutcome.NoSpace, downloads(server).tap())
        assertEquals(emptyList<String>(), server.log)
        free = AssetMediaCache.FREE_FLOOR + media.size - 1
        assertEquals("room for the wallet, none for the file", MediaOutcome.NoSpace, downloads(server).tap())
        assertEquals(listOf("HEAD"), server.methods)
    }

    // ── consent and Tor ────────────────────────────────────────────────────────

    @Test fun `with Tor on and a direct route nothing is sent before the user agrees`() {
        torOn = true
        val server = serving()
        val downloads = downloads(server)
        assertEquals(MediaOutcome.Declined, downloads.tap(consent = Asked(direct = false)))
        assertEquals("sent before the answer", emptyList<String>(), server.log)
        val agreed = Asked()
        assertTrue(downloads.tap(consent = agreed) is MediaOutcome.Ready)
        assertEquals(listOf("direct", "size ${media.size}"), agreed.questions)
        downloads.tap(raw, agreed)
        assertEquals("every tap asks", 2, agreed.questions.count { it == "direct" })
    }

    @Test fun `no to the size sends no GET`() {
        val server = serving()
        assertEquals(MediaOutcome.Declined, downloads(server).tap(consent = Asked(size = false)))
        assertEquals(listOf("HEAD"), server.methods)
        nothingKept()
    }

    @Test fun `while Tor is not connected nothing is sent`() {
        route.value = TorRoute.Blocked
        val server = serving()
        assertEquals(MediaOutcome.WaitingForTor, downloads(server).tap())
        route.value = TorRoute.Direct
        val waiting = shared.newBuilder().addInterceptor { throw TorNotReadyException("not yet") }.build()
        assertEquals(MediaOutcome.WaitingForTor, downloads(server, waiting).tap())
        assertEquals(emptyList<String>(), server.log)
    }

    @Test fun `a route change between the answer and the GET means no GET`() {
        val server = serving()
        // The flow says nothing, so what refuses is the look just before the request.
        val outcome = downloads(server, routes = flowOf(TorRoute.Direct)).tap(consent = Asked(during = { route.value = TorRoute.Socks(9_050) }))
        assertEquals(MediaOutcome.Stopped(MediaStop.ROUTE_CHANGED), outcome)
        assertEquals(listOf("HEAD"), server.methods)
        nothingKept()
    }

    /** Speaks just enough SOCKS5 to be used as a proxy, then serves; [heard] is every byte that came after. */
    private inner class Socks(private val answer: MediaServer) : AutoCloseable {
        val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val heard = ConcurrentLinkedQueue<Byte>()
        val connected = CountDownLatch(1)
        init {
            servers += this
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val s = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        runCatching {
                            val input = s.getInputStream()
                            input.skipFully(1); input.skipFully(input.read())
                            s.getOutputStream().write(byteArrayOf(5, 0))
                            input.skipFully(3)
                            when (input.read()) { 1 -> input.skipFully(4); 3 -> input.skipFully(input.read()); else -> input.skipFully(16) }
                            input.skipFully(2)
                            s.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                            connected.countDown()
                            answer.serve(object : InputStream() {
                                override fun read() = input.read().also { if (it >= 0) heard += it.toByte() }
                            }, s.getOutputStream())
                        }
                    }
                }
            }
        }
        private fun InputStream.skipFully(n: Int) = repeat(n) { check(read() >= 0) }
        override fun close() = socket.close()
    }

    @Test fun `over Tor the file comes through the proxy`() {
        val server = serving()
        route.value = TorRoute.Socks(Socks(server).socket.localPort)
        assertTrue(downloads(server).tap() is MediaOutcome.Ready)
        assertEquals(listOf("HEAD", "GET"), server.methods)
    }

    @Test fun `a request is not written to a connection opened on another route`() {
        val server = serving()
        val socks = Socks(server)
        // Agreed: direct. The connection this client opens goes to a proxy all the same.
        proxy = { Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socks.socket.localPort)) }
        assertEquals(MediaOutcome.Stopped(MediaStop.ROUTE_CHANGED), downloads(server).tap())
        assertTrue("precondition: the connection was opened", socks.connected.await(5, TimeUnit.SECONDS))
        assertEquals("bytes were written on the wrong route", 0, socks.heard.size)

        // Agreed: another proxy port.
        route.value = TorRoute.Socks(1)
        assertEquals(MediaOutcome.Stopped(MediaStop.ROUTE_CHANGED), downloads(server).tap())
        // Agreed: through Tor. The connection is direct.
        proxy = { Proxy.NO_PROXY }
        assertEquals(MediaOutcome.Stopped(MediaStop.ROUTE_CHANGED), downloads(server).tap())
        assertEquals(emptyList<String>(), server.log)
    }

    // ── stops ──────────────────────────────────────────────────────────────────

    /** Sends a file a little at a time and never to its end; [hungUp] when the other side has closed. */
    private fun trickling(hungUp: CompletableDeferred<Unit>) = server { method, out ->
        out.head("200 OK", "Content-Length: ${1 shl 20}")
        if (method == "GET") try { while (true) { out.write(ByteArray(64)); out.flush(); Thread.sleep(20) } } catch (e: IOException) { hungUp.complete(Unit); throw e }
    }

    private fun stopsMidway(expected: MediaStop, stop: (AssetMediaDownloads) -> Unit) {
        AssetMediaStores.resetForTest()
        route.value = TorRoute.Direct
        state.value = WalletState.Unlocked
        val hungUp = CompletableDeferred<Unit>()
        val downloads = downloads(trickling(hungUp))
        runBlocking {
            withTimeout(20_000) {
                val started = CompletableDeferred<Unit>()
                val result = async(Dispatchers.Default) { downloads.fetch(dagPb, Asked()) { started.complete(Unit) } }
                started.await()
                assertEquals("precondition: a file is being written", listOf("asset_media/$dagPb.part"), tmp.root.everything().filter { "/" in it })
                stop(downloads)
                assertEquals(MediaOutcome.Stopped(expected), result.await())
                hungUp.await()
            }
        }
        nothingKept()
    }

    @Test fun `a route change stops the download`() = stopsMidway(MediaStop.ROUTE_CHANGED) { route.value = TorRoute.Socks(9_050) }
    @Test fun `Tor dropping stops the download`() = stopsMidway(MediaStop.ROUTE_CHANGED) { route.value = TorRoute.Blocked }
    @Test fun `a lock stops the download`() = stopsMidway(MediaStop.LOCKED) { state.value = WalletState.Locked }
    @Test fun `a wipe stops the download, and has waited for it`() = stopsMidway(MediaStop.CLOSED) { it.stopForWipe(); nothingKept() }
    @Test fun `each asked-for stop stops the download`() {
        for (why in listOf(MediaStop.BACKGROUND, MediaStop.CANCELLED, MediaStop.WALLET_SWITCH)) stopsMidway(why) { it.stop(why) }
    }

    @Test fun `leaving the screen stops the download`() = runBlocking {
        val hungUp = CompletableDeferred<Unit>()
        val downloads = downloads(trickling(hungUp))
        withTimeout(20_000) {
            val started = CompletableDeferred<Unit>()
            val screen = launch(Dispatchers.Default) { downloads.fetch(dagPb, Asked()) { started.complete(Unit) } }
            started.await()
            screen.cancel()
            hungUp.await()
            screen.join()
        }
        nothingKept()
    }

    @Test fun `another tap replaces the download`() = runBlocking {
        val hungUp = CompletableDeferred<Unit>()
        val downloads = downloads(trickling(hungUp))
        withTimeout(20_000) {
            val started = CompletableDeferred<Unit>()
            val first = async(Dispatchers.Default) { downloads.fetch(dagPb, Asked()) { started.complete(Unit) } }
            started.await()
            assertEquals(MediaOutcome.Declined, downloads.fetch(raw, Asked(size = false)))
            assertEquals(MediaOutcome.Stopped(MediaStop.REPLACED), first.await())
        }
        nothingKept()
    }

    /** The first download's writer is held, so the second tap has not had its turn when it is stopped. */
    private fun stopsWaiting(expected: MediaStop, stop: suspend (AssetMediaDownloads) -> Unit) = runBlocking {
        val server = trickling(CompletableDeferred())
        val downloads = downloads(server)
        val held = CountDownLatch(1)
        withTimeout(20_000) {
            val started = CompletableDeferred<Unit>()
            val first = async(Dispatchers.Default) { downloads.fetch(dagPb, Asked()) { started.complete(Unit); held.await() } }
            started.await()
            val asked = Asked()
            val second = async(start = CoroutineStart.UNDISPATCHED) { downloads.fetch(raw, asked) }
            val stopping = launch(Dispatchers.Default) { stop(downloads) }
            Thread.sleep(200)
            held.countDown()
            stopping.join()
            assertEquals(MediaOutcome.Stopped(expected), second.await())
            assertEquals(MediaOutcome.Stopped(MediaStop.REPLACED), first.await())
            assertEquals("the stopped tap went on", listOf("HEAD", "GET") to emptyList<String>(), server.methods to asked.questions)
        }
        nothingKept()
    }

    @Test fun `a stop reaches a tap that waits for the one before it`() = stopsWaiting(MediaStop.BACKGROUND) { it.stop(MediaStop.BACKGROUND) }
    @Test fun `a wipe reaches a tap that waits, and has waited for the writer before it`() = stopsWaiting(MediaStop.CLOSED) { it.stopForWipe(); nothingKept() }

    @Test fun `each request has its own time limit, and only a refused one is cut off`() {
        val limits = ConcurrentLinkedQueue<Pair<String, Long>>()
        val cancelled = ConcurrentLinkedQueue<String>()
        val watched = shared.newBuilder()
            .addInterceptor { limits += it.request().method to TimeUnit.NANOSECONDS.toSeconds(it.call().timeout().timeoutNanos()); it.proceed(it.request()) }
            .eventListener(object : EventListener() { override fun canceled(call: Call) { cancelled += call.request().method } })
            .build()
        assertTrue(downloads(serving(), watched).tap() is MediaOutcome.Ready)
        assertEquals(listOf("HEAD" to 45L, "GET" to 600L), limits.toList())
        assertEquals(emptyList<String>(), cancelled.toList())

        val other = server { method, out -> out.head("200 OK", "Content-Length: ${if (method == "HEAD") 100 else 200}") }
        assertEquals(MediaOutcome.LargerThanSaid, downloads(other, watched).tap(raw))
        assertEquals("a refused answer is not read on", listOf("GET"), cancelled.toList())
    }

    @Test fun `a stop withdraws a question still on the screen`() {
        val server = serving()
        val downloads = downloads(server)
        val outcome = downloads.tap(consent = Asked(during = { state.value = WalletState.Locked; awaitCancellation() }))
        assertEquals(MediaOutcome.Stopped(MediaStop.LOCKED), outcome)
        assertEquals(listOf("HEAD"), server.methods)
    }

    @Test fun `a locked wallet asks for nothing and opens nothing`() {
        val server = serving()
        val downloads = downloads(server)
        assertTrue(downloads.tap() is MediaOutcome.Ready)
        state.value = WalletState.Locked
        assertEquals(MediaOutcome.Stopped(MediaStop.LOCKED), downloads.tap())
        assertEquals(MediaOutcome.Stopped(MediaStop.LOCKED), downloads.tap(raw))
        assertEquals(2, server.log.size)
    }

    @Test fun `after a wipe has stopped it nothing is written again`() {
        val server = serving()
        val downloads = downloads(server)
        downloads.stopForWipe()
        assertEquals(MediaOutcome.Stopped(MediaStop.CLOSED), downloads.tap())
        assertEquals(emptyList<String>(), tmp.root.everything())
        assertEquals("nor asked for", emptyList<String>(), server.log)
    }
}
