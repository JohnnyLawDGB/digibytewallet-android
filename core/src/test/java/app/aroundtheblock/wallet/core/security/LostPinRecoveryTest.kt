package app.aroundtheblock.wallet.core.security

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.RecordingPinStore
import app.aroundtheblock.wallet.core.SeedFingerprint
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.asKeystoreAliases
import app.aroundtheblock.wallet.core.digiid.PhraseSource
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.hex
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.sync.ChainTipStore
import app.aroundtheblock.wallet.core.wallets.AddResult
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import app.aroundtheblock.wallet.core.wallets.WalletIds
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletProvisioner
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStoreEraser
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.core.wipeTestContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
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
import java.io.File
import java.security.MessageDigest

/**
 * LOST-PIN-PHRASE-FIRST. Invariant: with a wallet record and no PIN, setting a new PIN requires a
 * wallet's recovery phrase first (design `docs/superpowers/specs/2026-11-19-lost-pin-phrase-first-design.md`).
 *
 * Pure JVM over the real [WalletManager] records, [WalletRegistry], [PinManager] and [OnboardingPin]:
 * prefs in memory, the Keystore is [FakeVault], the BIP39 derivation a stand-in. The PIN write is the
 * one a setup screen reaches ([OnboardingPin.setFirstPin]); "a PIN set" is read from the PIN store.
 */
class LostPinRecoveryTest {

    /** The guard outlives a wipe in this JVM. */
    @org.junit.After fun releaseTheWipeGuard() = app.aroundtheblock.wallet.core.WipeGuard.resetForTest()

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        ChainTipStore.invalidateCache()
        LostPinMark.clear()
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun tearDown() {
        LostPinMark.clear()
        unmockkStatic(Log::class)
        ChainTipStore.invalidateCache()
    }

    private val phraseA = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val phraseB = "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong"
    private val phraseC = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private val newPin = "246810"

    private val clock = object : PinClock {
        override fun sinceBootMs() = 7L * 86_400_000L
        override fun bootCount() = 41
        override fun wallMs() = 1_000_000_000_000L
    }

