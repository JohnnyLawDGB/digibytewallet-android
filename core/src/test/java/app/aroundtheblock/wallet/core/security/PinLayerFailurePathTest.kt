package app.aroundtheblock.wallet.core.security

import app.aroundtheblock.wallet.core.RecordingPinStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * PIN-LAYER, the ways its key step fails (docs/specs/pin-layer-seed-encryption.md, "When a step fails").
 * Invariants: a right PIN never reads as a success with no key held; a key is held only once it was
 * read back from the store and opened with the PIN; a wrapped key is never replaced silently.
 */
class PinLayerFailurePathTest {

    private object StillClock : PinClock {
        override fun sinceBootMs(): Long = 7L * 86_400_000L
        override fun bootCount(): Int = 41
        override fun wallMs(): Long = 1_000_000_000_000L
    }

    private fun standIn(pin: ByteArray, salt: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run { update(salt); update(pin); digest() }

    /** The hash, counted; [onRun] may throw or spoil the output of the run it is given (1-based). */
    private inner class Kdf(private val onRun: (Int, ByteArray) -> Unit = { _, _ -> }) : Argon2idHash {
        var runs = 0
        override fun hash(pin: ByteArray, salt: ByteArray): ByteArray = standIn(pin, salt).also { onRun(++runs, it) }
    }

    private val pin = "482913"
    private val newPin = "715226"

    private fun installed(): RecordingPinStore = RecordingPinStore().also { PinManager(it, Kdf(), StillClock, DataKeyHolder()).setPin(pin) }
    private fun installedBeforeTheLayer(): RecordingPinStore = installed().also { it.remove("pin_layer_dk") }

    @Test fun `no memory for the data key's run is not a success, and the same PIN then opens it`() {
        val store = installed()
        val holder = DataKeyHolder()
        val kdf = Kdf { run, _ -> if (run == 2) throw OutOfMemoryError("64 MiB") }
        val mgr = PinManager(store, kdf, StillClock, holder)
        assertNotEquals("a right PIN with no key read as a success", PinVerifyResult.Success, mgr.verifyPin(pin))
        assertFalse(holder.held())
        assertEquals(PinVerifyResult.Success, mgr.verifyPin(pin))
        assertTrue(holder.held())
    }

    @Test fun `no memory while the first key is made is not a success and leaves no key behind`() {
        for (failing in listOf(2, 3)) {
            val store = installedBeforeTheLayer()
            val holder = DataKeyHolder()
            val mgr = PinManager(store, Kdf { run, _ -> if (run == failing) throw OutOfMemoryError("64 MiB") }, StillClock, holder)
            assertNotEquals("run $failing", PinVerifyResult.Success, mgr.verifyPin(pin))
            assertFalse("run $failing: a key was held", holder.held())
            assertNull("run $failing: an unproven key was stored", store.getString("pin_layer_dk"))
            assertEquals(PinVerifyResult.Success, mgr.verifyPin(pin))
            assertTrue(holder.held())
        }
    }

    @Test fun `a first key that does not open with the PIN is never held`() {
        val store = installedBeforeTheLayer()
        val holder = DataKeyHolder()
        // The run that wraps the new key answers something else: what it wraps, this PIN never opens.
        val mgr = PinManager(store, Kdf { run, out -> if (run == 2) out[0] = (out[0] + 1).toByte() }, StillClock, holder)
        assertNotEquals(PinVerifyResult.Success, mgr.verifyPin(pin))
        assertFalse("seeds would be sealed under a key nothing opens", holder.held())
        assertNull(store.getString("pin_layer_dk"))
    }

    @Test fun `a PIN change whose new wrapped key does not open changes nothing`() {
        val store = installed()
        val holder = DataKeyHolder()
        // 1 verify, 2 open; the change: 3 the new PIN's hash, 4 its wrap.
        val mgr = PinManager(store, Kdf { run, out -> if (run == 4) out[0] = (out[0] + 1).toByte() }, StillClock, holder)
        assertEquals(PinVerifyResult.Success, mgr.verifyPin(pin))
        val key = holder.copy()!!
        val blob = store.getString("pin_layer_dk")
        val refused = runCatching { mgr.changePin(newPin) }.isFailure
        assertTrue("a change to a key that does not open was accepted", refused)
        assertEquals("the old wrapped key went before the new one was proven", blob, store.getString("pin_layer_dk"))

        val later = DataKeyHolder()
        val next = PinManager(store, Kdf(), StillClock, later)
        assertEquals("the old PIN no longer opens", PinVerifyResult.Success, next.verifyPin(pin))
        assertArrayEquals(key, later.copy())
    }

    @Test fun `each failure is told apart, right PIN or not`() {
        val store = installed()
        assertEquals(PinVerifyResult.KeyNotReady, PinManager(store, Kdf { run, _ -> if (run == 2) throw OutOfMemoryError() }, StillClock).verifyPin(pin))
        assertEquals(0, store.getInt("pin_fail_count", -1))
        // The stored key does not open with the verified PIN, twice: only then is it lost.
        val layered = PinManager(store, Kdf { run, out -> if (run >= 2) out[0]++ }, StillClock, DataKeyHolder(), recordKeyIds = { setOf("another") })
        assertEquals(PinVerifyResult.KeyLost, layered.verifyPin(pin))
        assertTrue(layered.layerKeyLost)
        val once = PinManager(store, Kdf { run, out -> if (run == 2) out[0]++ }, StillClock, DataKeyHolder(), recordKeyIds = { setOf("another") })
        assertEquals("one bad run was taken for a lost key", PinVerifyResult.Success, once.verifyPin(pin))
        store.putString("pin_layer_dk", "not hex")
        assertEquals(PinVerifyResult.KeyLost, PinManager(store, Kdf(), StillClock, DataKeyHolder(), recordKeyIds = { setOf("another") }).verifyPin(pin))
    }

    @Test fun `with no layered record a key that is gone or does not open is simply made`() {
        for (left in listOf(null, "not hex")) {
            val store = installed()
            if (left == null) store.remove("pin_layer_dk") else store.putString("pin_layer_dk", left)
            val holder = DataKeyHolder()
            assertEquals(PinVerifyResult.Success, PinManager(store, Kdf(), StillClock, holder, recordKeyIds = { emptySet() }).verifyPin(pin))
            assertTrue(holder.held())
        }
    }

    @Test fun `asking the records fails - try again, no key is made`() {
        val store = installedBeforeTheLayer()
        val mgr = PinManager(store, Kdf(), StillClock, DataKeyHolder(), recordKeyIds = { throw IllegalStateException("prefs") })
        assertEquals(PinVerifyResult.KeyNotReady, mgr.verifyPin(pin))
        assertNull(store.getString("pin_layer_dk"))
    }

    /** A store whose commit holding [key] does not land. */
    private class Refusing(val inner: RecordingPinStore, var key: String?) : PinStore by inner {
        override fun commit(edit: PinStoreEdit) {
            if (key != null && key in edit.strings) throw PinStoreWriteException("refused")
            inner.commit(edit)
        }
    }

    @Test fun `a key is held only after its write landed, at an unlock and at a PIN change`() {
        val inner = installedBeforeTheLayer()
        val holder = DataKeyHolder()
        assertEquals(PinVerifyResult.KeyNotReady, PinManager(Refusing(inner, "pin_layer_dk"), Kdf(), StillClock, holder).verifyPin(pin))
        assertFalse("a key that is nowhere on disk was held", holder.held())

        val store = Refusing(RecordingPinStore(), "pin_hash")
        val first = DataKeyHolder()
        assertTrue(runCatching { PinManager(store, Kdf(), StillClock, first).setFirstPin(pin) }.isFailure)
        assertFalse("a key was held for a PIN that did not land", first.held())
    }

    @Test fun `a key is proven from what the store reads back`() {
        val inner = installedBeforeTheLayer()
        val holder = DataKeyHolder()
        val lossy = object : PinStore by inner {
            override fun commit(edit: PinStoreEdit) = inner.commit(edit)
            override fun readBack(key: String): String? = null
        }
        assertNotEquals(PinVerifyResult.Success, PinManager(lossy, Kdf(), StillClock, holder).verifyPin(pin))
        assertFalse(holder.held())
        assertNull(inner.getString("pin_layer_dk"))
        assertNull("the unproven key was left behind", inner.getString("pin_layer_dk_next"))
    }

    @Test fun `two checks never run the KDF at once`() {
        val running = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        val store = installed()
        val mgr = PinManager(store, { p, s ->
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf); Thread.sleep(20); running.decrementAndGet(); standIn(p, s)
        }, StillClock, DataKeyHolder())
        val threads = listOf<() -> Unit>({ mgr.verifyPin(pin) }, { mgr.verifyPin(pin) }, { runCatching { mgr.changePin(newPin) } }).map { Thread(it).apply { start() } }
        threads.forEach { it.join() }
        assertEquals(1, most.get())
    }

