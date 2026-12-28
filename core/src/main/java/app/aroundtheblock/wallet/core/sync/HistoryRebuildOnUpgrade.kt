package app.aroundtheblock.wallet.core.sync

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.StoreScope
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.core.wallets.storageSuffix
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Rebuild the transaction history from the chain once, on the first launch of this build.
 *
 * A transaction cache (`saved_transactions`) written by an earlier build is discarded before the
 * wallet loads it, and the history is re-derived by the normal compact-filter scan, the same path
 * the manual "Full rebuild from chain" uses. Both carry the scan floor down to what the old cache
 * held ([floorFromDiscardedCache]: [KEY_FLOOR_HINT], the oldest confirmed height; [KEY_FLOOR_TIME],
 * the oldest record time, confirmed or not, bounded by the checkpoint at or below that height), never
 * only the wallet's birth: a bogus low floor costs a longer scan, a floor that is too high would hide
 * history. Differences from the manual rebuild:
 *  - it runs at process start, before any service or unlock, so nothing stale survives in memory;
 *  - recorded-send metadata ([OutgoingTxStore]) is kept;
 *  - it is deferred while one of the wallet's own recorded sends is not settled (the scan cannot
 *    re-learn an unconfirmed transaction), for at most [DEFER_CAP_MS] from the first deferral.
 *
 * NATIVE-FOREIGN-FAMILIES: the same runner retries an owed account scan at start
 * ([KEY_ACCOUNTS_COVERED], [KEY_ACCOUNTS_SCAN_FLOOR], [AccountScanPolicy]): owed with a floor stored
 * is an armed rerun, before anything loads the cache.
 *
 * It runs to completion once per network. [KEY_IN_PROGRESS] is committed before anything is
 * cleared, so a process death part-way re-runs the clear rather than skipping it. It never runs for
 * a cache written by this build or later: an empty cache stamps [KEY_DONE], and [markNotNeeded] is
 * called when the cache starts over for a new wallet (create, recover, seed change). The manual
 * rebuild arms a run instead ([armRerun]), so the next start clears whatever was written back.
 *
 * The only native call is the compiled checkpoint-table lookup (no wallet needed); the native
 * library is loaded by the network selection before the start-time call, and a failed lookup
 * falls back to the record times.
 */
object HistoryRebuildOnUpgrade {
    const val TAG = "HistoryRebuild"
    const val PREFS_BASE = "dgb_history_rebuild"
    const val KEY_DONE = "done"
    const val KEY_IN_PROGRESS = "in_progress"
    const val KEY_DEFERRED_SINCE_MS = "deferred_since_ms"
    /** Lowest confirmed block height the discarded cache held (raw height), 0 = none. Consumed by
     *  SyncService when it picks the compact-filter floor. */
    const val KEY_FLOOR_HINT = "floor_hint"
    /** Lowest time (unix seconds) the discarded cache gives: its records' times (confirmed or
     *  not) and the time of the compiled checkpoint at or below [KEY_FLOOR_HINT]; 0 = none. The
     *  header anchor is chosen by time, so this is what lowers it. Kept (never raised) until the
     *  wallet itself changes. */
    const val KEY_FLOOR_TIME = "floor_time"
    /** Set in the same commit as [KEY_IN_PROGRESS] when a run starts: the Room `transactions`
     *  table of this network (read by DigiAsset history) may hold rows written by earlier builds
     *  for the discarded records. Cleared by [clearRoomTransactionsIfPending] at the first sync
     *  start. */
    const val KEY_ROOM_CLEAR_PENDING = "room_clear_pending"
    /** Set in the same commit as [KEY_IN_PROGRESS] when the run recorded a floor (height or
     *  time): the scan start still has to be carried down to the anchor. Needed because a floor
     *  time can exist without a floor height (the oldest records all unconfirmed). Also set by
     *  [requestFloorAtAnchor]. Cleared with the hint by [clearFloorHint] once SyncService applied it. */
    const val KEY_FLOOR_PENDING = "floor_pending"

    /**
     * NATIVE-FOREIGN-FAMILIES (design 8.2): the account trees (`WatchedAccount.storedName`s) this
     * network's stored history was scanned with from a floor. A string set. The clears of a rebuild
     * keep it, and the commit that ends a rebuild's clears writes it. Taken back when the floor is
     * lowered ([setAccountsScanFloor]), when the wallet is opened without its trees or another wallet
     * takes these stores ([dropAccountsCovered]), and erased with this file by the wipe and by wallet
     * removal.
     */
    const val KEY_ACCOUNTS_COVERED = "accounts_covered"
    /**
     * The height the user chose when turning account trees on for a synced wallet: where the scan for
     * them starts. Written before the setting, in its own commit (alone it changes nothing), so a
     * process that dies between the setting and the rebuild can run the rebuild at its next start
     * without asking again. Only ever lowered; 0 or absent = none.
     */
    const val KEY_ACCOUNTS_SCAN_FLOOR = "accounts_scan_floor"
    /**
     * The date (unix seconds) the user chose while the wallet ran on its record's OTHER network, whose
     * heights mean nothing here. Converted to [KEY_ACCOUNTS_SCAN_FLOOR] with this network's own
     * checkpoints at its next start ([convertAccountsScanDate]), in the commit that removes it. While it
     * is here nothing is covered. Scoped and erased with the rest of this file.
     */
    const val KEY_ACCOUNTS_SCAN_DATE = "accounts_scan_date"
    /**
     * The account floor the scan behind [KEY_ACCOUNTS_COVERED] really reached, written in the same commit;
     * absent = not known. A stored floor alone proves nothing: it may be one no scan has run from.
     */
    const val KEY_ACCOUNTS_COVERED_FLOOR = "accounts_covered_floor"
    /** The earliest date converted to a floor here ([convertAccountsScanDate]); dates are compared with it. */
    const val KEY_ACCOUNTS_DATE_SETTLED = "accounts_date_settled"

    /** Matches the default mempool expiry: a send still unconfirmed after this is in no default
     *  mempool, so holding the cache for it any longer buys nothing. */
    const val DEFER_CAP_MS = 14L * 24 * 60 * 60 * 1000

    /** Same record limit as the native loader: the shared one (TX-CKPT-CAP). */
    const val MAX_RECORDS = SavedTransactionsCheckpoint.MAX_RECORDS

    /** TX_UNCONFIRMED (BRTransaction.h): the height of a record that is not in a block. */
    const val UNCONFIRMED_HEIGHT = 0x7fffffffL

    private const val SYNC_PREFS_BASE = "dgb_sync_data"

    enum class Decision { NOT_NEEDED, DEFER, RUN }

    data class State(
        val done: Boolean = false,
        val inProgress: Boolean = false,
        val deferredSinceMs: Long = 0L,
        val floorHint: Long = 0L,
        val floorTime: Long = 0L,
        val floorPending: Boolean = false,
    )

