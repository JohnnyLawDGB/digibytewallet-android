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

    /** The guard outlives a wipe in this JVM. */
    @org.junit.After fun releaseTheWipeGuard() = app.aroundtheblock.wallet.core.WipeGuard.resetForTest()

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

    private inner class Phone(
        val scope: WalletScope = WalletScope.legacy(false),
        val root: java.io.File = tmp.newFolder(),
        val vault: FakeVault = FakeVault(),
    ) {
        private val pair = filePrefsContext(root)
        val ctx = pair.first
        val wallet = FakeWalletSends()
        var derives = true
        var onRecover: () -> Boolean = { true }
        var onOpen: () -> Boolean = { true }
        var authBound = true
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
            keyStoreManager = keyStoreManagerOver(vault, authBound = authBound),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { events += "quiesce" },
            createNative = { _, _ -> onRecover() },
            recoverNative = { _, _, _, _ -> onRecover() },
            seedNative = { m, pass -> if (derives) seedOf(m + (pass ?: ByteArray(0))) else null },
            rescanNative = { },
            birthHeightNative = { 1L },
            releaseDatabaseKey = { true },
            stopSyncForRebuild = stopSync,
            scope = scope,
            checkpointTimeNative = { 1_400_000_000L + it },
            walletSends = wallet,
            restoreNative = { _, _, _, _ -> onOpen() }, stopSyncNative = { }, peerCountNative = { 0 }, loadTxNative = { 0 }, sleep = { },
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

    // ── PR 6: the waiting send against every clearing path (design 7.2) ──

    private fun Phone.waiting(s: WalletScope = scope) = app.aroundtheblock.wallet.core.send.WaitingSendStore(ctx, s)
    private fun Phone.storeRequest(s: WalletScope = scope) = assertEquals(
        app.aroundtheblock.wallet.core.send.WaitingSendStore.Stored.STORED,
        waiting(s).store(app.aroundtheblock.wallet.core.send.WaitingSend(app.aroundtheblock.wallet.core.send.WaitingSend.Kind.DGB, "dgb1qwait", 7L, 1L, tx('e'))),
    )

    @Test fun `the same phrase restored keeps the waiting send, which opens with the rebuilt notice`() {
        val p = Phone()
        p.restore(mine); p.storeRequest()
        assertTrue(p.restore(mine))
        val r = p.waiting().read().request
        assertNotNull(r)
        assertTrue("its review opens with the history-rebuilt notice", r!!.historyRebuilt)
    }

    @Test fun `another phrase restored, or a wallet created, clears the waiting send on both networks`() {
        for (other: Phone.() -> Boolean in listOf<Phone.() -> Boolean>({ restore(other) }, { wm().createWallet(other) })) {
            val p = Phone()
            p.restore(mine); p.storeRequest(WalletScope.legacy(false)); p.storeRequest(WalletScope.legacy(true))
            assertTrue(p.other())
            assertTrue(p.prefs("dgb_waiting_send").all.isEmpty())
            assertTrue(p.prefs("dgb_waiting_send_testnet").all.isEmpty())
        }
    }

    // ── F6: the card's advice, "Restore this wallet from its recovery phrase", clears unreadable rolled-back marks ──

    @Test fun `a same-wallet restore deletes the checkpoint first, then clears the rolled-back marks with it`() {
        val p = Phone()
        p.restore(mine)
        SavedTransactionsStore.write(p.ctx, byteArrayOf(0, 0, 0, 0), SavedTransactionsStore.currentEpoch(), p.scope)
        p.prefs("dgb_sync_data").seed(RolledBackSends.KEY, mutableSetOf(tx('f')))
        assertTrue(p.restore(mine))
        assertFalse("the checkpoint went first", SavedTransactionsStore.file(p.ctx, p.scope).exists())
        assertFalse("so the marks went with it", p.prefs("dgb_sync_data").contains(RolledBackSends.KEY))
    }

    @Test fun `marks that cannot be read are cleared once the checkpoint is gone, and only then`() {
        val inner = app.aroundtheblock.wallet.core.sync.FakeSharedPreferences()
        inner.edit().putString(RolledBackSends.KEY, "not a set").putBoolean("has_synced", true).commit()
        // What Android does when a key holds another type: getStringSet throws.
        val unreadable = object : android.content.SharedPreferences by inner {
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                if (key == RolledBackSends.KEY && inner.contains(key)) throw ClassCastException() else inner.getStringSet(key, defValues)
        }
        assertTrue(runCatching { RolledBackSends(unreadable).all() }.isFailure)
        assertFalse("a checkpoint still on disk keeps the file as it is", RolledBackSends.clearSyncFile(unreadable, checkpointGone = false))
        assertTrue(inner.contains(RolledBackSends.KEY))
        assertTrue(RolledBackSends.clearSyncFile(unreadable, checkpointGone = true))
        assertTrue("readable again: no marks", RolledBackSends(unreadable).all().isEmpty())
    }

    @Test fun `an identity that cannot be worked out deletes no waiting send`() {
        val p = Phone()
        p.restore(mine); p.storeRequest()
        p.derives = false
        assertTrue(p.restore(other))
        assertTrue(p.prefs("dgb_waiting_send").contains("request"))
    }

    @Test fun `the rebuild keeps the waiting send and notes it before anything is cleared`() {
        val p = Phone()
        p.restore(mine); p.marks().acknowledge(emptyList(), emptyList(), true); p.storeRequest()
        assertTrue(p.wm().rebuildFromChainRescan())
        assertTrue(p.waiting().read().request!!.historyRebuilt)
    }

    @Test fun `a waiting send whose note does not land stops the rebuild, nothing cleared`() =
        assertNotRebuilt(readyToRebuild().apply { storeRequest(); prefs("dgb_waiting_send").refuseWrites = true })

    @Test fun `an unlock deletes another wallet's waiting send, and keeps its own`() {
        val p = Phone(); p.restore(mine); p.storeRequest()
        p.unlock()
        assertNotNull(p.waiting().read().request)
        p.prefs("dgb_waiting_send").seed("owner", "someone else")
        p.unlock()
        assertTrue(p.prefs("dgb_waiting_send").all.isEmpty())
    }

    @Test fun `removing a wallet and the full wipe leave no waiting send on either network`() {
        val scope = WalletScope("0123456789abcdef", testnet = false)
        val p = Phone(scope)
        for (n in listOf("dgb_waiting_send_0123456789abcdef", "dgb_waiting_send_0123456789abcdef_testnet")) p.prefs(n).seed("held", "x")
        assertTrue(WalletStoreEraser(p.ctx, p.vault.asKeystoreAliases(), { true }, { name -> java.io.File(p.root, "shared_prefs/$name.xml").exists() })
            .eraseStoresOnBothNetworks(scope))
        val legacy = Phone()
        for (n in listOf("dgb_waiting_send", "dgb_waiting_send_testnet")) legacy.prefs(n).seed("held", "x")
        assertTrue(AndroidWalletDataEraser(legacy.ctx, legacy.vault.asKeystoreAliases(), { mockk(relaxed = true) }).eraseOutgoingTx())
        for (q in listOf(p, legacy)) {
            assertEquals(emptyList<String>(), java.io.File(q.root, "shared_prefs").list().orEmpty().filter { "waiting_send" in it })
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
        assertTrue(p.kept()); assertEquals(p.marks().ownerOnDisk(), p.records().owner())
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
        assertTrue(p.prefs("dgb_outgoing_tx").contains("${tx('b')}.sent")); assertFalse(p.prefs("dgb_send_marks").all.isEmpty())
    }

    @Test fun `an unlock gives a send whose removal did not finish back to the sweep`() {
        val p = Phone(); p.restore(mine); p.evidence(); p.wallet.held[tx('a')] = 0L
        p.unlock()
        assertFalse(p.marks().blocksRepublish(tx('a')))
        assertTrue(p.marks().read().has(Kind.NOTE, tx('a')))
        // Above the checkpoint limit a finished one is finished again.
        p.marks().clear(); p.marks().add(listOf(Mark(Kind.REMOVED, tx('a'), overLimit = true)))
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
        p.wallet.onRemove = { WipeGuard.begin(); WipeGuard.end(seedGone = false) }
        val r = p.clearStuck()
        assertEquals(0, r.dropped); assertEquals("the second was not even looked at", 1, r.kept)
        assertEquals("one was under way, the next not begun", listOf(tx('a')), p.wallet.removed)
        assertFalse(p.events.any { it.startsWith("save") })
    }

    // ── what a restore of another phrase leaves when it does not reach its end ──

    private fun Phone.records415(payee: String = "dgb1qold") = prefs("dgb_outgoing_tx").run {
        edit().clear().commit(); seed("${tx('b')}.sent", 5L); seed("${tx('b')}.to", payee)
    }
    private fun Phone.assertNothingOfTheOldWallet() {
        assertTrue("$why ${notices()}", notices().all { it == SendNotice.Restored })
        assertNull(records().lookup(tx('b'))); assertTrue(records().pendingTxids().isEmpty() && records().allTxids().isEmpty())
    }
    private var why = ""

    @Test fun `a process that dies between another phrase's record and the clear shows nothing of the old wallet`() {
        for (old in listOf(true, false)) {
            why = "from 4.1.5: $old"
            val p = Phone(); p.restore(mine); p.evidence(); p.clearMarks(); if (old) p.records415()
            val before = HashMap<String, Any?>(p.prefs("dgb_outgoing_tx").all)
            p.restore(other)
            // As the death leaves it: the new seed record, and the records as they were named before it was stored.
            val named = before + ("owner" to SeedFingerprint.v2(seedOf(mine.toByteArray())))
            p.clearMarks()
            p.prefs("dgb_outgoing_tx").run { edit().clear().commit(); named.forEach { (k, v) -> seed(k, v) } }
            p.assertNothingOfTheOldWallet()
            p.unlock()
            p.assertNothingOfTheOldWallet()
            assertEquals("and the user hears what a restore cannot show", listOf<SendNotice>(SendNotice.Restored), p.notices())
            assertTrue(p.prefs("dgb_outgoing_tx").all.isEmpty())
        }
    }

    @Test fun `an unlock erases another wallet's marks, on whichever network they are`() {
        val both = listOf("dgb_send_marks", "dgb_send_marks_testnet")
        for (left in listOf(both, both.take(1), both.drop(1))) {
            val p = Phone(); p.restore(mine); p.clearMarks()
            for (n in left) p.prefs(n).apply { seed("owner", "them"); seed("note.${tx('c')}", "1|DGB|1|2|||dgb1qthem") }
            p.unlock()
            for (n in both) assertEquals("$left", setOf("owner", "restored"), p.prefs(n).all.keys)
        }
    }

    @Test fun `the records name the old wallet before another phrase's record is stored`() {
        val p = Phone(); p.restore(mine); p.clearMarks(); p.records415()
        val old = SeedFingerprint.v2(seedOf(mine.toByteArray()))
        var ownerAtOpen: String? = "not asked"
        p.onRecover = { ownerAtOpen = p.records().owner(); assertEquals(old, p.prefs("dgb_wallet_seed").getString("seed_fingerprint_v2", null)); true }
        assertTrue(p.restore(other))
        assertEquals(old, ownerAtOpen)
        // They cannot be named: nothing is stored.
        val q = Phone(); q.restore(mine); q.clearMarks(); q.records415()
        q.prefs("dgb_outgoing_tx").refuseWrites = true
        assertFalse(q.restore(other)); assertFalse(q.wm().createWallet(other))
        assertEquals(old, q.prefs("dgb_wallet_seed").getString("seed_fingerprint_v2", null))
        assertNotNull("the old wallet still reads its own", q.records().lookup(tx('b')))
        // Nothing stored after all: as it was.
        val r = Phone(); r.restore(mine); r.clearMarks(); r.records415(); r.dropFingerprints(); r.onRecover = { false }
        assertFalse(r.restore(other))
        assertNull(r.records().owner())
        r.unlock(); assertNotNull(r.records().lookup(tx('b')))
    }

    @Test fun `an erase of the records that does not land leaves nothing to see, now or at the next start`() {
        val p = Phone(); p.restore(mine); p.evidence()
        p.onRecover = { p.prefs("dgb_outgoing_tx").refuseWrites = true; true }
        assertTrue(p.restore(other))
        p.assertNothingOfTheOldWallet()
        // The next start reads the file, which never took the erase.
        val next = Phone(root = p.root, vault = p.vault)
        assertEquals("dgb1qrecorded", next.prefs("dgb_outgoing_tx").getString("${tx('b')}.to", null))
        next.assertNothingOfTheOldWallet()
        next.prefs("dgb_outgoing_tx").refuseWrites = true
        next.unlock(); next.assertNothingOfTheOldWallet()
        // And the one after that can erase it.
        val last = Phone(root = p.root, vault = p.vault)
        last.unlock(); last.assertNothingOfTheOldWallet()
        assertFalse("dgb1qrecorded" in java.io.File(p.root, "shared_prefs").listFiles()!!.joinToString { it.readText() })
    }

    @Test fun `a wallet updated from 4_1_5 keeps its records, which name it from its first unlock`() {
        val p = Phone(); p.restore(mine); p.clearMarks(); p.records415("dgb1qmine")
        assertEquals("dgb1qmine", (p.notices().single() as SendNotice.Missing).send.payee)
        p.unlock()
        assertEquals("dgb1qmine", (p.notices().single() as SendNotice.Missing).send.payee)
        assertEquals(p.prefs("dgb_wallet_seed").getString("seed_fingerprint_v2", null), p.records().owner())
        assertTrue(p.restore(mine)); assertNotNull(p.records().lookup(tx('b')))
    }

    // ── a wallet made after a wipe in the same process ──

    /** The launch that finishes an erasure left owed wipes and runs on: its next wallet must be able to save. */
    @Test fun `a wallet made in a process that wiped can save its sends`() {
        for (make in listOf<Phone.() -> Boolean>({ restore(mine) }, { wm().createWallet(mine) })) {
            val p = Phone()
            val persister = WalletTxPersister(p.ctx, object : WalletTxPersister.Source {
                override fun transactionCount() = 1L
                override fun serialized() = byteArrayOf(1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 7)
            }, scope = p.scope)
            WipeGuard.begin(); WipeGuard.end(seedGone = true)
            assertEquals(WalletTxPersister.Result.ABORTED, persister.persistCheckpoint())
            assertFalse(p.records().noteIntent(tx('a')))
            assertTrue(p.make())
            assertEquals(WalletTxPersister.Result.WRITTEN, persister.persistCheckpoint())
            assertTrue(p.records().noteIntent(tx('a')))
            // Not while a wipe is running.
            WipeGuard.begin(); WipeGuard.newWallet(); assertTrue(WipeGuard.wiping); WipeGuard.end(seedGone = false)
        }
    }

    // ── records that name their wallet without a v2 fingerprint, or not at all ──

    private val v1 = SeedFingerprint.v1(mine.toByteArray())
    /** An old install: records of sends that name no one, and a seed record with [fingerprint] at most. */
    private fun old(fingerprint: String?) = Phone().apply { restore(mine); clearMarks(); records415(); dropFingerprints(fingerprint) }
    /** The process dies inside a restore, after the records were named and before another seed record is stored. */
    private fun Phone.dieInRestore(phrase: String) {
        onRecover = { throw ThreadDeath() }
        try { restore(phrase) } catch (_: ThreadDeath) {}
        onRecover = { true }
        assertNotNull(records().owner())
    }

    @Test fun `a restore that died after naming the records costs the wallet nothing`() {
        for (fingerprint in listOf(null, v1)) {
            val p = old(fingerprint); p.dieInRestore(other)
            assertEquals(fingerprint != null, p.records().owner()!!.startsWith("v1:"))
            p.prefs("dgb_outgoing_tx").refuseNextWrites = 2   // not even when the new name does not land
            p.unlock(); assertTrue("$fingerprint", p.prefs("dgb_outgoing_tx").contains("${tx('b')}.sent"))
            p.unlock()
            assertEquals("$fingerprint", "dgb1qold", (p.notices().single() as SendNotice.Missing).send.payee)
            assertEquals(p.prefs("dgb_wallet_seed").getString("seed_fingerprint_v2", null), p.records().owner())
        }
    }

    @Test fun `named without a v2, the records are still another wallet's once another seed is stored`() {
        for (fingerprint in listOf(null, v1)) for (derives in listOf(true, false)) {
            val p = old(fingerprint); p.prefs("dgb_outgoing_tx").let { file ->
                p.onRecover = { file.refuseWrites = true; true }   // the clear after the new record does not land
                p.derives = derives; assertTrue(p.restore(other)); p.derives = true
                file.refuseWrites = false
            }
            val next = Phone(root = p.root, vault = p.vault)
            assertTrue("precondition: the file still has them", next.prefs("dgb_outgoing_tx").contains("${tx('b')}.sent"))
            why = "$fingerprint $derives"
            if (derives) next.assertNothingOfTheOldWallet()
            next.unlock(); next.assertNothingOfTheOldWallet()
            assertTrue(SendNotice.Restored in next.notices())
        }
    }

    @Test fun `a v1 name is the same wallet only without a passphrase`() {
        for (pass in listOf(null, "x".toByteArray())) {
            val p = old(v1)
            assertTrue(p.wm().recoverWallet(mine, 1_600_000_000L, pass, WalletIdentityProperties.forRestoredUnasked(emptySet())))
            assertEquals(pass == null, p.records().lookup(tx('b')) != null)
            assertEquals(pass != null, p.marks().read().restored)
        }
    }

    /** The same words with a passphrase are another wallet, and the process died before the clear. */
    @Test fun `an unlock does not take a v1 name for a passphrase wallet's own`() {
        val p = old(v1)
        p.onRecover = { p.prefs("dgb_outgoing_tx").refuseWrites = true; true }
        assertTrue(p.wm().recoverWallet(mine, 1_600_000_000L, "x".toByteArray(), WalletIdentityProperties.forRestoredUnasked(emptySet())))
        val next = Phone(root = p.root, vault = p.vault)
        assertTrue("precondition", next.prefs("dgb_outgoing_tx").contains("${tx('b')}.sent"))
        next.unlock()
        next.assertNothingOfTheOldWallet()
        assertTrue(next.prefs("dgb_outgoing_tx").all.isEmpty())
    }

    @Test fun `records that name no one go when the marks or the old fingerprint are another wallet's`() {
        val p = old(null); p.prefs("dgb_send_marks").seed("owner", "them")
        val q = old("another")
        for (x in listOf(p, q)) { x.unlock(); x.assertNothingOfTheOldWallet(); assertTrue(x.prefs("dgb_outgoing_tx").all.isEmpty()) }
    }

    @Test fun `a create that fails takes its name back`() {
        val p = old(null); p.onRecover = { false }
        assertFalse(p.wm().createWallet(other))
        assertNull(p.records().owner())
    }

    @Test fun `a same-phrase restore keeps its own half of the evidence and drops another wallet's`() {
        val p = Phone(); p.restore(mine); p.evidence(); p.records415("dgb1qthem"); p.prefs("dgb_outgoing_tx").seed("owner", "them")
        assertTrue(p.restore(mine))
        assertTrue(p.marks().read().has(Kind.REMOVED, tx('a')))
        assertTrue(p.prefs("dgb_outgoing_tx").all.isEmpty())
    }

    // ── the wipe guard ──

    @Test fun `adding a wallet, or opening one from the disk, releases a guard left set`() {
        val added = Phone(WalletScope("0123456789abcdef", testnet = false))
        WipeGuard.begin(); WipeGuard.end(seedGone = true)
        assertTrue(added.wm().storeRecordOnly(mine, null, 1L, app.aroundtheblock.wallet.core.wallets.WalletOrigin.CREATED, WalletIdentityProperties.forCreated()))
        assertFalse(WipeGuard.wiping)
        val opened = Phone(); opened.restore(mine)
        WipeGuard.begin(); WipeGuard.end(seedGone = true)
        opened.unlock()
        assertFalse(WipeGuard.wiping)
    }

    // ── a seed sealed anew ──

    /** A wallet whose seed is under the legacy key, with no fingerprint, and records named by its seed record. */
    private fun legacySealed() = Phone().apply {
        authBound = false; restore(mine); clearMarks(); records415(); dropFingerprints(); dieInRestore(other)
        assertTrue(records().owner()!!.startsWith("?")); assertTrue(prefs("dgb_wallet_seed").contains("encrypted_seed"))
        authBound = true
    }
    private fun Phone.assertResealed() = assertTrue(prefs("dgb_wallet_seed").contains("encrypted_seed_v2") && !prefs("dgb_wallet_seed").contains("encrypted_seed"))

    @Test fun `records named by a seed record stay this wallet's when its seed is sealed anew`() {
        val p = legacySealed()
        p.wm().decryptStoredMnemonic()!!.fill(0)   // any reader of the seed seals it anew
        p.assertResealed()
        Phone(root = p.root, vault = p.vault).run { unlock(); assertEquals("dgb1qold", records().lookup(tx('b'))!!.toAddress) }
        // A death between the naming and the sealing: the old record is still the one.
        val q = legacySealed()
        q.prefs("dgb_wallet_seed").refuseNextWrites = 1
        q.wm().decryptStoredMnemonic()!!.fill(0)
        Phone(root = q.root, vault = q.vault).run { unlock(); assertEquals("dgb1qold", records().lookup(tx('b'))!!.toAddress) }
    }

    /** The new name is refused and the seed is sealed anew in the same unlock: only the name read first still matches. */
    @Test fun `an unlock reads the seed record's name before it can seal the seed anew`() {
        val p = legacySealed()
        p.prefs("dgb_outgoing_tx").refuseWrites = true
        p.unlock(); p.assertResealed()
        assertEquals("dgb1qold", p.records().lookup(tx('b'))!!.toAddress)
        p.prefs("dgb_outgoing_tx").refuseWrites = false
        assertTrue(p.records().noteIntent(tx('a')))
        assertEquals(p.prefs("dgb_wallet_seed").getString("seed_fingerprint_v2", null), p.records().owner())
        assertEquals("dgb1qold", p.records().lookup(tx('b'))!!.toAddress)
    }

    @Test fun `the same words with a passphrase see nothing of the old payee, though that restore could not tell`() {
        val p = old(v1); p.derives = false
        assertTrue(p.wm().recoverWallet(mine, 1_600_000_000L, "x".toByteArray(), WalletIdentityProperties.forRestoredUnasked(emptySet())))
        assertFalse("precondition", p.prefs("dgb_wallet_seed").contains("seed_fingerprint_v2"))
        p.derives = true
        p.unlock()
        p.assertNothingOfTheOldWallet()
        assertEquals(listOf<SendNotice>(SendNotice.Restored), p.notices())
    }

    // ── a wipe and an unlock ──

    @Test fun `a wipe that began during an unlock leaves the wallet closed and the guard as the wipe set it`() {
        for (inside in listOf("the open", "the seed's decryption")) for (seedGone in listOf(true, false)) {
            val p = Phone(); p.restore(mine)
            val wipe = { WipeGuard.begin(); if (seedGone) p.prefs("dgb_wallet_seed").edit().clear().commit(); WipeGuard.end(seedGone) }
            if (inside == "the open") p.onOpen = { wipe(); true }
            else { var once = true; p.vault.failure = { op, _, _ -> if (op == "decrypt" && once) { once = false; wipe() }; null } }
            val wm = p.wm(); p.events.clear()
            assertFalse("$inside $seedGone", wm.restoreFromDisk())
            assertFalse(wm.walletState.value is WalletState.Unlocked)
            assertEquals(seedGone, WipeGuard.wiping)
            assertEquals("the native session is cleared", if (inside == "the open" || !seedGone) listOf("quiesce") else emptyList(), p.events)
            WipeGuard.resetForTest()
        }
    }

    @Test fun `an unlock opens nothing while a wipe runs, or when the seed record has gone`() {
        val p = Phone(); p.restore(mine)
        WipeGuard.begin(); assertFalse(p.wm().restoreFromDisk()); WipeGuard.end(seedGone = false)
        p.onOpen = { p.prefs("dgb_wallet_seed").edit().clear().commit(); true }
        assertFalse(p.wm().restoreFromDisk())
        val q = Phone(); q.restore(mine); q.unlock()
    }

    @Test fun `a wipe cannot begin between the check and the open`() {
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        var t: Thread? = null
        assertTrue(WipeGuard.opened(WipeGuard.unlockBegins(), onDisk = {
            t = Thread { WipeGuard.begin(); order += "begin" }.apply { start() }; Thread.sleep(100); true
        }) { order += "open" })
        t!!.join(); assertEquals(listOf("open", "begin"), order)
    }

    @Test fun `stuck sends that could not be removed, or looked at, are not called none`() {
        val refused = stuck().apply { wallet.removes = false }
        assertEquals(2, refused.clearStuck().notRemoved)
        val unread = stuck().apply { wallet.spends.remove(tx('b')) }
        // b may be built on a, and cannot be read: a stays. Nothing is built on b, so b goes.
        unread.clearStuck().let { assertEquals(1, it.dropped); assertEquals(1, it.notRemoved); assertFalse(it.unreadable) }
        assertEquals(listOf(tx('b')), unread.wallet.removed)
        assertEquals(2, stuck().apply { saved = WalletTxPersister.Result.FAILED }.clearStuck().notRemoved)
        assertTrue(stuck().apply { wallet.list = null }.clearStuck().unreadable)
        stuck().clearStuck().let { assertEquals(0, it.notRemoved); assertFalse(it.unreadable) }
    }
}