    // ── The one-time notice ───────────────────────────────────────────────────────────────────────

    @Test fun `the notice is owed once, after the unlock that made the key, until it is answered`() {
        val store = installedBeforeTheLayer()
        val failing = PinManager(store, Kdf { run, _ -> if (run == 2) throw OutOfMemoryError() }, StillClock, DataKeyHolder())
        failing.verifyPin(pin)
        assertFalse("told before there was a key", failing.layerNoticeOwed())
        val first = PinManager(store, Kdf(), StillClock, DataKeyHolder())
        first.verifyPin(pin)
        assertTrue(first.layerNoticeOwed())
        val killed = PinManager(store, Kdf(), StillClock, DataKeyHolder())
        assertTrue("a stop before the answer lost the notice", killed.layerNoticeOwed())
        killed.layerNoticeAnswered()
        killed.verifyPin(pin)
        assertFalse(PinManager(store, Kdf(), StillClock, DataKeyHolder()).layerNoticeOwed())
        store.remove("pin_layer_dk") // another key made later
        PinManager(store, Kdf(), StillClock, DataKeyHolder()).also { it.verifyPin(pin); assertFalse("told twice", it.layerNoticeOwed()) }
    }

    @Test fun `a PIN setup never owes the notice, its screen says it`() {
        val mgr = PinManager(RecordingPinStore(), Kdf(), StillClock, DataKeyHolder())
        mgr.setFirstPin(pin)
        assertFalse(mgr.layerNoticeOwed())
    }

