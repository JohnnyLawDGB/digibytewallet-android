package app.aroundtheblock.wallet.core.media

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.AndroidWalletDataEraser
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.FilePrefsFactory
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.WipeReport
import app.aroundtheblock.wallet.core.asKeystoreAliases
import app.aroundtheblock.wallet.core.digiscope.HubTokenStore
import app.aroundtheblock.wallet.core.filePrefsContext
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.sync.ChainTipStore
import app.aroundtheblock.wallet.core.tor.TorRoute
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.RemoveResult
import app.aroundtheblock.wallet.core.wallets.WalletHousekeeping
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletRemoval
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStoreEraser
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.core.wallets.WipeOwedStores
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Media files go with their wallet: the first per-wallet store in cacheDir, erased and read back like the others. */
class AssetMediaWipeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        reset()
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun tearDown() { unmockkStatic(Log::class); reset() }

    /** What a new process starts with. */
    private fun reset() {
        ActiveWallet.resetForTest(); ChainTipStore.invalidateCache(); WipeOwedStores.resetForTest()
        AssetMediaStores.resetForTest(); WipeGuard.resetForTest()
    }

    private inner class Device {
        val root: File = tmp.newFolder()
        val ctx: Context
        val prefs: FilePrefsFactory
        init { filePrefsContext(root).also { (c, p) -> ctx = c; prefs = p } }
        val vault = FakeVault()
        val aliases = vault.asKeystoreAliases()
        val registry get() = ActiveWallet.registry(ctx)
        val cache = File(root, "cache")
        val eraser = WalletStoreEraser(ctx, aliases, { true }, { name -> File(root, "shared_prefs/$name.xml").exists() })
        val b: WalletScope

        init {
            prefs.prefsFor("dgb_wallet_seed").seed("encrypted_seed_v2", "c1")
            val entry = registry.reserve(false, WalletOrigin.CREATED, 1L)!!
            b = WalletScope(entry.id, false)
            prefs.prefsFor(WalletStores.seedRecordPrefs(b)).seed("encrypted_seed_v2", "c2")
            assertTrue(registry.complete(entry.id, makeActive = true))
            ActiveWallet.resetForTest()
            File(cache, "WebView").mkdirs()
        }

        fun plant(vararg dirs: String) = dirs.forEach { File(cache, it).apply { mkdirs() }.let { d -> File(d, "x.media").writeText("x"); File(d, "x.part").writeText("x") } }
        /** Something [name] cannot be deleted over. */
        fun stick(name: String) = File(cache, "$name/held").mkdirs()
        fun left() = cache.list()!!.filter { it != "WebView" }.sorted()

        fun manager() = WalletManager(
            context = ctx, keyStoreManager = keyStoreManagerOver(vault, alias = WalletStores.keyAlias(b)), utxoManager = mockk(relaxed = true),
            dataEraser = AndroidWalletDataEraser(ctx, aliases) {
                HubTokenStore(ctx, WalletScope.legacy(false)) { name -> ctx.getSharedPreferences(name, Context.MODE_PRIVATE) }
            },
            quiesceNative = { }, scope = b, scopeEraser = eraser, keystoreAliases = aliases,
        )

        val everyDir get() = arrayOf("asset_media", "asset_media_testnet", "asset_media_${b.walletId}", "asset_media_${b.walletId}_testnet")
    }

    @Test fun `erasing a wallet takes its media on its network, and no other wallet's`() {
        val d = Device().apply { plant(*everyDir, "asset_media_fedcba9876543210") }
        assertTrue(d.eraser.storesLeft(d.b))
        assertTrue(d.eraser.eraseStoresOnBothNetworks(d.b))
        assertEquals(listOf("asset_media", "asset_media_fedcba9876543210", "asset_media_testnet"), d.left())
        assertTrue("legacy, on both networks", d.eraser.eraseStores(WalletScope.legacy(false)))
        assertEquals(listOf("asset_media_fedcba9876543210"), d.left())
    }

    @Test fun `media that will not go is a store left`() {
        val d = Device().apply { plant(*everyDir) }
        d.stick("asset_media_${d.b.walletId}")
        assertFalse(d.eraser.eraseStores(d.b))
        assertTrue(d.eraser.storesLeft(d.b))
    }

    @Test fun `a full wipe takes every media directory, one no list names included`() = runBlocking {
        val d = Device().apply { plant(*everyDir, "asset_media_fedcba9876543210_testnet") }
        val report = d.manager().wipeWallet()
        assertTrue("$report", report.verified)
        assertEquals(emptyList<String>(), d.left())
        assertTrue("another cache was touched", File(d.cache, "WebView").exists())
    }

    @Test fun `media a wipe cannot delete keeps it unverified, and another wallet's id owed`() = runBlocking {
        for (stuck in listOf("asset_media", "asset_media_fedcba9876543210", "B")) {
            reset()
            val d = Device()
            val name = if (stuck == "B") "asset_media_${d.b.walletId}" else stuck
            d.stick(name)
            val report = d.manager().wipeWallet()
            assertTrue(report.seedGone)
            assertFalse("$name is left, yet the wipe verified", report.verified)
            assertEquals(listOf(name), d.left())
            assertEquals(if (stuck == "B") listOf(d.b.walletId) else emptyList<String>(), WipeOwedStores.ids(d.ctx))

            File(d.cache, "$name/held").delete()
            reset()
            assertTrue("the next launch's wipe finishes it", d.manager().wipeWallet().verified)
            assertEquals(emptyList<String>(), d.left())
        }
    }

    // ── a download that is running ─────────────────────────────────────────────

    /** Runs [during] while a file is arriving for the device's active wallet, and says how the download ended. */
    private fun whileDownloading(d: Device, during: suspend (AssetMediaDownloads) -> Unit): MediaOutcome = runBlocking {
        val cid = MediaTestFiles.cid(MediaTestFiles.good)
        MediaServer { method, out ->
            out.head("200 OK", "Content-Length: ${1 shl 20}")
            if (method == "GET") while (true) { out.write(ByteArray(64)); out.flush(); Thread.sleep(20) }
        }.use { server ->
            val downloads = AssetMediaDownloads(
                d.b.walletId, AssetMediaFetcher(OkHttpClient(), server.gateway), AssetMediaCache(d.ctx, d.b),
                { TorRoute.Direct }, flowOf(TorRoute.Direct), { false }, MutableStateFlow(WalletState.Unlocked),
            )
            val yes = object : MediaConsent {
                override suspend fun directWithTorOn() = true
                override suspend fun download(size: AgreedSize, route: TorRoute) = true
            }
            withTimeout(20_000) {
                val started = CompletableDeferred<Unit>()
                val result = async(Dispatchers.Default) { downloads.fetch(cid, yes) { started.complete(Unit) } }
                started.await()
                assertEquals("precondition", listOf("asset_media_${d.b.walletId}"), d.left())
                during(downloads)
                val outcome = result.await()
                assertEquals("the closed store took another download", MediaOutcome.Stopped(MediaStop.CLOSED), downloads.fetch(cid, yes))
                outcome
            }
        }
    }

    @Test fun `a wipe stops the download first, and nothing of it is left or comes back`() {
        val d = Device()
        val outcome = whileDownloading(d) { downloads ->
            val manager = d.manager()
            manager.addSessionStop(downloads)
            val report = manager.wipeWallet()
            assertTrue("$report", report.verified)
            assertEquals(emptyList<String>(), d.left())
        }
        assertEquals(MediaOutcome.Stopped(MediaStop.CLOSED), outcome)
        assertEquals(emptyList<String>(), d.left())
    }

    @Test fun `an erase stops the download itself, whoever calls it`() {
        for (erase in listOf<(Device) -> Boolean>(
            { it.eraser.eraseStores(it.b) },
            { d -> AndroidWalletDataEraser(d.ctx, d.aliases) { error("not asked") }.eraseAssetMedia() },
        )) {
            reset()
            val d = Device()
            assertEquals(MediaOutcome.Stopped(MediaStop.CLOSED), whileDownloading(d) { assertTrue(erase(d)); assertEquals(emptyList<String>(), d.left()) })
            assertEquals(emptyList<String>(), d.left())
        }
    }

    @Test fun `an erase and a removal end what is playing first, and nothing plays that wallet's files after`() = runBlocking<Unit> {
        for (erase in listOf<suspend (Device) -> Unit>(
            { it.eraser.eraseStores(it.b) },
            { d -> AndroidWalletDataEraser(d.ctx, d.aliases) { error("not asked") }.eraseAssetMedia() },
            { d -> d.manager().wipeWallet() },
            { d -> removal(d).remove(d.b.walletId, "B", "B") },
        )) {
            reset()
            val d = Device()
            d.plant("asset_media_${d.b.walletId}")
            val seen = ArrayList<Pair<MediaStop, List<String>>>()
            val reader = AssetMediaStores.Reader { seen += it to d.left() }
            assertTrue(AssetMediaStores.register(reader, d.b.walletId))
            erase(d)
            assertEquals("ended while the file was there", MediaStop.CLOSED to listOf("asset_media_${d.b.walletId}"), seen.firstOrNull())
            assertEquals("a player started after", false, AssetMediaStores.register(reader, d.b.walletId))
        }
    }

    private fun removal(d: Device) = WalletRemoval(d.registry, d.eraser, d.b, wipeAll = { WipeReport(true, true) })

    @Test fun `removing the running wallet closes its store at once, and the next launch erases it`() {
        val d = Device()
        val outcome = whileDownloading(d) {
            assertEquals(RemoveResult.RemovedRestartNeeded, removal(d).remove(d.b.walletId, "B", "B"))
        }
        assertEquals(MediaOutcome.Stopped(MediaStop.CLOSED), outcome)
        d.plant("asset_media_${d.b.walletId}_testnet", "asset_media")
        reset()
        assertEquals(1, WalletHousekeeping(d.registry, d.eraser).run())
        assertEquals(listOf("asset_media"), d.left())
    }

    @Test fun `a wallet marked for removal, or not the one running, gets no directory`() {
        val d = Device()
        assertNull("not running", AssetMediaCache(d.ctx, WalletScope.legacy(false)).begin("x", 1))
        assertTrue(AssetMediaCache(d.ctx, d.b).begin("x", 1) != null)
        d.cache.listFiles()!!.forEach { it.deleteRecursively() }
        assertTrue(d.registry.markRemoving(d.b.walletId))
        assertNull("marked", AssetMediaCache(d.ctx, d.b).begin("x", 1))
        assertEquals(emptyList<String>(), d.left())
    }
}
