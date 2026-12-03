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

    /** The screen opens the quarters of the selected year only, and hands the chosen period's own timestamp on. */
    @Test fun `the screen passes the chosen option's timestamp and opens only the selected year`() {
        val code = File("src/main/java/app/aroundtheblock/wallet/ui/onboarding/RecoveryDateScreen.kt").readText()
        assertTrue(code.contains("(listOf(option) + recoveryQuarterOptions(option, nowSecs))"))
        assertTrue(code.contains("val isSelected = selectedOption?.year == option.year"))
        assertTrue(code.contains("val ts = selectedOption?.timestamp ?: fullRescan.timestamp"))
    }
}
