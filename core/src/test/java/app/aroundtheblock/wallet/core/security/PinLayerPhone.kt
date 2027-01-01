package app.aroundtheblock.wallet.core.security

import android.content.Context
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.Fault
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.KeysInVault
import app.aroundtheblock.wallet.core.RecordingPinStore
import app.aroundtheblock.wallet.core.UtxoManager
import app.aroundtheblock.wallet.core.WalletDataEraser
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.makeDeviceDirs
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.core.wipeTestContext
import io.mockk.clearMocks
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
 * The mocks a [PinLayerPhone] stands on, and the one phone they show at a time. MockK never lets go of a mock
 * that has a recorded call or an answer naming itself, and keeps what its answers captured: a phone with its
 * own mocks stays in memory, records and all, until [clear]. A sweep starts thousands of phones, so it hands
 * one set from each phone to the next.
 */
internal class PhoneMocks {
    private lateinit var prefs: InMemoryPrefsFactory
    private lateinit var root: File
    val ctx: Context = wipeTestContext({ prefs }, { root })
    val utxos = mockk<UtxoManager>(relaxed = true)
    val eraser = mockk<WalletDataEraser>(relaxed = true)
    private val keyStores = mutableListOf<Pair<KeysInVault, KeyStoreManager>>()
    private var used = 0

    private fun all(): Array<Any> = (listOf(utxos, eraser) + keyStores.map { it.second }).toTypedArray()

    /** From here on they show a new phone; the one before must not be used again. */
    fun show(prefs: InMemoryPrefsFactory, root: File) {
        makeDeviceDirs(root)
        this.prefs = prefs; this.root = root; used = 0
        clearMocks(ctx, *all(), answers = false)
    }

    /** A [KeyStoreManager] this phone has not handed out yet. */
    fun keyStore(vault: FakeVault, authBound: Boolean, alias: String): KeyStoreManager {
        if (used == keyStores.size) KeysInVault(vault, authBound, alias).let { keyStores += it to keyStoreManagerOver(it) }
        val (keys, ksm) = keyStores[used++]
        keys.vault = vault; keys.authBound = authBound; keys.alias = alias
        return ksm
    }

    /** After the last phone. */
    fun clear() = clearMocks(ctx, *all())
}

/**
 * One phone. [restart] is a new process: memory is gone, the disk stays. [realFile] puts the PIN store in
 * the real [FilePinStore], with its real cipher over a software key whose lookup [Fault] can answer with
 * "not there", as Android 11 and below do when the Keystore service fails.
 */
internal class PinLayerPhone(root: File, private val realFile: Boolean = false, private val mocks: PhoneMocks = PhoneMocks()) {
    val vault = FakeVault()
    val prefs = InMemoryPrefsFactory()
    val ctx: Context = mocks.also { it.show(prefs, root) }.ctx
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
    // One manager per wallet and process: a sweep asks for them many thousand times.
    private val managers = HashMap<Pair<WalletScope, Boolean>, WalletManager>()
    val factory = WalletManagerFactory { scope ->
        managers.getOrPut(scope to bound) {
            WalletManager(
                context = ctx,
                keyStoreManager = mocks.keyStore(vault, authBound = bound, alias = WalletStores.keyAlias(scope)),
                utxoManager = mocks.utxos, dataEraser = mocks.eraser, quiesceNative = { },
                createNative = { _, _ -> true }, recoverNative = { _, _, _, _ -> true }, seedNative = derive,
                rescanNative = { }, birthHeightNative = { 21_500_000L }, releaseDatabaseKey = { true },
                scope = scope, storesLeft = { false },
            )
        }
    }
    /** As `ActiveWallet.layerKeyIds` reads them. */
    private fun keyIds(): Set<String> = scopes.filter(::holds).mapNotNullTo(HashSet()) { keyIdOf(it) }
    /** As `ActiveWallet.layerKeyIdsForDrop`: a wallet on the phone whose record shows no seed means "cannot tell". */
    private fun keyIdsForDrop(): Set<String>? = if (scopes.all(::holds)) keyIds() else null
    fun keyIdOf(scope: WalletScope): String? = record(scope).getString("pin_layer_key_id", null)

    /** The wrapped keys kept aside, by ID. */
    fun kept(): Map<String, String> = pinStore.getString("pin_layer_dk_kept").orEmpty().split(';').filter { it.isNotEmpty() }
        .associate { it.substringBefore(':') to it.substringAfter(':') }

    /** What a later "enter your earlier PIN" could do: [pin] opens the kept key [scope]'s record names, and that opens the record. */
    fun keptKeyOpens(scope: WalletScope, pin: String, phrase: String, pass: String? = null): Boolean {
        val blob = kept()[keyIdOf(scope) ?: return false] ?: return false
        val kdf = Argon2idHash { p, s -> MessageDigest.getInstance("SHA-256").run { update(s); digest(p) } }
        val bytes = blob.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val opened = PinSeedLayer.unwrapDataKey(bytes, pin.toByteArray(), kdf) as? PinSeedLayer.Unwrap.Opened ?: return false
        val now = PinLayerKey.copy()
        return try { PinLayerKey.hold(opened.dataKey); opens(scope, phrase, pass) } finally { now?.let(PinLayerKey::hold) ?: PinLayerKey.drop() }
    }

    /** The update from 4.1.6 with wallets on the phone: a PIN, plain records, no wrapped key, and no choice made in 4.1.7. */
    fun asLeftBy416() {
        listOf("pin_layer_dk", "pin_layer_dk_id", "pin_layer_pin_typed", "pin_fingerprint").forEach { pinStore.remove(it) }
        PinLayerKey.drop()
    }

    /** A fingerprint on the unlock screen of a fresh process: what the app's rule lets it open. */
    fun fingerprintOpens(scope: WalletScope, phrase: String, pass: String? = null): Boolean =
        fingerprintMayUnlock(
            seedOpenInProcess = false, allowedNow = pinManager.fingerprintAllowed(),
            awaitingFirstPin = pinManager.awaitingFirstPin(), recordPlain = wm(scope).pinLayerState() == PinLayerState.NOT_LAYERED,
        ) && opens(scope, phrase, pass)
    fun pins(fingerprintClears: Boolean = false) = PinManager(
        pinStore, { p, s -> if (!Fault.op("kdf")) throw OutOfMemoryError("64 MiB"); MessageDigest.getInstance("SHA-256").run { update(s); digest(p) } }, clock, PinLayerKey, ::keyIds, ::keyIdsForDrop, fingerprintClears,
    )
    var pinManager = pins()
    fun recovery() = LostPinRecovery(pinManager, registry, factory, derive)
    fun onboarding() = OnboardingPin(pinManager, registry, factory)
    fun wallets() = PinLayerWallets(registry, factory)
    fun wm(scope: WalletScope) = factory.forScope(scope)

    fun restart() {
        prefs.reloadAll()
        managers.clear()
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
internal class ThreeWallets(val p: PinLayerPhone, layered: Boolean = true) {
    init { if (layered) p.pinManager.setPin(PIN) }
    val a = p.add(PHRASE_A); val b = p.add(PHRASE_B); val t = p.add(PHRASE_T, testnet = true)
    init { if (layered) for (s in listOf(a, b, t)) assertEquals(PinLayerState.OPENS, p.wm(s).pinLayerState()) }
}
