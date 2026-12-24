package app.aroundtheblock.wallet.core.security

import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.RecordingPinStore
import app.aroundtheblock.wallet.core.wallets.WalletIds
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-2026-11-19-B. Invariant: no onboarding path replaces or clears the app PIN while any wallet
 * record exists.
 *
 * [OnboardingPin] is the only PIN write a setup flow can reach, driven here over the real
 * [PinManager] (in-memory store) and the real [WalletRegistry]. The state every case starts from is
 * the one the first run is offered in while a wallet and its PIN are stored: the selected network
 * has no wallet, so its active wallet falls back to legacy, which holds no record.
 */
class OnboardingPinTest {

    private val current = "123456"
    private val chosen = "999999"

    private val store = RecordingPinStore()
    /** The cooldown's clocks, standing still. */
    private val clock = object : PinClock {
        override fun sinceBootMs() = 7L * 86_400_000L
        override fun bootCount() = 41
        override fun wallMs() = 1_000_000_000_000L
    }
    private val pinManager = PinManager(store, clock = clock)

    private val prefs = InMemoryPrefsFactory().prefsFor(WalletRegistry.PREFS)
    private val records = mutableSetOf<String>()
    private var legacyRecord = false
    private val registry = WalletRegistry(
        prefs = prefs,
        recordExists = { scope -> if (scope.isLegacy) legacyRecord else scope.walletId in records },
        recordsOnDisk = { records.map { it to null } },
    )
    /** Each record's identity, as its seed record holds it (scope id -> v2); none = no sealed seed. */
    private val identities = mutableMapOf<String, String>()
    private val factory = WalletManagerFactory { scope ->
        io.mockk.mockk<app.aroundtheblock.wallet.core.WalletManager>().also { wm ->
            io.mockk.every { wm.hasSavedWallet() } answers { scope.walletId in identities }
            io.mockk.every { wm.recordIdentity() } answers { identities[scope.walletId] }
        }
    }
    private val onboardingPin = OnboardingPin(pinManager, registry, factory)

    @org.junit.After fun forgetMark() = LostPinMark.clear()

    /** A READY wallet on mainnet, with its record. */
    private fun mainnetWallet(): String {
        val entry = registry.reserve(false, WalletOrigin.CREATED, 1_000L)!!
        records += entry.id
        assertTrue(registry.complete(entry.id, makeActive = true))
        return entry.id
    }

    /** The selected network (testnet) has no wallet: the app starts on the first run. */
    private fun assertFirstRunOnTestnet() {
        assertEquals("testnet lists a wallet", emptyList<String>(), registry.list(true).map { it.id })
        assertEquals(WalletIds.LEGACY, registry.activeId(true))
        assertFalse("the active wallet holds a record, so the app would start locked", legacyRecord)
        assertTrue("no wallet record is on the device", registry.anyRecordExists())
    }

    private fun assertCurrentPinStillOpens() {
        assertTrue(pinManager.hasPin())
        assertEquals(PinVerifyResult.Success, pinManager.verifyPin(current))
    }

    @Test fun `a first run beside another network's wallet cannot replace the PIN`() {
        mainnetWallet()
        pinManager.setPin(current)
        assertFirstRunOnTestnet()

        assertTrue("the stored PIN is not kept", onboardingPin.mustKeepPin())
        val refused = runCatching { onboardingPin.setFirstPin(chosen) }.exceptionOrNull()
        assertTrue("setup stored a PIN over the one that guards a wallet: $refused", refused is PinKeptException)
        assertTrue("the PIN setup chose opens the app", pinManager.verifyPin(chosen) is PinVerifyResult.Wrong)
        assertCurrentPinStillOpens()
    }

    /** RESTORE-PIN-FIRST: setup has no way to clear a PIN at all (its one clear, `clearStalePin`, is gone). */
    @Test fun `setup has no PIN clear`() {
        val src = File("src/main/java/app/aroundtheblock/wallet/core/security/OnboardingPin.kt").readText()
        assertFalse("OnboardingPin clears a PIN", Regex("\\bclearPin\\s*\\(").containsMatchIn(src))
    }

    /** The refused write is no way around the counter: a set PIN starts a clean slate, a refused one does not. */
    @Test fun `a refused setup write leaves the wrong-PIN count and its cooldown running`() {
        mainnetWallet()
        pinManager.setPin(current)
        repeat(PinManager.FREE_ATTEMPTS) { assertTrue(pinManager.verifyPin("000000") is PinVerifyResult.Wrong) }

        runCatching { onboardingPin.setFirstPin(chosen) }

        val next = pinManager.verifyPin("000000")
        assertEquals("the count was reset", PinManager.FREE_ATTEMPTS + 1, (next as PinVerifyResult.Wrong).failCount)
        assertNotNull("the fourth wrong PIN started no cooldown", next.lockedUntil)
        assertTrue("the cooldown does not hold", pinManager.verifyPin(current) is PinVerifyResult.LockedOut)
        assertTrue("the cooldown does not hold for the PIN setup chose", pinManager.verifyPin(chosen) is PinVerifyResult.LockedOut)
    }

