package app.aroundtheblock.wallet.core.asset

import android.util.Log
import app.aroundtheblock.wallet.core.asset.send.AssetStackSource
import app.aroundtheblock.wallet.core.asset.send.StackEntry
import app.aroundtheblock.wallet.core.asset.send.StackLookup
import app.aroundtheblock.wallet.core.db.dao.TransactionDao
import app.aroundtheblock.wallet.core.db.dao.UtxoDao
import app.aroundtheblock.wallet.core.db.entity.UtxoEntity
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test

/**
 * DS-FAIL-NOT-EMPTY: a DigiAsset index that cannot be reached (DigiScope's 503 "temporarily
 * unavailable", a timeout, a failed pin, an unreadable body: every one is [StackLookup.Unavailable])
 * has not said that a received output holds nothing. The output stays uncredited, as before; what
 * changes is that the wallet now carries the fact, so the assets screen can say "could not check"
 * instead of showing nothing, or "No DigiAssets found", over a receipt it never got to look at.
 *
 * Until this, Unavailable left the state at [AssetIndexStatus.Current], the same state as "the
 * index answered". Runs [AssetManager.settleFromIndexer] against an in-memory utxos table.
 */
class AssetIndexUnreachableTest {

    private val Y = "La" + "y".repeat(36)
    private val waiting = "c".repeat(64)
    private val placeholder = "unresolved:$waiting"

    private val rows = LinkedHashMap<String, UtxoEntity>()
    private fun key(t: String, v: Int) = "$t:$v"
    private val utxoDao = mockk<UtxoDao>(relaxed = true).also { dao ->
        coEvery { dao.getAssetUtxoAt(any(), any()) } answers { rows[key(firstArg(), secondArg())] }
        coEvery { dao.settleAssetCredit(any(), any(), any(), any(), any()) } answers {
            val k = key(arg(0), arg(1))
            rows[k] = rows.getValue(k).copy(assetId = arg(2), assetQuantity = arg(3), assetCredit = arg(4))
        }
        coEvery { dao.getAllAssetUtxosNow() } answers { rows.values.toList() }
    }

    private var answer: StackLookup = StackLookup.Unavailable
    private val indexer = AssetStackSource { _, _ -> answer }

    private fun manager() = AssetManager(
        utxoDao, mockk<TransactionDao>(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        assetStackSource = indexer,
        parentHasDataOutput = { false },
        outpointOtherFamily = { _, _ -> false },
    )

    private suspend fun ask(mgr: AssetManager, atMs: Long) =
        mgr.settleFromIndexer(waiting, 0, placeholder, maxUnits = null, nowMs = atMs, spentState = { _, _ -> AssetSpentState.HELD })

    private val minute = 60_000L

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        rows[key(waiting, 0)] = UtxoEntity(
            txid = waiting, vout = 0, scriptPubKey = byteArrayOf(0x51), satoshis = 600, blockHeight = 1,
            isAsset = true, assetId = placeholder, assetQuantity = 5, spent = false,
            assetSource = AssetSource.NATIVE, assetCredit = AssetCredit.UNCHECKED,
        )
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    @Test fun an_unreachable_index_is_carried_as_such_not_as_current() = runTest {
        val mgr = manager()
        mgr.indexerWaitPass { ask(mgr, 0) }
        assertEquals(AssetIndexStatus.Unreachable, mgr.assetIndexStatus.value)
        // Nothing credited, nothing zeroed: the row waits exactly as it did.
        assertEquals(AssetCredit.UNCHECKED, rows.getValue(key(waiting, 0)).assetCredit)
        assertEquals(5L, rows.getValue(key(waiting, 0)).assetQuantity)
    }

    @Test fun the_state_ends_when_the_index_answers() = runTest {
        val mgr = manager()
        mgr.indexerWaitPass { ask(mgr, 0) }
        assertNotEquals(AssetIndexStatus.Current, mgr.assetIndexStatus.value)

        answer = StackLookup.Found(listOf(StackEntry(Y, 5)))
        mgr.indexerWaitPass { ask(mgr, minute) }
        assertEquals(AssetIndexStatus.Current, mgr.assetIndexStatus.value)
        assertEquals(AssetCredit.VERIFIED, rows.getValue(key(waiting, 0)).assetCredit)
    }

    /** Asked inside the recheck interval, the output is still waiting: the state stays. Once
     *  nothing waits (spent meanwhile), the pass clears it, as it clears "catching up". */
    @Test fun the_state_stays_while_an_output_waits_and_goes_with_it() = runTest {
        val mgr = manager()
        mgr.indexerWaitPass { ask(mgr, 0) }
        mgr.indexerWaitPass { ask(mgr, 1) }
        assertEquals(AssetIndexStatus.Unreachable, mgr.assetIndexStatus.value)

        rows[key(waiting, 0)] = rows.getValue(key(waiting, 0)).copy(spent = true)
        mgr.indexerWaitPass { ask(mgr, 2 * minute) }
        assertEquals(AssetIndexStatus.Current, mgr.assetIndexStatus.value)
    }

    /** "Catching up" is the index's own, more specific answer: no answer afterwards does not
     *  replace it. A refused request says nothing about the index. */
    @Test fun the_rule_table_for_no_answer() {
        val up = AssetIndexStatus.CatchingUp(900)
        assertEquals(AssetIndexStatus.Unreachable, AssetIndexStatusRule.next(AssetIndexStatus.Current, StackLookup.Unavailable))
        assertEquals(AssetIndexStatus.Unreachable, AssetIndexStatusRule.next(AssetIndexStatus.Unreachable, StackLookup.Unavailable))
        assertEquals(up, AssetIndexStatusRule.next(up, StackLookup.Unavailable))
        assertEquals(AssetIndexStatus.Current, AssetIndexStatusRule.next(AssetIndexStatus.Unreachable, StackLookup.NotUnspent))
        assertEquals(AssetIndexStatus.Unreachable, AssetIndexStatusRule.next(AssetIndexStatus.Unreachable, StackLookup.Refused))
        assertEquals(AssetIndexStatus.CatchingUp(5_000),
            AssetIndexStatusRule.next(AssetIndexStatus.Unreachable, StackLookup.NotYet(true, 5_000)))
    }
}
