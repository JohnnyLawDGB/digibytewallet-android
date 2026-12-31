package app.aroundtheblock.wallet.ui.contacts

import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.model.DigiByteUri
import app.aroundtheblock.wallet.core.records.Contact
import app.aroundtheblock.wallet.core.records.Contact.Kind
import app.aroundtheblock.wallet.core.records.UserRecords
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Save
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import app.aroundtheblock.wallet.ui.navigation.ScanDestination
import app.aroundtheblock.wallet.ui.navigation.shouldRouteToUnlock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 4.1.7 part 2: a name is shown beside an address and never instead of it, and reaches no payment. That the send
 * itself cannot see a contact, and signs the reviewed address, is `ContactsTest` in core.
 */
class ContactsUiTest {

    private val ana = Contact(Kind.DGB, "dgb1q" + "a".repeat(38), "Ana")
    private val dollar = Contact(Kind.DIGIDOLLAR, "DDollar", "Ana")
    private fun known(vararg contacts: Contact) = Read.Known(UserRecords(contacts = contacts.toList()))
    private fun gate(path: String) = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/$path").readText())
    private val send get() = gate("ui/wallet/SendScreen.kt")
    private val asset get() = gate("ui/asset/AssetSendScreen.kt")

    // ── names ────────────────────────────────────────────────────────────

    @Test fun `a name is shown only for its own address, and never when the file cannot be read`() {
        assertEquals("Ana", contactName(known(ana), ana.address))
        assertEquals("Ana", contactName(known(ana), ana.address.uppercase()))
        for (other in listOf("", ana.address.dropLast(1) + "c", "Ana")) assertNull(contactName(known(ana), other))
        assertNull(contactName(Read.Unavailable, ana.address))
        assertNull(contactName(null, ana.address))
    }

    @Test fun `two of one name are listed by address, in one order`() {
        val b = ana.copy(address = "b"); val a = ana.copy(address = "a"); val zoe = ana.copy(address = "0", name = "zoe")
        for (given in listOf(listOf(zoe, b, a), listOf(a, zoe, b))) assertEquals(listOf(a, b, zoe), sortedContacts(given))
    }

    // ── every approval shows the name and the full approved address ──────

    @Test fun `each approval takes the name from the approved address and the address from the approval`() {
        fun looked(address: String) = "app.aroundtheblock.wallet.ui.contacts.contactName(contacts, $address)"
        for ((dialog, approved) in listOf("SendConfirmationDialog" to "approved", "DigiDollarConfirmationDialog" to "approvedDd")) {
            val call = send.calls(dialog).single()
            assertEquals(dialog, "$approved.address", call.named["address"])
            assertEquals(dialog, looked("$approved.address"), call.named["contactName"])
        }
        val call = asset.calls("AssetSendConfirmDialog").single()
        assertEquals("approved.address", call.named["recipientAddress"])
        assertEquals(looked("approved.address"), call.named["contactName"])
    }

    @Test fun `in each approval the address row stands by itself, below the name's`() {
        for ((screen, row, value, dialogs) in listOf(
            Rows(send, "ConfirmRow", "address", listOf("SendConfirmationDialog", "DigiDollarConfirmationDialog")),
            Rows(asset, "AssetConfirmRow", "recipientAddress", listOf("AssetSendConfirmDialog")),
        )) for (dialog in dialogs) {
            val body = screen.range("private fun $dialog(", "\n}\n")!!
            val rows = screen.calls(row, body)
            val to = rows.single { it.named["label"] == "stringResource(R.string.send_to)" }
            assertEquals("$dialog: something else than the address stands as the payee", value, to.named["value"])
            val name = screen.calls("app.aroundtheblock.wallet.ui.contacts.ContactNameRow", body).single()
            assertEquals(listOf("it"), name.arguments)
            assertTrue("$dialog: the name is not above the address", name.range.first < to.range.first)
            // The name's row is the only thing that hangs on there being a name.
            assertEquals(dialog, 1, Regex("contactName").findAll(screen.code.substring(body).substringAfter(") {")).count())
            assertTrue(dialog, "contactName?.let { app.aroundtheblock.wallet.ui.contacts.ContactNameRow(" in screen.code.substring(body))
            // The row itself draws all of it, over as many lines as it takes.
            assertWhole(screen, screen.range("private fun $row(", "\n}\n")!!, "value")
        }
    }

    /** The text [shown] is drawn once inside [body], as it is and never cut. */
    private fun assertWhole(screen: KotlinSourceGate, body: IntRange, shown: String) {
        val text = screen.calls("Text", body).single { (it.named["text"] ?: it.arguments.first()) == shown }
        for (cut in listOf("maxLines", "overflow", "softWrap")) assertFalse("$shown is cut by $cut", cut in text.named)
        assertFalse("$shown is held to a size", Regex("""height|width\(|size\(|weight""").containsMatchIn(text.named["modifier"].orEmpty()))
    }

