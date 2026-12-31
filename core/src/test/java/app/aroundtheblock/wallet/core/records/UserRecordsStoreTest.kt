package app.aroundtheblock.wallet.core.records

import android.util.Log
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Save
import app.aroundtheblock.wallet.core.security.KeystorePinStoreCipher
import app.aroundtheblock.wallet.core.sync.DurableFile
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** A Keystore key in software, sealed by the same code the Keystore key goes through. */
internal class SoftwareRecordsCipher(var key: SecretKey? = null) : UserRecordsCipher {
    var sealFailures = 0
    var busy = false
    var created = 0
    var onSeal: () -> Unit = {}
    var onKeyMade: () -> Unit = {}

    override fun seal(plain: ByteArray, aad: ByteArray, mayCreateKey: () -> Boolean): ByteArray {
        onSeal()
        val k = key ?: if (mayCreateKey()) newKey().also { key = it; created++; onKeyMade() } else throw GeneralSecurityException("no key")
        if (sealFailures > 0) { sealFailures--; throw GeneralSecurityException("stand-in: a passing Keystore fault") }
        return KeystorePinStoreCipher.sealWith(k, plain, aad)
    }

    override fun open(sealed: ByteArray, aad: ByteArray): ByteArray {
        if (busy) throw java.security.ProviderException("keystore busy")
        return KeystorePinStoreCipher.openWith(key ?: throw GeneralSecurityException("no key"), sealed, aad)
    }

    override fun deleteKey() { key = null }

    companion object { fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
}

/** `user_records<suffix>.bin`: the only copy of what the user wrote, so every way it could be lost or shown wrongly. */
class UserRecordsStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val rename = DurableFile.rename

    @Before fun setUp() {
        WipeGuard.resetForTest()
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
    }

    @After fun tearDown() {
        DurableFile.rename = rename
        WipeGuard.resetForTest()
        unmockkStatic(Log::class)
    }

    private val me = "ab".repeat(32)
    private val other = "cd".repeat(32)
    private val t1 = "1".repeat(64)
    private val t2 = "2".repeat(64)

    private inner class Disk(val cipher: SoftwareRecordsCipher = SoftwareRecordsCipher()) {
        val file = File(tmp.newFolder(), "user_records.bin")
        val part = File(file.path + ".tmp")
        var owner: String? = me
        /** A new instance each time: nothing may depend on what one of them remembers. */
        fun store() = UserRecordsStore(file, cipher, { owner }, WalletScope.legacy(false))
        fun notes(): Map<String, String>? = (store().read() as? Read.Known)?.records?.notes
        fun with(vararg notes: Pair<String, String>) = apply { notes.forEach { (t, n) -> assertEquals(Save.SAVED, store().setNote(t, n)) } }
    }

    @Test fun `no file is no records, and reading makes none`() {
        val d = Disk()
        assertEquals(Read.Known(UserRecords()), d.store().read())
        assertFalse(d.file.exists())
        assertEquals(0, d.cipher.created)
    }

    @Test fun `notes and contacts come back as they were saved`() {
        val d = Disk().with(t1 to "Rent, März 🏠\nsecond line")
        val contacts = listOf(Contact(Contact.Kind.DGB, "dgb1qabc", "Ana"), Contact(Contact.Kind.DIGIDOLLAR, "DDabc", "Ana"))
        assertEquals(Save.SAVED, d.store().change { it.copy(contacts = contacts) })
        assertEquals(Read.Known(UserRecords(mapOf(t1 to "Rent, März 🏠\nsecond line"), contacts)), d.store().read())
        d.with(t2 to "two", t1 to "changed")
        assertEquals(Read.Known(UserRecords(mapOf(t1 to "changed", t2 to "two"), contacts)), d.store().read())
        assertFalse("a write leaves no tmp", d.part.exists())
    }

    @Test fun `nothing written is readable on the device`() {
        val d = Disk().with(t1 to "Rent for Ana")
        val raw = String(d.file.readBytes(), Charsets.ISO_8859_1)
        assertFalse("Rent" in raw || t1 in raw)
    }

    @Test fun `an empty note removes it, and the last one removes the file`() {
        val d = Disk().with(t1 to "one", t2 to "two")
        d.with(t1 to " \n ")
        assertEquals(mapOf(t2 to "two"), d.notes())
        d.with(t2 to "")
        assertFalse(d.file.exists() || d.part.exists())
        assertEquals(emptyMap<String, String>(), d.notes())
        d.with(t1 to "again")
        assertEquals("the key is used again", 1, d.cipher.created)
    }

