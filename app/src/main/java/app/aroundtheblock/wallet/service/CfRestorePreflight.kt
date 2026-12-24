package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.sync.SavedTransactionsCheckpoint

internal enum class CfRestoreResetReason {
    MISSING_LEDGER,
    MISSING_TRANSACTION_CHECKPOINT,
    INVALID_LEDGER,
    INVALID_SAVED_BLOCKS,
    HEADER_WINDOW_MISSING,
    /** TX-CKPT-CAP: the restored wallet holds fewer transactions than its checkpoint declares.
     *  Android-only: [transactionCheckpointResetReason], not the core's BRCFRestorePreflight.h. */
    TRANSACTION_CHECKPOINT_SHORT,
}

/**
 * TX-CKPT-CAP, checked before [cfRestoreResetReason]: the stored scan frontier is only valid for a
 * wallet that restored the history its transaction checkpoint declares. [shortRestoreRecorded] is
 * [SavedTransactionsCheckpoint.KEY_SHORT_RESTORE], written by the restore when the reader loaded
 * fewer records than the checkpoint declared. Resuming near the tip then would leave every older
 * coin and record unseen until a manual rescan, so the headers, filters and ledger are rebuilt from
 * the wallet's birth floor. No checkpoint at all is left to [cfRestoreResetReason].
 */
internal fun transactionCheckpointResetReason(shortRestoreRecorded: Boolean): CfRestoreResetReason? =
    if (shortRestoreRecorded) CfRestoreResetReason.TRANSACTION_CHECKPOINT_SHORT else null

/**
 * TX-QUEUE D5, place 1 (design 5.2): what a start found of the transaction checkpoint, as
 * [app.aroundtheblock.wallet.core.sync.SendHistory.armAtLoad] needs it.
 *
 *  - [loadedWhole]: the restore loaded every record the checkpoint declares (no short restore was recorded).
 *  - [checkpointClearsHistory]: the start found the checkpoint short or missing. The saved "history complete"
 *    key is then REMOVED, not merely left unused: the rebuild that follows takes many starts, and a key that
 *    survived it would arm the gate at the load of a later start, mid-rebuild, over a history that is not there.
 *    The other reset reasons keep the transactions and the key.
 *
 * Pure, so the rule is tested without the service (PR 343 final review: forcing either to a constant in the
 * service left every test green).
 */
internal data class SendHistoryLoadInputs(val loadedWhole: Boolean, val checkpointClearsHistory: Boolean)

internal fun sendHistoryLoadInputs(shortRestoreDeclared: Long?, resetReason: CfRestoreResetReason?): SendHistoryLoadInputs =
    SendHistoryLoadInputs(
        loadedWhole = shortRestoreDeclared == null,
        checkpointClearsHistory = resetReason == CfRestoreResetReason.TRANSACTION_CHECKPOINT_SHORT ||
            resetReason == CfRestoreResetReason.MISSING_TRANSACTION_CHECKPOINT,
    )

internal fun cfRestoreResetReason(
    ledger: ByteArray?,
    savedBlocks: ByteArray?,
    wasSynced: Boolean,
    hasTransactionCheckpoint: Boolean,
): CfRestoreResetReason? {
    if (wasSynced && !hasTransactionCheckpoint) {
        return CfRestoreResetReason.MISSING_TRANSACTION_CHECKPOINT
    }
    if (ledger == null) {
        return if (wasSynced && savedBlocks != null) CfRestoreResetReason.MISSING_LEDGER else null
    }

    val state = parseCfLedgerState(ledger) ?: return CfRestoreResetReason.INVALID_LEDGER
    if (savedBlocks == null) return CfRestoreResetReason.HEADER_WINDOW_MISSING

    val blockFloor = parseSavedBlocksFloorHeight(savedBlocks)
        ?: return CfRestoreResetReason.INVALID_SAVED_BLOCKS
    val lowestNeeded = maxOf(state.scannedThrough + 1L, state.abandonedBelow)
    return if (lowestNeeded < blockFloor) CfRestoreResetReason.HEADER_WINDOW_MISSING else null
}

