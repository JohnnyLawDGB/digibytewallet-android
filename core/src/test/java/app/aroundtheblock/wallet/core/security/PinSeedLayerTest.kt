package app.aroundtheblock.wallet.core.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.text.Normalizer

/**
 * PIN-LAYER (docs/specs/pin-layer-seed-encryption.md): the inner layer's format and the
 * migration table. The real KDF is Signal's native Argon2id, which does not load on the JVM, so a
 * stand-in with the same shape (PIN and salt in, 32 bytes out) is used, as PinRateLimitTest does.
 */
class PinSeedLayerTest {

    /** Same contract as [SignalArgon2id]: deterministic in (pin, salt), 32 bytes out. */
    private object StandInKdf : Argon2idHash {
        override fun hash(pin: ByteArray, salt: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(salt + pin)
    }

    private object BrokenKdf : Argon2idHash {
        override fun hash(pin: ByteArray, salt: ByteArray): ByteArray = throw UnsatisfiedLinkError("argon2 not loaded")
    }

    private val mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        .toByteArray(Charsets.UTF_8)
    private val walletA = "wallet-a".toByteArray(Charsets.US_ASCII)
    private val walletB = "wallet-b".toByteArray(Charsets.US_ASCII)
    private fun pin(s: String) = s.toByteArray(Charsets.US_ASCII)

    @Test fun `the right PIN opens the data key and the data key opens the seed`() {
        val dk = PinSeedLayer.newDataKey()
        val blob = PinSeedLayer.wrapDataKey(dk, pin("482913"), StandInKdf)
        assertEquals(PinSeedLayer.DK_BLOB_BYTES, blob.size)
        val inner = PinSeedLayer.sealInner(mnemonic, dk, walletA)
        assertTrue(PinSeedLayer.isInnerEnvelope(inner))

        val opened = PinSeedLayer.unwrapDataKey(blob, pin("482913"), StandInKdf)
        assertTrue(opened is PinSeedLayer.Unwrap.Opened)
        val dk2 = (opened as PinSeedLayer.Unwrap.Opened).dataKey
        assertArrayEquals(dk, dk2)
        assertArrayEquals(mnemonic, PinSeedLayer.openInner(inner, dk2, walletA))
    }

    @Test fun `a wrong PIN is WrongPin, never an opened key`() {
        val blob = PinSeedLayer.wrapDataKey(PinSeedLayer.newDataKey(), pin("482913"), StandInKdf)
        for (wrong in listOf("482914", "000000", "48291", "4829130", "")) {
            assertEquals("pin=$wrong", PinSeedLayer.Unwrap.WrongPin, PinSeedLayer.unwrapDataKey(blob, pin(wrong), StandInKdf))
        }
    }

    @Test fun `a KDF that cannot run is never read as a wrong PIN`() {
        val blob = PinSeedLayer.wrapDataKey(PinSeedLayer.newDataKey(), pin("123456"), StandInKdf)
        assertEquals(PinSeedLayer.Unwrap.KdfUnavailable, PinSeedLayer.unwrapDataKey(blob, pin("123456"), BrokenKdf))
        try {
            PinSeedLayer.wrapDataKey(PinSeedLayer.newDataKey(), pin("123456"), BrokenKdf)
            fail("a blob was made without the KDF")
        } catch (t: Throwable) {
            // expected: nothing to store
        }
    }

    @Test fun `a malformed or tampered blob is refused, and tampering is never an opened key`() {
        val blob = PinSeedLayer.wrapDataKey(PinSeedLayer.newDataKey(), pin("123456"), StandInKdf)
        assertEquals(PinSeedLayer.Unwrap.Malformed, PinSeedLayer.unwrapDataKey(blob.copyOf(blob.size - 1), pin("123456"), StandInKdf))
        assertEquals(PinSeedLayer.Unwrap.Malformed, PinSeedLayer.unwrapDataKey(byteArrayOf(9) + blob.copyOfRange(1, blob.size), pin("123456"), StandInKdf))
        for (i in 1 until blob.size) {
            val t = blob.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            val r = PinSeedLayer.unwrapDataKey(t, pin("123456"), StandInKdf)
            assertFalse("byte $i flipped still opened", r is PinSeedLayer.Unwrap.Opened)
        }
    }

    @Test fun `a PIN change re-wraps the same key, so the old PIN stops opening it, the seed record is untouched`() {
        val dk = PinSeedLayer.newDataKey()
        val blob = PinSeedLayer.wrapDataKey(dk, pin("111111"), StandInKdf)
        val inner = PinSeedLayer.sealInner(mnemonic, dk, walletA)

        val r = PinSeedLayer.rewrapDataKey(blob, pin("111111"), pin("222222"), StandInKdf)
        assertTrue(r is PinSeedLayer.Rewrap.Done)
        val newBlob = (r as PinSeedLayer.Rewrap.Done).blob
        assertFalse("the new blob reuses the old salt and IV", newBlob.contentEquals(blob))
        assertEquals(PinSeedLayer.Unwrap.WrongPin, PinSeedLayer.unwrapDataKey(newBlob, pin("111111"), StandInKdf))
        val opened = PinSeedLayer.unwrapDataKey(newBlob, pin("222222"), StandInKdf) as PinSeedLayer.Unwrap.Opened
        assertArrayEquals("the record sealed before the change does not open after it", mnemonic, PinSeedLayer.openInner(inner, opened.dataKey, walletA))
    }

