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
        fun prefs(name: String) = pair.second.prefsFor(name)
        fun marks(s: WalletScope = scope) = SendMarks(ctx, s)
        fun records() = OutgoingTxStore(ctx, scope)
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
        assertTrue(p.prefs("dgb_send_marks_testnet").all.isEmpty())
    }

    @Test fun `a first restore on a phone says it too, and only until acknowledged`() {
        val p = Phone()
        p.restore(mine)
        assertEquals(listOf<SendNotice>(SendNotice.Restored), p.notices())
        SendNotices.acknowledge(p.ctx, p.scope, p.notices())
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
}