    /**
     * What the old cache holds, read from its framing only (the transactions themselves are not
     * parsed). [declaredCount] is the leading count; [records] is how many whole records follow.
     */
    data class CacheSummary(
        val declaredCount: Long,
        val records: Int,
        val minConfirmedHeight: Long,
        val minRecordTime: Long,
    ) {
        val isEmpty: Boolean get() = declaredCount == 0L

        companion object {
            val EMPTY = CacheSummary(0L, 0, 0L, 0L)
        }
    }

    enum class OutcomeKind { NOT_NEEDED, DEFERRED, RAN }

    /** [discarded] is the number of records in the cache that was discarded (RAN only). */
    data class Outcome(val kind: OutcomeKind, val discarded: Int = 0)

    private val _lastOutcome = MutableStateFlow<Outcome?>(null)

    /** The outcome of the most recent evaluation in this process, null before the first. */
    val lastOutcome: StateFlow<Outcome?> = _lastOutcome.asStateFlow()

    /** Per wallet and network (its [storageSuffix]), the outcome already reached in this process. See [beforeWalletLoad]. */
    private val evaluated = ConcurrentHashMap<String, Outcome>()

    // ── Pure parts ───────────────────────────────────────────────────────────

    /**
     * The decision for one network.
     *  - done → NOT_NEEDED;
     *  - in progress → RUN (resume; pending sends no longer matter, the cache is already partly gone);
     *  - empty cache → NOT_NEEDED (the caller stamps done);
     *  - a recorded send not settled, and no deferral yet or the first one is under
     *    [DEFER_CAP_MS] old → DEFER. A clock that reads earlier than the first deferral is treated
     *    as still deferred, never as expired;
     *  - otherwise RUN.
     */
    fun decide(state: State, cache: CacheSummary, pendingSendCount: Int, nowMs: Long): Decision {
        if (state.done) return Decision.NOT_NEEDED
        if (state.inProgress) return Decision.RUN
        if (cache.isEmpty) return Decision.NOT_NEEDED
        if (pendingSendCount > 0 && stillDeferred(state.deferredSinceMs, nowMs)) return Decision.DEFER
        return Decision.RUN
    }

    /** [decide] over the raw cache bytes (null = absent or undecodable). */
    fun decide(state: State, cacheBytes: ByteArray?, pendingSendCount: Int, nowMs: Long): Decision =
        decide(state, summarize(cacheBytes), pendingSendCount, nowMs)

    internal fun stillDeferred(deferredSinceMs: Long, nowMs: Long): Boolean {
        if (deferredSinceMs <= 0L) return true
        val elapsed = nowMs - deferredSinceMs
        if (elapsed < 0L) return true
        return elapsed < DEFER_CAP_MS
    }

    /**
     * Read the framing of a `saved_transactions` blob (layout of jni_transaction_persist.c: u32
     * count, then per record u32 size, u32 height, u32 timestamp, size bytes; all little-endian).
     * Never throws. Mirrors the native loader's bounds: a count of 0 or above [MAX_RECORDS] loads
     * nothing, and a record whose size runs past the end stops the walk. The floor height comes only
     * from records at a real height (0 < height < [UNCONFIRMED_HEIGHT]); the floor time also from
     * unconfirmed records (height == [UNCONFIRMED_HEIGHT]), whose time is when they were seen.
     */
    fun summarize(bytes: ByteArray?): CacheSummary {
        if (bytes == null || bytes.size <= 4) return CacheSummary.EMPTY
        val count = u32le(bytes, 0)
        if (count == 0L) return CacheSummary.EMPTY
        if (count > MAX_RECORDS) return CacheSummary(count, 0, 0L, 0L)
        var pos = 4L
        var records = 0
        var minHeight = 0L
        var minTime = 0L
        val len = bytes.size.toLong()
        var i = 0L
        while (i < count && pos + 12L <= len) {
            val size = u32le(bytes, pos.toInt())
            val height = u32le(bytes, pos.toInt() + 4)
            val time = u32le(bytes, pos.toInt() + 8)
            pos += 12L
            if (pos + size > len) break
            pos += size
            records++
            if (height in 1L until UNCONFIRMED_HEIGHT) {
                if (minHeight == 0L || height < minHeight) minHeight = height
            }
            if (height in 1L..UNCONFIRMED_HEIGHT && time > 0L && (minTime == 0L || time < minTime)) minTime = time
            i++
        }
        return CacheSummary(count, records, minHeight, minTime)
    }

    /** The floor record after a cache is discarded; [checkpointTime] is what the lookup answered. */
    data class CacheFloor(val height: Long, val time: Long, val checkpointTime: Long) {
        /** SET, not OR'd: it may clear a pending flag that was set (BRScanFloorFromDiscardedCache). */
        val pending: Boolean get() = height > 0L || time > 0L
    }

    /**
     * What a discarded cache leaves in the floor record (the core's BRScanFloorFromDiscardedCache,
     * BRScanFloor.h): the height lowered to the cache's oldest confirmed height; the time lowered to
     * its oldest record time and then to the time of the checkpoint at or below the resulting height
     * (looked up only for a positive height; a lookup that throws answers 0). The one copy of the
     * rule: the one-time rebuild's run and the manual rebuild's [floorFromCache] both use it.
     */
    fun floorFromDiscardedCache(state: State, summary: CacheSummary, checkpointTimeAtOrBelow: (Long) -> Long): CacheFloor {
        val hint = lowerFloor(state.floorHint, summary.minConfirmedHeight)
        val checkpointTime = if (hint > 0L) runCatching { checkpointTimeAtOrBelow(hint) }.getOrDefault(0L) else 0L
        val time = lowerFloor(lowerFloor(state.floorTime, summary.minRecordTime), checkpointTime)
        return CacheFloor(hint, time, checkpointTime)
    }

    /** The lower of two optional (0 = none) floors: a floor is never raised. */
    internal fun lowerFloor(existing: Long, candidate: Long): Long = when {
        existing <= 0L -> candidate.coerceAtLeast(0L)
        candidate <= 0L -> existing
        else -> minOf(existing, candidate)
    }

