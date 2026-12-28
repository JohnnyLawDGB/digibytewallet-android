package app.aroundtheblock.wallet.core.asset

import app.aroundtheblock.wallet.core.SendRefusal
import app.aroundtheblock.wallet.core.TxResult
import app.aroundtheblock.wallet.core.asset.rules.TransferRuleState
import app.aroundtheblock.wallet.core.db.dao.AssetMetadataDao
import app.aroundtheblock.wallet.core.db.dao.TransactionDao
import app.aroundtheblock.wallet.core.db.dao.UtxoDao
import app.aroundtheblock.wallet.core.db.entity.AssetMetadataEntity
import app.aroundtheblock.wallet.core.db.entity.UtxoEntity
import app.aroundtheblock.wallet.core.ipfs.AssetMetadataService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The send path refuses BEFORE it reads a UTXO or touches the native bridge. Only refusals are
 * testable on the JVM (an allowed send goes straight into NativeBridge, which has no library
 * here) — and refusals are the whole point: on the unfixed code these tests die in
 * NativeBridge's static initialiser, which is the red this fix turns green.
 */
class AssetSendRuleGateTest {

    private val utxoDao = mockk<UtxoDao>(relaxed = true)
    private val txDao = mockk<TransactionDao>(relaxed = true)
    private val metaDao = mockk<AssetMetadataDao>(relaxed = true)
    private val metaService = mockk<AssetMetadataService>(relaxed = true)
    private val store = InMemoryProvenanceStore()

    private fun manager() = AssetManager(
        utxoDao = utxoDao, transactionDao = txDao, metadataDao = metaDao,
        metadataService = metaService, provenanceStore = store,
    )

    private fun facts(opcode: Int?, locked: Boolean?) = ResolvedAssetFacts(
        assetId = "LaRuled", totalSupply = 5, divisibility = 0, metadataCid = null,
        issuanceOpcode = opcode, issuanceLocked = locked,
    )

    @Test fun `a rule-bound asset is refused before any UTXO is read`() = runBlocking {
        store.putAssets(listOf("iss"), facts(4, true))
        coEvery { metaDao.rulesJsonFor("LaRuled") } returns null

        val r = manager().sendAsset("LaRuled", 1L, 0, "dgb1qanything", 100_000L, maxFeeSats = 100_000L)

        assertEquals(TxResult.Refused(SendRefusal.RULE_BOUND_ASSET), r)
        coVerify(exactly = 0) { utxoDao.getAssetUtxosByIdNow(any()) }
    }

