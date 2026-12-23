package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.dandelion.StemResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PR 343 final review: the numbers the bridge's send natives answer with, and their Kotlin twins, are tied here,
 * in a test every CI run executes (a unit test: androidTest runs in no CI job). The C side is one header,
 * `native/src/main/jni/bridge/send_answers.h`, read as text; the host KAT `send_order_bridge_kat` drives the real
 * natives against the same macros. Before this, `STEM_GATE_REFUSED` could change to 0 with every suite green, and
 * Kotlin would then have read a gate refusal as "no stem peer" and flooded a refused send.
 */
class BridgeAnswerParityTest {

    private val header = File("../native/src/main/jni/bridge/send_answers.h")

    /** `#define NAME value` and `#define NAME (value)`, one per line. */
    private val defines: Map<String, Long> by lazy {
        assertTrue("send_answers.h not found at ${header.absolutePath}", header.isFile)
        Regex("""(?m)^#define\s+([A-Z_]+)\s+\(?(-?\d+)\)?\s*(/\*.*)?$""").findAll(header.readText())
            .associate { it.groupValues[1] to it.groupValues[2].toLong() }
    }

    private fun c(name: String): Long = defines[name] ?: throw AssertionError("send_answers.h does not define $name: $defines")

    @Test fun `registerSend's answers are the same numbers in C and in Kotlin`() {
        assertEquals(c("REGISTER_SEND_TAKEN"), SendOrder.HELD.toLong())
        assertEquals(c("REGISTER_SEND_GATE_REFUSED"), SendOrder.GATE_REFUSED.toLong())
        assertEquals(c("REGISTER_SEND_NOT_OWN"), SendOrder.NOT_OWN.toLong())
        assertEquals(c("REGISTER_SEND_HELD_ALREADY"), SendOrder.HELD_ALREADY.toLong())
        assertEquals(c("REGISTER_SEND_NOT_DONE"), SendOrder.NOT_DONE.toLong())
        val all = listOf(SendOrder.HELD, SendOrder.GATE_REFUSED, SendOrder.NOT_OWN, SendOrder.HELD_ALREADY, SendOrder.NOT_DONE)
        assertEquals("each answer is its own number", all.size, all.toSet().size)
    }

    @Test fun `heldTransactionHeight's three answers below zero are the same numbers in C and in Kotlin`() {
        assertEquals(c("HELD_HEIGHT_NOT_HELD"), HeldTx.NOT_HELD)
        assertEquals(c("HELD_HEIGHT_INVALID"), HeldTx.INVALID)
        assertEquals(c("HELD_HEIGHT_UNKNOWN"), HeldTx.UNKNOWN)
        for (v in listOf(HeldTx.NOT_HELD, HeldTx.INVALID, HeldTx.UNKNOWN)) assertTrue("$v must be below zero: 0 and up are heights", v < 0L)
    }

    @Test fun `the stem entry's gate refusal is the same number in C and in Kotlin, and not a stem result`() {
        assertEquals(c("STEM_GATE_REFUSED"), StemResult.GATE_REFUSED_FLAG.toLong())
        assertNotEquals("0 is \"flooded instead\" and the caller's own initial value", 0, StemResult.GATE_REFUSED_FLAG)
        assertNotEquals("1 is \"stemmed\"", 1, StemResult.GATE_REFUSED_FLAG)
    }

