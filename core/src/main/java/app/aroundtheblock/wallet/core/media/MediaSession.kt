package app.aroundtheblock.wallet.core.media

import app.aroundtheblock.wallet.core.tor.TorRoute
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The route is not the one the user agreed to. A ProtocolException, because OkHttp never retries those by itself. */
internal class AgreedRouteGone : ProtocolException("the route is no longer the one agreed to; not sent")

/**
 * One tap's download: the route it was agreed on, the call it is making, and whether it has been stopped.
 * A stop is final, cancels the call and ends a question that is still on the screen.
 */
internal class MediaSession(val route: TorRoute, private val routeNow: () -> TorRoute) {
    private var why: MediaStop? = null
    private var over = false
    private var call: Call? = null
    private var writer: CountDownLatch? = null

    /** Completed by the first [stop]. */
    val stopped = CompletableDeferred<MediaStop>()

    @Synchronized fun whyStopped(): MediaStop? = why

    /** Does not wait. The writer deletes its own file. */
    fun stop(reason: MediaStop) {
        val running = synchronized(this) {
            if (over || why != null) return
            why = reason
            call
        }
        stopped.complete(reason)
        running?.cancel()
    }

    @Synchronized fun finish() { over = true }

    fun onAgreedRoute(): Boolean = routeNow() == route

    /** [request], held to this session by [Gate]. One request is bound for one call. */
    fun bind(request: Request.Builder): Request = request.tag(Binding::class.java, Binding(this)).build()

    /** Makes [made], unless this session has been stopped, and is what a stop cancels while it runs. */
    fun <T> exchange(made: Call, timeoutMs: Long, read: (Response) -> T): T {
        made.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        synchronized(this) {
            if (why != null) throw IOException("stopped")
            call = made
        }
        return made.execute().use { response ->
            var taken = false
            try {
                read(response).also { taken = true }
            } finally {
                // Closing an unread body reads on for a moment, to keep the connection. Nothing more is taken of a refused one.
                if (!taken) made.cancel()
            }
        }
    }

    /** Runs [write] so that [awaitWriter] waits for it. */
    fun <T> writing(write: () -> T): T {
        val done = CountDownLatch(1)
        synchronized(this) { writer = done }
        try {
            return write()
        } finally {
            done.countDown()
        }
    }

    /** False when the writer had not finished within [ms]. */
    fun awaitWriter(ms: Long): Boolean = synchronized(this) { writer }?.await(ms, TimeUnit.MILLISECONDS) ?: true

    /** Carried by each request as a tag, which OkHttp keeps on whatever it sends for it. */
    private class Binding(val session: MediaSession) {
        /** The request has been written: once is all the user agreed to. */
        @Volatile var sent = false
    }

    /**
     * Holds a request to its session. Set on the fetcher's client twice.
     *
     * As an application interceptor it runs before a connection is looked for, so nothing is opened on another
     * route. As a network interceptor it runs with the connection the request is about to be written to: that
     * connection must have been opened on the agreed route, and nothing may have been written for this call
     * before (OkHttp repeats a request by itself after a broken connection, a 408 or a 503).
     *
     * It is a second thing beside the shared client's own route rule. That one keeps a request on the route in
     * force, whatever it is by then; this one keeps it on the route the user was told about.
     */
    object Gate : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val binding = chain.request().tag(Binding::class.java) ?: throw ProtocolException("no agreed route; not sent")
            if (!binding.session.onAgreedRoute()) throw AgreedRouteGone()
            chain.connection()?.let { connection ->
                if (!opensOn(connection.route().proxy, binding.session.route)) throw AgreedRouteGone()
                if (binding.sent) throw ProtocolException("already sent once; not repeated")
                binding.sent = true
            }
            return chain.proceed(chain.request())
        }

        private fun opensOn(proxy: Proxy, route: TorRoute): Boolean = when (route) {
            TorRoute.Direct -> proxy.type() == Proxy.Type.DIRECT
            is TorRoute.Socks -> proxy.type() == Proxy.Type.SOCKS && (proxy.address() as? InetSocketAddress)?.port == route.port
            TorRoute.Blocked -> false
        }
    }
}
