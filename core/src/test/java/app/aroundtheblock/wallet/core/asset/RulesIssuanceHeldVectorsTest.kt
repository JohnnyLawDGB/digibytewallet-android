package app.aroundtheblock.wallet.core.asset

import app.aroundtheblock.wallet.core.model.AssetOperation
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-2026-12-04-A: outputs of a DigiAsset issuance whose rules this wallet cannot read are held as
 * asset outputs, never spent as plain DGB. Invariant: the wallet never spends, as a plain or fee coin,
 * an output that DigiAsset Core may credit with units.
 *
 * Reads the core submodule's `vectors/rules-issuance-held/vectors.txt`, which the host KAT
 * `asset_rules_issuance_held_kat` holds the C readers (BRTxOutputIsAsset, BRAssetTargetsOutput,
 * BRAssetRowCarrierOf, BRAssetMaxDeliverable) and the wallet's plain coins to. Here:
 *  - [AssetTxQuantity.targetsOutput], with the units that came in unknown, which every hold
 *    (detection's [AssetManager.protectTargetedOutputs], the pre-spend pass and the startup replay)
 *    asks;
 *  - [AssetManager.protectTargetedOutputs] itself registers every held output;
 *  - for an issuance with rules, [AssetCreditRules]: no output provably holds nothing (each is
 *    Unknown, counted for nothing until the indexer answers) and the indexer's count is bounded by
 *    the amount issued.
 */
class RulesIssuanceHeldVectorsTest {

    private class Vector(val name: String, val payload: ByteArray, val outputs: String)

    private val vectors: List<Vector> by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        var file: File? = null
        while (dir != null && file == null) {
            val f = File(dir, "native/src/main/jni/digibytewallet-core/vectors/rules-issuance-held/vectors.txt")
            if (f.isFile) file = f
            dir = dir.parentFile
        }
        checkNotNull(file) { "vectors/rules-issuance-held/vectors.txt not found: is the core submodule checked out?" }
        file.readLines().mapNotNull { line ->
            val f = line.trim().split(' ')
            if (f.size != 4 || f[0] != "v") null else Vector(f[1], hex(f[2]), f[3])
        }
    }

    private fun hex(h: String) = ByteArray(h.length / 2) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun opReturn(payload: ByteArray) = byteArrayOf(0x6a, payload.size.toByte()) + payload

    private fun header(v: Vector): DecodedAssetHeader =
        checkNotNull(DigiAssetDecoder().decode(opReturn(v.payload))) { "${v.name}: not read as a carrier" }

    private fun firstNonOpReturn(v: Vector): Int = v.outputs.indexOfFirst { it != 'r' }

    @Test fun `every vector was read`() {
        assertTrue("read ${vectors.size} vectors", vectors.size >= 10)
    }

    @Test fun `targetsOutput holds every output the vectors hold, and only those the controls allow`() {
        val wrong = mutableListOf<String>()
        for (v in vectors) {
            val h = header(v)
            v.outputs.forEachIndexed { vout, want ->
                if (want != '1' && want != '0') return@forEachIndexed
                val got = AssetTxQuantity.targetsOutput(h, vout, firstNonOpReturn(v), null, v.outputs.length)
                if (got != (want == '1')) wrong += "${v.name} output $vout: targetsOutput=$got, want $want"
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun `detection's hold registers every held output of a rules issuance`() {
        for (v in vectors.filter { it.name.startsWith("rules_") }) {
            val registered = mutableListOf<Int>()
            val mgr = AssetManager(
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
                registerAssetOutpoint = { _, vout -> registered += vout; true },
            )
            val owned = v.outputs.indices.filter { v.outputs[it] != 'r' }
            val n = mgr.protectTargetedOutputs("ab".repeat(32), header(v), owned, firstNonOpReturn(v), null, v.outputs.length)
            val want = v.outputs.indices.filter { v.outputs[it] == '1' }
            assertEquals("${v.name}: outputs registered", want, registered)
            assertEquals("${v.name}: count", want.size, n)
        }
    }

    @Test fun `a rules issuance credits no output as holding nothing, and is bounded by its amount`() {
        for (v in vectors.filter { it.name.startsWith("rules_") }) {
            val h = header(v)
            assertEquals(AssetOperation.ISSUANCE, h.operation)
            assertTrue("${v.name}: hasRules", h.hasRules)
            val total = checkNotNull(h.totalQuantity)
            val allocation = AssetTransferAllocator.allocateIssuance(
                h, "issued", v.outputs.length, AssetPayloadCheck.readsExactly(opReturn(v.payload), h),
            )
            v.outputs.forEachIndexed { vout, c ->
                if (c == 'r') return@forEachIndexed
                assertEquals("${v.name} output $vout: credit", OutputCredit.Unknown,
                    AssetCreditRules.forOutput(allocation, h, vout, v.outputs.length))
                assertEquals("${v.name} output $vout: bound", total,
                    AssetCreditRules.maxDeliverable(h, vout, v.outputs.length))
            }
        }
    }
}
