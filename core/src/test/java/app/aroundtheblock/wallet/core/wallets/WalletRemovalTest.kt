package app.aroundtheblock.wallet.core.wallets

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.WipeReport
import app.aroundtheblock.wallet.core.asKeystoreAliases
import app.aroundtheblock.wallet.core.digiscope.HubSessionRevoke
import app.aroundtheblock.wallet.core.digiscope.HubTokenStore
import app.aroundtheblock.wallet.core.leftNamedFor
import app.aroundtheblock.wallet.core.sync.ChainTipStore
import app.aroundtheblock.wallet.core.wipeTestContext
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Removing one wallet never deletes another wallet's data. The active wallet is only marked: its
 * live database and session are not erased under the running process, and the next launch's
 * housekeeping erases it. Removing the last wallet on the device is the full wipe.
 */
class WalletRemovalTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        ChainTipStore.invalidateCache()
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun tearDown() {
        unmockkStatic(Log::class)
        ChainTipStore.invalidateCache()
    }

    private val legacyMain = WalletScope.legacy(false)
    private val legacyTest = WalletScope.legacy(true)

    private fun prefsOf(scope: WalletScope): Set<String> =
        (WalletStores.WALLET_AND_NETWORK_PREFS + WalletStores.WALLET_PREFS).map { WalletStores.prefsName(it, scope) }.toSet() +
            WalletStores.seedRecordPrefs(scope)

    private fun filesOf(scope: WalletScope): Set<String> =
        WalletStores.WALLET_AND_NETWORK_FILES.map { "files/" + WalletStores.fileName(it, scope) }.toSet() +
            "databases/${WalletStores.databaseName(scope)}"

    private fun aliasesOf(scope: WalletScope) = setOf(WalletStores.keyAlias(scope), WalletStores.keyAliasV2(scope)) + recordsAliasesOf(scope)

    /** The keys of its notes and contacts, one for each file: legacy's on both networks. */
    private fun recordsAliasesOf(scope: WalletScope) =
        (if (scope.isLegacy) listOf(legacyMain, legacyTest) else listOf(scope)).map(WalletStores::userRecordsAlias)

    private inner class Device(
        val releaseLegacyDbWrap: () -> Boolean = { true },
    ) {
        val vault = FakeVault()
        val prefs = InMemoryPrefsFactory()
        val root: File = tmp.newFolder()
        val ctx: Context = wipeTestContext(prefs, root).also {
            every { it.deleteSharedPreferences(any()) } returns true
        }
        val registry = WalletRegistry(
            prefs = prefs.prefsFor(WalletRegistry.PREFS),
            recordExists = { scope ->
                val p = prefs.prefsFor(WalletStores.seedRecordPrefs(scope))
                p.contains("encrypted_seed") || p.contains("encrypted_seed_v2")
            },
            recordsOnDisk = { emptyList() },
        )
        var wipes = 0

        fun eraser(release: () -> Boolean = releaseLegacyDbWrap) =
            WalletStoreEraser(ctx, vault.asKeystoreAliases(), release, { name -> prefs.prefsFor(name).all.isNotEmpty() })

        fun removal(
            active: WalletScope,
            eraser: WalletStoreEraser = eraser(),
            registry: WalletRegistry = this.registry,
            revokeHub: HubSessionRevoke = HubSessionRevoke.NONE,
        ) = WalletRemoval(
            registry, eraser, active,
            wipeAll = { wipes++; WipeReport(seedGone = true, everythingCleared = true) },
            revokeHub = revokeHub,
        )

        fun housekeeping(release: () -> Boolean = releaseLegacyDbWrap) = WalletHousekeeping(registry, eraser(release))

        /** Every store, file and alias of [scope] (both networks for legacy), each holding something. */
        fun populate(scope: WalletScope) {
            val scopes = if (scope.isLegacy) listOf(legacyMain, legacyTest) else listOf(scope)
            for (s in scopes) {
                prefsOf(s).forEach { prefs.prefsFor(it).seed("held", "$it-value") }
                filesOf(s).forEach { File(root, it).apply { parentFile!!.mkdirs() }.writeBytes(it.toByteArray()) }
            }
            prefs.prefsFor(WalletStores.seedRecordPrefs(scope)).seed("encrypted_seed_v2", "sealed-${scope.walletId}")
            aliasesOf(scope).forEach(vault::createUnboundKey)
        }

        fun installLegacy() = populate(legacyMain)

        fun addWallet(testnet: Boolean, makeActive: Boolean = false): String {
            val entry = registry.reserve(testnet, WalletOrigin.RESTORED, 1L)!!
            populate(WalletScope(entry.id, testnet))
            assertTrue(registry.complete(entry.id, makeActive))
            return entry.id
        }

        /** What [scope] holds, read from every one of its stores. */
        fun snapshot(scope: WalletScope): Map<String, Any?> {
            val scopes = if (scope.isLegacy) listOf(legacyMain, legacyTest) else listOf(scope)
            val out = linkedMapOf<String, Any?>()
            for (s in scopes) {
                prefsOf(s).forEach { out["prefs:$it"] = prefs.prefsFor(it).all.toMap() }
                filesOf(s).forEach { out["file:$it"] = File(root, it).takeIf(File::exists)?.readBytes()?.toList() }
            }
            aliasesOf(scope).forEach { out["alias:$it"] = it in vault.keys.keys }
            return out
        }

        /** Whatever is still on the device under wallet [id]'s name, on either network. */
        fun namedFor(id: String): List<String> = leftNamedFor(id, prefs, root, vault)

        fun everything(): Any = listOf(
            prefs.names().associateWith { prefs.prefsFor(it).all.toMap() },
            root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() },
            vault.keys.keys.toSet(),
        )
    }

    @Test fun `removing one wallet leaves every byte of the others`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val c = d.addWallet(false)
        val scopeC = WalletScope(c, false)
        val legacyBefore = d.snapshot(legacyMain)
        val cBefore = d.snapshot(scopeC)

        assertEquals(RemoveResult.Removed, d.removal(active = legacyMain).remove(b, "Wallet 2", "Wallet 2"))

        assertEquals(legacyBefore, d.snapshot(legacyMain))
        assertEquals(cBefore, d.snapshot(scopeC))
        assertFalse(d.eraser().anythingLeft(WalletScope(b, false)))
        assertNull(d.registry.find(b))
        assertEquals(listOf("legacy", c), d.registry.list(false).map { it.id })
    }

    /** The names multi-wallet step 2 reserves (plan task A1), as literals. */
    @Test fun `removing one wallet erases its key record, and no other reserved name`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val c = d.addWallet(true)
        val kept = listOf("dgb_wallet_keys", "dgb_wallet_keys_$c", "dgb_sync_data_legacy", "dgb_sync_data_legacy_testnet")
        (kept + "dgb_wallet_keys_$b").forEach { d.prefs.prefsFor(it).seed("held", "$it-value") }
        val bandFiles = listOf("", "_testnet").flatMap { net ->
            listOf("saved_filter_headers", "saved_cf_ledger", "saved_blocks").flatMap { listOf("${it}_legacy$net.bin", "${it}_legacy$net.bin.tmp") }
        }
        bandFiles.forEach { File(d.ctx.filesDir, it).writeBytes(byteArrayOf(1)) }
        d.vault.createUnboundKey("dgb_wallet_keys_wrap")
        assertTrue("a key record is one of the wallet's stores", d.eraser().storesLeft(WalletScope(b, false)))

        assertEquals(RemoveResult.Removed, d.removal(active = legacyMain).remove(b, "Wallet 2", "Wallet 2"))

        assertEquals("B's key record is left", emptyMap<String, Any?>(), d.prefs.prefsFor("dgb_wallet_keys_$b").all.toMap())
        assertEquals(emptyList<String>(), d.namedFor(b))
        assertEquals("reserved prefs of another wallet were touched", kept, kept.filter { d.prefs.prefsFor(it).all == mapOf("held" to "$it-value") })
        assertEquals("legacy's band files were touched", bandFiles, bandFiles.filter { File(d.ctx.filesDir, it).exists() })
        assertTrue("the shared alias was deleted", "dgb_wallet_keys_wrap" in d.vault.keys.keys)
    }

    @Test fun `removing a wallet that is not running revokes its Hub session first, and a failed revoke does not stop it`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val c = d.addWallet(false)
        val scopeB = WalletScope(b, false)
        d.prefs.prefsFor(WalletStores.prefsName(HubTokenStore.LEGACY_PREFS_NAME, scopeB)).seed(HubTokenStore.KEY_JWT, "b-jwt")
        val seen = mutableListOf<Pair<WalletScope, String?>>()
        val revoke = HubSessionRevoke { scope ->
            // Asked while the token is still in the wallet's store.
            seen += scope to d.prefs.prefsFor(WalletStores.prefsName(HubTokenStore.LEGACY_PREFS_NAME, scope)).getString(HubTokenStore.KEY_JWT, null)
        }

        assertEquals(RemoveResult.Removed, d.removal(active = legacyMain, revokeHub = revoke).remove(b, "Wallet 2", "Wallet 2"))
        assertEquals(listOf(scopeB to "b-jwt"), seen)

        val failing = HubSessionRevoke { throw java.io.IOException("offline") }
        assertEquals(RemoveResult.Removed, d.removal(active = legacyMain, revokeHub = failing).remove(c, "Wallet 3", "Wallet 3"))
        assertFalse(d.eraser().anythingLeft(WalletScope(c, false)))
    }

    @Test fun `removing the active wallet moves the active id, erases nothing, and the next launch erases it`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false, makeActive = true)
        val scopeB = WalletScope(b, false)
        assertEquals(b, d.registry.activeId(false))
        val bBefore = d.snapshot(scopeB)

        assertEquals(RemoveResult.RemovedRestartNeeded, d.removal(active = scopeB).remove(b, "Wallet 2", "Wallet 2"))

        assertEquals("legacy", d.registry.activeId(false))
        assertEquals(EntryState.REMOVING, d.registry.find(b)!!.state)
        assertEquals("B was erased under the running process", bBefore, d.snapshot(scopeB))

        assertEquals(1, d.housekeeping().run())
        assertFalse(d.eraser().anythingLeft(scopeB))
        assertNull(d.registry.find(b))
    }

    @Test fun `a removal killed mid-erase finishes at the next launch`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val scopeB = WalletScope(b, false)
        val dying = spyk(d.eraser())
        every { dying.eraseAliases(any()) } throws IllegalStateException("process killed")

        assertEquals(RemoveResult.Incomplete, d.removal(active = legacyMain, eraser = dying).remove(b, "Wallet 2", "Wallet 2"))
        assertEquals(EntryState.REMOVING, d.registry.find(b)!!.state)
        assertTrue("the record was not erased first", d.prefs.prefsFor(WalletStores.seedRecordPrefs(scopeB)).all.isEmpty())

        assertEquals(1, d.housekeeping().run())
        assertFalse(d.eraser().anythingLeft(scopeB))
    }

    @Test fun `removing the last wallet is the full wipe`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val before = d.everything()

        val result = d.removal(active = legacyMain).remove("legacy", "Wallet 1", "Wallet 1")

        assertEquals(RemoveResult.WipedEverything(WipeReport(seedGone = true, everythingCleared = true)), result)
        assertEquals(1, d.wipes)
        assertEquals("the stub wipe touches nothing; removal itself wrote nothing", before, d.everything())
    }

    @Test fun `removing legacy keeps its key while the database key record depends on it`() = runBlocking {
        val d = Device(releaseLegacyDbWrap = { false })
        d.installLegacy()
        val c = d.addWallet(false, makeActive = true)

        assertEquals(
            RemoveResult.DatabaseKeyStillOnLegacy,
            d.removal(active = WalletScope(c, false)).remove("legacy", "Wallet 1", "Wallet 1"),
        )
        assertTrue("dgb_wallet_master" in d.vault.keys.keys)
        assertEquals(EntryState.REMOVING, d.registry.find("legacy")!!.state)
        assertEquals(listOf(c), d.registry.list(false).map { it.id })

        assertEquals(0, d.housekeeping().run())
        assertEquals(EntryState.REMOVING, d.registry.find("legacy")!!.state)
        assertTrue("dgb_wallet_master" in d.vault.keys.keys)
    }

    @Test fun `removing legacy moves both networks' active id`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val c = d.addWallet(false)
        val t = d.addWallet(true)
        assertEquals("legacy", d.registry.activeId(false))
        assertEquals("legacy", d.registry.activeId(true))

        assertEquals(RemoveResult.Removed, d.removal(active = WalletScope(c, false)).remove("legacy", "Wallet 1", "Wallet 1"))

        assertEquals(c, d.registry.activeId(false))
        assertEquals(t, d.registry.activeId(true))
        assertFalse(d.eraser().anythingLeft(legacyMain))
        assertFalse(d.eraser().anythingLeft(legacyTest))
    }

    @Test fun `removing legacy keeps the custom node endpoint`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val c = d.addWallet(false, makeActive = true)
        d.prefs.prefsFor("dgb_reconcile").apply {
            seed("custom_rpc_endpoint", "https://node.example")
            seed("reconcile_done", true)
        }

        assertEquals(RemoveResult.Removed, d.removal(active = WalletScope(c, false)).remove("legacy", "Wallet 1", "Wallet 1"))

        assertEquals("https://node.example", d.prefs.prefsFor("dgb_reconcile").getString("custom_rpc_endpoint", null))
    }

    @Test fun `a wrong typed name removes nothing`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val before = d.everything()

        assertEquals(RemoveResult.NameMismatch, d.removal(active = legacyMain).remove(b, "Wallet", "Wallet 2"))

        assertEquals(before, d.everything())
        assertEquals(0, d.wipes)
        assertEquals(EntryState.READY, d.registry.find(b)!!.state)
    }

    @Test fun `removing a mainnet wallet while only testnet wallets remain is not the full wipe`() = runBlocking {
        val d = Device()
        val b = d.addWallet(false, makeActive = true)
        val t = d.addWallet(true)

        assertEquals(RemoveResult.Removed, d.removal(active = WalletScope(t, true)).remove(b, "Wallet 1", "Wallet 1"))

        assertEquals(0, d.wipes)
        assertNull(d.registry.find(b))
        assertEquals(listOf(t), d.registry.list(true).map { it.id })
        assertFalse(d.eraser().anythingLeft(WalletScope(b, false)))
    }

    @Test fun `removing the only READY wallet while another is REMOVING is the full wipe`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        assertTrue(d.registry.markRemoving(b))

        val result = d.removal(active = legacyMain).remove("legacy", "Wallet 1", "Wallet 1")

        assertTrue("$result", result is RemoveResult.WipedEverything)
        assertEquals(1, d.wipes)
    }

    @Test fun `a refused mark removes nothing and says so`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val refusing = spyk(d.registry)
        every { refusing.markRemoving(any()) } returns false
        val before = d.everything()

        assertEquals(RemoveResult.NotRemoved, d.removal(active = legacyMain, registry = refusing).remove(b, "Wallet 2", "Wallet 2"))

        assertEquals(before, d.everything())
        assertEquals(EntryState.READY, d.registry.find(b)!!.state)
    }

    @Test fun `an unknown wallet removes nothing`() = runBlocking {
        val d = Device()
        d.installLegacy()
        d.addWallet(false)
        val before = d.everything()

        assertEquals(RemoveResult.NotRemoved, d.removal(active = legacyMain).remove("00000000deadbeef", "Wallet 9", "Wallet 9"))

        assertEquals(before, d.everything())
    }

    @Test fun `a second submit of a removal already marked is left to housekeeping`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        assertTrue(d.registry.markRemoving(b))
        val refusing = spyk(d.registry)
        every { refusing.markRemoving(any()) } returns false

        assertEquals(RemoveResult.Incomplete, d.removal(active = legacyMain, registry = refusing).remove(b, "Wallet 2", "Wallet 2"))
        assertEquals(EntryState.REMOVING, d.registry.find(b)!!.state)
    }

    @Test fun `removing a wallet erases it on both networks, and no other wallet on either`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val c = d.addWallet(false)
        // Both also hold stores under the network their entry does not name.
        d.populate(WalletScope(b, true))
        d.populate(WalletScope(c, true))
        val legacyBefore = d.snapshot(legacyMain)
        val cBefore = listOf(false, true).map { d.snapshot(WalletScope(c, it)) }

        assertEquals(RemoveResult.Removed, d.removal(active = legacyMain).remove(b, "Wallet 2", "Wallet 2"))

        assertNull(d.registry.find(b))
        // Its entry, its record and its key are gone, so nothing could find a store left behind now.
        assertEquals("left with nothing naming the wallet", emptyList<String>(), d.namedFor(b))
        assertEquals(legacyBefore, d.snapshot(legacyMain))
        assertEquals(cBefore, listOf(false, true).map { d.snapshot(WalletScope(c, it)) })
        assertEquals(listOf("legacy", c), d.registry.list(false).map { it.id })
    }

    @Test fun `a removal whose other network cannot be verified is Incomplete and finishes at the next launch`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val other = WalletScope(b, true)
        d.populate(other)
        val otherSync = WalletStores.prefsName("dgb_sync_data", other)
        d.prefs.refuseWritesTo(otherSync)

        assertEquals(RemoveResult.Incomplete, d.removal(active = legacyMain).remove(b, "Wallet 2", "Wallet 2"))
        assertEquals(EntryState.REMOVING, d.registry.find(b)!!.state)
        assertTrue(d.eraser().storesLeft(other))

        // The next launch, whose write lands.
        d.prefs.prefsFor(otherSync).refuseWrites = false
        assertEquals(1, d.housekeeping().run())
        assertNull(d.registry.find(b))
        assertEquals(emptyList<String>(), d.namedFor(b))
    }

    // NATIVE-FOREIGN-FAMILIES: the setting and its scan record live in stores a removal already
    // erases (the seed record; dgb_history_rebuild). Pinned here so a later move to a store of their
    // own cannot leave them behind.
    @Test fun `removing a wallet erases its account-tree setting and scan record, and no other wallet's`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val c = d.addWallet(false)
        fun plant(scope: WalletScope) {
            d.prefs.prefsFor(WalletStores.seedRecordPrefs(scope)).seed("watched_accounts", mutableSetOf("coinomi_bip44", "coinomi_bip49"))
            d.prefs.prefsFor(WalletStores.prefsName("dgb_history_rebuild", scope)).apply {
                seed("accounts_covered", mutableSetOf("coinomi_bip44"))
                seed("accounts_scan_floor", 20_000_000L)
                seed("accounts_scan_date", 1_500_000_000L)
            }
        }
        listOf(legacyMain, WalletScope(b, false), WalletScope(c, false)).forEach(::plant)
        fun holders(key: String) = d.prefs.names().filter { d.prefs.prefsFor(it).all.containsKey(key) }.sorted()

        assertEquals(RemoveResult.Removed, d.removal(active = legacyMain).remove(b, "Wallet 2", "Wallet 2"))

        assertEquals(emptyList<String>(), d.namedFor(b))
        assertEquals(listOf("dgb_wallet_seed", "dgb_wallet_seed_$c"), holders("watched_accounts"))
        assertEquals(listOf("dgb_history_rebuild", "dgb_history_rebuild_$c"), holders("accounts_covered"))
        assertEquals(listOf("dgb_history_rebuild", "dgb_history_rebuild_$c"), holders("accounts_scan_floor"))
        assertEquals(listOf("dgb_history_rebuild", "dgb_history_rebuild_$c"), holders("accounts_scan_date"))
    }

    // COINOMI-DIGIID-APP A1: the identity properties are erased with the removed wallet's seed record,
    // and every other wallet's stay byte-identical.
    @Test fun `removing a wallet erases its Digi-ID identity properties and leaves the others' byte-identical`() = runBlocking {
        val d = Device()
        d.installLegacy()
        val b = d.addWallet(false)
        val c = d.addWallet(false)
        val keys = listOf("digiid_site_key_root", "digiid_digiscope_identity", "digiid_previous_site_key_root", "watched_accounts")
        fun plant(scope: WalletScope, root: String) {
            d.prefs.prefsFor(WalletStores.seedRecordPrefs(scope)).apply {
                seed("digiid_site_key_root", root)
                seed("digiid_digiscope_identity", "site")
                seed("digiid_previous_site_key_root", "digibyte")
                seed("watched_accounts", mutableSetOf("coinomi_bip44", "coinomi_bip49"))
            }
        }
        plant(legacyMain, "standard")
        plant(WalletScope(b, false), "standard")
        plant(WalletScope(c, false), "digibyte")
        fun valuesOf(scope: WalletScope) = d.prefs.prefsFor(WalletStores.seedRecordPrefs(scope)).durable.filterKeys { it in keys }
        val legacyBefore = valuesOf(legacyMain)
        val cBefore = valuesOf(WalletScope(c, false))
        fun holders(key: String) = d.prefs.names().filter { d.prefs.prefsFor(it).all.containsKey(key) }.sorted()

        assertEquals(RemoveResult.Removed, d.removal(active = legacyMain).remove(b, "Wallet 2", "Wallet 2"))

        assertEquals(emptyList<String>(), d.namedFor(b))
        for (key in keys) assertEquals(key, listOf("dgb_wallet_seed", "dgb_wallet_seed_$c"), holders(key))
        assertEquals("legacy's properties changed", legacyBefore, valuesOf(legacyMain))
        assertEquals("the other wallet's properties changed", cBefore, valuesOf(WalletScope(c, false)))
    }
}