    private inner class Device {
        val vault = FakeVault()
        val prefs = InMemoryPrefsFactory()
        val root: File = tmp.newFolder()
        val ctx: Context = wipeTestContext(prefs, root).also {
            every { it.deleteSharedPreferences(any()) } returns true
        }
        val derived = mutableListOf<ByteArray>()
        var deriveThrows = false
        val deriveSeed: (ByteArray, ByteArray?) -> ByteArray? = { m, p ->
            if (deriveThrows) throw IllegalStateException("native")
            val digest = MessageDigest.getInstance("SHA-256").apply { update(m); p?.let { update(it) } }.digest()
            digest.copyOf(64).also { derived += it }
        }
        val eraser = WalletStoreEraser(ctx, vault.asKeystoreAliases(), { true }, { name -> prefs.prefsFor(name).all.isNotEmpty() })
        val registry = WalletRegistry(
            prefs = prefs.prefsFor(WalletRegistry.PREFS),
            recordExists = { scope ->
                val p = prefs.prefsFor(WalletStores.seedRecordPrefs(scope))
                p.contains("encrypted_seed") || p.contains("encrypted_seed_v2")
            },
            recordsOnDisk = {
                prefs.names().mapNotNull { WalletStores.walletIdOfSeedPrefsFile("$it.xml") }.map { it to testnetOf[it] }
            },
        )
        val testnetOf = mutableMapOf<String, Boolean>()
        val factory = WalletManagerFactory { scope ->
            WalletManager(
                context = ctx,
                keyStoreManager = keyStoreManagerOver(vault, alias = WalletStores.keyAlias(scope)),
                utxoManager = mockk(relaxed = true),
                dataEraser = mockk(relaxed = true),
                quiesceNative = { },
                seedNative = deriveSeed,
                releaseDatabaseKey = { true },
                scope = scope,
                storesLeft = eraser::storesLeft,
                checkpointTimeNative = { 1_400_000_000L + it },
            )
        }
        val provisioner = WalletProvisioner(registry, factory, eraser, deriveSeed, app.aroundtheblock.wallet.core.wallets.AddWalletGate(PinManager(RecordingPinStore())), nowSecs = { 1_800_000_000L })
        val pinStore = RecordingPinStore()
        val pinManager = PinManager(pinStore, clock = clock)
        val onboardingPin = OnboardingPin(pinManager, registry, factory)
        fun recovery() = LostPinRecovery(pinManager, registry, factory, deriveSeed)

        val legacyRecord get() = prefs.prefsFor("dgb_wallet_seed")

        /** The legacy wallet of a 4.1.4 install, holding [phrase], with both fingerprints. */
        fun installLegacy(phrase: String = phraseA) {
            vault.createUnboundKey("dgb_wallet_master")
            vault.createUnboundKey("dgb_wallet_master_v2")
            val enc = vault.encrypt("dgb_wallet_master_v2", phrase.toByteArray())
            legacyRecord.apply {
                seed("encrypted_seed_v2", hex(enc.ciphertext))
                seed("encrypted_seed_iv_v2", hex(enc.iv))
                seed("wallet_creation_time", 1_767_225_600L)
                seed("seed_fingerprint", SeedFingerprint.v1(phrase.toByteArray()))
                seed("seed_fingerprint_v2", SeedFingerprint.v2(deriveSeed(phrase.toByteArray(), null)!!))
            }
            derived.clear()
            vault.events.clear()
        }

        /** A wallet added beside legacy on [testnet], holding [phrase] (+ [pass]). */
        fun addWallet(phrase: String, pass: ByteArray? = null, testnet: Boolean = false): String {
            val entry = provisioner.prepareSeedKey(testnet, WalletOrigin.RESTORED)!!.first
            testnetOf[entry.id] = testnet
            val r = provisioner.add(entry, app.aroundtheblock.wallet.core.wallets.AddWalletProof.PIN, phrase, pass, 1_704_067_200L, WalletIdentityProperties.UPGRADE_ROW)
            assertTrue("$r", r is AddResult.Added)
            derived.clear()
            vault.events.clear()
            return entry.id
        }

        fun decrypts() = vault.events.count { it.startsWith("decrypt:") }

        fun check(phrase: String, pass: String? = null): LostPinCheck =
            recovery().check(phrase.toByteArray(), pass?.toByteArray())

        fun prove(
            phrase: String,
            pass: String? = null,
            activeHasWallet: Boolean = true,
            activeId: String = WalletIds.LEGACY,
            activeTestnet: Boolean = false,
            prompt: Boolean = true,
            openActive: () -> Boolean = { true },
        ): LostPinOutcome = runBlocking {
            recovery().prove(phrase.toByteArray(), pass?.toByteArray(), activeHasWallet, activeId, activeTestnet, openActive) { prompt }
        }

        fun pinSet(): Boolean = pinManager.hasPin()

        /** The PIN setup screen's one write, as it reaches the PIN store. */
        fun trySetPin(): Throwable? = runCatching { onboardingPin.setFirstPin(newPin) }.exceptionOrNull()
    }

    // ── The check ────────────────────────────────────────────────────────────────────────────────

    @Test fun `the right phrase matches and lets PIN setup store the PIN`() {
        val d = Device()
        d.installLegacy()
        assertTrue(d.recovery().phraseOwed())
        assertTrue("PIN setup stored a PIN before any phrase", d.trySetPin() is PhraseOwedException)

        assertEquals(LostPinOutcome.Opened(pinOnly = false), d.prove(phraseA))

        assertNull(d.trySetPin())
        assertTrue(d.pinSet())
        assertEquals(PinVerifyResult.Success, d.pinManager.verifyPin(newPin))
        assertNull("the mark outlived the PIN", LostPinMark.current())
    }

    @Test fun `a wrong phrase never sets a PIN and touches no Keystore key`() {
        val d = Device()
        d.installLegacy()
        d.addWallet(phraseB)

        assertEquals(LostPinOutcome.Mismatch, d.prove(phraseC))
        assertEquals("a wrong phrase decrypted a seed", 0, d.decrypts())
        assertNull(LostPinMark.current())
        assertTrue(d.trySetPin() is PhraseOwedException)
        assertFalse(d.pinSet())
    }