    @Test fun `a PIN change with the wrong old PIN, or no KDF, changes nothing`() {
        val blob = PinSeedLayer.wrapDataKey(PinSeedLayer.newDataKey(), pin("111111"), StandInKdf)
        val wrong = PinSeedLayer.rewrapDataKey(blob, pin("999999"), pin("222222"), StandInKdf)
        assertEquals(PinSeedLayer.Rewrap.Refused(PinSeedLayer.Unwrap.WrongPin), wrong)
        val noKdf = PinSeedLayer.rewrapDataKey(blob, pin("111111"), pin("222222"), BrokenKdf)
        assertEquals(PinSeedLayer.Rewrap.Refused(PinSeedLayer.Unwrap.KdfUnavailable), noKdf)
    }

    @Test fun `an envelope copied into another wallet's record does not open there`() {
        val dk = PinSeedLayer.newDataKey()
        val inner = PinSeedLayer.sealInner(mnemonic, dk, walletA)
        try {
            PinSeedLayer.openInner(inner, dk, walletB)
            fail("wallet A's envelope opened as wallet B's")
        } catch (e: GeneralSecurityException) {
        }
    }

    @Test fun `the wrong data key, or a tampered envelope, does not open the seed`() {
        val dk = PinSeedLayer.newDataKey()
        val inner = PinSeedLayer.sealInner(mnemonic, dk, walletA)
        try {
            PinSeedLayer.openInner(inner, PinSeedLayer.newDataKey(), walletA)
            fail("another data key opened the seed")
        } catch (e: GeneralSecurityException) {
        }
        for (i in 2 until inner.size) {
            val t = inner.copyOf().also { it[i] = (it[i].toInt() xor 0x80).toByte() }
            try {
                PinSeedLayer.openInner(t, dk, walletA)
                fail("byte $i flipped still opened")
            } catch (e: GeneralSecurityException) {
            }
        }
        assertNotEquals("two seals of the same seed are the same bytes (IV reuse)",
            PinSeedLayer.sealInner(mnemonic, dk, walletA).toList(), inner.toList())
    }

    @Test fun `a plain mnemonic is never taken for an envelope, in any wordlist`() {
        // NFKD UTF-8 text has no NUL byte, so the 0x00 magic cannot start a plain record.
        val samples = listOf(
            "abandon ability able",
            "あいこくしん　あいさつ　あいだ",
            "的 一 是 在 不 了",
            "ábaco abdomen abeja",
            "abaisser abandon abdiquer",
            "가격 가끔 가난",
        )
        for (s in samples) {
            val bytes = Normalizer.normalize(s, Normalizer.Form.NFKD).toByteArray(Charsets.UTF_8)
            assertFalse("'$s' starts like an envelope", PinSeedLayer.isInnerEnvelope(bytes))
            assertFalse("'$s' holds a NUL", bytes.contains(0))
        }
        assertFalse(PinSeedLayer.isInnerEnvelope(ByteArray(0)))
        assertFalse(PinSeedLayer.isInnerEnvelope(byteArrayOf(0)))
    }

    @Test fun `the migration table, every row`() {
        fun step(layered: Boolean, dk: Boolean, pin: Boolean, long: Boolean = true) = pinLayerStepFor(layered, dk, pin, long)
        assertEquals(PinLayerStep.OPEN_WITH_PIN, step(layered = true, dk = true, pin = true))
        assertEquals(PinLayerStep.NEEDS_PIN, step(layered = true, dk = true, pin = false))
        assertEquals(PinLayerStep.RESTORE_FROM_PHRASE, step(layered = true, dk = false, pin = true))
        assertEquals(PinLayerStep.RESTORE_FROM_PHRASE, step(layered = true, dk = false, pin = false))
        assertEquals(PinLayerStep.WRAP_WITH_STORED_DK, step(layered = false, dk = true, pin = true))
        assertEquals(PinLayerStep.CREATE_DK_THEN_WRAP, step(layered = false, dk = false, pin = true))
        assertEquals(PinLayerStep.OPEN_AS_TODAY, step(layered = false, dk = true, pin = false))
        assertEquals(PinLayerStep.OPEN_AS_TODAY, step(layered = false, dk = false, pin = false))
        // A PIN under 6 digits on a plain record: open as today and ask for a longer PIN, never wrap.
        assertEquals(PinLayerStep.ASK_FOR_LONGER_PIN, step(layered = false, dk = true, pin = true, long = false))
        assertEquals(PinLayerStep.ASK_FOR_LONGER_PIN, step(layered = false, dk = false, pin = true, long = false))
        // On a layered record a short PIN is just a wrong PIN: the unwrap reports it.
        assertEquals(PinLayerStep.OPEN_WITH_PIN, step(layered = true, dk = true, pin = true, long = false))
    }