    @Test fun `a record in any registry state keeps the PIN`() {
        // An add that never completed, with its record written.
        val pending = registry.reserve(false, WalletOrigin.RESTORED, 1_000L)!!
        records += pending.id
        pinManager.setPin(current)
        assertEquals(emptyList<String>(), registry.list(false).map { it.id })
        assertTrue("a PENDING wallet's record does not keep the PIN", onboardingPin.mustKeepPin())

        // A removal whose erase has not finished.
        assertTrue(registry.complete(pending.id, makeActive = true))
        assertTrue(registry.markRemoving(pending.id))
        assertEquals(emptyList<String>(), registry.list(false).map { it.id })
        assertTrue("a REMOVING wallet's record does not keep the PIN", onboardingPin.mustKeepPin())

        // A record the registry no longer names.
        assertTrue(registry.drop(pending.id))
        assertTrue("a record the registry lost does not keep the PIN", onboardingPin.mustKeepPin())
        assertTrue(runCatching { onboardingPin.setFirstPin(chosen) }.exceptionOrNull() is PinKeptException)
        assertCurrentPinStillOpens()
    }

    @Test fun `legacy's record keeps the PIN`() {
        legacyRecord = true
        pinManager.setPin(current)
        assertTrue(onboardingPin.mustKeepPin())
        assertTrue(runCatching { onboardingPin.setFirstPin(chosen) }.exceptionOrNull() is PinKeptException)
        assertCurrentPinStillOpens()
    }

    @Test fun `a PIN store that cannot be read beside a wallet is never no PIN`() {
        mainnetWallet()
        val unreadable = OnboardingPin(PinManager(UnavailablePinStore), registry, factory)
        assertTrue("an unreadable store read as no PIN", runCatching { unreadable.mustKeepPin() }.isFailure)
        assertTrue("a PIN was offered to an unreadable store", runCatching { unreadable.setFirstPin(chosen) }.isFailure)
    }

    // GUARDS, not red-then-green: what setup did before and must keep doing.

    @Test fun `a clean device still sets its first PIN`() {
        assertFalse(registry.anyRecordExists())
        assertFalse(onboardingPin.mustKeepPin())
        onboardingPin.setFirstPin(chosen)
        assertEquals(PinVerifyResult.Success, pinManager.verifyPin(chosen))
    }

    /** RESTORE-PIN-FIRST: a restore stores its PIN before its record, so a PIN an earlier install left is replaced, not cleared. */
    @Test fun `with no wallet record a stale PIN is replaced`() {
        pinManager.setPin(current)
        assertFalse(onboardingPin.mustKeepPin())
        onboardingPin.setFirstPin(chosen)
        assertEquals(PinVerifyResult.Success, pinManager.verifyPin(chosen))
        assertTrue(pinManager.verifyPin(current) is PinVerifyResult.Wrong)
    }

    /**
     * RESTORE-PIN-FIRST review: a first PIN set with no wallet record starts clean. An owed wipe or the
     * wipe-after-N setting left in the store by an earlier install or wallet must not carry over to the
     * wallet this setup is about to write (red before the fix: setFirstPin went through setPin, which
     * resets the counters only).
     */
    @Test fun `a first PIN with no wallet record drops a stale owed wipe and wipe-after-N`() {
        pinManager.setPin(current)
        pinManager.setWipeAfterN(true)
        store.putBoolean("pin_wipe_pending", true)
        assertTrue(pinManager.isWipePending())
        assertTrue(pinManager.isWipeAfterNEnabled())
        assertFalse(registry.anyRecordExists())

        onboardingPin.setFirstPin(chosen)

        assertFalse("the new wallet's PIN inherits an owed wipe", pinManager.isWipePending())
        assertFalse("the new wallet's PIN inherits wipe-after-N", pinManager.isWipeAfterNEnabled())
        assertEquals(PinVerifyResult.Success, pinManager.verifyPin(chosen))
    }

    /**
     * RESTORE-PIN-FIRST review (F2): over a stored record (the lost-PIN mark's branch) the first PIN is
     * stored as before; the store's wipe-after-N setting stays.
     */
    @Test fun `a PIN set over a proved record keeps wipe-after-N`() {
        legacyRecord = true
        identities[WalletIds.LEGACY] = "id-legacy"
        pinManager.setWipeAfterN(true)
        LostPinMark.set(app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false), "id-legacy")
        assertFalse(pinManager.hasPin())

        onboardingPin.setFirstPin(chosen)

