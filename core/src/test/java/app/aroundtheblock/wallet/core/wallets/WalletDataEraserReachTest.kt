package app.aroundtheblock.wallet.core.wallets

import android.util.Log
import app.aroundtheblock.wallet.core.AndroidWalletDataEraser
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.asKeystoreAliases
import app.aroundtheblock.wallet.core.digiscope.HubTokenStore
import app.aroundtheblock.wallet.core.sync.ChainTipStore
import app.aroundtheblock.wallet.core.wipeTestContext
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * F12. The full wipe erases legacy's stores through [AndroidWalletDataEraser], which names them
 * itself; [WalletStores] is the one list of per-wallet stores. This holds the two together: every
 * per-wallet base in that list, under legacy's names on both networks, is reached by the full wipe.
 * A per-wallet base added to [WalletStores] later fails here until the full wipe reaches it. So do
 * the names multi-wallet step 2 reserves for legacy: its key record and its own band's stores.
 */
class WalletDataEraserReachTest {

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

    @Test fun `every per-wallet store is reached by the full wipe`() {
        val prefs = InMemoryPrefsFactory()
        val root = tmp.newFolder()
        val ctx = wipeTestContext(prefs, root)
        val vault = FakeVault()
        val eraser = AndroidWalletDataEraser(ctx, vault.asKeystoreAliases()) {
            HubTokenStore(prefs.prefsFor(HubTokenStore.LEGACY_PREFS_NAME), { prefs.prefsFor(HubTokenStore.SECURE_PREFS_NAME) })
        }
        val legacy = listOf(false, true).map(WalletScope::legacy)
        val hubStores = setOf(HubTokenStore.LEGACY_PREFS_NAME, HubTokenStore.SECURE_PREFS_NAME)

        val prefsNames = legacy.flatMap { s ->
            (WalletStores.WALLET_AND_NETWORK_PREFS + WalletStores.WALLET_PREFS + WalletStores.RESERVED_WALLET_PREFS)
                .map { WalletStores.prefsName(it, s) } +
                // Reserved for step 2: legacy's own band (WIPE-RESERVED-NAMES).
                WalletStores.BAND_PREFS.map { WalletStores.bandPrefsName(it, s) }
        }.distinct()
        prefsNames.forEach { name ->
            // The Hub session stores hold one thing, the token, and the wipe removes the token.
            prefs.prefsFor(name).seed(if (name in hubStores) HubTokenStore.KEY_JWT else "held", "$name-value")
        }
        val files = legacy.flatMap { s ->
            (WalletStores.WALLET_AND_NETWORK_FILES.map { WalletStores.fileName(it, s) } +
                WalletStores.BAND_FILES.map { WalletStores.bandFileName(it, s) })
                .flatMap { name -> listOf(File(ctx.filesDir, name), File(ctx.filesDir, "$name.tmp")) }
        }
        files.forEach { it.writeBytes(byteArrayOf(1)) }

        // The keys of the notes and contacts: legacy's, and one of a wallet nothing else names any more.
        val recordsKeys = legacy.map(WalletStores::userRecordsAlias) + "dgb_user_records_key_0123456789abcdef_testnet"
        recordsKeys.forEach(vault::createUnboundKey)

        eraser.eraseSeedCiphertext()
        eraser.eraseSyncData()
        eraser.eraseBloomPeerCache()
        eraser.eraseWatchedAddresses()
        eraser.eraseOutgoingTx()
        eraser.eraseCfSyncState()
        eraser.eraseDatabase()
        eraser.eraseLeftoverState()
        eraser.eraseHubSession()

        assertEquals(
            "per-wallet prefs the full wipe does not reach",
            emptyList<String>(),
            prefsNames.filter { prefs.prefsFor(it).all.isNotEmpty() },
        )
        assertEquals("per-wallet files the full wipe does not reach", emptyList<String>(), files.filter { it.exists() }.map { it.name })
        assertEquals("records keys the full wipe does not reach", emptyList<String>(), recordsKeys.filter { it in vault.keys })
    }
}
