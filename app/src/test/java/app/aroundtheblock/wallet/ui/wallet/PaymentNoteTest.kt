package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.core.records.UserRecords
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Save
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 4.1.7: what is shown of a payment's note, and where its loss is said. */
class PaymentNoteTest {

    private val txid = "1".repeat(64)
    private fun known(vararg notes: Pair<String, String>) = Read.Known(UserRecords(notes.toMap()))

    @Test fun `the card says nothing until the notes are read, and says so when they cannot be`() {
        assertEquals(NoteCard.Hidden, NoteCard.of(null, txid))
        assertEquals(NoteCard.Unavailable, NoteCard.of(Read.Unavailable, txid))
        assertEquals(NoteCard.Shown("rent", firstSave = false), NoteCard.of(known(txid to "rent"), txid))
    }

    @Test fun `where notes are kept is said at the first save of a wallet, and not again`() {
        assertEquals(NoteCard.Shown("", firstSave = true), NoteCard.of(known(), txid))
        assertEquals(NoteCard.Shown("", firstSave = false), NoteCard.of(known("2".repeat(64) to "x"), txid))
        assertFalse("rent" in NoteCard.Shown("rent", firstSave = false).toString())
    }

    @Test fun `the activity row has the note on one line, or no line`() {
        assertEquals("rent, March and water", noteLine(known(txid to "rent, March\n\n  and water "), txid))
        assertNull(noteLine(known(), txid))
        assertNull(noteLine(Read.Unavailable, txid))
        assertNull(noteLine(null, txid))
    }

    @Test fun `typing stops at the store's own limit`() {
        val typed = gate("ui/wallet/PaymentNote.kt").calls("UserRecords.cutToNote")
        assertEquals(listOf(listOf("text")), typed.map { it.arguments })
        assertEquals("a".repeat(200), UserRecords.cutToNote("a".repeat(201)))
    }

    private fun gate(path: String) = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/$path").readText())

    @Test fun `the detail screen shows and saves the note of the payment it shows, and the row its own`() {
        val detail = gate("ui/wallet/TransactionDetailScreen.kt")
        assertEquals(listOf(listOf("userRecords", "tx.txid")), detail.calls("NoteCard.of").map { it.arguments })
        assertEquals(1, detail.calls("viewModel.refreshUserRecords").size)
        assertEquals("noteLine(userRecords, tx.txid)", gate("ui/wallet/WalletScreen.kt").calls("TransactionItem").single().named["note"])
    }

    // ── the editor ──

    private fun editing(text: String = "rent") = NoteEditorState().apply { open(NoteCard.Shown(text, firstSave = false)) }

    @Test fun `a save that did not land keeps the editor, the text and the reason`() = runBlocking {
        for (why in listOf(Save.FAILED, Save.UNAVAILABLE, Save.FULL)) {
            val e = editing().apply { type("rent for May") }
            e.save { why }
            assertEquals("rent for May", e.typed)
            assertEquals(why, e.failed)
            assertTrue("$why: the editor closed", e.opened != null && !e.saving && e.canSave)
            e.save { text -> assertEquals("rent for May", text); Save.SAVED }
            assertNull(e.opened)
        }
        val cancelled = editing().apply { cancel() }
        assertNull(cancelled.opened)
    }

    @Test fun `a cancel waits for a save under way`() = runBlocking {
        val e = editing()
        e.save { e.cancel(); Save.FAILED }
        assertTrue(e.opened != null)
        assertEquals(Save.FAILED, e.failed)
    }

    /** The re-read after a failed save can turn the card to "cannot be read", and a poll can miss the payment's row. */
    @Test fun `the editor is drawn by the screen, under no condition of the card or the row`() {
        val detail = gate("ui/wallet/TransactionDetailScreen.kt")
        val editor = detail.calls("NoteEditor").singleOrNull()
        assertTrue("the screen does not draw the editor", editor != null)
        assertTrue("drawn after the return for a missing row", editor!!.range.first < detail.code.indexOf("if (tx == null)"))
        assertEquals(listOf(listOf("txid", "it")), detail.calls("viewModel.savePaymentNote").map { it.arguments })
        val card = gate("ui/wallet/PaymentNote.kt")
        assertTrue("the card draws an editor of its own", card.calls("NoteEditor").none { !card.code.substring(0, it.range.first).trimEnd().endsWith("fun") })
        assertFalse("editing" in card.code)
    }

    @Test fun `what is saved as no note is said to delete, and is offered only where there is one`() {
        for (nothing in listOf("", " \n", "\u200D", "\u200B\u202E", "\uFE0F ")) {
            val there = editing().apply { type(nothing) }
            assertTrue("U+%04X: deletes without saying so".format(nothing.firstOrNull()?.code ?: 0), there.deletes && there.canSave)
            val none = editing("").apply { type(nothing) }
            assertFalse(none.deletes || none.canSave)
        }
        val e = editing().apply { type("x\u200D") }
        assertTrue(e.canSave && !e.deletes)
    }

    @Test fun `every confirmation of a wipe or a removal says the notes go too`() {
        fun said(path: String) = gate(path).calls("stringResource").count { it.arguments == listOf("R.string.notes_erased_with_wallet") }
        assertEquals("the wipe, and turning on wipe-after-N", 2, said("ui/settings/SecuritySettingsScreen.kt"))
        assertEquals(1, said("ui/wallets/RemoveWalletDialog.kt"))
    }

    @Test fun `what is typed is not put in the saved instance state`() {
        val code = gate("ui/wallet/PaymentNote.kt").code
        assertTrue("cannot see the editor", "NoteEditor" in code)
        assertFalse("rememberSaveable" in code)
    }
}
