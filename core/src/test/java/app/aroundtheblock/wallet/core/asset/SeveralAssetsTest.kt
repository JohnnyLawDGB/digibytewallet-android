package app.aroundtheblock.wallet.core.asset

import app.aroundtheblock.wallet.core.db.dao.UtxoDao
import app.aroundtheblock.wallet.core.db.entity.UtxoEntity
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Whether a transaction is seen to move more than one asset: the CSV export then names none and gives no amount. */
class SeveralAssetsTest {

    private fun row(id: String?) = UtxoEntity(txid = "t", vout = 0, scriptPubKey = byteArrayOf(), satoshis = 600, blockHeight = 1, isAsset = true, assetId = id, assetQuantity = 1)

    private fun several(made: List<String?>, spent: List<String?>): Boolean = runBlocking {
        val dao = mockk<UtxoDao> {
            coEvery { getAssetUtxosForTxNow("t") } returns made.map(::row)
            coEvery { getAssetUtxoAt("p", any()) } answers { spent.getOrNull(secondArg<Int>())?.let(::row) }
        }
        val manager = AssetManager(dao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        manager.movesSeveralAssets("t", List(spent.size + 1) { "p|$it" })   // one input is plain DGB
    }

    @Test fun `it is told from what is made and what is spent, by resolved ids alone`() {
        assertEquals(false, several(made = listOf("La1", "La1"), spent = listOf("La1")))
        assertEquals(true, several(made = listOf("La1", "La2"), spent = emptyList()))
        assertEquals("the second asset went whole", true, several(made = listOf("La1"), spent = listOf("La1", "La2")))
        assertEquals("an id not resolved yet can be the same asset", false, several(made = listOf("La1", "unresolved:t:1", null), spent = listOf("La1")))
        assertEquals(false, several(made = emptyList(), spent = emptyList()))
    }
}