/**
 * The transaction-checkpoint gate SyncService puts in front of every scan-ledger write and of
 * `has_synced`: open only when the wallet's set is on disk ([WalletTxPersister.Result.WRITTEN]) or
 * there is none to save ([WalletTxPersister.Result.EMPTY]). TX-CKPT-CAP: a set the writer refuses
 * (above the shared limit) keeps it shut, so the frontier never moves past unsaved history.
 */
internal fun checkpointGateOpen(result: WalletTxPersister.Result): Boolean = result.landed

/**
 * Whether it is safe to commit `has_synced = true` right now.
 *
 * DGB-1005 root cause: `persistSyncCompletionState` commits `has_synced` the instant sync
 * completes, but the CF scan ledger reaches disk only via a debounced coalesced writer or the
 * `onDestroy` flush — and an OS kill of a backgrounded app (common on low-RAM devices) never
 * reaches `onDestroy`. If `has_synced` outlives the ledger, the next cold start's
 * [cfRestoreResetReason] returns `MISSING_LEDGER` and the wallet is floored to its birth
 * checkpoint (~1.25M blocks of re-sync). This gate makes `has_synced` imply a durable ledger.
 *
 * It defers ONLY when there is un-durable ledger state to lose ([hasPendingLedger] &&
 * ![ledgerDurable]). A wallet with no pending ledger — a fresh or already-at-tip wallet with
 * nothing scanned — has no divergence to guard and must not be blocked, or it would hang in
 * "syncing" forever waiting for a ledger that will never be produced.
 */
internal fun shouldMarkSynced(hasPendingLedger: Boolean, ledgerDurable: Boolean): Boolean =
    !(hasPendingLedger && !ledgerDurable)

internal fun compactFilterBirthHeight(
    wasSynced: Boolean,
    savedTip: Long,
    walletBirth: Long,
    persistedBirth: Long?,
): Long {
    val resumeDefault = if (savedTip > 0L) maxOf(0L, savedTip - 100L) else walletBirth
    return if (wasSynced) resumeDefault else persistedBirth ?: resumeDefault
}

/**
 * What the sync start does with the floor a one-time history rebuild left behind ([floorHint], the
 * oldest confirmed height its discarded cache held). Nothing is written when [setBirth] is null and
 * [removeBirth] is false; the hint is dropped only when [clearHint].
 */
internal data class FloorHintStep(
    /** Persist this scan floor under the wallet's key (`WalletStores.cfBirthHeightKey`; `cf_birth_height` for the legacy wallet). */
    val setBirth: Long? = null,
    /** Remove the wallet's scan floor (`cf_birth_height`, suffixed per wallet), so the scan start falls back to the wallet birth (the genesis
     *  anchor: a 0 floor is never persisted). */
    val removeBirth: Boolean = false,
    /** The floor is applied: forget the hint. */
    val clearHint: Boolean = false,
    /** The header anchor is still above the hint: keep the hint and say so. */
    val anchorAboveHint: Boolean = false,
)

/**
 * The step for a floor a one-time history rebuild left behind, given the native header [anchor]
 * (`getWalletBirthCheckpointHeight`, a compiled checkpoint; 0 is the genesis anchor, a valid one)
 * and the persisted `cf_birth_height`. The floor is [floorHint] (the oldest confirmed height the
 * discarded cache held; 0 = none) and/or [floorPending] (a floor time was recorded, which is what
 * lowered the anchor — possibly with no height at all, when the oldest records were unconfirmed).
 *
 * The target is min(hint if any, anchor): the scan must start at or below the anchor the floor time
 * chose, which is at or below the hint.
 * - no floor, or no wallet loaded (the anchor is then meaningless): nothing, the floor waits;
 * - a hint the anchor is still above: nothing, the hint is kept (a height below the anchor cannot
 *   be resolved by the in-memory chain and the auto-fetch would clamp it back up);
 * - otherwise a persisted floor above the anchor is lowered to it (or removed when the anchor is
 *   genesis, so the start falls back to the wallet birth), a missing one is set to the anchor (so
 *   it survives restarts), one already at or below the anchor stays. The floor is then cleared.
 */