    @Test fun `a name is drawn quoted under words that say whose it is, not as the address row`() {
        val names = gate("ui/contacts/Contacts.kt")
        val row = names.range("internal fun ContactNameRow(", "\n}\n")!!
        assertEquals(1, names.calls("stringResource", row).count { it.arguments == listOf("R.string.contact_label") })
        assertTrue(names.calls("Text", row).any { it.named["text"] == "'“' + name + '”'" && it.named["fontStyle"] == "FontStyle.Italic" })
    }

    @Test fun `the contact list and the question about another kind show the full address`() {
        val list = gate("ui/contacts/ContactsScreen.kt")
        for (f in listOf("ContactRow", "OtherKindDialog", "DeleteContactDialog")) assertWhole(list, list.range("private fun $f(", "\n}\n")!!, "contact.address")
    }

    /** The scanner is another destination: coming back from it, cancelled, runs the form's effects again. */
    @Test fun `what a scan or a link fills in is used once, address and amount together`() {
        for ((screen, keys) in listOf(send to "prefillAddress, prefillAmountSats", asset to "prefillAddress")) {
            val code = screen.code.replace(Regex("\\s+"), " ")
            assertTrue("the mark is lost with the screen", "var prefillUsed by rememberSaveable($keys) { mutableStateOf(false) }" in code)
            val effect = screen.calls("LaunchedEffect").single { "prefillAddress" in it.arguments }
            assertEquals(keys, effect.arguments.joinToString(", "))
            val body = screen.code.substring(screen.trailingBlock(effect)!!).replace(Regex("\\s+"), " ")
            assertTrue(body, body.startsWith("{ if (prefillUsed) return@LaunchedEffect prefillUsed = true "))
            assertEquals("the prefill is read outside its one use", 0, Regex("onAddressChanged\\(prefillAddress|applyPrefillAmountSats|= prefillAddress").findAll(code.replace(body, "")).count())
        }
        assertTrue("viewModel.applyPrefillAmountSats(it)" in send.code)
        assertTrue("the chosen address is lost on the way to the scanner and back", "var recipientAddress by rememberSaveable { mutableStateOf(\"\") }" in asset.written)
    }

    @Test fun `contacts are not chosen while a review is being built`() {
        fun enabled(s: KotlinSourceGate) = s.calls("app.aroundtheblock.wallet.ui.contacts.ContactActions").single().named["canChoose"]
        assertEquals("!quoting && !ddReviewing", enabled(send))
        assertEquals("!planning", enabled(asset))
        val actions = gate("ui/contacts/Contacts.kt")
        assertEquals("canChoose", actions.calls("TextButton").single { it.named["onClick"] == "onChoose" }.named["enabled"])
    }

    private data class Rows(val screen: KotlinSourceGate, val row: String, val value: String, val dialogs: List<String>)

    @Test fun `the waiting send, the activity row and the details keep the address beside the name`() {
        val sheet = gate("ui/components/WaitingSend.kt")
        val body = sheet.range("internal fun WaitingSendSheet(", "\n}\n")!!
        assertWhole(sheet, body, "r.payee")
        assertEquals(listOf("context", "r.payee"), sheet.calls("app.aroundtheblock.wallet.ui.contacts.savedContactName", body).single().arguments)

        val row = gate("ui/components/TransactionItem.kt")
        assertEquals(listOf("address"), row.calls("contactOf").single().arguments)
        assertEquals(1, row.calls("Text").count { it.named["text"] == "addressShort" })

        val detail = gate("ui/wallet/TransactionDetailScreen.kt")
        assertEquals(listOf("tx.toAddress"), detail.calls("contactOf").single().arguments)
        assertEquals(1, detail.calls("DetailRow").count { it.named["value"] == "tx.toAddress" })
        assertEquals(listOf("tx.toAddress"), detail.calls("onSaveContact").single().arguments)
    }

    // ── choosing ─────────────────────────────────────────────────────────

    @Test fun `a contact of another kind than the form sends is never just filled in`() {
        assertEquals(PickAnswer.USE, pickAnswer(PickFor.DGB, Kind.DGB))
        assertEquals(PickAnswer.ASK_SWITCH, pickAnswer(PickFor.DGB, Kind.DIGIDOLLAR))
        assertEquals(PickAnswer.USE, pickAnswer(PickFor.DIGIDOLLAR, Kind.DIGIDOLLAR))
        assertEquals(PickAnswer.ASK_SWITCH, pickAnswer(PickFor.DIGIDOLLAR, Kind.DGB))
        assertEquals(PickAnswer.USE, pickAnswer(PickFor.ASSET, Kind.DGB))
        assertEquals(PickAnswer.REFUSE, pickAnswer(PickFor.ASSET, Kind.DIGIDOLLAR))
        val list = gate("ui/contacts/ContactsScreen.kt").code.replace(Regex("\\s+"), " ")
        assertTrue("PickAnswer.USE -> onPick(contact.address, false) PickAnswer.ASK_SWITCH, PickAnswer.REFUSE -> otherKind = contact" in list)
        assertTrue("onUse = { otherKind = null; onPick(contact.address, true) }" in list)
        assertEquals("onPick has a third caller", 2, Regex("""\bonPick\(contact\.address, """).findAll(list).count())
    }