    private fun u32le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xffL) or
            ((b[off + 1].toLong() and 0xffL) shl 8) or
            ((b[off + 2].toLong() and 0xffL) shl 16) or
            ((b[off + 3].toLong() and 0xffL) shl 24)

    // ── Android runner ───────────────────────────────────────────────────────

    private fun statePrefs(context: Context, scope: WalletScope): SharedPreferences =
        context.getSharedPreferences(WalletStores.prefsName(PREFS_BASE, scope), Context.MODE_PRIVATE)

    private fun syncPrefs(context: Context, scope: WalletScope): SharedPreferences =
        context.getSharedPreferences(WalletStores.prefsName(SYNC_PREFS_BASE, scope), Context.MODE_PRIVATE)

    fun readState(context: Context, scope: WalletScope = ActiveWallet.scope(context)): State {
        val p = statePrefs(context, scope)
        return State(
            done = p.getBoolean(KEY_DONE, false),
            inProgress = p.getBoolean(KEY_IN_PROGRESS, false),
            deferredSinceMs = p.getLong(KEY_DEFERRED_SINCE_MS, 0L),
            floorHint = p.getLong(KEY_FLOOR_HINT, 0L),
            floorTime = p.getLong(KEY_FLOOR_TIME, 0L),
            floorPending = p.getBoolean(KEY_FLOOR_PENDING, false),
        )
    }

    /**
     * Evaluate and, when due, run the rebuild for the selected network. Called from
     * `Application.onCreate` right after the network is selected, before any service or unlock.
     * A throw leaves [KEY_DONE] unset, so the next launch tries again.
     */
    fun runAtProcessStart(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        scope: WalletScope = ActiveWallet.scope(context),
        checkpointTimeAtOrBelow: (Long) -> Long = ::nativeCheckpointTimeAtOrBelow,
    ): Outcome {
        val outcome = evaluate(context, nowMs, scope, checkpointTimeAtOrBelow)
        evaluated[storageSuffix(scope, StoreScope.WALLET_AND_NETWORK)] = outcome
        return outcome
    }

    /**
     * The same, from the wallet load (`WalletManager.restoreFromDisk`, before it reads the cache).
     * If this process already evaluated the selected network at start, that outcome stands for the
     * rest of the process: in particular a start-time DEFER is never turned into a RUN while a sync
     * session may already hold the old state in memory. Only a network this process has not
     * evaluated yet (or a start-time evaluation that threw) is evaluated here.
     */
    fun beforeWalletLoad(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        scope: WalletScope = ActiveWallet.scope(context),
        checkpointTimeAtOrBelow: (Long) -> Long = ::nativeCheckpointTimeAtOrBelow,
    ): Outcome {
        evaluated[storageSuffix(scope, StoreScope.WALLET_AND_NETWORK)]?.let { return it }
        return runAtProcessStart(context, nowMs, scope, checkpointTimeAtOrBelow)
    }

    /** The native table lookup; 0 when the library cannot answer. The native library is loaded
     *  by the network selection before the start-time call. */
    private fun nativeCheckpointTimeAtOrBelow(height: Long): Long =
        runCatching { NativeBridge.getCheckpointTimeAtOrBelow(height) }.getOrDefault(0L)

    private fun evaluate(context: Context, nowMs: Long, scope: WalletScope, checkpointTimeAtOrBelow: (Long) -> Long): Outcome {
        // NATIVE-FOREIGN-FAMILIES: an owed account scan with a stored floor is an armed rerun. Decided
        // before the state is read, because arming changes it; and before anything is cleared, because
        // "is anything stored" is asked of the stores the clears remove.
        val accounts = accountsForThisRun(context, nowMs, scope, checkpointTimeAtOrBelow)
        val state = readState(context, scope)
        if (state.done) return publish(Outcome(if (accounts.deferred) OutcomeKind.DEFERRED else OutcomeKind.NOT_NEEDED))

        val sync = syncPrefs(context, scope)
        // The file store (TX-CKPT-CAP), migrating a legacy hex key once; an unreadable one is empty.
        val cacheBytes = runCatching { SavedTransactionsStore.load(context, scope) }.getOrNull()
        val summary = summarize(cacheBytes)
        val pending = runCatching { OutgoingTxStore(context, scope).pendingTxids().size }.getOrDefault(0)

        return when (decide(state, summary, pending, nowMs)) {
            Decision.NOT_NEEDED -> {
                // Empty cache: nothing written by an earlier build to discard. An empty commit on
                // the sync file first makes any pending asynchronous clear of it durable, so a
                // cleared cache cannot reappear after `done` is on disk. If that write does not
                // land, `done` is not stamped either.
                check(sync.edit().commit()) { "sync state not durable; not marking the rebuild done" }
                check(
                    statePrefs(context, scope).edit()
                        .putBoolean(KEY_DONE, true)
                        .putBoolean(KEY_IN_PROGRESS, false)
                        .putLong(KEY_DEFERRED_SINCE_MS, 0L)
                        .commit(),
                ) { "rebuild state not durable" }
                log("no earlier transaction cache on this network; nothing to rebuild")
                publish(Outcome(OutcomeKind.NOT_NEEDED))
            }
            Decision.DEFER -> {
                // Only the first deferral is stamped. A clock that reads earlier later on does not
                // move it (that would shorten the cap once the clock is right again); a clock that
                // was ahead at the stamp lengthens the deferral instead, which only delays.
                if (state.deferredSinceMs <= 0L) {
                    statePrefs(context, scope).edit().putLong(KEY_DEFERRED_SINCE_MS, nowMs).commit()
                }
                log("rebuild deferred: $pending recorded send(s) not settled")
                publish(Outcome(OutcomeKind.DEFERRED))
            }
            Decision.RUN -> {
                // Clearing would hide that a scan is owed, so a state that cannot be read clears nothing.
                check(!accounts.unknown) { "account scan state unreadable; nothing cleared" }
                val covered = if (accounts.noFloor) coverFromGenesis(context, scope, checkpointTimeAtOrBelow) else accounts.names
                // Read again: the genesis floor changes it.
                run(context, readState(context, scope), summary, scope, checkpointTimeAtOrBelow, covered)
                publish(Outcome(OutcomeKind.RAN, summary.records))
            }
        }
    }

    /**
     * What a start found about the wallet's account trees. [names]: the accounts (stored names) a run
     * covers. [deferred]: a scan is owed and waits for the wallet's own unsettled sends. [noFloor]: an
     * account is not covered and no floor is stored. [unknown]: the state could not be read.
     */
    private data class AccountsRun(
        val names: Set<String> = emptySet(),
        val deferred: Boolean = false,
        val noFloor: Boolean = false,
        val unknown: Boolean = false,
    )

    /**
     * The accounts a run that starts now covers, arming the run first when an account scan is owed and
     * its floor is stored: the floor is carried down ([lowerFloorReaching]) and the rerun armed
     * ([armRerun]), the mechanism the manual rebuild uses. When either does not land, or the floor
     * cannot be reached, nothing is armed and nothing is covered: the scan stays owed, sends stay
     * refused, and the next start tries again.
     *
     * Not armed either while one of the wallet's own sends is not settled ([accountScanDeferred]): an
     * armed run clears the saved copy of that send at once, and the scan cannot re-learn it. A run that
     * has already begun clearing is not held back.
     *
     * An owed scan with no stored floor is not run by itself. Never throws.
     */
    private fun accountsForThisRun(context: Context, nowMs: Long, scope: WalletScope, checkpointTimeAtOrBelow: (Long) -> Long): AccountsRun = try {
        // A date chosen on the record's other network becomes this network's floor first.
        if (AccountScan.state(context, scope).rescanCover == AccountScanPolicy.RescanCover.NEEDS_DATE) {
            convertAccountsScanDate(context, scope, checkpointTimeAtOrBelow)
        }
        val scan = AccountScan.state(context, scope)
        val cover = scan.rescanCover
        val names = app.aroundtheblock.wallet.core.wallets.WatchedAccount.storedNames(scan.watchedKnown)
        when {
            cover == AccountScanPolicy.RescanCover.NEEDS_FLOOR && scan.owed -> {
                val prior = readState(context, scope)
                if (!prior.inProgress && accountScanDeferred(context, nowMs, scope)) {
                    log("account trees: the owed scan waits for recorded send(s) not settled")
                    AccountsRun(deferred = true)
                } else {
                    val armed = lowerFloorReaching(context, scan.scanFloor, scope, checkpointTimeAtOrBelow) && armRerun(context, scope)
                    // A refused write has still put its values in this process's view: put the rerun and the
                    // floor back as they were, as the manual rebuild does, so this start does not run a rebuild
                    // the file knows nothing of.
                    if (!armed) disarmRerun(context, prior, scope)
                    log(if (armed) "account trees: the scan owed from height ${scan.scanFloor} runs now" else "account trees: the owed scan could not be armed; retried next start")
                    AccountsRun(if (armed) names else emptySet())
                }
            }
            // Nothing stored yet, or a run already due (the one-time rebuild, an armed manual one): it
            // covers the accounts only when its floor reaches theirs.
            cover == AccountScanPolicy.RescanCover.NEEDS_FLOOR ->
                AccountsRun(if (lowerFloorReaching(context, scan.scanFloor, scope, checkpointTimeAtOrBelow)) names else emptySet())
            cover == AccountScanPolicy.RescanCover.ALREADY_COVERED -> AccountsRun(names)
            cover == AccountScanPolicy.RescanCover.NOT_COVERED -> {
                log("account trees: a scan is owed and no floor is stored; not run from a guessed height")
                AccountsRun(noFloor = true)
            }
            // NEEDS_DATE: not converted, nothing is covered. FROM_BIRTH: the first sync records what it covers, from where it really starts.
            else -> AccountsRun()
        }
    } catch (e: Exception) {
        runCatching { android.util.Log.w(TAG, "account trees: the scan state could not be read; nothing covered", e) }
        AccountsRun(unknown = true)
    }

    /**
     * A run is due for another reason and its clear would remove the evidence of an owed scan that has
     * no floor: store the genesis floor first (no clear without it) and carry the run down to it.
     * The accounts the run then covers; none when the floor could not be reached.
     */
    private fun coverFromGenesis(context: Context, scope: WalletScope, checkpointTimeAtOrBelow: (Long) -> Long): Set<String> {
        check(setAccountsScanFloor(context, AccountScanPolicy.GENESIS_FLOOR, scope)) { "account floor not durable; nothing cleared" }
        if (!lowerFloorReaching(context, AccountScanPolicy.GENESIS_FLOOR, scope, checkpointTimeAtOrBelow)) return emptySet()
        return app.aroundtheblock.wallet.core.wallets.WatchedAccount.storedNames(AccountScan.state(context, scope).watchedKnown)
    }

    /**
     * Whether a scan for account trees must wait: one of the wallet's own recorded sends is not settled
     * and the deferral, stamped here the first time, is under [DEFER_CAP_MS] old. Sends that cannot be
     * read count as unsettled. A stamp that does not land still defers; the cap then starts later.
     */
    fun accountScanDeferred(context: Context, nowMs: Long, scope: WalletScope = ActiveWallet.scope(context)): Boolean {
        val pending = runCatching { OutgoingTxStore(context, scope).pendingTxids().isNotEmpty() }.getOrDefault(true)
        if (!pending) return false
        val since = readState(context, scope).deferredSinceMs
        if (!stillDeferred(since, nowMs)) return false
        if (since <= 0L) {
            val stamped = commitOrPutBack(statePrefs(context, scope), KEY_DEFERRED_SINCE_MS) { putLong(KEY_DEFERRED_SINCE_MS, nowMs) }
            if (!stamped) log("account trees: the deferral was not stamped; its cap starts at a later start")
        }
        return true
    }

    /**
     * Steps 1-4. Each step is committed; re-running from any point completes the same way. A clear
     * that does not land throws before `done` is stamped: `in_progress` stays set, the wallet load
     * then skips the cache, and the next start runs it again.
     *
     * The floor time is the lower of the records' own times and the time of the compiled
     * checkpoint at or below the floor height: the header anchor chosen from it (the latest
     * checkpoint more than a week older) is then at or below the floor height whatever the records'
     * times say (zero, or later than their block).
     */
    private fun run(
        context: Context,
        state: State,
        summary: CacheSummary,
        scope: WalletScope,
        checkpointTimeAtOrBelow: (Long) -> Long,
        accountsCovered: Set<String> = emptySet(),
    ) {
        val floor = floorFromDiscardedCache(state, summary, checkpointTimeAtOrBelow)
        check(
            statePrefs(context, scope).edit()
                .putBoolean(KEY_IN_PROGRESS, true)
                .putLong(KEY_FLOOR_HINT, floor.height)
                .putLong(KEY_FLOOR_TIME, floor.time)
                .putBoolean(KEY_ROOM_CLEAR_PENDING, true)
                .putBoolean(KEY_FLOOR_PENDING, floor.pending)
                .commit(),
        ) { "rebuild state not durable; nothing cleared" }
        log(
            "rebuilding history from the chain: discarding ${summary.records} cached record(s), " +
                "floor height ${floor.height}, floor time ${floor.time} (checkpoint time ${floor.checkpointTime})",
        )
        // TX-QUEUE PR 6 (design 7.2): the waiting send is kept and opens with the "history was rebuilt" notice. Not
        // written: the rebuild still runs (it repairs a history the wallet cannot trust); the review still reads the chain.
        if (!runCatching { app.aroundtheblock.wallet.core.send.WaitingSendStore(context, scope).noteHistoryCleared() }.getOrDefault(false)) {
            log("the waiting send was not told the history is rebuilt")
        }
        check(clearTransactionCacheForRebuild(context, scope)) { "transaction cache clear did not land; retried next start" }
        // The step after the clears: done, and the accounts this scan covers, in ONE commit, so a
        // process that dies here either runs the clear again or finds the scan covered.
        val p = statePrefs(context, scope)
        val end = p.edit()
            .putBoolean(KEY_DONE, true)
            .putBoolean(KEY_IN_PROGRESS, false)
            .putLong(KEY_DEFERRED_SINCE_MS, 0L)
        val coveredBefore = HeldValue.of(p, KEY_ACCOUNTS_COVERED)
        val floorBefore = HeldValue.of(p, KEY_ACCOUNTS_COVERED_FLOOR)
        if (!coveredNames(p).containsAll(accountsCovered)) end.putCovered(p, accountsCovered, accountsScanFloor(context, scope))
        val ended = end.commit()
        // A refused commit has still put its values in this process's view: the accounts must not read
        // as covered here when the file does not say so.
        if (!ended && accountsCovered.isNotEmpty()) { coveredBefore.putBack(p); floorBefore.putBack(p) }
        check(ended) { "rebuild state not durable; runs again next start" }
    }

    /**
     * What a key held before a write, so a `commit()` that did not land can be undone in this process.
     * SharedPreferences keeps a failed commit's values in memory; without the put-back a later read (a
     * `contains`, an "already holds it" short cut) would trust memory over a file that never changed.
     */
    private class HeldValue private constructor(private val key: String, private val had: Boolean, private val value: Any?) {
        fun putBack(p: SharedPreferences): Boolean {
            val e = p.edit()
            when {
                !had -> e.remove(key)
                value is Long -> e.putLong(key, value)
                value is String -> e.putString(key, value)
                value is Set<*> -> e.putStringSet(key, value.filterIsInstanceTo(LinkedHashSet<String>()))
                else -> e.remove(key)
            }
            // Lands in memory whatever the file does; if it also reaches the file it writes what the file held.
            return e.commit()
        }

        companion object {
            fun of(p: SharedPreferences, key: String) = HeldValue(key, p.contains(key), p.all[key])
        }
    }

    /** One checked commit to [keys]; when it does not land, this process is put back to what the file holds. */
    private fun commitOrPutBack(p: SharedPreferences, vararg keys: String, edit: SharedPreferences.Editor.() -> Unit): Boolean {
        val held = keys.map { HeldValue.of(p, it) }
        val landed = p.edit().apply(edit).commit()
        if (!landed) held.forEach { it.putBack(p) }
        return landed
    }

    private fun coveredNames(p: SharedPreferences): Set<String> =
        runCatching { (p.all[KEY_ACCOUNTS_COVERED] as? Set<*>)?.filterIsInstanceTo(LinkedHashSet<String>()) }.getOrNull() ?: emptySet()

    /** The stored names of the account trees this network's stored history was scanned with; empty for none. */
    fun accountsCovered(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Set<String> =
        coveredNames(statePrefs(context, scope))

    /**
     * Record that this network's history is scanned with [names] from a floor: added to what is
     * recorded, never replacing it. One commit; returns whether it landed (true with nothing to add).
     * [scannedFrom]: the account floor that scan reaches, 0 when it is not known ([KEY_ACCOUNTS_COVERED_FLOOR]).
     */
    fun coverAccounts(
        context: Context,
        names: Set<String>,
        scope: WalletScope = ActiveWallet.scope(context),
        scannedFrom: Long = 0L,
    ): Boolean {
        if (names.isEmpty()) return true
        val p = statePrefs(context, scope)
        val held = coveredNames(p)
        if (held.containsAll(names)) return true
        return commitOrPutBack(p, KEY_ACCOUNTS_COVERED, KEY_ACCOUNTS_COVERED_FLOOR) { putCovered(p, names, scannedFrom) }
    }

    /** [names] covered by a scan from [scannedFrom]. A name kept from an earlier scan keeps the higher floor of the two, or "not known". */
    private fun SharedPreferences.Editor.putCovered(p: SharedPreferences, names: Set<String>, scannedFrom: Long) {
        val held = coveredNames(p)
        val heldFloor = p.getLong(KEY_ACCOUNTS_COVERED_FLOOR, 0L)
        val floor = when {
            names.containsAll(held) -> scannedFrom
            scannedFrom <= 0L || heldFloor <= 0L -> 0L
            else -> maxOf(scannedFrom, heldFloor)
        }
        putStringSet(KEY_ACCOUNTS_COVERED, held + names)
        if (floor > 0L) putLong(KEY_ACCOUNTS_COVERED_FLOOR, floor) else remove(KEY_ACCOUNTS_COVERED_FLOOR)
    }

    /** Whether what is recorded as covered was really scanned from [floor] or lower. */
    private fun scannedFrom(p: SharedPreferences, floor: Long): Boolean =
        p.getLong(KEY_ACCOUNTS_COVERED_FLOOR, 0L) in 1L..floor

    private fun SharedPreferences.Editor.keepCovered(p: SharedPreferences, names: Set<String>) {
        when {
            names.isNotEmpty() -> putStringSet(KEY_ACCOUNTS_COVERED, LinkedHashSet(names))
            p.contains(KEY_ACCOUNTS_COVERED) -> { remove(KEY_ACCOUNTS_COVERED); remove(KEY_ACCOUNTS_COVERED_FLOOR) }
        }
    }

    /**
     * What this network's account scan record holds now, to be put back when a later write of the same
     * operation fails. Answers whether the put-back landed; when it did not, the file keeps what was
     * written, which only ever refuses more.
     */
    internal fun holdAccountsRecord(context: Context, scope: WalletScope): () -> Boolean {
        val p = statePrefs(context, scope)
        val held = listOf(
            KEY_ACCOUNTS_SCAN_FLOOR, KEY_ACCOUNTS_SCAN_DATE, KEY_ACCOUNTS_DATE_SETTLED, KEY_ACCOUNTS_COVERED_FLOOR, KEY_ACCOUNTS_COVERED,
        ).map { HeldValue.of(p, it) }
        // Coverage last: it comes back only once the floor and date it stands on have.
        return { held.all { it.putBack(p) } }
    }

    /**
     * Forget which account trees this network's history was scanned with: for a wallet about to be
     * opened while its setting cannot be read, whose sync then stores history matched with none
     * (`WalletManager.restoreFromDisk`, which does not open the wallet unless this answers true).
     * Nothing is written when nothing is recorded. Returns whether the record is then gone on disk.
     */
    fun dropAccountsCovered(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean {
        val p = statePrefs(context, scope)
        // "Not in this process's view" is proof it is gone from the file only because every write of the
        // key here puts memory back when its commit does not land ([commitOrPutBack]).
        if (!p.contains(KEY_ACCOUNTS_COVERED)) return true
        return commitOrPutBack(p, KEY_ACCOUNTS_COVERED, KEY_ACCOUNTS_COVERED_FLOOR) { remove(KEY_ACCOUNTS_COVERED).remove(KEY_ACCOUNTS_COVERED_FLOOR) }
    }

    /** The height the scan for account trees starts from, 0 = none stored. */
    fun accountsScanFloor(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Long =
        statePrefs(context, scope).getLong(KEY_ACCOUNTS_SCAN_FLOOR, 0L)

    /**
     * Store [height] as where the scan for account trees starts, in its own commit: only ever lowered.
     * Written by the enable flow BEFORE the setting. Returns whether the stored floor is then at or
     * below [height]; false, and nothing written, for a height of 0 or below.
     *
     * The same commit takes back what no longer holds in `accounts_covered`: all of it unless
     * that history is recorded as scanned from this floor or lower ([KEY_ACCOUNTS_COVERED_FLOOR]; a floor
     * that is only stored proves nothing), else the names in [uncover]. The scan is then owed until it has run from the floor stored here.
     *
     * [keepOthersWhenLowered]: take back only [uncover], for a floor stored ahead of a setting that may
     * still not land: until the setting names them, accounts already covered lose nothing. [settlesDate]:
     * the floor answers a stored date, which goes in the same commit. The genesis floor always does.
     */
    fun setAccountsScanFloor(
        context: Context,
        height: Long,
        scope: WalletScope = ActiveWallet.scope(context),
        uncover: Set<String> = emptySet(),
        keepOthersWhenLowered: Boolean = false,
        settlesDate: Boolean = false,
        settledDate: Long? = null,
    ): Boolean {
        if (height <= 0L) return false
        val p = statePrefs(context, scope)
        val stored = p.getLong(KEY_ACCOUNTS_SCAN_FLOOR, 0L)
        val floor = lowerFloor(stored, height)
        val covered = coveredNames(p)
        val stillCovered = if (keepOthersWhenLowered || scannedFrom(p, floor)) covered - uncover else emptySet()
        val dropDate = p.contains(KEY_ACCOUNTS_SCAN_DATE) && (settlesDate || floor == AccountScanPolicy.GENESIS_FLOOR)
        if (floor == stored && stillCovered == covered && !dropDate) return true
        return commitOrPutBack(p, KEY_ACCOUNTS_SCAN_FLOOR, KEY_ACCOUNTS_COVERED, KEY_ACCOUNTS_COVERED_FLOOR, KEY_ACCOUNTS_SCAN_DATE, KEY_ACCOUNTS_DATE_SETTLED) {
            putLong(KEY_ACCOUNTS_SCAN_FLOOR, floor)
            if (dropDate) remove(KEY_ACCOUNTS_SCAN_DATE)
            if (settledDate != null) putLong(KEY_ACCOUNTS_DATE_SETTLED, minOf(settledDate, p.getLong(KEY_ACCOUNTS_DATE_SETTLED, settledDate)))
            keepCovered(p, stillCovered)
        }
    }

    /**
     * Start this network's account scan record over, for a restore that chose account trees: exactly one
     * of [floor] (this network's own height) and [dateSecs] (a network this process does not run), and
     * nothing of an earlier wallet's record. Written BEFORE the seed record names the trees; alone it
     * changes nothing. One checked commit; on a refused one this process is put back to what the file holds.
     */
    internal fun startAccountsRecord(context: Context, scope: WalletScope, floor: Long? = null, dateSecs: Long? = null): Boolean {
        if ((floor == null) == (dateSecs == null) || (floor ?: dateSecs ?: 0L) <= 0L) return false
        val keys = arrayOf(
            KEY_ACCOUNTS_SCAN_FLOOR, KEY_ACCOUNTS_SCAN_DATE, KEY_ACCOUNTS_DATE_SETTLED, KEY_ACCOUNTS_COVERED_FLOOR, KEY_ACCOUNTS_COVERED,
        )
        return commitOrPutBack(statePrefs(context, scope), *keys) {
            keys.forEach { remove(it) }
            floor?.let { putLong(KEY_ACCOUNTS_SCAN_FLOOR, it) }
            dateSecs?.let { putLong(KEY_ACCOUNTS_SCAN_DATE, it) }
        }
    }

    fun accountsScanDatePending(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean =
        statePrefs(context, scope).contains(KEY_ACCOUNTS_SCAN_DATE)

    /** The stored date, or null when there is none or it cannot be read as one. */
    fun accountsScanDate(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Long? =
        (statePrefs(context, scope).all[KEY_ACCOUNTS_SCAN_DATE] as? Long)?.takeIf { it > 0L }

    /**
     * Store [dateSecs] as where the scan for account trees starts on a network this process does not run,
     * and take back [uncover] from what is recorded as covered, in one commit. Only ever an earlier date;
     * a stored one that cannot be read is left as it is (it may have been earlier). With [keepOthers]
     * accounts already covered lose nothing, until the setting names the new ones. Without it all
     * coverage goes, unless that history was scanned from a converted date as early as this one (or from
     * genesis): then nothing is written.
     */
    fun setAccountsScanDate(
        context: Context,
        dateSecs: Long,
        scope: WalletScope,
        uncover: Set<String>,
        keepOthers: Boolean = true,
    ): Boolean {
        if (dateSecs <= 0L) return false
        val p = statePrefs(context, scope)
        val unreadable = p.contains(KEY_ACCOUNTS_SCAN_DATE) && accountsScanDate(context, scope) == null
        val date = minOf(accountsScanDate(context, scope) ?: dateSecs, dateSecs)
        val floor = p.getLong(KEY_ACCOUNTS_SCAN_FLOOR, 0L)
        val proven = floor > 0L && scannedFrom(p, floor) && !p.contains(KEY_ACCOUNTS_SCAN_DATE) &&
            (scannedFrom(p, AccountScanPolicy.GENESIS_FLOOR) || p.getLong(KEY_ACCOUNTS_DATE_SETTLED, Long.MAX_VALUE) <= dateSecs)
        if (proven && !keepOthers) return true
        val stillCovered = if (keepOthers) coveredNames(p) - uncover else emptySet()
        return commitOrPutBack(p, KEY_ACCOUNTS_SCAN_DATE, KEY_ACCOUNTS_COVERED, KEY_ACCOUNTS_COVERED_FLOOR) {
            if (!unreadable) putLong(KEY_ACCOUNTS_SCAN_DATE, date)
            keepCovered(p, stillCovered)
        }
    }

    /**
     * Turn a stored date into this network's account floor, in one checked commit that also removes the
     * date ([AccountScanPolicy.floorForDate]). Only for the network this process runs: the checkpoint
     * lookup answers from its table. True when no date is left to convert; false when it cannot be read,
     * the table does not answer, or the commit did not land. The date then stays, and covers nothing.
     */
    fun convertAccountsScanDate(
        context: Context,
        scope: WalletScope = ActiveWallet.scope(context),
        checkpointTimeAtOrBelow: (Long) -> Long = ::nativeCheckpointTimeAtOrBelow,
    ): Boolean {
        if (!accountsScanDatePending(context, scope)) return true
        val date = accountsScanDate(context, scope)
        val floor = date?.let { runCatching { AccountScanPolicy.floorForDate(it, checkpointTimeAtOrBelow) }.getOrNull() }
        val converted = floor != null && setAccountsScanFloor(context, floor, scope, settlesDate = true, settledDate = date)
        log(if (converted) "account trees: the chosen date is height $floor on this network" else "account trees: the chosen date could not be converted; nothing is covered")
        return converted
    }

    /**
     * Stamp the selected network done: the cache from here on is written by this build, so there
     * is nothing to rebuild. [forgetFloor] drops the floor hints too, for a different wallet
     * (create, recover, seed change); a manual rebuild of the same wallet keeps them.
     * [keepAccountsFloor]: the account scan's floor and date stay, because the record's setting stays.
     */
    fun markNotNeeded(
        context: Context,
        forgetFloor: Boolean = false,
        scope: WalletScope = ActiveWallet.scope(context),
        keepAccountsFloor: Boolean = false,
    ): Boolean {
        val e = statePrefs(context, scope).edit()
            .putBoolean(KEY_DONE, true)
            .putBoolean(KEY_IN_PROGRESS, false)
            .putLong(KEY_DEFERRED_SINCE_MS, 0L)
        if (forgetFloor) {
            e.remove(KEY_FLOOR_HINT).remove(KEY_FLOOR_TIME).remove(KEY_FLOOR_PENDING).remove(KEY_ROOM_CLEAR_PENDING)
            // Another wallet's account scan record does not belong to this one either.
            e.remove(KEY_ACCOUNTS_COVERED).remove(KEY_ACCOUNTS_COVERED_FLOOR)
            if (!keepAccountsFloor) e.remove(KEY_ACCOUNTS_SCAN_FLOOR).remove(KEY_ACCOUNTS_SCAN_DATE).remove(KEY_ACCOUNTS_DATE_SETTLED)
        }
        return e.commit()
    }

    /**
     * Ask the next sync start to carry the compact-filter floor down to the wallet's anchor, the step
     * a rebuild's floor takes ([KEY_FLOOR_PENDING] with no height or time): for a reset outside this
     * runner that drops the scan record before the wallet is loaded — the crash-recovery cleanup —
     * so that a start that has not synced yet scans from the wallet's own floor, never from near the
     * saved tip. A persisted floor already at or below the anchor is kept. Returns whether the write
     * landed.
     */
    fun requestFloorAtAnchor(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean =
        statePrefs(context, scope).edit().putBoolean(KEY_FLOOR_PENDING, true).commit()

    /**
     * Carry the compact-filter floor down to [height] for the next rebuild: the floor height and time
     * are only ever lowered ([lowerFloor]), and the floor is marked pending so the next sync start
     * applies it. Used when a reconcile reported transactions at a height nothing the wallet holds can
     * check: the scan from there proves them over the peer-to-peer path. Returns whether the write
     * landed; nothing is written for a height of 0 or below.
     */
    fun lowerFloorTo(
        context: Context,
        height: Long,
        scope: WalletScope = ActiveWallet.scope(context),
        checkpointTimeAtOrBelow: (Long) -> Long = ::nativeCheckpointTimeAtOrBelow,
    ): Boolean {
        if (height <= 0L) return false
        val p = statePrefs(context, scope)
        val hint = lowerFloor(p.getLong(KEY_FLOOR_HINT, 0L), height)
        val checkpointTime = runCatching { checkpointTimeAtOrBelow(hint) }.getOrDefault(0L)
        val time = lowerFloor(p.getLong(KEY_FLOOR_TIME, 0L), checkpointTime)
        return p.edit()
            .putLong(KEY_FLOOR_HINT, hint)
            .putLong(KEY_FLOOR_TIME, time)
            .putBoolean(KEY_FLOOR_PENDING, true)
            .commit()
    }

    /**
     * [lowerFloorTo] for a scan that must REACH [height] (an account floor). False, and nothing written,
     * when the checkpoint lookup answers nothing: the header anchor is chosen by that time, so without
     * it the scan may start above the height.
     */
    fun lowerFloorReaching(
        context: Context,
        height: Long,
        scope: WalletScope = ActiveWallet.scope(context),
        checkpointTimeAtOrBelow: (Long) -> Long = ::nativeCheckpointTimeAtOrBelow,
    ): Boolean {
        if (height <= 0L) return false
        val hint = lowerFloor(floorHint(context, scope), height)
        val time = runCatching { checkpointTimeAtOrBelow(hint) }.getOrDefault(0L)
        if (time <= 0L) {
            log("account trees: no checkpoint time at or below height $hint; the scan would not reach it")
            return false
        }
        return lowerFloorTo(context, height, scope) { time }
    }

    /** True while a rebuild has started clearing and not finished (the cache may be partial). */
    fun isInProgress(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean = statePrefs(context, scope).getBoolean(KEY_IN_PROGRESS, false)

    /** The pending floor height for the compact-filter scan, 0 = none. */
    fun floorHint(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Long = statePrefs(context, scope).getLong(KEY_FLOOR_HINT, 0L)

    /** The floor time for the native checkpoint anchor (unix seconds), 0 = none. */
    fun floorTime(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Long = statePrefs(context, scope).getLong(KEY_FLOOR_TIME, 0L)

    /** A recorded floor (height or time) not yet carried into the scan start. */
    fun floorPending(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean = statePrefs(context, scope).getBoolean(KEY_FLOOR_PENDING, false)

    /** The floor has been carried into the wallet's floor key ([WalletStores.cfBirthHeightKey] of [scope]); forget the height and the pending marker.
     *  The floor time stays: it keeps the header anchor low on later loads. */
    fun clearFloorHint(context: Context, scope: WalletScope = ActiveWallet.scope(context)) {
        statePrefs(context, scope).edit().remove(KEY_FLOOR_HINT).remove(KEY_FLOOR_PENDING).commit()
    }

    private fun publish(outcome: Outcome): Outcome {
        _lastOutcome.value = outcome
        return outcome
    }

    private fun log(msg: String) {
        runCatching { android.util.Log.i(TAG, msg) }
    }

    /**
     * Arm a run for the next process start, keeping the floors: `done` unset, `in_progress` set.
     * Used by the manual rebuild BEFORE it clears, so whatever a writer puts back between its clear
     * and the process exit is cleared again by the runner at the next start. Returns whether the
     * commit landed.
     */
    fun armRerun(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean =
        statePrefs(context, scope).edit()
            .putBoolean(KEY_DONE, false)
            .putBoolean(KEY_IN_PROGRESS, true)
            .commit()

    /**
     * Undo [armRerun] (and a [floorFromCache] that did not land) for a manual rebuild that stops before
     * it cleared anything: put `done`, `in_progress` and the floor back to what [prior] read. The floor
     * goes back too because SharedPreferences keeps a failed commit's values in memory, and this
     * commit would otherwise write the cache's floor to disk after the user was told nothing changed.
     * A floor of 0 is "none", as an absent key is. Returns whether the commit landed; when it did not
     * the rerun stays armed, which only defers the rebuild to the next start (its run carries the
     * cache's floor before it clears).
     */
    fun disarmRerun(context: Context, prior: State, scope: WalletScope = ActiveWallet.scope(context)): Boolean =
        statePrefs(context, scope).edit()
            .putBoolean(KEY_DONE, prior.done)
            .putBoolean(KEY_IN_PROGRESS, prior.inProgress)
            .putLong(KEY_FLOOR_HINT, prior.floorHint)
            .putLong(KEY_FLOOR_TIME, prior.floorTime)
            .putBoolean(KEY_FLOOR_PENDING, prior.floorPending)
            .commit()

    /**
     * The manual rebuild's FLOOR_FROM_CACHE step (BRChainRebuild.h), between [armRerun] and the
     * clear: carry the current cache's floor into the record ([floorFromDiscardedCache]), so a
     * confirmed transaction below the birth anchor is not dropped with the cache and never scanned
     * again. Returns whether the commit landed; the rebuild stops when it did not.
     */
    fun floorFromCache(
        context: Context,
        scope: WalletScope = ActiveWallet.scope(context),
        checkpointTimeAtOrBelow: (Long) -> Long = ::nativeCheckpointTimeAtOrBelow,
    ): Boolean {
        // The cache lives in the TX-CKPT-CAP file store on this line, as run() reads it: reading the
        // old prefs key here would summarize nothing and carry no floor (the bug FLOOR_FROM_CACHE fixes).
        val summary = summarize(runCatching { SavedTransactionsStore.load(context, scope) }.getOrNull())
        val floor = floorFromDiscardedCache(readState(context, scope), summary, checkpointTimeAtOrBelow)
        val landed = statePrefs(context, scope).edit()
            .putLong(KEY_FLOOR_HINT, floor.height)
            .putLong(KEY_FLOOR_TIME, floor.time)
            .putBoolean(KEY_FLOOR_PENDING, floor.pending)
            .commit()
        if (landed) {
            log("manual rebuild: ${summary.records} cached record(s) leave floor height ${floor.height}, floor time ${floor.time}")
        }
        return landed
    }

    /**
     * After a run, clear this network's Room `transactions` table once. It backs DigiAsset history,
     * and earlier builds wrote rows to it for transactions the discarded cache held. No live path
     * writes it now (the native bridge never calls `onTransactionReceived` / `onAssetDetected`), so
     * this is a precaution against those old rows, and nothing refills the table. [clear] runs
     * first; the flag is dropped only after it returned, so a clear that throws is retried at the
     * next start. Returns whether a clear ran.
     */
    suspend fun clearRoomTransactionsIfPending(
        context: Context,
        scope: WalletScope = ActiveWallet.scope(context),
        clear: suspend () -> Unit,
    ): Boolean {
        val p = statePrefs(context, scope)
        if (!p.getBoolean(KEY_ROOM_CLEAR_PENDING, false)) return false
        val ok = runCatching { clear() }
            .onFailure { runCatching { android.util.Log.w(TAG, "transaction table clear failed; retried next start", it) } }
            .isSuccess
        if (!ok) return false
        p.edit().remove(KEY_ROOM_CLEAR_PENDING).commit()
        log("cleared the transaction table after the history rebuild")
        return true
    }

    /** Test seam: forget what this process has evaluated. */
    internal fun resetProcessStateForTest() {
        evaluated.clear()
        _lastOutcome.value = null
    }
}

/**
 * Clear the transaction cache and everything the chain rebuild re-derives, for the selected
 * network: the tx cache, the filter-header chain, the saved block headers, `has_synced`,
 * `last_balance`, `last_dd_balance`, the CF scan ledger and its surfaced band. Shared by the manual
 * [app.aroundtheblock.wallet.core.WalletManager.rebuildFromChainRescan] and [HistoryRebuildOnUpgrade] so the two
 * cannot drift. It does NOT touch recorded sends ([OutgoingTxStore]) or the wallet's floor key ([WalletStores.cfBirthHeightKey]); the
 * manual path handles those itself. Synchronous (`commit`): callers may end the process next.
 * Returns false when the prefs commit did not land or a store file is still on disk.
 */
fun clearTransactionCacheForRebuild(context: Context, scope: WalletScope = ActiveWallet.scope(context)): Boolean {
    val committed = context.getSharedPreferences(WalletStores.prefsName("dgb_sync_data", scope), Context.MODE_PRIVATE).edit()
        .remove("saved_transactions")   // legacy key of the tx graph — the file store is authoritative now
        .remove("saved_filter_headers") // CF chain re-anchors at the floor
        .remove("saved_blocks")         // legacy key belt-and-suspenders — file store is authoritative now
        .remove("saved_blocks_tip")
        .remove("has_synced")
        .remove(SendHistory.KEY)        // TX-QUEUE D5: the history is re-derived, so no send starts until the tip
        .remove("last_balance")
        .remove("last_dd_balance")      // the DigiDollar balance snapshot the wallet screen starts from
        .commit()
    // ...and off in memory now (design 5.2): the wallet object loaded at this moment keeps its flag until the
    // reload builds a new one, and nothing may start in between.
    SendHistory.clearInMemory()
    val txCacheGone = SavedTransactionsStore.delete(context, scope) // the tx graph — re-derived from chain (TX-CKPT-CAP file)
    FilterHeaderStore.delete(context, scope) // the file-backed CF-header chain (synchronous)
    SavedBlockStore.delete(context, scope)   // and the file-backed saved-blocks window (I2 fix)
    // …and the file-backed CF SCAN LEDGER. This is load-bearing, not tidiness
    // (paced-convoy fetch, spec Part E / GATE 3(iii)): on the next start startSync() Inits
    // the native ledger fresh at `abandonedBelow = 0`, and SyncService then feeds whatever
    // survives here straight into restoreCfScanLedger(), which Parses the OLD
    // `abandonedBelow` right back over that Init. `abandonedBelow` is a monotonic hard floor
    // clamping every CF request (BRCFScanLedger.c:433/600/666), so leaving the blob in place
    // means the CF path can NEVER re-cover an abandoned band — the "a full rescan re-covers
    // it" half of the recovery guarantee would be a lie, and the B2 valve's residual (it can
    // only prove refusal by the peers it is connected to, so a servable height CAN be
    // abandoned) would become permanent silent loss instead of a recoverable inconvenience.
    CfScanLedgerStore.delete(context, scope)
    // The surfaced band goes with it: after the re-Init `abandonedBelow` really is 0, so there
    // is nothing left to recover and nothing to nag about.
    CfAbandonmentStore.clear(context, scope)
    // Read back: a store file that is still there means the clear did not land.
    val filesGone = listOf(
        FilterHeaderStore.file(context, scope), SavedBlockStore.file(context, scope), CfScanLedgerStore.file(context, scope),
        SavedTransactionsStore.file(context, scope),
    ).none { runCatching { it.exists() }.getOrDefault(true) }
    return committed && txCacheGone && filesGone
}