    @Test fun `a wrong phrase is not counted and can be followed by the right one`() {
        val d = Device()
        d.installLegacy()
        repeat(20) { assertEquals(LostPinOutcome.Mismatch, d.prove(phraseC)) }
        assertEquals(LostPinOutcome.Opened(false), d.prove(phraseA))
    }

    @Test fun `the right mnemonic with a wrong or missing passphrase is a mismatch`() {
        val d = Device()
        d.installLegacy()
        d.addWallet(phraseB, "secret".toByteArray())

        assertTrue(d.check(phraseB) is LostPinCheck.Mismatch)
        assertTrue(d.check(phraseB, "Secret") is LostPinCheck.Mismatch)
        assertEquals(0, d.decrypts())
        val m = d.check(phraseB, "secret")
        assertTrue("$m", m is LostPinCheck.Matched)
    }

    @Test fun `a v1-only record matches by the mnemonic and gets its v2 written`() {
        val d = Device()
        d.installLegacy()
        d.legacyRecord.edit().remove("seed_fingerprint_v2").commit()

        assertTrue(d.check(phraseA) is LostPinCheck.Matched)
        assertEquals(SeedFingerprint.v2(d.deriveSeed(phraseA.toByteArray(), null)!!), d.legacyRecord.getString("seed_fingerprint_v2", null))
        assertTrue(d.check(phraseC) is LostPinCheck.Mismatch)
    }

    @Test fun `a record with no fingerprint is compared with its sealed seed, and v2 written only on a match`() {
        val d = Device()
        d.installLegacy()
        d.legacyRecord.edit().remove("seed_fingerprint_v2").remove("seed_fingerprint").commit()

        assertTrue(d.check(phraseC) is LostPinCheck.Mismatch)
        assertTrue("the sealed seed was not read", d.decrypts() > 0)
        assertNull("a wrong phrase wrote an identity", d.legacyRecord.getString("seed_fingerprint_v2", null))

        assertTrue(d.check(phraseA) is LostPinCheck.Matched)
        assertNotNull(d.legacyRecord.getString("seed_fingerprint_v2", null))
    }

    @Test fun `a stale v2 over a sound seed is a mismatch, with no decrypt`() {
        val d = Device()
        d.installLegacy()
        d.legacyRecord.edit().putString("seed_fingerprint_v2", "00".repeat(32)).commit()

        assertTrue(d.check(phraseA) is LostPinCheck.Mismatch)
        assertEquals(0, d.decrypts())
    }

    @Test fun `a derivation that throws is Unknown, never wrong`() {
        val d = Device()
        d.installLegacy()
        d.deriveThrows = true
        assertTrue(d.check(phraseA) is LostPinCheck.Unknown)
        assertEquals(LostPinOutcome.Unchecked, d.prove(phraseA))
        assertNull(LostPinMark.current())
    }

    @Test fun `every derived seed is zeroed`() {
        val d = Device()
        d.installLegacy()
        d.check(phraseC)
        d.check(phraseA)
        assertTrue(d.derived.isNotEmpty())
        assertTrue("a derived seed was left in memory", d.derived.all { buf -> buf.all { it == 0.toByte() } })
    }

    // ── Another wallet's phrase ─────────────────────────────────────────────────────────────────

    @Test fun `a phrase of a wallet not on this phone never sets this wallet's PIN`() {
        val d = Device()
        d.installLegacy(phraseA)
        assertEquals(LostPinOutcome.Mismatch, d.prove(phraseB))
        assertTrue(d.trySetPin() is PhraseOwedException)
        assertFalse(d.pinSet())
    }

    @Test fun `a testnet wallet's phrase does not open a phone that holds a mainnet wallet`() {
        val d = Device()
        d.installLegacy(phraseA)
        d.addWallet(phraseC, testnet = true)

        assertEquals(LostPinOutcome.TestnetPhrase, d.prove(phraseC))
        assertTrue(d.trySetPin() is PhraseOwedException)
        assertFalse(d.pinSet())
    }

