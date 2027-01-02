package app.aroundtheblock.wallet

import android.content.Context
import app.aroundtheblock.wallet.core.db.DatabaseOpenMark
import java.io.File

/**
 * Startup crash-loop breaker. Survives NATIVE crashes (SIGSEGV/SIGABRT) that a
 * try/catch can't — e.g. corrupt `saved_blocks` bytes fed to the native block
 * deserializer, or a corrupt encrypted DB — by detecting the failure on the
 * NEXT launch instead of trying to catch the signal.
 *
 * Mechanism: [beginBoot] bumps an on-disk counter (committed synchronously)
 * at the very start of Application.onCreate, before any risky native/DB work.
 * [markBootHealthy] resets it once the process has run stably past the risky
 * window. If a boot dies mid-startup the counter is never reset, so the next
 * launch sees the elevated count and recovers by wiping regenerable data —
 * graduated so the cheap fix is tried first, and the wallet seed/PIN are NEVER
 * touched (see [StaleDataWiper]).
 *
 * Counter semantics (a boot that completes healthily nets to 0):
 *   >= [THRESHOLD_BLOBS] dead boots  -> wipe saved sync state (header re-sync)
 *   >= [THRESHOLD_DB]    of them known crashes -> also set the encrypted DB aside
 *
 * ## What a death has to be for the database to be set aside (BOOTGUARD-NO-EXIT-REASON)
 *
 * The database holds what the chain cannot give back (sign-in history), and a copy set aside is not brought back.
 * Below Android 11 the platform does not say how a process ended: a swipe from recents, a low-memory kill and a
 * native crash look the same ([Death.UNKNOWN]). Such a death counts for the sync state, which can be downloaded
 * again, and never for the database. The database goes only on
 *   - known crashes ([Death.CRASH]: Android's exit record, or below it the mark [noteUncaughtExceptions] leaves), or
 *   - [DatabaseOpenMark.DEATHS_THAT_POINT_HERE] starts in a row that ended inside the opening of the database itself.
 * So below Android 11 a native crash or a hang AFTER the open has answered no longer sets the database aside, however
 * often it comes back: it cannot be told from a kill. (SQLCipher authenticates every page it reads, so a damaged one
 * is an exception, not a native crash.)
 * The user's notes and contacts are not in it (`UserRecordsStore`, a file of its own); nothing here touches them.
 *
 * ## Restore-crash bracket ([beginRestore]/[markRestoreHealthy]/[recoverFromCrashedRestoreIfNeeded])
 *
 * The counter above only catches crashes in the PRE-unlock startup window (native
 * lib load, DB open) — [markBootHealthy] fires ~12s after onCreate, well before a
 * user has usually unlocked. A corrupt persisted blob that only crashes the
 * POST-unlock wallet-restore (`restoreWalletFromBytes` / `loadSavedBlocks` fed a
 * corrupt `saved_transactions`/`saved_blocks` blob) would crash AFTER that timer
 * already reset `pending_boots`, so it would never trip the counter above and the
 * device would crash on every launch forever.
 *
 * This is a SEPARATE flag/counter (`restore_pending` / `restore_known_crashes`),
 * distinct from `pending_boots`, bracketing specifically the post-unlock restore:
 *   1. [beginRestore] sets `restore_pending = true` (commit) at the START of the
 *      restore, before `restoreWalletFromBytes`/`loadSavedBlocks` run.
 *   2. [markRestoreHealthy] clears it once the restore's risky window has
 *      genuinely completed (after `loadSavedBlocks` returns, not just after
 *      `restoreWalletFromBytes` — the corrupt-blob crash lives in the block
 *      deserializer).
 *   3. [recoverFromCrashedRestoreIfNeeded], called in `onCreate` right after
 *      [beginBoot] (before any UI/unlock can start a restore), checks whether
 *      `restore_pending` was STILL true — meaning a restore began last launch and
 *      never reached step 2, i.e. it crashed. If so it wipes the corrupt sync
 *      blobs (escalating to the DB on a repeat known crash) and clears the flag.
 *
 * IDLE-SAFETY INVARIANT: if [beginRestore] was never called (the user opened the
 * app and never unlocked), `restore_pending` stays false, so
 * [recoverFromCrashedRestoreIfNeeded] is a pure no-op ([RestoreRecovery.None]). A
 * user idling on the lock screen across launches is NEVER wiped.
 */
