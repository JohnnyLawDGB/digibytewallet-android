package app.aroundtheblock.wallet.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * RESTORE-DATE-QUARTERS: a quarter is a later scan floor than its year, so it must be exactly the
 * quarter's UTC start, never a future one, and never above the first checkpoint that is a week older.
 */
class RecoveryDateQuartersTest {

    private val farFuture = secs("2100-01-01T00:00:00Z")

    private fun secs(iso: String) = Instant.parse(iso).epochSecond
    private fun year(y: Int) = recoveryDateOptions.single { it.year == y }
    private fun quarters(y: Int, now: Long = farFuture) = recoveryQuarterOptions(year(y), now)

    @Test fun `each quarter starts at midnight UTC on Jan 1, Apr 1, Jul 1 and Oct 1`() {
        for (y in 2015..2026) {
            assertEquals(
                listOf("01", "04", "07", "10").map { secs("$y-$it-01T00:00:00Z") },
                quarters(y).map { it.timestamp },
            )
            assertEquals(listOf(1, 2, 3, 4), quarters(y).map { it.quarter })
        }
    }

    @Test fun `the first supported quarter is the genesis time, and the rest of 2014 are calendar quarters`() {
        assertEquals(
            listOf(1389388394L, secs("2014-04-01T00:00:00Z"), secs("2014-07-01T00:00:00Z"), secs("2014-10-01T00:00:00Z")),
            quarters(2014).map { it.timestamp },
        )
    }

    @Test fun `the first quarter starts exactly where the year does, and no quarter starts before it`() {
        for (y in recoveryDateOptions) {
            val q = recoveryQuarterOptions(y, farFuture)
            assertEquals(y.timestamp, q.first().timestamp)
            assertEquals(q.map { it.timestamp }.sorted().distinct(), q.map { it.timestamp })
        }
    }

    @Test fun `a quarter is offered from its first second, and not one second before`() {
        val oct = secs("2026-10-01T00:00:00Z")
        assertEquals(listOf(1, 2, 3), quarters(2026, oct - 1).map { it.quarter })
        assertEquals(listOf(1, 2, 3, 4), quarters(2026, oct).map { it.quarter })
        val jan = secs("2026-01-01T00:00:00Z")
        assertEquals(emptyList<Int>(), quarters(2026, jan - 1).map { it.quarter })
        assertEquals(listOf(1), quarters(2026, jan).map { it.quarter })
        assertEquals("a past year keeps all four", 4, quarters(2025, jan).size)
    }

    @Test fun `any moment inside an offered quarter is at or after its start`() {
        val offered = recoveryDateOptions.flatMap { recoveryQuarterOptions(it, farFuture) }.sortedBy { it.timestamp }
        assertEquals(13 * 4, offered.size)
        // One quarter's last second is one second before the next start: no gap and no overlap.
        for ((a, b) in offered.zipWithNext()) {
            assertTrue("${a.year} Q${a.quarter} and ${b.year} Q${b.quarter} are not adjacent quarters", b.timestamp - a.timestamp in 70L * 86_400..92L * 86_400)
        }
    }

    @Test fun `I don't remember has no quarters`() {
        val unsure = RecoveryDateOption(year = null, timestamp = 1389388394L, span = RecoveryDateOption.Span.FULL_RESCAN)
        assertTrue(recoveryQuarterOptions(unsure, farFuture).isEmpty())
    }

    /** No new checkpoints are needed. The floor rule itself is run by native's recovery_date_kat. */
    @Test fun `every offered quarter has a checkpoint at least a week before it`() {
        val text = File("../native/src/main/jni/digibytewallet-core/BRChainParams.h").readText()
        val table = text.substringAfter("BRMainNetCheckpoints[] = {").substringBefore("};")
        val times = Regex("""\{\s*\d+,\s*uint256\("[0-9a-f]{64}"\),\s*(\d+),""").findAll(table).map { it.groupValues[1].toLong() }.toList()
        assertTrue("scanner is blind: ${times.size} checkpoints read", times.size > 400)
        for (q in recoveryDateOptions.flatMap { recoveryQuarterOptions(it, farFuture) }) {
            if (q.timestamp == times.first()) continue // the genesis quarter starts at the first checkpoint itself
            assertTrue("${q.year} Q${q.quarter} has no checkpoint a week before it", times.any { it + 604_800 < q.timestamp })
        }
    }

