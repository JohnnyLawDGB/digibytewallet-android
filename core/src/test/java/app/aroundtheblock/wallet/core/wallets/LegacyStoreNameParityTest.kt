package app.aroundtheblock.wallet.core.wallets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every name below is a literal from the 4.1.4 sources, not computed from the new code. */
class LegacyStoreNameParityTest {
    private val main = WalletScope.legacy(false)
    private val test = WalletScope.legacy(true)

    @Test
    fun `every legacy name is the 4-1-4 name`() {
        // dgb_send_marks (TX-QUEUE PR 5) and dgb_waiting_send (PR 6) are new: 4.1.4 never wrote them, and they are
        // named the same way.
        val perNetwork = listOf(
            "dgb_sync_data", "dgb_cf_abandonment", "dgb_history_rebuild", "dgb_reconcile", "dgb_restore_nudge", "dgb_send_marks",
            "dgb_waiting_send",
        )
        assertEquals(perNetwork, WalletStores.WALLET_AND_NETWORK_PREFS)
        perNetwork.forEach {
            assertEquals(it, WalletStores.prefsName(it, main))
            assertEquals(it + "_testnet", WalletStores.prefsName(it, test))
        }
        val unsuffixed = listOf(
            "dgb_wallet_seed", "dgb_watched_addrs", "dgb_outgoing_tx", "dgb_asset_backfill",
            "dgb_asset_heal", "dgb_diag", "dgb_quickstart", "dgb_digiscope", "dgb_hub_session",
        )
        assertEquals(unsuffixed, WalletStores.WALLET_PREFS)
        unsuffixed.forEach {
            assertEquals(it, WalletStores.prefsName(it, main))
            assertEquals(it, WalletStores.prefsName(it, test))
        }
        val shared = listOf("dgb_bloom_peers", "dgb_filter_peers", "dgb_dandelion_peers", "dgb_price")
        assertEquals(shared, WalletStores.NETWORK_PREFS)
        shared.forEach {
            assertEquals(it, WalletStores.prefsName(it, main))
            assertEquals(it + "_testnet", WalletStores.prefsName(it, test))
        }
        // in_flight_send (TX-QUEUE D7) is new: 4.1.4 never wrote it, and it is named the same way.
        // Nor user_records (4.1.7: payment notes and contacts).
        val files = listOf("saved_filter_headers", "saved_cf_ledger", "saved_blocks", "saved_transactions", "in_flight_send", "user_records")
        assertEquals(files, WalletStores.WALLET_AND_NETWORK_FILES)
        files.forEach {
            assertEquals("$it.bin", WalletStores.fileName(it, main))
            assertEquals("${it}_testnet.bin", WalletStores.fileName(it, test))
        }
        assertEquals("saved_blocks.bin", WalletStores.fileName("saved_blocks", main))
        assertEquals("saved_blocks_testnet.bin", WalletStores.fileName("saved_blocks", test))
        assertEquals("wallet.db", WalletStores.databaseName(main))
        assertEquals("wallet_testnet.db", WalletStores.databaseName(test))
        assertEquals("dgb_wallet_seed", WalletStores.seedRecordPrefs(main))
        assertEquals("dgb_wallet_seed", WalletStores.seedRecordPrefs(test))
        assertEquals("dgb_wallet_master", WalletStores.keyAlias(main))
        assertEquals("dgb_wallet_master", WalletStores.keyAlias(test))
        assertEquals("cf_birth_height", WalletStores.cfBirthHeightKey(main))
        assertEquals("cf_birth_height", WalletStores.cfBirthHeightKey(test))
        assertEquals("custom_rpc_endpoint", WalletStores.SHARED_RECONCILE_KEY)
    }

    /**
     * F12. The 4.1.4 WalletDataEraser prefs set (dgb_wallet_seed, dgb_sync_data, dgb_bloom_peers,
     * dgb_watched_addrs, dgb_outgoing_tx, dgb_filter_peers, dgb_dandelion_peers, dgb_reconcile,
     * dgb_history_rebuild, dgb_asset_backfill, dgb_asset_heal, dgb_diag, plus the stores it reaches
     * through helpers: dgb_cf_abandonment, dgb_digiscope, dgb_hub_session), minus dgb_log_tag (per
     * install) and dgb_db_key (shared DB password record), plus dgb_quickstart, dgb_restore_nudge, dgb_send_marks and dgb_waiting_send (new) and dgb_price
     * (shared; the eraser keeps it on purpose).
     */
    @Test
    fun `the table is the 4-1-4 store set`() {
        val expectedPrefs = setOf(
            "dgb_wallet_seed", "dgb_sync_data", "dgb_bloom_peers", "dgb_watched_addrs", "dgb_outgoing_tx",
            "dgb_filter_peers", "dgb_dandelion_peers", "dgb_reconcile", "dgb_history_rebuild",
            "dgb_asset_backfill", "dgb_asset_heal", "dgb_diag", "dgb_cf_abandonment", "dgb_digiscope",
            "dgb_hub_session", "dgb_quickstart", "dgb_restore_nudge", "dgb_price", "dgb_send_marks", "dgb_waiting_send",
        )
        val all = WalletStores.WALLET_AND_NETWORK_PREFS + WalletStores.WALLET_PREFS + WalletStores.NETWORK_PREFS
        assertEquals(expectedPrefs, all.toSet())
        assertEquals("a base is in exactly one list", expectedPrefs.size, all.size)
        assertEquals(
            // The 4.1.4 files, plus TX-QUEUE D7's in-flight record (new: cleared with the saved transactions)
            // and 4.1.7's user records (new: kept by every rebuild).
            setOf("saved_filter_headers", "saved_cf_ledger", "saved_blocks", "saved_transactions", "in_flight_send", "user_records"),
            WalletStores.WALLET_AND_NETWORK_FILES.toSet(),
        )
    }

    // NATIVE-FOREIGN-FAMILIES adds three values and NO store: the setting is a key of the seed record,
    // the scan record two keys of dgb_history_rebuild. Every shipped build's wipe and removal therefore
    // already erase them (the lists above are unchanged), and each key has one writer file.
    @Test
    fun `the account-tree values live in 4-1-4 stores and each key is spelled in one file`() {
        assertEquals("dgb_wallet_seed", WalletStores.seedRecordPrefs(main))
        assertEquals("dgb_history_rebuild", app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.PREFS_BASE)
        assertTrue("dgb_history_rebuild" in WalletStores.WALLET_AND_NETWORK_PREFS)
        assertTrue("dgb_wallet_seed" in WalletStores.WALLET_PREFS)
        assertEquals("watched_accounts", WatchedAccounts.KEY)
        assertEquals("accounts_covered", app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.KEY_ACCOUNTS_COVERED)
        assertEquals("accounts_scan_floor", app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade.KEY_ACCOUNTS_SCAN_FLOOR)

        val roots = listOf(java.io.File("src/main/java"), java.io.File("../app/src/main/java"))
        fun filesSpelling(literal: String): List<String> = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" && "\"$literal\"" in it.readText() }.map { it.name }.toList()
        }
        assertEquals(listOf("WatchedAccounts.kt"), filesSpelling("watched_accounts"))
        assertEquals(listOf("HistoryRebuildOnUpgrade.kt"), filesSpelling("accounts_covered"))
        assertEquals(listOf("HistoryRebuildOnUpgrade.kt"), filesSpelling("accounts_scan_floor"))
    }
}
