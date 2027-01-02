package app.aroundtheblock.wallet.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The store's two views of its keys: every recorded send, and the ones the stranded-send sweep
 * still looks after. A settled send keeps its record (the activity list reads it) but leaves the
 * sweep's set. Pure — the key layout is the contract, no Context needed.
 */
class OutgoingTxStorePendingTest {

    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val c = "c".repeat(64)

    private val keys = listOf(
        "$a.sent", "$a.fee", "$a.to", "$a.self",
        "$b.sent", "$b.fee", "$b.to", "$b.self", "$b.settled", "$b.sweeps", "$b.sweptAt",
        "$c.sent", "$c.sweeps", "$c.sweptAt",
        "$a.settled".removeSuffix(".settled") + ".sentinel", // a stray key that ends in neither suffix
    )

    @Test fun `every recorded send is listed, settled or not`() {
        assertEquals(setOf(a, b, c), OutgoingTxStore.recordedTxidsOf(keys))
    }

    @Test fun `a settled send leaves the pending set but keeps its record`() {
        assertEquals(setOf(a, c), OutgoingTxStore.pendingTxidsOf(keys))
        assertEquals(setOf(a, b, c), OutgoingTxStore.recordedTxidsOf(keys))
    }

    @Test fun `a settled mark without a record lists nothing`() {
        assertEquals(emptySet<String>(), OutgoingTxStore.pendingTxidsOf(listOf("$b.settled")))
        assertEquals(emptySet<String>(), OutgoingTxStore.recordedTxidsOf(listOf("$b.settled")))
    }

    @Test fun `attempt counters alone are not a record`() {
        assertEquals(emptySet<String>(), OutgoingTxStore.pendingTxidsOf(listOf("$c.sweeps", "$c.sweptAt")))
    }

    // ── TX-QUEUE (design 5.6): the send order's intent ────────────────

    @Test fun `an intent is pending for the sweep but is not a record`() {
        val d = "d".repeat(64)
        assertEquals(setOf(a, c, d), OutgoingTxStore.pendingTxidsOf(keys + "$d.intent"))
        assertEquals(setOf(a, b, c), OutgoingTxStore.recordedTxidsOf(keys + "$d.intent"))
        assertEquals("a settled intent is not pending", emptySet<String>(), OutgoingTxStore.pendingTxidsOf(listOf("$d.intent", "$d.settled")))
    }

    @Test fun `an intent is durable, dropped on a take-back, and settled whole when there is no record`() {
        val ctx = app.aroundtheblock.wallet.core.sync.fakeContext()
        val scope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)
        val store = OutgoingTxStore(ctx, scope)
        assertEquals(true, store.noteIntent(a))
        assertEquals(setOf(a), store.pendingTxids())
        assertEquals(emptySet<String>(), store.allTxids())
        store.dropIntent(a)
        assertEquals(emptySet<String>(), store.pendingTxids())
        // Settled with no record: every key goes, the activity list has nothing to keep.
        store.noteIntent(b)
        store.noteSweepAttempt(b, 1L)
        store.markSettled(b)
        assertEquals(emptySet<String>(), store.pendingTxids())
        assertEquals(0, store.sweepAttempts(b).count)
        // With a record the record stays, and the intent goes.
        store.noteIntent(c)
        store.record(c, sentSats = 5L, feeSats = 1L, toAddress = "D")
        assertEquals(setOf(c), store.pendingTxids())
        store.markSettled(c)
        assertEquals(emptySet<String>(), store.pendingTxids())
        assertEquals(setOf(c), store.allTxids())
    }

    /**
     * Review 3: an intent noted in this process waits for the wallet (the sweep neither settles nor gives it up
     * while the wallet does not list it): a take-back that could not prove the disk free keeps it for the next
     * start. One noted by an earlier process, or a send with a record, does not wait.
     */
    @Test fun `an intent of this process waits, and one of an earlier process or with a record does not`() {
        val ctx = app.aroundtheblock.wallet.core.sync.fakeContext()
        val scope = app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)
        val store = OutgoingTxStore(ctx, scope)
        assertEquals(true, store.noteIntent(a))
        assertEquals(true, store.intentWaits(a))
        store.record(a, sentSats = 5L, feeSats = 1L, toAddress = "D")
        assertEquals("a recorded send is decided by the record", false, store.intentWaits(a))
        val prefs = ctx.getSharedPreferences(
            app.aroundtheblock.wallet.core.wallets.WalletStores.prefsName("dgb_outgoing_tx", scope), android.content.Context.MODE_PRIVATE)
        prefs.edit().putLong("$b.intent", OutgoingTxStore.PROCESS_SESSION - 1L).commit()
        assertEquals(setOf(a, b), store.pendingTxids())
        assertEquals("an earlier process's intent", false, store.intentWaits(b))
        prefs.edit().putBoolean("$c.intent", true).commit()
        assertEquals("an intent of no known process", false, store.intentWaits(c))
        assertEquals(false, store.intentWaits(d0))
    }

    private val d0 = "e".repeat(64)

    /** Review 8: preferences whose `apply()` never reaches the disk (a process death before the async flush);
     *  `commit()` writes through. FakeSharedPreferences writes on both, so it cannot tell them apart. */
    private class DeathBeforeFlushPrefs(private val inner: app.aroundtheblock.wallet.core.sync.FakeSharedPreferences =
        app.aroundtheblock.wallet.core.sync.FakeSharedPreferences()) : android.content.SharedPreferences by inner {
        override fun edit(): android.content.SharedPreferences.Editor {
            val e = inner.edit()
            return object : android.content.SharedPreferences.Editor by e {
                override fun putString(key: String?, value: String?) = also { e.putString(key, value) }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = also { e.putStringSet(key, values) }
                override fun putInt(key: String?, value: Int) = also { e.putInt(key, value) }
                override fun putLong(key: String?, value: Long) = also { e.putLong(key, value) }
                override fun putFloat(key: String?, value: Float) = also { e.putFloat(key, value) }
                override fun putBoolean(key: String?, value: Boolean) = also { e.putBoolean(key, value) }
                override fun remove(key: String?) = also { e.remove(key) }
                override fun clear() = also { e.clear() }
                override fun apply() {}
            }
        }
    }

    @Test fun `the intent and the record are committed, not applied`() {
        val prefs = DeathBeforeFlushPrefs()
        val ctx = io.mockk.mockk<android.content.Context>(relaxed = true)
        io.mockk.every { ctx.getSharedPreferences(any(), any()) } returns prefs
        io.mockk.every { ctx.applicationContext } returns ctx
        val store = OutgoingTxStore(ctx, app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false))
        store.noteIntent(a)
        assertEquals("step 3: the intent must be on disk before the save", setOf(a), store.pendingTxids())
        store.record(txid = b, sentSats = 1L, feeSats = 1L, toAddress = "D")
        assertEquals("step 5: the record must be on disk before the publish", setOf(b), store.allTxids())

        // A recovery to an outside address: recorded and settled in one commit, so no death leaves it to be missed.
        store.record(txid = a, sentSats = 1L, feeSats = 1L, toAddress = "D", settled = true)
        assertEquals(setOf(a, b), store.allTxids())
        assertEquals(true, store.isSettled(a))
        assertEquals("its intent goes with it", setOf(b), store.pendingTxids())
    }
}
