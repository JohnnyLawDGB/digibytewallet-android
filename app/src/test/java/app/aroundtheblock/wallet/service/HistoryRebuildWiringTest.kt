package app.aroundtheblock.wallet.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rebuild transaction history once after an update — the app-side wiring: the scan floor the
 * rebuild leaves behind lowers `cf_birth_height` (never raises it), and the rebuild runs at
 * process start before any service can read the sync state.
 */
class HistoryRebuildWiringTest {

    // ── floor: pure function ─────────────────────────────────────────────

    @Test fun noHint_doesNothing() {
        assertEquals(FloorHintStep(), floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 22_650_000L, floorHint = 0L))
    }

    @Test fun walletNotLoaded_keepsTheHint_andWritesNothing() {
        assertEquals(FloorHintStep(), floorHintStep(walletLoaded = false, anchor = 0L, persistedBirth = 22_650_000L, floorHint = 19_500_000L))
    }

    @Test fun anchorAboveTheHint_keepsTheHint_andWritesNothing() {
        assertEquals(
            FloorHintStep(anchorAboveHint = true),
            floorHintStep(walletLoaded = true, anchor = 22_650_000L, persistedBirth = 22_650_000L, floorHint = 19_500_000L),
        )
        assertEquals(
            FloorHintStep(anchorAboveHint = true),
            floorHintStep(walletLoaded = true, anchor = 21_500_000L, persistedBirth = null, floorHint = 19_500_000L),
        )
    }

    @Test fun anchorAtOrBelowTheHint_lowersAHigherFloorToTheAnchor_andClearsTheHint() {
        assertEquals(
            FloorHintStep(setBirth = 19_000_000L, clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 22_650_000L, floorHint = 19_500_000L),
        )
        assertEquals(
            FloorHintStep(setBirth = 19_500_000L, clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_500_000L, persistedBirth = 22_650_000L, floorHint = 19_500_000L),
        )
    }

    @Test fun noPersistedFloor_persistsTheAnchor() {
        assertEquals(
            FloorHintStep(setBirth = 19_000_000L, clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = null, floorHint = 19_500_000L),
        )
    }

    @Test fun aFloorAlreadyAtOrBelowTheAnchor_staysAsItIs() {
        assertEquals(
            FloorHintStep(clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 15_000_000L, floorHint = 19_500_000L),
        )
        assertEquals(
            FloorHintStep(clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 19_000_000L, floorHint = 19_500_000L),
        )
    }

    @Test fun aFloorBetweenTheAnchorAndTheHint_goesDownToTheAnchor() {
        // The anchor was chosen from the floor time, which also covers unconfirmed records whose
        // block may be below the hint: the scan starts at the anchor.
        assertEquals(
            FloorHintStep(setBirth = 19_000_000L, clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 19_500_000L, floorHint = 19_500_000L),
        )
    }

    // ── floor time alone (no floor height) ───────────────────────────────

    @Test fun noHintButAFloorPending_lowersAHigherFloorToTheAnchor() {
        assertEquals(
            FloorHintStep(setBirth = 19_000_000L, clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 22_650_000L, floorHint = 0L, floorPending = true),
        )
        assertEquals(
            FloorHintStep(setBirth = 19_000_000L, clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = null, floorHint = 0L, floorPending = true),
        )
        assertEquals(
            FloorHintStep(removeBirth = true, clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 0L, persistedBirth = 22_650_000L, floorHint = 0L, floorPending = true),
        )
        assertEquals(
            FloorHintStep(clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 15_000_000L, floorHint = 0L, floorPending = true),
        )
    }

    @Test fun noHintAndNothingPending_doesNothing() {
        assertEquals(FloorHintStep(), floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 22_650_000L, floorHint = 0L, floorPending = false))
    }

    @Test fun aPendingFloor_waitsForTheWallet() {
        assertEquals(FloorHintStep(), floorHintStep(walletLoaded = false, anchor = 0L, persistedBirth = 22_650_000L, floorHint = 0L, floorPending = true))
    }

    @Test fun genesisAnchor_isAValidAnchor_notAnUnloadedWallet() {
        // A higher persisted floor cannot be lowered to 0 by writing it: removing the pref makes
        // the scan start fall back to the wallet birth, which is the genesis anchor.
        assertEquals(
            FloorHintStep(removeBirth = true, clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 0L, persistedBirth = 22_650_000L, floorHint = 19_500_000L),
        )
        assertEquals(
            FloorHintStep(clearHint = true),
            floorHintStep(walletLoaded = true, anchor = 0L, persistedBirth = null, floorHint = 19_500_000L),
        )
    }

    @Test fun theResultFeedsTheExistingBirthChoice_atOrBelowTheHint() {
        val step = floorHintStep(walletLoaded = true, anchor = 19_000_000L, persistedBirth = 22_650_000L, floorHint = 19_500_000L)
        val persisted = if (step.removeBirth) null else step.setBirth ?: 22_650_000L
        val start = compactFilterBirthHeight(wasSynced = false, savedTip = 0L, walletBirth = 19_000_000L, persistedBirth = persisted)
        assertTrue(start <= 19_500_000L)
    }

    /** A store whose refused commit stays in memory, as the platform's does. */
    private class Store(val memory: HashMap<String, Long>, var refuse: Boolean) {
        val prefs: android.content.SharedPreferences = io.mockk.mockk {
            io.mockk.every { contains(any()) } answers { memory.containsKey(firstArg<String>()) }
            io.mockk.every { getLong(any(), any()) } answers { memory[firstArg<String>()] ?: secondArg() }
            io.mockk.every { edit() } answers {
                val e = io.mockk.mockk<android.content.SharedPreferences.Editor>()
                io.mockk.every { e.putLong(any(), any()) } answers { memory[firstArg()] = secondArg(); e }
                io.mockk.every { e.remove(any()) } answers { memory.remove(firstArg<String>()); e }
                io.mockk.every { e.commit() } answers { !refuse }
                e
            }
        }
    }

    @Test fun aFloorWriteThatDidNotLandIsPutBack_soTheNextSyncInTheProcessDoesNotForgetTheHint() {
        val key = "cf_birth_height"
        for (old in listOf<Long?>(22_650_000L, null)) {
            val store = Store(HashMap<String, Long>().apply { if (old != null) put(key, old) }, refuse = true)
            fun sync(): Pair<FloorHintStep, Boolean> {
                val step = floorHintStep(true, 19_000_000L, if (store.prefs.contains(key)) store.prefs.getLong(key, 0L) else null, 19_500_000L)
                return step to applyFloorHintStep(store.prefs, key, step)
            }
            repeat(2) { assertEquals("sync $it took the refused write for done", FloorHintStep(setBirth = 19_000_000L, clearHint = true) to false, sync()) }
            assertEquals(old, store.memory[key])
            store.refuse = false
            assertTrue(sync().second)
            assertEquals(19_000_000L, store.memory[key])
        }
        val store = Store(hashMapOf(key to 5L), refuse = true)
        assertEquals(false, applyFloorHintStep(store.prefs, key, FloorHintStep(removeBirth = true, clearHint = true)))
        assertEquals(5L, store.memory[key])
        assertTrue("nothing to write", applyFloorHintStep(store.prefs, key, FloorHintStep(clearHint = true)))
    }

    // ── call sites ───────────────────────────────────────────────────────

    private val app: String by lazy { File("src/main/java/app/aroundtheblock/wallet/DigiByteApp.kt").readText() }
    private val service: String by lazy { File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText() }

    @Test fun theRebuildRunsAtProcessStart_afterTheNetworkAndBootGuard_beforeAnyWork() {
        val onCreate = app.substring(app.indexOf("override fun onCreate()"))
        val net = onCreate.indexOf("applyNetworkSelection()")
        val guard = onCreate.indexOf("BootGuard.recoverFrom")
        val run = onCreate.indexOf("HistoryRebuildOnUpgrade.runAtProcessStart(")
        val work = onCreate.indexOf("scheduleBackgroundSync()")
        assertTrue("scanner is blind", net >= 0 && guard >= 0 && work >= 0)
        assertTrue("the rebuild does not run in onCreate", run >= 0)
        assertTrue("the rebuild must run after the network is selected", run > net)
        assertTrue("the rebuild must run after the boot guard", run > guard)
        assertTrue("the rebuild must run before any background work is scheduled", run < work)
        assertTrue("a throw must not stop the app starting", onCreate.substring(net, run).contains("runCatching"))
    }

    @Test fun theServiceCarriesTheFloorIntoTheBirthBeforeItPicksTheScanStart() {
        val hint = service.indexOf("HistoryRebuildOnUpgrade.floorHint(")
        val firstBirth = service.indexOf("compactFilterBirthHeight(")
        assertTrue("scanner is blind", firstBirth >= 0)
        assertTrue("the floor hint is not consumed", hint >= 0)
        assertTrue("the floor hint must be applied before the scan start is chosen", hint < firstBirth)
        val between = service.substring(hint, firstBirth)
        assertTrue("the step is not the pure function", between.contains("floorHintStep("))
        assertTrue("gated on a loaded wallet, not on a non-zero anchor", between.contains("NativeBridge.isWalletLoaded()"))
        assertTrue("a floor time alone is applied too", between.contains("HistoryRebuildOnUpgrade.floorPending("))
        assertTrue(between.contains("floorHint > 0L || floorPending"))
        assertTrue(between.contains("birthKey"))
        val clear = between.indexOf("HistoryRebuildOnUpgrade.clearFloorHint(")
        assertTrue(clear >= 0)
        assertTrue("the hint is cleared only when the step says so", between.substring(0, clear).contains("if (step.clearHint && landed)"))
    }

    private fun startSyncBody(): String {
        val start = service.indexOf("private suspend fun startSyncWithTor()")
        return service.substring(start, service.indexOf("\n    private ", start + 1).let { if (it < 0) service.length else it })
    }

    @Test fun theRoomTableIsClearedBeforeThePeerManagerMayRun() {
        val b = startSyncBody()
        val clear = b.indexOf("HistoryRebuildOnUpgrade.clearRoomTransactionsIfPending(")
        val gate = b.indexOf("NativeBridge.markSavedBlocksLoadComplete()")
        assertTrue("scanner is blind", gate >= 0)
        assertTrue("the Room table is not cleared after a rebuild", clear >= 0)
        assertTrue("clear before the peer manager can deliver transactions", clear < gate)
        assertTrue(b.substring(clear, gate).contains("transactionDao.deleteAll()"))
    }

    @Test fun theOwnershipPruneSitsBehindTheMaintenanceGate() {
        assertTrue("an ungated reconcile call remains", !service.contains("reconcileAssetRowsLocally()"))
        val call = service.indexOf("reconcileAssetRowsLocally(pruneUnowned = pruneGateOpen)")
        assertTrue("the reconcile does not take the gate", call >= 0)
        val gate = service.lastIndexOf("val pruneGateOpen = assetPruneGateOpen(", call)
        assertTrue("the gate is not computed before the reconcile", gate in 0 until call)
    }

    @Test fun everyPruneGateCallPassesTheScanFrontierAndTheHeaderTip() {
        val sites = Regex("""assetPruneGateOpen\(""").findAll(service).map { it.range.first }.toList()
        assertTrue("scanner is blind", sites.isNotEmpty())
        for (at in sites) {
            val window = service.substring(at, minOf(service.length, at + 900))
            val scan = Regex("""scanFrontier = ([^,\n]+)""").find(window)?.groupValues?.get(1)?.trim()
            val tip = Regex("""headerTip = ([^,\n]+)""").find(window)?.groupValues?.get(1)?.trim()
            assertTrue("a prune gate call without the scan frontier at $at", scan != null && scan != "0L")
            assertTrue("a prune gate call without the header tip at $at", tip != null && tip != "0L")
        }
    }
}
