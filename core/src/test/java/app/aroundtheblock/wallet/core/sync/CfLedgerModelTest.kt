package app.aroundtheblock.wallet.core.sync

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * CF-WINDOW-RESCAN: [CfPendingState]'s invariant, against a model of the wallet, in random order.
 *
 * The model has 40 heights, some with a payment. Filter headers come from an honest source or a lying one; a filter
 * judged on a lying header shows nothing, and once a chain holds a lying header everything above it is lying too. A
 * payment is known once its block has been delivered, which is later than its filter. A rebuild replaces the headers
 * from a height no higher than the lowest lying one (what the core guarantees, cf_header_request_kat) and moves the
 * ledger back to it. Ledgers are the real bytes; the saves are the real [CfStateFlush] over the real [CfPendingState].
 *
 * Steps, in any order: headers, filters, blocks, rebuilds, surfaced bands, saves with the checkpoint gate open or
 * shut and any write failing, more steps in the middle of a save, kills before or after any write, restarts.
 *
 * After every write and every kill: each height the stored ledger claims is backed by the saved transactions, or by
 * stored headers that still show the lie, or was surfaced, or lies above the stored headers (the core drops those
 * claims at the restore). At the end honest hosts have the chain back and the scan runs out: every payment is known.
 * That is the most any build can find, so it is never less than develop's.
 */
class CfLedgerModelTest {

    private class Killed : RuntimeException()

    private class World(private val r: Random, private val ledgerOnly: Boolean = false) {
        val n = 40
        val payments = (1..n).filter { r.nextInt(4) == 0 }.toSet()

        // the wallet, in memory
        var honest = BooleanArray(n + 1); var tip = 0                     // filter headers 1..tip
        var start = 1; var scanned = 0; var requested = 0; var abandoned = 0
        var holes = sortedSetOf<Int>(); var waiting = mutableSetOf<Int>() // waiting: matched, its block not here yet
        var known = mutableSetOf<Int>()
        var branch = 0                                                   // each liar's headers are its own
        lateinit var pending: CfPendingState

        // the disk
        var dLedger: ByteArray? = null
        var dHeaders: ByteArray = chainBytes()
        var dKnown = setOf<Int>()

        val surfaced = mutableSetOf<Int>()                                // ever: the app keeps that record (CfAbandonmentStore)
        val surfaces = r.nextBoolean()
        val log = StringBuilder()
        var killsOn = true

        private val handed = ArrayList<ByteArray>()                      // the core's own ledgers, to know a bare one by

        init { newProcess() }

        private fun newProcess() {
            pending = CfPendingState { dLedger }
            handed.clear()
            if (ledgerOnly || r.nextInt(5) > 0) pending.headersRestored(dHeaders)       // else nobody says which chain this is
        }

        /** A bare ledger may not turn a surfaced height into a scanned one: the mark goes with it. */
        private fun checkMark(was: ByteArray?, now: ByteArray) {
            if (was == null || handed.any { it === now }) return
            val mark = CfScanLedgerStore.abandonedBelow(was)
            if (mark <= CfScanLedgerStore.lowestNeeded(now) && CfScanLedgerStore.abandonedBelow(now) < mark)
                fail("the bare ledger drops the surfaced mark $mark:$log")
        }

        /** BRCompactFilterChainSerialize's layout. A header says whether it is honest, whose lie it is, and its height. */
        private fun chainBytes(): ByteArray = ByteBuffer.allocate(46 + 32*tip).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x46434243).put(1).put(0).putInt(1).put(ByteArray(32)).putInt(tip)
            .also { b -> for (h in 1..tip) b.putInt(if (honest[h]) 0 else branch).putInt(h).put(ByteArray(24)) }.array()

        private fun storedTip() = ByteBuffer.wrap(dHeaders).order(ByteOrder.LITTLE_ENDIAN).getInt(42)
        private fun storedHonest(h: Int) = ByteBuffer.wrap(dHeaders).order(ByteOrder.LITTLE_ENDIAN).getInt(46 + 32*(h - 1)) == 0

        private fun snapshot(): ByteArray = ByteBuffer.allocate(32 + 6*holes.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x43464C31).putInt(3).putInt(start).putInt(scanned).putInt(requested).putInt(abandoned).putInt(holes.size)
            .also { b -> holes.forEach { b.putInt(it).put(0).put(0) } }.putInt(0).array()

        private fun ledgerCallback() { val b = snapshot(); handed += b; pending.note(b, 0L) }

        private fun advance() { scanned = maxOf(scanned, minOf(requested, (holes.firstOrNull() ?: Int.MAX_VALUE) - 1)) }

