package app.aroundtheblock.wallet.core.wallets

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.BOUND_ALIAS
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.LEGACY_ALIAS
import app.aroundtheblock.wallet.core.SeedFingerprint
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.hex
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.keyTestContext
import app.aroundtheblock.wallet.core.sync.SavedBlockStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The guard against the worst upgrade failure: a user updates from 4.1.4 and the wallet opens
 * empty, or re-syncs from birth. A 4.1.4 install is laid out on disk from a fixture of dummy
 * values, then the launch-time reads of this build run over it. Nothing may change, the wallet
 * resolves as `legacy` and is the only registry entry.
 *
 * The fixture lists the stores of 4.1.4 by the names it used; the test "the fixture covers every
 * listed store" ties it to [WalletStores] so a store added later cannot escape this test. A store new
 * since 4.1.4 is exempted by name in [NEW_SINCE_414], so a launch that creates it is judged as new.
 */
class UpgradeFrom414Test {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun silenceLog() {
        ActiveWallet.resetForTest()
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun restoreLog() {
        unmockkStatic(Log::class)
        ActiveWallet.resetForTest()
    }

    /** Stores of [WalletStores] that 4.1.4 never had: absent from the fixture, and a launch creating one is a write. */
    private val NEW_SINCE_414 = setOf("dgb_quickstart", "dgb_restore_nudge", "dgb_send_marks", "dgb_waiting_send")

    /** File stores 4.1.4 never wrote: TX-QUEUE D7's in-flight record (only a wallet above the checkpoint limit
     *  that sent with this build has one), and the user's notes and contacts (4.1.7). */
    private val NEW_FILES_SINCE_414 = setOf("in_flight_send", "user_records")

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    private fun derive(m: ByteArray, p: ByteArray?): ByteArray =
        MessageDigest.getInstance("SHA-512").apply { update(m); p?.let { update(it) } }.digest()

    private class Fixture(val prefs: List<Triple<String, String, Any>>, val files: List<Pair<String, ByteArray>>)

    private fun fixture(): Fixture {
        val text = javaClass.classLoader!!.getResourceAsStream("upgrade-4.1.4-layout.txt")!!.bufferedReader().readText()
        val prefs = mutableListOf<Triple<String, String, Any>>()
        val files = mutableListOf<Pair<String, ByteArray>>()
        for (line in text.lines().filter { it.isNotBlank() && !it.startsWith("#") }) {
            val parts = line.split(" ", limit = 3)
            when (parts[0]) {
                "prefs" -> {
                    val (key, typed) = parts[2].split("=", limit = 2)
                    val value: Any = when (typed.substringBefore(":")) {
                        "b" -> typed.substringAfter(":").toBoolean()
                        "l" -> typed.substringAfter(":").toLong()
                        "s" -> typed.substringAfter(":")
                        else -> error("bad type in fixture: $line")
                    }
                    prefs += Triple(parts[1], key, value)
                }
                "file" -> files += parts[1] to parts[2].also { require(it.length % 2 == 0) { "odd hex in fixture: $line" } }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                else -> error("bad fixture line: $line")
            }
        }
        return Fixture(prefs, files)
    }

    private inner class Install {
        val vault = FakeVault()
        val prefs = InMemoryPrefsFactory()
        val root: File = tmp.newFolder()
        val ctx: Context = keyTestContext(prefs, root).also { every { it.noBackupFilesDir } returns File(root, "no_backup") }
        private val dbDir = File(root, "databases")
        private val filesDir = File(root, "files")

        init {
            val fx = fixture()
            fx.prefs.forEach { (name, key, value) -> prefs.prefsFor(name).seed(key, value) }
            fx.files.forEach { (name, bytes) ->
                val target = when {
                    name.startsWith("wallet.db") -> File(dbDir, name)
                    name.startsWith("no_backup/") -> File(root, name)
                    else -> File(filesDir, name)
                }
                target.parentFile!!.mkdirs()
                target.writeBytes(bytes)
            }
            // The wallet's record: a phrase sealed under the auth-bound key, as 4.1.4 left it.
            vault.createUnboundKey(LEGACY_ALIAS)
            vault.createUnboundKey(BOUND_ALIAS)
            vault.createUnboundKey("dgb_db_passphrase")
            vault.createUnboundKey("dgb_pin_store_key")
            val enc = vault.encrypt(BOUND_ALIAS, phrase.toByteArray())
            prefs.prefsFor("dgb_wallet_seed").apply {
                seed("encrypted_seed_v2", hex(enc.ciphertext))
                seed("encrypted_seed_iv_v2", hex(enc.iv))
                seed("wallet_creation_time", 1_767_225_600L)
                seed("seed_fingerprint_v2", SeedFingerprint.v2(derive(phrase.toByteArray(), null)))
            }
            vault.events.clear()
        }

        /** The `accounts` argument of each native open. */
        val openedWith = mutableListOf<Int>()

        fun manager(scope: WalletScope = WalletScope.legacy(false)) = WalletManager(
            context = ctx,
            keyStoreManager = keyStoreManagerOver(vault),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            seedNative = { m, p -> derive(m, p) },
            releaseDatabaseKey = { true },
            scope = scope,
            restoreNative = { _, _, _, accounts -> openedWith += accounts; true },
            stopSyncNative = { },
            peerCountNative = { 0 },
            loadTxNative = { 0 },
            sleep = { },
        )

        fun prefsSnapshot(): Map<String, Map<String, Any?>> = prefs.names().associateWith { prefs.prefsFor(it).all.toMap() }

        fun fileSnapshot(): Map<String, String> =
            root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to hex(it.readBytes()) }
    }

