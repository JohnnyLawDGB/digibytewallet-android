package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.core.records.UserRecords
import app.aroundtheblock.wallet.core.records.UserRecordsStore.Read
import app.aroundtheblock.wallet.ui.KotlinSourceGate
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
        assertEquals(listOf(listOf("it")), typed.map { it.arguments })
        assertEquals("a".repeat(200), UserRecords.cutToNote("a".repeat(201)))
    }

    private fun gate(path: String) = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/$path").readText())

    @Test fun `the detail screen shows and saves the note of the payment it shows, and the row its own`() {
        val detail = gate("ui/wallet/TransactionDetailScreen.kt")
        assertEquals(listOf(listOf("userRecords", "tx.txid")), detail.calls("NoteCard.of").map { it.arguments })
        assertEquals(listOf(listOf("tx.txid", "it")), detail.calls("viewModel.savePaymentNote").map { it.arguments })
        assertEquals(1, detail.calls("viewModel.refreshUserRecords").size)
        assertEquals("noteLine(userRecords, tx.txid)", gate("ui/wallet/WalletScreen.kt").calls("TransactionItem").single().named["note"])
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
