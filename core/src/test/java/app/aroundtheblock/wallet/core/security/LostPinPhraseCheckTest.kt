package app.aroundtheblock.wallet.core.security

import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.RecordingPinStore
import app.aroundtheblock.wallet.core.SealedIdentity
import app.aroundtheblock.wallet.core.SeedFingerprint
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.wallets.FingerprintVerdict
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.fingerprintVerdict
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * LOST-PIN-PHRASE-FIRST, the match rule (design §3 "The check", §6 `LostPinPhraseCheckTest`).
 * Invariant: with a wallet record and no PIN, only the recovery phrase of a wallet on this phone,
 * confirmed against that wallet's SEALED seed, lets a new PIN be set. Any other valid phrase, a
 * malformed one, or a record that cannot be read sets nothing.
 */
class LostPinPhraseCheckTest {

    private val right = "right phrase words".toByteArray()
    private val other = "another valid phrase".toByteArray()
    private val pass = "hunter2".toByteArray()

    /** Stand-in for BIP39 PBKDF2: deterministic, 64 bytes, passphrase-sensitive. Records every seed it hands out. */
    private val handedOut = mutableListOf<ByteArray>()
    private var deriveThrows = false
    private val derive: (ByteArray, ByteArray?) -> ByteArray? = { m, p ->
        if (deriveThrows) throw IllegalStateException("derivation failed")
        val d = MessageDigest.getInstance("SHA-512")
        d.update(m); d.update(0); p?.let { d.update(it) }
        d.digest().also { handedOut += it }
    }
    private fun v2Of(m: ByteArray, p: ByteArray? = null): String {
        val d = MessageDigest.getInstance("SHA-512")
        d.update(m); d.update(0); p?.let { d.update(it) }
        return SeedFingerprint.v2(d.digest())
    }

    private val pinManager = PinManager(RecordingPinStore())
    private val records = mutableSetOf<String>()
    private val registry = WalletRegistry(
        prefs = InMemoryPrefsFactory().prefsFor(WalletRegistry.PREFS),
        recordExists = { scope -> !scope.isLegacy && scope.walletId in records },
        recordsOnDisk = { records.map { it to null } },
    )

    /** What each record holds: stored v2 / v1 fingerprints and the identity of its sealed seed. */
    private class Rec(var v2: String?, var v1: String?, var sealed: SealedIdentityOf)
    private fun interface SealedIdentityOf { fun of(typed: String): SealedIdentity }
    private val recs = mutableMapOf<String, Rec>()
    private val managers = mutableMapOf<String, WalletManager>()
    private val factory = WalletManagerFactory { scope ->
        managers.getOrPut(scope.walletId) {
            mockk<WalletManager>().also { wm ->
                every { wm.hasSavedWallet() } answers { scope.walletId in recs }
                every { wm.recordIdentity() } answers { recs[scope.walletId]?.v2 }
                every { wm.layerIdentity() } returns null
                every { wm.wordsAre(any()) } returns false
                every { wm.pinLayerState() } returns PinLayerState.NOT_LAYERED
                every { wm.recordFingerprintV1() } answers { recs[scope.walletId]?.v1 }
                every { wm.sealedIdentityIs(any()) } answers { recs.getValue(scope.walletId).sealed.of(firstArg()) }
            }
        }
    }
    private val recovery = LostPinRecovery(pinManager, registry, factory, derive)

    @After fun forget() = LostPinMark.clear()

    private fun sealedAs(identity: String) = SealedIdentityOf { typed -> if (typed == identity) SealedIdentity.SAME else SealedIdentity.DIFFERENT }

    private fun wallet(testnet: Boolean, v2: String?, v1: String? = null, sealed: SealedIdentityOf): String {
        val e = registry.reserve(testnet, WalletOrigin.RESTORED, 1_000L)!!
        records += e.id
        assertTrue(registry.complete(e.id, makeActive = true))
        recs[e.id] = Rec(v2, v1, sealed)
        return e.id
    }

