package app.aroundtheblock.wallet.core.records

import android.util.Log
import app.aroundtheblock.wallet.core.CoinSelector
import app.aroundtheblock.wallet.core.DigiDollarPrepareResult
import app.aroundtheblock.wallet.core.PrepareResult
import app.aroundtheblock.wallet.core.RecordingSpendNative
import app.aroundtheblock.wallet.core.TransactionBuilder
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.asset.AssetManager
import app.aroundtheblock.wallet.core.asset.AssetTransferSigner
import app.aroundtheblock.wallet.core.asset.InMemoryProvenanceStore
import app.aroundtheblock.wallet.core.asset.ResolvedAssetFacts
import app.aroundtheblock.wallet.core.asset.send.StackEntry
import app.aroundtheblock.wallet.core.asset.send.StackLookup
import app.aroundtheblock.wallet.core.db.dao.AssetMetadataDao
import app.aroundtheblock.wallet.core.db.dao.UtxoDao
import app.aroundtheblock.wallet.core.db.entity.UtxoEntity
import app.aroundtheblock.wallet.core.model.ApprovedSend
import app.aroundtheblock.wallet.core.records.Contact.Kind
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Save
import app.aroundtheblock.wallet.core.send.FeeRequest
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 4.1.7 part 2: names for addresses. What may be saved, and that no name or change of one reaches a payment. */
class ContactsTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        WipeGuard.resetForTest()
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
    }

    @After fun tearDown() {
        WipeGuard.resetForTest()
        unmockkStatic(Log::class)
    }

    private val ana = "dgb1q" + "a".repeat(38)
    private val bob = "dgb1q" + "c".repeat(38)
    private val old = "DBase58CaseMattersHere1234567890ab"
    private val dollar = "DDollar" + "x".repeat(44)

    private val cipher = SoftwareRecordsCipher()
    private val file by lazy { File(tmp.newFolder(), "user_records.bin") }

    /** Stands in for the core's two checks: these addresses are valid, in the spellings the core takes; no other is. */
    private fun kindOf(address: String): Kind? = ContactAddress.kindOf(
        address, { it == dollar }, { it in setOf(ana, bob, ana.uppercase(), bob.uppercase(), old) },
    )

    private fun store() = UserRecordsStore(file, cipher, { "ab".repeat(32) }, WalletScope.legacy(false), ::kindOf)
    private fun records() = (store().read() as Read.Known).records
    private fun contacts() = records().contacts

    // ── what may be saved ────────────────────────────────────────────────

    @Test fun `a contact is saved with the kind its address has`() {
        assertEquals(Save.SAVED, store().saveContact(" $ana ", "Ana"))
        assertEquals(Save.SAVED, store().saveContact(dollar, "Ana"))
        assertEquals(listOf(Contact(Kind.DGB, ana, "Ana"), Contact(Kind.DIGIDOLLAR, dollar, "Ana")), contacts())
    }

    @Test fun `what Send would not take is not saved, from any screen`() {
        for (bad in listOf("", "  ", "nonsense", ana.dropLast(1), "digibyte:$ana?label=Ana", "$ana?label=Ana", ana.replaceFirst("q", "Q"))) {
            assertEquals(bad, Save.INVALID_ADDRESS, store().saveContact(bad, "Ana"))
        }
        store().saveContact(ana, "Ana")
        assertEquals(Save.INVALID_ADDRESS, store().saveContact("nonsense", "Ana", was = contacts().single()))
        assertEquals(listOf(Contact(Kind.DGB, ana, "Ana")), contacts())
    }

    @Test fun `an address check that cannot be made is no address`() {
        assertNull(ContactAddress.kindOf(ana, { throw UnsatisfiedLinkError("no core") }, { true }))
        assertNull(ContactAddress.kindOf(ana, { false }, { throw IllegalStateException() }))
    }

    /** The same two native checks, in the same order, as the Send screen makes. */
    @Test fun `the address is checked by the calls Send makes`() {
        val here = File("src/main/java/app/aroundtheblock/wallet/core/records/ContactAddress.kt").readText()
        val send = File("../app/src/main/java/app/aroundtheblock/wallet/ui/wallet/SendViewModel.kt").readText()
        for (check in listOf("isValidAddress", "isValidDigiDollarAddress")) {
            assertTrue(check, "NativeBridge::$check" in here && "NativeBridge.$check(value.trim())" in send)
        }
        val store = File("src/main/java/app/aroundtheblock/wallet/core/records/UserRecordsStore.kt").readText()
        assertTrue("= ContactAddress::kindOf," in store)
    }

    @Test fun `one address has one entry, in any spelling of it`() {
        store().saveContact(ana.uppercase(), "Ana")
        assertEquals("kept in small letters", ana, contacts().single().address)
        for (again in listOf(ana, ana.uppercase(), " $ana\n")) assertEquals(Save.ADDRESS_TAKEN, store().saveContact(again, "Mallory"))
        assertEquals("the name there was not replaced", "Ana", contacts().single().name)
        store().saveContact(bob, "Bob")
        assertEquals(Save.ADDRESS_TAKEN, store().saveContact(ana.uppercase(), "Bob", was = contacts()[1]))
        assertEquals(listOf("Ana" to ana, "Bob" to bob), contacts().map { it.name to it.address })
    }

    @Test fun `only bech32 loses its capitals`() {
        assertEquals(old, ContactAddress.canonical(" $old "))
        assertEquals(dollar, ContactAddress.canonical(dollar))
        assertEquals("mixed case is no bech32 address", ana.replaceFirst("a", "A"), ContactAddress.canonical(ana.replaceFirst("a", "A")))
        assertEquals("dgbt1q" + "a".repeat(38), ContactAddress.canonical("DGBT1Q" + "A".repeat(38)))
        assertEquals("another coin's", "BC1Q" + "A".repeat(38), ContactAddress.canonical("BC1Q" + "A".repeat(38)))
    }

    @Test fun `a name is one line of plain text of at most 40 characters, by the note's rule`() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        assertEquals("Ana Maria", UserRecords.cleanName(" Ana\r\nMaria\u202E\u200B "))
        assertEquals("a b c", UserRecords.cleanName("a\tb\nc"))
        assertEquals("$family \u0915\u094D\u200D\u0937", UserRecords.cleanName("$family \u0915\u094D\u200D\u0937"))
        assertEquals("x".repeat(40), UserRecords.cleanName("x".repeat(41)))
        assertEquals("never cut inside a character", "x".repeat(39), UserRecords.cleanName("x".repeat(39) + family))
        for (nothing in listOf("", " \n", "\u200D", "\u202E")) {
            assertFalse(UserRecords.isName(nothing))
            assertEquals(Save.FAILED, store().saveContact(ana, nothing))
        }
        assertEquals("a note is as it was", "a\nb", UserRecords.cleanNote("a\nb"))
    }

    @Test fun `a name that reads as an address is refused, and an ordinary one is not`() {
        val b58 = "DAt8Cq3wNkp1RzL5v9mXyEoT2hGfJsUbVd"
        for (bad in listOf(
            old, old.chunked(7).joinToString(" "), old.chunked(7).joinToString("\u200C"), "To: $old",
            ana, "dgb1q9x8gf2tvdw0s3jn5", "DGB1Q9X8GF2TVDW0S3JN5", "Bob dgb1q9x8gf2tvdw0s3jn5", "dgbt1q9x8gf2tvdw0",
            "\uFF44\uFF47\uFF42\uFF11q9x8gf2tvdw0s3jn5", dollar.replace("xxxx", "1234"), b58.take(30),
        )) assertEquals(bad, Save.NAME_IS_ADDRESS, store().saveContact(bob, bad))
        assertFalse(file.exists())
        for (good in listOf("Ana", "DGB", "dgb1 shop", "Rent 2027 Main Street 12, flat 3", "Donaudampfschifffahrtsgesellschaft", "+49 151 2345 6789 0123 4567", "\u0915\u094D\u200D\u0937")) {
            assertEquals(good, Save.SAVED, store().saveContact(bob, good, contacts().firstOrNull()))
        }
        assertEquals(Save.NAME_IS_ADDRESS, store().saveContact(bob, old, contacts().single()))
    }

    @Test fun `a contact is changed in its place, and one that is gone is not brought back`() {
        store().saveContact(ana, "Ana"); store().saveContact(old, "Old")
        val was = contacts().first()
        assertEquals(Save.SAVED, store().saveContact(bob, "Bob", was))
        assertEquals(listOf(Contact(Kind.DGB, bob, "Bob"), Contact(Kind.DGB, old, "Old")), contacts())
        assertEquals(Save.FAILED, store().saveContact(ana, "Ana 2", was))
        assertEquals(Save.SAVED, store().deleteContact(contacts().first()))
        assertEquals(listOf("Old"), contacts().map { it.name })
        store().deleteContact(contacts().single())
        assertFalse("the last record's deletion deletes the file", file.exists())
    }

    @Test fun `contacts and notes do not touch each other`() {
        val txid = "1".repeat(64)
        store().setNote(txid, "rent"); store().saveContact(ana, "Ana")
        store().setNote(txid, "rent, May")
        assertEquals(UserRecords(mapOf(txid to "rent, May"), listOf(Contact(Kind.DGB, ana, "Ana"))), records())
        store().setNote(txid, "")
        assertEquals("Ana", contacts().single().name)
    }

    @Test fun `a full book refuses a new contact, and still changes one`() {
        val many = (0 until UserRecords.MAX_CONTACTS).map { Contact(Kind.DGB, "D$it", "n") }
        store().change { it.copy(contacts = many) }
        assertEquals(Save.FULL, store().saveContact(ana, "Ana"))
        assertEquals(Save.SAVED, store().saveContact(ana, "Ana", was = many[5]))
        assertEquals(UserRecords.MAX_CONTACTS, contacts().size)
    }

    @Test fun `a file that cannot be read takes no contact and loses none`() {
        store().saveContact(ana, "Ana")
        val bytes = file.readBytes()
        cipher.busy = true
        assertEquals(Save.UNAVAILABLE, store().saveContact(bob, "Bob"))
        assertEquals(Save.UNAVAILABLE, store().deleteContact(Contact(Kind.DGB, ana, "Ana")))
        cipher.busy = false
        assertTrue(bytes.contentEquals(file.readBytes()))
        WipeGuard.begin()
        assertEquals(Save.FAILED, store().saveContact(bob, "Bob"))
    }

    // ── which name is shown ──────────────────────────────────────────────

    @Test fun `a name is found from exactly its address, never from one that looks like it`() {
        store().saveContact(ana, "Ana"); store().saveContact(old, "Old")
        val r = records()
        assertEquals("Ana", r.contactOf(ana.uppercase())?.name)
        assertEquals("Old", r.contactOf(old)?.name)
        for (other in listOf("", bob, ana.dropLast(1) + "c", ana.take(12), old.lowercase(), old.uppercase())) assertNull(other, r.contactOf(other))
    }

    // ── the payment ──────────────────────────────────────────────────────

    private val native = RecordingSpendNative().apply { quotes["tx@100000"] = longArrayOf(23_200, 208) }
    private fun builder() = TransactionBuilder(
        CoinSelector(), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), beforeSpend = {}, native = native,
    )

    /** Each way the contact can change between the review and the signature. */
    private val changes: List<Pair<String, () -> Unit>> = listOf(
        "renamed" to { assertEquals(Save.SAVED, store().saveContact(contacts().first().address, "Someone else", contacts().first())) },
        "moved to another address" to { assertEquals(Save.SAVED, store().saveContact(bob, "Ana", contacts().first())) },
        "deleted" to { assertEquals(Save.SAVED, store().deleteContact(contacts().first())) },
        "unreadable" to { cipher.busy = true },
    )

    private fun eachChange(address: String, test: suspend (change: () -> Unit, reviewed: String) -> Unit) = runTest {
        for ((what, change) in changes) {
            cipher.busy = false
            file.delete(); native.events.clear()
            assertEquals(what, Save.SAVED, store().saveContact(address, "Ana"))
            test(change, contacts().single().address)
        }
    }

    @Test fun `a DGB send signs the reviewed address when its contact changes in between`() = eachChange(ana) { change, picked ->
        val reviewed = (builder().prepareTransaction(picked, 150_000_000L, FeeRequest.Default) as PrepareResult.Ready).send
        change()
        builder().sendPrepared(reviewed)
        assertEquals(ana, reviewed.toAddress)
        assertEquals(listOf("sign tx@100000 to=$ana amount=150000000 fee=23200"), native.events.filter { it.startsWith("sign ") })
    }

    @Test fun `a DigiDollar send signs the reviewed address when its contact changes in between`() = eachChange(dollar) { change, picked ->
        val reviewed = (builder().prepareDigiDollar(picked, 4_050L) as DigiDollarPrepareResult.Ready).send
        change()
        builder().sendDigiDollar(reviewed)
        assertEquals(listOf("signApprovedDigiDollar to=$dollar cents=4050 fee=10030000"), native.events.filter { it.startsWith("signApproved") })
    }

    /** Through the real [AssetManager.sendAsset] and its planner: what the signer is handed as payee and as approved. */
    @Test fun `an asset send signs the approved address when its contact changes in between`() = eachChange(ana) { change, picked ->
        val approved = ApprovedSend.asset(picked, "LaFree", "3", 0, 100_000L, 0L)!!
        val signed = mutableListOf<Pair<List<String>, String>>()
        val script = RecordingSpendNative.P2WPKH
        val rows = mockk<UtxoDao>(relaxed = true)
        coEvery { rows.getAssetUtxosByIdNow("LaFree") } returns
            listOf(UtxoEntity("a".repeat(64), 0, script, 700L, 1L, isAsset = true, assetId = "LaFree", assetQuantity = 5L))
        val meta = mockk<AssetMetadataDao>(relaxed = true)
        coEvery { meta.rulesJsonFor("LaFree") } returns "{}"
        val facts = InMemoryProvenanceStore()
        facts.putAssets(listOf("iss"), ResolvedAssetFacts("LaFree", 5, 0, null, issuanceOpcode = 1, issuanceLocked = true))
        val manager = AssetManager(
            utxoDao = rows, transactionDao = mockk(relaxed = true), metadataDao = meta, metadataService = mockk(relaxed = true),
            provenanceStore = facts, beforeSpend = {},
            assetStackSource = { _, _ -> StackLookup.Found(listOf(StackEntry("LaFree", 5L))) },
            parentHasDataOutput = { false }, outpointOtherFamily = { _, _ -> false },
        )
        manager.isPayable = { it == ana }
        manager.signAssetTransfer = AssetTransferSigner { _, _, _, _, outputs, _, _, approvedTo, _, _, _ -> signed += outputs.toList() to approvedTo; null }
        manager.plainCoins = { "${"b".repeat(64)}|0|10000000|${RecordingSpendNative.P2WPKH_HEX}" }
        manager.dgbChangeAddress = { "dgb1qchange" }
        val plan = (manager.previewAssetTransferFee(approved.assetId, approved.units, approved.address, approved.feePerKb) as AssetManager.AssetTransferPlanning.Planned).plan
        change()
        // Nothing is signed, so what follows asks the bridge why; the JVM has none.
        val after = runCatching { manager.sendAsset(approved.assetId, approved.units, 0, approved.address, approved.feePerKb, plan.paidFeeSats) }
        assertEquals("the signer was not reached once: $after", 1, signed.size)
        val (outputs, approvedTo) = signed.single()
        assertEquals("the payee named to the signer", ana, approvedTo)
        assertEquals("the outputs that pay an address", listOf(ana, "dgb1qchange"), outputs.filter { it.isNotEmpty() })
    }

    @Test fun `a waiting send keeps the address it was asked for when its contact changes`() = eachChange(ana) { change, picked ->
        val request = WaitingSend.of(WaitingSend.Ask(WaitingSend.Kind.DGB, picked, 150_000_000L), "1".repeat(64), 1L) { _, _ -> true }!!
        change()
        assertEquals(ana, request.payee)
        val reviewed = (builder().prepareTransaction(request.payee, request.amount, FeeRequest.Default) as PrepareResult.Ready).send
        builder().sendPrepared(reviewed)
        assertTrue("${native.events}", native.events.any { it.startsWith("sign ") && "to=$ana " in it })
    }

    /**
     * The rule behind the three above: nothing that builds, holds, approves or signs a payment can see a contact.
     * The files that may are named; one more is a review stop.
     */
    @Test fun `only the records, their screens and the wallet's life cycle know contacts exist`() {
        val roots = listOf(File("src/main/java"), File("../app/src/main/java"))
        val knows = Regex("""\bUserRecords|core\.records|ui\.contacts|\bContactsViewModel""")
        val found = roots.flatMap { it.walkTopDown().toList() }
            .filter { f -> f.extension == "kt" && f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/") }.any(knows::containsMatchIn) }
            .map { it.path.substringAfter("app/aroundtheblock/wallet/") }.toSortedSet()
        val may = sortedSetOf(
            "core/WalletDataEraser.kt", "core/WalletManager.kt",
            "core/records/ContactAddress.kt", "core/records/UserRecords.kt", "core/records/UserRecordsStore.kt",
            "ui/contacts/ContactEditor.kt", "ui/contacts/Contacts.kt", "ui/contacts/ContactsScreen.kt",
            "ui/wallet/PaymentNote.kt", "ui/wallet/WalletViewModel.kt",
            // Writes names and notes into the user's CSV file; it makes no payment.
            "ui/export/HistoryExportWiring.kt",
            // They show a name beside an address; the send itself is their view models', which are not here.
            "ui/wallet/WalletScreen.kt", "ui/wallet/TransactionDetailScreen.kt", "ui/wallet/SendScreen.kt",
            "ui/asset/AssetSendScreen.kt", "ui/components/WaitingSend.kt", "ui/navigation/AppNavigation.kt",
        )
        assertEquals(may, found)
    }
}
