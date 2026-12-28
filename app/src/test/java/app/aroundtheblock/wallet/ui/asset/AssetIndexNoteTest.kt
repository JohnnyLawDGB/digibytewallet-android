package app.aroundtheblock.wallet.ui.asset

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.asset.AssetIndexStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** DS-FAIL-NOT-EMPTY: the asset list's note and empty title say what the index last said. */
class AssetIndexNoteTest {

    @Test fun each_state_has_its_own_words() {
        assertNull(assetIndexNote(AssetIndexStatus.Current))
        assertEquals(R.string.al_index_catching_up, assetIndexNote(AssetIndexStatus.CatchingUp(900)))
        assertEquals(R.string.al_index_unreachable, assetIndexNote(AssetIndexStatus.Unreachable))

        assertEquals(R.string.al_none, assetEmptyTitle(AssetIndexStatus.Current))
        // The index answered "syncing": not shown yet, not "could not be checked" (review of #355).
        assertEquals(R.string.al_none_catching_up, assetEmptyTitle(AssetIndexStatus.CatchingUp(null)))
        assertEquals(R.string.al_none_unchecked, assetEmptyTitle(AssetIndexStatus.Unreachable))
    }
}