    @Test fun `a non-active wallet whose fingerprint was edited to the typed phrase is refused (4a)`() {
        val d = Device()
        d.installLegacy(phraseA)
        val b = d.addWallet(phraseB)
        // Someone with the prefs file puts the identity of phrase C on wallet B's record.
        d.prefs.prefsFor("dgb_wallet_seed_$b").edit()
            .putString("seed_fingerprint_v2", SeedFingerprint.v2(d.deriveSeed(phraseC.toByteArray(), null)!!)).commit()

        assertEquals(LostPinOutcome.Mismatch, d.prove(phraseC))
        assertTrue(d.trySetPin() is PhraseOwedException)
        assertFalse(d.pinSet())
    }

    @Test fun `a non-active wallet's own phrase opens the active wallet (any one wallet, Q1)`() {
        val d = Device()
        d.installLegacy(phraseA)
        val b = d.addWallet(phraseB)
        val m = d.check(phraseB)
        assertTrue(m is LostPinCheck.Matched && m.entry.id == b)
        var opened = 0
        assertEquals(LostPinOutcome.Opened(false), d.prove(phraseB) { opened++; true })
        assertEquals("the active wallet was not opened", 1, opened)
        assertNull(d.trySetPin())
    }

    // ── Rate limiting and lockout ───────────────────────────────────────────────────────────────

    @Test fun `with a PIN stored the phrase is no way past its lockout`() {
        val d = Device()
        d.installLegacy()
        d.pinManager.setPin("135790")
        repeat(PinManager.FREE_ATTEMPTS + 1) { d.pinManager.verifyPin("000000") }
        val before = HashMap(d.pinStore.map)

        assertFalse(d.recovery().phraseOwed())
        assertTrue(d.check(phraseA) is LostPinCheck.NotNeeded)
        assertEquals(LostPinOutcome.NotNeeded, d.prove(phraseA))
        assertNull("a mark was set beside a stored PIN", LostPinMark.current())
        assertTrue(d.trySetPin() is PinKeptException)
        assertEquals("the lockout state changed", before, HashMap(d.pinStore.map))
        assertTrue(d.pinManager.verifyPin("135790") is PinVerifyResult.LockedOut)
    }

    @Test fun `an owed wipe is never answered by the phrase`() {
        val d = Device()
        d.installLegacy()
        d.pinStore.putBoolean("pin_wipe_pending", true)
        assertTrue("the owed-wipe flag was not read", d.pinManager.isWipePending())
        assertTrue(d.check(phraseA) is LostPinCheck.NotNeeded)
        assertNull(LostPinMark.current())
        assertFalse(d.pinSet())
    }

    // ── Process death ───────────────────────────────────────────────────────────────────────────

    @Test fun `process death mid-flow leaves no PIN set and no phrase stored`() {
        val d = Device()
        d.installLegacy()
        fun records() = d.prefs.names().associateWith { HashMap(d.prefs.prefsFor(it).all) }.filterValues { it.isNotEmpty() }
        val before = records()

        // Killed after the match and the open, before the PIN was typed.
        assertEquals(LostPinOutcome.Opened(false), d.prove(phraseA, pass = null))
        LostPinMark.clear() // a new process: memory is gone

        assertFalse("a PIN is set", d.pinSet())
        assertTrue("the new process does not ask for the phrase", d.recovery().phraseOwed())
        assertTrue(d.trySetPin() is PhraseOwedException)
        val after = records()
        assertEquals("the check wrote to the records", before, after)
        val stored = after.values.flatMap { it.values }.map { it.toString() } + d.pinStore.map.values.map { it.toString() }
        val phraseHex = hex(phraseA.toByteArray())
        assertTrue("the phrase is stored", stored.none { it.contains("abandon") || it.contains(phraseHex) })
    }

    @Test fun `process death before the open leaves nothing that skips the phrase`() {
        val d = Device()
        d.installLegacy()
        assertEquals(LostPinOutcome.Unchecked, d.prove(phraseA, prompt = false) {
            throw KeystoreUserAuthRequiredException(RuntimeException("window"))
        })
        assertNull(LostPinMark.current())
        LostPinMark.clear()
        assertTrue(d.recovery().phraseOwed())
        assertFalse(d.pinSet())
    }