        fun headers(lying: Boolean) {
            if (tip >= n) return
            val good = !lying && (tip == 0 || honest[tip])
            if (!good && (tip == 0 || honest[tip])) branch++
            repeat(1 + r.nextInt(6)) { if (tip < n) honest[++tip] = good }
            pending.noteHeaders(chainBytes(), 0L)
            log.append(" headers<=$tip${if (good) "" else "(lying)"}")
            request()
            ledgerCallback()
        }

        private fun request() {
            val from = maxOf(requested + 1, abandoned, start)
            for (h in from..tip) holes += h
            if (from <= tip) requested = tip
        }

        fun filters() {
            for (h in holes.toList()) if (h !in waiting && r.nextBoolean()) judge(h)
            advance()
            log.append(" filters")
            if (r.nextBoolean()) ledgerCallback()
        }

        private fun judge(h: Int) {
            if (honest[h] && h in payments) { waiting += h; return }
            if (honest[h]) known += h
            holes -= h
        }

        fun blocks() {
            for (h in waiting.toList()) if (r.nextBoolean()) { waiting -= h; holes -= h; known += h }
            advance()
            ledgerCallback()
        }

        /** The chain is replaced from [from], and the scan goes back to it (BRCFScanLedgerRewindTo and the re-Init). */
        fun rebuild(from: Int) {
            log.append(" rebuild@$from")
            everRebuilt = true
            tip = from - 1
            val band = abandoned
            if (from <= scanned) { scanned = from - 1; requested = minOf(requested, from - 1) }
            val frontier = scanned + 1
            val at = minOf(from, maxOf(frontier, band))
            start = at; scanned = at - 1; requested = at - 1
            abandoned = if (band <= at) band else if (frontier < at) at else 0
            tip = at - 1
            holes.clear(); waiting.clear()
            ledgerCallback()
        }

        fun lowestLie(): Int = (1..tip).firstOrNull { !honest[it] } ?: (tip + 1)

        fun surface() {
            val floor = scanned + 1 + r.nextInt(3)
            if (floor > requested || floor <= abandoned) return
            for (h in maxOf(scanned + 1, abandoned)..<floor) surfaced += h
            holes.removeIf { it < floor }; waiting.removeIf { it < floor }
            abandoned = floor
            advance()
            log.append(" surface<$floor")
        }

        fun step() {
            when (r.nextInt(12)) {
                in 0..2 -> headers(lying = r.nextInt(3) == 0)
                in 3..5 -> filters()
                in 6..7 -> blocks()
                8 -> if (tip > 0) rebuild(1 + r.nextInt(lowestLie()))
                9 -> if (surfaces && r.nextInt(4) == 0) surface()
                else -> Unit
            }
        }

        private fun mayDie(where: String) {
            check(where)
            if (killsOn && r.nextInt(25) == 0) { log.append(" KILL:$where"); throw Killed() }
        }

        private fun meanwhile() { if (killsOn) repeat(r.nextInt(3)) { step() } }

        private var everRebuilt = false

        fun save(gateOpen: Boolean, failing: Int) {
            log.append(" save(${if (gateOpen) "open" else "shut"},$failing)")
            val o = CfStateFlush.flush(
                pending,
                ledger = CfStateFlush.Store({ false }) { bytes, _ -> rethrowing {
                    meanwhile(); mayDie("before ledger")
                    if (r.nextInt(100) < failing) {
                        if (r.nextInt(4) == 0) dLedger = bytes        // replaced, and only then the failure (DurableFile)
                        StoreWrite.FAILED
                    } else {
                        checkMark(dLedger, bytes)
                        dLedger = bytes
                        log.append(" [ledger need=${CfScanLedgerStore.lowestNeeded(bytes)} claims<=${CfScanLedgerStore.requested(bytes)}]")
                        mayDie("after ledger"); meanwhile(); StoreWrite.LANDED
                    }
                } },
                checkpointGate = {
                    rethrowing {
                        meanwhile()
                        gateOpen.also { if (it) { dKnown = known.toSet(); mayDie("after checkpoint") } }
                    }
                },
                headers = CfStateFlush.Store({ false }) { bytes, _ -> rethrowing {
                    meanwhile()
                    if (ledgerOnly && killsOn) StoreWrite.FAILED
                    else if (r.nextInt(100) < failing) { if (r.nextInt(4) == 0) dHeaders = bytes; StoreWrite.FAILED }
                    else { dHeaders = bytes; log.append(" [headers<=${storedTip()}]"); mayDie("after headers"); StoreWrite.LANDED }
                } },
                beforeHeaders = { rethrowing { meanwhile() } },
            )
            died?.let { died = null; throw it }
            check("after save")
            // Only a write that fails keeps headers back: never a refused checkpoint, and never a rebuild.
            if (failing == 0 && !ledgerOnly) assertTrue("headers are kept back:$log", o.headers != StoreWrite.FAILED)
            // Nor do headers that do not land keep a ledger back, unless the chain was rebuilt.
            if (ledgerOnly && !everRebuilt) assertTrue("the ledger is kept back:$log", o.ledger != StoreWrite.FAILED)
        }