    @Test fun `an asset whose issuance was never walked is refused as unknown`() = runBlocking {
        coEvery { metaDao.rulesJsonFor("LaRuled") } returns null

        // Planning, which the send goes through, says why; the send itself already refuses at decimals nobody has proven.
        val planned = manager().previewAssetTransferFee("LaRuled", 1L, "dgb1qanything", 100_000L)
        assertEquals(TxResult.Refused(SendRefusal.RULES_UNKNOWN), (planned as AssetManager.AssetTransferPlanning.NotPlanned).result)
        val r = manager().sendAsset("LaRuled", 1L, 0, "dgb1qanything", 100_000L, maxFeeSats = 100_000L)
        assertEquals(TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED), r)
        coVerify(exactly = 0) { utxoDao.getAssetUtxosByIdNow(any()) }
    }

    @Test fun `the proxy's rules object refuses even a rule-free locked issuance`() = runBlocking {
        store.putAssets(listOf("iss"), facts(1, true))
        coEvery { metaDao.rulesJsonFor("LaRuled") } returns """{"royalty":{"addresses":{"D1":1}}}"""

        val r = manager().sendAsset("LaRuled", 1L, 0, "dgb1qanything", 100_000L, maxFeeSats = 100_000L)

        assertEquals(TxResult.Refused(SendRefusal.RULE_BOUND_ASSET), r)
    }

    /** TX-QUEUE PR 9: whatever a screen did, a waiting request's units are never sent at another scale than its own. */
    @Test fun `a waiting request is refused at any decimals but the issuance's, before any UTXO is read`() = runBlocking {
        fun slot(at: Int) = object : app.aroundtheblock.wallet.core.TransactionBuilder.RequestSlot {
            override fun signed(txid: String, payee: String, amount: Long, fee: Long) = throw AssertionError("signed")
            override fun sent(txid: String) = Unit
            override fun notSent(txid: String) = Unit
            override val decimals = at
        }
        suspend fun send(at: Int, approved: Int = at) = manager().sendAsset("LaRuled", 150L, approved, "dgb1qanything", 100_000L, maxFeeSats = 100_000L, fromRequest = slot(at))
        assertEquals("none reached: not known", TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED), send(0))
        assertEquals(null, manager().provenDecimals("LaRuled"))

        store.putAssets(listOf("iss"), facts(4, true).copy(divisibility = 2))   // rule-bound, so the control stops before the bridge
        coEvery { metaDao.rulesJsonFor("LaRuled") } returns null
        assertEquals(2, manager().provenDecimals("LaRuled"))
        assertEquals(TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED), send(0))
        assertEquals("approved at the issuance's, asked at another", TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED), send(0, approved = 2))
        assertEquals("its own scale goes on to the rules", TxResult.Refused(SendRefusal.RULE_BOUND_ASSET), send(2))
        coVerify(exactly = 0) { utxoDao.getAssetUtxosByIdNow(any()) }
    }

    /** ASSET-SEND-SCALE: units go out only at the scale the user approved, and that scale is the issuance's own. */
    @Test fun `an ordinary send is refused at any decimals but the issuance's, before any UTXO is read`() = runBlocking {
        suspend fun send(at: Int) = manager().sendAsset("LaRuled", 150L, at, "dgb1qanything", 100_000L, maxFeeSats = 100_000L)
        // The row's own figure is no proof, whatever it reads.
        coEvery { metaDao.getMetadata("LaRuled") } returns AssetMetadataEntity(assetId = "LaRuled", decimals = 2)
        for (at in listOf(0, 2)) assertEquals("none reached, $at", TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED), send(at))

        store.putAssets(listOf("iss"), facts(4, true).copy(divisibility = 2))   // rule-bound, so the control stops before the bridge
        coEvery { metaDao.rulesJsonFor("LaRuled") } returns null
        for (at in listOf(0, 1, 3)) assertEquals("at $at", TxResult.Refused(SendRefusal.ASSET_SCALE_CHANGED), send(at))
        assertEquals("the issuance's goes on to the rules", TxResult.Refused(SendRefusal.RULE_BOUND_ASSET), send(2))
        coVerify(exactly = 0) { utxoDao.getAssetUtxosByIdNow(any()) }
    }

    @Test fun `the row is brought to the issuance's facts when it differs, and only then`() = runBlocking {
        coEvery { metaDao.getMetadata("LaRuled") } returns AssetMetadataEntity(assetId = "LaRuled")
        manager().applyProvenFacts("LaRuled")
        coVerify(exactly = 0) { metaDao.updateChainFacts(any(), any(), any(), any()) }   // nothing reached: nothing known

        store.putAssets(listOf("iss"), facts(1, true).copy(divisibility = 2, metadataCid = "cid"))
        for (row in listOf(AssetMetadataEntity(assetId = "LaRuled"), null)) {   // as a rules lookup seeds it; and none
            coEvery { metaDao.getMetadata("LaRuled") } returns row
            manager().applyProvenFacts("LaRuled")
        }
        coVerify(exactly = 2) { metaDao.insertChainFacts(match { it.assetId == "LaRuled" && it.decimals == 2 && it.totalSupply == 5L }) }
        coVerify(exactly = 2) { metaDao.updateChainFacts("LaRuled", 5L, 2, "cid") }

        coEvery { metaDao.getMetadata("LaRuled") } returns AssetMetadataEntity(assetId = "LaRuled", decimals = 2, totalSupply = 5L)
        manager().applyProvenFacts("LaRuled")
        coVerify(exactly = 2) { metaDao.updateChainFacts(any(), any(), any(), any()) }
        coVerify(exactly = 0) { metaService.getMetadata(any(), any()); metaService.refreshRules(any()) }
    }

    @Test fun `transferRuleState reads the two stores and nothing else`() = runBlocking {
        store.putAssets(listOf("iss"), facts(1, true))
        coEvery { metaDao.rulesJsonFor("LaRuled") } returns "{}"
        assertEquals(TransferRuleState.NONE, manager().transferRuleState("LaRuled"))

        coEvery { metaDao.rulesJsonFor("LaRuled") } returns """{"changeable":false}"""
        assertEquals(TransferRuleState.RULE_BOUND, manager().transferRuleState("LaRuled"))
        coVerify(exactly = 0) { metaService.refreshRules(any()) }
    }

    @Test fun `verifyTransferRules refuses as unknown when the asset has no held UTXO to walk from`() = runBlocking {
        coEvery { utxoDao.getAssetUtxosByIdNow("LaRuled") } returns emptyList()
        assertEquals(TransferRuleState.UNKNOWN, manager().verifyTransferRules("LaRuled"))
    }

    /**
     * The verdict must be about the asset that was ASKED about.
     *
     * A UTXO the walk has not yet named carries an `unresolved:<txid>` placeholder asset_id, and
     * getOwnedAssets groups by it — so the screen asks about "unresolved:u1" while the forced walk
     * resolves the DERIVED id. Returning that walk's verdict under the placeholder let the screen
     * read NONE and enable Send, while sendAsset's own transferRuleState("unresolved:...") read
     * UNKNOWN and refused: the user paid a PIN prompt to be told "Blocked".
     *
     * What this test can and cannot reach: the walk's single hop is AssetManager's
     * classifyProvenanceHop, whose first act is NativeBridge.getSerializedTransactionForHash, and
     * NativeBridge's `init { System.loadLibrary("core-lib") }` cannot run on a JVM. So the walk
     * here always fails rather than resolving, and this pins the BOUNDARY: whatever the walk does,
     * a placeholder id must never come back as anything but UNKNOWN. The mismatch branch itself
     * (walk resolves "LaRuled", caller asked "unresolved:u1") is not drivable from a JVM test.
     */
    @Test fun `a placeholder asset id never takes a verdict from the id the walk resolves`() = runBlocking {
        store.putAssets(listOf("u1"), facts(1, true))          // the walk's answer would be "LaRuled"
        coEvery { metaDao.rulesJsonFor(any()) } returns null
        coEvery { utxoDao.getAssetUtxosByIdNow("unresolved:u1") } returns listOf(
            UtxoEntity(
                txid = "u1", vout = 0, scriptPubKey = ByteArray(0), satoshis = 600L,
                blockHeight = 24_000_000L, isAsset = true, assetId = "unresolved:u1",
            )
        )

        assertEquals(TransferRuleState.UNKNOWN, manager().verifyTransferRules("unresolved:u1"))
    }
}
