package app.aroundtheblock.wallet

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.*
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import dagger.hilt.android.HiltAndroidApp
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.ipfs.IpfsClient
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade
import app.aroundtheblock.wallet.service.SyncWorker
import app.aroundtheblock.wallet.ui.asset.IpfsCacheKeyer
import app.aroundtheblock.wallet.ui.asset.IpfsFetcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class DigiByteApp : Application(), Configuration.Provider, ImageLoaderFactory {

    @Inject lateinit var workerFactory: HiltWorkerFactory

    // Injected for Coil's image loader — reuses the app-wide Tor-aware
    // OkHttp client for https:// image URLs and routes ipfs:// URIs through
    // the hash-verifying IpfsClient.
    @Inject lateinit var okHttpClient: OkHttpClient
    @Inject lateinit var ipfsClient: IpfsClient
    @Inject lateinit var torManager: app.aroundtheblock.wallet.core.tor.TorManager

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        // Crash-loop breaker FIRST — before the native lib load, DB open, or
        // saved-blocks deserialize can crash the process. Records this boot and,
        // if prior boots died mid-startup, wipes the sync state, and sets the database
        // aside when the deaths are known to be crashes (seed preserved).
        // Survives native SIGSEGV/SIGABRT that a try/catch cannot. See BootGuard.
        BootGuard.beginBoot(this)
        // Restore-crash bracket — checked right after beginBoot, BEFORE the UI
        // can reach the unlock screen and start a post-unlock restore. Catches a
        // crash that only happens inside the restore's risky window (which runs
        // well after beginBoot's 12s healthy-timer has already reset
        // pending_boots above) by seeing that a restore begun last launch never
        // reached BootGuard.markRestoreHealthy. Idle-safe: a user who never
        // unlocks never calls beginRestore, so this is a no-op for them.
        BootGuard.recoverFromCrashedRestoreIfNeeded(this)
        // Below Android 11 nothing else tells the next start that this one ended in an exception.
        BootGuard.noteUncaughtExceptions(this)
        super.onCreate()
        applyNetworkSelection()
        // Finish or clean up wallet adds and removals a previous process did not complete. Before
        // anything opens the database or starts the sync service: a removed active wallet is erased
        // here, and its database cannot be deleted under a live one. A throw leaves it for next launch.
        runCatching { app.aroundtheblock.wallet.core.wallets.WalletHousekeeping(this).run() }
            .onFailure { android.util.Log.w("WalletHousekeeping", "launch housekeeping failed; retried next launch", it) }
        // Asset media files live as long as the process that fetched them: what an earlier one left goes now.
        runCatching { app.aroundtheblock.wallet.core.media.AssetMediaStores.emptyAtStart(cacheDir) }
            .onFailure { android.util.Log.w("AssetMediaStores", "media of an earlier process not deleted", it) }
        // Before any WebView or CookieManager exists in this process: web data left by another wallet
        // is deleted here, whether or not the switch's own clear finished before the process ended.
        runCatching { WebSessionIsolation.isolateAtLaunch(this) }
            .onFailure { android.util.Log.w("WebSessionIsolation", "launch isolation failed; web entry refused", it) }
        // MARKET-WEBVIEW-TOR: from here on, a change of the Tor setting, either way, starts the Market
        // over (no page, session or notice answer from the other mode). After the isolation, which
        // must see the web data before anything in this process touches it; before any screen.
        runCatching { app.aroundtheblock.wallet.ui.digistamp.MarketTorChange.bind(this, torManager) }
            .onFailure { android.util.Log.w("MarketTorChange", "Tor reset not bound; the Market stays closed", it) }
        // This install's key for transaction log tags, before any log line names a transaction (4.1.3, review R7).
        runCatching { app.aroundtheblock.wallet.core.LogTag.init(this) { NativeBridge.setLogTagKey(it) } }
        // Before any service or worker can dial a peer: with Tor on, the core reaches peers
        // through Tor or not at all (4.1.2 row 2). The library is loaded by the selection above.
        torManager.bindPeersRequireTor { NativeBridge.setTorRequired(it) }
        // NATIVE-FOREIGN-FAMILIES: no spend is built for a wallet whose account scan is owed. The
        // gate sits in front of every build from the wallet's coins (SpendPreflight) from here on.
        app.aroundtheblock.wallet.core.sync.AccountScan.installSendGate(this)
        // Rebuild transaction history once after an update, for the selected network: a
        // transaction cache written by an earlier build is discarded before anything can load
        // it, and the history is re-derived from the chain by the normal scan. Here, after the
        // network is selected and the boot guard ran, and before any service, worker
        // or unlock can read the sync state. Its one native call is the compiled checkpoint
        // lookup (no wallet needed; the library is loaded by the network selection above). A
        // throw leaves it undone; the next launch tries again.
        runCatching { HistoryRebuildOnUpgrade.runAtProcessStart(this) }
            .onFailure { android.util.Log.w(HistoryRebuildOnUpgrade.TAG, "history rebuild check failed; retried next launch", it) }
        scheduleBackgroundSync()
        // Clear the crash-loop counter once we've run stably past the risky
        // startup window. A crashing boot dies well before this fires, so the
        // counter stays elevated for the next launch to recover from.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
            { BootGuard.markBootHealthy(this) },
            BootGuard.HEALTHY_AFTER_MS
        )
    }

    /**
     * Runtime mainnet/testnet selection. MUST run before anything that could
     * create the native wallet or peer manager — BRSetNetwork() picks the
     * chain params + address version bytes that BRWallet/BRPeerManager
     * creation (and address derivation) consult afterward. Application
     * .onCreate() is the earliest point in the process: it always runs
     * before the first Activity/Service is created and before any
     * Hilt-injected class (WalletManager, SyncService, the onboarding/unlock
     * ViewModels) can call into NativeBridge.
     *
     * Reads `dgb_settings` — the network-independent settings store (also
     * home to sync_mode / cf_birth_height) — NOT a per-network prefs file,
     * since the network itself hasn't been selected yet at this point.
     * Defaults to false (mainnet) so installs that never set this pref (i.e.
     * everyone today) are behavior-identical to before this toggle existed.
     */
    private fun applyNetworkSelection() {
        val settingsPrefs = getSharedPreferences("dgb_settings", MODE_PRIVATE)
        val isTestnet = settingsPrefs.getBoolean("dgb_network_testnet", false)
        NativeBridge.setNetwork(isTestnet)
    }

    /**
     * Coil 2.x singleton image loader. Called lazily on first image request,
     * which happens after Application.onCreate completes Hilt injection, so
     * [okHttpClient] and [ipfsClient] are guaranteed populated by this point.
     *
     * IPFS paths are memory-only (no disk cache) because Coil doesn't re-run
     * the Fetcher on disk hits — verified bytes wouldn't be re-authenticated
     * on read. IPFS images are rare (one per asset), so fetch-once-per-session
     * is acceptable. HTTPS images use Coil's default disk cache.
     */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient(okHttpClient)
            .components {
                add(IpfsFetcher.Factory(ipfsClient))
                add(IpfsCacheKeyer())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.15)
                    .build()
            }
            .diskCache(null)
            .build()

    /**
     * Register a periodic WorkManager job that performs a header-only
     * background sync every 15 minutes when connected to the network.
     * KEEP policy ensures we never queue duplicates across app restarts.
     */
    private fun scheduleBackgroundSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val syncRequest = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            SyncWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            syncRequest
        )
    }
}
