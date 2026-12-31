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
        unmockkStatic(Log::class)
    }

    private val phraseA = "alpha alpha alpha"
    private val phraseB = "bravo bravo bravo"
    private val phraseT = "tango tango tango"
    private val strange = "zulu zulu zulu"
    private val pin = "482913"
    private val newPin = "715226"

    private class Clock : PinClock {
        var now = 7L * 86_400_000L
        override fun sinceBootMs() = now
        override fun bootCount() = 41
        override fun wallMs() = 1_000_000_000_000L + now
    }

    /** One phone. [restart] is a new process: memory is gone, the disk stays. */
    private inner class Phone {
        val vault = FakeVault()
        val prefs = InMemoryPrefsFactory()
        val ctx: Context = keyTestContext(prefs, tmp.newFolder())
        val pinStore = RecordingPinStore()
        val clock = Clock()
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
                keyStoreManager = keyStoreManagerOver(vault, alias = WalletStores.keyAlias(scope)),
                utxoManager = mockk(relaxed = true), dataEraser = mockk(relaxed = true), quiesceNative = { },
                createNative = { _, _ -> true }, recoverNative = { _, _, _, _ -> true }, seedNative = derive,
                rescanNative = { }, birthHeightNative = { 21_500_000L }, releaseDatabaseKey = { true },
                scope = scope, storesLeft = { false },
            )
        }
        private fun layered() = scopes.any { holds(it) && record(it).contains("pin_layer_key_id") }
        fun pins() = PinManager(
            pinStore, { p, s -> MessageDigest.getInstance("SHA-256").run { update(s); digest(p) } }, clock, PinLayerKey, ::layered,
        )
        var pinManager = pins()
        fun recovery() = LostPinRecovery(pinManager, registry, factory, derive)
        fun onboarding() = OnboardingPin(pinManager, registry, factory)
        fun wallets() = PinLayerWallets(registry, factory)
        fun wm(scope: WalletScope) = factory.forScope(scope)

        fun restart() { PinLayerKey.drop(); LostPinMark.clear(); pinManager = pins() }

        fun add(phrase: String, testnet: Boolean = false): WalletScope {
            val entry = registry.reserve(testnet, WalletOrigin.CREATED, 1_000L)!!
            val scope = WalletScope(entry.id, testnet)
            assertTrue(wm(scope).storeRecordOnly(phrase, null, 1_700_000_000L, WalletOrigin.CREATED, WalletIdentityProperties.forCreated()))
            scopes += scope
            assertTrue(registry.complete(entry.id, makeActive = false))
            return scope
        }

        fun opens(scope: WalletScope, phrase: String): Boolean = try {
            wm(scope).decryptStoredMnemonic()?.let { String(it) } == phrase
        } catch (e: PinLayerLockedException) {
            false
        }

        fun losePin() { listOf("pin_hash", "pin_salt", "pin_method").forEach { pinStore.remove(it) } }

        fun prove(phrase: String, active: WalletScope, forgotten: Boolean = false, activeHasWallet: Boolean = true) = runBlocking {
            recovery().prove(
                phrase.toByteArray(), null, activeHasWallet, active.walletId, active.testnet,
                openActive = { wm(active).decryptStoredMnemonic() != null }, forgotten = forgotten,
            ) { true }
        }

        fun repair(phrase: String) = runBlocking { recovery().repair(phrase.toByteArray(), null) { true } }
    }

    /** Two mainnet wallets, one testnet wallet, all layered under [pin]. */
    private inner class Three(val p: Phone = Phone()) {
        init { p.pinManager.setPin(pin) }
        val a = p.add(phraseA); val b = p.add(phraseB); val t = p.add(phraseT, testnet = true)
        init { for (s in listOf(a, b, t)) assertEquals(PinLayerState.OPENS, p.wm(s).pinLayerState()) }
    }

    // ── A lost PIN ────────────────────────────────────────────────────────────────────────────────

    @Test fun `a lost PIN with another wallet's phrase rebuilds that wallet and opens it, never the closed one`() {
        val w = Three(); val p = w.p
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
        val w = Three(); val p = w.p
        p.losePin(); p.restart()
        assertEquals(LostPinOutcome.OpenAfterPin(w.a.walletId, false), p.prove(phraseA, active = w.t))
        assertTrue(p.opens(w.a, phraseA))
    }

    @Test fun `a lost PIN with no wallet on the selected network still rebuilds the proven one`() {
        val p = Phone(); p.pinManager.setPin(pin)
        val a = p.add(phraseA)
        p.losePin(); p.restart()
        assertEquals(LostPinOutcome.Opened(pinOnly = true), p.prove(phraseA, active = WalletScope.legacy(true), activeHasWallet = false))
        p.onboarding().setFirstPin(newPin)
        assertTrue(p.opens(a, phraseA))
    }

    // ── "Forgot PIN?" (owner, 2026-12-31) ─────────────────────────────────────────────────────────

    @Test fun `a forgotten PIN changes nothing until a phrase is proven, and the old PIN works until the new one lands`() {
        val w = Three(); val p = w.p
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
            val w = Three(); val p = w.p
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

    @Test fun `a phrase in place of the PIN is counted, cools down and wipes like a wrong PIN`() {
        val w = Three(); val p = w.p
        p.pinManager.setWipeAfterN(true)
        repeat(3) { assertEquals(LostPinOutcome.WrongPhrase(null), p.prove(strange, active = w.a, forgotten = true)) }
        assertTrue((p.prove(strange, active = w.a, forgotten = true) as LostPinOutcome.WrongPhrase).lockedUntil != null)
        // In the cooldown even the right phrase is not looked at, and neither is the PIN.
        assertTrue(p.prove(phraseA, active = w.a, forgotten = true) is LostPinOutcome.LockedOut)
        assertTrue(p.pinManager.verifyPin(pin) is PinVerifyResult.LockedOut)
        // A right phrase leaves the count where it was: the next wrong entry is still the fifth.
        p.clock.now += PinManager.MAX_COOLDOWN_MS
        assertEquals(LostPinOutcome.Opened(pinOnly = false), p.prove(phraseA, active = w.a, forgotten = true))
        assertEquals(4, p.pinStore.getInt("pin_fail_count", -1))
        repeat(5) { p.clock.now += PinManager.MAX_COOLDOWN_MS; p.prove(strange, active = w.a, forgotten = true) }
        p.clock.now += PinManager.MAX_COOLDOWN_MS
        assertEquals(LostPinOutcome.WipeOwed, p.prove(strange, active = w.a, forgotten = true))
        assertTrue(p.pinManager.isWipePending())
        assertEquals("a phrase answered an owed wipe", LostPinOutcome.NotNeeded, p.prove(phraseA, active = w.a, forgotten = true))
    }

    @Test fun `the proof of a forgotten PIN ends with the right PIN, or when the app is left`() {
        val w = Three(); val p = w.p
        p.prove(phraseA, active = w.a, forgotten = true)
        assertTrue(p.recovery().forgottenPinProved())
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(pin))
        assertFalse(p.recovery().forgottenPinProved())
        p.prove(phraseA, active = w.a, forgotten = true)
        p.recovery().forgetForgottenPinProof()
        assertTrue(runCatching { p.onboarding().setFirstPin(newPin) }.exceptionOrNull() is PinKeptException)
    }

    @Test fun `the lost-PIN check itself still answers nothing beside a stored PIN`() {
        val w = Three()
        assertEquals(LostPinOutcome.NotNeeded, w.p.prove(phraseA, active = w.a))
        assertNull(LostPinMark.current())
    }

    // ── A lost key under a PIN that is right ──────────────────────────────────────────────────────

    @Test fun `a wrapped key that is gone is never replaced silently, and the wallets' phrases bring them back`() {
        val w = Three(); val p = w.p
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
        val w = Three(); val p = w.p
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
        val w = Three(); val p = w.p
        p.restart()
        assertEquals("a phrase was checked before any PIN", LostPinOutcome.NotNeeded, p.repair(phraseA))
        assertEquals(PinVerifyResult.Success, p.pinManager.verifyPin(pin))
        val before = HashMap(p.ctx.getSharedPreferences(WalletStores.seedRecordPrefs(w.a), 0).all)
        assertEquals(LostPinOutcome.Mismatch, p.repair(phraseA))
        assertEquals(before, HashMap(p.ctx.getSharedPreferences(WalletStores.seedRecordPrefs(w.a), 0).all))
    }

    // ── Coverage ──────────────────────────────────────────────────────────────────────────────────

    @Test fun `one unlock layers every wallet on the phone, on both networks`() {
        val p = Phone()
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
        val w = Three(); val p = w.p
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
}