    private fun walletOf(m: ByteArray, p: ByteArray? = null, testnet: Boolean = false) =
        wallet(testnet, v2 = v2Of(m, p), sealed = sealedAs(v2Of(m, p)))

    // ── the shared comparison ──────────────────────────────────────────────────────────────────

    @Test fun `fingerprintVerdict - v2 alone decides, v1 only without a passphrase, none is NONE_STORED`() {
        assertEquals(FingerprintVerdict.SAME, fingerprintVerdict("a", "x", "a", "y"))
        assertEquals(FingerprintVerdict.DIFFERENT, fingerprintVerdict("a", "y", "b", "y"))
        assertEquals(FingerprintVerdict.SAME, fingerprintVerdict(null, "y", "b", "y"))
        assertEquals(FingerprintVerdict.DIFFERENT, fingerprintVerdict(null, "y", "b", null))
        assertEquals(FingerprintVerdict.DIFFERENT, fingerprintVerdict(null, "y", "b", "z"))
        assertEquals(FingerprintVerdict.NONE_STORED, fingerprintVerdict(null, null, "b", "z"))
    }

    // ── the match rule ─────────────────────────────────────────────────────────────────────────

    @Test fun `the wallet's own phrase matches, confirmed against its sealed seed`() {
        val id = walletOf(right)
        val c = recovery.check(right, null)
        assertTrue("$c", c is LostPinCheck.Matched && c.entry.id == id)
        verify(exactly = 1) { managers.getValue(id).sealedIdentityIs(v2Of(right)) }
    }

    @Test fun `another valid phrase is a mismatch and touches no Keystore key`() {
        val id = walletOf(right)
        assertEquals(LostPinCheck.Mismatch, recovery.check(other, null))
        verify(exactly = 0) { managers.getValue(id).sealedIdentityIs(any()) }
        assertNull("a mismatch set the mark", LostPinMark.current())
    }

    @Test fun `a passphrase wallet needs its passphrase`() {
        walletOf(right, pass)
        assertEquals(LostPinCheck.Mismatch, recovery.check(right, null))
        assertEquals(LostPinCheck.Mismatch, recovery.check(right, "wrong".toByteArray()))
        assertTrue(recovery.check(right, pass) is LostPinCheck.Matched)
    }

    @Test fun `an empty passphrase is no passphrase`() {
        walletOf(right)
        assertTrue(recovery.check(right, ByteArray(0)) is LostPinCheck.Matched)
    }

    @Test fun `a v1-only record matches on the mnemonic hash, never with a passphrase typed`() {
        wallet(false, v2 = null, v1 = SeedFingerprint.v1(right), sealed = sealedAs(v2Of(right)))
        assertTrue(recovery.check(right, null) is LostPinCheck.Matched)
        assertEquals(LostPinCheck.Mismatch, recovery.check(right, pass))
        assertEquals(LostPinCheck.Mismatch, recovery.check(other, null))
    }

    @Test fun `a record with no fingerprint is compared with its sealed seed`() {
        val id = wallet(false, v2 = null, sealed = sealedAs(v2Of(right)))
        assertEquals(LostPinCheck.Mismatch, recovery.check(other, null))
        assertTrue(recovery.check(right, null) is LostPinCheck.Matched)
        verify(exactly = 2) { managers.getValue(id).sealedIdentityIs(any()) }
    }

    @Test fun `an edited fingerprint over another sealed wallet is refused`() {
        // The plain prefs say "right", the sealed seed is another wallet.
        wallet(false, v2 = v2Of(right), sealed = sealedAs(v2Of(other)))
        assertEquals(LostPinCheck.Mismatch, recovery.check(right, null))
    }

    @Test fun `a stale v2 over a sound seed is a mismatch, with no decrypt`() {
        val id = wallet(false, v2 = v2Of(other), sealed = sealedAs(v2Of(right)))
        assertEquals(LostPinCheck.Mismatch, recovery.check(right, null))
        verify(exactly = 0) { managers.getValue(id).sealedIdentityIs(any()) }
    }