    @Test fun `the fixture covers every listed store`() {
        val fx = fixture()
        val prefsNames = fx.prefs.map { it.first }.toSet()
        val fileNames = fx.files.map { it.first }.toSet()
        for (testnet in listOf(false, true)) {
            val s = WalletScope.legacy(testnet)
            val listed = WalletStores.WALLET_AND_NETWORK_PREFS + WalletStores.WALLET_PREFS + WalletStores.NETWORK_PREFS
            for (base in listed - "dgb_wallet_seed" - NEW_SINCE_414) {
                assertTrue("fixture lacks prefs $base on testnet=$testnet", WalletStores.prefsName(base, s) in prefsNames)
            }
            for (base in WalletStores.WALLET_AND_NETWORK_FILES - NEW_FILES_SINCE_414) {
                assertTrue("fixture lacks file $base", WalletStores.fileName(base, s) in fileNames)
            }
        }
        assertEquals(setOf("wallet.db", "wallet.db-wal", "wallet.db-shm", "wallet.db-journal"), fileNames.filter { it.startsWith("wallet.db") }.toSet())
    }

    @Test fun `an upgraded launch reads the 4_1_4 wallet as legacy and writes nothing`() {
        val install = Install()
        val prefsBefore = install.prefsSnapshot()
        val filesBefore = install.fileSnapshot()
        val aliasesBefore = install.vault.keys.keys.toSet()
        assertEquals(setOf("dgb_wallet_master", "dgb_wallet_master_v2", "dgb_db_passphrase", "dgb_pin_store_key"), aliasesBefore)
        assertEquals(21_000_000L, prefsBefore.getValue("dgb_settings")["cf_birth_height"])

        // The launch-time reads, in production order. Housekeeping runs first (DigiByteApp.onCreate).
        assertEquals(0, WalletHousekeeping(install.ctx).run())
        val scope = ActiveWallet.scope(install.ctx)
        val listed = ActiveWallet.registry(install.ctx).list(false)
        val dbName = WalletStores.databaseName(scope)
        val hasWallet = install.manager(scope).hasSavedWallet()

        assertEquals(WalletScope.legacy(false), scope)
        assertEquals(listOf("legacy"), listed.map { it.id })
        assertTrue(hasWallet)
        assertEquals("wallet.db", dbName)

        val prefsAfter = install.prefsSnapshot()
        for ((name, held) in prefsBefore) assertEquals("prefs $name changed", held, prefsAfter[name])
        for (name in prefsAfter.keys - prefsBefore.keys) {
            assertTrue("a new store $name was written: ${prefsAfter[name]}", prefsAfter.getValue(name).isEmpty())
        }
        assertTrue("dgb_wallets holds something", (prefsAfter["dgb_wallets"] ?: emptyMap()).isEmpty())
        assertEquals(filesBefore, install.fileSnapshot())
        assertEquals(aliasesBefore, install.vault.keys.keys.toSet())
    }

    @Test fun `a restore of the legacy wallet after upgrade opens its sync state`() {
        val install = Install()

        assertTrue(install.manager(ActiveWallet.scope(install.ctx)).restoreFromDisk())

        assertEquals(true, install.prefs.prefsFor("dgb_sync_data").getBoolean("has_synced", false))
        assertTrue("the saved block window is gone", SavedBlockStore.file(install.ctx).exists())
    }