    // ── The fingerprint choice (#217) ─────────────────────────────────────────────────────────────

    @Test fun `the fingerprint is off after a setup until it is turned on, and stays as it was for an existing user`() {
        val existing = installed().also { it.remove("pin_fingerprint") } // a 4.1.6 PIN store
        val old = PinManager(existing, Kdf(), StillClock, DataKeyHolder())
        assertTrue(old.fingerprintOn())
        old.setFingerprint(false)
        assertFalse(old.fingerprintOn()); assertFalse(old.fingerprintAllowed())
        old.verifyPin(pin); old.changePin(newPin)
        assertFalse("a PIN change turned it on again", old.fingerprintOn())

        val store = RecordingPinStore()
        val fresh = PinManager(store, Kdf(), StillClock, DataKeyHolder())
        fresh.setFirstPin(pin)
        assertFalse("on without a successful prompt", fresh.fingerprintOn())
        fresh.setFingerprint(true)
        assertTrue(fresh.fingerprintAllowed())
        val restarted = PinManager(store, Kdf(), StillClock, DataKeyHolder())
        assertTrue(restarted.fingerprintOn())
        assertFalse("a fingerprint before any PIN in this process", restarted.fingerprintAllowed())
        restarted.verifyPin(pin)
        assertTrue(restarted.fingerprintAllowed())
        fresh.clearPin()
        assertFalse(store.contains("pin_fingerprint"))
        assertFalse(PinManager(UnavailablePinStore, Kdf(), StillClock, DataKeyHolder()).fingerprintAllowed())
    }

    @Test fun `a phone where the KDF never ran does not answer success over layered records`() {
        val store = RecordingPinStore()
        val none = Argon2idHash { _, _ -> throw UnsatisfiedLinkError("no argon2") }
        PinManager(store, none, StillClock, DataKeyHolder()).setPin(pin)
        store.putBoolean("pin_layer_new_key_allowed", true) // a phrase was proven after the key was lost
        val mgr = PinManager(store, none, StillClock, DataKeyHolder(), recordKeyIds = { setOf("another") })
        assertEquals(PinVerifyResult.KeyLost, mgr.verifyPin(pin))
        assertTrue("the other wallets' phrases are refused until the KDF runs", mgr.layerKeyLost)
        assertEquals("with no layered record it opens as before", PinVerifyResult.Success, PinManager(store, none, StillClock, DataKeyHolder(), recordKeyIds = { emptySet() }).verifyPin(pin))
    }

    @Test fun `on a phone where no key can be made the first right PIN still ends the fingerprint's way in`() {
        val store = RecordingPinStore()
        val none = Argon2idHash { _, _ -> throw UnsatisfiedLinkError("no argon2") }
        fun mgr() = PinManager(store, none, StillClock, DataKeyHolder())
        mgr().setPin(pin)
        store.remove("pin_fingerprint") // as 4.1.6 left it
        assertTrue(mgr().awaitingFirstPin())
        assertTrue(mgr().verifyPin("000000") is PinVerifyResult.Wrong)
        assertTrue(mgr().awaitingFirstPin())
        assertEquals(PinVerifyResult.Success, mgr().verifyPin(pin))
        assertFalse(mgr().awaitingFirstPin())
        assertFalse(PinManager(UnavailablePinStore, none, StillClock, DataKeyHolder()).awaitingFirstPin())
    }

    /** Replaces the key [times] over while nobody can tell what is needed; [named] is what readable records name. */
    private fun keptAfter(times: Int, named: (List<String>) -> Set<String>): Pair<List<String>, List<String>> {
        val store = RecordingPinStore()
        val made = mutableListOf<String>()
        val mgr = PinManager(store, Kdf(), StillClock, DataKeyHolder(), recordKeyIds = { named(made) }, recordKeyIdsForDrop = { null })
        mgr.setPin(pin); made += store.getString("pin_layer_dk_id")!!
        repeat(times) { mgr.replaceForgottenPin("%06d".format(it)); made += store.getString("pin_layer_dk_id")!! }
        return made to store.getString("pin_layer_dk_kept").orEmpty().split(';').map { it.substringBefore(':') }
    }

    @Test fun `at the bound the keys no readable record names go first, oldest first`() {
        val max = PinManager.KEPT_KEYS_MAX
        val (made, kept) = keptAfter(max + 4) { setOfNotNull(it.getOrNull(0), it.getOrNull(2)) }
        assertEquals(max, kept.size)
        // made: the last one is in use; of the others the 1st and 3rd are named, and four had to go.
        assertEquals(made.dropLast(1).filterIndexed { i, _ -> i !in listOf(1, 3, 4, 5) }, kept)

        val (all, bounded) = keptAfter(max + 2) { it.toSet() }
        assertEquals("with every key named the oldest go", all.dropLast(1).takeLast(max), bounded)
    }
}
