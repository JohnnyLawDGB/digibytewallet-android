package app.aroundtheblock.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * DS-FAIL-NOT-EMPTY, source gate. In DigiScope's relaunch stage 1 its lookups answer 503, time
 * out or fail their pin, and no screen may turn that into "nothing found". The rules are pure
 * functions with their own tests (EmptyFindingsTest, ScanHeadlineTest, AssetIndexUnreachableTest,
 * AssetDisplayLabelTest, AddressHistoryParseTest); this gate keeps the screens reading those rules
 * instead of growing an inline copy that forgets the failure case again, and keeps the DigiScope
 * clients from reading a missing answer array as an empty one.
 */
class DsFailNotEmptyGateTest {

    private val root = File("..").canonicalFile

    /** The file's code with line comments, KDoc and block-comment lines dropped. */
    private fun code(path: String): String {
        val file = root.resolve(path)
        assertTrue("$path is missing: this gate is watching a file that moved", file.exists())
        return file.readLines()
            .map { it.substringBefore("//") }
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
            .joinToString("\n")
    }

    private val ui = "app/src/main/java/app/aroundtheblock/wallet/ui"

    @Test fun recover_funds_empty_state_reads_the_one_rule() {
        val c = code("$ui/recovery/RecoverFundsScreen.kt")
        assertTrue("the empty findings state must come from EmptyFindings.of", "EmptyFindings.of(" in c)
        assertFalse("an inline 'incomplete' that leaves DigiDollar out is back",
            "partialFailurePaths.isNotEmpty() || cappedPaths.isNotEmpty()" in c)
    }

    @Test fun an_entered_phrase_carries_its_digidollar_answer_as_shown() {
        val c = code("$ui/recovery/RecoverFundsViewModel.kt")
        assertTrue("a foreign scan's DigiDollar must go through foreignDigiDollarShown",
            "digiDollar = foreignDigiDollarShown(s.digiDollar)" in c)
        assertTrue("the passphrase verdict must count DigiDollar", "scanIncomplete(" in c)
    }

    @Test fun the_restore_scan_headline_reads_the_one_rule() {
        val c = code("$ui/onboarding/RecoveryScanScreen.kt")
        assertTrue("ScanHeadline.of(" in c)
        assertTrue("profileUnchecked(" in c)
        assertFalse("an inline headline that knows only the total outage is back",
            Regex("""state\.allBackendUnreachable\s*->\s*stringResource""").containsMatchIn(c))
    }

    @Test fun the_asset_list_shows_an_unreachable_index_and_pending_documents() {
        val c = code("$ui/asset/AssetListScreen.kt")
        assertTrue("the index note must come from assetIndexNote", "assetIndexNote(" in c)
        assertTrue("AssetIndexStatus.Unreachable" in c)
        assertEquals("every label call passes documentPending", 2, Regex("""documentPending\s*=(?!=)""").findAll(c).count())
    }

    /** A DigiScope client that reads an answer with no array as an empty one says "checked,
     *  nothing" over an error page. A missing array is no answer (null / Unavailable). */
    @Test fun the_lookup_clients_never_read_a_missing_array_as_empty() {
        val clients = listOf(
            "core/src/main/java/app/aroundtheblock/wallet/core/reconcile/DgbNodeClient.kt",
            "core/src/main/java/app/aroundtheblock/wallet/core/asset/network/DigiScopeAssetClient.kt",
            "core/src/main/java/app/aroundtheblock/wallet/core/asset/network/DigiScopeAssetParsing.kt",
            "core/src/main/java/app/aroundtheblock/wallet/core/asset/network/DigistampAssetClient.kt",
            "core/src/main/java/app/aroundtheblock/wallet/core/asset/network/MultiEndpointAssetClient.kt",
            "core/src/main/java/app/aroundtheblock/wallet/core/ipfs/IpfsClient.kt",
            "core/src/main/java/app/aroundtheblock/wallet/core/recovery/UtxoSource.kt",
        )
        val collapse = Regex("""optJSONArray\([^)]*\)\s*\?:\s*(return(@\w+)?\s+)?emptyList\(\)""")
        for (path in clients) {
            val hits = code(path).lines().filter { collapse.containsMatchIn(it) }
            assertTrue("$path reads a missing array as empty: ${hits.joinToString(" | ")}", hits.isEmpty())
        }
    }
}
