package app.aroundtheblock.wallet.core.asset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [feeCoinParentMayCredit] answers the shared vectors the core's BRAssetFeeCoinParentFact answers
 * (native/src/test/host/asset_send_dgb_change_kat, case fee_parent_vectors): one file, read by both,
 * so the Kotlin that decides on Android and the core cannot drift apart.
 */
class FeeCoinParentVectorsTest {

    private val file = listOf(
        File("../native/src/test/host/asset_send_dgb_change_kat/fee_parent_vectors.txt"),
        File("native/src/test/host/asset_send_dgb_change_kat/fee_parent_vectors.txt"),
    ).first { it.isFile }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test fun kotlin_answers_every_shared_vector_as_the_core_does() {
        var count = 0
        val wrong = mutableListOf<String>()
        for (line in file.readLines()) {
            if (line.isBlank() || line.startsWith("#")) continue
            val (name, version, outs, vout, want) = line.split("|")
            val scripts = outs.split(",").map(::hex)
            val amounts = scripts.map { if (it.isNotEmpty() && (it[0].toInt() and 0xFF) == 0x6a) 0L else 600L }
            val got = feeCoinParentMayCredit(
                scripts, version.toLong(16).toInt(), vout.toInt(), DigiAssetCarrierRule.TxShape.of(1, amounts),
            )
            val expected = want == "YES"
            if (got != expected) wrong += "$name: got $got, want $want"
            count++
        }
        assertTrue("only $count vectors", count >= 26)
        assertEquals(emptyList<String>(), wrong)
    }
}