    @Test fun `a note is plain text of at most 200 characters`() {
        assertEquals("a b\nc", UserRecords.cleanNote("  a\tb\r\nc\u202E\u200B\u0007 "))
        assertEquals("", UserRecords.cleanNote("\u200B\u202E"))
        val emoji = "🏠".repeat(300)
        assertEquals("🏠".repeat(200), UserRecords.cleanNote(emoji))
    }

    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"
    private val conjunct = "\u0915\u094D\u200D\u0937"
    private val heart = "\u2764\uFE0F"

    /** The note is the user's own text: what joins or shapes its characters is saved with it. */
    @Test fun `joined emoji, conjuncts and shaped emoji come back exactly`() {
        for (text in listOf(family, conjunct, heart, "\u0915\u094D\u200C\u0937", "\u2764\uFE0E", "a $family b\n$conjunct $heart")) {
            val d = Disk().with(t1 to text)
            assertEquals(mapOf(t1 to text), d.notes())
        }
    }

    @Test fun `a note still loses what hides or turns text, and one of joiners alone is no note`() {
        for (c in listOf("\u200B", "\u200E", "\u200F", "\u061C", "\u202A", "\u202E", "\u2066", "\u2069", "\u2028", "\uFEFF", "\u00AD", "\u0007", "\uE000", "\u180B", "\uD800")) {
            assertEquals("U+%04X".format(c[0].code), "ab", UserRecords.cleanNote("a${c}b"))
        }
        assertEquals("", UserRecords.cleanNote("\u200D\u200C \uFE0F"))
    }

    @Test fun `the limit never cuts inside what the user sees as one character`() {
        val flag = "\uD83C\uDDE9\uD83C\uDDEA"
        for (one in listOf(family, conjunct, heart, "e\u0301", flag, "\uD83D\uDC4D\uD83C\uDFFD")) {
            val size = one.codePointCount(0, one.length)
            for (room in 0..size) {
                val before = "a".repeat(UserRecords.MAX_NOTE_LEN - room)
                val expected = if (room == size) before + one else before
                assertEquals("$size in $room", expected, UserRecords.cutToNote(before + one + "z"))
                assertEquals("$size in $room", expected, UserRecords.cleanNote(before + one + "z"))
            }
        }
        // One character longer than a whole note: cut, never turned into an empty note, which would delete it.
        assertEquals(200, UserRecords.cutToNote("e" + "\u0301".repeat(400)).length)
    }

    @Test fun `asset names still lose the joiners`() {
        assertEquals("ab", app.aroundtheblock.wallet.core.ipfs.AssetMetadataService.sanitize("a\u200D\u200C\uFE0Fb", 200, allowNewlines = true))
    }

    @Test fun `only a transaction id can carry a note`() {
        val d = Disk()
        for (bad in listOf("", "xyz", "A".repeat(64), t1 + "1")) assertEquals(Save.FAILED, d.store().setNote(bad, "x"))
        assertFalse(d.file.exists())
    }

    @Test fun `a full file refuses a new note, and still changes and removes one`() {
        val d = Disk()
        val full = (0 until UserRecords.MAX_NOTES).associate { "%064x".format(it) to "n" }
        assertEquals(Save.SAVED, d.store().change { it.copy(notes = full) })
        assertEquals(Save.FULL, d.store().setNote("f".repeat(64), "one more"))
        assertEquals(Save.SAVED, d.store().setNote("%064x".format(0), "changed"))
        assertEquals(Save.SAVED, d.store().setNote("%064x".format(1), ""))
        assertEquals(Save.SAVED, d.store().setNote("f".repeat(64), "one more"))
        assertEquals(UserRecords.MAX_NOTES, d.notes()!!.size)
    }

    // ── a write that does not land ──

    @Test fun `a write stopped before its rename leaves what was there`() {
        val d = Disk().with(t1 to "one")
        val before = d.file.readBytes()
        DurableFile.rename = { _, _ -> false }
        assertEquals(Save.FAILED, d.store().setNote(t2, "two"))
        assertArrayEquals(before, d.file.readBytes())
        assertEquals(mapOf(t1 to "one"), d.notes())
        // Killed there: the tmp stays. It is not the store.
        DurableFile.rename = rename
        d.part.writeBytes(before.copyOf(20))
        assertEquals(mapOf(t1 to "one"), d.notes())
        d.with(t2 to "two")
        assertFalse(d.part.exists())
    }

