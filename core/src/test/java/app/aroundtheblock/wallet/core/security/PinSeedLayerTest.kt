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

    @Test fun `a fingerprint opens a wallet from disk only before the first PIN, never a layered one, never when not allowed`() {
        val yes = mutableListOf<String>()
        for (open in listOf(true, false)) for (allowed in listOf(true, false)) for (waiting in listOf(true, false)) for (plain in listOf(true, false)) {
            if (fingerprintMayUnlock(open, allowed, waiting, plain)) yes += "open=$open waiting=$waiting plain=$plain allowed=$allowed"
        }
        val lifted = listOf(true, false).flatMap { w -> listOf(true, false).map { p -> "open=true waiting=$w plain=$p allowed=true" } }
        assertEquals((lifted + "open=false waiting=true plain=true allowed=true").toSet(), yes.toSet())
    }

    @Test fun `no memory for the KDF is named where it happens, on both sides`() {
        val none = Argon2idHash { _, _ -> throw OutOfMemoryError("64 MiB") }
        val blob = PinSeedLayer.wrapDataKey(PinSeedLayer.newDataKey(), pin("123456"), StandInKdf)
        assertEquals(PinSeedLayer.Unwrap.KdfUnavailable, PinSeedLayer.unwrapDataKey(blob, pin("123456"), none))
        try {
            PinSeedLayer.wrapDataKey(PinSeedLayer.newDataKey(), pin("123456"), none)
            fail("wrapped with no KDF")
        } catch (e: KdfUnavailableException) {
            assertTrue(e.cause is OutOfMemoryError)
        }
    }

    @Test fun `the layer is reached only through the PIN store and the seed record`() {
        // Wired 2026-12-29, after the owner's three decisions: the PIN store wraps and opens the data
        // key (PinManager), the seed record seals and opens the inner envelope (WalletManager), and
        // the unlock screen asks fingerprintMayUnlock. Any other caller is a way around the layer.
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