    // NATIVE-FOREIGN-FAMILIES: a record written by 4.1.4 or 4.1.5 names no account tree. Asking does
    // not write, the wallet opens with accounts 0 (the open it always had), and no send is refused.
    @Test fun `a 4_1_4 and a 4_1_5 record read as no account tree and stay byte-identical`() {
        for (release in listOf("4.1.4", "4.1.5")) {
            val install = Install()
            if (release == "4.1.5") {
                // What 4.1.5 writes beside 4.1.4's fields (a restored wallet's record).
                install.prefs.prefsFor("dgb_wallet_seed").apply {
                    seed("seed_record_version", 1); seed("seed_has_passphrase", false); seed("wallet_origin", "restored")
                }
            }
            val scope = WalletScope.legacy(false)
            val manager = install.manager(scope)
            val prefsBefore = install.prefsSnapshot()
            val filesBefore = install.fileSnapshot()

            assertEquals(release, WatchedAccounts.Read.Known(emptySet()), manager.watchedAccounts())
            for (s in listOf(scope, WalletScope.legacy(true))) {
                val state = app.aroundtheblock.wallet.core.sync.AccountScan.state(install.ctx, s)
                assertTrue("$release: an upgraded wallet is owed a scan", !state.owed)
                assertTrue("$release: an upgraded wallet cannot send", app.aroundtheblock.wallet.core.sync.AccountScan.sendAllowed(install.ctx, s))
                assertEquals(emptySet<String>(), app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.accountsCovered(install.ctx, s))
                assertEquals(0L, app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.accountsScanFloor(install.ctx, s))
            }

            val prefsAfter = install.prefsSnapshot()
            for ((name, held) in prefsBefore) assertEquals("$release: prefs $name changed by asking", held, prefsAfter[name])
            for (name in prefsAfter.keys - prefsBefore.keys) assertTrue("$release: a store $name was written", prefsAfter.getValue(name).isEmpty())
            assertEquals("$release: a file changed by asking", filesBefore, install.fileSnapshot())

            assertTrue(manager.restoreFromDisk())
            assertEquals("$release: the upgraded wallet was not opened with accounts 0", listOf(0), install.openedWith)
            val accountKeys = setOf("watched_accounts", "accounts_covered", "accounts_scan_floor")
            assertEquals(
                "$release: the open wrote an account-tree value",
                emptyList<String>(),
                install.prefs.names().filter { n -> install.prefs.prefsFor(n).all.keys.any { it in accountKeys } },
            )
        }
    }

    // COINOMI-DIGIID-APP A1: a record written by 4.1.4 or 4.1.5 holds none of the identity keys. It
    // reads as the upgrade row (DIGIBYTE + SHARED + no account trees), and asking writes nothing.
    @Test fun `a 4_1_4 and a 4_1_5 record read as the upgrade row and stay byte-identical`() {
        for (release in listOf("4.1.4", "4.1.5")) {
            val install = Install()
            if (release == "4.1.5") {
                install.prefs.prefsFor("dgb_wallet_seed").apply {
                    seed("seed_record_version", 1); seed("seed_has_passphrase", false); seed("wallet_origin", "restored")
                }
            }
            val manager = install.manager(WalletScope.legacy(false))
            val prefsBefore = install.prefsSnapshot()
            val filesBefore = install.fileSnapshot()

            assertEquals(
                release,
                WalletIdentityStore.Read.Known(app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties.UPGRADE_ROW),
                manager.identityProperties(),
            )

            val prefsAfter = install.prefsSnapshot()
            for ((name, held) in prefsBefore) assertEquals("$release: prefs $name changed by asking", held, prefsAfter[name])
            for (name in prefsAfter.keys - prefsBefore.keys) assertTrue("$release: a store $name was written", prefsAfter.getValue(name).isEmpty())
            assertEquals("$release: a file changed by asking", filesBefore, install.fileSnapshot())
        }
    }

    @Test fun `a 4_1_5 record of another wallet reads as the upgrade row and stays byte-identical`() {
        val prefs = app.aroundtheblock.wallet.core.InMemoryPrefsFactory()
        val record = prefs.prefsFor("dgb_wallet_seed_w2b3c4d5")
        record.seed("seed_record_version", 1); record.seed("seed_has_passphrase", false)
        record.seed("wallet_origin", "restored"); record.seed("wallet_network", "mainnet")
        record.seed("encrypted_seed_v2", "00"); record.seed("encrypted_seed_iv_v2", "00")
        val before = HashMap(record.durable)

        assertEquals(
            WalletIdentityStore.Read.Known(app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties.UPGRADE_ROW),
            WalletIdentityStore.read(record),
        )
        assertEquals(before, record.durable)
    }
}
