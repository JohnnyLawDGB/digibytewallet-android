package app.aroundtheblock.wallet.core.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PR 343 final review: `heldTransactionHeight` answered -1 for three different states (no wallet, not one of the
 * wallet's own, held but invalid now) and every reader took -1 as "the wallet does not have this send". The three
 * are told apart now; this pins the one reading of them. Only "not held" proves the wallet is free of a send.
 */
class HeldTxTest {

    @Test fun `each answer is its own state`() {
        assertEquals(HeldTx.State.VALID, HeldTx.stateOf(0L))            // held, valid, no height yet
        assertEquals(HeldTx.State.VALID, HeldTx.stateOf(24_000_000L))
        assertEquals(HeldTx.State.NOT_HELD, HeldTx.stateOf(HeldTx.NOT_HELD))
        assertEquals(HeldTx.State.INVALID, HeldTx.stateOf(HeldTx.INVALID))
        assertEquals(HeldTx.State.UNKNOWN, HeldTx.stateOf(HeldTx.UNKNOWN))
        assertEquals("the three are distinct", 3, setOf(HeldTx.NOT_HELD, HeldTx.INVALID, HeldTx.UNKNOWN).size)
    }

    @Test fun `a number this build does not know is unknown, never not held`() {
        for (answer in listOf(-4L, -100L, Long.MIN_VALUE)) {
            assertEquals(HeldTx.State.UNKNOWN, HeldTx.stateOf(answer))
            assertFalse("$answer must not prove the send absent", HeldTx.provenAbsent(answer))
            assertTrue(HeldTx.mayHold(answer))
        }
    }

    @Test fun `only not held proves the wallet does not have the send`() {
        assertTrue(HeldTx.provenAbsent(HeldTx.NOT_HELD))
        assertFalse("held as invalid: still in the wallet and in what it saves", HeldTx.provenAbsent(HeldTx.INVALID))
        assertFalse("no wallet to ask", HeldTx.provenAbsent(HeldTx.UNKNOWN))
        assertFalse(HeldTx.provenAbsent(0L))
        assertFalse(HeldTx.mayHold(HeldTx.NOT_HELD))
        assertTrue(HeldTx.mayHold(HeldTx.INVALID))
        assertTrue(HeldTx.mayHold(HeldTx.UNKNOWN))
        assertTrue(HeldTx.mayHold(5L))
    }

    @Test fun `held as the wallet's own covers valid and invalid, and only valid may be published`() {
        assertTrue(HeldTx.heldAsOwn(0L))
        assertTrue(HeldTx.heldAsOwn(HeldTx.INVALID))
        assertFalse(HeldTx.heldAsOwn(HeldTx.NOT_HELD))
        assertFalse(HeldTx.heldAsOwn(HeldTx.UNKNOWN))
        assertTrue(HeldTx.heldValid(0L))
        assertTrue(HeldTx.heldValid(7L))
        assertFalse(HeldTx.heldValid(HeldTx.INVALID))
        assertFalse(HeldTx.heldValid(HeldTx.NOT_HELD))
        assertFalse(HeldTx.heldValid(HeldTx.UNKNOWN))
    }

    @Test fun `a read that throws is unknown`() {
        assertEquals(HeldTx.State.UNKNOWN, HeldTx.state { throw IllegalStateException("x") })
        assertEquals(HeldTx.State.UNKNOWN, HeldTx.state { throw UnsatisfiedLinkError("x") })
        assertEquals(HeldTx.State.INVALID, HeldTx.state { HeldTx.INVALID })
    }

    /**
     * The production readers go through [HeldTx], never a comparison of their own: `>= 0` read "held as invalid"
     * and "no wallet" as "not held". The native library cannot load on a host JVM, so the bridges are held by
     * their source.
     */
    @Test fun `no production reader compares the native's answer by hand`() {
        val root = java.io.File("..")
        val readers = listOf("core/src/main/java", "app/src/main/java").flatMap { dir ->
            java.io.File(root, dir).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }
        assertTrue("the sources were found", readers.size > 100)
        val byHand = Regex("""heldTransactionHeight\([^)]*\)\s*(>=|<=|==|!=|<|>)""")
        val offenders = readers.filter { byHand.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals("heldTransactionHeight compared by hand (use HeldTx): $offenders", emptyList<String>(), offenders)

        val order = java.io.File("src/main/java/app/aroundtheblock/wallet/core/send/SendOrder.kt").readText()
        assertTrue("the take-back's proof is HeldTx.mayHold",
            order.contains("override fun mayHold(txid: String): Boolean = HeldTx.mayHold(NativeBridge.heldTransactionHeight(txid))"))
        assertTrue("the sweep publishes only a send held as valid",
            order.contains("override fun holdsValid(txid: String): Boolean = HeldTx.heldValid(NativeBridge.heldTransactionHeight(txid))"))
        val persister = java.io.File("src/main/java/app/aroundtheblock/wallet/core/WalletTxPersister.kt").readText()
        assertTrue("a rolled-back mark is settled only on \"not held\"",
            persister.contains("app.aroundtheblock.wallet.core.send.HeldTx.mayHold(NativeBridge.heldTransactionHeight(txid))"))
    }
}
