package app.aroundtheblock.wallet.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PR 343 final review: the C table (`BRPublishOutcome.h`) and its Kotlin mirror ([PublishOutcome.of]) were
 * compared only by `PublishOutcomeParityTest`, an instrumented test, and androidTest runs in no CI job. So the
 * send gate's row (a refusal is not sent, never retried by itself, not terminal) could drift on either side with
 * CI green.
 *
 * The C table is written down in `native/src/test/host/publish_outcome_kat/outcome_rows.txt`. The host KAT
 * `publish_outcome_kat` prints the rows from the header and fails when the file differs; this test holds the
 * Kotlin table to the same file. Both run in CI, so a change to one table alone fails one of them.
 */
class PublishOutcomeRowsParityTest {

    private data class Row(val name: String, val errno: Int, val kind: Int, val retry: Boolean, val terminal: Boolean)

    private val rows: List<Row> by lazy {
        val f = File("../native/src/test/host/publish_outcome_kat/outcome_rows.txt")
        assertTrue("outcome_rows.txt not found at ${f.absolutePath}", f.isFile)
        f.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
            val p = line.trim().split(Regex("\\s+"))
            assertEquals("a row is five fields: $line", 5, p.size)
            Row(p[0], p[1].toInt(), p[2].toInt(), p[3] == "1", p[4] == "1")
        }
    }

    /** C `BRPublishKind` -> the Kotlin kind it must equal. */
    private val kindByNumber = mapOf(
        0 to PublishOutcome.Kind.ACCEPTED,
        1 to PublishOutcome.Kind.REJECTED,
        2 to PublishOutcome.Kind.NOT_DELIVERED,
        3 to PublishOutcome.Kind.UNCONFIRMED_DELIVERY,
        4 to PublishOutcome.Kind.GATE_REFUSED,
    )

    /** The errno Kotlin hardcodes for each named row (Linux values, which are Android's). */
    private val kotlinErrno = mapOf(
        "ACCEPTED" to 0,
        "EINVAL" to PublishOutcome.EINVAL,
        "ENOTCONN" to PublishOutcome.ENOTCONN,
        "ETIMEDOUT" to PublishOutcome.ETIMEDOUT,
        "GATE" to PublishOutcome.EPERM,
        "ECANCELED" to PublishOutcome.ECANCELED,
        "OTHER" to 999,
    )

    @Test fun `every row of the C table is the Kotlin table's`() {
        assertEquals("the rows this test knows", kotlinErrno.keys, rows.map { it.name }.toSet())
        for (r in rows) {
            assertEquals("Kotlin's errno for ${r.name} is not the platform's", r.errno, kotlinErrno.getValue(r.name))
            val k = PublishOutcome.of(r.errno)
            assertEquals("kind of ${r.name}", kindByNumber.getValue(r.kind), k.kind)
            assertEquals("shouldRetry of ${r.name}", r.retry, k.shouldRetry)
            assertEquals("isTerminal of ${r.name}", r.terminal, k.isTerminal)
        }
    }

    @Test fun `every Kotlin kind has a C number`() {
        assertEquals(PublishOutcome.Kind.values().toSet(), kindByNumber.values.toSet())
    }

    @Test fun `the send gate's refusal has its own row - not sent, never retried by itself, not terminal`() {
        val gate = rows.single { it.name == "GATE" }
        assertEquals(4, gate.kind)
        assertFalse(gate.retry)
        assertFalse(gate.terminal)
        val k = PublishOutcome.of(PublishOutcome.EPERM)
        assertEquals(PublishOutcome.Kind.GATE_REFUSED, k.kind)
        assertFalse(k.shouldRetry)
        assertFalse(k.isTerminal)
        assertFalse(k.userVisiblySent)
    }
}
