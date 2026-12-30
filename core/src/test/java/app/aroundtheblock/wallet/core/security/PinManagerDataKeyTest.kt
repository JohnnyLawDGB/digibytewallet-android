package app.aroundtheblock.wallet.core.security

import app.aroundtheblock.wallet.core.RecordingPinStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

/**
 * PIN-LAYER, the PIN store's half (docs/specs/pin-layer-seed-encryption.md, "As built"): the data key
 * is wrapped under the PIN in the PIN store, held in memory only after a PIN that opens it, kept across
 * a PIN change, and never replaced in a way that would leave a layered record unreadable.
 *
 * Each [PinManager] here gets a holder of its own, and a new manager with a new holder over the same
 * store is a fresh process (a restart, or Android ending the app in the background).
 */
class PinManagerDataKeyTest {

    /** Stand-in for Argon2id: deterministic, 32 bytes, salt-sensitive. */
    private object StandIn : Argon2idHash {
        override fun hash(pin: ByteArray, salt: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").run { update(salt); update(pin); digest() }
    }

    private object StillClock : PinClock {
        override fun sinceBootMs(): Long = 7L * 86_400_000L
        override fun bootCount(): Int = 41
        override fun wallMs(): Long = 1_000_000_000_000L
    }

    private val pin = "482913"
    private val newPin = "715226"

    private fun process(store: PinStore, holder: DataKeyHolder = DataKeyHolder()) =
        PinManager(store, StandIn, StillClock, holder) to holder

    @Test fun `setting a 6-digit PIN wraps a data key and holds it`() {
        val store = RecordingPinStore()
        val (mgr, holder) = process(store)
        mgr.setPin(pin)
        assertTrue("no data key held after the PIN was set", holder.held())
        val blob = store.getString("pin_layer_dk")
        assertNotNull("no wrapped data key in the PIN store", blob)
        assertEquals(PinSeedLayer.DK_BLOB_BYTES * 2, blob!!.length)
        assertTrue(mgr.hasDataKey())
        assertTrue(mgr.dataKeyKnownToExist())
    }

    @Test fun `after a restart only the right PIN opens the same data key`() {
        val store = RecordingPinStore()
        val (first, firstHolder) = process(store)
        first.setPin(pin)
        val key = firstHolder.copy()!!

        val (again, holder) = process(store)
        assertFalse("a fresh process held the data key before any PIN", holder.held())
        assertTrue(again.verifyPin("000000") is PinVerifyResult.Wrong)
        assertFalse("a wrong PIN opened the data key", holder.held())
        assertEquals(PinVerifyResult.Success, again.verifyPin(pin))
        assertArrayEquals("the PIN opened another key", key, holder.copy())
    }

    @Test fun `a PIN change keeps the data key and wraps it under the new PIN`() {
        val store = RecordingPinStore()
        val (first, firstHolder) = process(store)
        first.setPin(pin)
        val key = firstHolder.copy()!!
        val oldBlob = store.getString("pin_layer_dk")

        val (settings, holder) = process(store)
        assertEquals(PinVerifyResult.Success, settings.verifyPin(pin))
        settings.changePin(newPin)
        assertNotEquals("the wrapped key was not re-wrapped", oldBlob, store.getString("pin_layer_dk"))
        assertArrayEquals(key, holder.copy())

        val (later, laterHolder) = process(store)
        assertTrue(later.verifyPin(pin) is PinVerifyResult.Wrong)
        assertEquals(PinVerifyResult.Success, later.verifyPin(newPin))
        assertArrayEquals("the new PIN opened another key: every layered record would be lost", key, laterHolder.copy())
    }

    @Test fun `a PIN change with the key not open is refused and writes nothing`() {
        val store = RecordingPinStore()
        process(store).first.setPin(pin)
        val before = HashMap(store.map)

        val (cold, holder) = process(store)
        try {
            cold.changePin(newPin)
            fail("a PIN change replaced the data key it could not open")
        } catch (e: IllegalStateException) {
            // expected
        }
        assertEquals("the refused change wrote to the PIN store", before, HashMap(store.map))
        assertFalse(holder.held())
        assertEquals(PinVerifyResult.Success, cold.verifyPin(pin))
    }

    @Test fun `a short PIN wraps nothing, and is refused over a wrapped key`() {
        val store = RecordingPinStore()
        val (mgr, holder) = process(store)
        mgr.setPin("12345")
        assertNull("a 5-digit PIN wrapped a data key", store.getString("pin_layer_dk"))
        assertFalse(holder.held())

        val other = RecordingPinStore()
        val (layered, _) = process(other)
        layered.setPin(pin)
        val before = HashMap(other.map)
        try {
            layered.setPin("12345")
            fail("a short PIN replaced the PIN over a wrapped data key")
        } catch (e: IllegalStateException) {
            // expected
        }
        assertEquals(before, HashMap(other.map))
    }

    @Test fun `a PIN set before the layer makes the data key at its next unlock`() {
        val store = RecordingPinStore()
        process(store).first.setPin(pin)
        store.remove("pin_layer_dk") // the PIN store of a 4.1.6 install

        val (upgraded, holder) = process(store)
        assertFalse(upgraded.hasDataKey())
        assertEquals(PinVerifyResult.Success, upgraded.verifyPin(pin))
        assertTrue("the first unlock after the upgrade made no data key", holder.held())
        assertTrue(upgraded.hasDataKey())

        val (later, laterHolder) = process(store)
        assertEquals(PinVerifyResult.Success, later.verifyPin(pin))
        assertArrayEquals(holder.copy(), laterHolder.copy())
    }

    @Test fun `a KDF that cannot run sets the PIN without the layer`() {
        val store = RecordingPinStore()
        val holder = DataKeyHolder()
        val mgr = PinManager(store, { _, _ -> throw UnsatisfiedLinkError("no argon2") }, StillClock, holder)
        mgr.setPin(pin)
        assertNull(store.getString("pin_layer_dk"))
        assertFalse(holder.held())
        assertEquals(PinVerifyResult.Success, mgr.verifyPin(pin))
    }

    @Test fun `clearing the PIN store drops the held key`() {
        val store = RecordingPinStore()
        val (mgr, holder) = process(store)
        mgr.setPin(pin)
        mgr.clearPin()
        assertFalse(holder.held())
        assertFalse(mgr.hasDataKey())
    }

    @Test fun `the lost-PIN path, with no PIN stored, makes a new key over the old one`() {
        val store = RecordingPinStore()
        process(store).first.setPin(pin)
        val oldBlob = store.getString("pin_layer_dk")
        // What the lost-PIN state leaves: the PIN gone, the wrapped key still there.
        listOf("pin_hash", "pin_salt", "pin_method").forEach { store.remove(it) }

        val (after, holder) = process(store)
        after.setPin(newPin)
        assertTrue(holder.held())
        assertNotEquals(oldBlob, store.getString("pin_layer_dk"))
    }
}