    @Test fun `a passing Keystore fault is tried once more, a standing one changes nothing`() {
        val d = Disk().with(t1 to "one")
        d.cipher.sealFailures = 1
        d.with(t2 to "two")
        d.cipher.sealFailures = 2
        assertEquals(Save.FAILED, d.store().setNote(t2, "three"))
        assertEquals(mapOf(t1 to "one", t2 to "two"), d.notes())
    }

    // ── a file that cannot be read ──

    private fun Disk.unavailableAndKept(why: String) {
        val bytes = file.readBytes()
        assertEquals(why, Read.Unavailable, store().read())
        assertEquals(why, Save.UNAVAILABLE, store().setNote(t2, "two"))
        assertEquals(why, Save.UNAVAILABLE, store().setNote(t1, ""))
        assertArrayEquals("$why: the file was touched", bytes, file.readBytes())
    }

    @Test fun `a file that cannot be read is never written over or deleted, and reads again once it can`() {
        val d = Disk().with(t1 to "one")
        val good = d.file.readBytes()

        d.cipher.busy = true
        d.unavailableAndKept("Keystore busy")
        d.cipher.busy = false
        assertEquals(mapOf(t1 to "one"), d.notes())

        val key = d.cipher.key
        d.cipher.key = null
        d.unavailableAndKept("key gone")
        assertEquals("no new key may take the alias while the file is there", 1, d.cipher.created)
        d.cipher.key = SoftwareRecordsCipher.newKey()
        d.unavailableAndKept("wrong key")
        d.cipher.key = key

        for ((why, bytes) in mapOf(
            "torn" to good.copyOf(good.size - 3), "header only" to good.copyOf(37), "empty" to ByteArray(0),
            "one bit" to good.clone().also { it[good.size - 1] = (it[good.size - 1] + 1).toByte() },
            "a later version" to good.clone().also { it[4] = 2 },
        )) {
            d.file.writeBytes(bytes)
            d.unavailableAndKept(why)
        }
        d.file.writeBytes(good)
        assertEquals(mapOf(t1 to "one"), d.notes())
    }

    @Test fun `a key that goes between the read and the write is not replaced`() {
        val d = Disk().with(t1 to "one")
        val good = d.file.readBytes()
        d.cipher.onSeal = { d.cipher.key = null }
        assertEquals(Save.FAILED, d.store().setNote(t2, "two"))
        assertEquals(1, d.cipher.created)
        assertArrayEquals(good, d.file.readBytes())
    }

    @Test fun `another wallet's file is never shown or written`() {
        val d = Disk().with(t1 to "one")
        d.owner = other
        d.unavailableAndKept("another wallet's")
        // Its header changed to name this wallet: the seal covers the header.
        val forged = d.file.readBytes().also { b -> (5 until 37).forEach { b[it] = 0xcd.toByte() } }
        d.file.writeBytes(forged)
        d.unavailableAndKept("a changed owner")
    }

    @Test fun `a wallet whose identity cannot be told reads and saves nothing`() {
        val d = Disk().with(t1 to "one")
        for (unknown in listOf(null, "", "zz".repeat(32), "ab")) {
            d.owner = unknown
            d.unavailableAndKept("$unknown")
        }
        val none = Disk().apply { owner = null }
        assertEquals(Save.UNAVAILABLE, none.store().setNote(t1, "x"))
        assertFalse(none.file.exists())
    }

    // ── whose it is, without the key ──

    @Test fun `a file goes only when it is another wallet's, told without opening it`() {
        val d = Disk().with(t1 to "one")
        d.cipher.key = null
        assertTrue(d.store().deleteUnlessOf(me, replaced = true))
        assertTrue("its own stays, whatever the caller thought", d.file.exists())
        assertTrue(d.store().deleteUnlessOf(other, replaced = false))
        assertFalse(d.file.exists())
    }

    @Test fun `a file that names nobody goes only when the wallet was replaced`() {
        val d = Disk()
        d.file.writeBytes(byteArrayOf(1, 2, 3)); d.part.writeBytes(byteArrayOf(1))
        assertTrue(d.store().deleteUnlessOf(me, replaced = false))
        assertTrue(d.file.exists())
        assertTrue(d.store().deleteUnlessOf(me, replaced = true))
        assertFalse(d.file.exists() || d.part.exists())
    }

    // ── a wipe ──

