package app.aroundtheblock.wallet.core.security

import android.content.Context
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.Fault
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.RecordingPinStore
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.keyTestContext
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import io.mockk.mockk
import java.io.File
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal const val PHRASE_A = "alpha alpha alpha"
internal const val PHRASE_B = "bravo bravo bravo"
internal const val PHRASE_T = "tango tango tango"
internal const val PIN = "482913"
internal const val NEW_PIN = "715226"

/** The PIN store's Keystore key, in software. */
internal class SoftwareKeys : PinStoreKeys {
    var key: SecretKey? = null
        private set
    var made = 0
        private set
    override fun existing(): SecretKey? = key.takeIf { Fault.op("pin-key lookup") }
    override fun create(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it; made++; Fault.op("pin-key made") }
}

internal class PhoneClock : PinClock {
    var now = 7L * 86_400_000L
    override fun sinceBootMs() = now
    override fun bootCount() = 41
    override fun wallMs() = 1_000_000_000_000L + now
}

/**
 * One phone. [restart] is a new process: memory is gone, the disk stays. [realFile] puts the PIN store in
 * the real [FilePinStore], with its real cipher over a software key whose lookup [Fault] can answer with
 * "not there", as Android 11 and below do when the Keystore service fails.
 */
internal class PinLayerPhone(root: File, private val realFile: Boolean = false) {
    val vault = FakeVault()
    val prefs = InMemoryPrefsFactory()
    val ctx: Context = keyTestContext(prefs, root)
    /** False: new records are sealed under the key not bound to the device lock, as on a phone that had none. */
    var bound = true
    val pinKeys = SoftwareKeys()
    private val pinFile = File(root, "pin_store.bin")
    private val recording = RecordingPinStore()
    private fun openPinStore(): PinStore =
        if (realFile) FilePinStore.open(pinFile, KeystorePinStoreCipher(pinKeys), DirSync { Fault.op("pin-file renamed") }) else recording
    var pinStore: PinStore = openPinStore()
        private set
    val clock = PhoneClock()
    val scopes = mutableListOf<WalletScope>()
    val derive: (ByteArray, ByteArray?) -> ByteArray? = { m, p ->
        MessageDigest.getInstance("SHA-512").run { update(m); p?.let { update(it) }; digest() }
    }
    private fun record(scope: WalletScope) = ctx.getSharedPreferences(WalletStores.seedRecordPrefs(scope), 0)
    private fun holds(scope: WalletScope) = record(scope).let { it.contains("encrypted_seed") || it.contains("encrypted_seed_v2") }
    val registry = WalletRegistry(
        prefs = prefs.prefsFor(WalletRegistry.PREFS),
        recordExists = ::holds,
        recordsOnDisk = { scopes.filter { !it.isLegacy }.map { it.walletId to it.testnet } },
    )
    val factory = WalletManagerFactory { scope ->
        WalletManager(
            context = ctx,
            keyStoreManager = keyStoreManagerOver(vault, authBound = bound, alias = WalletStores.keyAlias(scope)),
            utxoManager = mockk(relaxed = true), dataEraser = mockk(relaxed = true), quiesceNative = { },
            createNative = { _, _ -> true }, recoverNative = { _, _, _, _ -> true }, seedNative = derive,
            rescanNative = { }, birthHeightNative = { 21_500_000L }, releaseDatabaseKey = { true },
            scope = scope, storesLeft = { false },
        )
    }
    private fun layered() = scopes.any { holds(it) && record(it).contains("pin_layer_key_id") }
    fun pins() = PinManager(
        pinStore, { p, s -> if (!Fault.op("kdf")) throw OutOfMemoryError("64 MiB"); MessageDigest.getInstance("SHA-256").run { update(s); digest(p) } }, clock, PinLayerKey, ::layered,
    )
    var pinManager = pins()
    fun recovery() = LostPinRecovery(pinManager, registry, factory, derive)
    fun onboarding() = OnboardingPin(pinManager, registry, factory)
    fun wallets() = PinLayerWallets(registry, factory)
    fun wm(scope: WalletScope) = factory.forScope(scope)

    fun restart() {
        prefs.reloadAll()
        PinLayerKey.drop()
        LostPinMark.clear()
        pinStore = openPinStore()
        pinManager = pins()
    }

    fun add(phrase: String, testnet: Boolean = false, pass: String? = null): WalletScope {
        val entry = registry.reserve(testnet, WalletOrigin.CREATED, 1_000L)!!
        val scope = WalletScope(entry.id, testnet)
        assertTrue(wm(scope).storeRecordOnly(phrase, pass?.toByteArray(), 1_700_000_000L, WalletOrigin.CREATED, WalletIdentityProperties.forCreated()))
        scopes += scope
        assertTrue(registry.complete(entry.id, makeActive = false))
        return scope
    }

    /** [scope] opens to exactly this [phrase] and passphrase. */
    fun opens(scope: WalletScope, phrase: String, pass: String? = null): Boolean = try {
        wm(scope).decryptStoredMnemonic()?.let { String(it) } == phrase && wm(scope).decryptStoredPassphrase()?.let { String(it) } == pass
    } catch (e: PinLayerLockedException) {
        false
    }

    fun losePin() { listOf("pin_hash", "pin_salt", "pin_method").forEach { pinStore.remove(it) } }

    fun prove(phrase: String, active: WalletScope, forgotten: Boolean = false, activeHasWallet: Boolean = true, pass: String? = null) = runBlocking {
        recovery().prove(
            phrase.toByteArray(), pass?.toByteArray(), activeHasWallet, active.walletId, active.testnet,
            openActive = { wm(active).decryptStoredMnemonic() != null }, forgotten = forgotten,
        ) { true }
    }

    fun repair(phrase: String, pass: String? = null) = runBlocking { recovery().repair(phrase.toByteArray(), pass?.toByteArray()) { true } }
}

/** Two mainnet wallets, one testnet wallet, all layered under [pin]. */
internal class ThreeWallets(val p: PinLayerPhone) {
    init { p.pinManager.setPin(PIN) }
    val a = p.add(PHRASE_A); val b = p.add(PHRASE_B); val t = p.add(PHRASE_T, testnet = true)
    init { for (s in listOf(a, b, t)) assertEquals(PinLayerState.OPENS, p.wm(s).pinLayerState()) }
}
