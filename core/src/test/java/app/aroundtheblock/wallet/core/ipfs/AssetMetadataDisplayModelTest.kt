package app.aroundtheblock.wallet.core.ipfs

import app.aroundtheblock.wallet.core.db.entity.AssetMetadataEntity
import app.aroundtheblock.wallet.core.ipfs.AssetMetadataService.Companion.toDisplayModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * DS-FAIL-NOT-EMPTY: whether a row's metadata document has been read comes from the row itself
 * (`mediaJson` set by every read since schema 13) through the one row-to-screen mapping. A row
 * written by the parent walk, with the issuance's CID and no document yet (IPFS failing), must
 * reach the screen as "document pending", never as an artifact whose issuer published no name.
 */
class AssetMetadataDisplayModelTest {

    private val cid = "QmYwAPJzv5CZsnA625s3Xf2nemtYgPpHdWEz79ojWnPbdG"

    @Test fun a_chain_facts_row_with_no_document_read_is_pending() {
        val m = AssetMetadataEntity(assetId = "La8knZabcdef", totalSupply = 1_000, metadataCid = cid).toDisplayModel()
        assertFalse(m.documentRead)
        assertTrue(m.documentPending)
    }

    @Test fun a_read_document_is_read_even_with_no_files_or_name() {
        val m = AssetMetadataEntity(assetId = "La8knZabcdef", metadataCid = cid, mediaJson = "[]").toDisplayModel()
        assertTrue(m.documentRead)
        assertFalse(m.documentPending)
    }

    @Test fun the_mapping_carries_the_rest_of_the_row() {
        val m = AssetMetadataEntity(
            assetId = "La8knZabcdef", name = "Shield", symbol = "DGBS", decimals = 2,
            totalSupply = 9, metadataCid = cid, mediaJson = "[]",
        ).toDisplayModel()
        assertEquals(listOf("Shield", "DGBS", 2, 9L, cid), listOf(m.name, m.symbol, m.decimals, m.totalSupply, m.metadataCid))
    }

    /** The owned-asset list maps rows through [toDisplayModel], not a second copy that could drop
     *  `documentRead` (the review's mutation of the old inline copy survived every suite). */
    @Test fun the_asset_list_uses_the_one_mapping() {
        val file = File("..").canonicalFile.resolve("core/src/main/java/app/aroundtheblock/wallet/core/asset/AssetManager.kt")
        assertTrue("${file.path} is missing", file.exists())
        val code = file.readLines().map { it.substringBefore("//") }
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }.joinToString("\n")
        assertTrue("metadata = meta?.toDisplayModel()" in code)
        assertFalse("AssetManager builds an AssetMetadata itself again", Regex("""\bAssetMetadata\(""").containsMatchIn(code))
    }
}