    @Test fun `nothing is written once a wipe has begun, and none lands from a step under way`() {
        val d = Disk().with(t1 to "one")
        val before = d.file.readBytes()
        WipeGuard.begin()
        assertEquals(Save.FAILED, d.store().setNote(t2, "two"))
        WipeGuard.end(seedGone = true)
        assertEquals("the wiped process still writes nothing", Save.FAILED, d.store().setNote(t2, "two"))
        WipeGuard.newWallet()

        d.cipher.onSeal = { WipeGuard.begin() }
        assertEquals(Save.FAILED, d.store().setNote(t2, "two"))
        assertArrayEquals(before, d.file.readBytes())
        assertFalse(d.part.exists())
    }

    /** A wipe that waited its bound for this save, went on and verified, while the save was still under way. */
    private fun aWipeRan() { WipeGuard.begin(); WipeGuard.end(seedGone = true) }
    private fun Disk.assertNothingLeft(why: String) {
        assertEquals("$why: a records key is left after the wipe", null, cipher.key)
        assertFalse("$why: a file is left after the wipe", file.exists() || part.exists())
    }

    @Test fun `a first save stalled past a wipe leaves no key and no file`() {
        for (newWalletToo in listOf(false, true)) {
            val wipe = { aWipeRan(); if (newWalletToo) WipeGuard.newWallet() }
            val before = Disk().apply { cipher.onSeal = wipe }
            assertEquals(Save.FAILED, before.store().setNote(t1, "one"))
            assertEquals("no key is made once a wipe has run", 0, before.cipher.created)
            before.assertNothingLeft("stalled before the key")

            WipeGuard.resetForTest()
            val after = Disk().apply { cipher.onKeyMade = wipe }
            assertEquals(Save.FAILED, after.store().setNote(t1, "one"))
            after.assertNothingLeft("stalled after the key")

            WipeGuard.resetForTest()
            var seals = 0
            val retry = Disk().apply { cipher.sealFailures = 1; cipher.onSeal = { if (++seals == 2) wipe() } }
            assertEquals(Save.FAILED, retry.store().setNote(t1, "one"))
            retry.assertNothingLeft("the key made by the attempt before")

            WipeGuard.resetForTest()
            val late = Disk()
            DurableFile.rename = { from, to -> rename(from, to).also { wipe() } }
            assertEquals(Save.FAILED, late.store().setNote(t1, "one"))
            late.assertNothingLeft("written as the wipe ran")
            DurableFile.rename = rename
            WipeGuard.resetForTest()
        }
    }

    @Test fun `after a wipe a first save makes no key, and the last note's deletion leaves the file alone`() {
        val first = Disk()
        val last = Disk().with(t1 to "one")
        val bytes = last.file.readBytes()
        aWipeRan()
        var asked = false
        first.cipher.onSeal = { asked = true }
        assertEquals(Save.FAILED, first.store().setNote(t1, "one"))
        assertFalse("the Keystore is not even asked", asked)
        first.assertNothingLeft("first save")
        assertEquals(Save.FAILED, last.store().setNote(t1, ""))
        assertArrayEquals(bytes, last.file.readBytes())
    }

    @Test fun `what is printed of them holds no text`() {
        val r = UserRecords(mapOf(t1 to "Rent"), listOf(Contact(Contact.Kind.DGB, "dgb1qabc", "Ana")))
        for (s in listOf(r.toString(), r.contacts.toString(), Read.Known(r).toString())) {
            assertFalse(s, listOf("Rent", "Ana", "dgb1q", t1).any { it in s })
        }
    }

    /** Rule 9 of the design: a log call in the files that handle them takes fixed words and an exception's class. */
    @Test fun `no log call can carry a note or a name`() {
        val files = File("src/main/java/app/aroundtheblock/wallet/core/records").listFiles().orEmpty().toList() +
            File("../app/src/main/java/app/aroundtheblock/wallet/ui/contacts").listFiles().orEmpty().toList() +
            File("../app/src/main/java/app/aroundtheblock/wallet/ui/wallet/PaymentNote.kt")
        assertTrue("cannot see the files", files.size >= 6 && files.all { it.isFile })
        val inserted = Regex("""\$(\{[^}]*}|\w+)""")
        for (f in files) for (line in f.readLines().filter { "Log." in it }) {
            val odd = inserted.findAll(line).map { it.value }.filterNot { it == "\${t.javaClass.simpleName}" }.toList()
            assertEquals("${f.name}: $line", emptyList<String>(), odd)
            assertFalse("${f.name}: a throwable's message can quote what it failed on: $line", Regex(""",\s*[te]\)""").containsMatchIn(line))
        }
    }
}