    @Test fun `a malformed phrase (derivation fails or yields nothing) is Unknown, never a match`() {
        walletOf(right)
        deriveThrows = true
        assertEquals(LostPinCheck.Unknown, recovery.check(right, null))
        deriveThrows = false
        val empty = LostPinRecovery(pinManager, registry, factory) { _, _ -> ByteArray(0) }
        assertEquals(LostPinCheck.Unknown, empty.check(right, null))
        val none = LostPinRecovery(pinManager, registry, factory) { _, _ -> null }
        assertEquals(LostPinCheck.Unknown, none.check(right, null))
    }

    @Test fun `an unreadable matched record is RecordUnreadable, never Matched`() {
        wallet(false, v2 = v2Of(right), sealed = { SealedIdentity.UNREADABLE })
        assertTrue(recovery.check(right, null) is LostPinCheck.RecordUnreadable)
    }

    @Test fun `an unreadable unfingerprinted record answers could-not-check, never Matched`() {
        wallet(false, v2 = null, sealed = { SealedIdentity.UNREADABLE })
        assertEquals(LostPinCheck.Unknown, recovery.check(right, null))
    }

    @Test fun `a Keystore that asks for the device lock propagates, so the caller prompts`() {
        wallet(false, v2 = v2Of(right), sealed = { throw KeystoreUserAuthRequiredException(RuntimeException("auth")) })
        assertTrue(runCatching { recovery.check(right, null) }.exceptionOrNull() is KeystoreUserAuthRequiredException)
    }

    @Test fun `every seed derived here is zeroed`() {
        walletOf(right)
        recovery.check(right, null)
        recovery.check(other, null)
        assertTrue(handedOut.isNotEmpty())
        handedOut.forEach { assertTrue("a derived seed was left in memory", it.all { b -> b == 0.toByte() }) }
    }

    // ── mainnet first (Q1) ─────────────────────────────────────────────────────────────────────

    @Test fun `a testnet wallet's phrase is refused while a mainnet wallet is stored`() {
        walletOf(right, testnet = false)
        walletOf(other, testnet = true)
        assertEquals(LostPinCheck.TestnetPhrase, recovery.check(other, null))
    }

    @Test fun `a testnet wallet's phrase is accepted when no mainnet wallet is stored`() {
        walletOf(other, testnet = true)
        assertTrue(recovery.check(other, null) is LostPinCheck.Matched)
    }

    // ── only in the lost-PIN state ─────────────────────────────────────────────────────────────

    @Test fun `with a PIN stored the check answers nothing (no Forgot PIN)`() {
        walletOf(right)
        pinManager.setPin("123456")
        assertEquals(LostPinCheck.NotNeeded, recovery.check(right, null))
        val m = runBlocking { prove(right) }
        assertEquals(LostPinOutcome.NotNeeded, m)
        assertNull(LostPinMark.current())
    }

    @Test fun `an unreadable PIN store is never the lost-PIN state`() {
        walletOf(right)
        val r = LostPinRecovery(PinManager(UnavailablePinStore), registry, factory, derive)
        assertFalse(r.inLostPinState())
        assertEquals(LostPinCheck.NotNeeded, r.check(right, null))
    }

    // ── prove: no mark unless the wallet opened ────────────────────────────────────────────────

    private suspend fun prove(
        m: ByteArray,
        opened: Boolean = true,
        activeHasWallet: Boolean = true,
        activeId: String = recs.keys.firstOrNull() ?: "none",
        prompt: Boolean = true,
        openThrows: Throwable? = null,
    ): LostPinOutcome = recovery.prove(
        mnemonic = m, passphrase = null, activeHasWallet = activeHasWallet, activeId = activeId, activeTestnet = false,
        openActive = { openThrows?.let { throw it }; opened }, deviceCredential = { prompt },
    )

