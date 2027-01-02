package app.aroundtheblock.wallet.core.security

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.RecordingPinStore
import app.aroundtheblock.wallet.core.SeedFingerprint
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.keyTestContext
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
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
import java.security.MessageDigest

/**
 * PIN-LAYER with several wallets on the phone, over real seed records and one PIN store: the lost PIN,
 * "Forgot PIN?", a lost data key, and the way back from each. Invariants: no PIN is set before the
 * proven wallet's record opens without the old key; a wallet nothing opens is never the only one in
 * reach; and its own phrase always repairs it.
 */
class PinLayerWalletsTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        PinLayerKey.drop(); LostPinMark.clear(); WipeGuard.resetForTest()
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun tearDown() {
        PinLayerKey.drop(); LostPinMark.clear(); WipeGuard.resetForTest()
        mocks.forEach { it.clear() }
        unmockkStatic(Log::class)
    }

    private val phraseA = PHRASE_A
    private val phraseB = PHRASE_B
    private val phraseT = PHRASE_T
    private val mocks = mutableListOf<PhoneMocks>()
    private fun phone() = PinLayerPhone(tmp.newFolder(), mocks = PhoneMocks().also { mocks += it })
    private fun three() = ThreeWallets(phone())
    private val strange = "zulu zulu zulu"
    private val pin = PIN
    private val newPin = NEW_PIN

    // ── A lost PIN ────────────────────────────────────────────────────────────────────────────────

    @Test fun `a lost PIN with another wallet's phrase rebuilds that wallet and opens it, never the closed one`() {
        val w = three(); val p = w.p
        p.losePin(); p.restart()
        assertEquals(LostPinOutcome.OpenAfterPin(w.b.walletId, false), p.prove(phraseB, active = w.a))
        assertTrue("the proven wallet would be orphaned by the new PIN", p.opens(w.b, phraseB))
        p.onboarding().setFirstPin(newPin)
        assertEquals("not under the new key at once", PinLayerState.OPENS, p.wm(w.b).pinLayerState())
        assertTrue(p.opens(w.b, phraseB))

        // The other two say what they need, and B is always there to go back to.
        for (closed in listOf(w.a, w.t)) {
            assertEquals(PinLayerState.NEEDS_PHRASE, p.wm(closed).pinLayerState())
            assertTrue(p.wallets().needsPhrase(closed))
            val first = p.wallets().othersThan(closed).first()
            assertEquals("no way back to the wallet that opens", w.b, first.scope)
            assertFalse(first.needsPhrase)
        }
        // And each phrase brings its own wallet back, on either network, under the new key.
        assertEquals(LostPinOutcome.Mismatch, p.repair(strange))
        assertEquals(LostPinOutcome.Repaired(w.t.walletId, true), p.repair(phraseT))
        assertEquals(LostPinOutcome.Repaired(w.a.walletId, false), p.repair(phraseA))
        p.restart()
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(newPin))
        assertTrue(p.opens(w.a, phraseA) && p.opens(w.b, phraseB) && p.opens(w.t, phraseT))
    }

    @Test fun `a lost PIN beside a closed testnet wallet leads to the proven mainnet wallet`() {
        val w = three(); val p = w.p
        p.losePin(); p.restart()
        assertEquals(LostPinOutcome.OpenAfterPin(w.a.walletId, false), p.prove(phraseA, active = w.t))
        assertTrue(p.opens(w.a, phraseA))
    }

    @Test fun `a lost PIN with no wallet on the selected network still rebuilds the proven one`() {
        val p = phone(); p.pinManager.setPin(pin)
        val a = p.add(phraseA)
        p.losePin(); p.restart()
        assertEquals(LostPinOutcome.Opened(pinOnly = true), p.prove(phraseA, active = WalletScope.legacy(true), activeHasWallet = false))
        p.onboarding().setFirstPin(newPin)
        assertTrue(p.opens(a, phraseA))
    }

    // ── "Forgot PIN?" (owner, 2026-12-31) ─────────────────────────────────────────────────────────

    @Test fun `a forgotten PIN changes nothing until a phrase is proven, and the old PIN works until the new one lands`() {
        val w = three(); val p = w.p
        for (warm in listOf(true, false)) {
            if (!warm) p.restart()
            val before = listOf(w.a, w.b, w.t).map { HashMap(p.ctx.getSharedPreferences(WalletStores.seedRecordPrefs(it), 0).all) }
            val blob = p.pinStore.getString("pin_layer_dk")
            assertTrue(p.prove(strange, active = w.a, forgotten = true) is LostPinOutcome.WrongPhrase)
            assertEquals(before, listOf(w.a, w.b, w.t).map { HashMap(p.ctx.getSharedPreferences(WalletStores.seedRecordPrefs(it), 0).all) })
            assertEquals(blob, p.pinStore.getString("pin_layer_dk"))
            assertTrue("a PIN could be set with no phrase proven", runCatching { p.onboarding().setFirstPin(newPin) }.exceptionOrNull() is PinKeptException)
        }
        assertEquals(LostPinOutcome.Opened(pinOnly = false), p.prove(phraseA, active = w.a, forgotten = true))
        p.restart() // stopped before the new PIN
        assertTrue(runCatching { p.onboarding().setFirstPin(newPin) }.exceptionOrNull() is PinKeptException)
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(pin))
        assertTrue(p.opens(w.a, phraseA) && p.opens(w.b, phraseB))
    }

    @Test fun `after a forgotten PIN the proven wallet opens with the new one and every other asks for its own phrase`() {
        for (warm in listOf(true, false)) {
            val w = three(); val p = w.p
            if (!warm) p.restart()
            assertEquals(LostPinOutcome.Opened(pinOnly = false), p.prove(phraseA, active = w.a, forgotten = true))
            assertFalse("setup would keep the forgotten PIN", p.onboarding().mustKeepPin())
            p.onboarding().setFirstPin(newPin)
            assertTrue(p.onboarding().mustKeepPin())
            p.restart()
            assertTrue(p.pinManager.verifyPin(pin) is PinVerifyResult.Wrong)
            assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(newPin))
            assertTrue(p.opens(w.a, phraseA))
            assertFalse("one wallet's phrase opened another (warm=$warm)", p.opens(w.b, phraseB))
            assertEquals(LostPinOutcome.Repaired(w.b.walletId, false), p.repair(phraseB))
            assertTrue(p.opens(w.b, phraseB))
        }
    }

    @Test fun `phrases and PINs share one cooldown, and only wrong PINs count toward the wipe`() {
        val w = three(); val p = w.p
        p.pinManager.setWipeAfterN(true)
        repeat(3) { assertEquals(LostPinOutcome.WrongPhrase(null), p.prove(strange, active = w.a, forgotten = true)) }
        // The free tries are gone for the PIN too: a phrase bought none.
        assertTrue((p.pinManager.verifyPin("000000") as PinVerifyResult.Wrong).lockedUntil != null)
        assertTrue(p.prove(phraseA, active = w.a, forgotten = true) is LostPinOutcome.LockedOut)
        assertTrue(p.pinManager.verifyPin(pin) is PinVerifyResult.LockedOut)
        p.clock.now += PinManager.MAX_COOLDOWN_MS
        // A right phrase leaves the counts where they were.
        assertEquals(LostPinOutcome.Opened(pinOnly = false), p.prove(phraseA, active = w.a, forgotten = true))
        assertEquals(1 to 3, p.pinStore.getInt("pin_fail_count", -1) to p.pinStore.getInt("pin_phrase_fail_count", -1))

        repeat(20) { p.clock.now += PinManager.MAX_COOLDOWN_MS; assertTrue(p.prove(strange, active = w.a, forgotten = true) is LostPinOutcome.WrongPhrase) }
        assertFalse("phrases tripped the wipe", p.pinManager.isWipePending())
        repeat(8) { p.clock.now += PinManager.MAX_COOLDOWN_MS; assertTrue(p.pinManager.verifyPin("000000") is PinVerifyResult.Wrong) }
        assertFalse(p.pinManager.isWipePending())
        p.clock.now += PinManager.MAX_COOLDOWN_MS
        assertEquals("ten wrong PINs still wipe", PinVerifyResult.ShouldWipe, p.pinManager.verifyPin("000000"))
        assertEquals("a phrase answered an owed wipe", LostPinOutcome.NotNeeded, p.prove(phraseA, active = w.a, forgotten = true))
    }

    @Test fun `ten phrase mistakes and one wrong PIN wipe nothing, and the right PIN clears both`() {
        val w = three(); val p = w.p
        p.pinManager.setWipeAfterN(true)
        repeat(10) { p.prove(strange, active = w.a, forgotten = true); p.clock.now += PinManager.MAX_COOLDOWN_MS }
        assertEquals(11, (p.pinManager.verifyPin("000000") as PinVerifyResult.Wrong).failCount)
        assertFalse(p.pinManager.isWipePending())
        p.clock.now += PinManager.MAX_COOLDOWN_MS
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(pin))
        assertEquals(LostPinOutcome.WrongPhrase(null), p.prove(strange, active = w.a, forgotten = true))
        assertEquals(2, (p.pinManager.verifyPin("000000") as PinVerifyResult.Wrong).failCount)
    }

    @Test fun `the proof of a forgotten PIN ends with the right PIN, or when the app is left`() {
        val w = three(); val p = w.p
        p.prove(phraseA, active = w.a, forgotten = true)
        assertTrue(p.recovery().forgottenPinProved())
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(pin))
        assertFalse(p.recovery().forgottenPinProved())
        p.prove(phraseA, active = w.a, forgotten = true)
        p.recovery().forgetForgottenPinProof()
        assertTrue(runCatching { p.onboarding().setFirstPin(newPin) }.exceptionOrNull() is PinKeptException)
    }

    @Test fun `the lost-PIN check itself still answers nothing beside a stored PIN`() {
        val w = three()
        assertEquals(LostPinOutcome.NotNeeded, w.p.prove(phraseA, active = w.a))
        assertNull(LostPinMark.current())
    }

    // ── A lost key under a PIN that is right ──────────────────────────────────────────────────────

    @Test fun `a wrapped key that is gone is never replaced silently, and the wallets' phrases bring them back`() {
        val w = three(); val p = w.p
        p.pinStore.remove("pin_layer_dk"); p.restart()
        repeat(2) {
            assertEquals(PinVerifyResult.KeyLost, p.pinManager.verifyPin(pin))
            assertNull("a new key was made over layered records", p.pinStore.getString("pin_layer_dk"))
            assertFalse(PinLayerKey.held())
        }
        assertEquals(LostPinOutcome.Mismatch, p.repair(strange))
        assertEquals(PinVerifyResult.KeyLost, p.pinManager.verifyPin(pin))

        assertEquals(LostPinOutcome.Repaired(w.b.walletId, false), p.repair(phraseB))
        p.restart()
        assertEquals("the proven phrase did not lead to a new key", PinVerifyResult.Success, p.pinManager.verifyPin(pin))
        p.wallets().layerEvery()
        assertEquals(PinLayerState.OPENS, p.wm(w.b).pinLayerState())
        assertEquals(PinLayerState.NEEDS_PHRASE, p.wm(w.a).pinLayerState())
        assertEquals(LostPinOutcome.Repaired(w.a.walletId, false), p.repair(phraseA))
        assertTrue(p.opens(w.a, phraseA) && p.opens(w.b, phraseB))
        // The permission was for that one key.
        p.pinStore.remove("pin_layer_dk"); p.restart()
        assertEquals(PinVerifyResult.KeyLost, p.pinManager.verifyPin(pin))
    }

    @Test fun `a stored key another PIN wrapped is lost, kept, and no PIN change goes over it`() {
        val w = three(); val p = w.p
        // 4.1.6 changes the PIN and does not know the wrapped key.
        val other = RecordingPinStore().also { PinManager(it, { q, s -> MessageDigest.getInstance("SHA-256").run { update(s); digest(q) } }, p.clock).setPin(newPin) }
        listOf("pin_hash", "pin_salt", "pin_method").forEach { p.pinStore.putString(it, other.getString(it)!!) }
        p.restart()
        val blob = p.pinStore.getString("pin_layer_dk")
        assertEquals(PinVerifyResult.KeyLost, p.pinManager.verifyPin(newPin))
        assertTrue(runCatching { p.pinManager.changePin("999888") }.isFailure)
        assertEquals(blob, p.pinStore.getString("pin_layer_dk"))
    }

    @Test fun `repair asks for the right PIN first, and never touches a wallet that opens`() {
        val w = three(); val p = w.p
        p.restart()
        assertEquals("a phrase was checked before any PIN", LostPinOutcome.NotNeeded, p.repair(phraseA))
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(pin))
        val before = HashMap(p.ctx.getSharedPreferences(WalletStores.seedRecordPrefs(w.a), 0).all)
        assertEquals(LostPinOutcome.Mismatch, p.repair(phraseA))
        assertEquals(before, HashMap(p.ctx.getSharedPreferences(WalletStores.seedRecordPrefs(w.a), 0).all))
    }

    // ── Coverage ──────────────────────────────────────────────────────────────────────────────────

    @Test fun `one unlock layers every wallet on the phone, on both networks`() {
        val p = phone()
        val a = p.add(phraseA); val t = p.add(phraseT, testnet = true)
        assertEquals(PinLayerState.NOT_LAYERED, p.wm(a).pinLayerState())
        p.pinManager.setPin(pin)
        p.wallets().layerEvery()
        for ((s, words) in listOf(a to phraseA, t to phraseT)) {
            assertTrue(p.wm(s).recordIsPinLayered())
            assertEquals(PinLayerState.OPENS, p.wm(s).pinLayerState())
            assertTrue(p.opens(s, words))
        }
    }

    @Test fun `an envelope in another wallet's record does not open there`() {
        val w = three(); val p = w.p
        val inner = { s: WalletScope -> p.ctx.getSharedPreferences(WalletStores.seedRecordPrefs(s), 0) }
        // Both under one Keystore key here, so only the layer's own binding tells the records apart.
        val shared = keyStoreManagerOver(p.vault, alias = WalletStores.keyAlias(w.a))
        val asB = WalletManager(
            context = p.ctx, keyStoreManager = shared, utxoManager = mockk(relaxed = true), dataEraser = mockk(relaxed = true),
            quiesceNative = { }, seedNative = p.derive, releaseDatabaseKey = { true }, scope = w.b,
        )
        inner(w.b).edit()
            .putString("encrypted_seed_v2", inner(w.a).getString("encrypted_seed_v2", null))
            .putString("encrypted_seed_iv_v2", inner(w.a).getString("encrypted_seed_iv_v2", null)).commit()
        try {
            asB.decryptStoredMnemonic()
            org.junit.Assert.fail("wallet A's envelope opened as wallet B")
        } catch (e: PinLayerLockedException) {
            // expected
        }
    }

    // ── Right words that are not a wrong PIN ──────────────────────────────────────────────────────

    @Test fun `a testnet wallet's own phrase beside a mainnet wallet is never counted`() {
        val w = three(); val p = w.p
        p.pinManager.setWipeAfterN(true)
        repeat(12) { assertEquals(LostPinOutcome.TestnetPhrase, p.prove(phraseT, active = w.t, forgotten = true)) }
        assertEquals(0, p.pinStore.getInt("pin_phrase_fail_count", 0))
        assertFalse(p.pinManager.isWipePending())
        assertTrue("a testnet phrase set a PIN over a mainnet wallet", runCatching { p.onboarding().setFirstPin(newPin) }.isFailure)
    }

    @Test fun `with no PIN stored the words are told from a wrong phrase too`() {
        val w = three(); val p = w.p
        p.losePin(); p.restart()
        assertEquals(LostPinOutcome.TestnetPhrase, p.prove(phraseT, active = w.a))
        assertEquals(LostPinOutcome.Mismatch, p.prove(strange, active = w.a))
    }

    // ── The old wrapped key is kept aside (owner, 2027-01-01) ─────────────────────────────────────

    @Test fun `each forgotten PIN keeps the key it replaces, while a wallet needs it`() {
        val w = three(); val p = w.p
        val k1 = p.keyIdOf(w.b)!!
        val blob1 = p.pinStore.getString("pin_layer_dk")!!
        p.prove(phraseA, active = w.a, forgotten = true); p.onboarding().setFirstPin(newPin)
        assertEquals(mapOf(k1 to blob1), p.kept())
        // A second one, before T was repaired: B moves to the second key, which A then leaves behind.
        assertTrue(p.repair(phraseB) is LostPinOutcome.Repaired)
        val k2 = p.keyIdOf(w.b)!!
        p.prove(phraseA, active = w.a, forgotten = true); p.onboarding().setFirstPin("333444")
        assertEquals("both are needed: T by the first, B by the second", setOf(k1, k2), p.kept().keys)
        assertTrue(p.keptKeyOpens(w.t, pin, phraseT))
        assertTrue(p.keptKeyOpens(w.b, newPin, phraseB))
        assertFalse("another PIN opens a kept key", p.keptKeyOpens(w.b, pin, phraseB) || p.keptKeyOpens(w.t, newPin, phraseT))

        // A PIN change re-wraps the key in use and leaves the kept ones alone.
        val before = p.kept()
        p.pinManager.changePin("555666")
        assertEquals(before, p.kept())
        // Each goes with the last record that names it.
        p.repair(phraseB); assertEquals(setOf(k1), p.kept().keys)
        p.repair(phraseT); assertEquals(emptySet<String>(), p.kept().keys)
        p.restart()
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin("555666"))
        assertTrue(p.opens(w.a, phraseA) && p.opens(w.b, phraseB) && p.opens(w.t, phraseT))
    }

    @Test fun `a kept key goes at the next unlock once its wallet was removed, and with the PIN store`() {
        val w = three(); val p = w.p
        p.prove(phraseA, active = w.a, forgotten = true); p.onboarding().setFirstPin(newPin)
        p.repair(phraseT)
        p.scopes.remove(w.b) // the wallet was removed
        p.restart(); p.pinManager.verifyPin(newPin)
        assertEquals(emptySet<String>(), p.kept().keys)

        val x = three(); val q = x.p
        q.prove(phraseA, active = x.a, forgotten = true); q.onboarding().setFirstPin(newPin)
        assertEquals(1, q.kept().size)
        q.pinManager.clearPin() // the wipe's own clear
        assertEquals(emptySet<String>(), q.kept().keys)
    }

    @Test fun `with one wallet nothing is kept, and a key with no ID is kept while a record is unexplained`() {
        val one = phone(); one.pinManager.setPin(pin); val a = one.add(phraseA)
        one.prove(phraseA, active = a, forgotten = true); one.onboarding().setFirstPin(newPin)
        assertEquals(emptySet<String>(), one.kept().keys)

        val w = three(); val p = w.p
        p.pinStore.remove("pin_layer_dk_id")
        p.prove(phraseA, active = w.a, forgotten = true); p.onboarding().setFirstPin(newPin)
        assertEquals(1, p.kept().size)
        p.repair(phraseB); assertEquals(1, p.kept().size)
        p.repair(phraseT); assertEquals(0, p.kept().size)
    }

    // ── The fingerprint before the first PIN (owner, 2027-01-01) ──────────────────────────────────

    private fun updated(): ThreeWallets { // three plain wallets, as 4.1.6 leaves them
        val p = phone(); p.pinManager.setPin(pin); p.asLeftBy416()
        return ThreeWallets(p, layered = false).also { p.restart() }
    }

    @Test fun `until the PIN is entered a fingerprint opens every plain wallet, and never after`() {
        val w = updated(); val p = w.p
        val all = listOf(w.a to phraseA, w.b to phraseB, w.t to phraseT)
        repeat(2) { for ((s, words) in all) assertTrue(p.fingerprintOpens(s, words)); p.restart() }
        assertTrue(all.none { (s, _) -> p.wm(s).recordIsPinLayered() })
        // One wrong PIN less than a cooldown changes nothing, a cooldown stops it, and it never resets the count.
        repeat(4) { p.pinManager.verifyPin("000000") }
        assertFalse(p.fingerprintOpens(w.a, phraseA))
        p.clock.now += PinManager.MAX_COOLDOWN_MS
        assertTrue(p.fingerprintOpens(w.a, phraseA))
        assertEquals(4, p.pinStore.getInt("pin_fail_count", -1))

        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(pin))
        // Stopped before anything was layered: every record is still plain, and the fingerprint is over.
        p.restart()
        assertTrue(all.none { (s, words) -> p.fingerprintOpens(s, words) })
        // For good, also when the key is lost later and a wallet is plain.
        p.pinStore.remove("pin_layer_dk"); p.restart()
        assertTrue(all.none { (s, words) -> p.fingerprintOpens(s, words) })
    }

    @Test fun `any layered wallet on the phone ends it for the plain ones too`() {
        val w = updated(); val p = w.p
        PinLayerKey.hold(ByteArray(32) { 7 }); p.wm(w.b).layerIfPlain(); p.restart()
        assertFalse(p.fingerprintOpens(w.b, phraseB))
        assertFalse(p.fingerprintOpens(w.a, phraseA))
    }

    @Test fun `it is only for a fingerprint that was on, and only until the user chose`() {
        for (on in listOf(false, true)) {
            val w = updated(); val p = w.p
            p.pinManager.setFingerprint(on)
            assertFalse("on=$on", p.fingerprintOpens(w.a, phraseA))
        }
        val fresh = phone()
        fresh.onboarding().setFirstPin(pin)
        assertFalse(fresh.pinManager.awaitingFirstPin())
    }

    @Test fun `a right PIN whose key step failed does not end it`() {
        val w = updated(); val p = w.p
        app.aroundtheblock.wallet.core.Fault.arm(app.aroundtheblock.wallet.core.Fault.Mode.FAIL_FROM, 3)
        val answer = p.pinManager.verifyPin(pin)
        app.aroundtheblock.wallet.core.Fault.reset()
        assertEquals(PinVerifyResult.KeyNotReady, answer)
        p.restart()
        assertTrue("locked out by a phone short of memory", p.fingerprintOpens(w.a, phraseA))
    }

    @Test fun `a passphrase that is missing or wrong is refused like any phrase, and the record says nothing of the words`() {
        val p = phone(); p.pinManager.setPin(pin)
        val s = p.add(phraseB, pass = "correct horse")
        p.restart()
        for (typed in listOf(null, "wrong")) assertEquals(LostPinOutcome.WrongPhrase(null), p.prove(phraseB, active = s, forgotten = true, pass = typed))
        assertEquals(2, p.pinStore.getInt("pin_phrase_fail_count", 0))
        assertEquals(LostPinOutcome.Opened(false), p.prove(phraseB, active = s, forgotten = true, pass = "correct horse"))
        val fields = p.ctx.getSharedPreferences(WalletStores.seedRecordPrefs(s), 0).all.keys
        assertTrue("$fields", fields.none { "word" in it })
    }

    @Test fun `a record that reads as empty once costs no kept key`() {
        val w = three(); val p = w.p
        p.prove(phraseA, active = w.a, forgotten = true); p.onboarding().setFirstPin(newPin)
        p.repair(phraseT) // B alone needs the old key now
        p.restart()
        p.prefs.prefsFor(WalletStores.seedRecordPrefs(w.b)).readAsEmpty()
        assertEquals("an empty read holds up no unlock", PinVerifyResult.Success, p.pinManager.verifyPin(newPin))
        // And a key replaced while it reads so is kept with the others.
        p.prove(phraseA, active = w.a, forgotten = true); p.onboarding().setFirstPin("333444")
        p.restart()
        assertTrue("B's key was dropped over a read that failed", p.keptKeyOpens(w.b, pin, phraseB))
        p.pinManager.verifyPin("333444"); p.repair(phraseT)
        assertEquals("what is known again to be unneeded goes", setOf(p.keyIdOf(w.b)), p.kept().keys)
    }

    @Test fun `before the first PIN a fingerprint clears the counts, after it never`() {
        for (clears in listOf(false, true)) {
            val w = updated(); val p = w.p
            fun pins() = p.pins(clears)
            repeat(3) { pins().verifyPin("000000") }
            pins().fingerprintOpenedWallet()
            assertEquals(if (clears) 0 else 3, p.pinStore.getInt("pin_fail_count", -1))
            assertEquals(PinVerifyResult.Success, pins().verifyPin(pin))
            repeat(2) { pins().verifyPin("000000") }
            pins().fingerprintOpenedWallet()
            assertEquals("a fingerprint reset the count after the first PIN", 2, p.pinStore.getInt("pin_fail_count", -1))
        }
        // The owner's answers of 2027-01-01.
        assertEquals(listOf(true, true, true), listOf(FirstPinPolicy.FINGERPRINT_CLEARS_COUNT, FirstPinPolicy.OFFER_NEW_WALLET, FirstPinPolicy.ADD_WALLET_BY_FINGERPRINT))
    }

    @Test fun `before the first PIN a forgotten PIN's new one opens every wallet`() {
        val w = updated(); val p = w.p
        assertTrue(p.recovery().beforeFirstPin())
        assertEquals(LostPinOutcome.Opened(false), p.prove(phraseA, active = w.a, forgotten = true))
        p.onboarding().setFirstPin(newPin); p.restart()
        assertFalse(p.recovery().beforeFirstPin())
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(newPin))
        for ((s, words) in listOf(w.a to phraseA, w.b to phraseB, w.t to phraseT)) {
            assertEquals(PinLayerState.OPENS, p.wm(s).pinLayerState())
            assertTrue(p.opens(s, words))
        }
    }

    @Test fun `before the first PIN a wrong guess a day beside the fingerprint never reaches the wipe`() {
        val w = updated(); val p = w.p
        // The production setting, not the test's own.
        fun pins() = PinManager(p.pinStore, { q, s -> java.security.MessageDigest.getInstance("SHA-256").run { update(s); digest(q) } }, p.clock, PinLayerKey)
        pins().setWipeAfterN(true)
        repeat(PinManager.WIPE_THRESHOLD * 2) {
            p.clock.now += 86_400_000L
            assertTrue(pins().verifyPin("000000") is PinVerifyResult.Wrong)
            assertTrue(pins().fingerprintAllowed())
            pins().fingerprintOpenedWallet()
        }
        // Ten guesses with no fingerprint between them still do, and a cooldown takes no fingerprint.
        repeat(PinManager.WIPE_THRESHOLD - 1) { p.clock.now += PinManager.MAX_COOLDOWN_MS; pins().verifyPin("000000") }
        assertFalse(pins().fingerprintAllowed())
        p.clock.now += PinManager.MAX_COOLDOWN_MS
        assertEquals(PinVerifyResult.ShouldWipe, pins().verifyPin("000000"))
    }
}
