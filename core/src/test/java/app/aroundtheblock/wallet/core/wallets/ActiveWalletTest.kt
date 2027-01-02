package app.aroundtheblock.wallet.core.wallets

import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.wipeTestContext
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ActiveWalletTest {
    private val roots = mutableListOf<java.io.File>()

    private fun context(testnet: Boolean, prefs: InMemoryPrefsFactory = InMemoryPrefsFactory()): android.content.Context {
        if (testnet) prefs.prefsFor("dgb_settings").seed("dgb_network_testnet", true)
        val root = Files.createTempDirectory("active-wallet").toFile().also { roots += it }
        return wipeTestContext(prefs, root)
    }

    @Before @After
    fun reset() = ActiveWallet.resetForTest()

    @After
    fun cleanup() = roots.forEach { it.deleteRecursively() }

    @Test
    fun `with no registry the scope is legacy on the selected network`() {
        assertEquals(WalletScope.legacy(true), ActiveWallet.scope(context(testnet = true)))
    }

    @Test
    fun `the scope is resolved once per application context`() {
        val prefs = InMemoryPrefsFactory()
        // Records must exist for a wallet to resolve as active.
        prefs.prefsFor("dgb_wallet_seed").seed("encrypted_seed_v2", "x")
        val ctx = context(false, prefs)
        val registry = ActiveWallet.registry(ctx)
        val b = registry.reserve(false, WalletOrigin.CREATED, 1L)!!
        prefs.prefsFor("dgb_wallet_seed_${b.id}").seed("encrypted_seed_v2", "x")
        assertEquals(true, registry.complete(b.id, makeActive = false))
        assertEquals(WalletScope.legacy(false), ActiveWallet.scope(ctx))
        assertEquals(true, registry.setActive(false, b.id))
        assertEquals(WalletScope.legacy(false), ActiveWallet.scope(ctx))
        ActiveWallet.resetForTest()
        assertEquals(WalletScope(b.id, false), ActiveWallet.scope(ctx))
    }

    @Test
    fun `a different application context resolves afresh`() {
        val first = context(testnet = false)
        assertEquals(WalletScope.legacy(false), ActiveWallet.scope(first))
        assertEquals(WalletScope.legacy(true), ActiveWallet.scope(context(testnet = true)))
        assertEquals(WalletScope.legacy(true), ActiveWallet.scope(context(testnet = true)))
    }

    // ── PIN-LAYER: is any wallet's record layered ──────────────────────────────────────────────────

    /** A phone whose legacy wallet is plain and whose added wallet [id] is layered, its record on disk. */
    private fun withLayeredSecond(id: String = "a1b2c3d4a1b2c3d4"): android.content.Context {
        val prefs = InMemoryPrefsFactory()
        prefs.prefsFor("dgb_wallet_seed").seed("encrypted_seed_v2", "x")
        prefs.prefsFor("dgb_wallet_seed_$id").apply { seed("encrypted_seed_v2", "x"); seed("pin_layer_key_id", "k") }
        val ctx = context(false, prefs)
        java.io.File(ctx.dataDir, "shared_prefs").mkdirs()
        java.io.File(ctx.dataDir, "shared_prefs/dgb_wallet_seed_$id.xml").writeText("<map/>")
        return ctx
    }

    @Test
    fun `a layered wallet other than the first is seen`() {
        assertEquals(setOf("k"), ActiveWallet.layerKeyIds(withLayeredSecond()))
        assertEquals(emptySet<String>(), ActiveWallet.layerKeyIds(context(false)))
    }

    @Test
    fun `records that cannot be listed are an error, never no other wallets`() {
        val ctx = context(false)
        java.io.File(ctx.dataDir, "shared_prefs").writeText("not a directory") // listFiles answers null
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { ActiveWallet.layerKeyIds(ctx) }
    }

    @Test
    fun `for dropping a key a seed file or a listed wallet that shows no seed cannot be told`() {
        assertEquals(setOf("k"), ActiveWallet.layerKeyIdsForDrop(withLayeredSecond()))
        assertEquals(emptySet<String>(), ActiveWallet.layerKeyIdsForDrop(context(false)))
        for (name in listOf("dgb_wallet_seed.xml", "dgb_wallet_seed_ffffffffffffffff.xml", "dgb_wallet_seed_ffffffffffffffff.xml.bak")) {
            val prefs = InMemoryPrefsFactory()
            val ctx = context(false, prefs)
            java.io.File(ctx.dataDir, "shared_prefs").mkdirs()
            java.io.File(ctx.dataDir, "shared_prefs/$name").writeText("")
            assertEquals(name, null, ActiveWallet.layerKeyIdsForDrop(ctx))
            assertEquals("an empty leftover would hold up making a key", emptySet<String>(), ActiveWallet.layerKeyIds(ctx))
        }
        val listed = context(false)
        ActiveWallet.registry(listed).reserve(false, WalletOrigin.CREATED, 1L)!!
        assertEquals(null, ActiveWallet.layerKeyIdsForDrop(listed))
        val unlistable = context(false)
        java.io.File(unlistable.dataDir, "shared_prefs").writeText("not a directory")
        assertEquals(null, ActiveWallet.layerKeyIdsForDrop(unlistable))
    }
}