object BootGuard {
    private const val KEY_PENDING = "pending_boots"
    /** How many of [KEY_PENDING]'s dead boots are known crashes. */
    private const val KEY_CRASHED_BOOTS = "crashed_boots"
    private const val KEY_RESTORE_PENDING = "restore_pending"
    /** Restores that ended in a known crash, in a row. Not `restore_crash_count`: up to 4.1.6 that counted swipes too. */
    private const val KEY_RESTORE_CRASH_COUNT = "restore_known_crashes"
    private const val PREFS = DatabaseOpenMark.PREFS
    private const val EXCEPTION_MARK = "boot_guard_uncaught_exception"

    /** Dead boots before the first (cheap) recovery. 2 so a single one-off crash
     *  (a fluke OOM/ANR-kill in the risky window) doesn't cost an unnecessary
     *  re-sync; a genuinely corrupt store crashes every boot and trips this fast. */
    const val THRESHOLD_BLOBS = 2

    /** Known crashes at start before the DB is set aside too (sync-blob wipe didn't help). */
    const val THRESHOLD_DB = 4

    /** Reset the counter this long after onCreate. Any early-startup crash (native
     *  lib load, DB open, saved-blocks deserialize) kills the whole process well
     *  within this window, so the reset never fires for a crashing boot. */
    const val HEALTHY_AFTER_MS = 12_000L

    /** Known restore crashes before the DB is set aside too (mirrors [THRESHOLD_DB]'s
     *  role for the boot counter, but scoped to the restore bracket — a repeat
     *  restore crash means the sync-blob wipe alone didn't fix it). */
    const val RESTORE_THRESHOLD_DB = 2

    /** What [recoverFromCrashedRestoreIfNeeded] wiped, if anything. */
    sealed class RestoreRecovery {
        /** No crashed restore was pending — nothing was touched. */
        data object None : RestoreRecovery()
        /** A crashed restore was pending; sync blobs were wiped. */
        data object Sync : RestoreRecovery()
        /** A known restore crash for the >=2nd time; sync blobs wiped, DB set aside. */
        data object SyncAndDb : RestoreRecovery()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Whether the process before this one ended in a way that can mean a crash loop (4.1.3). Before this, a start
     * that never reached [markBootHealthy] counted as a dead boot whatever ended it -- and on Android 11+ most such
     * starts are not crashes at all: WorkManager starts the app in the background, the job finishes in a fraction
     * of a second, the process goes cached and is frozen before the 12-second timer runs, and the low-memory
     * killer ends it later. Two of those in a row wiped the sync state, and the wallet re-synced from its birth
     * height (reproduced on the API 35 emulator; seen twice on a Galaxy S25 Ultra).
     *
     * [lastExitReason] is the newest `ApplicationExitInfo.reason` for this app's main process, or null when the
     * platform cannot say (below API 30, or no record): then the death counts, for the sync state only. A Java or
     * native crash, an ANR or an initialization failure counts; anything else (low memory, the freezer, a user
     * swipe, a background kill, an update) does not.
     */
    internal fun previousDeathCounts(lastExitReason: Int?): Boolean = deathOf(lastExitReason, false) != Death.HARMLESS

    /** What ended the process before this one. [UNKNOWN]: a native crash and a kill cannot be told apart. */
    private enum class Death { CRASH, UNKNOWN, HARMLESS }

    private fun deathOf(exitReason: Int?, exceptionMarked: Boolean): Death = when (exitReason) {
        null -> if (exceptionMarked) Death.CRASH else Death.UNKNOWN
        REASON_CRASH, REASON_CRASH_NATIVE, REASON_ANR, REASON_INITIALIZATION_FAILURE -> Death.CRASH
        else -> Death.HARMLESS
    }

    private fun exceptionMark(context: Context) = File(context.filesDir, EXCEPTION_MARK)

    private fun previousDeath(context: Context): Death =
        deathOf(lastExitReason(context), runCatching { exceptionMark(context).exists() }.getOrDefault(false))

