package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.service.OwnNodeAddress.Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A lookup's answer is used only for the settings it was asked for (OWN-NODE-EXCLUSIVE-UNRESOLVED).
 * Lookups end when the test says so: no sleeps, no real resolver.
 */
class OwnNodeApplyTest {

    private var settings = OwnNodeSettings(true, true, false, "old.example", 12024, underTor = false)
    private val asked = mutableListOf<Pair<String, Boolean>>()
    private val answers = mutableMapOf<String, CompletableDeferred<Result>>()
    private val committed = mutableListOf<OwnNodePlan>()

    private fun answer(host: String) = answers.getOrPut(host) { CompletableDeferred() }

    private val apply = OwnNodeApply(
        lock = Any(),
        read = { settings },
        resolve = { node, tor ->
            asked += node.host to tor
            if (tor) Result.RefusedUnderTor else answer(node.host).await()
        },
        commit = { plan, _, _ -> committed += plan },
    )

    @Test fun `an older lookup that ends last does not pin the node the user replaced`() = runBlocking {
        val older = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { apply.run() }
        settings = settings.copy(hostPort = "new.example:12099")
        val newer = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { apply.run() }
        answer("new.example").complete(Result.Address("10.0.0.2"))
        assertTrue(newer.await())
        answer("old.example").complete(Result.Address("10.0.0.1"))
        assertTrue(older.await())
        assertEquals("only the new node is ever pinned", setOf<Pair<String, Int>?>("10.0.0.2" to 12099), committed.map { it.pin }.toSet())
        assertEquals(listOf("old.example", "new.example", "new.example"), asked.map { it.first })
    }

    @Test fun `an address resolved before Tor was turned on is not pinned`() = runBlocking {
        val run = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { apply.run() }
        settings = settings.copy(underTor = true)
        answer("old.example").complete(Result.Address("10.0.0.1"))
        assertTrue(run.await())
        assertEquals(listOf(OwnNodePlan(true, null, OwnNodePlan.NotDialled.NAME_UNDER_TOR)), committed)
        assertEquals(listOf("old.example" to false, "old.example" to true), asked)
    }

    @Test fun `another network's default port asks again`() = runBlocking {
        val run = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { apply.run() }
        settings = settings.copy(defaultPort = 12033)
        answer("old.example").complete(Result.Address("10.0.0.1"))
        assertTrue(run.await())
        assertEquals(listOf<Pair<String, Int>?>("10.0.0.1" to 12033), committed.map { it.pin })
    }

    @Test fun `the node turned off during the lookup is not pinned`() = runBlocking {
        val run = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { apply.run() }
        settings = settings.copy(enabled = false)
        answer("old.example").complete(Result.Address("10.0.0.1"))
        assertTrue(run.await())
        assertEquals(listOf(OwnNodePlan(false, null, null)), committed)
    }

    @Test fun `use public peers taken during the lookup is honoured without another one`() = runBlocking {
        val run = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { apply.run() }
        settings = settings.copy(publicPeersThisSession = true)
        answer("old.example").complete(Result.Address("10.0.0.1"))
        assertTrue(run.await())
        assertEquals(listOf(OwnNodePlan(false, "10.0.0.1" to 12024, null)), committed)
        assertEquals(1, asked.size)
    }

    @Test fun `settings that change during every lookup end it, with nothing pinned`() = runBlocking {
        var n = 0
        val never = OwnNodeApply(Any(), { settings },
            { _, _ -> settings = settings.copy(hostPort = "n${n++}.example"); Result.Address("10.0.0.9") },
            { plan, _, _ -> committed += plan })
        assertFalse(never.run())
        assertEquals(OwnNodeApply.MAX_LOOKUPS, n)
        assertTrue(committed.isEmpty())
    }
}
