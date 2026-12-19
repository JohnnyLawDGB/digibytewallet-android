package app.aroundtheblock.wallet.core

import android.util.Log
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.sync.AccountScanPolicy
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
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
import java.security.MessageDigest

/**
 * A restore that ticked "This phrase came from another wallet app": the setting, the scan height and
 * the date are on disk BEFORE the native wallet opens with the bits, and a save that fails leaves
 * either no wallet or a wallet that refuses to send, says why, and recovers. A restore that did not
 * tick it does what it did before.
 */
class RestoreWithAccountsDurableTest {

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

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val other = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private val both = setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49)
    private val bothNames = setOf("coinomi_bip44", "coinomi_bip49")
    private val main = WalletScope.legacy(false)
    private val test = WalletScope.legacy(true)

    /** Checkpoints every 100,000 blocks, a block per 15 seconds from genesis. */
    private val genesis = 1_389_388_394L
    private fun table(height: Long) = genesis + (height / 100_000L) * 100_000L * 15L
    /** 2021-04-01: the second quarter of 2021. */
    private val quarter = 1_617_235_200L

    private inner class Harness(val scope: WalletScope = WalletScope.legacy(false)) {
        val prefs = InMemoryPrefsFactory()
        val root: File = tmp.newFolder()
        val vault = FakeVault()
        var checkpointTime: (Long) -> Long = ::table
        var onOpen: () -> Boolean = { true }
        val opens = mutableListOf<String>()
        val ctx get() = keyTestContext(prefs, root)
        private val suffix = if (scope.isLegacy) "" else "_${scope.walletId}"
        val record get() = prefs.prefsFor("dgb_wallet_seed$suffix")
        val rebuild get() = prefs.prefsFor("dgb_history_rebuild$suffix")
        val rebuildTest get() = prefs.prefsFor("dgb_history_rebuild_testnet")

        fun wm() = WalletManager(
            context = ctx,
            keyStoreManager = keyStoreManagerOver(vault),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            createNative = { _, _ -> true },
            recoverNative = { _, _, _, a -> opens += "recover:$a"; onOpen() },
            seedNative = { m, p -> MessageDigest.getInstance("SHA-512").apply { update(m); p?.let { update(it) } }.digest() },
            rescanNative = { },
            birthHeightNative = { AccountScanPolicy.floorForDate(quarter, ::table)!! },
            releaseDatabaseKey = { true },
            scope = scope,
            restoreNative = { _, _, _, a -> opens += "restore:$a"; true },
            stopSyncNative = { },
            peerCountNative = { 0 },
            loadTxNative = { 0 },
            sleep = { },
            storesLeft = { false },
            checkpointTimeNative = { checkpointTime(it) },
        )

        fun restore(accounts: Set<WatchedAccount> = both) = wm().recoverWallet(phrase, quarter, null, WalletIdentityProperties.forRestoredUnasked(accounts))
        fun reachTip() = prefs.prefsFor("dgb_sync_data").seed("has_synced", true)
        fun wait(loaded: Int) = AccountScan.sendWait(ctx, scope) { loaded }
        fun sendAllowed(loaded: Int) = AccountScan.sendAllowed(ctx, scope) { loaded }
    }

    private val floor get() = AccountScanPolicy.floorForDate(quarter, ::table)!!

    @Test fun `setting, height and date are on disk before the native open`() {
        val h = Harness()
        var seen = false
        h.onOpen = {
            seen = true
            assertEquals(bothNames, h.record.durable["watched_accounts"])
            assertEquals("restored", h.record.durable["wallet_origin"])
            assertEquals(quarter, h.record.durable["wallet_creation_time"])
            assertEquals(floor, h.rebuild.durable["accounts_scan_floor"])
            assertEquals("the other network's date", quarter, h.rebuildTest.durable["accounts_scan_date"])
            assertFalse(h.rebuildTest.durable.containsKey("accounts_scan_floor"))
            true
        }
        assertTrue(h.restore())
        assertTrue(seen)
        assertEquals(listOf("recover:3"), h.opens)
    }

    @Test fun `a quarter's date gives the height the core's own rule picks, a week and a checkpoint below it`() {
        assertEquals(table(floor), table(floor + 99_999L))
        assertTrue(table(floor) + 604_800L < quarter)
        assertTrue(table(floor + 100_000L) + 604_800L >= quarter)
        assertEquals("I don't remember", 1L, AccountScanPolicy.floorForDate(genesis, ::table))
    }

    @Test fun `after the restore the height stays, the scan is recorded from it, and only the open trees may send`() {
        val h = Harness()
        assertTrue(h.restore())
        assertEquals(floor, h.rebuild.durable["accounts_scan_floor"])
        assertEquals(floor, h.rebuild.durable["accounts_covered_floor"])
        assertEquals(bothNames, h.rebuild.durable["accounts_covered"])
        assertEquals(AccountScan.SendWait.SEARCHING, h.wait(3))
        h.reachTip()
        assertNull(h.wait(3))
        assertEquals(AccountScan.SendWait.RESTART, h.wait(1))
    }

    @Test fun `a stale height and date of an earlier wallet do not survive`() {
        val h = Harness()
        h.rebuild.seed("accounts_scan_floor", 5L)
        h.rebuild.seed("accounts_scan_date", 1_400_000_000L)
        h.rebuildTest.seed("accounts_scan_floor", 5L)
        assertTrue(h.restore())
        assertEquals(floor, h.rebuild.durable["accounts_scan_floor"])
        assertFalse(h.rebuild.durable.containsKey("accounts_scan_date"))
        assertFalse(h.rebuildTest.durable.containsKey("accounts_scan_floor"))
    }

    @Test fun `a height or date that cannot be stored leaves no wallet and opens nothing`() {
        for (store in listOf("dgb_history_rebuild", "dgb_history_rebuild_testnet")) {
            val h = Harness()
            h.prefs.refuseWritesTo(store)
            assertFalse(store, h.restore())
            assertTrue("$store: ${h.opens}", h.opens.isEmpty())
            assertTrue(store, h.record.durable.isEmpty())
            assertFalse(store, h.wm().hasSavedWallet())
            assertFalse(store, h.rebuild.durable.containsKey("accounts_scan_floor"))
            assertFalse(store, h.rebuildTest.durable.containsKey("accounts_scan_date"))
        }
    }

    @Test fun `a checkpoint table that does not answer leaves no wallet`() {
        for (answer in listOf<(Long) -> Long>({ 0L }, { throw UnsatisfiedLinkError("no library") })) {
            val h = Harness()
            h.checkpointTime = answer
            assertFalse(h.restore())
            assertTrue(h.opens.isEmpty())
            assertTrue(h.record.durable.isEmpty())
        }
    }

    @Test fun `a record that cannot be stored leaves no wallet and no height`() {
        val h = Harness()
        h.prefs.refuseWritesTo("dgb_wallet_seed")
        assertFalse(h.restore())
        assertTrue(h.opens.isEmpty())
        assertFalse(h.wm().hasSavedWallet())
        assertFalse(h.rebuild.durable.containsKey("accounts_scan_floor"))
        assertFalse(h.rebuildTest.durable.containsKey("accounts_scan_date"))
    }

    @Test fun `a native open that refuses or throws leaves no wallet`() {
        val refused = Harness().apply { onOpen = { false } }
        assertFalse(refused.restore())
        val threw = Harness().apply { onOpen = { throw IllegalStateException("native") } }
        assertTrue(runCatching { threw.restore() }.isFailure)
        for (h in listOf(refused, threw)) {
            assertTrue("${h.record.durable.keys}", h.record.durable.isEmpty())
            assertFalse(h.wm().hasSavedWallet())
            assertFalse(h.rebuild.durable.containsKey("accounts_scan_floor"))
        }
    }

    @Test fun `when the record cannot be taken back either, its scan height stays beside it`() {
        val h = Harness()
        h.onOpen = { h.record.refuseWrites = true; false }
        assertFalse(h.restore())
        assertEquals(bothNames, h.record.durable["watched_accounts"])
        assertEquals(floor, h.rebuild.durable["accounts_scan_floor"])
    }

    @Test fun `a blank phrase writes nothing`() {
        val h = Harness()
        assertFalse(h.wm().recoverWallet("", quarter, null, WalletIdentityProperties.forRestoredUnasked(both)))
        assertTrue(h.record.durable.isEmpty())
        assertTrue(h.opens.isEmpty())
    }

    @Test fun `a process that dies at the native open comes back with its trees, refuses sends, and recovers`() {
        val h = Harness()
        // What is on disk as the process dies, before anything is put back.
        val disk = InMemoryPrefsFactory()
        h.onOpen = {
            for (n in h.prefs.names().toList()) h.prefs.prefsFor(n).durable.forEach { (k, v) -> disk.prefsFor(n).seed(k, v) }
            false
        }
        h.restore()
        val next = Harness()
        disk.names().forEach { n -> disk.prefsFor(n).durable.forEach { (k, v) -> next.prefs.prefsFor(n).seed(k, v) } }
        h.vault.keys.forEach { (k, v) -> next.vault.keys[k] = v }

        assertTrue(next.wm().restoreFromDisk())

        assertEquals(listOf("restore:3"), next.opens)
        assertEquals(AccountScan.SendWait.SCAN_OWED, next.wait(3))
        assertFalse(next.sendAllowed(3))
        assertEquals(bothNames, AccountScan.coverAtFirstSync(next.ctx, false, 0L, floor, floor, main) { 3 })
        assertFalse(next.sendAllowed(3))
        next.reachTip()
        assertTrue(next.sendAllowed(3))
    }

    @Test fun `a scan record that cannot be written after the open refuses sends until the first sync writes it`() {
        val h = Harness()
        h.onOpen = { h.rebuild.refuseWrites = true; true }
        assertTrue(h.restore())
        assertEquals(AccountScan.SendWait.SCAN_OWED, h.wait(3))
        assertFalse(h.sendAllowed(3))
        h.rebuild.refuseWrites = false
        assertEquals(bothNames, AccountScan.coverAtFirstSync(h.ctx, false, 0L, floor, floor, main) { 3 })
        assertEquals(AccountScan.SendWait.SEARCHING, h.wait(3))
        h.reachTip()
        assertNull(h.wait(3))
    }

    // ── two restores, and what a failed one may put back ──────────────────

    /** Waits until [t] can go no further, or gives up. */
    private fun awaitBlocked(t: Thread) {
        val end = System.nanoTime() + 5_000_000_000L
        while (t.state != Thread.State.BLOCKED && t.isAlive && System.nanoTime() < end) Thread.sleep(5)
    }

    @Test fun `a second restore waits for a failing first one, and its record survives`() {
        val h = Harness()
        val firstOpen = java.util.concurrent.CountDownLatch(1)
        val letFirstFail = java.util.concurrent.CountDownLatch(1)
        val opens = java.util.concurrent.atomic.AtomicInteger()
        h.onOpen = {
            if (opens.incrementAndGet() == 1) {
                firstOpen.countDown()
                letFirstFail.await(10, java.util.concurrent.TimeUnit.SECONDS)
                false
            } else true
        }
        // Two managers, as two screens' worth of callers: the lock is the process's.
        val a = Thread { h.wm().recoverWallet(phrase, quarter, null, WalletIdentityProperties.forRestoredUnasked(both)) }.apply { start() }
        assertTrue(firstOpen.await(5, java.util.concurrent.TimeUnit.SECONDS))
        var second = false
        val b = Thread { second = h.wm().recoverWallet(other, quarter, null, WalletIdentityProperties.forRestoredUnasked(both)) }.apply { start() }
        awaitBlocked(b)
        assertEquals("two restores ran at once", 1, opens.get())
        letFirstFail.countDown()
        a.join(10_000); b.join(10_000)

        assertTrue(second)
        assertTrue(h.wm().hasSavedWallet())
        assertEquals(other, String(h.wm().decryptStoredMnemonic()!!))
        assertEquals(bothNames, h.record.durable["watched_accounts"])
        assertEquals(floor, h.rebuild.durable["accounts_scan_floor"])
    }

    @Test fun `a failed restore leaves a record it did not write, and its scan height, alone`() {
        val h = Harness()
        h.onOpen = {
            h.record.edit().putString("encrypted_seed_v2", "another writer's").commit()
            false
        }
        assertFalse(h.restore())
        assertEquals("another writer's", h.record.durable["encrypted_seed_v2"])
        assertEquals(floor, h.rebuild.durable["accounts_scan_floor"])
    }

    @Test fun `a failed restore puts an earlier wallet's record and all of its scan record back`() {
        val h = Harness()
        assertTrue(h.wm().recoverWallet(other, quarter, null, WalletIdentityProperties.forRestoredUnasked(both)))
        h.rebuild.seed("accounts_date_settled", 1_500_000_000L)
        h.rebuildTest.seed("accounts_date_settled", 1_500_000_001L)
        val record = LinkedHashMap(h.record.durable)
        h.onOpen = { assertFalse(h.rebuild.durable.containsKey("accounts_date_settled")); false }

        assertFalse(h.restore())

        assertEquals(record, h.record.durable)
        assertEquals(1_500_000_000L, h.rebuild.durable["accounts_date_settled"])
        assertEquals(1_500_000_001L, h.rebuildTest.durable["accounts_date_settled"])
        assertEquals(floor, h.rebuild.durable["accounts_scan_floor"])
    }

    @Test fun `the other network waits for its own scan and turns the date into its own height`() {
        val h = Harness()
        assertTrue(h.restore())
        assertEquals(AccountScan.SendWait.SCAN_OWED, AccountScan.sendWait(h.ctx, test) { 3 })
        assertTrue(HistoryRebuildOnUpgrade.convertAccountsScanDate(h.ctx, test) { table(it) })
        assertEquals(floor, h.rebuildTest.durable["accounts_scan_floor"])
    }

    @Test fun `an unticked restore opens first, then writes the record, and touches no scan key`() {
        val h = Harness()
        h.onOpen = { assertTrue(h.record.durable.isEmpty()); true }
        assertTrue(h.restore(emptySet()))
        assertEquals(listOf("recover:0"), h.opens)
        for (p in listOf(h.record, h.rebuild, h.rebuildTest)) {
            assertTrue("${p.durable.keys}", p.durable.keys.none { it.startsWith("watched_accounts") || it.startsWith("accounts_") })
        }
        // Nor does it ask the checkpoint table.
        val deaf = Harness().apply { checkpointTime = { throw UnsatisfiedLinkError("asked") } }
        assertTrue(deaf.restore(emptySet()))
        assertNull(deaf.wait(0))
    }

    @Test fun `an added wallet's height is stored with its record, in its own scope only, and not for an unticked one`() {
        val scope = WalletScope("0123456789abcdef", false)
        val h = Harness(scope)
        assertTrue(h.wm().storeRecordOnly(phrase, null, quarter, WalletOrigin.RESTORED, WalletIdentityProperties.forRestoredUnasked(both)))
        assertEquals(floor, h.rebuild.durable["accounts_scan_floor"])
        assertTrue(h.opens.isEmpty())
        assertTrue(h.prefs.prefsFor("dgb_history_rebuild").durable.isEmpty())
        assertFalse(h.sendAllowed(3))

        val plain = Harness(scope)
        assertTrue(plain.wm().storeRecordOnly(phrase, null, quarter, WalletOrigin.RESTORED, WalletIdentityProperties.UPGRADE_ROW))
        assertTrue(plain.rebuild.durable.isEmpty())

        val refused = Harness(scope)
        refused.prefs.refuseWritesTo("dgb_history_rebuild_0123456789abcdef")
        assertFalse(refused.wm().storeRecordOnly(phrase, null, quarter, WalletOrigin.RESTORED, WalletIdentityProperties.forRestoredUnasked(both)))
        assertTrue(refused.record.durable.isEmpty())

        val noRecord = Harness(scope)
        noRecord.prefs.refuseWritesTo("dgb_wallet_seed_0123456789abcdef")
        assertFalse(noRecord.wm().storeRecordOnly(phrase, null, quarter, WalletOrigin.RESTORED, WalletIdentityProperties.forRestoredUnasked(both)))
        assertFalse(noRecord.rebuild.durable.containsKey("accounts_scan_floor"))
    }

    @Test fun `there is a reason exactly when sending is refused`() {
        for (watched in listOf(null, setOf("coinomi_bip44"), bothNames, setOf("a_later_account")))
            for (covered in listOf(null, setOf("coinomi_bip44"), bothNames))
                for (synced in listOf(false, true))
                    for (loaded in 0..3) {
                        val h = Harness()
                        watched?.let { h.record.seed("watched_accounts", it.toMutableSet()) }
                        covered?.let { h.rebuild.seed("accounts_covered", it.toMutableSet()) }
                        if (synced) h.prefs.prefsFor("dgb_sync_data").seed("has_synced", true)
                        val where = "$watched $covered $synced $loaded"
                        assertEquals(where, h.sendAllowed(loaded), h.wait(loaded) == null)
                        if (watched == setOf("a_later_account")) assertEquals(where, AccountScan.SendWait.UNREADABLE, h.wait(loaded))
                    }
    }

    @Test fun `Settings' height is the lower of the date's and the wallet's birth`() {
        val h = Harness()
        assertEquals(floor, h.wm().accountScanHeight(quarter + 60L * 86_400L * 365L))
        assertEquals(1L, h.wm().accountScanHeight(genesis))
        h.checkpointTime = { 0L }
        assertNull(h.wm().accountScanHeight(quarter))
    }

    /**
     * The emulator run of 2026-12-03: a wallet restored as "2026" whose search, started from Oct-Dec 2026
     * in Settings, began near block 22,650,000. That is the wallet's own birth (the last checkpoint more
     * than a week before 2026-01-01): the search starts at the lower of the chosen date's height and the
     * birth, never later than either. With the compiled mainnet table.
     */
    @Test fun `a search chosen later than the wallet's birth starts at the birth`() {
        val header = File("../native/src/main/jni/digibytewallet-core/BRChainParams.h").readText()
        val mainnet = header.substring(header.indexOf("BRMainNetCheckpoints[]"), header.indexOf("};", header.indexOf("BRMainNetCheckpoints[]")))
        val points = Regex("""\{\s*(\d+),\s*uint256\("[0-9a-f]+"\),\s*(\d+),""").findAll(mainnet)
            .map { it.groupValues[1].toLong() to it.groupValues[2].toLong() }.toList()
        assertTrue("scanner is blind", points.size > 100)
        val real: (Long) -> Long = { h -> points.lastOrNull { it.first <= h }?.second ?: 0L }
        val birth = AccountScanPolicy.floorForDate(1_767_225_600L, real)!!   // the restore's "2026"
        assertEquals(22_650_000L, birth)
        val october = 1_790_812_800L                                          // 2026-10-01
        assertTrue(AccountScanPolicy.floorForDate(october, real)!! > 24_000_000L)
        val h = Harness()
        h.checkpointTime = real
        val wm = WalletManager(
            context = h.ctx, keyStoreManager = keyStoreManagerOver(h.vault), utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true), quiesceNative = { }, birthHeightNative = { birth },
            checkpointTimeNative = real,
        )
        assertEquals(birth, wm.accountScanHeight(october))
        assertTrue("an earlier date is never raised to the birth", wm.accountScanHeight(1_480_000_000L)!! < birth)
    }
}