    @Test fun `the right phrase and an opened wallet mark the record, and setFirstPin then lands`() {
        val id = walletOf(right)
        assertEquals(LostPinOutcome.Opened(pinOnly = false), runBlocking { prove(right) })
        assertEquals(WalletScope(id, false), LostPinMark.current()?.scope)
        assertTrue(recovery.markHonoured())
        assertFalse(recovery.phraseOwed())
    }

    @Test fun `a wrong phrase sets no mark and the phrase stays owed`() {
        walletOf(right)
        assertEquals(LostPinOutcome.Mismatch, runBlocking { prove(other) })
        assertNull(LostPinMark.current())
        assertTrue(recovery.phraseOwed())
    }

    @Test fun `a wallet that did not open sets no mark`() {
        walletOf(right)
        assertEquals(LostPinOutcome.Unreadable, runBlocking { prove(right, opened = false) })
        assertNull(LostPinMark.current())
    }

    @Test fun `a declined device prompt sets no mark`() {
        wallet(false, v2 = v2Of(right), sealed = { throw KeystoreUserAuthRequiredException(RuntimeException("auth")) })
        assertEquals(LostPinOutcome.Unchecked, runBlocking { prove(right, prompt = false) })
        assertNull(LostPinMark.current())
    }

    @Test fun `a key lost with the device lock is KeyLost and sets no mark`() {
        walletOf(right)
        assertEquals(LostPinOutcome.KeyLost, runBlocking { prove(right, openThrows = KeystoreKeyInvalidatedException(RuntimeException("gone"))) })
        assertNull(LostPinMark.current())
    }

    @Test fun `the matched record unreadable while another wallet is active advises no erase`() {
        val a = walletOf(other)
        wallet(false, v2 = v2Of(right), sealed = { SealedIdentity.UNREADABLE })
        assertEquals(LostPinOutcome.Unchecked, runBlocking { prove(right, activeId = a) })
        assertNull(LostPinMark.current())
    }

    /**
     * Review finding 1 (PR #342): "clear this app's storage" erases EVERY wallet on the phone, so it is
     * never advised beside another wallet, even on the active wallet's own phrase.
     */
    @Test fun `the active wallet's own record unreadable beside another wallet advises no erase`() {
        walletOf(other)
        val active = wallet(false, v2 = v2Of(right), sealed = { SealedIdentity.UNREADABLE })
        assertEquals(LostPinOutcome.Unchecked, runBlocking { prove(right, activeId = active) })
        assertNull(LostPinMark.current())
    }

    @Test fun `the active wallet's own phrase that does not open beside another wallet advises no erase`() {
        walletOf(other)
        val active = walletOf(right)
        assertEquals(LostPinOutcome.ActiveUnreadable, runBlocking { prove(right, opened = false, activeId = active) })
        assertNull(LostPinMark.current())
    }

    @Test fun `the only wallet's record unreadable advises the erase`() {
        val only = wallet(false, v2 = v2Of(right), sealed = { SealedIdentity.UNREADABLE })
        assertEquals(LostPinOutcome.Unreadable, runBlocking { prove(right, activeId = only) })
    }

    /** Review finding 2: the routing question fails closed; a read that throws keeps the phrase screen. */
    @Test fun `phraseOwed answers owed when its reads throw`() {
        val broken = WalletRegistry(
            prefs = InMemoryPrefsFactory().prefsFor(WalletRegistry.PREFS),
            recordExists = { throw IllegalStateException("registry") },
            recordsOnDisk = { throw IllegalStateException("registry") },
        )
        val r = LostPinRecovery(pinManager, broken, factory, derive)
        assertTrue(r.phraseOwed())
        // The check itself still refuses: nothing is answered from a registry it cannot read.
        assertFalse(r.inLostPinState())
    }

