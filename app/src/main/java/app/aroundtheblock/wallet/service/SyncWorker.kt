package app.aroundtheblock.wallet.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.isTestnet
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.core.tor.TorManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient

/**
 * WorkManager periodic job for background header-only sync.
 *
 * Runs every 15 minutes when the network is connected. The worker keeps
 * BRPeerManager active for 30 seconds — enough to pull new block headers
 * and update the local chain tip — then disconnects cleanly.
 *
 * This supplements the foreground SyncService: when the user backgrounds
 * the app and the OS eventually stops the service, WorkManager ensures
 * headers stay reasonably current.
 *
 * Requires: WorkManager 2.9+ with Hilt integration (hilt-work artifact).
 */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters
) : CoroutineWorker(context, params) {

    /**
     * What the worker takes from the application graph. Reached through an entry point rather than
     * the constructor: WorkManager's default factory constructs a worker by name through its
     * `(Context, WorkerParameters)` constructor, so that must stay the only constructor
     * (`SyncWorkerConstructionTest`), whichever factory is in force.
     */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface SyncWorkerEntryPoint {
        /** The shared client (Tor-aware); the seeder request is derived from it, see [SeederClient]. */
        fun okHttpClient(): OkHttpClient

        /** The user's Tor setting and, when Tor is connected in this process, its SOCKS port. */
        fun torManager(): TorManager
    }

    override suspend fun doWork(): Result {
        return try {
            // NEVER run against a live foreground sync. This worker ends by calling
            // NativeBridge.stopSync(), which is BRPeerManagerDisconnect() on the ONE global
            // peer manager — the same one a foreground restore is using. WorkManager periodic
            // work is not gated on process state (the only constraint here is
            // NetworkType.CONNECTED), so without this check a background catch-up can drop
            // every peer out from under a multi-hour compact-filter scan. SyncService is
            // already doing strictly more than this worker would.
            if (SyncService.foregroundSyncLive.get()) {
                return Result.success()
            }

            // A wallet must exist before any of this means anything. Native startSync()
            // returns silently when g_wallet is NULL ("startSync: wallet not initialized"),
            // which is exactly the state after Android restarts this process for the SERVICE
            // alone following a native crash — no MainActivity, no unlock, no wallet. The old
            // code ignored that, slept 30s, persisted a null transaction blob and reported
            // success, so a dead wallet left no trace it was dead. Retry instead: the next
            // attempt succeeds once the wallet is loaded.
            if (!NativeBridge.isWalletLoaded()) {
                android.util.Log.w("SyncWorker", "background catch-up skipped: no wallet loaded")
                return Result.retry()
            }

            // With the Tor setting on, peers go through Tor or not at all. This process may never
            // have run SyncService, so nothing here has set the native SOCKS proxy: set it from
            // Tor's live port, or start nothing and let WorkManager try again later.
            val torManager = EntryPointAccessors
                .fromApplication(applicationContext, SyncWorkerEntryPoint::class.java)
                .torManager()
            val route = WorkerPeerRoute.of(torEnabled = torManager.isEnabled, socksPort = torManager.getSocksPort())
            if (route is WorkerPeerRoute.Wait) {
                android.util.Log.i("SyncWorker", "background catch-up deferred: Tor is on but not connected")
                return Result.retry()
            }

            // "Only my node" holds here too: said before a peer is added or dialled. The own node's pin is
            // the one SyncService left in the bridge; with none, nobody is dialled. The session's "Use
            // public peers" ends with the service that took it.
            NativeBridge.setOwnNodeOnly(OwnNodePlan.only(applicationContext, publicPeersThisSession = false))

            // The cached seeder peers go in now; a stale list is refreshed only after startSync(),
            // beside the catch-up, so the seeder never delays it (as SyncService and iOS).
            val refreshWanted = injectCachedPeers()
            if (route is WorkerPeerRoute.ViaSocks) {
                NativeBridge.setSocksProxy("127.0.0.1", route.port)
            }
            NativeBridge.startSync()
            // Allow 30 seconds for header catch-up; a refresh still running at the end is dropped.
            kotlinx.coroutines.coroutineScope {
                val refresh = if (refreshWanted) {
                    launch(Dispatchers.IO) { runCatching { runInterruptible { fetchBloomPeers() } } }
                } else null
                delay(SYNC_DURATION_MS)
                refresh?.cancel()
            }
            // Persist transactions so balance is current on next app open
            // (the one checkpoint writer, to the file store: TX-CKPT-CAP)
            app.aroundtheblock.wallet.core.WalletTxPersister(applicationContext).persistCheckpoint()
            // TX-QUEUE PR 10: with the peers still there, so the wallet can tell whether it is at the tip.
            UnconfirmedSendsWatch.lookOnce(applicationContext)
            // Re-check before tearing down: SyncService can have started during our 30s
            // window — the user opening the app is exactly the event this worker is filling
            // in for — and disconnecting then would kill a sync that had just come up.
            if (!SyncService.foregroundSyncLive.get()) {
                NativeBridge.stopSync()
            }
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }

    /** Inject the cached seeder list; true when it is stale or missing and should be refreshed. */
    private fun injectCachedPeers(): Boolean {
        if (isTestnet(applicationContext)) return false   // see fetchBloomPeers
        val prefs = applicationContext.getSharedPreferences(WalletStores.prefsName("dgb_bloom_peers", ActiveWallet.scope(applicationContext)), 0)
        val cachedJson = prefs.getString("peers_json", null)
        if (cachedJson != null) injectPeersJson(cachedJson)
        // BRSeederShouldRefresh, as SyncService and iOS. Only whether a cached answer exists is
        // known here, so a present one counts as one entry (as before: an answer with no peers in
        // it waits out the hour).
        return NativeBridge.seederShouldRefresh(prefs.getLong("last_fetch", 0L), System.currentTimeMillis(),
            if (cachedJson == null) 0 else 1)
    }

    /** Fetch the seeder list, cache it and inject it (after startSync(); see doWork). */
    private fun fetchBloomPeers() {
        if (isTestnet(applicationContext)) {
            // Testnet26 has no mainnet-shaped seeder infra — api.digiscope.me
            // only knows mainnet peers. The native startSync() path (and
            // SyncService.injectTestnetPeers()) already handle testnet26 peer
            // discovery via the hardcoded peers + refreshed testnet DNS
            // seeds; this background catch-up worker just calls startSync()
            // without hitting the mainnet seeder.
            return
        }
        val prefs = applicationContext.getSharedPreferences(WalletStores.prefsName("dgb_bloom_peers", ActiveWallet.scope(applicationContext)), 0)
        val now = System.currentTimeMillis()
        // capability=filter: the wallet is CF-only end to end, so the
        // background catch-up worker must never source a bloom-only peer.
        val okHttpClient = EntryPointAccessors
            .fromApplication(applicationContext, SyncWorkerEntryPoint::class.java)
            .okHttpClient()
        val body = SeederClient(okHttpClient).fetch("$SEEDER_URL?capability=filter") {
            android.util.Log.w("SyncWorker", it)
        } ?: return
        prefs.edit().putString("peers_json", body).putLong("last_fetch", now).apply()
        injectPeersJson(body)
    }

    private fun injectPeersJson(json: String) {
        try {
            val peers = org.json.JSONObject(json).getJSONArray("peers")
            // SEEDER-PEER-CAP: the first BR_SEEDER_MAX_PEERS entries only, as SyncService takes.
            for (i in 0 until NativeBridge.seederPeersAccepted(peers.length())) {
                val p = peers.getJSONObject(i)
                // services_hex (e.g. "0x44d") carries the compact-filter bit
                // (0x40) so filter peers are tagged. The core reads it
                // (BRSeederServicesParse, as on iOS); absent or unreadable → 0 →
                // the core's CF-tagged default (BRSeederPeerServices).
                val services = NativeBridge.seederServicesParse(p.optString("services_hex", ""))
                NativeBridge.injectPeerByIp(p.getString("ip"), p.optInt("port", 12024), services)
            }
        } catch (_: Exception) {}
    }

    companion object {
        /** Duration the background sync job holds the peer connection open. */
        private const val SYNC_DURATION_MS = 30_000L

        /** Capability-aware seeder API. Returns filter-capable peers when available,
         *  falling through to bloom peers when not. */
        private const val SEEDER_URL = "https://api.digiscope.me/api/peers"

        /** Unique work name used with ExistingPeriodicWorkPolicy.KEEP. */
        const val WORK_NAME = "dgb_background_sync"
    }
}