        assertEquals(PinVerifyResult.Success, pinManager.verifyPin(chosen))
        assertTrue("a PIN set over a stored wallet turned wipe-after-N off", pinManager.isWipeAfterNEnabled())
    }

    /** A guard: Settings' change of a verified PIN keeps the owner's wipe-after-N choice. */
    @Test fun `changing the PIN in Settings keeps wipe-after-N`() {
        pinManager.setPin(current)
        pinManager.setWipeAfterN(true)
        pinManager.changePin(chosen)
        assertTrue("a PIN change turned wipe-after-N off", pinManager.isWipeAfterNEnabled())
    }

    /** The lost-PIN screen's mark (set by `LostPinRecovery.accept`) lets the first PIN be set over the record it proved. */
    @Test fun `a proved record's mark lets its first PIN be set`() {
        legacyRecord = true
        identities[WalletIds.LEGACY] = "id-legacy"
        LostPinMark.set(app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false), "id-legacy")
        assertFalse(pinManager.hasPin())
        assertFalse(onboardingPin.mustKeepPin())
        onboardingPin.setFirstPin(chosen)
        assertEquals(PinVerifyResult.Success, pinManager.verifyPin(chosen))
        assertEquals("the mark outlived the PIN it allowed", null, LostPinMark.current())
    }

    // LOST-PIN-PHRASE-FIRST: with a record and no PIN, no PIN without a wallet's phrase.

    @Test fun `a record with no PIN and no phrase proved sets no PIN`() {
        legacyRecord = true
        identities[WalletIds.LEGACY] = "id-legacy"
        val refused = runCatching { onboardingPin.setFirstPin(chosen) }.exceptionOrNull()
        assertTrue("a PIN was set over a stored wallet without its phrase: $refused", refused is PhraseOwedException)
        assertFalse(pinManager.hasPin())
    }

    @Test fun `another network's record with no PIN sets no PIN either`() {
        val id = mainnetWallet()
        identities[id] = "id-main"
        assertTrue(runCatching { onboardingPin.setFirstPin(chosen) }.exceptionOrNull() is PhraseOwedException)
        assertFalse(pinManager.hasPin())
    }

    @Test fun `a mark for a record whose identity changed is not honoured`() {
        legacyRecord = true
        identities[WalletIds.LEGACY] = "id-other"
        LostPinMark.set(app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false), "id-legacy")
        assertTrue(runCatching { onboardingPin.setFirstPin(chosen) }.exceptionOrNull() is PhraseOwedException)
        assertFalse(pinManager.hasPin())
    }

    @Test fun `a mark for a record that is gone is not honoured`() {
        val id = mainnetWallet()
        identities[id] = "id-main"
        LostPinMark.set(app.aroundtheblock.wallet.core.wallets.WalletScope("0123456789abcdef", false), "id-main")
        assertTrue(runCatching { onboardingPin.setFirstPin(chosen) }.exceptionOrNull() is PhraseOwedException)
        assertFalse(pinManager.hasPin())
    }

    /** The mark is no way past a PIN that is set: it never replaces one (no "Forgot PIN?", Q4). */
    @Test fun `a mark never replaces a stored PIN or its cooldown`() {
        val id = mainnetWallet()
        identities[id] = "id-main"
        pinManager.setPin(current)
        repeat(PinManager.FREE_ATTEMPTS + 1) { pinManager.verifyPin("000000") }
        LostPinMark.set(app.aroundtheblock.wallet.core.wallets.WalletScope(id, false), "id-main")
        assertTrue(runCatching { onboardingPin.setFirstPin(chosen) }.exceptionOrNull() is PinKeptException)
        assertTrue("the cooldown does not hold", pinManager.verifyPin(current) is PinVerifyResult.LockedOut)
    }

    /** Settings' change replaces a PIN; with none stored it is no way around the phrase. */
    @Test fun `changePin sets no first PIN`() {
        assertFalse(pinManager.hasPin())
        assertTrue(runCatching { pinManager.changePin(chosen) }.isFailure)
        assertFalse(pinManager.hasPin())
    }

    /**
     * "Any wallet record" is the registry's own answer, asked inside [OnboardingPin]: whoever builds
     * one hands over the registry and cannot hand over a narrower question in its place.
     */
    @Test fun `the guard asks the registry itself, not a question its builder supplies`() {
        val constructors = OnboardingPin::class.java.declaredConstructors.map { it.parameterTypes.toList() }
        assertEquals(
            "OnboardingPin can be built over something other than the PIN manager and the wallet registry",
            listOf(listOf<Class<*>>(PinManager::class.java, WalletRegistry::class.java, WalletManagerFactory::class.java)),
            constructors,
        )
    }

    /** The app module cannot write the PIN around [OnboardingPin]: both writes are `internal` to core. */
    @Test fun `the PIN writes are not visible outside core`() {
        val source = File("src/main/java/app/aroundtheblock/wallet/core/security/PinManager.kt").readText()
        for (write in listOf("setPin", "setFirstPin", "clearPin")) {
            val declared = Regex("""^\s*((?:\w+\s+)*)fun\s+$write\s*\(""", RegexOption.MULTILINE).findAll(source).toList()
            assertEquals("scanner is blind: PinManager.$write is not declared once", 1, declared.size)
            assertTrue("PinManager.$write can be called from the app", "internal" in declared.single().groupValues[1].split(Regex("""\s+""")))
        }
        // The one public replace is Settings' change of a PIN it has just verified.
        assertTrue(Regex("""^\s*fun\s+changePin\s*\(""", RegexOption.MULTILINE).containsMatchIn(source))
    }
}