    @Test fun `strandedSendGroup's answers are the same numbers in C and in Kotlin`() {
        assertEquals(c("STRANDED_GROUP_ADDED"), StrandedGroup.ADDED.toLong())
        assertEquals(c("STRANDED_GROUP_ALREADY_THERE"), StrandedGroup.ALREADY_THERE.toLong())
        assertEquals(c("STRANDED_GROUP_DID_NOT_FIT"), StrandedGroup.DID_NOT_FIT.toLong())
        assertEquals(c("STRANDED_GROUP_EMPTY"), StrandedGroup.EMPTY.toLong())
        assertEquals(c("STRANDED_GROUP_UNLISTED"), StrandedGroup.UNLISTED.toLong())
        assertEquals(c("SERVER_HEIGHT_NOT_ASKED"), ReportedConfirmations.NOT_ASKED.toLong())
        assertEquals(c("SERVER_HEIGHT_REFUSED"), ReportedConfirmations.REFUSED.toLong())
        assertEquals(c("SERVER_HEIGHT_RECHECKING"), ReportedConfirmations.RECHECKING.toLong())
        assertEquals(c("SERVER_HEIGHT_TAKEN"), ReportedConfirmations.TAKEN.toLong())
        assertEquals(c("SERVER_HEIGHT_UNPROVABLE"), ReportedConfirmations.UNPROVABLE.toLong())
    }

    @Test fun `the header defines nothing this test does not tie`() {
        val tied = setOf(
            "REGISTER_SEND_TAKEN", "REGISTER_SEND_GATE_REFUSED", "REGISTER_SEND_NOT_OWN", "REGISTER_SEND_HELD_ALREADY",
            "REGISTER_SEND_NOT_DONE", "HELD_HEIGHT_NOT_HELD", "HELD_HEIGHT_INVALID", "HELD_HEIGHT_UNKNOWN", "STEM_GATE_REFUSED",
            "STRANDED_GROUP_ADDED", "STRANDED_GROUP_ALREADY_THERE", "STRANDED_GROUP_DID_NOT_FIT", "STRANDED_GROUP_EMPTY",
            "STRANDED_GROUP_UNLISTED",
            "SERVER_HEIGHT_NOT_ASKED", "SERVER_HEIGHT_REFUSED", "SERVER_HEIGHT_RECHECKING", "SERVER_HEIGHT_TAKEN", "SERVER_HEIGHT_UNPROVABLE",
        )
        assertEquals("a new answer in send_answers.h needs its Kotlin twin tied here", tied, defines.keys)
        val raw = Regex("""(?m)^#define\s+([A-Z_]+)\b""").findAll(header.readText()).map { it.groupValues[1] }.toSet() - "SEND_ANSWERS_H"
        assertEquals("a #define this test's parser did not read", tied, raw)
    }

    /** The bridge names its answers, never a bare number: a literal would escape this test. */
    @Test fun `the bridge answers by the header's names`() {
        val tx = File("../native/src/main/jni/bridge/jni_transaction.c").readText()
        val register = tx.substringAfter("\nNativeBridge_registerSend(").substringBefore("\n/* ---------- placeInFlightSend")
        assertTrue("registerSend was found", register.length > 500)
        assertTrue("registerSend sets or returns a bare number", Regex("""(answer\s*=|return)\s*-?\d+\s*;""").find(register) == null)
        for (name in listOf("REGISTER_SEND_TAKEN", "REGISTER_SEND_GATE_REFUSED", "REGISTER_SEND_NOT_OWN", "REGISTER_SEND_HELD_ALREADY", "REGISTER_SEND_NOT_DONE")) {
            assertTrue("registerSend does not answer $name", register.contains(name))
        }
        val held = tx.substringAfter("\nNativeBridge_heldTransactionHeight(").substringBefore("\n/* ---------- TX-QUEUE (PR 4, carried for PR 8")
        assertTrue("heldTransactionHeight was found", held.length > 300)
        assertTrue("heldTransactionHeight returns a bare negative number", Regex("""(r\s*=|return)\s*-\d+\s*;""").find(held) == null)
        for (name in listOf("HELD_HEIGHT_NOT_HELD", "HELD_HEIGHT_INVALID", "HELD_HEIGHT_UNKNOWN")) {
            assertTrue("heldTransactionHeight does not answer $name", held.contains(name))
        }
        assertEquals("STEM_GATE_REFUSED is defined once, in send_answers.h", 0, Regex("""#define\s+STEM_GATE_REFUSED""").findAll(tx).count())
    }
}