    @Test fun `no step locks a plain record out, so a record not yet layered always opens as today or gets wrapped`() {
        val opens = setOf(PinLayerStep.OPEN_AS_TODAY, PinLayerStep.WRAP_WITH_STORED_DK,
            PinLayerStep.CREATE_DK_THEN_WRAP, PinLayerStep.ASK_FOR_LONGER_PIN)
        for (dk in listOf(true, false)) for (pin in listOf(true, false)) for (long in listOf(true, false)) {
            val s = pinLayerStepFor(recordLayered = false, dkBlobStored = dk, pinInHand = pin, pinMeetsRule = long)
            assertTrue("dk=$dk pin=$pin long=$long -> $s", s in opens)
        }
    }

    @Test fun `the PIN rule is 6 or more ASCII digits`() {
        for (ok in listOf("123456", "000000", "1234567", "123456789012")) assertTrue(ok, PinSeedLayer.pinMeetsRule(pin(ok)))
        for (bad in listOf("", "1234", "12345", "12a456", "12345 ", "١٢٣٤٥٦")) {
            assertFalse("'$bad'", PinSeedLayer.pinMeetsRule(bad.toByteArray(Charsets.UTF_8)))
        }
    }

    @Test fun `a PIN under 6 digits never wraps a key, and is refused before the KDF runs`() {
        val noKdf = Argon2idHash { _, _ -> throw AssertionError("the KDF ran for a refused PIN") }
        for (short in listOf("1234", "12345")) {
            try {
                PinSeedLayer.wrapDataKey(PinSeedLayer.newDataKey(), pin(short), noKdf)
                fail("wrapped under '$short'")
            } catch (expected: IllegalArgumentException) { }
        }
    }

    @Test fun `a PIN change to under 6 digits is refused and the old PIN still opens the key`() {
        val dk = PinSeedLayer.newDataKey()
        val blob = PinSeedLayer.wrapDataKey(dk, pin("482913"), StandInKdf)
        val counting = CountingKdf(StandInKdf)
        assertEquals(PinSeedLayer.Rewrap.NewPinTooShort, PinSeedLayer.rewrapDataKey(blob, pin("482913"), pin("4829"), counting))
        assertEquals("no KDF run for a refused new PIN", 0, counting.calls)
        val opened = PinSeedLayer.unwrapDataKey(blob, pin("482913"), StandInKdf)
        assertTrue(opened is PinSeedLayer.Unwrap.Opened)
        assertArrayEquals(dk, (opened as PinSeedLayer.Unwrap.Opened).dataKey)
    }

    @Test fun `after a restart a layered wallet needs the PIN, and a fingerprint unlocks only a seed already open`() {
        // Owner, 2026-12-28: PIN once after a restart, then fingerprint.
        assertFalse("restart, layered: PIN", biometricMayUnlock(seedLoadedInProcess = false, recordLayered = true))
        assertTrue("warm, layered: fingerprint", biometricMayUnlock(seedLoadedInProcess = true, recordLayered = true))
        // While the layer is off (plain record), nothing changes from today.
        assertTrue(biometricMayUnlock(seedLoadedInProcess = false, recordLayered = false))
        assertTrue(biometricMayUnlock(seedLoadedInProcess = true, recordLayered = false))
    }

    private class CountingKdf(private val inner: Argon2idHash) : Argon2idHash {
        var calls = 0
        override fun hash(pin: ByteArray, salt: ByteArray): ByteArray { calls++; return inner.hash(pin, salt) }
    }

    @Test fun `the layer is reached only through the PIN store and the seed record`() {
        // Wired 2026-12-29, after the owner's three decisions: the PIN store wraps and opens the data
        // key (PinManager), the seed record seals and opens the inner envelope (WalletManager), and
        // the unlock screen asks biometricMayUnlock. Any other caller is a way around the layer.
        val root = java.io.File("src/main/java")
        assertTrue("source root moved: $root", root.isDirectory)
        val allowed = setOf("PinSeedLayer.kt", "PinManager.kt", "WalletManager.kt", "PinLayerKey.kt")
        val callers = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name !in allowed }
            .filter { f -> f.readText().let { it.contains("PinSeedLayer.") || it.contains("PinLayerKey.hold(") || it.contains("PinLayerKey.copy(") } }
            .map { it.name }
            .toList()
        assertEquals("PIN-LAYER reached from outside the PIN store and the seed record: $callers", emptyList<String>(), callers)
    }
}