    @Test fun `what is chosen goes into the field as if typed, and an amount for the other kind goes`() {
        val picked = send.calls("app.aroundtheblock.wallet.ui.contacts.ContactsScreen").single().named
        assertEquals(
            "if (effectiveDdMode) app.aroundtheblock.wallet.ui.contacts.PickFor.DIGIDOLLAR else app.aroundtheblock.wallet.ui.contacts.PickFor.DGB",
            picked["pickFor"],
        )
        assertTrue("viewModel.onAddressChanged(picked)" in picked["onPick"]!!)
        assertTrue("if (switchesKind) viewModel.onAmountDgbChanged(\"\")" in picked["onPick"]!!)
        val forAsset = asset.calls("app.aroundtheblock.wallet.ui.contacts.ContactsScreen").single().named
        assertEquals("app.aroundtheblock.wallet.ui.contacts.PickFor.ASSET", forAsset["pickFor"])
        assertTrue("recipientAddress = picked" in forAsset["onPick"]!!)
    }

    @Test fun `the picker says why it is empty, and nothing before the file is read`() {
        val list = gate("ui/contacts/ContactsScreen.kt").code.replace(Regex("\\s+"), " ")
        assertTrue("null -> Unit" in list)
        assertTrue("Read.Unavailable -> Message(R.string.contacts_unavailable)" in list)
        assertTrue("if (now.records.contacts.isEmpty()) Message(R.string.contacts_empty) else" in list)
    }

    /** Sending works as in 4.1.6 when the contacts cannot be read: no button of a send form waits for them. */
    @Test fun `no send button depends on the contacts`() {
        for (screen in listOf(send, asset)) {
            val enabled = (screen.calls("Button") + screen.calls("OutlinedButton")).mapNotNull { it.named["enabled"] }
            assertTrue("cannot see the buttons", enabled.size >= 2)
            for (e in enabled) assertFalse(e, Regex("contact", RegexOption.IGNORE_CASE).containsMatchIn(e))
        }
    }

    // ── saving ───────────────────────────────────────────────────────────

    @Test fun `a payment request's label reaches neither the send form nor a contact`() {
        val uri = DigiByteUri.parse("digibyte:${ana.address}?amount=1&label=Mallory&message=Mallory")!!
        assertEquals("Mallory", uri.label)
        for (returnTo in listOf("", "asset_send/La1")) assertFalse("Mallory" in ScanDestination.forDigiByteUri(uri, returnTo) { it })
        val readers = File("src/main/java").walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readText().let { "DigiByteUri" in it && Regex("""\.(label|message)\b""").containsMatchIn(it.lineSequence().filter { l -> "uri" in l.lowercase() }.joinToString("\n")) } }
            .map { it.name }.toList()
        assertEquals("a screen reads what a payment request calls itself", emptyList<String>(), readers)
        val e = ContactEditorState().apply { openFor(uri.address, known()) }
        assertEquals("", e.name)
        assertFalse(e.canSave)
    }

    @Test fun `the editor saves what was typed, for the address it was opened with`() = runBlocking {
        val e = ContactEditorState().apply { openFor(ana.address, known()); typeAddress("another"); typeName("Ana") }
        assertTrue(e.opened!!.firstSave)
        e.save { address, name, was -> assertEquals(listOf(ana.address, "Ana", null), listOf(address, name, was)); Save.SAVED }
        assertNull(e.opened)
        e.openEdit(ana); e.typeName("Ana M")
        e.save { address, name, was -> assertEquals(listOf(ana.address, "Ana M", ana), listOf(address, name, was)); Save.SAVED }
        assertNull(e.opened)
        e.openNew(known(ana)); e.typeAddress(" DX\n"); e.typeName("x".repeat(60))
        assertFalse(e.opened!!.firstSave)
        assertEquals("DX" to "x".repeat(40), e.address to e.name)
    }

    @Test fun `a save that does not land keeps the editor, the text and the reason`() = runBlocking {
        for (why in Save.entries - Save.SAVED) {
            val e = ContactEditorState().apply { openFor(ana.address, known()); typeName("Ana") }
            e.save { _, _, _ -> e.cancel(); e.openEdit(dollar); why }
            assertEquals(Triple("Ana", ana.address, why), Triple(e.name, e.address, e.failed))
            assertTrue(e.opened != null && e.canSave)
            e.cancel()
            assertNull(e.opened)
        }
    }

    @Test fun `nothing typed or chosen is put in the saved instance state, and the list is behind the lock`() {
        for (f in File("src/main/java/app/aroundtheblock/wallet/ui/contacts").listFiles()!!) assertFalse(f.name, "rememberSaveable" in f.readText() || "SavedStateHandle" in f.readText())
        assertTrue(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = "settings_contacts", walletStored = true))
    }
}