    // ── Step 4 outcomes: a PIN only over a wallet that opened ───────────────────────────────────

    @Test fun `a declined device prompt sets nothing`() {
        val d = Device()
        d.installLegacy()
        assertEquals(LostPinOutcome.Unchecked, d.prove(phraseA, prompt = false) {
            throw KeystoreUserAuthRequiredException(RuntimeException("window"))
        })
        assertTrue(d.trySetPin() is PhraseOwedException)
    }

    @Test fun `a confirmed device prompt retries the open once`() {
        val d = Device()
        d.installLegacy()
        var tries = 0
        assertEquals(LostPinOutcome.Opened(false), d.prove(phraseA) {
            if (tries++ == 0) throw KeystoreUserAuthRequiredException(RuntimeException("window")) else true
        })
        assertNull(d.trySetPin())
    }

    @Test fun `a key lost with the device lock shows the key-lost outcome and sets nothing`() {
        val d = Device()
        d.installLegacy()
        assertEquals(LostPinOutcome.KeyLost, d.prove(phraseA) { throw KeystoreKeyInvalidatedException(RuntimeException("gone")) })
        assertTrue(d.trySetPin() is PhraseOwedException)
    }

    @Test fun `a key that was not found is not said to be gone, also after the device lock, and sets nothing`() {
        val d = Device()
        d.installLegacy()
        val notFound = { KeystoreKeyInvalidatedException(RuntimeException("no such key"), proven = false) }
        assertEquals(LostPinOutcome.KeyNotFound, d.prove(phraseA) { throw notFound() })
        var tries = 0
        assertEquals(LostPinOutcome.KeyNotFound, d.prove(phraseA) {
            throw if (tries++ == 0) KeystoreUserAuthRequiredException(RuntimeException("window")) else notFound()
        })
        assertTrue(d.trySetPin() is PhraseOwedException)
    }

    @Test fun `the only wallet failing to open says it could not be read, and sets nothing`() {
        val d = Device()
        d.installLegacy()
        assertEquals(LostPinOutcome.Unreadable, d.prove(phraseA) { false })
        assertTrue(d.trySetPin() is PhraseOwedException)
        assertFalse(d.pinSet())
    }

    /** LostPinOtherWalletUnreadable: never "erase storage" on another wallet's proof; nothing is erased. */
    @Test fun `an unreadable active wallet with another wallet's phrase switches to that wallet and erases nothing`() {
        val d = Device()
        d.installLegacy(phraseA)
        val b = d.addWallet(phraseB)
        val legacyBefore = HashMap(d.legacyRecord.all)

        assertEquals(LostPinOutcome.SwitchTo(b), d.prove(phraseB, activeId = WalletIds.LEGACY) { false })
        assertFalse(d.pinSet())
        assertTrue(d.trySetPin() is PhraseOwedException)
        assertEquals("the unreadable wallet's record changed", legacyBefore, HashMap(d.legacyRecord.all))
    }

    /** LostPinNoActiveWallet (4c): the selected network holds none; the PIN only, nothing opened. */
    @Test fun `a match with no wallet on the selected network sets the PIN only`() {
        val d = Device()
        d.installLegacy()
        var opened = false
        assertEquals(LostPinOutcome.Opened(pinOnly = true), d.prove(phraseA, activeHasWallet = false) { opened = true; true })
        assertFalse("4c opened a wallet", opened)
        assertNull(d.trySetPin())
        assertTrue(d.pinSet())
        // Onboarding that follows keeps the PIN just set (INT-2026-11-19-B).
        assertTrue(d.onboardingPin.mustKeepPin())
    }

    // ── The first-run restore (cause a/b): RESTORE-PIN-FIRST ─────────────────────────────────────

    private fun restorer(d: Device): WalletManager {
        val legacy = WalletScope.legacy(false)
        d.vault.createUnboundKey("dgb_wallet_master")
        return WalletManager(
            context = d.ctx,
            keyStoreManager = keyStoreManagerOver(d.vault, alias = WalletStores.keyAlias(legacy)),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            recoverNative = { _, _, _, _ -> true },
            seedNative = d.deriveSeed,
            rescanNative = { },
            birthHeightNative = { 21_500_000L },
            releaseDatabaseKey = { true },
            scope = legacy,
            storesLeft = d.eraser::storesLeft,
            checkpointTimeNative = { 1_400_000_000L + it },
        )
    }