        /** The flush turns what a write throws into a failure. A kill is not one: nothing more of the save runs. */
        private var died: Killed? = null
        private fun <T> rethrowing(body: () -> T): T {
            died?.let { throw it }
            return try { body() } catch (k: Killed) { died = k; throw k }
        }

        fun restart() {
            log.append(" RESTART")
            check("restart")
            waiting.clear(); newProcess()
            known = dKnown.toMutableSet()
            tip = storedTip(); honest = BooleanArray(n + 1) { it in 1..tip && storedHonest(it) }
            val b = dLedger?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
            holes = sortedSetOf()
            if (b == null) { start = 1; scanned = 0; requested = 0; abandoned = 0; return }
            start = b.getInt(8); scanned = b.getInt(12); requested = b.getInt(16); abandoned = b.getInt(20)
            for (i in 0 until b.getInt(24)) holes += b.getInt(28 + 6*i)
            // BRPeerManagerCFLedgerRestore: nothing above the restored chain is claimed
            if (requested > tip) {
                holes.removeIf { it > tip }; requested = tip; scanned = minOf(scanned, tip); start = minOf(start, tip + 1)
                abandoned = minOf(abandoned, tip + 1)
                advance()
            }
        }

        fun check(where: String) {
            val b = dLedger?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) } ?: return
            val need = b.getInt(28 + 6*b.getInt(24)).let { b.getInt(12) + 1 }
            if (b.getInt(12) + 1 < b.getInt(8) || b.getInt(16) < b.getInt(12)) fail("not a ledger the preflight reads, $where:$log")
            val open = (0 until b.getInt(24)).map { b.getInt(28 + 6*it) }.toSet()
            for (h in 1..b.getInt(16)) {
                if (h in open || h in dKnown) continue
                if (h > storedTip() || !storedHonest(h)) continue
                if (h in surfaced) continue
                fail("height $h is claimed (resume $need, requested ${b.getInt(16)}) and nothing backs it, $where:$log")
            }
        }

        fun finish() {
            killsOn = false
            restart()
            rebuild(lowestLie())
            repeat(200) {
                headers(lying = false); filters(); blocks()
                if (it % 20 == 0) save(gateOpen = true, failing = 0)
            }
            val lost = payments - known - surfaced
            assertTrue("payments $lost are never found:$log", lost.isEmpty())
            assertTrue("the scan does not run out:$log", scanned == n)
        }
    }

    private fun run(seed: Long, gateOpen: (Random) -> Boolean) {
        val r = Random(seed)
        val w = World(r)
        val failing = listOf(0, 0, 30)[r.nextInt(3)]
        repeat(80) {
            try {
                if (r.nextInt(4) == 0) w.save(gateOpen(r), failing) else w.step()
                if (r.nextInt(40) == 0) w.restart()
            } catch (_: Killed) { w.restart() }
        }
        w.finish()
    }

    /** Every seed; what is reported is the shortest script that fails. */
    private fun everySeed(script: (Long) -> Unit) {
        val failures = (1L..SEEDS).mapNotNull { seed ->
            try { script(seed); null } catch (e: AssertionError) { "seed $seed: ${e.message}" }
        }
        if (failures.isNotEmpty()) fail("${failures.size} of $SEEDS scripts fail; the shortest, ${failures.minByOrNull { it.length }}")
    }

    @Test fun `no order of moves, saves, refusals, kills and restarts breaks the invariant or loses a payment`() {
        everySeed { seed -> run(seed) { it.nextInt(3) > 0 } }
    }

    @Test fun `nor for a wallet whose checkpoint is refused from some point on`() {
        everySeed { seed -> var left = 1 + (seed % 7).toInt(); run(seed) { left-- > 0 } }
    }

    /** No space for the headers, a file of megabytes, while the small ledger still fits. */
    @Test fun `nor does a wallet whose headers never land lose its ledger`() {
        everySeed { seed ->
            val r = Random(seed)
            val w = World(r, ledgerOnly = true)
            repeat(40) {
                try { if (r.nextInt(3) == 0) w.save(gateOpen = true, failing = 0) else w.step() } catch (_: Killed) { w.restart() }
            }
            w.finish()
        }
    }

    private companion object { const val SEEDS = 20_000L }
}
