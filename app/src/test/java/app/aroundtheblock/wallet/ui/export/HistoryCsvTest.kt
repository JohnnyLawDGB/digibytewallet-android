package app.aroundtheblock.wallet.ui.export

import app.aroundtheblock.wallet.core.TransactionRows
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigDecimal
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
    private fun line(tx: TransactionEntity, d: RowDetails = dgb, name: String = "", note: String = "", change: Long? = 0) = HistoryCsv.line(tx, change, d, name, note)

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
        assertEquals("date_utc,type,amount_dgb,fee_dgb,wallet_change_dgb,digidollar,asset_id,asset_amount,address,name,note,txid,confirmations", HistoryCsv.HEADER)
        assertEquals("\uFEFF", HistoryCsv.BOM)
        val rows = read(HistoryCsv.HEADER + "\r\n" + line(tx(-1, to = address), name = "Ana, \"A\"", note = "one\ntwo"))
        assertEquals(rows[0].size, rows[1].size)
        assertEquals(listOf("Ana, \"A\"", "one\ntwo", txid, "7"), rows[1].drop(9))
    }

    @Test fun `a row of each kind`() {
        assertEquals("2026-12-31T14:05:00Z,sent,-12.50000000,0.00022500,-12.50022500,,,,$address,Ana,rent,$txid,7", line(tx(-1_250_000_000, to = address), name = "Ana", note = "rent", change = -1_250_022_500))
        assertEquals("2026-12-31T14:05:00Z,received,0.00000001,unknown,unknown,,,,,,,$txid,0", line(tx(1, fee = TransactionEntity.FEE_UNKNOWN, confirmations = 0), change = null))
        fun cells(t: TransactionEntity, d: RowDetails) = line(t, d).split(",").let { listOf(it[1], it[5], it[6], it[7]) }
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
        fun cells(d: RowDetails) = line(tx(-600), d).split(",").let { listOf(it[1], it[5], it[6], it[7]) }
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
            for (column in listOf(6, 8, 9, 10)) assertEquals("'$evil", row[column])
        }
        assertEquals("a=b", HistoryCsv.text("a=b"))
        // The figures are the app's own, and a sent one starts with a minus.
        assertTrue(line(tx(-1)).contains(",-0.00000001,"))
    }

    @Test fun `a semicolon or a tab puts a cell in quotes`() {
        for (note in listOf("a;b", "a\tb")) assertEquals("\"$note\"", HistoryCsv.text(note))
    }

    /**
     * A small wallet's life as the core reports it (BRTxRows.h): each transaction spends coins of the wallet and makes some,
     * and its amount follows its rule. What is left unspent is the balance, which the column must add up to.
     */
    @Test fun `the wallet's change adds up to the balance over rows of every kind, and the amount does not`() {
        val coins = HashMap<String, Long>()
        val rows = mutableListOf<List<String>>()
        fun move(spends: List<String>, makes: Map<String, Long>, toOthers: Long, details: RowDetails = dgb, feeKnown: Boolean = true, confirmed: Boolean = true) {
            val sent = spends.sumOf { coins.getValue(it) }
            val received = makes.values.sum()
            val rule = when { details.kind == TxKind.DIGIDOLLAR -> 2; sent > 0 && toOthers > 0 -> 1; else -> 0 }
            val amount = if (rule == 1) -toOthers else received - sent
            val fee = if (feeKnown) (sent - received - toOthers).toString() else "18446744073709551615"
            val row = TransactionRows.parseLine("$txid|$amount|$fee|${if (confirmed) 100 else Int.MAX_VALUE}|$at|$sent|$received|$rule")!!
            rows += read(HistoryCsv.line(TransactionRows.entity(row, 200, null), TransactionRows.walletChange(row), details, "", "")).single()
            if (confirmed) { spends.forEach(coins::remove); coins += makes }
        }
        move(emptyList(), mapOf("a" to 5_000_000_000), 0, feeKnown = false)                     // received
        move(listOf("a"), mapOf("b" to 3_999_977_500), 1_000_000_000)                           // sent, with change
        move(listOf("b"), mapOf("c" to 1_000_000_000, "d" to 2_999_955_000), 0)                 // to itself
        move(listOf("c"), mapOf("e" to 899_000_000), 100_000_000, dd(Kind.MINTED))              // collateral locked away
        move(listOf("e"), mapOf("f" to 889_000_000), 0, dd(Kind.SENT))
        move(emptyList(), mapOf("g" to 0), 0, dd(Kind.RECEIVED), feeKnown = false)
        move(listOf("f", "g"), mapOf("h" to 879_000_000), 0, dd(Kind.SELF_TRANSFER))
        move(emptyList(), mapOf("i" to 600), 0, asset(3, 0), feeKnown = false)
        move(listOf("i", "d"), mapOf("j" to 600, "k" to 2_999_900_000), 600, asset(1, 0))
        move(listOf("k"), mapOf("l" to 1_999_000_000), 1_000_000_000, confirmed = false)        // never confirmed: no part of it
        val confirmed = rows.filter { it[12] != "0" }
        assertEquals(rows.size - 1, confirmed.size)
        val balance = BigDecimal.valueOf(coins.values.sum(), 8)
        assertEquals(balance, confirmed.sumOf { BigDecimal(it[4]) })
        assertNotEquals("the amounts add up too, so this shows nothing", balance, confirmed.sumOf { BigDecimal(it[2]) })
    }

    @Test fun `a change that cannot be subtracted is unknown`() {
        fun change(sent: String, received: String) = TransactionRows.walletChange(TransactionRows.parseLine("$txid|0|0|100|$at|$sent|$received|0")!!)
        assertNull(change("18446744073709551615", "1"))
        assertNull(change("1", "9223372036854775808"))
        assertEquals(-Long.MAX_VALUE, change("9223372036854775807", "0"))
        assertEquals("unknown", line(tx(-1), change = change("18446744073709551615", "1")).split(",")[4])
    }

    /** A wallet restored with too late a date: 100 sent with 40 change, and the coin spent was never downloaded. */
    @Test fun `a send whose coins the wallet does not know is no gain`() {
        fun change(fee: String, rule: Int) = TransactionRows.walletChange(TransactionRows.parseLine("$txid|-10000000000|$fee|100|$at|0|4000000000|$rule")!!)
        assertNull(change("18446744073709551615", 1))
        assertEquals("a fee that is known means every coin is", 4_000_000_000L, change("22500", 1))
        // To oneself, 60 of it known and 40 not: the wallet lost the fee, it did not gain 39.
        val toSelf = TransactionRows.parseLine("$txid|3900000000|18446744073709551615|100|$at|6000000000|9900000000|0")!!
        assertNull(TransactionRows.walletChange(toSelf))
        assertEquals(-100_000_000L, TransactionRows.walletChange(toSelf.copy(fee = 100_000_000uL, sent = 10_000_000_000uL)))
        assertEquals("a received payment has no known fee either", 4_000_000_000L, change("18446744073709551615", 0))
    }

    @Test fun `several assets have no one id and no amount`() {
        val both = RowDetails(TxKind.DIGIASSET, assetAmount = AssetTxAmount(7, 0, "CHANG", "Chang", "La1"), assetScaleKnown = true, severalAssets = true)
        assertEquals(listOf("asset_sent", "", "", "unknown"), line(tx(-600), both).split(",").let { listOf(it[1], it[5], it[6], it[7]) })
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
        val made = read(file)[1].let { listOf(it[6], it[8], it[9], it[10]) } + cells(file, ';') + cells(file, '\t')
        // Stronger than what the readers make of it: also with the spaces and quotes a reader may drop.
        for (cell in made) assertFalse("<$text> makes a cell <$cell>", cell.trimStart(' ', '"', '\u00A0').firstOrNull()?.let { it in formula } ?: false)
    }

    @Test fun `no reader makes a cell that starts as a formula, whatever it splits on`() {
        for (f in listOf("=1+1", "+1", "-1", "@SUM(A1)", "\uFF1D1")) for (split in listOf(";", "\t", "\n", "\r", "\r\n")) {
            for (between in listOf("", " ", "\"", " \" \"", "\u00A0")) assertNoFormula("x$split$between$f;y")
        }
        assertEquals("\"a;'=1;b-c\"", HistoryCsv.text("a;=1;b-c"))
        // What joins or shapes characters shows nothing, and a reader may drop it.
        for (unseen in listOf("\u200D", "\u200C", "\uFEFF \u200D")) {
            assertEquals("$unseen'=1", HistoryCsv.text("$unseen=1"))
            assertEquals("\"a;$unseen'=1\"", HistoryCsv.text("a;$unseen=1"))
        }
        val random = java.util.Random(417)
        val signs = "=+-@;\t\r\n \"',a\uFF1D"
        repeat(50_000) { assertNoFormula(String(CharArray(1 + random.nextInt(9)) { signs[random.nextInt(signs.length)] })) }
    }

    @Test fun `quotes, commas and line breaks stay inside their cell`() {
        for (note in listOf("a,b", "say \"hi\"", "one\ntwo", "one\r\ntwo", "\"", "=\"x\"\n,", "नमस्ते 👨‍👩‍👧")) {
            val row = read(line(tx(-1), note = note) + "\r\n" + line(tx(-2)))
            assertEquals(2, row.size)
            assertEquals(if (note.startsWith("=")) "'$note" else note, row[0][10])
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