    private val unsure = RecoveryDateOption(year = null, timestamp = 1389388394L, span = RecoveryDateOption.Span.FULL_RESCAN)

    /** How many controls the screen draws as selected. */
    private fun selectedControls(c: RecoveryDateChoice): Int =
        recoveryDateOptions.count { c.cardSelected(it) } +
            recoveryDateOptions.filter { c.isOpen(it) }
                .flatMap { listOf(it) + recoveryQuarterOptions(it, farFuture) }.count { c.partSelected(it) } +
            (if (c.selected == unsure) 1 else 0)

    @Test fun `exactly one control is selected after any sequence of presses`() {
        val presses: List<(RecoveryDateChoice) -> RecoveryDateChoice> = listOf(
            { it.pressYear(year(2026)) },
            { it.pressYear(year(2014)) },
            { it.pressUnsure(unsure) },
            // Rows exist only under the open year.
            { c -> c.openYear?.let { c.pressPart(quarters(it).first()) } ?: c },
            { c -> c.openYear?.let { c.pressPart(quarters(it).last()) } ?: c },
        )
        assertEquals(0, selectedControls(RecoveryDateChoice()))
        var states = setOf(RecoveryDateChoice())
        repeat(5) {
            states = states.flatMap { s -> presses.map { it(s) } }.toSet()
            for (s in states.filter { it.selected != null }) assertEquals("$s", 1, selectedControls(s))
        }
    }

    @Test fun `closing and reopening a year keeps the chosen quarter`() {
        val q2 = quarters(2025)[1]
        val chosen = RecoveryDateChoice().pressYear(year(2025)).pressPart(q2)
        val closed = chosen.pressYear(year(2025))
        assertEquals(q2, closed.selected)
        assertEquals(false, closed.isOpen(year(2025)))
        assertEquals(chosen, closed.pressYear(year(2025)))
    }

    @Test fun `opening a year chooses any time in it, and another year replaces it`() {
        val c = RecoveryDateChoice().pressYear(year(2025))
        assertEquals(year(2025), c.selected)
        assertEquals(year(2020), c.pressPart(quarters(2025)[2]).pressYear(year(2020)).selected)
        assertEquals(RecoveryDateChoice(unsure, null), c.pressUnsure(unsure))
    }

    /** One named click target per option: the radio is drawn only, and the row carries role and state. */
    @Test fun `each option is one selectable control and the year card says open or closed`() {
        val code = File("src/main/java/app/aroundtheblock/wallet/ui/onboarding/RecoveryDateScreen.kt").readText()
        val radios = Regex("""\bRadioButton\(\s*selected = \w+,\s*onClick = (\w+)""").findAll(code).map { it.groupValues[1] }.toList()
        assertEquals(listOf("null", "null"), radios)
        assertEquals("year card, row, I don't remember", 3, Regex("""selectable\(\s*selected = \w+,\s*role = Role\.RadioButton""").findAll(code).count())
        assertTrue(code.contains("if (isOpen) collapse { onClick(); true } else expand { onClick(); true }"))
    }

    /** The screen opens the quarters of the selected year only, and hands the chosen period's own timestamp on. */
    @Test fun `the screen passes the chosen option's timestamp and opens only the selected year`() {
        val code = File("src/main/java/app/aroundtheblock/wallet/ui/onboarding/RecoveryDateScreen.kt").readText()
        assertTrue(code.contains("(listOf(option) + recoveryQuarterOptions(option, nowSecs))"))
        assertTrue(code.contains("val isOpen = choice.isOpen(option)"))
        assertTrue(code.contains("val selectedOption = choice.selected"))
        assertTrue(code.contains("viewModel.setRecoveryAnswer(selectedOption?.timestamp ?: fullRescanOption.timestamp, fromOtherApp)"))
    }
}
