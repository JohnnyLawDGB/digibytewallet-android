package app.aroundtheblock.wallet.core

import android.util.Log
import app.aroundtheblock.wallet.core.digiscope.HubTokenStore
import app.aroundtheblock.wallet.core.security.KeyStoreManager
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinStore
import app.aroundtheblock.wallet.core.settings.AutoLockPrefs
import app.aroundtheblock.wallet.core.settings.PricePrefs
import app.aroundtheblock.wallet.core.sync.CfAbandonmentStore
import app.aroundtheblock.wallet.core.sync.CfScanLedgerStore
import app.aroundtheblock.wallet.core.sync.FilterHeaderStore
import app.aroundtheblock.wallet.core.sync.SavedBlockStore
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies the complete destructive routine [WalletManager.wipeWallet] runs — the
 * single path shared by the manual Settings wipe and the PIN wipe-after-N backstop —
 * and the one sequence every entry point runs around it, [WalletManager.wipeThenReleasePin].
 *
 * What is established here:
 *  - a wipe reports success only when the seed is gone by READ-BACK (no saved wallet, no
 *    seed key alias) and every store reported cleared;
 *  - the PIN store is cleared only after that;
 *  - one wipe covers both networks' stores, the leftover per-wallet state, the Hub token
 *    and the identity sessions.
 *
 * Pure JVM: the native quiesce is injected (so NativeBridge's `System.loadLibrary` never
 * runs); the data-erasure side effects are either captured by a fake [WalletDataEraser]
 * whose invocation order is asserted (seed FIRST) or driven through the real
 * [AndroidWalletDataEraser] over in-memory preferences and a scratch directory.
 */
class WalletWipeTest {

    /** The guard outlives a wipe in this JVM. */
    @org.junit.After fun releaseTheWipeGuard() = app.aroundtheblock.wallet.core.WipeGuard.resetForTest()

    @get:Rule val tmp = TemporaryFolder()

    @Before fun silenceLog() {
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun restoreLog() = unmockkStatic(Log::class)

    /** Records each step; a step named in [refuses] reports false, one in [throws] throws. */
    private class RecordingEraser(
        private val refuses: Set<String> = emptySet(),
        private val throws: Set<String> = emptySet(),
    ) : WalletDataEraser {
        val calls = mutableListOf<String>()
        private fun step(name: String): Boolean {
            calls += name
            if (name in throws) throw IllegalStateException("store unavailable")
            return name !in refuses
        }
        override fun eraseSeedCiphertext() = step("seed")
        override fun eraseSyncData() = step("sync")
        override fun eraseBloomPeerCache() = step("bloom")
        override fun eraseWatchedAddresses() = step("watched")
        override fun eraseOutgoingTx() = step("outgoing")
        override fun eraseCfSyncState() = step("cfsync")
        override fun eraseDatabase() = step("db")
        override fun eraseLeftoverState() = step("leftover")
        override fun eraseHubSession() = step("hub")
        override fun eraseAssetMedia() = step("media")
    }

    private val allSteps = listOf("seed", "sync", "bloom", "watched", "outgoing", "cfsync", "db", "leftover", "hub", "media")

    private fun walletManager(
        // In-memory prefs, so the registry's clear (done by the manager itself) can land.
        ctx: android.content.Context = wipeTestContext(InMemoryPrefsFactory(), tmp.newFolder()),
        eraser: WalletDataEraser,
        ksm: KeyStoreManager = mockk(relaxed = true),
        um: UtxoManager = mockk(relaxed = true),
        quiesce: () -> Unit = { /* no-op: keep the native lib out of this JVM test */ },
        identitySessions: IdentitySessionWipe = IdentitySessionWipe { true },
        markErasureOwed: () -> Unit = {},
        // The legacy wallet's seed key aliases, the only wallet on this device.
        keystore: KeystoreAliases = FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS),
    ) = WalletManager(
        context = ctx,
        keyStoreManager = ksm,
        utxoManager = um,
        dataEraser = eraser,
        quiesceNative = quiesce,
        identitySessions = identitySessions,
        markErasureOwed = markErasureOwed,
        keystoreAliases = keystore,
        allWalletIds = { listOf(app.aroundtheblock.wallet.core.wallets.WalletIds.LEGACY) },
    )

    /** A PIN store as it stands after the tenth wrong PIN with wipe-after-N on. */
    private fun trippedPinStore() = RecordingPinStore().apply {
        map["pin_hash"] = "00"
        map["pin_salt"] = "00"
        map["pin_method"] = "pbkdf2"
        map["pin_fail_count"] = PinManager.WIPE_THRESHOLD
        map["pin_wipe_after_n"] = true
        map["pin_wipe_pending"] = true
    }

