package app.aroundtheblock.wallet.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import app.aroundtheblock.wallet.core.*
import app.aroundtheblock.wallet.core.asset.AssetManager
import app.aroundtheblock.wallet.core.tor.TorManager
import app.aroundtheblock.wallet.core.db.WalletDatabase
import app.aroundtheblock.wallet.core.db.dao.*
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.hub.HubWebSocket
import app.aroundtheblock.wallet.core.digiid.DigiIdManager
import app.aroundtheblock.wallet.core.ipfs.AssetMetadataService
import app.aroundtheblock.wallet.core.ipfs.IpfsClient
import app.aroundtheblock.wallet.core.security.*
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import app.aroundtheblock.wallet.core.wallets.WalletProvisioner
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletRemoval
import app.aroundtheblock.wallet.core.wallets.WalletStoreEraser
import app.aroundtheblock.wallet.core.wallets.WalletStores
import okhttp3.OkHttpClient
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides @Singleton
    fun provideTorManager(@ApplicationContext context: Context): TorManager = TorManager(context)

    @Provides @Singleton
    fun provideKeyStoreManager(@ApplicationContext context: Context): KeyStoreManager =
        KeyStoreManager(context, WalletStores.keyAlias(ActiveWallet.scope(context)))

    @Provides @Singleton
    fun provideWalletRegistry(@ApplicationContext context: Context): WalletRegistry = ActiveWallet.registry(context)

    /** A [WalletManager] over another wallet's scope and aliases, for storing its record (adding a wallet). */
    @Provides @Singleton
    fun provideWalletManagerFactory(
        @ApplicationContext context: Context,
        um: UtxoManager,
    ): WalletManagerFactory = WalletManagerFactory { scope ->
        WalletManager(context, KeyStoreManager(context, WalletStores.keyAlias(scope)), um, scope = scope)
    }

    /** Erases one wallet's scope (adding a wallet that does not complete; removing one). */
    @Provides @Singleton
    fun provideWalletStoreEraser(@ApplicationContext context: Context): WalletStoreEraser = WalletStoreEraser(context)

    @Provides @Singleton
    fun provideWalletProvisioner(
        registry: WalletRegistry,
        walletManagerFactory: WalletManagerFactory,
        eraser: WalletStoreEraser,
        pinManager: PinManager,
    ): WalletProvisioner = WalletProvisioner(
        registry,
        walletManagerFactory,
        eraser,
        deriveSeed = { m, p -> app.aroundtheblock.wallet.core.bridge.NativeBridge.mnemonicToSeed(m, p) },
        gate = app.aroundtheblock.wallet.core.wallets.AddWalletGate(pinManager),
    )

    @Provides @Singleton
    fun providePinManager(@ApplicationContext context: Context): PinManager = PinManager(context)

    /**
     * LOST-PIN-PHRASE-FIRST: with a wallet record and no PIN, a wallet's recovery phrase comes before
     * a new PIN.
     */
    @Provides @Singleton
    fun provideLostPinRecovery(
        pinManager: PinManager,
        registry: WalletRegistry,
        walletManagerFactory: WalletManagerFactory,
    ): app.aroundtheblock.wallet.core.security.LostPinRecovery = app.aroundtheblock.wallet.core.security.LostPinRecovery(
        pinManager,
        registry,
        walletManagerFactory,
        deriveSeed = { m, p -> app.aroundtheblock.wallet.core.bridge.NativeBridge.mnemonicToSeed(m, p) },
    )

    /**
     * What onboarding may do to the app PIN: nothing, while the stored PIN guards a wallet
     * (INT-2026-11-19-B); and with a wallet record but no PIN, only after that wallet's phrase
     * (LOST-PIN-PHRASE-FIRST).
     */
    @Provides @Singleton
    fun provideOnboardingPin(
        pinManager: PinManager,
        registry: WalletRegistry,
        walletManagerFactory: WalletManagerFactory,
    ): app.aroundtheblock.wallet.core.security.OnboardingPin =
        app.aroundtheblock.wallet.core.security.OnboardingPin(pinManager, registry, walletManagerFactory)

    /** PIN-LAYER over every wallet on the phone: which need their own phrase, and layering the rest. */
    @Provides @Singleton
    fun providePinLayerWallets(
        registry: WalletRegistry,
        walletManagerFactory: WalletManagerFactory,
    ): app.aroundtheblock.wallet.core.security.PinLayerWallets =
        app.aroundtheblock.wallet.core.security.PinLayerWallets(registry, walletManagerFactory)

    @Provides @Singleton
    fun provideBiometricAuth(): BiometricAuth = BiometricAuth()

    /**
     * The wallet database. Every decision about its password — which key unwraps it, a database
     * made before passwords were stored (re-keyed), a record still under the seed's legacy key
     * (moved onto its own key), a file that cannot be opened (set aside, never deleted), a
     * Keystore that cannot be asked right now (a temporary database for this run) — is made in
     * core by DatabaseKeyProvisioner, where it is tested. Nothing here deletes a database or a key,
     * and no failure is turned into a wipe.
     */
    @Provides @Singleton
    fun provideDatabase(@ApplicationContext context: Context): WalletDatabase = provideDatabaseInner(context)

    private fun provideDatabaseInner(context: Context): WalletDatabase {
        // Per-wallet, per-network DB file (legacy: "wallet.db" mainnet / "wallet_testnet.db"
        // testnet) so a testnet session never opens the mainnet DB, and vice
        // versa. The key record stays unsuffixed/shared — the same password
        // encrypts either network's DB file, no cross-network trust issue.
        val dbFileName = app.aroundtheblock.wallet.core.wallets.WalletStores.databaseName(
            app.aroundtheblock.wallet.core.wallets.ActiveWallet.scope(context),
        )
        return app.aroundtheblock.wallet.core.db.DatabaseKeyProvisioner.openWalletDatabase(context, dbFileName)
    }

    @Provides fun provideTransactionDao(db: WalletDatabase): TransactionDao = db.transactionDao()
    @Provides fun provideUtxoDao(db: WalletDatabase): UtxoDao = db.utxoDao()
    @Provides fun provideHeaderDao(db: WalletDatabase): HeaderDao = db.headerDao()
    @Provides fun providePeerDao(db: WalletDatabase): PeerDao = db.peerDao()
    @Provides fun providePriceCacheDao(db: WalletDatabase): PriceCacheDao = db.priceCacheDao()
    @Provides fun provideWalletConfigDao(db: WalletDatabase): app.aroundtheblock.wallet.core.db.dao.WalletConfigDao = db.walletConfigDao()

    @Provides @Singleton
    fun provideUtxoManager(utxoDao: UtxoDao): UtxoManager = UtxoManager(utxoDao)

    @Provides @Singleton
    fun provideCoinSelector(): CoinSelector = CoinSelector()

    @Provides @Singleton
    fun provideOutgoingTxStore(@ApplicationContext context: Context): app.aroundtheblock.wallet.core.OutgoingTxStore =
        app.aroundtheblock.wallet.core.OutgoingTxStore(context)

    @Provides @Singleton
    fun provideWalletTxPersister(@ApplicationContext context: Context): app.aroundtheblock.wallet.core.WalletTxPersister =
        app.aroundtheblock.wallet.core.WalletTxPersister(context)

    @Provides @Singleton
    fun provideTransactionBuilder(
        cs: CoinSelector,
        um: UtxoManager,
        outgoing: app.aroundtheblock.wallet.core.OutgoingTxStore,
        persister: app.aroundtheblock.wallet.core.WalletTxPersister,
    ): TransactionBuilder =
        TransactionBuilder(cs, um, outgoing, persister)

    @Provides @Singleton
    fun provideDgbNodeClient(
        @ApplicationContext context: Context,
        client: OkHttpClient,
    ): app.aroundtheblock.wallet.core.reconcile.DgbNodeClient =
        app.aroundtheblock.wallet.core.reconcile.DgbNodeClient(context, client)

    @Provides @Singleton
    fun provideUtxoSource(
        nodeClient: app.aroundtheblock.wallet.core.reconcile.DgbNodeClient,
    ): app.aroundtheblock.wallet.core.recovery.UtxoSource =
        app.aroundtheblock.wallet.core.recovery.ReconcileBackendUtxoSource(nodeClient)

    @Provides @Singleton
    fun provideRecoveryScanService(
        utxoSource: app.aroundtheblock.wallet.core.recovery.UtxoSource,
    ): app.aroundtheblock.wallet.core.recovery.RecoveryScanService =
        app.aroundtheblock.wallet.core.recovery.RecoveryScanService(utxoSource)

    // AssetManager is injected here for clearStuckSends()'s dead-send phantom
    // asset-row cleanup. No Hilt cycle: AssetManager (and its own deps — DAOs,
    // AssetMetadataService, the network client) never depend on WalletManager,
    // so this is a one-directional edge in the graph.
    @Provides @Singleton
    fun provideWalletManager(
        @ApplicationContext context: Context,
        ksm: KeyStoreManager,
        um: UtxoManager,
        am: AssetManager,
        identitySessions: app.aroundtheblock.wallet.IdentitySessionEraser,
        httpClient: dagger.Lazy<OkHttpClient>,
    ): WalletManager =
        WalletManager(
            context, ksm, um, assetManager = am, identitySessions = identitySessions,
            hubRevoke = hubSessionRevoke(context, httpClient),
            markErasureOwed = { app.aroundtheblock.wallet.FreshStartAfterWipe.markErasureOwed(context) },
            // The same wallet the KeyStoreManager above and every store resolve to.
            scope = ActiveWallet.scope(context),
        )

    /**
     * Removing one wallet. The running wallet is only marked (the caller restarts and housekeeping
     * erases it at the next launch); the last wallet on the device is the full wipe.
     */
    @Provides @Singleton
    fun provideWalletRemoval(
        @ApplicationContext context: Context,
        registry: WalletRegistry,
        eraser: WalletStoreEraser,
        walletManager: WalletManager,
        pinManager: PinManager,
        httpClient: dagger.Lazy<OkHttpClient>,
    ): WalletRemoval = WalletRemoval(
        registry,
        eraser,
        activeScope = ActiveWallet.scope(context),
        wipeAll = {
            app.aroundtheblock.wallet.ui.export.HistoryExport.userWipes = true
            walletManager.wipeThenReleasePin(pinManager)
        },
        revokeHub = hubSessionRevoke(context, httpClient),
    )

    /**
     * A wallet's Hub session ended on the server before its token is erased (wipe and removal).
     * Never through the Hub client: building it loads its token, which can create a store's file,
     * and a wipe creates no file (`HubRevokeWiringGateTest`). The shared HTTP client is taken
     * lazily and only when a token is found.
     */
    private fun hubSessionRevoke(context: Context, httpClient: dagger.Lazy<OkHttpClient>) =
        app.aroundtheblock.wallet.core.digiscope.StoredHubSessionRevoke(context) { httpClient.get() }

    /** Wallet switching: persist the active id, end the web session, restart (Task 9). */
    @Provides @Singleton
    fun provideWalletSwitcher(
        @ApplicationContext context: Context,
        registry: WalletRegistry,
        identitySessions: app.aroundtheblock.wallet.IdentitySessionEraser,
    ): app.aroundtheblock.wallet.WalletSwitcher =
        app.aroundtheblock.wallet.WalletSwitcher(
            registry = registry,
            testnet = { ActiveWallet.scope(context).testnet },
            currentId = { ActiveWallet.scope(context).walletId },
            endWebSession = { identitySessions.endWebSessionOnly() },
            restart = {
                // The process ends here: no media of this wallet is fetched, kept or played any more.
                app.aroundtheblock.wallet.core.media.AssetMediaStores.closeAll()
                app.aroundtheblock.wallet.AppRestart.restart(context)
            },
            selectNetwork = { testnet ->
                context.getSharedPreferences("dgb_settings", Context.MODE_PRIVATE)
                    .edit().putBoolean("dgb_network_testnet", testnet).commit()
            },
        )

    /**
     * The app-side half of a wallet wipe (Hub login held in memory, DigiStamp web session),
     * handed to [WalletManager] so ONE wipe covers them whichever screen starts it. Both
     * clients are taken lazily: nothing here needs them until a wipe runs, and WalletManager
     * must not start constructing the Hub client as a side effect of being created.
     */
    @Provides @Singleton
    fun provideIdentitySessionEraser(
        @ApplicationContext context: Context,
        digiScopeClient: dagger.Lazy<DigiScopeClient>,
        hubWebSocket: dagger.Lazy<HubWebSocket>,
    ): app.aroundtheblock.wallet.IdentitySessionEraser =
        app.aroundtheblock.wallet.IdentitySessionEraser(context, digiScopeClient, hubWebSocket)

    /**
     * Seed seam for the recovery flow. Delegates to the existing seed store via
     * [WalletManager.loadRecoverySecret], which decrypts the stored mnemonic and
     * converts it once to the 64-byte BIP39 seed (zeroing the mnemonic). The
     * RecoverFundsViewModel owns and zeros the returned seed.
     */
    @Provides @Singleton
    fun provideSeedProvider(walletManager: WalletManager): app.aroundtheblock.wallet.core.recovery.SeedProvider =
        app.aroundtheblock.wallet.core.recovery.SeedProvider { walletManager.loadRecoverySecret() }

    @Provides @Singleton
    fun providePriceProvider(
        @ApplicationContext context: Context,
        dao: PriceCacheDao,
        client: OkHttpClient,
    ): PriceProvider =
        // Settings → Display → Show prices: off, no price request is made from anywhere.
        PriceProvider(
            dao,
            okHttpFetcher(client),
            enabled = { app.aroundtheblock.wallet.core.settings.PricePrefs.isEnabled(context) },
        )

    @Provides fun provideAssetMetadataDao(db: WalletDatabase): AssetMetadataDao = db.assetMetadataDao()
    @Provides fun provideDigiIdHistoryDao(db: WalletDatabase): DigiIdHistoryDao = db.digiIdHistoryDao()

    /** The one download of an asset's video or song, and the one player. Each wipe ends both. */
    @Provides @Singleton
    fun provideAssetMediaDownloads(
        @ApplicationContext context: Context, client: OkHttpClient, torManager: TorManager, walletManager: WalletManager,
    ): app.aroundtheblock.wallet.core.media.AssetMediaDownloads =
        app.aroundtheblock.wallet.core.media.AssetMediaDownloads.create(context, client, torManager, walletManager)

    @Provides @Singleton
    fun provideAssetMediaPlayer(@ApplicationContext context: Context, walletManager: WalletManager): app.aroundtheblock.wallet.media.AssetMediaPlayer =
        app.aroundtheblock.wallet.media.AssetMediaPlayer.create(context, walletManager)

    @Provides @Singleton
    fun provideIpfsClient(client: OkHttpClient): IpfsClient = IpfsClient(client)

    @Provides @Singleton
    fun provideAssetMetadataService(
        ipfsClient: IpfsClient,
        dao: AssetMetadataDao,
        assetNetworkClient: app.aroundtheblock.wallet.core.asset.network.AssetNetworkClient,
    ): AssetMetadataService =
        AssetMetadataService(ipfsClient, dao, assetNetworkClient)

    /**
     * Multi-endpoint asset network client with a per-endpoint circuit breaker.
     *
     * digistamp leads deliberately. An asset whose issuance carries no metadata hash can only
     * get a name from getAssetData, and that fallback had NOWHERE to go: digiscope answers its
     * asset route with `500 getassetdata error: Invalid params`, and digistamp — which answers
     * correctly — was not in the rotation at all. On device that showed as an asset rendering
     * as a bare `La4WAqZf…`, supply and divisibility present (those come from the on-chain
     * header) but no name, description or issuer.
     *
     * digiscope stays as fallback rather than being replaced. Depending on one host is the
     * state that produced the outage; two providers speaking the same shapes is the point.
     *
     * Only providers that we, or a known operator, run belong here: the chain takes the first
     * answer any endpoint gives, so every endpoint is trusted for asset names, metadata and images
     * whenever the ones before it cannot be reached (AssetEndpointChainTest).
     */
    @Provides @Singleton
    fun provideAssetNetworkClient(
        okHttpClient: OkHttpClient,
    ): app.aroundtheblock.wallet.core.asset.network.AssetNetworkClient =
        app.aroundtheblock.wallet.core.asset.network.MultiEndpointAssetClient(
            endpoints = listOf(
                app.aroundtheblock.wallet.core.asset.network.DigistampAssetClient(baseClient = okHttpClient),
                app.aroundtheblock.wallet.core.asset.network.DigiScopeAssetClient(baseClient = okHttpClient),
            )
        )

    /**
     * The one Digi-ID signer (COINOMI-DIGIID-APP A3). Its properties are this session's wallet's, read
     * from its own seed record on every call: the same prefs instance WalletManager writes, so a
     * toggle is seen by the next signature without a restart. A wallet switch restarts the process,
     * so the scope is fixed for the signer's life.
     */
    @Provides @Singleton
    fun provideDigiIdSigner(@ApplicationContext context: Context): app.aroundtheblock.wallet.core.digiid.DigiIdSigner {
        val record = context.getSharedPreferences(
            app.aroundtheblock.wallet.core.wallets.WalletStores.seedRecordPrefs(ActiveWallet.scope(context)),
            Context.MODE_PRIVATE,
        )
        return app.aroundtheblock.wallet.core.digiid.DigiIdSigner(
            signIn = { app.aroundtheblock.wallet.core.wallets.WalletIdentityStore.readSignIn(record) },
        )
    }

    @Provides @Singleton
    fun provideDigiScopeIdentity(
        signer: app.aroundtheblock.wallet.core.digiid.DigiIdSigner,
    ): app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity =
        app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity(signer)

    @Provides @Singleton
    fun provideDigiIdManager(
        client: OkHttpClient,
        historyDao: DigiIdHistoryDao,
        digiScopeClient: DigiScopeClient,
        signer: app.aroundtheblock.wallet.core.digiid.DigiIdSigner,
    ): DigiIdManager =
        DigiIdManager(client, historyDao, digiScopeClient, signer)

    @Provides @Singleton
    fun provideDigiScopeClient(
        client: OkHttpClient,
        @ApplicationContext context: Context,
        identity: app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity,
    ): DigiScopeClient = DigiScopeClient(client, context, signAsDigiScope = identity::sign)

    @Provides @Singleton
    fun provideHubWebSocket(client: OkHttpClient, digiScopeClient: DigiScopeClient, torManager: TorManager): HubWebSocket =
        HubWebSocket(client, digiScopeClient, route = { NetworkModule.torRoute(torManager) }).also { hub ->
            // HUB-WS-TOR: a route change closes the socket opened on the old route. Unconfined, so
            // the close runs on the thread that changed the route, before that change returns;
            // process-lifetime, as the socket holder is.
            hub.closeOnRouteChange(
                torManager.routes,
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined),
            )
        }

    @Provides fun provideCachedMessageDao(db: WalletDatabase): CachedMessageDao = db.cachedMessageDao()

    @Provides fun provideAssetProvenanceDao(db: WalletDatabase):
        app.aroundtheblock.wallet.core.db.dao.AssetProvenanceDao = db.assetProvenanceDao()

    /** Persistent memory for the DigiAsset parent-walk. A process-lifetime store would leave a
     *  deep transfer chain re-walking from zero after every restart, which is how a transferred
     *  asset ended up with no name and no artwork. */
    @Provides @Singleton
    fun provideProvenanceStore(
        dao: app.aroundtheblock.wallet.core.db.dao.AssetProvenanceDao,
    ): app.aroundtheblock.wallet.core.asset.ProvenanceStore =
        app.aroundtheblock.wallet.core.asset.RoomProvenanceStore(dao)

    @Provides @Singleton
    fun provideAssetManager(
        utxoDao: UtxoDao,
        transactionDao: TransactionDao,
        metadataDao: AssetMetadataDao,
        metadataService: AssetMetadataService,
        assetNetworkClient: app.aroundtheblock.wallet.core.asset.network.AssetNetworkClient,
        outgoing: app.aroundtheblock.wallet.core.OutgoingTxStore,
        persister: app.aroundtheblock.wallet.core.WalletTxPersister,
        provenanceStore: app.aroundtheblock.wallet.core.asset.ProvenanceStore,
        @ApplicationContext context: Context,
        okHttpClient: OkHttpClient,
    ): AssetManager = AssetManager(
        utxoDao = utxoDao,
        transactionDao = transactionDao,
        metadataDao = metadataDao,
        metadataService = metadataService,
        assetNetworkClient = assetNetworkClient,
        outgoingTxStore = outgoing,
        walletTxPersister = persister,
        provenanceStore = provenanceStore,
        // Proofs that an asset transaction's last output carries no units, kept across restarts
        // so the startup replay does not hold that output out again.
        remainderProofs = app.aroundtheblock.wallet.core.asset.PrefsRemainderProofStore(context),
        // What each asset input holds is read from our own indexer, over the injected client
        // (Tor when enabled) with the DigiScope pins added by the client itself.
        assetStackSource = app.aroundtheblock.wallet.core.asset.network.DigiScopeAssetClient(baseClient = okHttpClient),
    )

    @Provides @Singleton
    fun provideAssetHistoryBackfill(
        @ApplicationContext context: Context,
        transactionDao: TransactionDao,
    ): app.aroundtheblock.wallet.core.asset.AssetHistoryBackfill =
        app.aroundtheblock.wallet.core.asset.AssetHistoryBackfill(
            context,
            transactionDao,
            app.aroundtheblock.wallet.core.asset.DigiAssetDecoder()
        )
}
