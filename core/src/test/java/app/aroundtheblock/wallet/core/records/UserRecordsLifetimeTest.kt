package app.aroundtheblock.wallet.core.records

import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.SeedFingerprint
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.filePrefsContext
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Save
import app.aroundtheblock.wallet.core.send.FakeWalletSends
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade
import app.aroundtheblock.wallet.core.sync.clearTransactionCacheForRebuild
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

/**
 * Notes and contacts against every path that makes, opens, clears or replaces a wallet, through the real
 * [WalletManager]. The crash-loop breaker is `StaleDataWiperWalletResetTest` (app); the wipe and the removal are
 * `WipeLeavesNoWalletNamesTest` and `WalletRemovalTest`.
 */
class UserRecordsLifetimeTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        WipeGuard.resetForTest()
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        mockkStatic(Log::class)
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
    }

    @After fun tearDown() {
        WipeGuard.resetForTest()
        HistoryRebuildOnUpgrade.resetProcessStateForTest()
        unmockkStatic(Log::class)
    }

    private val mine = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val another = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private val txid = "1".repeat(64)
    private val main = WalletScope.legacy(false)
    private val test = WalletScope.legacy(true)

    private inner class Phone(val scope: WalletScope = main) {
        private val pair = filePrefsContext(tmp.newFolder())
        val ctx = pair.first
        val vault = FakeVault()
        val cipher = SoftwareRecordsCipher()
        var derives = true
        var opens = true
        fun prefs(name: String) = pair.second.prefsFor(name)
        fun wm() = WalletManager(
            context = ctx,
            keyStoreManager = keyStoreManagerOver(vault, authBound = true),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            createNative = { _, _ -> opens },
            recoverNative = { _, _, _, _ -> opens },
            seedNative = { m, pass -> if (derives) MessageDigest.getInstance("SHA-512").digest(m + (pass ?: ByteArray(0))) else null },
            rescanNative = { },
            birthHeightNative = { 1L },
            releaseDatabaseKey = { true },
            stopSyncForRebuild = { },
            scope = scope,
            checkpointTimeNative = { 1_400_000_000L + it },
            walletSends = FakeWalletSends(),
            restoreNative = { _, _, _, _ -> true }, stopSyncNative = { }, peerCountNative = { 0 }, loadTxNative = { 0 }, sleep = { },
        )
        fun restore(phrase: String) = wm().recoverWallet(phrase, 1_600_000_000L, null, WalletIdentityProperties.forRestoredUnasked(emptySet()))
        fun store(s: WalletScope = scope) = UserRecordsStore(
            UserRecordsStore.file(ctx, s), cipher, { prefs("dgb_wallet_seed").getString("seed_fingerprint_v2", null) }, s,
        )
        fun file(s: WalletScope = scope) = UserRecordsStore.file(ctx, s)
        fun write() = apply { for (s in listOf(main, test)) assertEquals(Save.SAVED, store(s).setNote(txid, "rent")) }
        fun assertKept() = listOf(main, test).forEach {
            assertEquals("testnet=${it.testnet}", mapOf(txid to "rent"), (store(it).read() as Read.Known).records.notes)
        }
        fun assertGone() = listOf(main, test).forEach {
            assertFalse("testnet=${it.testnet}", file(it).exists())
            assertEquals(Read.Known(UserRecords()), store(it).read())
        }
    }

    @Test fun `the same phrase restored keeps them, on both networks`() {
        val p = Phone().apply { assertTrue(restore(mine)); write() }
        assertTrue(p.restore(mine))
        p.assertKept()
        // Its record gone, as when the app's PIN and record were lost: the file names its owner.
        p.prefs("dgb_wallet_seed").edit().clear().commit()
        assertTrue(p.restore(mine))
        p.assertKept()
    }

    @Test fun `another phrase restored deletes them, on both networks, with no key to open them`() {
        val p = Phone().apply { restore(mine); write(); cipher.key = null }
        assertTrue(p.restore(another))
        p.assertGone()
    }

    @Test fun `a wallet created over another deletes them, damaged or not`() {
        for (damaged in listOf(false, true)) {
            val p = Phone().apply { restore(mine); write() }
            if (damaged) p.file().writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(p.wm().createWallet(another))
            p.assertGone()
        }
    }

    @Test fun `a create or a restore that made no wallet deletes nothing`() {
        val p = Phone().apply { restore(mine); write(); opens = false }
        assertFalse(p.restore(another))
        assertFalse(p.wm().createWallet(another))
        p.assertKept()
    }

    @Test fun `a damaged file outlives a restore of the same phrase, and goes with another`() {
        val p = Phone().apply { restore(mine); write() }
        p.file().writeBytes(byteArrayOf(1, 2, 3))
        p.restore(mine)
        assertTrue(p.file().exists())
        p.restore(another)
        assertFalse(p.file().exists())
    }

    @Test fun `an identity that cannot be worked out deletes nothing and shows nothing, and the next unlock settles it`() {
        for (phrase in listOf(mine, another)) {
            val p = Phone().apply { restore(mine); write(); derives = false }
            assertTrue(p.restore(phrase))
            assertTrue(p.file().exists())
            assertEquals(Read.Unavailable, p.store().read())
            p.derives = true
            assertTrue(p.wm().restoreFromDisk())
            if (phrase == mine) p.assertKept() else p.assertGone()
        }
    }

    @Test fun `an unlock keeps the wallet's own, and deletes another wallet's a stopped restore left`() {
        val p = Phone().apply { restore(mine); write() }
        assertTrue(p.wm().restoreFromDisk())
        p.assertKept()
        val left = p.file().readBytes()
        p.restore(another)
        p.file().writeBytes(left)
        assertTrue(p.wm().restoreFromDisk())
        assertFalse(p.file().exists())
    }

    @Test fun `an unlock of a wallet from before the v2 fingerprint lets it save from then on`() {
        val p = Phone().apply { restore(mine) }
        p.prefs("dgb_wallet_seed").edit().remove("seed_fingerprint_v2").putString("seed_fingerprint", SeedFingerprint.v1(mine.toByteArray())).commit()
        assertEquals(Read.Unavailable, p.store().read())
        assertTrue(p.wm().restoreFromDisk())
        p.write().assertKept()
    }

    @Test fun `the rebuild from the chain and the one-time rebuild keep them`() {
        val p = Phone().apply { restore(mine); write() }
        assertTrue(p.wm().rebuildFromChainRescan())
        p.assertKept()
        assertTrue(clearTransactionCacheForRebuild(p.ctx, main))
        p.assertKept()
    }

    @Test fun `another wallet's restore does not reach them`() {
        val p = Phone(WalletScope("0123456789abcdef", testnet = false))
        p.file(main).writeBytes(byteArrayOf(1))
        assertTrue(p.wm().createWallet(mine))
        assertTrue(p.restore(another))
        assertTrue(p.file(main).exists())
    }
}
