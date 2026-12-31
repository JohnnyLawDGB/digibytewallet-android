package app.aroundtheblock.wallet.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import app.aroundtheblock.wallet.core.network.CompromisedKeys
import app.aroundtheblock.wallet.core.network.DigiScopePins
import app.aroundtheblock.wallet.core.tor.TorManager
import app.aroundtheblock.wallet.core.tor.TorNotReadyException
import app.aroundtheblock.wallet.core.tor.TorRoute
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.internal.connection.RealConnection
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProtocolException
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import javax.net.SocketFactory

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    /** How long a request made while Tor is on but not yet connected waits for it before failing. */
    internal const val TOR_WAIT_MS = 30_000L

    /**
     * The route for a request while Tor is on and not connected: a SOCKS proxy on loopback port 0.
     * Nothing can listen on port 0, so the connect is refused on the device and the request goes
     * nowhere. Only reached if Tor drops between [TorWaitInterceptor]'s check and the connect.
     */
    private val UNROUTABLE = Proxy(Proxy.Type.SOCKS, InetSocketAddress(InetAddress.getLoopbackAddress(), 0))

    /**
     * What a name looks up to while Tor is on: a stand-in, since the proxy is given the name itself.
     * [DirectSocketFactory] knows this one object and never dials it, should the route have been
     * direct on both sides of the lookup.
     */
    private val UNRESOLVED: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    /**
     * The proxy a connection must have been opened with to be on [route]. The one copy: new
     * connections are opened with it, and [RouteCheckInterceptor] compares an open one with it.
     */
    private fun proxyFor(route: TorRoute): Proxy = when (route) {
        is TorRoute.Socks -> Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", route.port))
        TorRoute.Direct -> Proxy.NO_PROXY
        TorRoute.Blocked -> UNROUTABLE
    }

    /** Where an app-made connection may go right now, from the user's Tor setting and Tor's state. */
    fun torRoute(torManager: TorManager): TorRoute = torManager.route()

    @Provides
    @Singleton
    fun provideOkHttpClient(torManager: TorManager): OkHttpClient = buildSharedClient({ torRoute(torManager) })

    /**
     * The ONE client the app's HTTP and WebSocket traffic is made on; every other client is derived
     * from it with `newBuilder()`, which keeps everything set here.
     *
     * Routing ([TorRoute]): Tor connected → its SOCKS proxy; the user's Tor setting off → direct;
     * Tor on and not connected → the request WAITS for Tor ([TorWaitInterceptor]) and then fails
     * with [TorNotReadyException] — it is never sent direct. The one way to direct with the setting
     * on is the clearnet fallback, which SyncService takes only after raising the "Tor unavailable"
     * banner ([TorManager.announceClearnetFallback]).
     *
     * A change of route (TOR-POOL-REUSE): no HTTP request is written to a connection opened on an
     * earlier route, whatever that connection was doing at the change. [RouteCheckInterceptor] looks
     * at the connection itself just before the request is written, and [DirectSocketFactory] starts
     * no direct connection unless the route is direct. A request refused by either is made again on
     * a new connection ([TorWaitInterceptor]). A request already written at the change is left to
     * finish: its content has gone, and cutting it would leave the caller of a POST not knowing
     * whether it was carried out. OkHttp runs no network interceptor for a WebSocket's upgrade:
     * HubWebSocket opens each on a connection of its own and closes it when the route changes.
     *
     * Pins: the DigiScope pins ([DigiScopePins]) are set here, so every connection to that host is
     * pinned whichever client makes it — the Hub WebSocket, the IPFS gateway list, the Digi-ID
     * callback, Coil, the reconcile client. OkHttp checks a pinner only for hosts it holds pins
     * for; every other host gets ordinary TLS validation.
     *
     * Compromised keys: [CompromisedKeys.hostnameVerifier] refuses a server holding one of them before
     * anything is sent, on every host and for the WebSocket too. A derived client must not set its own.
     */
    internal fun buildSharedClient(route: () -> TorRoute, torWaitMs: Long = TOR_WAIT_MS): OkHttpClient {
        val torProxySelector = object : ProxySelector() {
            // Never an empty list: OkHttp reads an empty answer as "go direct".
            override fun select(uri: URI?): List<Proxy> = listOf(proxyFor(route()))

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) {
                // No-op: OkHttp retries or surfaces the error normally.
            }
        }

        // Name lookups. Through a SOCKS proxy OkHttp hands the host name to the proxy unresolved
        // (Tor resolves it at the exit), so no local lookup happens; this Dns makes sure none can
        // happen by any other path either. Tor's SafeSocks is OFF (TorManager: the C core dials
        // peers by IP), so Tor itself would not refuse a request whose name was resolved locally —
        // keeping lookups off the device's resolver while Tor is on is done here.
        val torDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (route()) {
                // Not used for the connection (the name goes to the proxy); no lookup is made.
                is TorRoute.Socks -> listOf(UNRESOLVED)
                TorRoute.Direct -> Dns.SYSTEM.lookup(hostname)
                TorRoute.Blocked -> throw UnknownHostException("Tor is on and not connected yet: no local lookup of $hostname")
            }
        }

        // Owned here so a change of route can close idle connections made on the other one. That is
        // housekeeping: what keeps a request off such a connection is RouteCheckInterceptor.
        val pool = ConnectionPool()

        return OkHttpClient.Builder()
            .addInterceptor(TorWaitInterceptor(route, pool, torWaitMs))
            .addNetworkInterceptor(RouteCheckInterceptor(route))
            .socketFactory(DirectSocketFactory(route))
            .connectionPool(pool)
            .proxySelector(torProxySelector)
            .dns(torDns)
            .certificatePinner(DigiScopePins.certificatePinner())
            .hostnameVerifier(CompromisedKeys.hostnameVerifier)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            // WHOLE-CALL bound. connect/read/write are PER-PHASE and per-attempt: with
            // retries, redirects and a slow-but-not-dead peer a single call can exceed all
            // three and run effectively unbounded. That is load-bearing here because the
            // seeder fetch runs inside the 0-peer recovery path, and a hang there used to
            // wedge the recovery watchdog outright (Note 8, 2026-08-02: 47 minutes of
            // silence after "reviving recovery"). It also bounds a wait for Tor.
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Holds a request while the user's Tor setting is on and Tor is not connected, so it is never
     * sent outside Tor. It goes ahead as soon as Tor connects (or the clearnet fallback has been
     * announced, or the user turns Tor off); after [waitMs], or when the call is cancelled or hits
     * its call timeout, it fails with [TorNotReadyException] / an IOException, which every caller
     * already treats as a network failure.
     *
     * It also makes a request again when the route changed under it (TOR-POOL-REUSE): one that was
     * not written to any connection is simply made again, on the route now in force. One that was
     * (a redirect followed after the change) is made again only if it is a GET or HEAD; any other
     * fails, since it may have been carried out.
     */
    internal class TorWaitInterceptor(
        private val route: () -> TorRoute,
        private val pool: ConnectionPool,
        private val waitMs: Long,
        private val pollMs: Long = 250L,
    ) : Interceptor {
        @Volatile private var lastRoute: TorRoute? = null

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            // RouteCheckInterceptor does not run for a WebSocket's upgrade, so whether one was sent
            // is not known here: it is made once, and its owner retries.
            if (request.header("Upgrade").equals("websocket", ignoreCase = true)) {
                awaitRoute(chain)
                return chain.proceed(request)
            }
            var tries = 0
            while (true) {
                val startedOn = awaitRoute(chain)
                val attempt = Attempt()
                try {
                    return chain.proceed(request.newBuilder().tag(Attempt::class.java, attempt).build())
                } catch (e: IOException) {
                    val refused = e is RouteChangedException
                    val again = if (attempt.written) {
                        refused && (request.method == "GET" || request.method == "HEAD")
                    } else {
                        refused || route() != startedOn
                    }
                    if (!again || ++tries >= MAX_TRIES || chain.call().isCanceled()) throw e
                }
            }
        }

        /** Waits while the route is Blocked, then answers the route; throws when the wait is over. */
        private fun awaitRoute(chain: Interceptor.Chain): TorRoute {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
            var now = look()
            while (now is TorRoute.Blocked) {
                if (chain.call().isCanceled()) throw IOException("Canceled while waiting for Tor")
                if (System.nanoTime() - deadline >= 0) {
                    throw TorNotReadyException("Tor is on and not connected yet; the request was not sent")
                }
                try {
                    Thread.sleep(pollMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Interrupted while waiting for Tor")
                }
                now = look()
            }
            return now
        }

        /** The route now; idle connections are closed when it is not the one last seen. */
        private fun look(): TorRoute {
            val now = route()
            val previous = lastRoute
            lastRoute = now
            if (previous != null && previous != now) pool.evictAll()
            return now
        }
    }

    /** How often one request is made in all when the route keeps changing under it. */
    private const val MAX_TRIES = 8

    /** One pass of a request through the client; carried as a tag, which redirects keep. */
    private class Attempt {
        /** True once the request, or one it was redirected from, may have been written. */
        @Volatile var written = false
    }

    /**
     * The route changed before the request was written. A ProtocolException because OkHttp never
     * retries those itself: it would go on to the next address of the route chosen before the change.
     */
    private class RouteChangedException : ProtocolException("The route changed; the request was not sent on the earlier one")

    /**
     * Refuses to write a request to a connection that was not opened on the route now in force, and
     * retires that connection: it takes no new request, and closes when the last one on it ends.
     */
    private class RouteCheckInterceptor(private val route: () -> TorRoute) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val connection = chain.connection()
            if (connection?.route()?.proxy != proxyFor(route())) {
                // OkHttp has no public way to say "no new requests on this one" that spares the
                // requests already on it. The field is guarded by the connection's own lock.
                if (connection is RealConnection) synchronized(connection) { connection.noNewExchanges = true }
                throw RouteChangedException()
            }
            chain.request().tag(Attempt::class.java)?.written = true
            return chain.proceed(chain.request())
        }
    }

    /**
     * Makes the sockets for direct connections (OkHttp makes a SOCKS connection's itself), and only
     * while the route is direct: a request that chose its route before a change opens nothing after it.
     */
    private class DirectSocketFactory(private val route: () -> TorRoute) : SocketFactory() {
        override fun createSocket(): Socket {
            if (route() != TorRoute.Direct) throw RouteChangedException()
            return DirectSocket(route)
        }

        // OkHttp uses only the one above. These connect as they are made, through the same socket.
        override fun createSocket(host: String?, port: Int): Socket =
            createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            createSocket().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }
        override fun createSocket(host: InetAddress?, port: Int): Socket =
            createSocket().apply { connect(InetSocketAddress(host, port)) }
        override fun createSocket(host: InetAddress?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            createSocket().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }
    }

    /**
     * A direct connection's socket. The route is looked at again once it is connected, so a change
     * during the connect ends it before the TLS greeting, which names the host, is written.
     */
    private class DirectSocket(private val route: () -> TorRoute) : Socket() {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            if ((endpoint as? InetSocketAddress)?.address === UNRESOLVED) refuse()
            super.connect(endpoint, timeout)
            if (route() != TorRoute.Direct) refuse()
        }

        private fun refuse(): Nothing {
            close()
            throw RouteChangedException()
        }
    }
}