    /**
     * Below Android 11: from here on an uncaught exception leaves a mark for the next start, then ends the process as
     * it always did. A file, not a preference: the thread that failed may hold what a preference write waits for.
     * Call after [recoverFromCrashedRestoreIfNeeded], which takes the previous start's mark away.
     */
    fun noteUncaughtExceptions(context: Context) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) return
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try {
                exceptionMark(context).createNewFile()
            } catch (_: Throwable) {
                // No mark: the death reads as unknown, and the database stays.
            }
            before?.uncaughtException(thread, failure)
        }
    }

    // android.app.ApplicationExitInfo.REASON_* (API 30), as values so the decision runs on a plain JVM.
    internal const val REASON_CRASH = 4
    internal const val REASON_CRASH_NATIVE = 5
    internal const val REASON_ANR = 6
    internal const val REASON_INITIALIZATION_FAILURE = 7

    /** The newest exit reason of this app's main process, or null when the platform cannot say. */
    private fun lastExitReason(context: Context): Int? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        return runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java) ?: return null
            am.getHistoricalProcessExitReasons(context.packageName, 0, 8)
                .firstOrNull { it.processName == context.packageName }
                ?.reason
        }.getOrNull()
    }

    /**
     * Call FIRST in Application.onCreate. Recovers if prior boots died, then
     * records this boot attempt durably (commit, not apply) before any risky
     * init runs. Every recovery here preserves the seed + PIN, notes and contacts.
     */
    fun beginBoot(context: Context) {
        val p = prefs(context)
        val counted = p.getInt(KEY_PENDING, 0)
        // A start that never reached markBootHealthy is a dead boot only if its process crashed (see
        // previousDeathCounts): a background start the system froze and then killed is not one, and the run of
        // dead boots it would have extended starts over.
        val opening = DatabaseOpenMark(context)
        val death = if (counted > 0 || opening.deaths() > 0) previousDeath(context) else Death.UNKNOWN
        if (death == Death.HARMLESS) {
            android.util.Log.i("BootGuard", "previous start ended without a crash; not a dead boot")
            opening.clear()
        }
        val pending = if (death == Death.HARMLESS) 0 else counted
        val crashes = if (pending == 0) 0 else p.getInt(KEY_CRASHED_BOOTS, 0) + (if (death == Death.CRASH) 1 else 0)
        val diesOpeningDatabase = opening.deaths() >= DatabaseOpenMark.DEATHS_THAT_POINT_HERE

        if (pending >= THRESHOLD_BLOBS) {
            android.util.Log.e("BootGuard",
                "SAFE MODE: $pending consecutive dead boots — wiping sync state (seed preserved)")
            StaleDataWiper.wipeSyncBlobs(context)
        }
        if (crashes >= THRESHOLD_DB || diesOpeningDatabase) {
            android.util.Log.e("BootGuard",
                "SAFE MODE: $pending consecutive dead boots, $crashes known crashes, ${opening.deaths()} while opening " +
                    "the database — setting the DB aside (seed preserved)")
            StaleDataWiper.wipeDatabase(context)
            opening.clear()
        }

        // Record this attempt durably BEFORE any risky work, so a crash below
        // leaves the counter elevated for the next launch to see.
        p.edit().putInt(KEY_PENDING, pending + 1).putInt(KEY_CRASHED_BOOTS, crashes).commit()
    }

    /**
     * Call once the process has cleared the risky startup window (from a delayed
     * task in onCreate, and eagerly after saved blocks load successfully). Resets
     * the counter so healthy boots never accumulate toward a wipe.
     */
    fun markBootHealthy(context: Context, sync: Boolean = false) {
        val p = prefs(context)
        if (p.getInt(KEY_PENDING, 0) != 0) {
            android.util.Log.i("BootGuard", "Boot healthy — clearing crash-loop counter")
            // sync: the caller is about to end the process, which could lose an apply().
            val edit = p.edit().putInt(KEY_PENDING, 0).putInt(KEY_CRASHED_BOOTS, 0)
            if (sync) edit.commit() else edit.apply()
        }
    }

    /**
     * Call at the START of the post-unlock wallet restore (the entry of
     * `WalletManager.restoreFromDisk()`), before `restoreWalletFromBytes` or any
     * other risky native deserialization runs. Committed synchronously so a
     * crash immediately after this call still leaves `restore_pending = true`
     * on disk for [recoverFromCrashedRestoreIfNeeded] to see on the next launch.
     */
    fun beginRestore(context: Context) {
        prefs(context).edit().putBoolean(KEY_RESTORE_PENDING, true).commit()
    }

    /**
     * Call AFTER the restore's risky window has genuinely completed — i.e. after
     * `restoreWalletFromBytes` succeeds AND the first `loadSavedBlocks` call in
     * `SyncService.startSyncWithTor` returns (that's where a corrupt
     * `saved_blocks` blob actually crashes the native block deserializer).
     * Clears `restore_pending` and resets `restore_known_crashes` so a healthy
     * restore never accumulates toward the escalated DB wipe.
     */
    fun markRestoreHealthy(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_RESTORE_PENDING, false) || p.getInt(KEY_RESTORE_CRASH_COUNT, 0) != 0) {
            android.util.Log.i("BootGuard", "Restore healthy — clearing restore-crash bracket")
            p.edit()
                .putBoolean(KEY_RESTORE_PENDING, false)
                .putInt(KEY_RESTORE_CRASH_COUNT, 0)
                .apply()
        }
    }

    /**
     * Whether a crash now would be taken for a corrupt wallet by nobody: this start is counted healthy, and no
     * restore is being watched. Until then no stranger's file is fetched or opened: one that kills the process
     * would cost the user the sync state, or the database (the media player's design, 4.8).
     */
    fun settled(context: Context): Boolean =
        prefs(context).let { it.getInt(KEY_PENDING, 0) == 0 && !it.getBoolean(KEY_RESTORE_PENDING, false) }

    /**
     * Call in `Application.onCreate` immediately after [beginBoot], before the
     * UI/unlock flow can start a restore. If `restore_pending` is STILL true, a
     * restore started last launch and never reached [markRestoreHealthy] — it
     * died. Wipes the sync blobs (and sets the DB aside on a repeat known
     * crash, [RESTORE_THRESHOLD_DB]), clears the flag, and reports what
     * was healed.
     *
     * IDLE-SAFETY: if `restore_pending` is false — [beginRestore] was never
     * called because the user never unlocked — this is a pure no-op that
     * returns [RestoreRecovery.None]. See the class doc's idle-safety invariant.
     */
    fun recoverFromCrashedRestoreIfNeeded(context: Context): RestoreRecovery =
        try {
            recoverFromCrashedRestore(context)
        } finally {
            // Read by beginBoot and here, and about the previous start only.
            runCatching { exceptionMark(context).delete() }
        }

    private fun recoverFromCrashedRestore(context: Context): RestoreRecovery {
        val p = prefs(context)
        if (!p.getBoolean(KEY_RESTORE_PENDING, false)) {
            return RestoreRecovery.None
        }
        // A restore that never reached markRestoreHealthy crashed only if its process did (previousDeathCounts):
        // one the system killed mid-restore (low memory, a swipe) is not a corrupt store, and wiping it costs a
        // full re-sync from the wallet's birth.
        val death = previousDeath(context)
        if (death == Death.HARMLESS) {
            android.util.Log.i("BootGuard", "restore did not finish, but its process did not crash; nothing wiped")
            p.edit().putBoolean(KEY_RESTORE_PENDING, false).commit()
            return RestoreRecovery.None
        }

        val crashCount = p.getInt(KEY_RESTORE_CRASH_COUNT, 0) + (if (death == Death.CRASH) 1 else 0)
        val recovery: RestoreRecovery
        if (death == Death.CRASH && crashCount >= RESTORE_THRESHOLD_DB) {
            android.util.Log.e("BootGuard",
                "RESTORE SAFE MODE: post-unlock restore crashed $crashCount time(s) — " +
                    "wiping sync state, setting the DB aside (seed preserved)")
            StaleDataWiper.wipeSyncBlobs(context)
            StaleDataWiper.wipeDatabase(context)
            recovery = RestoreRecovery.SyncAndDb
        } else {
            android.util.Log.e("BootGuard",
                "RESTORE SAFE MODE: post-unlock restore died ($death) — wiping sync state (seed preserved)")
            StaleDataWiper.wipeSyncBlobs(context)
            recovery = RestoreRecovery.Sync
        }

        // Clear the pending flag but persist the escalated crash count — a
        // subsequent healthy restore (markRestoreHealthy) resets it to 0.
        p.edit()
            .putBoolean(KEY_RESTORE_PENDING, false)
            .putInt(KEY_RESTORE_CRASH_COUNT, crashCount)
            .commit()

        return recovery
    }
}