    // ── the routine itself ───────────────────────────────────────────────────

    @Test fun wipeClearsSeedDbWatchedOutgoingFilterHeadersSeedFirst() = runTest {
        val eraser = RecordingEraser()
        val keystore = FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS)
        val um = mockk<UtxoManager>(relaxed = true)
        // In-memory context: no native. AndroidWalletDataEraser is NOT constructed (we inject the fake).
        val wm = walletManager(eraser = eraser, um = um, keystore = keystore)

        val report = wm.wipeWallet()

        // Seed ciphertext cleared FIRST (crash-safety invariant).
        assertEquals("seed", eraser.calls.first())
        // Every privacy-sensitive + regenerable store is destroyed.
        assertTrue("missing erase steps: ${eraser.calls}", eraser.calls.containsAll(allSteps))
        // UTXO cache + seed Keystore key destroyed.
        coVerify(exactly = 1) { um.clearAll() }
        assertEquals(emptySet<String>(), keystore.aliases)
        // State reset to no-wallet.
        assertTrue(wm.walletState.value is WalletState.NoWallet)
        assertTrue("a clean wipe must report itself verified: $report", report.verified)
    }

    /** TX-QUEUE PR 5: from before the first session stops until the last step, no step of this process may write the
     *  wallet's sends back; a wipe that fails half way lets go as well. */
    @Test fun `the wipe guard stands from the first step to the last, and is let go`() = runTest {
        for (throws in listOf(emptySet(), allSteps.toSet())) {
            val seen = mutableListOf<Boolean>()
            val eraser = RecordingEraser(throws = throws)
            val watching = object : WalletDataEraser by eraser {
                override fun eraseSyncData() = eraser.eraseSyncData().also { seen += WipeGuard.wiping }
                override fun eraseOutgoingTx(): Boolean { seen += WipeGuard.wiping; return eraser.eraseOutgoingTx() }
                override fun eraseHubSession(): Boolean { seen += WipeGuard.wiping; return eraser.eraseHubSession() }
            }
            val wm = walletManager(eraser = watching)
            wm.addSessionStop { seen += WipeGuard.wiping }
            val stop = WipeGuard.stopSince()
            wm.wipeWallet()
            assertTrue("$seen", seen.size >= 3 && seen.all { it })
            assertTrue("an operation under way before it still stops", stop())
            // The fake eraser's seed is gone by what it answers: the guard stands until the process ends.
            assertEquals(throws.isEmpty(), WipeGuard.wiping)
            WipeGuard.resetForTest()
        }
    }

    /** A holder of the save lock may be half way through writing what is about to be erased: the wipe waits for it. */
    @Test fun `the wipe waits for the holder of the save lock before it stops or erases anything`() = runTest {
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val held = java.util.concurrent.CountDownLatch(1)
        val writer = Thread {
            WalletTxPersister.withSaveLock(app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)) {
                held.countDown()
                while (!WipeGuard.wiping) Thread.sleep(5)
                Thread.sleep(200)
                order += "the writer let go"
            }
        }.apply { start() }
        held.await()
        val wm = walletManager(eraser = object : WalletDataEraser by RecordingEraser() {
            override fun eraseSeedCiphertext(): Boolean { order += "erase"; return true }
        })
        wm.addSessionStop { order += "stop" }
        wm.wipeWallet()
        writer.join()
        assertEquals(listOf("the writer let go", "stop", "erase"), order)
    }

    /** A cancellation leaves the wipe by a throw. Whether the wallet is still on the device decides the guard. */
    @Test fun `a wipe that throws leaves the guard set only when the seed is gone`() = runTest {
        for (gone in listOf(true, false)) {
            val prefs = InMemoryPrefsFactory()
            if (!gone) prefs.prefsFor("dgb_wallet_seed").seed("encrypted_seed_v2", "00")
            val wm = walletManager(
                ctx = wipeTestContext(prefs, tmp.newFolder()), eraser = RecordingEraser(),
                um = mockk { io.mockk.coEvery { clearAll() } throws kotlinx.coroutines.CancellationException("the screen went away") },
            )
            assertEquals("precondition", !gone, wm.hasSavedWallet())
            assertTrue(runCatching { wm.wipeWallet() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertEquals(gone, WipeGuard.wiping)
            WipeGuard.resetForTest()
        }
    }

    /** One JVM runs every test class: a wipe that erased its seed must not stop the writers of the next one. */
    @Test fun `every test that wipes releases the guard`() {
        val wipes = java.io.File("src/test/java").walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readLines().any { l -> !l.trimStart().startsWith("*") && !l.trimStart().startsWith("//") && Regex("\\.(wipeWallet\\(\\)|wipeThenReleasePin\\()").containsMatchIn(l) } }.toList()
        assertTrue("the scan is blind", wipes.size >= 8)
        assertEquals(emptyList<String>(), wipes.filterNot { "WipeGuard.resetForTest()" in it.readText() }.map { it.name })
    }

    @Test fun `a step that reports failure makes the wipe report failure`() = runTest {
        for (step in allSteps) {
            val report = walletManager(eraser = RecordingEraser(refuses = setOf(step))).wipeWallet()
            assertFalse("step '$step' reported failure but the wipe reported itself verified", report.verified)
        }
    }

    @Test fun `a step that throws does not stop the steps after it`() = runTest {
        val eraser = RecordingEraser(throws = setOf("sync"))
        val keystore = FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS)

        val report = walletManager(eraser = eraser, keystore = keystore).wipeWallet()

        assertTrue("steps after the throwing one were skipped: ${eraser.calls}", eraser.calls.containsAll(allSteps))
        assertEquals(emptySet<String>(), keystore.aliases)
        assertFalse(report.verified)
    }

    @Test fun `a throwing quiesce does not abort the erasure`() = runTest {
        val eraser = RecordingEraser()
        val keystore = FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS)
        val wm = walletManager(eraser = eraser, keystore = keystore, quiesce = { throw IllegalStateException("native layer unavailable") })

        val report = wm.wipeWallet()

        assertTrue("the erasure did not run: ${eraser.calls}", eraser.calls.containsAll(allSteps))
        assertEquals(emptySet<String>(), keystore.aliases)
        assertFalse("a wipe whose native session could not be stopped is not a verified wipe", report.verified)
    }

    @Test fun `seed gone is a read-back, not the erase step's own result`() = runTest {
        // Every step says "done", but the seed store still holds a record when it is read back.
        val prefs = InMemoryPrefsFactory()
        prefs.prefsFor("dgb_wallet_seed").seed("encrypted_seed", "c1")
        val wm = walletManager(ctx = wipeTestContext(prefs, tmp.newFolder()), eraser = RecordingEraser())

        val report = wm.wipeWallet()

        assertFalse("the seed record is still readable, yet the wipe said the seed is gone", report.seedGone)
        assertFalse(report.verified)
        assertTrue("a wallet that is still on disk must not read as no-wallet", wm.walletState.value is WalletState.Locked)
    }

    @Test fun `a seed key alias that is still present means the seed is not gone`() = runTest {
        val stuck = FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS).apply { refuseDeletes = true }
        val report = walletManager(eraser = RecordingEraser(), keystore = stuck).wipeWallet()

        assertFalse(report.seedGone)
        assertFalse(report.verified)
    }

    @Test fun `the seed key goes only once the record's removal is confirmed`() = runTest {
        // The record holds the seed; the key only unwraps it. Until the record's removal is
        // confirmed, the key stays — a wallet whose record is still on the device must still be
        // the wallet its PIN opened before the wipe ran, so a wipe that could not finish can be
        // run again and the owner is never shut out of a wallet that is still there.
        val both = setOf(LEGACY_ALIAS, BOUND_ALIAS)
        for (eraser in listOf(RecordingEraser(refuses = setOf("seed")), RecordingEraser(throws = setOf("seed")))) {
            val keystore = FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS)
            walletManager(eraser = eraser, keystore = keystore).wipeWallet()
            assertEquals(both, keystore.aliases)
        }

        // The write reported success but the record reads back as still there: same rule.
        val prefs = InMemoryPrefsFactory()
        prefs.prefsFor("dgb_wallet_seed").seed("encrypted_seed", "c1")
        val stillThere = FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS)
        walletManager(ctx = wipeTestContext(prefs, tmp.newFolder()), eraser = RecordingEraser(), keystore = stillThere)
            .wipeWallet()
        assertEquals(both, stillThere.aliases)

        // Confirmed gone: the key goes too, so nothing that could unwrap a record left by a
        // wipe cut short stays behind.
        val confirmed = FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS)
        val report = walletManager(eraser = RecordingEraser(), keystore = confirmed).wipeWallet()
        assertEquals(emptySet<String>(), confirmed.aliases)
        assertTrue(report.seedGone)
    }

    @Test fun `the wipe ends the identity sessions and reports their result`() = runTest {
        var calls = 0
        val ok = walletManager(eraser = RecordingEraser(), identitySessions = { calls++; true }).wipeWallet()
        assertEquals("the identity sessions must be ended exactly once per wipe", 1, calls)
        assertTrue(ok.verified)

        val refused = walletManager(eraser = RecordingEraser(), identitySessions = { false }).wipeWallet()
        assertFalse("identity sessions that could not be ended leave the wipe unverified", refused.verified)

        val threw = walletManager(eraser = RecordingEraser(), identitySessions = { throw IllegalStateException() }).wipeWallet()
        assertFalse(threw.verified)
    }

    // ── the sequence every entry point runs ──────────────────────────────────

    @Test fun `a verified wipe releases the owed-wipe flag and then clears the PIN store`() = runTest {
        val store = trippedPinStore()
        val pin = PinManager(store)

        val verified = walletManager(eraser = RecordingEraser()).wipeThenReleasePin(pin).verified

        assertTrue(verified)
        assertFalse(pin.hasPin())
        assertFalse(pin.isWipePending())
        assertEquals(
            "the owed-wipe flag is released by its own write, before the store is cleared",
            listOf("remove:pin_wipe_pending", "clear"), store.writes,
        )
    }

    @Test fun `a verified wipe whose PIN store does not clear is not verified`() = runTest {
        // PIN-STORE review item 2: the old PIN hash and wipe-after-N would stay on disk; the wipe must
        // be reported unfinished so the next launch runs it again.
        val inner = trippedPinStore()
        val store = object : PinStore by inner {
            override fun clear() { throw java.io.IOException("stand-in: the clear did not land") }
        }
        val report = walletManager(eraser = RecordingEraser()).wipeThenReleasePin(PinManager(store))
        assertTrue("the seed is gone", report.seedGone)
        assertFalse("a wipe that left the PIN store on disk reported verified", report.verified)
    }

    @Test fun `a throwing quiesce leaves the PIN and its counters in place`() = runTest {
        val store = trippedPinStore()
        val pin = PinManager(store)
        val wm = walletManager(eraser = RecordingEraser(), quiesce = { throw IllegalStateException("native layer unavailable") })

        val verified = wm.wipeThenReleasePin(pin).verified

        assertFalse(verified)
        assertTrue("the PIN was cleared after an unverified wipe", pin.hasPin())
        assertEquals(PinManager.WIPE_THRESHOLD, store.map["pin_fail_count"])
        assertFalse("no write may clear the PIN store", "clear" in store.writes)
    }

    @Test fun `while the seed is not verifiably gone the PIN, the counters and the owed-wipe flag all stay`() = runTest {
        for ((eraser, keystore) in listOf(
            RecordingEraser(refuses = setOf("seed")) to FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS),
            RecordingEraser(throws = setOf("seed")) to FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS),
            RecordingEraser() to FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS).apply { refuseDeletes = true },
        )) {
            val store = trippedPinStore()
            val pin = PinManager(store)

            val verified = walletManager(eraser = eraser, keystore = keystore).wipeThenReleasePin(pin).verified

            assertFalse(verified)
            assertTrue(pin.hasPin())
            assertTrue("the owed wipe must still be owed at the next launch", pin.isWipePending())
            assertEquals(PinManager.WIPE_THRESHOLD, store.map["pin_fail_count"])
            assertEquals("nothing may be written to the PIN store", emptyList<String>(), store.writes)
        }
    }

    @Test fun `the owed-wipe flag never outlives the seed it was owed for`() = runTest {
        // The seed is verifiably gone but another store refused the write: the wipe is not
        // verified, so the PIN and its counters stay — but a wallet created from here on must
        // not inherit a wipe that was owed to its predecessor.
        val store = trippedPinStore()
        val pin = PinManager(store)

        val verified = walletManager(eraser = RecordingEraser(refuses = setOf("db"))).wipeThenReleasePin(pin).verified

        assertFalse(verified)
        assertTrue(pin.hasPin())
        assertEquals(PinManager.WIPE_THRESHOLD, store.map["pin_fail_count"])
        assertFalse(pin.isWipePending())
        assertEquals(listOf("remove:pin_wipe_pending"), store.writes)
    }

    @Test fun `the one sequence hands back what the wipe established, the seed's read-back with it`() = runTest {
        // Entry points act on the seed's read-back as well as on the verdict: once the seed is gone
        // the app ends the process that held the wallet, whether or not every other store confirmed.
        val clean = walletManager(eraser = RecordingEraser()).wipeThenReleasePin(PinManager(trippedPinStore()))
        assertEquals(WipeReport(seedGone = true, everythingCleared = true), clean)

        val restRefused = walletManager(eraser = RecordingEraser(refuses = setOf("db"))).wipeThenReleasePin(PinManager(trippedPinStore()))
        assertTrue("the seed is gone by read-back, yet the sequence did not say so", restRefused.seedGone)
        assertFalse(restRefused.verified)

        for ((eraser, keystore) in listOf(
            RecordingEraser(refuses = setOf("seed")) to FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS),
            RecordingEraser(throws = setOf("seed")) to FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS),
            RecordingEraser() to FakeKeystore(LEGACY_ALIAS, BOUND_ALIAS).apply { refuseDeletes = true },
        )) {
            val report = walletManager(eraser = eraser, keystore = keystore).wipeThenReleasePin(PinManager(trippedPinStore()))
            assertFalse("a seed still on the device was reported gone", report.seedGone)
            assertFalse(report.verified)
        }

        // A wipe that could not run to its end says nothing is gone.
        val wm = walletManager(eraser = RecordingEraser(), um = mockk<UtxoManager>(relaxed = true).also {
            io.mockk.coEvery { it.clearAll() } throws kotlinx.coroutines.CancellationException("scope gone")
        })
        assertEquals(WipeReport(seedGone = false, everythingCleared = false), wm.wipeThenReleasePin(PinManager(trippedPinStore())))
    }

    // ── the real eraser, over in-memory preferences and a scratch directory ──

    private val networks = listOf("", "_testnet")

    private class FakeKeystore(vararg present: String) : KeystoreAliases {
        val aliases = present.toMutableSet()
        /** A Keystore that keeps every alias it is asked to delete. */
        var refuseDeletes = false
        override fun contains(alias: String) = alias in aliases
        override fun delete(alias: String) { if (!refuseDeletes) aliases.remove(alias) }
        override fun aliases(): List<String> = aliases.toList()
    }

    private inner class Device {
        val prefs = InMemoryPrefsFactory()
        val root: File = tmp.newFolder()
        val ctx = wipeTestContext(prefs, root)
        val keystore = FakeKeystore(
            KeyStoreManager.KEY_ALIAS, KeyStoreManager.KEY_ALIAS + KeyStoreManager.AUTH_ALIAS_SUFFIX, "dgb_db_passphrase",
        )
        val hubLegacy get() = prefs.prefsFor(HubTokenStore.LEGACY_PREFS_NAME)
        val hubSecure get() = prefs.prefsFor(HubTokenStore.SECURE_PREFS_NAME)
        val eraser = AndroidWalletDataEraser(ctx, keystore) { HubTokenStore(hubLegacy, { hubSecure }) }
        val ksm = mockk<KeyStoreManager>(relaxed = true)

        /** Preference stores a wallet leaves behind, every one on both networks where suffixed. */
        val suffixedStores = listOf(
            "dgb_sync_data", "dgb_bloom_peers", "dgb_filter_peers", "dgb_dandelion_peers",
            "dgb_reconcile", "dgb_cf_abandonment", "dgb_history_rebuild",
        )
        val sharedStores = listOf(
            "dgb_watched_addrs", "dgb_outgoing_tx", "dgb_asset_backfill", "dgb_asset_heal", "dgb_db_key", "dgb_diag", "dgb_log_tag",
            // App-wide since multi-wallet step 1, and still reset by the wipe (AutoLockPrefs).
            AutoLockPrefs.PREFS,
            // 4.1.7: the name of a CSV file an export left unfinished.
            "dgb_unfinished_export",
        )

        fun files(): List<File> = networks.flatMap { net ->
            listOf(
                File(ctx.filesDir, "saved_filter_headers$net.bin"),
                File(ctx.filesDir, "saved_cf_ledger$net.bin"),
                File(ctx.filesDir, "saved_blocks$net.bin"),
            ) + listOf("", "-journal", "-shm", "-wal").map { ctx.getDatabasePath("wallet$net.db$it") }
        }

        fun populate() {
            prefs.prefsFor("dgb_wallet_seed").apply { seed("encrypted_seed_v2", "c1"); seed("iv_v2", "c2") }
            prefs.prefsFor("dgb_wallets").seed("registry", "{}")
            networks.forEach { net -> suffixedStores.forEach { prefs.prefsFor(it + net).seed("k", "v") } }
            sharedStores.forEach { prefs.prefsFor(it).seed("k", "v") }
            prefs.prefsFor("dgb_settings").apply {
                seed("cf_birth_height", 21_000_000L)
                seed("app_language", "de")
                seed("dgb_network_testnet", false)
            }
            // Device settings a wipe keeps: Settings → Display → Show prices, turned OFF here so a
            // wipe that reset it (to the default, on) would be seen, and the balance mask.
            prefs.prefsFor(PricePrefs.PREFS).seed(PricePrefs.KEY_ENABLED, false)
            prefs.prefsFor("dgb_privacy").seed("balance_hidden", true)
            hubLegacy.seed(HubTokenStore.KEY_JWT, "plaintext-token")
            hubSecure.seed(HubTokenStore.KEY_JWT, "token")
            files().forEach { it.writeBytes(byteArrayOf(1, 2, 3)) }
        }

        fun walletManager() = walletManager(ctx = ctx, eraser = eraser, ksm = ksm, keystore = keystore)
    }

    @Test fun `one wipe clears both networks' stores, the leftover state and the hub token`() = runTest {
        val d = Device().apply { populate() }
        // Sanity: the selected network is mainnet, so every `_testnet` store is the OTHER network's.
        assertFalse(isTestnet(d.ctx))

        val report = d.walletManager().wipeWallet()

        val survivors = buildList {
            d.files().filter { it.exists() }.forEach { add("file ${it.name}") }
            (networks.flatMap { net -> d.suffixedStores.map { it + net } } + d.sharedStores + "dgb_wallet_seed" + "dgb_wallets")
                .filter { d.prefs.prefsFor(it).all.isNotEmpty() }
                .forEach { add("prefs $it") }
            if (d.prefs.prefsFor("dgb_settings").contains("cf_birth_height")) add("the scan floor (cf_birth_height)")
            if (d.hubLegacy.contains(HubTokenStore.KEY_JWT)) add("the plaintext hub token")
            if (d.hubSecure.contains(HubTokenStore.KEY_JWT)) add("the hub token")
            d.keystore.aliases.forEach { add("keystore alias $it") }
        }
        assertEquals("left behind by a wipe:\n" + survivors.joinToString("\n"), emptyList<String>(), survivors)
        assertTrue("a wipe that left nothing behind must report itself verified: $report", report.verified)

        // The settings store is NOT wallet state: the language and the network selection stay.
        assertEquals("de", d.prefs.prefsFor("dgb_settings").getString("app_language", null))
        assertTrue(d.prefs.prefsFor("dgb_settings").contains("dgb_network_testnet"))
    }

    /** Owner decision, 2026-11-12: the display currency is a device setting, as Show prices is. */
    @Test fun `a wipe keeps the display currency on both networks`() = runTest {
        val d = Device().apply { populate() }
        val key = app.aroundtheblock.wallet.core.settings.DisplayCurrencyPrefs.KEY
        val name = app.aroundtheblock.wallet.core.settings.DisplayCurrencyPrefs::prefsName
        d.prefs.prefsFor(name("")).seed(key, "EUR")
        d.prefs.prefsFor(name("_testnet")).seed(key, "BTC")

        val report = d.walletManager().wipeWallet()

        assertTrue("a wipe that kept only device settings must still verify: $report", report.verified)
        assertEquals("EUR", d.prefs.prefsFor(name("")).durable[key])
        assertEquals("BTC", d.prefs.prefsFor(name("_testnet")).durable[key])
    }

    /**
     * Before the move the currency lived in the sync blob the wipe clears. A wipe that comes before
     * anything has read it (and so moved it) must move it, not clear it.
     */
    @Test fun `a wipe moves a currency still in the old file instead of clearing it`() = runTest {
        val d = Device().apply { populate() }
        val key = app.aroundtheblock.wallet.core.settings.DisplayCurrencyPrefs.KEY
        val name = app.aroundtheblock.wallet.core.settings.DisplayCurrencyPrefs::prefsName
        d.prefs.prefsFor("dgb_sync_data").seed(key, "JPY")
        d.prefs.prefsFor("dgb_sync_data_testnet").seed(key, "GBP")

        val report = d.walletManager().wipeWallet()

        assertTrue("$report", report.verified)
        assertEquals("JPY", d.prefs.prefsFor(name("")).durable[key])
        assertEquals("GBP", d.prefs.prefsFor(name("_testnet")).durable[key])
        assertTrue("the sync blob is still cleared", d.prefs.prefsFor("dgb_sync_data").all.isEmpty())
    }

    /**
     * The auto-lock timeout is app-wide lock policy since multi-wallet step 1 ([AutoLockPrefs]). It went
     * with the wallet database while it lived there, and it goes with the PIN store the wipe releases:
     * the wipe still resets it, to the default, as it always did.
     */
    @Test fun `a wipe resets the auto-lock timeout, as it did when the timeout lived in the wallet database`() = runTest {
        val d = Device().apply { populate() }
        val autoLock = d.prefs.prefsFor(AutoLockPrefs.PREFS)
        autoLock.seed(AutoLockPrefs.KEY_TIMEOUT_MS, 30 * 60_000L)
        autoLock.seed(AutoLockPrefs.KEY_LEGACY_MOVED, true)

        val report = d.walletManager().wipeWallet()

        assertTrue("$report", report.verified)
        assertEquals("the wipe left the auto-lock timeout", emptyMap<String, Any?>(), autoLock.durable)
        assertEquals(null, AutoLockPrefs.storedTimeoutMs(d.ctx))
    }

    @Test fun `a wipe keeps the Show prices switch but not the cached price`() = runTest {
        val d = Device().apply { populate() }

        val report = d.walletManager().wipeWallet()

        assertTrue("a wipe that kept only device settings must still verify: $report", report.verified)
        // Owner decision, 2026-11-09: the switch survives a wipe or a restore, as the own node and
        // the balance mask do. Off before the wipe, off after it — not reset to the default (on).
        val price = d.prefs.prefsFor(PricePrefs.PREFS)
        assertTrue("the wipe removed the Show prices switch", price.contains(PricePrefs.KEY_ENABLED))
        assertFalse("the wipe turned Show prices back on", price.getBoolean(PricePrefs.KEY_ENABLED, true))
        assertEquals(false, price.durable[PricePrefs.KEY_ENABLED])
        assertTrue("the wipe changed the balance mask", d.prefs.prefsFor("dgb_privacy").getBoolean("balance_hidden", false))
        // The cached price is NOT a setting: it is Room's price_cache, in the wallet database, and
        // every file of that database is gone on both networks.
        val dbFiles = networks.flatMap { net -> listOf("", "-journal", "-shm", "-wal").map { d.ctx.getDatabasePath("wallet$net.db$it") } }
        assertEquals("the price cache (wallet database) survived the wipe", emptyList<File>(), dbFiles.filter { it.exists() })
    }

    @Test fun `a failed commit makes the wipe report failure`() = runTest {
        val everyStore = Device().run {
            networks.flatMap { net -> suffixedStores.map { it + net } } + sharedStores +
                listOf("dgb_wallet_seed", "dgb_settings", HubTokenStore.LEGACY_PREFS_NAME, HubTokenStore.SECURE_PREFS_NAME)
        }
        for (store in everyStore) {
            val d = Device().apply { populate(); prefs.refuseWritesTo(store) }

            val report = d.walletManager().wipeWallet()

            assertFalse("'$store' refused the write but the wipe reported itself verified", report.verified)
        }
    }

    @Test fun `a seed store that refuses the write is not a seed that is gone`() = runTest {
        // The in-memory view of a preferences file shows an edit even when the write did not land,
        // so the read-back alone would say "gone" about a record a restart brings back.
        val d = Device().apply { populate(); prefs.refuseWritesTo("dgb_wallet_seed") }
        val store = trippedPinStore()
        val pin = PinManager(store)

        val verified = d.walletManager().wipeThenReleasePin(pin).verified

        assertFalse(verified)
        assertTrue("the durable copy still holds the seed", d.prefs.prefsFor("dgb_wallet_seed").durable.containsKey("encrypted_seed_v2"))
        assertTrue(pin.hasPin())
        assertTrue(pin.isWipePending())
        // The wallet the PIN opened before this run still opens: the key that unwraps the record
        // the wipe could not remove is still there, so the wipe can be run again and succeed.
        assertEquals(
            "a record that is still on the device must still have the key that opens it",
            setOf(KeyStoreManager.KEY_ALIAS, KeyStoreManager.KEY_ALIAS + KeyStoreManager.AUTH_ALIAS_SUFFIX),
            d.keystore.aliases.filter { it.startsWith(KeyStoreManager.KEY_ALIAS) }.toSet(),
        )
    }

    @Test fun `an owed wipe that will not complete still has a way out`() = runTest {
        // A store that permanently refuses its write would otherwise make every retry report the
        // same thing for ever, on a screen that takes no credential while a wipe is owed. The
        // wallet is still on the device here, so the way out is the PIN that has always opened it:
        // the owed wipe stays owed and the screen stands down (it is the unlock screen that counts
        // the attempts, this decides what the bound means).
        val stillHere = Device().apply { populate(); prefs.refuseWritesTo("dgb_wallet_seed") }
        val heldStore = trippedPinStore()
        val held = PinManager(heldStore)

        assertFalse(stillHere.walletManager().wipeThenReleasePin(held).verified)
        assertFalse(
            "a wallet that is still on the device is not released, it is opened",
            stillHere.walletManager().releaseOwedWipeIfNoWalletIsLeft(held),
        )
        assertTrue("the wipe is still owed", held.isWipePending())
        assertTrue(held.hasPin())
        assertTrue(
            "the record is still there, whatever this process's view of the store says",
            stillHere.prefs.prefsFor("dgb_wallet_seed").durable.containsKey("encrypted_seed_v2"),
        )

        // And with no record left there is nothing for the owed wipe to hold a screen for: the flag
        // goes, so onboarding can be offered and a wallet made from here on does not inherit it.
        val nothingLeft = Device()
        val store = trippedPinStore()
        val pin = PinManager(store)

        assertTrue(nothingLeft.walletManager().releaseOwedWipeIfNoWalletIsLeft(pin))
        assertFalse(pin.isWipePending())
        assertTrue("the way out must not clear the PIN store", pin.hasPin())
        assertEquals(listOf("remove:pin_wipe_pending"), store.writes)
    }

    @Test fun `a file that cannot be deleted makes the wipe report failure`() = runTest {
        val d = Device().apply { populate() }
        // A non-empty directory where the file should be: File.delete() refuses it.
        val stubborn = CfScanLedgerStore.file(d.ctx)
        stubborn.delete()
        File(stubborn, "child").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }

        val report = d.walletManager().wipeWallet()

        assertFalse(report.verified)
        assertTrue("the rest of the wipe must still have run", report.seedGone)
    }

    /**
     * The order test above proves only that the interface method was CALLED — it would
     * stay green if that method deleted nothing. This drives the real
     * [AndroidWalletDataEraser] against a temp filesDir and asserts the files are gone.
     *
     * The scan ledger matters specifically: it records which heights already had a
     * cfilter evaluated. Surviving a wipe, it tells the NEXT wallet that this wallet's
     * scanned heights are done, so the new wallet's transactions in those blocks are
     * never looked for — a silent, permanent fund-visibility hole. The saved-blocks
     * window (I2 fix — moved to a file alongside the other two) matters the same way:
     * left behind, the next wallet would restore its header chain from a DIFFERENT
     * wallet's chain position. All three files are asserted so none can regress alone.
     */
    @Test fun eraseCfSyncStateDeletesTheHeaderChainScanLedgerAndSavedBlocks() {
        val d = Device()
        val ctx = d.ctx

        val headerChain = FilterHeaderStore.file(ctx)
        val scanLedger = CfScanLedgerStore.file(ctx)
        val savedBlocks = SavedBlockStore.file(ctx)
        headerChain.writeBytes(byteArrayOf(1, 2, 3))
        scanLedger.writeBytes(byteArrayOf(4, 5, 6))
        savedBlocks.writeBytes(byteArrayOf(7, 8, 9))
        d.prefs.prefsFor("dgb_cf_abandonment").apply { seed("band_low", 5L); seed("band_high", 9L) }
        assertTrue("precondition: an abandoned band is recorded", CfAbandonmentStore.band(ctx) != null)
        assertTrue("precondition: header chain exists", headerChain.exists())
        assertTrue("precondition: scan ledger exists", scanLedger.exists())
        assertTrue("precondition: saved blocks exists", savedBlocks.exists())

        assertTrue(d.eraser.eraseCfSyncState())

        assertTrue("filter-header chain survived the wipe", !headerChain.exists())
        assertTrue("CF scan ledger survived the wipe", !scanLedger.exists())
        assertTrue("saved-blocks window survived the wipe", !savedBlocks.exists())
        assertTrue("the abandoned-band record survived the wipe", CfAbandonmentStore.band(ctx) == null)
    }

    // ── 4.1.2 rows 24 / 33: the erasure is owed before anything is erased ─────────────────────────

    /** A process death in the seconds a wipe runs left the Hub token, DB key and database with no retry
     *  once the seed was gone: the mark was written only after the wipe reported. It now comes first. */
    @Test fun `a wipe marks its erasure owed before the first store is erased`() = kotlinx.coroutines.runBlocking {
        val order = mutableListOf<String>()
        val eraser = RecordingEraser()
        val wm = walletManager(eraser = eraser, markErasureOwed = { order += "marked:${eraser.calls.size}" })
        wm.wipeThenReleasePin(PinManager(trippedPinStore()))
        assertEquals("the mark was not written before the eraser's first step", listOf("marked:0"), order)
    }

    /** Releasing an owed wipe that will not verify leaves secrets behind: their erasure stays owed. */
    @Test fun `releasing an owed wipe with no wallet left keeps the erasure owed`() = kotlinx.coroutines.runBlocking {
        var marked = 0
        val wm = walletManager(eraser = RecordingEraser(), markErasureOwed = { marked++ })
        val released = wm.releaseOwedWipeIfNoWalletIsLeft(PinManager(trippedPinStore()))
        assertTrue(released)
        assertEquals(1, marked)
    }
}
