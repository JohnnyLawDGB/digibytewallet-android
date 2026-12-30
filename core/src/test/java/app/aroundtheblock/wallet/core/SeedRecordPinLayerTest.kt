package app.aroundtheblock.wallet.core

import android.util.Log
import app.aroundtheblock.wallet.core.security.PinLayerKey
import app.aroundtheblock.wallet.core.security.PinLayerLockedException
import app.aroundtheblock.wallet.core.security.PinSeedLayer
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * PIN-LAYER, the seed record's half (docs/specs/pin-layer-seed-encryption.md, "As built"):
 *
 *  - With the data key held, a new record seals the seed in the inner envelope, inside the Keystore's.
 *  - Without it, a layered record does not open ([PinLayerLockedException]) and nothing is changed.
 *  - A plain record read while the key is held is layered, verified before it is replaced, and keeps
 *    its identity, creation time and passphrase.
 *  - The forgotten-PIN rebuild writes a layered record again only from that wallet's own phrase.
 *
 * Pure JVM, as [SeedRecordWriteTest]: the Keystore is [FakeVault], and [PinLayerKey] is held and dropped
 * by each test and dropped after it.
 */
class SeedRecordPinLayerTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun silenceLog() {
        PinLayerKey.drop()
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun restore() {
        PinLayerKey.drop()
        unmockkStatic(Log::class)
    }

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val otherPhrase = "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong"
    private val passphrase = Bip39Passphrase.prepare("correct horse")!!
    private val dataKey = ByteArray(PinSeedLayer.DK_BYTES) { (it + 1).toByte() }
    private val otherKey = ByteArray(PinSeedLayer.DK_BYTES) { (it + 101).toByte() }

    private inner class Harness(authBound: Boolean = true) {
        val vault = FakeVault()
        val prefs = InMemoryPrefsFactory()
        val seedStore = RecordingPrefs(prefs.prefsFor("dgb_wallet_seed"))
        val root: File = tmp.newFolder()
        val ksm = keyStoreManagerOver(vault, authBound)

        fun walletManager() = WalletManager(
            context = keyTestContext(prefs, root, seedStore),
            keyStoreManager = ksm,
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            createNative = { _, _ -> true },
            recoverNative = { _, _, _, _ -> true },
            seedNative = { m, p -> MessageDigest.getInstance("SHA-512").apply { update(m); p?.let { update(it) } }.digest() },
            rescanNative = { },
            birthHeightNative = { 21_500_000L },
            releaseDatabaseKey = { true },
        )

        val record get() = seedStore.inner.durable.toMap()
    }

    private fun WalletManager.words(): String = decryptStoredMnemonic()!!.let { String(it, Charsets.UTF_8).also { _ -> it.fill(0) } }

    @Test fun `with the key held a new record is layered and opens with it`() {
        for (authBound in listOf(true, false)) {
            PinLayerKey.hold(dataKey)
            val h = Harness(authBound)
            val wm = h.walletManager()
            assertTrue(wm.createWallet(phrase, passphrase))
            assertTrue("the new record is not layered (authBound=$authBound)", wm.recordIsPinLayered())
            assertEquals(phrase, wm.words())
            PinLayerKey.drop()
        }
    }

    @Test fun `without the key a layered record does not open and nothing changes`() {
        PinLayerKey.hold(dataKey)
        val h = Harness()
        val wm = h.walletManager()
        assertTrue(wm.createWallet(phrase, passphrase))
        PinLayerKey.drop()
        val before = h.record

        try {
            wm.decryptStoredMnemonic()
            fail("a layered record opened with no key held")
        } catch (e: PinLayerLockedException) {
            // expected
        }
        assertEquals(SealedIdentity.LAYERED, wm.sealedIdentityIs(wm.recordIdentity()!!))
        assertEquals("a refused read changed the record", before, h.record)
        // The passphrase is sealed by the Keystore alone: it still reads.
        assertArrayEquals(passphrase, wm.decryptStoredPassphrase())
    }