    /**
     * RESTORE-PIN-FIRST: the PIN is stored before the record, as PIN setup now runs them. The restore
     * keeps that PIN, sets no lost-PIN mark, and leaves a wallet behind its PIN.
     */
    @Test fun `a first-run restore after its PIN keeps the PIN and sets no mark`() {
        val d = Device()
        val restorer = restorer(d)
        assertNull("the first PIN of a clean device was refused", d.trySetPin())
        // A Coinomi restore (COINOMI-DIGIID-APP A1): its identity properties sit in the record, and the
        // PIN stored before it does not disturb them.
        val coinomi = WalletIdentityProperties.forRestored(PhraseSource.COINOMI)
        assertTrue(restorer.recoverWallet(phraseA, 1_704_067_200L, null, coinomi))
        assertEquals(WalletIdentityStore.Read.Known(coinomi), restorer.identityProperties())
        assertTrue("the restore lost the PIN stored before it", d.pinSet())
        assertEquals(PinVerifyResult.Success, d.pinManager.verifyPin(newPin))
        assertNull("the restore set the lost-PIN mark", LostPinMark.current())
        assertFalse(d.recovery().phraseOwed())
    }

    /**
     * RESTORE-PIN-FIRST, red before it: the restore no longer lets a PIN follow its record without the
     * phrase. A record written with no PIN (the old order, or the PIN store lost) owes the phrase at
     * once, in the same process.
     */
    @Test fun `a record a restore wrote with no PIN owes its phrase, even in that process`() {
        val d = Device()
        val restorer = restorer(d)
        assertTrue(restorer.recoverWallet(phraseA, 1_704_067_200L, null, WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST)))
        assertFalse(d.pinSet())
        assertNull("the restore set the lost-PIN mark", LostPinMark.current())
        assertTrue("the restore's record is let past the phrase", d.recovery().phraseOwed())
        assertTrue("a PIN was set over the record without its phrase", d.trySetPin() is PhraseOwedException)
    }

    @Test fun `a wipe drops the mark`() {
        val d = Device()
        d.installLegacy()
        assertEquals(LostPinOutcome.Opened(false), d.prove(phraseA))
        val wm = d.factory.forScope(WalletScope.legacy(false))
        runBlocking { runCatching { wm.wipeWallet() } }
        assertNull(LostPinMark.current())
    }

    // ── Source gate ─────────────────────────────────────────────────────────────────────────────

    /**
     * No PIN write is reachable around the phrase: PinManager.setFirstPin and setPin are called by
     * OnboardingPin only behind the phrase check, and setPin otherwise only by changePin (which refuses
     * with no PIN stored).
     */
    @Test fun `setPin has no caller in core but the two guarded ones`() {
        val root = File("src/main/java")
        fun callersOf(name: String) = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
            Regex("""(?<!fun )\b$name\(""").findAll(f.readText()).map { f.name }
        }.toList()
        assertEquals(listOf("OnboardingPin.kt", "PinManager.kt"), callersOf("setPin").sorted())
        assertEquals(listOf("OnboardingPin.kt"), callersOf("pinManager\\.setFirstPin"))
        val onboarding = File(root, "app/aroundtheblock/wallet/core/security/OnboardingPin.kt").readText()
        val body = onboarding.substringAfter("fun setFirstPin(")
        for (write in listOf("pinManager.setPin(", "pinManager.setFirstPin(")) {
            assertTrue("setFirstPin stores a PIN ($write) before the phrase check",
                body.indexOf("PhraseOwedException") in 0 until body.indexOf(write))
        }
        val pm = File(root, "app/aroundtheblock/wallet/core/security/PinManager.kt").readText()
        val change = pm.substringAfter("fun changePin(")
        assertTrue("changePin sets a first PIN", change.indexOf("hasPin()") in 0 until change.indexOf("setPin("))
    }
}
