package app.aroundtheblock.wallet.core

import android.util.Log
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.send.FakeWalletSends
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.InFlightSend
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.SendMarks.Kind
import app.aroundtheblock.wallet.core.send.SendMarks.Mark
import app.aroundtheblock.wallet.core.send.SendNotice
import app.aroundtheblock.wallet.core.send.SendNotices
import app.aroundtheblock.wallet.core.send.tx
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade
import app.aroundtheblock.wallet.core.sync.SavedTransactionsStore
import app.aroundtheblock.wallet.core.sync.clearTransactionCacheForRebuild
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStoreEraser
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

/**
 * TX-QUEUE PR 5 (design 7.2): the send marks and the records of sends against every clearing path. The crash-loop
 * breaker is `StaleDataWiperWalletResetTest` (app); the wipe's list is also held by `WipeWritesNothingTest`.
 */
class SendStoresClearingTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        mockkStatic(Log::class)
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
    }
    @After fun tearDown() { HistoryRebuildOnUpgrade.resetProcessStateForTest(); unmockkStatic(Log::class) }

    private val mine = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val other = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private fun seedOf(m: ByteArray) = MessageDigest.getInstance("SHA-512").digest(m)

    private inner class Phone(val scope: WalletScope = WalletScope.legacy(false)) {
        val root = tmp.newFolder()
        private val pair = filePrefsContext(root)
        val ctx = pair.first
        val vault = FakeVault()
        val wallet = FakeWalletSends()
        var derives = true
        val events = mutableListOf<String>()
        var saved = WalletTxPersister.Result.WRITTEN
        var failFirst = 0
        val saver = object : app.aroundtheblock.wallet.core.send.SendOrder.Saver {
            override fun <T> withSaveLock(block: () -> T) = block()
            override fun save() = (if (failFirst-- > 0) WalletTxPersister.Result.FAILED else saved).also { events += "save $it" }
            override fun saveInFlight(txid: String, signedTx: ByteArray) = true
            override fun clearInFlight() = true
            override fun inFlightMayReplace(txid: String) = true
            override fun noteIntent(txid: String) = true
            override fun dropIntent(txid: String) = true
        }
        fun unlock() = assertTrue(wm().restoreFromDisk())
        fun dropFingerprints(v1: String? = null) =
            prefs("dgb_wallet_seed").edit().remove("seed_fingerprint_v2").remove("seed_fingerprint").apply { if (v1 != null) putString("seed_fingerprint", v1) }.commit()
        fun prefs(name: String) = pair.second.prefsFor(name)
        fun marks(s: WalletScope = scope) = SendMarks(ctx, s)
        fun records() = OutgoingTxStore(ctx, scope)
        /** On both networks: a restore marks both, and either file names its owner. */
        fun clearMarks() { marks(WalletScope.legacy(false)).clear(); marks(WalletScope.legacy(true)).clear() }
        fun wm(stopSync: () -> Unit = {}) = WalletManager(
            context = ctx,
            keyStoreManager = keyStoreManagerOver(vault),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            createNative = { _, _ -> true },
            recoverNative = { _, _, _, _ -> true },
            seedNative = { m, _ -> if (derives) seedOf(m) else null },
            rescanNative = { },
            birthHeightNative = { 1L },
            releaseDatabaseKey = { true },
            stopSyncForRebuild = stopSync,
            scope = scope,
            checkpointTimeNative = { 1_400_000_000L + it },
            walletSends = wallet,
            restoreNative = { _, _, _, _ -> true }, stopSyncNative = { }, peerCountNative = { 0 }, loadTxNative = { 0 }, sleep = { },
            sendSaver = { saver },
        )
        fun restore(phrase: String) = wm().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(emptySet()))
        /** A send recorded and unsettled, and one marked removed. */
        fun evidence() {
            assertTrue(marks().add(listOf(Mark(Kind.REMOVED, tx('a'), payee = "dgb1qremoved"))))
            records().record(tx('b'), 5L, 1L, "dgb1qrecorded")
        }
        fun notices() = SendNotices.read(ctx, scope) { HeldTx.NOT_HELD }
    }

    // ── a restore ──

    @Test fun `the same phrase restored over itself keeps the marks and the records`() {
        val p = Phone()
        assertTrue(p.restore(mine)); p.marks().acknowledge(emptyList(), emptyList(), restored = true)
        p.evidence()
        assertTrue(p.restore(mine))
        assertEquals(2, p.notices().size)
        assertFalse("its stores were kept: nothing is lost to a restore", SendNotice.Restored in p.notices())
        assertFalse(p.prefs("dgb_sync_data").contains("send_history_complete"))
    }

    @Test fun `the same wallet is known by its marks when its record is gone`() {
        val p = Phone()
        p.restore(mine); p.evidence()
        p.prefs("dgb_wallet_seed").edit().clear().commit()
        assertTrue(p.restore(mine))
        assertNotNull(p.records().lookup(tx('b')))
    }

    @Test fun `another phrase clears both, on both networks, and says what a restore cannot show`() {
        val p = Phone()
        p.restore(mine); p.evidence()
        p.marks(WalletScope.legacy(true)).add(listOf(Mark(Kind.NOTE, tx('c'))))
        assertTrue(p.restore(other))
        assertEquals(listOf<SendNotice>(SendNotice.Restored), p.notices())
        assertNull(p.records().lookup(tx('b')))
        assertTrue("the phrase was restored for both networks", p.marks(WalletScope.legacy(true)).read().let { it.restored && it.marks.isEmpty() })
    }

    @Test fun `a first restore on a phone says it too, and only until acknowledged`() {
        val p = Phone()
        p.restore(mine)
        assertEquals(listOf<SendNotice>(SendNotice.Restored), p.notices())
        SendNotices.understood(p.ctx, p.scope, p.notices())
        assertEquals(emptyList<SendNotice>(), p.notices())
    }

    @Test fun `an identity that cannot be worked out deletes nothing and shows no payee`() {
        val p = Phone()
        p.restore(mine); p.evidence()
        p.derives = false
        assertTrue(p.restore(other))
        assertEquals(listOf<SendNotice>(SendNotice.Unreadable), p.notices())
        assertNotNull(p.records().lookup(tx('b')))
        assertFalse(p.prefs("dgb_send_marks").all.isEmpty())
    }

    @Test fun `a created wallet has neither, and no restored mark`() {
        val p = Phone()
        p.restore(mine); p.evidence()
        assertTrue(p.wm().createWallet(other))
        assertEquals(emptyList<SendNotice>(), p.notices())
        assertNull(p.records().lookup(tx('b')))
    }

    @Test fun `a wallet added from its phrase is restored, a created one is not`() {
        val scope = WalletScope("0123456789abcdef", testnet = false)
        val p = Phone(scope)
        assertTrue(p.wm().storeRecordOnly(mine, null, 1L, app.aroundtheblock.wallet.core.wallets.WalletOrigin.RESTORED, WalletIdentityProperties.forRestoredUnasked(emptySet())))
        assertTrue(p.prefs("dgb_send_marks_0123456789abcdef").contains("restored"))
        val q = Phone(scope)
        assertTrue(q.wm().storeRecordOnly(mine, null, 1L, app.aroundtheblock.wallet.core.wallets.WalletOrigin.CREATED, WalletIdentityProperties.forCreated()))
        assertFalse(q.marks().read().restored)
    }

    // ── the rebuild ──

    @Test fun `the rebuild notes the sends in flight before it clears, and keeps the marks`() {
        val p = Phone()
        p.restore(mine); p.marks().acknowledge(emptyList(), emptyList(), true); p.evidence()
        p.wallet.row(tx('d'))
        InFlightSend.write(p.ctx, InFlightSend.Record(tx('b'), ByteArray(4), 1L), p.scope)
        assertTrue(p.wm().rebuildFromChainRescan())
        assertNull("the records go", p.records().lookup(tx('b')))
        assertFalse("the in-flight record goes", InFlightSend.file(p.ctx, p.scope).exists())
        assertEquals(
            listOf(SendNotice.Removed::class, SendNotice.Missing::class, SendNotice.Missing::class),
            p.notices().map { it::class },
        )
        assertEquals("dgb1qrecorded", p.marks().read().of(Kind.NOTE).single { it.txid == tx('b') }.payee)
        // Found again by the scan: nothing to say.
        assertEquals(1, SendNotices.read(p.ctx, p.scope) { if (it == tx('a')) HeldTx.NOT_HELD else 24_000_000L }.size)
    }

    private fun assertNotRebuilt(p: Phone) {
        assertFalse(p.wm().rebuildFromChainRescan())
        assertNotNull(p.records().lookup(tx('b')))
        assertTrue(SavedTransactionsStore.file(p.ctx, p.scope).exists())
        assertFalse("the rerun was armed", HistoryRebuildOnUpgrade.isInProgress(p.ctx, scope = p.scope))
    }

    private fun readyToRebuild() = Phone().apply {
        restore(mine); evidence()
        SavedTransactionsStore.write(ctx, byteArrayOf(0, 0, 0, 0), SavedTransactionsStore.currentEpoch(), scope)
    }

    @Test fun `notes that do not land stop the rebuild, nothing cleared`() =
        assertNotRebuilt(readyToRebuild().apply { prefs("dgb_send_marks").refuseWrites = true })

    @Test fun `a wallet whose sends cannot be read stops the rebuild, nothing cleared`() =
        assertNotRebuilt(readyToRebuild().apply { wallet.list = null })

    @Test fun `the one-time rebuild's clear keeps marks and records`() {
        val p = Phone().apply { restore(mine); evidence() }
        assertTrue(clearTransactionCacheForRebuild(p.ctx, p.scope))
        assertNotNull(p.records().lookup(tx('b')))
        assertTrue(p.marks().read().has(Kind.REMOVED, tx('a')))
    }

    // ── erases ──

    @Test fun `removing a wallet and the full wipe leave no marks on either network`() {
        val scope = WalletScope("0123456789abcdef", testnet = false)
        val p = Phone(scope)
        for (n in listOf("dgb_send_marks_0123456789abcdef", "dgb_send_marks_0123456789abcdef_testnet")) p.prefs(n).seed("held", "x")
        assertTrue(WalletStoreEraser(p.ctx, p.vault.asKeystoreAliases(), { true }, { name -> java.io.File(p.root, "shared_prefs/$name.xml").exists() })
            .eraseStoresOnBothNetworks(scope))
        val legacy = Phone()
        for (n in listOf("dgb_send_marks", "dgb_send_marks_testnet", "dgb_outgoing_tx")) legacy.prefs(n).seed("held", "x")
        assertTrue(AndroidWalletDataEraser(legacy.ctx, legacy.vault.asKeystoreAliases(), { mockk(relaxed = true) }).eraseOutgoingTx())
        for (q in listOf(p, legacy)) {
            assertEquals(emptyList<String>(), java.io.File(q.root, "shared_prefs").list().orEmpty().filter { "send_marks" in it || "outgoing" in it })
        }
    }

    // ── an unlock ──

    private fun Phone.kept() = records().lookup(tx('b')) != null && marks().read().has(Kind.REMOVED, tx('a'))

    @Test fun `unlocking the same wallet keeps its evidence, whatever fingerprints its record holds`() {
        val v1 = SeedFingerprint.v1(mine.toByteArray())
        for (change in listOf<Phone.() -> Unit>({}, { dropFingerprints() }, { dropFingerprints(v1) }, { dropFingerprints("another") })) {
            val p = Phone(); p.restore(mine); p.evidence(); p.change()
            p.unlock()
            assertTrue(p.kept())
        }
        // Only the records of sends, and nothing says whose: unknown is not changed.
        val q = Phone(); q.restore(mine); q.clearMarks(); q.records().record(tx('b'), 5L, 1L, "dgb1qb"); q.dropFingerprints()
        q.unlock()
        assertEquals("dgb1qb", (q.notices().single() as SendNotice.Missing).send.payee)
    }

    @Test fun `a same-phrase restore that could not tell keeps the evidence through the next unlock`() {
        val p = Phone(); p.restore(mine); p.evidence(); p.derives = false
        p.restore(mine); p.derives = true
        p.unlock()
        assertTrue(p.kept()); assertNull(p.records().owner())
    }

    @Test fun `another phrase restored without telling sees no payee at the next unlock, and is warned`() {
        for (marksToo in listOf(true, false)) for (known in listOf(true, false)) {
            val p = Phone(); p.restore(mine); p.evidence()
            if (!marksToo) p.clearMarks()
            if (!known) p.dropFingerprints()
            p.derives = false; p.restore(other); p.derives = true
            p.unlock()
            assertEquals("marks=$marksToo known=$known", listOf<SendNotice>(SendNotice.Restored), p.notices())
            assertTrue(p.records().allTxids().isEmpty())
        }
    }

    @Test fun `a record that contradicts itself is not opened, and nothing is erased`() {
        val p = Phone(); p.restore(mine); p.evidence()
        p.prefs("dgb_wallet_seed").edit().putString("seed_fingerprint_v2", "another").commit()
        assertFalse(p.wm().restoreFromDisk())
        assertNotNull(p.records().lookup(tx('b'))); assertFalse(p.prefs("dgb_send_marks").all.isEmpty())
    }

    @Test fun `an unlock gives a send whose removal did not finish back to the sweep`() {
        val p = Phone(); p.restore(mine); p.evidence(); p.wallet.held[tx('a')] = 0L
        p.unlock()
        assertFalse(p.marks().blocksRepublish(tx('a')))
        assertTrue(p.marks().read().has(Kind.NOTE, tx('a')))
        // Above the checkpoint limit a finished one is finished again.
        p.marks().clear(); p.marks().add(listOf(Mark(Kind.REMOVED, tx('a'), finished = true)))
        p.prefs("dgb_diag").edit().putBoolean("tx_checkpoint_refused", true).commit()
        p.unlock()
        assertEquals(listOf(tx('a')), p.wallet.removed)
        assertTrue(p.marks().read().has(Kind.REMOVED, tx('a')))
    }

    // ── the user's "clear stuck sends" ──

    private fun stuck() = Phone().apply {
        restore(mine); marks().clear()
        for (t in listOf(tx('a'), tx('b'))) { wallet.row(t); wallet.invalid += t; wallet.spends[t] = listOf("${t.reversed()}x|0"); records().record(t, 5L, 1L, "dgb1q") }
    }
    private fun Phone.clearStuck() = kotlinx.coroutines.runBlocking { wm().clearStuckSends() }

    @Test fun `clearing stuck sends marks and saves each, and counts only what is gone for good`() {
        val p = stuck()
        assertEquals(2, p.clearStuck().dropped)
        assertEquals(2, p.marks().read().of(Kind.REMOVED).size)
        assertTrue(p.records().allTxids().isEmpty())
        val refused = stuck().apply { wallet.removes = false }
        refused.clearStuck().let { assertEquals(0, it.dropped); assertEquals(2, it.kept) }
        assertEquals(2, refused.records().allTxids().size)
        val unsaved = stuck().apply { saved = WalletTxPersister.Result.FAILED }
        unsaved.clearStuck().let { assertEquals(0, it.dropped); assertEquals(2, it.kept) }
        assertEquals("its records are what the next start needs", 2, unsaved.records().allTxids().size)
        // The last try lands.
        val late = stuck().apply { failFirst = 2 }
        late.clearStuck().let { assertEquals(2, it.dropped); assertEquals(0, it.kept) }
        assertTrue(late.records().allTxids().isEmpty())
    }

    @Test fun `a wipe that begins while stuck sends are cleared stops it, its last save included`() {
        val p = stuck()
        p.wallet.onRemove = { WipeGuard.begin(); WipeGuard.end() }
        val r = p.clearStuck()
        assertEquals(0, r.dropped); assertEquals("the second was not even looked at", 1, r.kept)
        assertEquals("one was under way, the next not begun", listOf(tx('a')), p.wallet.removed)
        assertFalse(p.events.any { it.startsWith("save") })
    }
}
