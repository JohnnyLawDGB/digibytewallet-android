package app.aroundtheblock.wallet.core.media

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletSessionStop
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.ipfs.CidVerifier
import app.aroundtheblock.wallet.core.ipfs.IpfsClient
import app.aroundtheblock.wallet.core.tor.TorManager
import app.aroundtheblock.wallet.core.tor.TorNotReadyException
import app.aroundtheblock.wallet.core.tor.TorRoute
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.IOException

/**
 * The one download of an asset's media file this process can be making, from the tap to a checked local file.
 *
 * One [fetch] is one consent: at most one `HEAD` and one `GET`, of at most the agreed size, on the route in
 * force at the tap. Nothing is retried; "try again" is another [fetch]. It is stopped, and its file deleted,
 * when the route changes, the wallet is no longer unlocked, the caller's coroutine is cancelled, another
 * [fetch] begins, [stop] is called, or the wallet is wiped or removed. A [fetch] ends whatever is playing.
 */
class AssetMediaDownloads internal constructor(
    override val walletId: String,
    private val fetcher: AssetMediaFetcher,
    private val cache: AssetMediaCache,
    private val routeNow: () -> TorRoute,
    private val routes: Flow<TorRoute>,
    private val torSettingOn: () -> Boolean,
    private val walletState: StateFlow<WalletState>,
    private val verifier: CidVerifier = CidVerifier(),
) : WalletSessionStop, AssetMediaStores.Writer {

    init { AssetMediaStores.register(this) }

    private val turn = Mutex()
    private val lock = Any()

    /** Every tap that has not ended. All but the newest have been stopped. */
    private val live = LinkedHashSet<MediaSession>()

    /** While the server's "not here" for [cid] is remembered: when it is asked again (wall clock, milliseconds). */
    fun askAgainAt(cid: String): Long? = fetcher.askAgainAt(cid)

    /** Stops the download under way, or the tap still waiting for the one before it to end. Does not wait: safe on the main thread. */
    fun stop(why: MediaStop) = synchronized(lock) { live.toList() }.forEach { it.stop(why) }

    override fun stopAndWait() {
        val sessions = synchronized(lock) { live.toList() }
        sessions.forEach { it.stop(MediaStop.CLOSED) }
        // One that is still writing can keep nothing: its store is closed, and its open file is deleted under it.
        if (!sessions.all { it.awaitWriter(STOP_WAIT_MS) }) Log.w(TAG, "a stopped download was still writing after $STOP_WAIT_MS ms")
    }

    override fun stopForWipe() = AssetMediaStores.close(walletId)

    /**
     * The media file [cid] names: the one this process still has, or a new download. [onBytes] is told how many
     * bytes have arrived, on a background thread. [consent] is asked in the caller's own context.
     */
    suspend fun fetch(cid: String, consent: MediaConsent, onBytes: (Long) -> Unit = {}): MediaOutcome {
        val check = if (IpfsClient.normalizeCid(cid) == cid) MediaCheck.of(cid, verifier) else null
        if (check == null) return MediaOutcome.CannotCheck
        // Known from here on, so that a stop reaches a tap that is still waiting for its turn.
        val session = MediaSession(routeNow(), routeNow)
        synchronized(lock) {
            live.forEach { it.stop(MediaStop.REPLACED) }
            live += session
        }
        try {
            return turn.withLock {
                // From here on a file can go: one that changed on disk, or an older one to make room.
                AssetMediaStores.endReaders(MediaStop.REPLACED)
                watched(session) { run(cid, check, session, consent, onBytes) }
            }
        } finally {
            synchronized(lock) { live -= session }
        }
    }

    /** [work], stopped by a route change, a lock, or the caller going away; and what a stop turned its result into. */
    private suspend fun watched(session: MediaSession, work: suspend () -> MediaOutcome): MediaOutcome = coroutineScope {
        val watch = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            launch { routes.collect { if (it != session.route) session.stop(MediaStop.ROUTE_CHANGED) } }
            launch { walletState.collect { if (it !is WalletState.Unlocked) session.stop(MediaStop.LOCKED) } }
            // The blocking calls do not see a cancelled coroutine; this does.
            try { awaitCancellation() } finally { session.stop(MediaStop.LEFT) }
        }
        val outcome = try {
            work()
        } catch (e: MediaRefused) {
            e.outcome
        } catch (e: AgreedRouteGone) {
            MediaOutcome.Stopped(MediaStop.ROUTE_CHANGED)
        } catch (e: TorNotReadyException) {
            MediaOutcome.WaitingForTor
        } catch (e: IOException) {
            Log.i(TAG, "download failed (${e.javaClass.simpleName})")
            MediaOutcome.Failed
        } catch (_: OutOfMemoryError) {
            // A stranger's file is given up, not the app. What it held is free once this is caught.
            Log.w(TAG, "download given up: out of memory")
            MediaOutcome.Failed
        }
        val why = session.whyStopped()
        session.finish()
        watch.cancel()
        if (why != null) MediaOutcome.Stopped(why) else outcome
    }

    private suspend fun run(
        cid: String, check: MediaCheck, session: MediaSession, consent: MediaConsent, onBytes: (Long) -> Unit,
    ): MediaOutcome {
        session.whyStopped()?.let { return MediaOutcome.Stopped(it) }
        if (walletState.value !is WalletState.Unlocked) return MediaOutcome.Stopped(MediaStop.LOCKED)
        withContext(Dispatchers.IO) { cache.open(cid) { session.whyStopped() != null } }?.let { (file, media) -> return MediaOutcome.Ready(file, media, check) }
        session.whyStopped()?.let { return MediaOutcome.Stopped(it) }
        if (!cache.isOpen()) return MediaOutcome.Stopped(MediaStop.CLOSED)
        fetcher.askAgainAt(cid)?.let { return MediaOutcome.NotHere(it) }
        // A route the user has agreed to is one there is. When Tor connects, it is another tap's.
        if (session.route == TorRoute.Blocked) return MediaOutcome.WaitingForTor
        if (!cache.hasSpaceFor(0)) return MediaOutcome.NoSpace

        if (session.route == TorRoute.Direct && torSettingOn() && !asked(session) { consent.directWithTorOn() }) {
            return MediaOutcome.Declined
        }
        val size = withContext(Dispatchers.IO) { fetcher.size(cid, session) }
        if (!cache.hasSpaceFor(size.atMost)) return MediaOutcome.NoSpace
        if (!asked(session) { consent.download(size, session.route) }) return MediaOutcome.Declined
        return withContext(Dispatchers.IO) { session.writing { download(cid, check, size, session, onBytes) } }
    }

    /** The answer to [question]; false as soon as the session is stopped, and the question is withdrawn. */
    private suspend fun asked(session: MediaSession, question: suspend CoroutineScope.() -> Boolean): Boolean = coroutineScope {
        val answer = async(block = question)
        select {
            session.stopped.onAwait { answer.cancel(); false }
            answer.onAwait { it }
        }
    }

    private fun download(cid: String, check: MediaCheck, size: AgreedSize, session: MediaSession, onBytes: (Long) -> Unit): MediaOutcome {
        val part = cache.begin(cid, size.atMost) ?: return MediaOutcome.Stopped(MediaStop.CLOSED)
        try {
            val received = part.outputStream().use { fetcher.download(cid, size, session, it, onBytes) }
            if (!received.matchesCid) return MediaOutcome.WrongFile
            val media = when (val read = MediaFileCheck.read(part) { session.whyStopped() != null }) {
                is MediaFile -> read
                FileRefusal.NOT_MEDIA -> return MediaOutcome.NotMedia
                FileRefusal.FORMAT_NOT_PLAYED -> return MediaOutcome.FormatNotPlayed
                FileRefusal.PROTECTED -> return MediaOutcome.Protected
                FileRefusal.TOO_LONG -> return MediaOutcome.TooLong
            }
            val file = cache.accept(cid, received.size, received.sha256) { session.whyStopped() != null || !session.onAgreedRoute() }
                ?: return MediaOutcome.Stopped(if (session.onAgreedRoute()) MediaStop.CLOSED else MediaStop.ROUTE_CHANGED)
            return MediaOutcome.Ready(file, media, check)
        } finally {
            cache.discard(cid)
        }
    }

    companion object {
        private const val TAG = "AssetMediaDownloads"

        /** How long a wipe or a removal waits for a download it has stopped. */
        const val STOP_WAIT_MS = 5_000L

        /** The app's one instance, for the wallet this process runs, stopped by every wipe. [sharedClient] is the app's one client. */
        fun create(context: Context, sharedClient: OkHttpClient, torManager: TorManager, walletManager: WalletManager): AssetMediaDownloads {
            val scope = ActiveWallet.scope(context)
            return AssetMediaDownloads(
                scope.walletId, AssetMediaFetcher(sharedClient), AssetMediaCache(context, scope),
                torManager::route, torManager.routes, { torManager.isEnabled }, walletManager.walletState,
            ).also(walletManager::addSessionStop)
        }
    }
}
