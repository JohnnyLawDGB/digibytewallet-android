package app.aroundtheblock.wallet.ui.export

import app.aroundtheblock.wallet.core.asset.AssetTxAmount
import app.aroundtheblock.wallet.core.db.entity.TransactionEntity
import app.aroundtheblock.wallet.core.model.DigiDollarEvent
import app.aroundtheblock.wallet.core.model.DigiDollarEvent.Kind
import app.aroundtheblock.wallet.ui.components.TxKind
import app.aroundtheblock.wallet.ui.wallet.ActivityRowReads
import app.aroundtheblock.wallet.ui.wallet.RowDetails
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.TimeZone

/** The CSV's cells (design 2026-12-31, section "CSV"), the contract iOS shares. */
class HistoryCsvTest {

    private val locale = Locale.getDefault()
    private val zone = TimeZone.getDefault()
    @After fun restore() { Locale.setDefault(locale); TimeZone.setDefault(zone) }

    private val txid = "ab".repeat(32)
    private val address = "dgb1q" + "a".repeat(38)
    private val at = Instant.parse("2026-12-31T14:05:00Z").epochSecond
    private val dgb = RowDetails(TxKind.DGB)

    private fun tx(amount: Long, fee: Long = 22_500, to: String = "", confirmations: Int = 7) = TransactionEntity(
        txid = txid, amount = amount, fee = fee, blockHeight = 1, timestamp = at, toAddress = to, fromAddress = "", confirmations = confirmations,
    )
    private fun dd(kind: Kind?, cents: Long = 1_234) = RowDetails(TxKind.DIGIDOLLAR, ddEvent = kind?.let { DigiDollarEvent(it, cents, 0) })
    private fun asset(units: Long, decimals: Int, id: String? = "La1", known: Boolean = true) =
        RowDetails(TxKind.DIGIASSET, assetAmount = AssetTxAmount(units, decimals, "CHANG", "Chang", id), assetScaleKnown = known)
    private fun line(tx: TransactionEntity, d: RowDetails = dgb, name: String = "", note: String = "") = HistoryCsv.line(tx, d, name, note)

    /** What an RFC 4180 reader makes of [csv]. */
    private fun read(csv: String): List<List<String>> {
        val rows = mutableListOf<List<String>>(); var row = mutableListOf<String>(); val cell = StringBuilder(); var quoted = false; var i = 0
        while (i < csv.length) {
            val c = csv[i++]
            when {
                quoted && c == '"' && csv.getOrNull(i) == '"' -> { cell.append('"'); i++ }
                c == '"' -> quoted = !quoted
                quoted -> cell.append(c)
                c == ',' -> { row += cell.toString(); cell.clear() }
                c == '\r' && csv.getOrNull(i) == '\n' -> { i++; row += cell.toString(); cell.clear(); rows += row; row = mutableListOf() }
                else -> cell.append(c)
            }
        }
        assertFalse("a quote is left open", quoted)
        if (cell.isNotEmpty() || row.isNotEmpty()) rows += (row + cell.toString())
        return rows
    }

    @Test fun `the columns are the contract's`() {
        assertEquals("date_utc,type,amount_dgb,fee_dgb,digidollar,asset_id,asset_amount,address,name,note,txid,confirmations", HistoryCsv.HEADER)
        assertEquals("\uFEFF", HistoryCsv.BOM)
        val rows = read(HistoryCsv.HEADER + "\r\n" + line(tx(-1, to = address), name = "Ana, \"A\"", note = "one\ntwo"))
        assertEquals(rows[0].size, rows[1].size)
        assertEquals(listOf("Ana, \"A\"", "one\ntwo", txid, "7"), rows[1].drop(8))
    }

    @Test fun `a row of each kind`() {
        assertEquals("2026-12-31T14:05:00Z,sent,-12.50000000,0.00022500,,,,$address,Ana,rent,$txid,7", line(tx(-1_250_000_000, to = address), name = "Ana", note = "rent"))
        assertEquals("2026-12-31T14:05:00Z,received,0.00000001,unknown,,,,,,,$txid,0", line(tx(1, fee = TransactionEntity.FEE_UNKNOWN, confirmations = 0)))
        fun cells(t: TransactionEntity, d: RowDetails) = line(t, d).split(",").let { listOf(it[1], it[4], it[5], it[6]) }
        // The sign of its DGB says the opposite of what a mint or a redemption did.
        assertEquals(listOf("digidollar_minted", "12.34", "", ""), cells(tx(-100), dd(Kind.MINTED)))
        assertEquals(listOf("digidollar_redeemed", "-12.34", "", ""), cells(tx(100), dd(Kind.REDEEMED)))
        assertEquals(listOf("digidollar_sent", "-12.34", "", ""), cells(tx(-100), dd(Kind.SENT)))
        assertEquals(listOf("digidollar_received", "12.34", "", ""), cells(tx(100), dd(Kind.RECEIVED)))
        assertEquals(listOf("digidollar_to_self", "12.34", "", ""), cells(tx(-100), dd(Kind.SELF_TRANSFER)))
        assertEquals(listOf("asset_sent", "", "La1", "-50.00"), cells(tx(-600), asset(5_000, 2)))
        assertEquals(listOf("asset_received", "", "La1", "3"), cells(tx(600), asset(3, 0)))
    }