    @Test fun `phraseOwed is not owed with a PIN stored or an unreadable store`() {
        walletOf(right)
        assertFalse(LostPinRecovery(PinManager(UnavailablePinStore), registry, factory, derive).phraseOwed())
        pinManager.setPin("123456")
        assertFalse(recovery.phraseOwed())
    }

    /**
     * Review finding 5: a mark set while a PIN is stored (a first-run restore beside a kept PIN) must
     * not outlive that PIN: if the PIN store is lost later in the same process, the phrase is owed.
     */
    @Test fun `a stored PIN, once seen, drops the mark`() {
        val id = walletOf(right)
        pinManager.setPin("123456")
        LostPinMark.set(WalletScope(id, false), v2Of(right))
        assertTrue(pinManager.hasPin())
        assertNull("the mark survived a stored PIN", LostPinMark.current())
        pinManager.clearPin()
        assertTrue(recovery.phraseOwed())
        val onboardingPin = OnboardingPin(pinManager, registry, factory)
        assertTrue(runCatching { onboardingPin.setFirstPin("654321") }.exceptionOrNull() is PhraseOwedException)
        assertFalse(pinManager.hasPin())
    }

    @Test fun `another wallet's phrase while the active one does not open switches, never advises erase`() {
        val active = walletOf(other)
        val matched = walletOf(right)
        assertEquals(LostPinOutcome.SwitchTo(matched), runBlocking { prove(right, opened = false, activeId = active) })
        assertNull(LostPinMark.current())
    }

    @Test fun `the selected network holding no wallet stores the PIN only`() {
        walletOf(right)
        assertEquals(LostPinOutcome.Opened(pinOnly = true), runBlocking { prove(right, activeHasWallet = false, activeId = "legacy") })
        assertTrue(recovery.markHonoured())
    }

    @Test fun `a mark is not honoured once the record's identity changes`() {
        val id = walletOf(right)
        runBlocking { prove(right) }
        recs.getValue(id).v2 = v2Of(other)
        assertFalse(recovery.markHonoured())
        assertTrue(recovery.phraseOwed())
    }

    // ── PIN-LAYER: a record the lost PIN's key sealed (owner decision 2026-12-29) ─────────────

    private val layered = SealedIdentityOf { SealedIdentity.LAYERED }

    private suspend fun proveLayered(
        m: ByteArray,
        rebuilt: Boolean = true,
        openThrows: Throwable? = null,
        calls: MutableList<String> = mutableListOf(),
    ): LostPinOutcome {
        val id = recs.keys.first()
        factory.forScope(WalletScope(id, false))
        every { managers.getValue(id).rebuildLayeredRecordFromPhrase(any(), any()) } answers { calls += "rebuild:${String(firstArg<ByteArray>())}"; rebuilt }
        return recovery.prove(
            mnemonic = m, passphrase = null, activeHasWallet = true, activeId = id, activeTestnet = false,
            openActive = { calls += "open"; openThrows?.let { throw it }; true },
            deviceCredential = { true },
        )
    }

    @Test fun `a layered record matches on its fingerprint and asks for the rebuild`() {
        val id = wallet(false, v2 = v2Of(right), sealed = layered)
        val c = recovery.check(right, null)
        assertTrue("$c", c is LostPinCheck.Matched && c.entry.id == id && c.rebuild)
        assertEquals(LostPinCheck.Mismatch, recovery.check(other, null))
    }

    @Test fun `a layered record with no fingerprint cannot be matched`() {
        wallet(false, v2 = null, sealed = layered)
        assertTrue(recovery.check(right, null) !is LostPinCheck.Matched)
    }

    @Test fun `the layered wallet is rebuilt from the typed phrase, then opened and marked`() {
        val id = wallet(false, v2 = v2Of(right), sealed = layered)
        val calls = mutableListOf<String>()
        assertEquals(LostPinOutcome.Opened(pinOnly = false), runBlocking { proveLayered(right, calls = calls) })
        assertEquals(listOf("rebuild:${String(right)}", "open"), calls)
        assertEquals(WalletScope(id, false), LostPinMark.current()?.scope)
    }