internal fun floorHintStep(
    walletLoaded: Boolean,
    anchor: Long,
    persistedBirth: Long?,
    floorHint: Long,
    floorPending: Boolean = false,
): FloorHintStep {
    if ((floorHint <= 0L && !floorPending) || !walletLoaded) return FloorHintStep()
    if (floorHint > 0L && anchor > floorHint) return FloorHintStep(anchorAboveHint = true)
    if (persistedBirth == null) {
        return if (anchor > 0L) FloorHintStep(setBirth = anchor, clearHint = true) else FloorHintStep(clearHint = true)
    }
    if (persistedBirth <= anchor) return FloorHintStep(clearHint = true)
    return if (anchor > 0L) FloorHintStep(setBirth = anchor, clearHint = true) else FloorHintStep(removeBirth = true, clearHint = true)
}

/**
 * Write the scan floor [step] asks for under [birthKey], one checked commit. True when the stored floor
 * then says so on disk (also when there was nothing to write): only then may the hint be forgotten.
 * A hint forgotten beside a write that did not land is a floor lost. A refused write stays in this
 * process's view, where the next sync would read it as done; the old value is put back.
 */
internal fun applyFloorHintStep(settings: android.content.SharedPreferences, birthKey: String, step: FloorHintStep): Boolean {
    if (step.setBirth == null && !step.removeBirth) return true
    val old = if (settings.contains(birthKey)) settings.getLong(birthKey, 0L) else null
    val edit = settings.edit()
    val landed = (if (step.setBirth != null) edit.putLong(birthKey, step.setBirth) else edit.remove(birthKey)).commit()
    if (!landed) settings.edit().apply { if (old != null) putLong(birthKey, old) else remove(birthKey) }.commit()
    return landed
}

private data class CfLedgerState(
    val scannedThrough: Long,
    val abandonedBelow: Long,
)

private fun parseCfLedgerState(data: ByteArray): CfLedgerState? {
    if (data.size < 24 || data.u32le(0) != 0x43464c31L) return null
    val version = data.u32le(4)
    if (version !in 1L..3L) return null

    val start = data.u32le(8)
    val scannedThrough = data.u32le(12)
    val requestedThrough = data.u32le(16)
    val abandonedBelow = if (version >= 2L) {
        if (data.size < 28) return null
        data.u32le(20)
    } else {
        0L
    }
    if (scannedThrough + 1L < start || requestedThrough < scannedThrough) return null

    val headerSize = if (version >= 2L) 28 else 24
    val outstandingCount = data.u32le(if (version >= 2L) 24 else 20)
    val outstandingSize = if (version >= 3L) 6L else 5L
    if (outstandingCount !in 0L..4_096L) return null
    val gaveUpCountOffset = headerSize.toLong() + outstandingCount * outstandingSize
    if (gaveUpCountOffset > data.size - 4L) return null
    val gaveUpCount = data.u32le(gaveUpCountOffset.toInt())
    val gaveUpSize = if (version >= 3L) 6L else 4L
    if (gaveUpCount !in 0L..4_096L) return null
    val requiredSize = gaveUpCountOffset + 4L + gaveUpCount * gaveUpSize
    if (requiredSize > data.size.toLong()) return null

    return CfLedgerState(scannedThrough, abandonedBelow)
}

private fun parseSavedBlocksFloorHeight(data: ByteArray): Long? {
    if (data.size < 4) return null
    val count = data.u32le(0)
    if (count !in 1L..100_000L) return null

    var offset = 4
    var floor = Long.MAX_VALUE
    repeat(count.toInt()) {
        if (offset + 8 > data.size) return null
        val blockLength = data.u32le(offset)
        val height = data.u32le(offset + 4)
        if (blockLength > Int.MAX_VALUE || blockLength > data.size - offset - 8) return null
        floor = minOf(floor, height)
        offset += 8 + blockLength.toInt()
    }
    return floor.takeUnless { it == Long.MAX_VALUE }
}

private fun ByteArray.u32le(offset: Int): Long {
    if (offset < 0 || offset + 4 > size) return -1L
    return (this[offset].toLong() and 0xffL) or
        ((this[offset + 1].toLong() and 0xffL) shl 8) or
        ((this[offset + 2].toLong() and 0xffL) shl 16) or
        ((this[offset + 3].toLong() and 0xffL) shl 24)
}