    @Test fun `what the wallet does not know is said, never a figure`() {
        fun cells(d: RowDetails) = line(tx(-600), d).split(",").let { listOf(it[1], it[4], it[5], it[6]) }
        assertEquals(listOf("digidollar", "unknown", "", ""), cells(dd(null)))
        assertEquals(listOf("digidollar_sent", "unknown", "", ""), cells(dd(Kind.SENT, cents = 0)))
        assertEquals(listOf("asset_sent", "", "unknown", "unknown"), cells(RowDetails(TxKind.DIGIASSET)))
        assertEquals(listOf("asset_sent", "", "La1", "unknown"), cells(asset(5_000, 0, known = false)))
        // A row of decimals with no proof reads 0 before the asset is known.
        assertEquals(listOf(false, true, true, false), listOf(0 to null, 2 to null, 0 to 0, 0 to 2).map { (shown, proven) -> ActivityRowReads.scaleKnown(shown, proven) })
    }

    @Test fun `a text cell a spreadsheet would run as a formula does not start as one`() {
        for (c in listOf("=", "+", "-", "@", "\t", "\r", "\uFF1D", "\uFF0B", "\uFF0D", "\uFF20")) {
            val evil = c + "HYPERLINK(\"http://x\",\"y\")"
            val row = read(line(tx(-1, to = evil), asset(1, 0, id = evil), name = evil, note = evil)).single()
            for (column in listOf(5, 7, 8, 9)) assertEquals("'$evil", row[column])
        }
        assertEquals("a=b", HistoryCsv.text("a=b"))
        // The figures are the app's own, and a sent one starts with a minus.
        assertTrue(line(tx(-1)).contains(",-0.00000001,"))
    }

    /**
     * The first characters of every cell a reader makes of [text] that splits on [separator]: one that knows no quotes, one
     * for which a quote counts only where a cell begins, and one that takes a quote anywhere.
     */
    private fun cells(text: String, separator: Char): List<String> = (0..2).flatMap { quotes ->
        val out = mutableListOf<String>(); val cell = StringBuilder(); var quoted = false; var i = 0
        while (i < text.length) {
            val c = text[i++]
            when {
                quotes > 0 && quoted && c == '"' && text.getOrNull(i) == '"' -> { cell.append('"'); i++ }
                quotes > 0 && c == '"' && (quoted || quotes == 2 || cell.isBlank()) -> quoted = !quoted
                !quoted && (c == separator || c == '\n' || c == '\r') -> { out += cell.toString(); cell.clear() }
                else -> cell.append(c)
            }
        }
        out + cell.toString()
    }

    private fun assertNoFormula(text: String) {
        val formula = "=+-@\uFF1D\uFF0B\uFF0D\uFF20"
        val file = HistoryCsv.HEADER + "\r\n" + line(tx(-1, to = text), asset(5, 0, id = text), name = text, note = text) + "\r\n" + line(tx(-2)) + "\r\n"
        val made = read(file)[1].let { listOf(it[5], it[7], it[8], it[9]) } + cells(file, ';') + cells(file, '\t')
        // Stronger than what the readers make of it: also with the spaces and quotes a reader may drop.
        for (cell in made) assertFalse("<$text> makes a cell <$cell>", cell.trimStart(' ', '"', '\u00A0').firstOrNull()?.let { it in formula } ?: false)
    }

    @Test fun `no reader makes a cell that starts as a formula, whatever it splits on`() {
        for (f in listOf("=1+1", "+1", "-1", "@SUM(A1)", "\uFF1D1")) for (split in listOf(";", "\t", "\n", "\r", "\r\n")) {
            for (between in listOf("", " ", "\"", " \" \"", "\u00A0")) assertNoFormula("x$split$between$f;y")
        }
        assertEquals("a;'=1;b-c", HistoryCsv.text("a;=1;b-c"))
        val random = java.util.Random(417)
        val signs = "=+-@;\t\r\n \"',a\uFF1D"
        repeat(50_000) { assertNoFormula(String(CharArray(1 + random.nextInt(9)) { signs[random.nextInt(signs.length)] })) }
    }

    @Test fun `quotes, commas and line breaks stay inside their cell`() {
        for (note in listOf("a,b", "say \"hi\"", "one\ntwo", "one\r\ntwo", "\"", "=\"x\"\n,", "नमस्ते 👨‍👩‍👧")) {
            val row = read(line(tx(-1), note = note) + "\r\n" + line(tx(-2)))
            assertEquals(2, row.size)
            assertEquals(if (note.startsWith("=")) "'$note" else note, row[0][9])
        }
    }

    @Test fun `the file is the same in every language and time zone`() {
        val rows = { listOf(line(tx(-123_456_789_012)), line(tx(5), dd(Kind.SENT, 1_234_567)), line(tx(-600), asset(1_234_567, 2)), HistoryCsv.fileName(Instant.ofEpochSecond(at))) }
        Locale.setDefault(Locale.ROOT); TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val plain = rows()
        assertTrue(plain[0].contains(",-1234.56789012,"))
        assertEquals("holdfast-history-2026-12-31.csv", plain[3])
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"))
        val tags = app.aroundtheblock.wallet.core.locale.AppLocale.SUPPORTED.map { it.tag }
        assertEquals(13, tags.size)
        // The last three write their own digits by default.
        for (tag in tags + listOf("hi-IN-u-nu-deva", "ar-EG", "fa-IR")) {
            Locale.setDefault(Locale.forLanguageTag(tag))
            assertEquals(tag, plain, rows())
        }
    }

    @Test fun `no amount goes through a floating point figure`() {
        assertTrue(line(tx(Long.MIN_VALUE)).contains(",-92233720368.54775808,"))
        assertTrue(line(tx(2_100_000_000_000_000_001)).contains(",21000000000.00000001,"))
        val source = File("src/main/java/app/aroundtheblock/wallet/ui/export/HistoryCsv.kt").readText()
        for (banned in listOf("toDouble", "100_000_000.0", "NumberFormat", "String.format", ".format(", "SimpleDateFormat")) assertFalse(banned, banned in source)
    }
}