    @Test fun `a refused rebuild opens nothing and sets no mark`() {
        wallet(false, v2 = v2Of(right), sealed = layered)
        val calls = mutableListOf<String>()
        assertEquals(LostPinOutcome.Unreadable, runBlocking { proveLayered(right, rebuilt = false, calls = calls) })
        assertEquals(listOf("rebuild:${String(right)}"), calls)
        assertNull(LostPinMark.current())
    }

    @Test fun `a wallet still closed by the layer after the rebuild sets no mark`() {
        wallet(false, v2 = v2Of(right), sealed = layered)
        assertEquals(LostPinOutcome.Unreadable, runBlocking { proveLayered(right, openThrows = PinLayerLockedException()) })
        assertNull(LostPinMark.current())
    }

    @Test fun `a wrong phrase never reaches the rebuild`() {
        wallet(false, v2 = v2Of(right), sealed = layered)
        val calls = mutableListOf<String>()
        assertEquals(LostPinOutcome.Mismatch, runBlocking { proveLayered(other, calls = calls) })
        assertTrue(calls.isEmpty())
    }

    private fun rebuilds(id: String) = managers.getValue(id).let { wm -> every { wm.rebuildLayeredRecordFromPhrase(any(), any()) } returns true }

    @Test fun `with no wallet on the selected network the matched layered wallet is still rebuilt`() {
        val id = wallet(false, v2 = v2Of(right), sealed = layered)
        factory.forScope(WalletScope(id, false)); rebuilds(id)
        assertEquals(LostPinOutcome.Opened(pinOnly = true), runBlocking { prove(right, activeHasWallet = false, activeId = "legacy") })
        verify(exactly = 1) { managers.getValue(id).rebuildLayeredRecordFromPhrase(right, null) }
    }

    @Test fun `another wallet's layered match is rebuilt while a plain wallet is the active one`() {
        val active = walletOf(other)
        val id = wallet(false, v2 = v2Of(right), sealed = layered)
        factory.forScope(WalletScope(id, false)); rebuilds(id)
        assertEquals(LostPinOutcome.Opened(pinOnly = false), runBlocking { prove(right, activeId = active) })
        verify(exactly = 1) { managers.getValue(id).rebuildLayeredRecordFromPhrase(right, null) }
    }

    // ── no bypass ──────────────────────────────────────────────────────────────────────────────

    /**
     * The mark is the only way past [PhraseOwedException]. It is set in exactly one place,
     * [LostPinRecovery.accept], after a confirmed match and an opened wallet. A first-run restore set
     * it too until RESTORE-PIN-FIRST stored the restore's PIN before its record. The app module cannot
     * set it (it is `internal` to core).
     */
    @Test fun `the mark is set only by accept`() {
        val main = java.io.File("src/main/java")
        val setters = main.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> f.readLines().mapIndexedNotNull { i, l -> if ("LostPinMark.set(" in l) "${f.name}:${i + 1}" else null } }
            .toList()
        assertEquals("LostPinMark.set callers: $setters", 1, setters.size)
        assertTrue(setters.toString(), setters.single().startsWith("LostPinRecovery.kt:"))
        val accept = java.io.File(main, "app/aroundtheblock/wallet/core/security/LostPinRecovery.kt").readText()
            .substringAfter("fun accept(").substringBefore("\n    }")
        assertTrue("accept sets the mark without checking the lost-PIN state", accept.indexOf("inLostPinState()") in 0 until accept.indexOf("LostPinMark.set("))
    }

    /** Matched cannot be built outside core (an internal constructor), so the app cannot forge a match to accept. */
    @Test fun `a Matched result is built only inside core`() {
        val src = java.io.File("src/main/java/app/aroundtheblock/wallet/core/security/LostPinRecovery.kt").readText()
        assertTrue(Regex("""class Matched internal constructor""").containsMatchIn(src))
    }
}