    @Test fun `a key that is not this record's does not open it`() {
        PinLayerKey.hold(dataKey)
        val h = Harness()
        val wm = h.walletManager()
        assertTrue(wm.createWallet(phrase, null))
        PinLayerKey.hold(otherKey)
        val before = h.record
        try {
            wm.decryptStoredMnemonic()
            fail("another data key opened the record")
        } catch (e: PinLayerLockedException) {
            // expected
        }
        assertEquals(before, h.record)
    }

    @Test fun `a plain record is layered at its first read with the key, and keeps what it holds`() {
        for (authBound in listOf(true, false)) {
            val h = Harness(authBound)
            val wm = h.walletManager()
            assertTrue(wm.createWallet(phrase, passphrase))
            assertFalse(wm.recordIsPinLayered())
            val identity = wm.recordIdentity()
            val created = wm.storedCreationTimeSecs()
            val origin = h.record["wallet_origin"]

            PinLayerKey.hold(dataKey)
            assertEquals(phrase, wm.words())
            assertTrue("the plain record was not layered (authBound=$authBound)", wm.recordIsPinLayered())
            assertEquals(identity, wm.recordIdentity())
            assertEquals(created, wm.storedCreationTimeSecs())
            assertEquals(origin, h.record["wallet_origin"])
            assertArrayEquals(passphrase, wm.decryptStoredPassphrase())
            assertEquals(phrase, wm.words())

            PinLayerKey.drop()
            try {
                wm.decryptStoredMnemonic()
                fail("the layered record opened after the key was dropped")
            } catch (e: PinLayerLockedException) {
                // expected
            }
        }
    }

    @Test fun `a layering whose seal does not verify keeps the plain record`() {
        val h = Harness()
        val wm = h.walletManager()
        assertTrue(wm.createWallet(phrase, null))
        val before = h.record
        // Every decrypt of a fresh seal returns something else: the layered copy never verifies.
        var reads = 0
        h.vault.tamper = { _, plain -> if (++reads > 2) plain.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() } else plain }

        PinLayerKey.hold(dataKey)
        wm.decryptStoredMnemonic()?.fill(0)
        h.vault.tamper = { _, plain -> plain }
        PinLayerKey.drop()
        assertEquals("a layering that did not verify replaced the record", before, h.record)
        assertEquals(phrase, wm.words())
    }

    @Test fun `the forgotten-PIN rebuild takes only this wallet's phrase`() {
        PinLayerKey.hold(dataKey)
        val h = Harness()
        val wm = h.walletManager()
        assertTrue(wm.createWallet(phrase, passphrase))
        val identity = wm.recordIdentity()
        val created = wm.storedCreationTimeSecs()
        PinLayerKey.drop()
        val before = h.record

        assertFalse(wm.rebuildLayeredRecordFromPhrase(otherPhrase.toByteArray(), passphrase))
        assertFalse(wm.rebuildLayeredRecordFromPhrase(phrase.toByteArray(), null))
        assertEquals("a refused rebuild wrote to the record", before, h.record)

        assertTrue(wm.rebuildLayeredRecordFromPhrase(phrase.toByteArray(), passphrase))
        assertFalse(wm.recordIsPinLayered())
        assertEquals(phrase, wm.words())
        assertEquals(identity, wm.recordIdentity())
        assertEquals(created, wm.storedCreationTimeSecs())

        // The new PIN's key layers it again at the next read.
        PinLayerKey.hold(otherKey)
        assertEquals(phrase, wm.words())
        assertTrue(wm.recordIsPinLayered())
    }

    @Test fun `the rebuild refuses a record the held key opens, and a plain one`() {
        PinLayerKey.hold(dataKey)
        val h = Harness()
        val wm = h.walletManager()
        assertTrue(wm.createWallet(phrase, null))
        assertFalse("a rebuild replaced a record the held key opens", wm.rebuildLayeredRecordFromPhrase(phrase.toByteArray(), null))
        PinLayerKey.drop()

        val plain = Harness().walletManager()
        assertTrue(plain.createWallet(phrase, null))
        assertFalse("a rebuild replaced a plain record", plain.rebuildLayeredRecordFromPhrase(phrase.toByteArray(), null))
    }
}
