package app.aroundtheblock.wallet.core

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.asset.AssetManager
import app.aroundtheblock.wallet.core.asset.DeadSendPredicate
import app.aroundtheblock.wallet.core.asset.OrphanSendPredicate
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.model.SyncFrontierSession
import app.aroundtheblock.wallet.core.model.SyncState
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.sync.AccountScanPolicy
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade
import app.aroundtheblock.wallet.core.sync.clearTransactionCacheForRebuild
import app.aroundtheblock.wallet.core.sync.SavedBlockStore
import app.aroundtheblock.wallet.core.sync.SavedTransactionsCheckpoint
import app.aroundtheblock.wallet.core.sync.SavedTransactionsStore
import app.aroundtheblock.wallet.core.security.EncryptedData
import app.aroundtheblock.wallet.core.security.KeyStoreManager
import app.aroundtheblock.wallet.core.security.KeystoreAuthFailure
import app.aroundtheblock.wallet.core.security.KeystoreKeyInvalidatedException
import app.aroundtheblock.wallet.core.security.KeystoreUserAuthRequiredException
import app.aroundtheblock.wallet.core.security.DataKeyHolder
import app.aroundtheblock.wallet.core.security.PinLayerKey
import app.aroundtheblock.wallet.core.security.PinLayerLockedException
import app.aroundtheblock.wallet.core.security.PinLayerState
import app.aroundtheblock.wallet.core.security.PinSeedLayer
import app.aroundtheblock.wallet.core.security.AuthBoundProbe
import app.aroundtheblock.wallet.core.security.BoundKeyState
import app.aroundtheblock.wallet.core.security.SeedKeyReadiness
import app.aroundtheblock.wallet.core.security.SeedKeyStatus
import app.aroundtheblock.wallet.core.security.seedKeyReadinessFor
import app.aroundtheblock.wallet.core.security.seedKeyStatusFor
import app.aroundtheblock.wallet.core.security.boundKeyStateOnFailure
import app.aroundtheblock.wallet.core.security.keystoreAuthFailureOf
import app.aroundtheblock.wallet.core.security.neverOpens
import app.aroundtheblock.wallet.core.wallets.StoreScope
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import app.aroundtheblock.wallet.core.wallets.WalletIds
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts
import app.aroundtheblock.wallet.core.wallets.WipeOwedStores
import app.aroundtheblock.wallet.core.wallets.storageSuffix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class WalletState {
    data object NoWallet : WalletState()
    data object Locked : WalletState()
    data object Unlocked : WalletState()
}

/** [WalletManager.sealedIdentityIs]: the sealed wallet is the typed one, another one, or cannot be read. */
enum class SealedIdentity {
    SAME, DIFFERENT, UNREADABLE,
    /**
     * PIN-LAYER: the record is sealed under the PIN layer and no data key in this process opens it (the
     * lost-PIN state: the key was wrapped under the PIN that is gone). Only the stored fingerprint can
     * be compared; the wallet then comes back from the typed phrase ([WalletManager.rebuildLayeredRecordFromPhrase]).
     */
    LAYERED,
}

/**
 * Outcome of [WalletManager.clearStuckSends]: [dropped] un-mineable sends
 * removed, [kept] left alone (either confirmed on-chain or unconfirmed-but-
 * still-valid), and [assetRowsCleared] phantom owned DigiAsset UTXO rows a
 * dropped dead send fabricated (see [AssetManager.clearDeadAssetSend]).
 */
data class StuckSendResult(
    val dropped: Int,
    val kept: Int,
    val assetRowsCleared: Int,
    /** Of [dropped], how many were ORPHANS — spending a parent the wallet no longer has, so
     *  they could never confirm and no peer would ever accept them. Reported separately
     *  because it is a different failure from a merely-dead send, and a user who was told
     *  "nothing to clear" by an earlier version deserves to see that it found something. */
    val orphansCleared: Int = 0,
    /** Of [dropped], how many were STALE (BRStaleSend.h, through NativeBridge.staleSendIsStale): valid,
     *  unconfirmed a day or more, and unknown to the network -- never relayed, so nothing would ever have
     *  released their coins (4.1.3, review R8). Every unconfirmed DigiDollar send is held pending, so one
     *  that never relayed kept its coins for good. */
    val staleCleared: Int = 0,
    /** TX-QUEUE PR 8 (design 6.5): stale sends a cancel can be made for. They are not removed: the screen offers
     *  "Cancel this send", because a removal does not stop a send and a cancel that confirms does. */
    val cancellable: List<String> = emptyList(),
    /** Of [kept], the stuck sends this pass meant to remove and did not, or not for good. Never "nothing to clear". */
    val notRemoved: Int = 0,
    /** The wallet could not give its list of sends: this pass looked at nothing. */
    val unreadable: Boolean = false,
)

/**
 * The `cf_birth_height` value to persist for a given native birth-checkpoint height,
 * or null to CLEAR the pref. Only a POSITIVE height is ever persisted: a 0 (or
 * negative) height means "unknown", and writing 0 would floor the compact-filter
 * scan at genesis — the full ~23M-block, multi-hour scan that never finishes on an
 * interruption. When null, callers remove the pref so SyncService falls back to its
 * own default (the saved-blocks tip / wallet birth checkpoint) rather than genesis.
 * Extracted so the recovery/rescan persistence decision is unit-testable without JNI.
 */
internal fun cfBirthHeightToPersist(rawBirth: Long): Long? = rawBirth.takeIf { it > 0L }

/** The creation time handed to native when the wallet is rebuilt from the stored seed before any
 *  wallet_creation_time existed. */
internal const val DEFAULT_RESTORE_CREATION_TIME = 1774252800L

// The seed record in `dgb_wallet_seed` (AND-005): written whole by WalletManager.writeSeedRecord.
private const val KEY_CREATION_TIME = "wallet_creation_time"
private const val KEY_RECORD_VERSION = "seed_record_version"
private const val KEY_HAS_PASSPHRASE = "seed_has_passphrase"
private const val KEY_FINGERPRINT_V1 = "seed_fingerprint"
private const val KEY_FINGERPRINT_V2 = "seed_fingerprint_v2"

/** PIN-LAYER, on a layered record only: which data key it is sealed under ([DataKeyHolder.idOf]). */
internal const val KEY_LAYER_KEY_ID = "pin_layer_key_id"

/**
 * PIN-LAYER, on a layered record only: the wallet's identity ([SeedFingerprint.v2]), written with the
 * layer. 4.1.6 does not know this key, so it outlives the fingerprint a downgrade rewrites.
 */
private const val KEY_LAYER_IDENTITY = "pin_layer_identity"
/** How the wallet came to be on this device: [ORIGIN_CREATED] or [ORIGIN_RESTORED]; absent on a
 *  record written before 4.1.2, which may be either. */
/** One create or restore at a time in this process, whatever asks: one that is still running outlives the screen and ViewModel that started it. */
private val WALLET_WRITE_LOCK = Any()

/**
 * One seed-key migration at a time per seed record, in this process, whichever [WalletManager]
 * asks (KS-LOCK-WARN review): the bind on return from the lock settings can meet an unlock's or a
 * signer's legacy decrypt. Two migrations at once could both find no auth-bound key and both generate
 * one; the second generation replaces the first key, and a v2 record sealed under the first then
 * lands with the legacy key deleted: the seed is lost (SeedKeyMigrationConcurrencyTest).
 *
 * Held only around synchronous Keystore and prefs calls, never across a prompt or a suspension. The locks
 * taken inside it (KeyStoreManager's, DatabaseKeyProvisioner's) never call back here, so it cannot deadlock with the device-credential prompt (which runs in
 * the UI and only ever retries after the migration has returned) or with the main thread (which at
 * worst waits for one migration's Keystore calls).
 */
private val SEED_MIGRATION_LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()
private const val KEY_ORIGIN = WatchedAccounts.ORIGIN_KEY
private const val ORIGIN_CREATED = "created"
private const val ORIGIN_RESTORED = WatchedAccounts.ORIGIN_RESTORED
/** The network of a wallet other than `legacy` ([WalletStores.NETWORK_KEY]). */
private const val KEY_NETWORK = WalletStores.NETWORK_KEY

/** The version this release writes the seed record at: written whole, in one commit, saying whether it has a passphrase. */
private const val SEED_RECORD_VERSION = 1

/** Ciphertext and IV keys of the seed and passphrase envelopes, under the auth-bound key and under the legacy one. */
private val V2_ENVELOPE_FIELDS = listOf("encrypted_seed_v2", "encrypted_seed_iv_v2", "encrypted_pass_v2", "encrypted_pass_iv_v2")
private val LEGACY_ENVELOPE_FIELDS = listOf("encrypted_seed", "encrypted_seed_iv", "encrypted_pass", "encrypted_pass_iv")

/**
 * What a write of the seed record does with the wallet's properties: `watched_accounts`
 * ([WatchedAccounts.KEY]) and the Digi-ID keys ([WalletIdentityStore.KEYS]). None of them is one of
 * [SEED_RECORD_FIELDS]: a record write never drops them by being "written whole".
 */
private sealed class PropertiesWrite {
    /** A rewrite of the same wallet (a migration): every property stays exactly as the store holds it, readable or not. */
    data object Keep : PropertiesWrite()

    /**
     * A new record: the properties hold exactly [properties] (`watched_accounts` absent when empty).
     * Nothing of an earlier record's survives.
     */
    data class New(val properties: WalletIdentityProperties) : PropertiesWrite()
}

/** Every field of the seed record. */
private val SEED_RECORD_FIELDS = V2_ENVELOPE_FIELDS + LEGACY_ENVELOPE_FIELDS +
    listOf(KEY_CREATION_TIME, KEY_RECORD_VERSION, KEY_HAS_PASSPHRASE, KEY_FINGERPRINT_V1, KEY_FINGERPRINT_V2, KEY_ORIGIN, KEY_NETWORK,
        KEY_LAYER_KEY_ID, KEY_LAYER_IDENTITY)

/**
 * The creation time handed to native on a restore. Native picks the header anchor (and
 * `getWalletBirthCheckpointHeight`) from it: the latest checkpoint at least a week older. After a
 * one-time history rebuild, [floorTime] is the lowest time the discarded cache gave — its records'
 * times, confirmed or not, and the time of the checkpoint at or below its oldest confirmed height
 * (see [HistoryRebuildOnUpgrade.KEY_FLOOR_TIME]); lowering the time to it keeps that history above
 * the anchor, so the scan can reach it. Never raised; the stored preference is not changed.
 */
internal fun creationTimeForRestore(stored: Long, floorTime: Long): Long {
    val base = if (stored > 0L) stored else DEFAULT_RESTORE_CREATION_TIME
    return if (floorTime > 0L) minOf(base, floorTime) else base
}

// The seams below (each defaulting to the production call) are what let the wipe, the record write
// and the key migration run on a plain JVM; grouping them would hide which call each test replaces.
class WalletManager @Suppress("LongParameterList") constructor(
    private val context: Context,
    private val keyStoreManager: KeyStoreManager,
    private val utxoManager: UtxoManager,
    // Persistent, non-native destructive routine — injectable so wipeWallet() is
    // unit-testable and the manual + auto (PIN wipe-after-N) wipes share one path.
    private val dataEraser: WalletDataEraser = AndroidWalletDataEraser(context),
    // Native pre-wipe quiesce, injectable so a pure-JVM wipe test needn't load the
    // native lib (NativeBridge's init { System.loadLibrary } would crash off-device).
    // The default lambda body only touches NativeBridge when actually invoked.
    private val quiesceNative: () -> Unit = { NativeBridge.stopSync(); NativeBridge.lockSession() },
    // Nullable + defaulted so existing pure-JVM constructions (WalletWipeTest)
    // keep compiling unchanged. No circular dependency: AssetManager (and
    // everything it depends on — DAOs, AssetMetadataService, the network
    // client) never references WalletManager, so this is a one-directional
    // edge in the Hilt graph. Only clearStuckSends() uses it (dead-send
    // phantom asset-row cleanup); every other WalletManager method is
    // unaffected if it's null.
    private val assetManager: AssetManager? = null,
    // The app-side half of a wipe (Hub login held in memory, DigiStamp web session) — core
    // cannot see those, so the app module supplies it (AppModule). Defaulted so pure-JVM
    // constructions keep compiling; the default has nothing to end and says so truthfully.
    private val identitySessions: IdentitySessionWipe = IdentitySessionWipe { true },
    // Every wallet's Hub session is revoked on the server, best effort, before the wipe erases the
    // tokens (AppModule wires StoredHubSessionRevoke). Nothing to revoke by default.
    private val hubRevoke: app.aroundtheblock.wallet.core.digiscope.HubSessionRevoke =
        app.aroundtheblock.wallet.core.digiscope.HubSessionRevoke.NONE,
    /**
     * Marks the erasure owed, durably, BEFORE a wipe erases anything (4.1.2 row 24): a process death in
     * the seconds the wipe runs used to leave the Hub token, the DB key and the database with no retry
     * once the seed was gone. The app's launch backstop finishes an owed erasure and clears the mark
     * when a wipe verifies (FreshStartAfterWipe).
     */
    private val markErasureOwed: () -> Unit = {},
    // Native wallet creation and the native calls around storing a wallet's record, injectable so
    // a pure-JVM test can drive createWallet/recoverWallet and the seed record they write
    // (NativeBridge's init loads the native library, which a JVM cannot). Each default touches
    // NativeBridge only when invoked.
    private val createNative: (mnemonic: ByteArray, passphrase: ByteArray?) -> Boolean =
        { m, p -> NativeBridge.createWalletFromBytes(m, p) },
    private val recoverNative: (mnemonic: ByteArray, creationTime: Long, passphrase: ByteArray?, accounts: Int) -> Boolean =
        { m, t, p, a -> NativeBridge.recoverWalletFromBytes(m, t, p, a) },
    private val seedNative: (mnemonic: ByteArray, passphrase: ByteArray?) -> ByteArray? =
        { m, p -> NativeBridge.mnemonicToSeed(m, p) },
    /** [NativeBridge.recoverySecretFromPhrase]: what Recover funds works with. */
    private val recoverySecretNative: (mnemonic: ByteArray, passphrase: ByteArray?) -> ByteArray? =
        { m, p -> NativeBridge.recoverySecretFromPhrase(m, p) },
    private val rescanNative: () -> Unit = { NativeBridge.rescan() },
    private val birthHeightNative: () -> Long = { NativeBridge.getWalletBirthCheckpointHeight() },
    // The database password's record must not depend on the seed's legacy key when that key is
    // deleted. Injectable for the same reason as the above; the default reaches the Keystore only
    // when invoked.
    private val releaseDatabaseKey: () -> Boolean =
        { app.aroundtheblock.wallet.core.db.DatabaseKeyProvisioner.forContext(context).releaseLegacyWrap() },
    // The rebuild's STOP_SYNC step, injectable for the same reason as the above.
    private val stopSyncForRebuild: () -> Unit = { NativeBridge.stopSync() },
    // The wallet this manager reads and writes. Every store call below passes it, so none falls
    // back to the process's active wallet.
    private val scope: WalletScope = WalletScope.legacy(isTestnet(context)),
    // The native calls of restoreFromDisk and its waits, injectable for the same reason as the above.
    private val restoreNative: (mnemonic: ByteArray, creationTime: Long, passphrase: ByteArray?, accounts: Int) -> Boolean =
        { m, t, p, a -> NativeBridge.restoreWalletFromBytes(m, t, p, a) },
    private val stopSyncNative: () -> Unit = { NativeBridge.stopSync() },
    private val peerCountNative: () -> Int = { NativeBridge.getPeerCount() },
    private val loadTxNative: (records: ByteArray) -> Int = { NativeBridge.loadSerializedTransactions(it) },
    private val sleep: (millis: Long) -> Unit = { Thread.sleep(it) },
    // Read-back of every store of a scope (prefs incl. the seed record, files, database files, the
    // floor key; not Keystore aliases). Injectable for the same reason as the above.
    private val storesLeft: (WalletScope) -> Boolean =
        { app.aroundtheblock.wallet.core.wallets.WalletStoreEraser(context).storesLeft(it) },
    // The wipe removes every wallet (one PIN guards them all): it erases each wallet's record and
    // stores through this eraser's phases, legacy's through [dataEraser].
    private val scopeEraser: app.aroundtheblock.wallet.core.wallets.WalletStoreEraser =
        app.aroundtheblock.wallet.core.wallets.WalletStoreEraser(context),
    // Every seed key alias of every wallet, which the wipe deletes and reads back. Not
    // [keyStoreManager], which is bound to this manager's own wallet.
    private val keystoreAliases: KeystoreAliases = AndroidKeystoreAliases,
    // Every wallet id on the device, as [ActiveWallet.everyWalletId] finds them (the registry, the
    // seed records and key records on disk, the Keystore aliases and the ids an earlier wipe still
    // owes a store erase). Injectable because in-memory test
    // prefs create no files to list.
    private val allWalletIds: () -> List<String> = {
        app.aroundtheblock.wallet.core.wallets.ActiveWallet.everyWalletId(context) { keystoreAliases.aliases() }
    },
    // The compiled checkpoint table's lookup, injectable for the same reason as the native calls above.
    private val checkpointTimeNative: (height: Long) -> Long = { NativeBridge.getCheckpointTimeAtOrBelow(it) },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    // The wallet's own unconfirmed sends, which the rebuild notes before it clears them (TX-QUEUE PR 5).
    private val walletSends: app.aroundtheblock.wallet.core.send.WalletSends =
        app.aroundtheblock.wallet.core.send.WalletSends.Bridge,
    // The checkpoint writer a removal saves through.
    private val sendSaver: () -> app.aroundtheblock.wallet.core.send.SendOrder.Saver =
        { app.aroundtheblock.wallet.core.send.SendOrder.Saver.Of(WalletTxPersister(context, scope = scope)) },
) {
    // Sessions running for the wallet in this process (the sync service), stopped by every wipe
    // before it erases anything. See [WalletSessionStop].
    private val runningSessions = java.util.concurrent.CopyOnWriteArraySet<WalletSessionStop>()

    private val _walletState = MutableStateFlow<WalletState>(WalletState.NoWallet)
    val walletState: StateFlow<WalletState> = _walletState.asStateFlow()

    private val _syncState = MutableStateFlow<SyncState>(SyncState.Idle)
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    /** The process-wide "reached Synced this session" latch every sync-status screen derives
     *  through, so the main card and Network Info cannot disagree. Reset by [enterBackground],
     *  [lock], [lockUi], [clearSyncData] (a new wallet) and [wipeWallet]. */
    val syncFrontierSession = SyncFrontierSession()

    private val prefs: SharedPreferences =
        context.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE)

    // Every address ever shown on the Receive screen, persisted so it can be re-pinned
    // into the native BIP158 watch set on each load — a receive to it can never fall
    // outside the derived gap window and be missed. See NativeBridge.addWatchedAddresses.
    private val watchedPrefs: SharedPreferences =
        context.getSharedPreferences(WalletStores.prefsName("dgb_watched_addrs", scope), Context.MODE_PRIVATE)

    // Off-main scope for the native watch-set pin. Deliberately NOT the caller's thread:
    // getReceiveAddress is invoked from Compose composition on the main thread, and the
    // native pin takes the wallet mutex. See rememberWatchedAddress.
    private val watchScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    init {
        // Check if a wallet exists on disk
        if (hasSavedWallet()) {
            _walletState.value = WalletState.Locked
        }
    }

    /** Check if an encrypted seed exists on disk. */
    fun hasSavedWallet(): Boolean = holdsSeed(prefs)

    private fun holdsSeed(record: SharedPreferences): Boolean =
        record.contains("encrypted_seed") || record.contains("encrypted_seed_v2")

    /** [scope]'s seed record holds a sealed seed (read from the store as this process sees it). */
    private fun holdsSeedRecord(scope: WalletScope): Boolean =
        holdsSeed(context.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE))

    /**
     * Clear the registry `dgb_wallets`, by the rule of every other store of the wipe
     * (WIPE-WRITES-NOTHING, [creatingNoPrefsFile]): true only when the write landed, or there was
     * nothing to write, and the emptied registry has no file on the device, read back. A device that
     * never had a second wallet has no registry file, and a commit to it would make one: it is not
     * written. The file goes here, inside the verdict, whether this clear made it, an earlier wipe
     * did, or it was the device's; it is not left to the delete after the verdict
     * ([deleteWalletNamedPrefsFiles]).
     */
    private fun clearWalletRegistry(): Boolean = creatingNoPrefsFile(context, "WalletManager", listOf(WalletRegistry.PREFS)) {
        clearHeldPrefs(context, "WalletManager", WalletRegistry.PREFS)
    }

    /**
     * Whether PIN setup writes the wallet (creates it, or restores it: RESTORE-PIN-FIRST) from the
     * words onboarding holds.
     *
     * Decided by the wallet STORED on this device, never by what is loaded in memory: a wallet a
     * wipe removed may still be the one this process last loaded, and the words the user has just
     * written down must then become the wallet. A stored wallet is never written a second time — a
     * recomposition finds the one PIN setup has just written, and the lost-PIN path opens the one
     * on disk.
     */
    fun pinSetupCreatesWallet(): Boolean = !hasSavedWallet()

    /** Register a session running for the wallet in this process; every wipe stops it first. */
    fun addSessionStop(stop: WalletSessionStop) {
        runningSessions += stop
    }

    /** The session has ended: later wipes leave it alone. */
    fun removeSessionStop(stop: WalletSessionStop) {
        runningSessions -= stop
    }

    /**
     * Create a new wallet from a mnemonic phrase, and store its record.
     *
     * The wallet exists once its record has landed, and not before: the record — seed, whether there
     * is a passphrase and its envelope, creation time, identity, version — is ONE checked write
     * ([writeSeedRecord]). A write that did not land answers false and leaves "wallet exists" false.
     *
     * @param passphrase NFKD UTF-8 bytes, or null. **The CALLER owns these and must zero them** —
     *   this does not, because wiping a buffer it was merely handed is the mistake jni_derive.c
     *   already had to be corrected for once.
     */
    fun createWallet(mnemonic: String, passphrase: ByteArray? = null): Boolean =
        synchronized(WALLET_WRITE_LOCK) { createWalletLocked(mnemonic, passphrase) }

    private fun createWalletLocked(mnemonic: String, passphrase: ByteArray?): Boolean {
        WipeGuard.newWallet()
        // Default null keeps every existing caller — and every existing wallet — unchanged.
        if (passphrase != null && (passphrase.size > Bip39Passphrase.MAX_BYTES || Bip39Passphrase.hasNul(passphrase))) return false
        val mnemonicBytes = mnemonic.toByteArray(Charsets.UTF_8)
        try {
            // KS-BIND: sealed BEFORE the native create, so the seal follows the step's seed-key probe
            // (prepareSeedKeyForNewRecord) with nothing slow between them. Sealed after it, a create
            // that ran past the end of the auth window landed on the legacy key without a prompt.
            val sealed = sealForNewRecord(mnemonicBytes, passphrase) ?: return false
            if (!forgetAccountsCovered()) return false
            val unnameRecords = nameSendRecordsOwner() ?: return false
            // Persist creation time so restoreFromDisk uses the right sync checkpoint — in the record.
            val created = buildingWallet { createNative(mnemonicBytes, passphrase) } &&
                // A created wallet never has account trees: the native create takes no such argument,
                // and the record is written with none (a stale key in the file does not survive it).
                // Its Digi-ID properties are the created row, whatever the file held.
                storeSeedRecord(sealed, mnemonicBytes, passphrase, System.currentTimeMillis() / 1000, ORIGIN_CREATED, PropertiesWrite.New(WalletIdentityProperties.forCreated()))
            if (created) {
                _walletState.value = WalletState.Unlocked
                clearSyncData(keepSendEvidence = false)
                deleteUserRecords()
                rescanNative()
            } else {
                unnameRecords()
            }
            return created
        } finally {
            mnemonicBytes.fill(0)
        }
    }

    /**
     * Recover wallet from mnemonic and creation timestamp, and store its record — one checked write,
     * as [createWallet]; a write that did not land answers false and leaves "wallet exists" false.
     *
     * [identity]: the wallet's properties, written in the record's one commit. No default: a restore
     * says what it is (COINOMI-DIGIID-APP A1). Its [WalletIdentityProperties.watchedAccounts]
     * (NATIVE-FOREIGN-FAMILIES) are the account trees the user said this phrase has coins on: the
     * wallet is opened with them, and this network's scan, which starts at the chosen date, is
     * recorded as covering them.
     */
    fun recoverWallet(
        mnemonic: String,
        creationTimestamp: Long,
        /** NFKD UTF-8 bytes, or null. Caller owns and zeroes them; see [createWallet]. */
        passphrase: ByteArray?,
        identity: WalletIdentityProperties,
    ): Boolean = synchronized(WALLET_WRITE_LOCK) {
        recoverWalletLocked(mnemonic, creationTimestamp, passphrase, identity)
    }

    private fun recoverWalletLocked(
        mnemonic: String,
        creationTimestamp: Long,
        passphrase: ByteArray?,
        identity: WalletIdentityProperties,
    ): Boolean {
        WipeGuard.newWallet()
        val watchedAccounts = identity.watchedAccounts
        if (passphrase != null && (passphrase.size > Bip39Passphrase.MAX_BYTES || Bip39Passphrase.hasNul(passphrase))) return false
        val mnemonicBytes = mnemonic.toByteArray(Charsets.UTF_8)
        try {
            // The creation time is part of the record. Without it restoreFromDisk feeds native the
            // hardcoded 2026 fallback (DEFAULT_RESTORE_CREATION_TIME) → getWalletBirthCheckpointHeight
            // returns the ~2026 checkpoint (~block 21.5M) for EVERY recovered wallet → an older
            // wallet's scan floors ~20M blocks ABOVE its funds and shows empty. Use the user's chosen
            // recovery timestamp; if unknown (0), match native's own time(NULL) default so a restart
            // stays consistent with the first sync.
            val creationTimeSecs =
                if (creationTimestamp > 0L) creationTimestamp else System.currentTimeMillis() / 1000
            // KS-BIND: sealed before the native restore's derivation, as in createWallet.
            val sealed = sealForNewRecord(mnemonicBytes, passphrase) ?: return false
            if (!forgetAccountsCovered()) return false
            // TX-QUEUE PR 5 (design 7.2): whose stores are on this phone, read before the record is replaced.
            val ownersBefore = sendEvidenceOwners()
            // And said on the records of sends, or nothing is restored: a process that dies before the clear below
            // must not show them to the wallet stored now.
            val unnameRecords = nameSendRecordsOwner() ?: return false
            val recovered = if (watchedAccounts.isEmpty()) {
                buildingWallet { recoverNative(mnemonicBytes, creationTimestamp, passphrase, 0) } &&
                    storeSeedRecord(sealed, mnemonicBytes, passphrase, creationTimeSecs, ORIGIN_RESTORED, PropertiesWrite.New(identity))
            } else {
                recordThenOpen(sealed, mnemonicBytes, passphrase, creationTimestamp, creationTimeSecs, identity)
            }
            if (recovered) {
                _walletState.value = WalletState.Unlocked
                // RESTORE-PIN-FIRST: no lost-PIN mark is set here. The app PIN was stored before this
                // record (PIN setup runs the restore after it), so the PIN needs no pass to follow it.
                // Where the account scan starts is this restore's own, written before the open: it stays.
                // The same wallet restored over itself keeps its send marks and records: they are the only evidence
                // of a payment that has not confirmed. Any other wallet's go, and the user is told once what a
                // restore cannot show. An identity that cannot be worked out: nothing is deleted, nothing shown.
                val identityNow = recordIdentity()
                // The owner named above may be a v1: the mnemonic's, of a wallet from before passphrases.
                val sameByV1 = passphrase?.takeIf { it.isNotEmpty() } == null &&
                    OutgoingTxStore(context, scope).owner() == OutgoingTxStore.OWNER_V1 + SeedFingerprint.v1(mnemonicBytes)
                val keepSendEvidence = identityNow == null || identityNow in ownersBefore || sameByV1
                if (sameByV1 && identityNow != null) OutgoingTxStore(context, scope).judgedMine(identityNow)
                clearSyncData(keepAccountsFloor = watchedAccounts.isNotEmpty(), keepSendEvidence = keepSendEvidence)
                if (identityNow != null) deleteForeignUserRecords(identityNow, replaced = !keepSendEvidence)
                if (!keepSendEvidence) markRestored() else if (identityNow != null) dropForeignSendEvidence(identityNow, keepRecords = sameByV1)
                // Nothing is stored for this network now, and its first scan starts at the chosen date
                // with every tree the wallet opened with (design 7.1). Not landing costs nothing: the
                // first sync start records it too (AccountScan.coverAtFirstSync).
                // Only when the clear above left nothing stored: state that survived it was matched
                // without these trees, and is then owed a scan like any other.
                if (watchedAccounts.isNotEmpty() && !(
                        !AccountScan.hasStoredSyncState(context, scope) &&
                            HistoryRebuildOnUpgrade.coverAccounts(
                                context, WatchedAccount.storedNames(watchedAccounts), scope,
                                scannedFrom = HistoryRebuildOnUpgrade.accountsScanFloor(context, scope),
                            )
                        )
                ) {
                    android.util.Log.w("WalletManager", "recoverWallet: the account scan record was not written here; the first sync writes it")
                }
                // PERSIST the compact-filter scan floor NOW, while native
                // g_walletCreationTime still reflects the user's chosen recovery date
                // (jni_wallet.c sets it from creationTimestamp). Without this the birth
                // height lives ONLY in volatile native state: the next app launch rebuilds
                // the wallet from the seed alone (restoreFromDisk passes no timestamp →
                // g_walletCreationTime resets to 0 → getWalletBirthCheckpointHeight returns
                // the GENESIS checkpoint), so the scan silently re-floors at genesis and
                // grinds the full ~23M-block chain (~11-19h) that never finishes on an
                // interruption. Writing cf_birth_height makes the chosen floor DURABLE
                // across restarts (proven on-device: genesis→21.5M cut a 19h scan to ~12m).
                // Mirrors rebuildFromChainRescan(). commit() (sync) so it lands before the
                // rescan()/first sync reads it.
                val birth = runCatching { birthHeightNative() }.getOrDefault(0L)
                val toPersist = cfBirthHeightToPersist(birth)
                val birthKey = WalletStores.cfBirthHeightKey(scope)
                context.getSharedPreferences("dgb_settings", Context.MODE_PRIVATE).edit().apply {
                    if (toPersist != null) putLong(birthKey, toPersist) else remove(birthKey)
                }.commit()
                android.util.Log.i("WalletManager", "recoverWallet: persisted cf_birth_height=$toPersist (raw=$birth)")
                rescanNative()
            } else {
                unnameRecords()
            }
            return recovered
        } finally {
            mnemonicBytes.fill(0)
        }
    }

    /**
     * A restore with account trees: where their scan starts, then the record (the setting and the date,
     * one commit), and only then the native open with the bits. A step that fails leaves no wallet: what
     * was written is put back. A process that dies in between leaves a record that names its trees, its
     * date and its scan floor, so the next start scans for them and no send starts before that.
     */
    private fun recordThenOpen(
        sealed: SealedRecord,
        mnemonicBytes: ByteArray,
        passphrase: ByteArray?,
        creationTimestamp: Long,
        creationTimeSecs: Long,
        identity: WalletIdentityProperties,
    ): Boolean {
        val accounts = identity.watchedAccounts
        // The record is written before the native open has checked the phrase: never for none.
        if (mnemonicBytes.isEmpty()) return false
        val held = HashMap<String, Any?>(prefs.all)
        val putScanStartBack = startAccountsScan(creationTimeSecs) ?: return false
        var opened = false
        var stored = false
        var written: Map<String, Any?>? = null
        try {
            stored = storeSeedRecord(sealed, mnemonicBytes, passphrase, creationTimeSecs, ORIGIN_RESTORED, PropertiesWrite.New(identity))
            if (stored) written = HashMap<String, Any?>(prefs.all)
            opened = stored && buildingWallet { recoverNative(mnemonicBytes, creationTimestamp, passphrase, WatchedAccount.bits(accounts)) }
        } finally {
            if (!opened) {
                // The record first: while it names the trees, where their scan starts must stay.
                // Only the record this restore wrote is taken back: one that reads otherwise by now is
                // another writer's, and the snapshot must not go over it.
                val ours = written != null && HashMap<String, Any?>(prefs.all) == written
                if (stored && !ours) android.util.Log.e("WalletManager", "a failed restore did not put the record back: it is no longer the one it wrote")
                val recordBack = !stored || (ours && putBack(held))
                if (recordBack) putScanStartBack()
            }
        }
        return opened
    }

    /**
     * Store where a restored wallet's account scan starts: this network's own height for
     * [creationTimeSecs], and the date for any other network the record serves. Answers what puts the
     * earlier state back, or null (with it put back) when a height cannot be worked out or a write did
     * not land: the caller then writes no record.
     */
    private fun startAccountsScan(creationTimeSecs: Long): (() -> Unit)? {
        val floor = runCatching { AccountScanPolicy.floorForDate(creationTimeSecs, checkpointTimeNative) }.getOrNull()
        if (floor == null) {
            android.util.Log.w("WalletManager", "account trees: no scan height for the chosen date; nothing stored")
            return null
        }
        val others = networksOfRecord() - scope
        val undo = (others + scope).map { HistoryRebuildOnUpgrade.holdAccountsRecord(context, it) }
        val landed = others.all { HistoryRebuildOnUpgrade.startAccountsRecord(context, it, dateSecs = creationTimeSecs) } &&
            HistoryRebuildOnUpgrade.startAccountsRecord(context, scope, floor = floor)
        if (landed) return { undo.forEach { it() } }
        undo.forEach { it() }
        android.util.Log.w("WalletManager", "account trees: where their scan starts could not be stored; nothing stored")
        return null
    }

    /**
     * Store a wallet's record — one checked write, as [createWallet] — WITHOUT loading the wallet:
     * nothing native is created, recovered or rescanned, and no sync data is cleared. This is how a
     * wallet other than the one this process runs is added; it is loaded by [restoreFromDisk] once
     * it is the active wallet.
     *
     * False, and nothing written (no key made either), when any store of the scope is still present
     * ([app.aroundtheblock.wallet.core.wallets.WalletStoreEraser.storesLeft]): a record is never
     * stored over a wallet's existing state. A leftover Keystore alias does not block it.
     *
     * [identity]: as for [recoverWallet], written in the record's one commit. No default. False, and
     * nothing written, when a wallet that is not [WalletOrigin.RESTORED] is given anything but
     * [WalletIdentityProperties.forCreated] (account trees included).
     *
     * @param passphrase NFKD UTF-8 bytes, or null. The CALLER owns and zeroes them; see [createWallet].
     */
    fun storeRecordOnly(
        mnemonic: String,
        passphrase: ByteArray?,
        creationTimeSecs: Long,
        origin: WalletOrigin,
        identity: WalletIdentityProperties,
    ): Boolean {
        if (passphrase != null && (passphrase.size > Bip39Passphrase.MAX_BYTES || Bip39Passphrase.hasNul(passphrase))) return false
        val watchedAccounts = identity.watchedAccounts
        if (origin != WalletOrigin.RESTORED && identity != WalletIdentityProperties.forCreated()) {
            android.util.Log.w("WalletManager", "wallet record not stored: restore-only properties were given for a wallet that was not restored")
            return false
        }
        WipeGuard.newWallet()
        if (storesLeft(scope)) {
            android.util.Log.w("WalletManager", "wallet record not stored: its scope already holds state")
            return false
        }
        val mnemonicBytes = mnemonic.toByteArray(Charsets.UTF_8)
        try {
            val sealed = sealForNewRecord(mnemonicBytes, passphrase) ?: return false
            val originValue = when (origin) {
                WalletOrigin.CREATED -> ORIGIN_CREATED
                WalletOrigin.RESTORED -> ORIGIN_RESTORED
            }
            val putScanStartBack = if (watchedAccounts.isEmpty()) ({ }) else startAccountsScan(creationTimeSecs) ?: return false
            val stored = storeSeedRecord(sealed, mnemonicBytes, passphrase, creationTimeSecs, originValue, PropertiesWrite.New(identity))
            if (!stored) putScanStartBack()
            // TX-QUEUE PR 5: a wallet added from its phrase starts with none of its earlier sends, like any restore.
            if (stored && origin == WalletOrigin.RESTORED) markRestored()
            // A stored wallet that is not loaded is a locked one, as [init] reads it on the next start.
            if (stored) _walletState.value = WalletState.Locked
            return stored
        } finally {
            mnemonicBytes.fill(0)
        }
    }

    /** The record's identity ([SeedFingerprint.v2] of the derived seed), or null when it holds none. */
    fun recordIdentity(): String? = prefs.getString(KEY_FINGERPRINT_V2, null)

    /** PIN-LAYER: the identity a layered record was sealed with, or null on a record that is not layered. */
    fun layerIdentity(): String? = prefs.getString(KEY_LAYER_IDENTITY, null)

    /** The record's mnemonic-based fingerprint (v1, records from before the derived identity), or null. */
    fun recordFingerprintV1(): String? = prefs.getString(KEY_FINGERPRINT_V1, null)

    /**
     * LOST-PIN-PHRASE-FIRST, step 4a: is the wallet SEALED in this record the one whose identity is
     * [typedIdentity] ([SeedFingerprint.v2] of the seed derived from what the user typed)? The stored
     * fingerprints are plain, unauthenticated prefs, so this, not they, is the authority. Decrypts the
     * seed and the stored passphrase, derives, compares and zeroes every buffer; loads nothing native.
     * A record holding no v2 gets the sealed one written on a match, so the next check needs no decrypt.
     *
     * @throws KeystoreUserAuthRequiredException / KeystoreKeyInvalidatedException as [loadSeed].
     */
    fun sealedIdentityIs(typedIdentity: String): SealedIdentity {
        val seedBytes = try {
            loadSeed()
        } catch (e: PinLayerLockedException) {
            return SealedIdentity.LAYERED
        } ?: return SealedIdentity.UNREADABLE
        var pass: ByteArray? = null
        var derived: ByteArray? = null
        try {
            pass = when (val stored = storedPassphrase()) {
                is StoredPassphrase.Present -> stored.bytes
                StoredPassphrase.None -> null
                is StoredPassphrase.Unknown -> return SealedIdentity.UNREADABLE
            }
            derived = deriveSeedForIdentity(seedBytes, pass) ?: return SealedIdentity.UNREADABLE
            val sealed = SeedFingerprint.v2(derived)
            if (sealed != typedIdentity) return SealedIdentity.DIFFERENT
            if (!prefs.contains(KEY_FINGERPRINT_V2)) prefs.edit().putString(KEY_FINGERPRINT_V2, sealed).commit()
            return SealedIdentity.SAME
        } finally {
            derived?.fill(0)
            pass?.fill(0)
            seedBytes.fill(0)
        }
    }

    /**
     * Restore wallet from persisted encrypted seed on app restart.
     * Stops any running sync first to avoid use-after-free crashes.
     * Returns true if the wallet was successfully restored.
     *
     * @param beforeNative run at the start of the restore's risky native window. The app arms its
     *   restore-crash bracket here (BootGuard.beginRestore), so the bracket covers exactly the work
     *   it is there to watch.
     */
    fun restoreFromDisk(beforeNative: () -> Unit = {}): Boolean {
        // Before anything below can seal the seed anew: which record this is, for records of sends named by it.
        val recordName = seedRecordName()
        val unlock = WipeGuard.unlockBegins()
        val seedBytes = loadSeed() ?: return false
        // The stored passphrase MUST come along. This is the unlock path — it runs on every
        // restart, on resume, and from BootGuard. Rebuilding a passphrase wallet without it
        // derives a different seed, so the wallet would open with different addresses and
        // report a zero balance, on a wallet whose coins are perfectly safe. Null for the
        // overwhelming majority of wallets, which have no passphrase. Read before anything native:
        // a record that cannot say whether it has one is not opened at all (AND-005).
        val stored = storedPassphraseZeroingOnThrow(seedBytes)
        if (stored is StoredPassphrase.Unknown) {
            android.util.Log.w("WalletManager", "wallet record incomplete (${stored.why}); not opened")
            seedBytes.fill(0)
            return false
        }
        val storedPass = (stored as? StoredPassphrase.Present)?.bytes
        // Identity is the DERIVED seed, so a passphrase distinguishes wallets that share a
        // mnemonic. Derived here, before any native work that touches the wallet (the derivation is
        // a pure function): a record read as "no passphrase" whose own identity is a different
        // wallet's — an envelope an earlier release's key migration dropped — is not opened, and
        // nothing of it is overwritten (AND-005).
        val identitySeed = deriveSeedForIdentity(seedBytes, storedPass)
        if (storedPass == null && identitySeed != null && identityContradicts(identitySeed)) {
            android.util.Log.w("WalletManager", "wallet record contradicts its own identity; not opened")
            identitySeed.fill(0)
            seedBytes.fill(0)
            return false
        }
        // The account trees the record names; none when it names none. A value that is there and cannot
        // be read opens the three trees every wallet has and is left as it is, never taken for "none"
        // by a writer ([watchedAccounts] says so to whoever asks). That open is safe only because
        // nothing can be spent from it (AccountScan.sendAllowed refuses every send while the value
        // cannot be read) AND because the history it will store is not recorded as scanned with any
        // account tree: `accounts_covered` is dropped for this network FIRST, and the wallet is not
        // opened until that write has landed. Otherwise the record would outlive history matched with
        // three trees, and no scan would be owed once the value reads again.
        val watched = WatchedAccounts.read(prefs)
        if (watched is WatchedAccounts.Read.Unreadable) {
            val dropped = runCatching { HistoryRebuildOnUpgrade.dropAccountsCovered(context, scope) }.getOrDefault(false)
            if (!dropped) {
                android.util.Log.w("WalletManager", "the record's account trees could not be read and the scan record could not be dropped; not opened")
                identitySeed?.fill(0)
                storedPass?.fill(0)
                seedBytes.fill(0)
                return false
            }
            android.util.Log.w("WalletManager", "the record's account trees could not be read; opened with the wallet's own three, and no send starts")
        }
        // Another wallet's account scan record must not reach this one: dropped before the open, like
        // the unreadable case above, and the wallet is not opened when that does not land.
        if (identitySeed != null && SeedFingerprint.evaluate(storedFingerprints(), seedBytes, identitySeed).seedChanged &&
            !forgetAccountsCovered()
        ) {
            android.util.Log.w("WalletManager", "another wallet's account scan record could not be dropped; not opened")
            identitySeed.fill(0)
            storedPass?.fill(0)
            seedBytes.fill(0)
            return false
        }
        try {
            // The restore's risky native window starts here, so the app's restore-crash bracket is
            // armed here — never for a restore that refused above: a refusal is not a crash.
            beforeNative()
            // CRITICAL: stop sync before replacing the wallet — the peer manager's
            // background threads are using the old wallet pointer. Freeing it
            // while they're running causes SIGSEGV.
            stopSyncNative()
            // Wait for peer manager threads to fully drain. 200ms was insufficient —
            // SIGSEGV crashes were observed on the DefaultDispatch thread after the
            // old wallet was freed. Poll peer count to confirm disconnection, with
            // a hard cap to avoid hanging.
            var waitMs = 0
            while (peerCountNative() > 0 && waitMs < 2000) {
                sleep(100)
                waitMs += 100
            }
            // Extra settle time for threads that may be mid-callback
            sleep(300)

            // Only clear saved blocks/peers if the seed has changed (e.g. after
            // uninstall/reinstall with a different mnemonic). On normal app restarts
            // the seed is the same, so we KEEP the saved blocks to resume sync.
            // v1 (mnemonic-based) is still honoured for installs that predate the derived
            // identity, so upgrading does not clear sync data and re-sync everyone from the floor.
            if (identitySeed == null) {
                // Derivation failed — do NOT guess. Clearing on a failed derivation would throw
                // away good sync data over a transient native error.
                // Worded without the trigger words the NetworkLeakTest gate scans for. That rule
                // is deliberately broad — a line that already mentions the secret is one edit away
                // from interpolating it — so it is respected rather than narrowed.
                android.util.Log.w("WalletManager", "wallet identity unavailable; leaving sync data intact")
            } else {
                val verdict = SeedFingerprint.evaluate(storedFingerprints(), seedBytes, identitySeed)
                val recordsAreMine = sendRecordsAre(
                    verdict.v2ToWrite, SeedFingerprint.v1(seedBytes), hasPassphrase = storedPass?.isNotEmpty() == true, recordName,
                )
                // Its account scan record was dropped above, before the native window, or we did not get here.
                // The record still names the account trees, so where their scan starts stays too.
                // TX-QUEUE PR 5: the send evidence has its own verdict, below: "changed" also says "no fingerprint
                // was stored", which is no reason to erase it, and "unchanged" says nothing of what a restore left.
                if (verdict.seedChanged) clearSyncData(keepAccountsFloor = true, keepSendEvidence = true)
                if (verdict.writeV2) {
                    prefs.edit().putString("seed_fingerprint_v2", verdict.v2ToWrite).apply()
                }
                keepLayerIdentity(verdict.v2ToWrite)
                settleSendEvidence(verdict.v2ToWrite, recordsAreMine)
                deleteForeignUserRecords(verdict.v2ToWrite, replaced = false)
            }

            // BIP84 upgrade detection: mark migration complete.
            // Do NOT clear saved blocks or force a rescan — saved transactions
            // already have correct parent/child relationships from the bulk-add.
            // A forced rescan corrupts send transaction amounts because
            // _BRWalletUpdateBalance rebuilds the UTXO chain incrementally,
            // causing BRWalletAmountSentByTx to return wrong values mid-rescan.
            // The wider bloom filter (830 addresses) takes effect naturally
            // on the next sync cycle without needing a full rescan.
            val migrationPrefs = context.getSharedPreferences(WalletStores.prefsName("dgb_sync_data", scope), android.content.Context.MODE_PRIVATE)
            if (!migrationPrefs.getBoolean("bip84_migrated", false)) {
                android.util.Log.i("WalletManager", "BIP84 upgrade detected — marking migration (no rescan)")
                migrationPrefs.edit()
                    .putBoolean("bip84_migrated", true)
                    .apply()
            }

            // Load saved transactions BEFORE creating wallet — recoverWallet uses them
            // so the wallet starts with full tx history and balance is immediately spendable.
            val syncPrefs = context.getSharedPreferences(WalletStores.prefsName("dgb_sync_data", scope), android.content.Context.MODE_PRIVATE)
            // Rebuild transaction history once after an update: a cache written by an earlier
            // build is discarded here, before it is read. Normally already decided at process
            // start (DigiByteApp.onCreate); this covers a network this process has not evaluated.
            // A throw leaves it undone, to be retried on the next launch.
            runCatching { HistoryRebuildOnUpgrade.beforeWalletLoad(context, scope = scope) }
                .onFailure { android.util.Log.w(HistoryRebuildOnUpgrade.TAG, "history rebuild check failed; retried next launch", it) }
            // A rebuild that started clearing and did not finish leaves a partial cache: do not load it.
            // TX-CKPT-CAP: the checkpoint is a file of raw bytes (SavedTransactionsStore), migrated once
            // from the legacy dgb_sync_data hex key, so no 50 MB string is pinned in the prefs map here.
            val rebuildInProgress = HistoryRebuildOnUpgrade.isInProgress(context, scope = scope)
            val savedTx = if (rebuildInProgress) {
                android.util.Log.w(HistoryRebuildOnUpgrade.TAG, "history rebuild in progress; not loading the transaction cache")
                null
            } else {
                runCatching { SavedTransactionsStore.load(context, scope) }
                    .onFailure { android.util.Log.w("WalletManager", "transaction checkpoint read failed", it) }
                    .getOrElse { ByteArray(0) }   // present but unreadable: recorded as a short restore below
            }
            // TX-CKPT-CAP: the flag says a checkpoint of this many records landed; no file beside it means
            // the file was lost, and the restore is short (never a near-tip resume with no history).
            val checkpointedCount = if (syncPrefs.getBoolean("transactions_checkpointed", false)) {
                syncPrefs.getLong(SavedTransactionsStore.KEY_COUNT, 0L)
            } else {
                0L
            }
            if (savedTx == null && !rebuildInProgress && checkpointedCount > 0L) {
                runCatching {
                    if (SavedTransactionsCheckpoint.recordRestore(syncPrefs, null, 0L, checkpointedCount)) {
                        android.util.Log.w(
                            "WalletManager",
                            "Transaction checkpoint of $checkpointedCount records is missing: recorded a short " +
                                "restore, the sync start rebuilds from the birth floor",
                        )
                    }
                }.onFailure { android.util.Log.w("WalletManager", "short-restore record failed", it) }
            }
            if (savedTx != null) {
                // A bad tx cache must NEVER abort the restore or block the seed load below — it is a
                // cache re-derivable from chain; nothing here may throw past this block. An unreadable
                // one (an empty array) loads nothing and is recorded as short.
                var loaded = 0
                try {
                    if (savedTx.size >= 4) {
                        loaded = loadTxNative(savedTx)
                        android.util.Log.i("WalletManager", "Loaded $loaded saved transactions for restore")
                    } else {
                        android.util.Log.w("WalletManager", "Unreadable transaction checkpoint — the restore continues without it")
                    }
                } catch (e: Exception) {
                    android.util.Log.w("WalletManager", "saved transactions restore failed — dropping and continuing", e)
                }
                // TX-CKPT-CAP: a load short of what the checkpoint declares is recorded before the wallet
                // is built from it, so the sync start rebuilds from the birth floor (SyncService's CF
                // preflight) instead of resuming near the tip without that history.
                runCatching {
                    if (SavedTransactionsCheckpoint.recordRestore(syncPrefs, savedTx, loaded.toLong())) {
                        android.util.Log.w(
                            "WalletManager",
                            "Loaded $loaded of ${SavedTransactionsCheckpoint.declaredCount(savedTx)} checkpointed " +
                                "transactions: recorded a short restore, the sync start rebuilds from the birth floor",
                        )
                    }
                }.onFailure { android.util.Log.w("WalletManager", "short-restore record failed", it) }
                // TX-QUEUE D7 (design 5.6): a wallet above the checkpoint limit saved its one send in flight in its
                // own record. Appended LAST to a checkpoint that loaded whole, it enters the wallet as a checkpoint
                // record does. Otherwise it is not placed yet, and the sync loop offers it as the scan moves on.
                runCatching { loadInFlightRecord(savedTx, loaded) }
                    .onFailure { android.util.Log.w("WalletManager", "in-flight record not loaded; offered as the scan moves on", it) }
            }

            // restoreWalletFromBytes builds the wallet from the records loaded just above (the only native
            // call that uses loaded records), with the original creation timestamp so the peer manager
            // starts syncing from the right checkpoint — not NOW.
            val creationTime = prefs.getLong(KEY_CREATION_TIME, 0L)
            // After a one-time history rebuild the anchor goes no later than the oldest record
            // the discarded cache held (creationTimeForRestore); otherwise unchanged.
            val restoreTime = creationTimeForRestore(creationTime, HistoryRebuildOnUpgrade.floorTime(context, scope = scope))
            val success = buildingWallet { restoreNative(seedBytes, restoreTime, storedPass, WatchedAccounts.bits(watched)) }
            if (success) {
                // A wallet still on the disk was not erased, whatever a wipe that failed half way left set. One that
                // a wipe has taken since this unlock read it is not opened: nothing of it stays in memory.
                if (!WipeGuard.opened(unlock, onDisk = ::hasSavedWallet) { _walletState.value = WalletState.Unlocked }) {
                    android.util.Log.w("WalletManager", "a wipe began during the unlock; not opened")
                    runCatching { quiesceNative() }
                    return false
                }
                resolveUnfinishedRemovals()
                // A passphrase stored with a NUL opened the wallet of the part before it; record that (R13).
                if ((stored as? StoredPassphrase.Present)?.legacyNul == true) runCatching { migrateLegacyNulPassphrase() }
            }
            return success
        } finally {
            identitySeed?.fill(0)
            storedPass?.fill(0)
            seedBytes.fill(0)
        }
    }

    /**
     * Every native call that builds a wallet object (create, restore from a phrase, load from disk) runs through
     * here. Whatever the call answers, the object the process held before may be gone, so what was known of the
     * in-flight record's placement in it is forgotten ([app.aroundtheblock.wallet.core.send.InFlightSend.walletBuilt]):
     * the next reader asks the wallet now loaded. Without this a wallet rebuilt in the same process without its
     * record was still read as "placed", and the next tending pass deleted the record of a send in flight
     * (PR 343 final review). Said before the build too: a pass running during it must not act on a placement of the
     * old object and a height read from the new one.
     */
    private fun buildingWallet(build: () -> Boolean): Boolean {
        app.aroundtheblock.wallet.core.send.InFlightSend.walletBuilding(scope)
        return try {
            build()
        } finally {
            app.aroundtheblock.wallet.core.send.InFlightSend.walletBuilt(scope)
        }
    }

    /**
     * TX-QUEUE D7: appends the in-flight record ([app.aroundtheblock.wallet.core.send.InFlightSend]) last to the
     * checkpoint [savedTx] that loaded [loaded] records, and loads that instead, when the checkpoint loaded whole
     * and [app.aroundtheblock.wallet.core.send.InFlightSend.appendLast] allows it. A record whose send was taken
     * back ("rolled back", design 5.6) is deleted, never loaded. A load that does not take exactly one record
     * more is undone: the checkpoint alone is loaded again (the record stays, not placed).
     */
    private fun loadInFlightRecord(savedTx: ByteArray, loaded: Int) {
        val did = app.aroundtheblock.wallet.core.send.InFlightSend.loadWith(
            checkpoint = savedTx,
            loaded = loaded,
            record = app.aroundtheblock.wallet.core.send.InFlightSend.load(context, scope),
            rolledBack = RolledBackSends(context, scope).all(),
            load = loadTxNative,
            deleteRecord = { app.aroundtheblock.wallet.core.send.InFlightSend.delete(context, scope) },
            txidOf = { NativeBridge.rawTransactionId(it) },
        )
        if (did != app.aroundtheblock.wallet.core.send.InFlightSend.Loaded.NO_RECORD) {
            android.util.Log.i("WalletManager", "in-flight record at load: $did")
        }
    }

    /**
     * Lock the wallet — zeros keys from C core memory.
     */
    fun lock() {
        syncFrontierSession.reset()
        NativeBridge.lockSession()
        _walletState.value = WalletState.Locked
    }

    /**
     * The app has gone to the background (MainActivity.onStop), with or without a PIN. Clears the
     * "reached Synced this session" latch, as iOS `WalletCore.enterBackground` does: after a resume
     * the wallet must show it is synced again before a far-ahead peer target is treated as an
     * outlier (SYNC_TARGET_MAX_LEAD) and Send is enabled on it. Until the latch was shared, it lived in
     * the wallet screen's view model, which a backgrounded PIN wallet's unlock route cleared.
     */
    fun enterBackground() {
        syncFrontierSession.reset()
    }

    /**
     * UI-only lock — sets state to Locked so PIN/biometric is required,
     * but does NOT zero the native seed. SyncService continues running
     * in the background with full signing capability.
     */
    fun lockUi() {
        syncFrontierSession.reset()
        _walletState.value = WalletState.Locked
    }

    /**
     * Check if the native wallet is loaded in memory (UI-only lock vs fresh process).
     */
    fun isWalletReady(): Boolean = NativeBridge.isWalletLoaded()

    /**
     * UI-only unlock — flips state without touching the native layer.
     * Used after lockUi() when the wallet is still loaded in memory.
     */
    fun unlockFromUi() {
        _walletState.value = WalletState.Unlocked
    }

    /**
     * Get a new receive address.
     */
    fun getReceiveAddress(index: Int, format: Int = 2): String? {
        val addr = NativeBridge.getReceiveAddress(index, format)
        if (!addr.isNullOrBlank()) rememberWatchedAddress(addr)
        return addr
    }

    /**
     * Persist a Receive-screen address into the watched-address store, and pin it into the
     * native watch set.
     *
     * The prefs write is the DURABLE store — it is replayed into native at sync start
     * (SyncService), and it is the only part that survives a process restart.
     *
     * The native pin is belt-and-braces, NOT the live-detection path. An address returned by
     * [getReceiveAddress] is already in the native match set before that JNI call returns:
     * BRWalletReceiveAddress → BRWalletUnusedAddrs derives it into the chain array and adds it
     * to the wallet's allAddrs set, and the compact-filter element list is rebuilt from live
     * wallet state on every cfilter (nothing is cached). What this pin buys is durability for
     * a later session in which derivation does not reach the address.
     *
     * Fired on [Dispatchers.IO], never inline. ReceiveScreen requests its addresses from a
     * `remember { }` during composition — i.e. on the main thread — and the native call takes
     * the wallet mutex, which the compact-filter element build holds once per block per peer.
     * A synchronous JNI call there is the exact shape of the v3.10.26/27 Pixel ANR. Since the
     * prefs write is the durable path, a late or dropped native pin costs nothing.
     */
    private fun rememberWatchedAddress(addr: String) {
        val cur = watchedPrefs.getStringSet("addrs", emptySet()) ?: emptySet()
        if (!cur.contains(addr)) {
            watchedPrefs.edit().putStringSet("addrs", cur + addr).apply()
        }
        watchScope.launch {
            runCatching {
                if (NativeBridge.isWalletLoaded()) NativeBridge.addWatchedAddresses(arrayOf(addr))
            }.onFailure {
                // Never swallow silently: the prefs replay still covers this address at the next
                // sync start, but a repeated failure here is worth seeing.
                android.util.Log.w("WalletManager", "watch-set pin failed for ${addr.take(6)}…", it)
            }
        }
    }

    /** All persisted Receive-screen addresses, to re-pin into the native watch set on load. */
    fun watchedReceiveAddresses(): Set<String> =
        watchedPrefs.getStringSet("addrs", emptySet()) ?: emptySet()

    /**
     * Recover from a stuck phantom-send chain. The wallet can build a send that spends
     * the unconfirmed change of a previous send; if that base never landed on-chain
     * (the pre-fix confirmation-bug era), every send in the chain spends a coin that
     * does not exist — so all are invalid, never mine, and the durable-resend job
     * re-fires them forever. This drops every recorded outgoing send that is NOT
     * confirmed on-chain: BRWalletRemoveTransaction cascades to dependents and
     * un-spends the real UTXO the chain tied up, then we persist the corrected tx set.
     * The compact-filter sync (already at the chain tip) keeps the restored, real
     * UTXO set confirmed. Confirmed sends are never touched. Unconfirmed sends are
     * gated on [DeadSendPredicate.isDead]: a send that's merely slow to confirm but
     * still valid (no sub-dust output, no conflict) is spared rather than dropped —
     * only a genuinely un-mineable send is removed. A removed dead send also has its
     * OWNED phantom DigiAsset UTXO rows cleaned up via [AssetManager.clearDeadAssetSend]
     * (e.g. an optimistically-inserted asset-change marker for a send that never
     * confirms) — see [StuckSendResult.assetRowsCleared]. Suspend because the asset
     * cleanup is a Room/IO call; callers should invoke this off the main thread
     * (e.g. `withContext(Dispatchers.IO) { walletManager.clearStuckSends() }`).
     */
    suspend fun clearStuckSends(
        /** Whether the network never took a send with these inputs
         *  ([app.aroundtheblock.wallet.core.reconcile.DgbNodeClient.sendNeverRelayed], decided by the core);
         *  the default cannot tell, so no send is cleared as stale. */
        neverRelayed: suspend (txid: String, inputs: List<Pair<String, Int>>) -> Boolean = { _, _ -> false },
        nowS: Long = System.currentTimeMillis() / 1000L,
        /** PR 8: whether a cancel of a txid can be made now ([app.aroundtheblock.wallet.core.send.CancelSend.offer]). */
        cancellable: (txid: String) -> Boolean = { false },
    ): StuckSendResult {
        val store = OutgoingTxStore(context, scope)

        // Sovereign owned-address set, built ONCE for the whole pass (never a
        // third party) so dead-send phantom asset rows can be identified.
        // Null AssetManager (no DI wired, e.g. a bare test construction) means
        // no asset cleanup happens — never a reason to skip the send cleanup.
        val ownedSet = assetManager?.buildOwnedScriptHexes() ?: emptySet()

        // Source candidates from the WALLET'S ACTUAL tx list, NOT just OutgoingTxStore:
        // a dead send created before the store existed (or by a path that never recorded
        // it) still lives in BRWallet and shows in the activity list, so it MUST be
        // clearable. Row format (jni_wallet.c getTransactionDetails):
        //   txHash|amount|fee|blockHeight|timestamp|sent|received  (TX_UNCONFIRMED = INT32_MAX)
        val rows = runCatching { walletSends.details()?.trim()?.lines() }.getOrNull()
            ?: return StuckSendResult(dropped = 0, kept = 0, assetRowsCleared = 0, unreadable = true)

        // Every txid the wallet currently knows, in any confirmation state. Built ONCE for
        // the pass so an orphan check is a set lookup rather than a JNI call per input.
        val walletTxids = rows.mapNotNullTo(HashSet()) { line ->
            line.split("|").firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        }

        // Nothing is removed or written once a wipe has begun: this pass is no session the wipe can stop.
        val stop = WipeGuard.stopSince()
        var dropped = 0
        var kept = 0
        var notRemoved = 0
        val notSaved = ArrayList<Set<String>>()
        val cancelOffered = ArrayList<String>()
        var assetRowsCleared = 0
        var orphansCleared = 0
        var staleCleared = 0
        for (line in rows) {
            if (stop()) break
            // Whole per-row body is guarded: a Room/JNI exception on one stuck tx
            // must not skip the remaining rows or the final persist() below.
            runCatching {
                if (line.isBlank()) return@runCatching
                val p = line.split("|")
                if (p.size < 7) return@runCatching
                val txid = p[0]
                val h = p[3].toLongOrNull() ?: 0L
                val sent = p[5].toLongOrNull() ?: 0L

                val confirmed = h > 0L && h < Int.MAX_VALUE.toLong()
                if (confirmed) return@runCatching                 // on-chain — never touch it
                // Only OUR OWN unconfirmed sends are stuck-send candidates. Incoming
                // (received) txs have sent==0; DigiDollar/asset RECEIVES carry sub-dust
                // marker outputs, so gating on sent>0 keeps the dead-predicate from ever
                // flagging an incoming transfer as a "dead send".
                if (sent <= 0L) return@runCatching

                // Unconfirmed OUTGOING send: read outputs BEFORE any removal
                // (removeTransaction invalidates the tx from BRWallet's view).
                val outputs = walletSends.outputs(txid) ?: emptyList()
                val isValid = runCatching { walletSends.valid(txid) }.getOrDefault(true)
                val dead = DeadSendPredicate.isDead(
                    isValid = isValid,
                    outputs = outputs.map {
                        DeadSendPredicate.OutSats(it.split("|").getOrNull(1)?.toLongOrNull() ?: 0L)
                    }
                )
                // An orphan spends a parent the wallet no longer has, so it can never
                // confirm and no peer will accept it — but it looks healthy to the dead-send
                // predicate (BRWallet reports it VALID from local state, and an asset marker
                // sits above the dust floor). Without this, the only cure was a full
                // rebuild-from-chain re-sync. Reads inputs BEFORE any removal, same as
                // outputs above.
                val orphan = !dead && OrphanSendPredicate.isOrphan(
                    inputs = OrphanSendPredicate.parseInputs(
                        runCatching { walletSends.inputs(txid)?.toTypedArray() }.getOrNull()
                    ),
                    walletTxids = walletTxids,
                )
                if (orphan) {
                    android.util.Log.w(
                        "WalletManager",
                        "clearStuckSends: ${LogTag.tx(txid)} is an ORPHAN — parent missing from the wallet, " +
                            "cannot ever confirm; clearing"
                    )
                }
                // Valid and not orphaned, but a day old and unknown to the network: it never relayed, and
                // nothing else would release its coins (R8). The node is asked only about such a send.
                val ts = p[4].toLongOrNull() ?: 0L
                val stale = !dead && !orphan && NativeBridge.staleSendOldEnough(ts, nowS) &&
                    NativeBridge.staleSendIsStale(ts, nowS, neverRelayed(txid,
                        OrphanSendPredicate.parseInputs(runCatching { walletSends.inputs(txid)?.toTypedArray() }.getOrNull())
                            .map { it.prevTxid to it.prevVout }))
                if (stale) {
                    android.util.Log.w("WalletManager",
                        "clearStuckSends: ${LogTag.tx(txid)} is STALE — a day unconfirmed, unknown to the node, inputs unspent; clearing")
                }
                if (!dead && !orphan && !stale) { kept++; return@runCatching } // slow but still valid — spare it
                // TX-QUEUE PR 8 (design 6.5): a stale send a cancel can be made for is offered a cancel, not removed.
                if (stale && runCatching { cancellable(txid) }.getOrDefault(false)) { cancelOffered += txid; return@runCatching }   // not "kept": offered a cancel

                // Ordering is load-bearing (see dead-asset-send-clear design doc):
                // remove the transaction from the wallet FIRST. Only once native
                // removal has actually succeeded do we drop the local record and
                // clean up owned phantom asset rows. If we deleted the Room rows
                // before removal (or removal fails), the tx is still wallet-known
                // and a subsequent sweepKnownTransactionsForAssets pass would
                // silently re-insert the exact phantom rows we'd have just deleted.
                // TX-QUEUE PR 5 (design 6.5): marked "removed" first, so the user hears before the next send that it
                // could still confirm. Marks that do not land: nothing is removed.
                val removed = app.aroundtheblock.wallet.core.send.SendRemoval.remove(context, scope, txid, walletSends, stop, sendSaver())
                // Not saved: after a restart it may be back, so it is not reported as cleared and its records stay.
                if (removed is app.aroundtheblock.wallet.core.send.SendRemoval.Outcome.NotSaved) notSaved += removed.txids
                if (removed is app.aroundtheblock.wallet.core.send.SendRemoval.Outcome.Kept) { kept++; notRemoved++ }
                if (removed is app.aroundtheblock.wallet.core.send.SendRemoval.Outcome.Done) {
                    removed.txids.forEach(store::remove)
                    dropped++
                    if (orphan) orphansCleared++
                    if (stale) staleCleared++
                    // Removing a parent strands anything built on it — that is how the
                    // orphan we are fixing was most likely created in the first place.
                    // Dropping it from the known set means a later row spending it is
                    // recognised as an orphan within THIS pass rather than surviving to
                    // the next one. Rows earlier in the list than their parent still need
                    // a second pass, which is why the caller may run this more than once.
                    walletTxids.remove(txid)
                    if (assetManager != null) {
                        assetRowsCleared += assetManager.clearDeadAssetSend(txid, ownedSet, outputs)
                    }
                }
            }.onFailure { e ->
                android.util.Log.w("WalletManager", "clearStuckSends: skipping row after exception", e)
            }
        }
        // Each removal saved the wallet itself. One whose save did not land gets one more try.
        if (notSaved.isNotEmpty() &&
            runCatching { sendSaver().save(stop) }.getOrNull() == WalletTxPersister.Result.WRITTEN
        ) {
            notSaved.forEach { it.forEach(store::remove) }
            dropped += notSaved.size
        } else {
            kept += notSaved.size
            notRemoved += notSaved.size
        }
        return StuckSendResult(
            dropped = dropped,
            kept = kept,
            assetRowsCleared = assetRowsCleared,
            orphansCleared = orphansCleared,
            staleCleared = staleCleared,
            cancellable = cancelOffered,
            notRemoved = notRemoved,
        )
    }

    /**
     * Full rebuild from chain. Discards the local transaction cache, the filter-header
     * chain, and the saved block headers, and floors the compact-filter scan at the
     * wallet's birth (or lower: the floor the cache leaves) so EVERY transaction is
     * re-detected and block-stamped against the real chain on the next launch. This cures
     * a corrupted tx graph (phantom chained sends, missing block heights that break
     * confirmation + ordering, phantom coins) without touching the SEED or derived
     * addresses — the wallet is reconstructed entirely from on-chain data. Clearing
     * saved_blocks alongside the filter chain avoids the "in-memory chain too shallow"
     * wedge (the header chain must span the rescan range for the CF driver to resolve
     * filter stop-hashes).
     *
     * The steps, their order and the stop rules are the shared core's (BRChainRebuild.h,
     * which the iOS executor follows too): STOP_SYNC, ARM_RERUN, FLOOR_FROM_CACHE, the
     * clears, CLEAR_OUTGOING_STORE, SET_FLOOR_AT_BIRTH. Between the first two this executor
     * has one step the core's list does not name yet: the sends in flight are noted
     * (SendsInFlightNote). It and the first three are the steps the
     * clears depend on (BRChainRebuildContinuesAfterFailure 0): when one fails the rebuild
     * stops before anything is cleared and returns false; the caller must then NOT restart
     * and tells the user nothing was rebuilt. Once the clears start every later step runs
     * whatever fails, and the result is true: the caller MUST restart the app so the wallet
     * reloads clean and the rescan begins.
     */
    fun rebuildFromChainRescan(): Boolean {
        // NATIVE-FOREIGN-FAMILIES: which account trees the scan this starts covers, asked BEFORE
        // anything is cleared ("is anything stored" is asked of the stores the clears remove). A floor
        // stored for them is carried into the rebuild's floor here; when that does not land they are
        // not recorded as covered, and the next start runs the scan from that floor. With no floor
        // stored the scan goes from genesis; when that cannot be stored the rebuild stops here.
        val accountsCovered = runCatching {
            AccountScan.coveredByRebuild(
                context, scope,
                convertDate = { HistoryRebuildOnUpgrade.convertAccountsScanDate(context, scope, checkpointTimeNative) },
            ) { HistoryRebuildOnUpgrade.lowerFloorReaching(context, it, scope, checkpointTimeNative) }
        }.getOrNull()
        if (accountsCovered == null) {
            logRebuildStopped("coveredByRebuild", "the rerun was not armed")
            return false
        }
        // STOP_SYNC first, so the peer manager can't re-persist saved_blocks /
        // saved_transactions after we clear them (its final persist, if any, runs
        // before the clear below and is therefore overwritten). A live session that did
        // not stop could write the stores back over the clears: stop here.
        val stopped = runCatching { stopSyncForRebuild() }
        if (stopped.isFailure) {
            logRebuildStopped("stopSync", "the rerun was not armed", stopped.exceptionOrNull())
            return false
        }
        // TX-QUEUE PR 5 (design 6.6): every send still in flight is noted before anything is cleared. Their records
        // and the wallet's copies go with the clears, and they are the only evidence of a payment that may still
        // confirm. Not read or not written: stop here, nothing cleared and nothing armed.
        if (!app.aroundtheblock.wallet.core.send.SendsInFlightNote.write(context, scope, walletSends, nowMs())) {
            logRebuildStopped("noteSendsInFlight", "the rerun was not armed")
            return false
        }
        // TX-QUEUE PR 6 (design 6.6): the waiting send is kept, and opens with the "history was rebuilt" notice. Noted
        // before anything is cleared, as the sends in flight are; not written: stop here, nothing cleared.
        if (!runCatching { app.aroundtheblock.wallet.core.send.WaitingSendStore(context, scope).noteHistoryCleared() }.getOrDefault(false)) {
            logRebuildStopped("noteWaitingSend", "the rerun was not armed")
            return false
        }
        // ARM_RERUN before clearing (done unset, in progress, floors kept). A coalesced writer
        // can still put a cache back between the clear below and the process exit; the runner
        // then clears it again at the next start before anything loads it, and only then stamps
        // done. Without it nothing would repeat a clear that did not land: stop here. A commit
        // that returns false has still put the armed values in memory, where the next commit to
        // the file in this process would write them to disk: disarm on this path too.
        val prior = HistoryRebuildOnUpgrade.readState(context, scope = scope)
        if (!HistoryRebuildOnUpgrade.armRerun(context, scope = scope)) {
            logRebuildStopped("armRerun", disarmedNote(HistoryRebuildOnUpgrade.disarmRerun(context, prior, scope)))
            return false
        }
        // FLOOR_FROM_CACHE before the cache goes: its oldest confirmed height and record time
        // into the floor record, so a confirmed transaction below the birth anchor is scanned
        // again. If that does not land the cache's floor would be lost with it: stop, and put
        // the rerun back as it was (if that does not land either, the rerun stays armed, which
        // only defers the rebuild to the next start: its run carries the floor before it clears).
        if (!HistoryRebuildOnUpgrade.floorFromCache(context, scope = scope)) {
            logRebuildStopped("floorFromCache", disarmedNote(HistoryRebuildOnUpgrade.disarmRerun(context, prior, scope)))
            return false
        }
        // NOTE: synchronous (commit), NOT apply(). The caller kills the process
        // (Runtime.exit) immediately after this returns to force a clean reload; an
        // async apply() would be dropped before it flushes, leaving the corrupt cache
        // in place (the tx graph would reload unchanged and the scan would stay at the
        // tip instead of the birth floor). The clear is shared with the one-time
        // history rebuild after an update, so the two cannot drift; see
        // clearTransactionCacheForRebuild for what it removes and why.
        val cleared = clearTransactionCacheForRebuild(context, scope)
        if (!cleared) {
            runCatching { android.util.Log.w(HistoryRebuildOnUpgrade.TAG, "manual rebuild: the clear did not fully land; the next start repeats it") }
        }
        // The step after the clears: this network's history is from here on scanned with the account
        // trees the wallet watches. ONLY after a clear that landed and read back: state that survived
        // it was matched without those trees, so the scan stays owed and no send starts; the armed
        // rerun at the next start records the accounts in the commit that follows its own verified clear.
        if (cleared && !HistoryRebuildOnUpgrade.coverAccounts(context, accountsCovered, scope, HistoryRebuildOnUpgrade.accountsScanFloor(context, scope))) {
            runCatching { android.util.Log.w(HistoryRebuildOnUpgrade.TAG, "manual rebuild: the account scan record did not land; the next start's rerun writes it") }
        }
        OutgoingTxStore(context, scope).clearAll()
        // Floor the compact-filter rescan at the wallet's birth so old tx blocks are
        // re-scanned and stamped (SyncService reads cf_birth_height on sync start).
        // If the birth height is unknown, REMOVE the pref rather than writing 0 —
        // 0 would floor the scan at genesis (~23M blocks). SyncService then falls back
        // to the wallet's birth checkpoint on its own (savedTip is now 0). The floor
        // record carries anything lower (the cache's floor above) into it at sync start.
        val birth = runCatching { NativeBridge.getWalletBirthCheckpointHeight() }.getOrDefault(0L)
        val toPersist = cfBirthHeightToPersist(birth)
        val birthKey = WalletStores.cfBirthHeightKey(scope)
        context.getSharedPreferences("dgb_settings", Context.MODE_PRIVATE).edit().apply {
            if (toPersist != null) putLong(birthKey, toPersist) else remove(birthKey)
        }.commit()
        return true
    }

    /**
     * [rebuildFromChainRescan] with the scan floor carried down to [height] first (LOWER_FLOOR_TO),
     * so the rescan reaches a block a reconcile reported but the wallet could not check (4.1.3
     * row 1). When the floor does not land the rescan would not reach that block: nothing is done
     * and the result is false. Otherwise the result is the rebuild's, and on true the caller
     * restarts the app, as for the plain rebuild.
     */
    fun rebuildFromChainRescanFrom(height: Long): Boolean {
        if (!HistoryRebuildOnUpgrade.lowerFloorTo(context, height, scope)) {
            // The record's values may still be in memory (a commit that returns false keeps them
            // there); they only ever lower the floor, so a later write of them costs a longer scan.
            logRebuildStopped(
                "lowerFloorTo($height)",
                "the rerun was not armed; the lowered floor may stay in the record (floor height " +
                    "${HistoryRebuildOnUpgrade.floorHint(context, scope = scope)}, pending ${HistoryRebuildOnUpgrade.floorPending(context, scope = scope)})",
            )
            return false
        }
        return rebuildFromChainRescan().also { rebuilt ->
            if (!rebuilt) runCatching {
                android.util.Log.w(
                    HistoryRebuildOnUpgrade.TAG,
                    "rescan from $height: the floor was lowered (floor height ${HistoryRebuildOnUpgrade.floorHint(context, scope = scope)}) " +
                        "and stays in the record; the next sync start carries it into the stored floor",
                )
            }
        }
    }

    /**
     * The rebuild that scans this network's history for the wallet's account trees
     * (NATIVE-FOREIGN-FAMILIES, design 7.2 step 4): [rebuildFromChainRescanFrom] from [height], the
     * floor for the date the user chose. [height] is first stored as the account scan floor (only ever
     * lowering it), so a process that dies part-way, or a rebuild that stops, is retried from it at the
     * next start without asking again. The rebuild itself records the accounts as covered once its
     * clears have run ([rebuildFromChainRescan]).
     *
     * A [height] of 0 (the user does not remember) is the scan from genesis.
     *
     * On [AccountsRebuild.STARTED] the caller restarts the app, as for every rebuild. On the other two
     * nothing was cleared. The setting, if it is written, stays written: the scan is then owed, no send
     * starts until it has run, and the next start tries again.
     */
    fun rebuildForAccounts(height: Long): AccountsRebuild {
        // A date chosen on the other network is honoured too. One that cannot be read is replaced by the
        // height chosen now; one that cannot be converted stops here.
        val dateReadable = HistoryRebuildOnUpgrade.accountsScanDate(context, scope) != null
        if (dateReadable && !HistoryRebuildOnUpgrade.convertAccountsScanDate(context, scope, checkpointTimeNative)) {
            logRebuildStopped("convertAccountsScanDate", "the rerun was not armed")
            return AccountsRebuild.NOT_STARTED
        }
        val chosen = AccountScanPolicy.floorForHeight(height)
        // The lower of the chosen height and what is already stored (an earlier choice, the date's height).
        val floor = chosen?.let { HistoryRebuildOnUpgrade.lowerFloor(HistoryRebuildOnUpgrade.accountsScanFloor(context, scope), it) }
        if (floor == null || !HistoryRebuildOnUpgrade.setAccountsScanFloor(context, floor, scope, settlesDate = true)) {
            logRebuildStopped("setAccountsScanFloor($height)", "the rerun was not armed")
            return AccountsRebuild.NOT_STARTED
        }
        // The rebuild would delete the saved copy of a send that is not settled, and the scan cannot
        // re-learn it. The start-up retry waits for the same sends under the same cap.
        if (HistoryRebuildOnUpgrade.accountScanDeferred(context, nowMs(), scope)) {
            logRebuildStopped("accountScanDeferred", "a send is not settled; the rerun was not armed")
            return AccountsRebuild.SENDS_PENDING
        }
        if (!HistoryRebuildOnUpgrade.lowerFloorReaching(context, floor, scope, checkpointTimeNative)) {
            logRebuildStopped("lowerFloorReaching($floor)", "the rerun was not armed")
            return AccountsRebuild.NOT_STARTED
        }
        return if (rebuildFromChainRescanFrom(floor)) AccountsRebuild.STARTED else AccountsRebuild.NOT_STARTED
    }

    /** The answer of [rebuildForAccounts]. */
    enum class AccountsRebuild {
        /** The rebuild ran its clears: restart the app. */
        STARTED,

        /** Nothing was cleared: a write did not land, the floor cannot be reached, or the session did not stop. */
        NOT_STARTED,

        /** Nothing was cleared: one of the wallet's own sends is not settled yet. It is retried at a start once they are, or after the deferral cap. */
        SENDS_PENDING,
    }

    /** The log line of a rebuild that stopped before it cleared anything (BRChainRebuild.h's stop rules). */
    private fun logRebuildStopped(step: String, rerun: String, cause: Throwable? = null) {
        runCatching {
            android.util.Log.w(HistoryRebuildOnUpgrade.TAG, "manual rebuild stopped at $step: nothing cleared; $rerun", cause)
        }
    }

    private fun disarmedNote(disarmed: Boolean): String =
        if (disarmed) "the rerun was put back as it was"
        else "the rerun is STILL ARMED (the disarm did not land either): the next start runs the one-time rebuild"

    /**
     * The wallet's DigiDollar receive address (TD… testnet / DD… mainnet). Null if locked.
     *
     * DO NOT re-add a watch-set pin here. The v4.0.20 version of this method pinned the DD
     * address via [rememberWatchedAddress], described as what makes a DigiDollar receive
     * visible to the compact-filter scan. That was wrong twice over, and measured:
     *
     *  1. The pin is INERT. A DD address is Base58Check over a 34-byte payload (2-byte
     *     "DD"/"TD" version + 32-byte taproot output key), so BRAddressIsValid rejects it and
     *     BRWalletAddWatchedAddress drops it before it reaches the watch set. Even if it were
     *     admitted, BRAddressScriptPubKey cannot encode it, so it would contribute no filter
     *     element.
     *  2. It is also UNNECESSARY. This address encodes the tap-tweaked output key X(Q) of
     *     m/86'/20'/0'/0/0 — the same key as taprootExternalChain[0] — and a DD token output
     *     is a plain P2TR script. The filter element for a DD payment (OP_1 0x20 <X(Q)>, 34
     *     bytes) is therefore ALREADY emitted by the taproot chain. Measured on a real
     *     wallet: present at index 935 of 1045 elements. Pinned by filter_elements_kat so
     *     the alias cannot silently break.
     *
     * Pinning it here additionally leaked a "DD…" string into dumpAllAddresses, which the
     * reconcile path POSTs to the backend in 500-address batches — a privacy regression in a
     * CF-only wallet, and one unparseable entry can fail a whole batch.
     *
     * The real cause of the Ultra missed-DD-receive is documented in
     * docs/superpowers/specs/2026-07-25-watchset-silent-drops-design.md §9.
     */
    fun getDigiDollarReceiveAddress(): String? = NativeBridge.getDigiDollarReceiveAddress()

    /**
     * Start SPV sync.
     */
    fun startSync() {
        NativeBridge.startSync()
        _syncState.value = SyncState.Syncing(0f, 0)
    }

    /**
     * Stop SPV sync.
     */
    fun stopSync() {
        NativeBridge.stopSync()
        _syncState.value = SyncState.Idle
    }

    /**
     * Update sync state (called from NativeCallback).
     */
    fun updateSyncState(state: SyncState) {
        _syncState.value = state
    }

    /**
     * Complete wipe of EVERY wallet on the device — one PIN guards them all, so one wipe removes
     * them all. It destroys each wallet's seed AND all privacy-sensitive derived data (tx history,
     * address set, recorded sends, filter-header chain, Room DB), so a security wipe (manual
     * Settings OR the PIN wipe-after-N backstop) doesn't leave transaction history behind. Both
     * paths call this single routine, and one run covers every wallet ([allWalletIds]: the
     * registry, the seed records and key records on disk, the Keystore aliases and the ids an earlier wipe left
     * on record), BOTH networks' stores, the registry `dgb_wallets` and the identity sessions
     * ([IdentitySessionWipe]).
     *
     * It runs each phase across every wallet before the next phase starts, never one wallet at a
     * time: every seed record first; then, once every record reads back gone, every seed key alias
     * of every wallet (legacy's `dgb_wallet_master(_v2)` included, whichever wallet is active);
     * then every store, each other wallet's by the eraser's one both-networks rule
     * (`WalletStoreEraser.eraseStoresOnBothNetworks`). Order holds across a process death: a wipe
     * cut short leaves no
     * half-loadable wallet and nothing that could decrypt a record that did survive, while a
     * record that is still on the device keeps the key that opens it and stays the wallet its
     * PIN opened before this run. A wipe that could not finish is always one that can be run
     * again, from a device its owner can still open.
     *
     * The first two phases and the registry's clear remove everything a wallet is found by, so
     * before the stores go every other wallet's id is put on record ([WipeOwedStores]) and taken
     * off only when that wallet's stores read back empty on both networks. A store this run could
     * not clear is therefore listed again by the next launch's wipe, which cannot report verified
     * while it is there; a verified wipe leaves neither that record nor an id (INT-2026-11-19-A).
     * The registry is cleared only when every wallet whose stores are left reads back on that
     * record, so a run in which the record's write did not land keeps the registry's entries for
     * the next wipe to list. A record that cannot be read, or whose file is still on the device,
     * is not a verified wipe either. Remaining: a wallet known only by its seed record or key
     * alias has no entry to keep, so if the record's write and one of that wallet's stores both
     * refuse in one run, the next wipe does not list it; and ids in a record file the platform
     * can no longer parse are lost with it.
     *
     * The stores include the names multi-wallet step 2 reserves (WIPE-RESERVED-NAMES; the one
     * list is the plan's task A1, held in code by [WalletStores]). No build writes them yet; the
     * wipe erases them so that a later version's file or key is not left for a downgrade or a
     * rollback build to find. All of it is the third phase, and nothing in the first two waits on
     * any of it: each wallet's key record (`dgb_wallet_keys`, `dgb_wallet_keys_<id>`) is one of
     * that wallet's stores, so one that is left keeps its wallet's id on record as any other store
     * does; legacy's own band stores go on both networks (`saved_filter_headers_legacy<net>.bin`,
     * `saved_cf_ledger_legacy<net>.bin`, `saved_blocks_legacy<net>.bin`, each with its
     * `.bin.tmp`, and the prefs `dgb_sync_data_legacy<net>`, deleted and not only cleared); and
     * the alias `dgb_wallet_keys_wrap` goes with legacy's leftover state. That alias is not a
     * seed key (it will wrap public master keys), so it is neither deleted with the seed keys nor
     * counted in [WipeReport.seedGone]: left behind, it makes the wipe unverified as a store does.
     *
     * Nothing of the wiped wallet keeps running once the erase begins: every session running for
     * it in this process ([WalletSessionStop] — the sync service) is stopped first, then the
     * native session is quiesced (sync stopped, seed zeroed), so nothing writes the wiped stores
     * back after they are erased. The native wallet itself stays loaded — bridge readers rely on it
     * not being taken away under them — and once the seed is gone the app ends this process and
     * starts a fresh one instead, so the next wallet created or restored is made in a process that
     * never loaded the wiped one.
     *
     * Every step is attempted whatever happened to the ones before it — a native session
     * that cannot be stopped, or a store that refuses its write, never keeps the seed on the
     * device. What the run established comes back as a [WipeReport]; entry points do not call
     * this directly but go through [wipeThenReleasePin], which decides about the PIN from it.
     */
    suspend fun wipeWallet(): WipeReport {
        // First of all: from here on no step of this process writes the wallet's transactions or sends back, and one
        // that is writing now is waited for, bounded (a wipe never hangs on it).
        // It stands after a wipe that erased the seed, until this process ends or makes a new wallet.
        WipeGuard.begin()
        var seedGone: Boolean? = null
        return try {
            WalletTxPersister.drainForWipe(WIPE_DRAIN_MS)
            wipeWalletGuarded().also { seedGone = it.seedGone }
        } finally {
            WipeGuard.end(seedGone ?: runCatching { !hasSavedWallet() }.getOrDefault(true))
        }
    }

    private suspend fun wipeWalletGuarded(): WipeReport {
        fun attempt(what: String, block: () -> Boolean): Boolean = wipeStep(what, block)
        // LOST-PIN-PHRASE-FIRST: a phrase proved before the wipe proves nothing about what follows it.
        app.aroundtheblock.wallet.core.security.LostPinMark.clear()

        // Stop what runs the wallet's session in this process, so nothing it holds is written
        // after the erase below. Each one is asked, whatever the one before it did.
        val sessionsStopped = runningSessions.toList()
            .map { session -> attempt("running session") { session.stopForWipe(); true } }
            .all { it }
        // Stop sync and disconnect peers before destroying wallet.
        val quiesced = attempt("native quiesce") { quiesceNative(); true }
        // Before anything is erased, while every token is still readable: ask the server to end each
        // wallet's Hub session. Best effort, and not part of the report.
        revokeHubSessions()
        // Phase 1, every seed record of every wallet FIRST (the ordering invariant above).
        val records = eraseEveryRecord()
        val others = records.others
        val recordGone = records.gone
        // Phase 2, every listed wallet's seed key aliases, only once every record reads back gone.
        if (recordGone) deleteSeedKeys(records)
        // Empty the UTXO table through the still-open handle BEFORE the database files are erased:
        // a write after the erase can create a file by name (a rollback journal) that the eraser's
        // read-back has already passed. Tidiness for this process only, not part of the report.
        try {
            utxoManager.clearAll()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            android.util.Log.w("WalletManager", "wipe: utxo cache not emptied (${t.javaClass.simpleName})")
        }
        // Before any store goes: the registry, the records and the keys are all a later wipe finds a
        // wallet by, and this run removes them. Every other wallet's id is put on record, and comes
        // off only when its stores read back empty (INT-2026-11-19-A). After the seed steps, so no
        // record or key waits on this write; attempted, and what it left is read back below.
        val otherIds = others.map { it.walletId }
        attempt("owed stores noted") { WipeOwedStores.record(context, owed = otherIds) }
        // Phase 3. Regenerable + privacy-sensitive persisted data: legacy's on both networks, then
        // every other wallet's on both networks (a wallet's own network is not trusted to be known),
        // by the eraser's one both-networks rule.
        val othersCleared = LinkedHashMap<String, Boolean>()
        // Whether every wallet whose stores are left reads back on the record (true when none is left).
        var leftOnRecord = false
        val storesCleared = listOf(
            attempt("sync data") { dataEraser.eraseSyncData() },
            attempt("peer cache") { dataEraser.eraseBloomPeerCache() },
            attempt("watched addresses") { dataEraser.eraseWatchedAddresses() },
            attempt("recorded sends") { dataEraser.eraseOutgoingTx() },
            attempt("compact-filter state") { dataEraser.eraseCfSyncState() },
            attempt("database") { dataEraser.eraseDatabase() },
            attempt("leftover state") { dataEraser.eraseLeftoverState() },
            attempt("hub session") { dataEraser.eraseHubSession() },
            attempt("asset media") { dataEraser.eraseAssetMedia() },
        ) + others.map { wallet ->
            attempt("wallet stores") { scopeEraser.eraseStoresOnBothNetworks(wallet) }.also { othersCleared[wallet.walletId] = it }
        } + listOf(
            // The record keeps exactly the wallets whose stores did not read back empty, and the
            // wipe cannot verify while it names one, whichever run put it there, nor while it cannot
            // be read or its file is on the device.
            attempt("owed stores settled") {
                val (cleared, left) = otherIds.partition { othersCleared[it] == true }
                val landed = WipeOwedStores.record(context, owed = left, cleared = cleared)
                // Read back only behind a write that landed: a failed commit still changes what this
                // process reads, and the registry does not go on that view alone. `landed` implies
                // every write landed today (record's contract); both are asked on purpose, so a
                // change to either one alone does not open this gate.
                leftOnRecord = left.isEmpty() ||
                    (landed && WipeOwedStores.everyWriteLanded() && WipeOwedStores.read(context)?.containsAll(left) == true)
                landed && WipeOwedStores.settled(context)
            },
            // The registry goes only once no wallet's record is left (while one is, the registry
            // still lists it), and only once the record of ids holds every wallet whose stores are
            // left: until then the registry is the last thing that lists such a wallet.
            recordGone && leftOnRecord && attempt("wallet registry") { clearWalletRegistry() },
            attempt("identity sessions") { identitySessions.eraseIdentitySessions() },
        )
        // READ-BACK, not "no step threw": the removal of every record is confirmed (above) and no
        // seed key alias of any wallet exists when the Keystore is asked again.
        val seedGone = seedOfEveryWalletGone(records)

        // The state says what is on the device: no wallet only when the seed is gone. Otherwise
        // the wallet still exists behind its PIN and its session has been stopped — Locked.
        _walletState.value = if (seedGone) WalletState.NoWallet else WalletState.Locked
        _syncState.value = SyncState.Idle
        syncFrontierSession.reset()
        val report = WipeReport(
            seedGone = seedGone,
            everythingCleared = sessionsStopped && quiesced && storesCleared.all { it },
        )
        // Last, so nothing of this run writes one back: a verified wipe leaves no file name that
        // says another wallet existed (duress), nor the emptied registry and legacy seed record.
        if (report.verified) records.listed?.let(::deleteWalletNamedPrefsFiles)
        return report
    }

    /** [hubRevoke] for every wallet on the device. Never throws; the wipe does not wait on it. */
    private fun revokeHubSessions() {
        val ids = try {
            (listOf(WalletIds.LEGACY) + allWalletIds()).filter(WalletIds::isValid).distinct()
        } catch (t: Throwable) {
            android.util.Log.w("WalletManager", "wipe: Hub sessions not revoked (${t.javaClass.simpleName})")
            return
        }
        // The Hub stores are not network-suffixed: one scope per wallet names them.
        ids.forEach { id -> wipeStep("hub revoke") { hubRevoke.revoke(WalletScope(id, testnet = false)); true } }
    }

    /**
     * After a verified wipe: delete every preferences file whose name carries one of [listed]'s ids
     * (the emptied stores the per-wallet erase deleted and anything written back since), plus the
     * registry `dgb_wallets` and legacy's seed record `dgb_wallet_seed`. The wipe has deleted both of
     * those inside its verdict already; this pass is for one a later step of the same run wrote back.
     * Best effort, logged by count only: what they held is already gone.
     */
    private fun deleteWalletNamedPrefsFiles(listed: Set<String>) {
        val ids = listed.filter { it != WalletIds.LEGACY }
        val legacyRecord = WalletStores.seedRecordPrefs(WalletScope.legacy(false))
        val names = try {
            java.io.File(context.dataDir, "shared_prefs").list().orEmpty().map { it.removeSuffix(".bak").removeSuffix(".xml") }.toSet()
        } catch (t: Throwable) {
            android.util.Log.w("WalletManager", "wipe: shared_prefs not listed (${t.javaClass.simpleName})")
            return
        }
        val targets = names.filter { name -> name == WalletRegistry.PREFS || name == legacyRecord || ids.any { name.contains(it) } }
        val left = targets.count { name -> !wipeStep("delete a preferences file") { context.deleteSharedPreferences(name) } }
        if (left > 0) android.util.Log.w("WalletManager", "wipe: $left preferences files not deleted")
    }

    /** A wipe step: one that throws has not reported success. Logged by exception class only. */
    private fun wipeStep(what: String, block: () -> Boolean): Boolean = try {
        block()
    } catch (t: Throwable) {
        android.util.Log.e("WalletManager", "wipe: $what did not complete (${t.javaClass.simpleName})")
        false
    }

    /**
     * What [eraseEveryRecord] established: [gone] when every wallet was listed, every record's
     * erase reported landed and no wallet's record reads back; [listed] the wallet ids it erased
     * (null when they could not be listed); [others] every wallet but legacy.
     */
    private class RecordsErased(val gone: Boolean, val listed: Set<String>?, val others: List<WalletScope>)

    /**
     * Phase 1 of every wipe, over every wallet on the device (legacy always among them): erase each
     * seed record, then read every one back. The record is what holds the seed; the key only unwraps
     * it. So the removal of every record is CONFIRMED first — each write landed (the in-memory view
     * of a preferences file shows an edit whether or not it reached the disk, so the write result is
     * part of the evidence) and no record of any wallet is readable any more — and only then may any
     * key go. An id set that cannot be read is one that cannot say every record is gone: legacy is
     * still erased, and [RecordsErased.gone] is false.
     */
    private fun eraseEveryRecord(): RecordsErased {
        val listed: List<String>? = try {
            (listOf(WalletIds.LEGACY) + allWalletIds()).filter(WalletIds::isValid).distinct()
        } catch (t: Throwable) {
            android.util.Log.e("WalletManager", "wipe: wallet ids not listed (${t.javaClass.simpleName})")
            null
        }
        // A seed record is one file for both networks, so the network here only names it.
        val others = listed.orEmpty().filter { it != WalletIds.LEGACY }.map { WalletScope(it, testnet = false) }
        val erased = listOf(wipeStep("wallet record") { dataEraser.eraseSeedCiphertext() }) +
            others.map { wallet -> wipeStep("wallet record") { scopeEraser.eraseRecord(wallet) } }
        val gone = listed != null && erased.all { it } &&
            wipeStep("wallet record read-back") { (listOf(WalletScope.legacy(false)) + others).none(::holdsSeedRecord) }
        return RecordsErased(gone, listed?.toSet(), others)
    }

    /**
     * Phase 2 of every wipe, once [records] is gone: delete every seed key alias the Keystore lists
     * of a wallet in [RecordsErased.listed] — legacy's `dgb_wallet_master(_v2)` included — through
     * the Keystore itself: [keyStoreManager] is bound to this manager's wallet, and with another
     * wallet active it would leave legacy's. An alias of a wallet that was not listed is left: its
     * record was never looked for, and the read-back ([seedOfEveryWalletGone]) counts it, so the
     * retry lists it. Legacy's key may still wrap the database password's record; the database and
     * that record are erased by the wipe, so nothing needs it unwrapped first. Each delete is
     * attempted; what it established is the caller's read-back.
     */
    private fun deleteSeedKeys(records: RecordsErased) {
        val listed = records.listed ?: return
        val seedAliases = try {
            keystoreAliases.aliases().filter { WalletStores.walletIdOfAlias(it) in listed }
        } catch (t: Throwable) {
            android.util.Log.e("WalletManager", "wipe: wallet keys not listed (${t.javaClass.simpleName})")
            return
        }
        seedAliases.forEach { alias -> wipeStep("wallet key") { keystoreAliases.delete(alias); true } }
    }

    /**
     * The wipe's definition of "the seed is gone" ([WipeReport.seedGone]), for every wallet at once:
     * [records] says no wallet's record is left, and the Keystore, asked again, holds no seed key
     * alias of any wallet, listed or not. A Keystore that cannot answer is "not gone".
     */
    private fun seedOfEveryWalletGone(records: RecordsErased): Boolean =
        records.gone && wipeStep("wallet key read-back") {
            keystoreAliases.aliases().none { WalletStores.walletIdOfAlias(it) != null }
        }

    /**
     * The ONE sequence every wipe entry point runs (Settings, the unlock screen, the spend
     * dialog, the launch backstop): wipe, look at what the wipe established, and only then
     * touch the PIN store. `WipeCallSiteGateTest` keeps the entry points on it.
     *
     *  - The PIN store — hash, attempt counters, wipe-after-N setting — is cleared only after
     *    a [WipeReport.verified] wipe. While a wallet may still be on the device, the PIN that
     *    guards it stays, so the app never offers to set a new PIN over a wallet that was not
     *    wiped.
     *  - The owed-wipe flag is released as soon as the seed is verifiably gone, and not
     *    before: until then the launch backstop and the unlock screen keep retrying the wipe;
     *    from then on there is nothing left for a retry to protect, and a wallet created
     *    afterwards must never inherit a wipe that was owed to its predecessor.
     *
     * Runs to its end once started (NonCancellable): a wipe flips the wallet state, which pops
     * the screen — and the scope — that started it. The caller picks the thread.
     *
     * @return what the wipe established. Only a [WipeReport.verified] report means the wallet was
     *   wiped. [WipeReport.seedGone] is the read-back of the seed alone — its record and its key —
     *   and the app acts on it too: once the seed is gone it ends the process that held the wallet,
     *   whether or not every other store confirmed. A wipe that did not run to its end reports
     *   nothing gone.
     */
    suspend fun wipeThenReleasePin(pinManager: app.aroundtheblock.wallet.core.security.PinManager): WipeReport =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            runCatching { markErasureOwed() }.onFailure {
                android.util.Log.e("WalletManager", "erasure not marked owed before the wipe (${it.javaClass.simpleName})")
            }
            val report = try {
                wipeWallet()
            } catch (t: Throwable) {
                android.util.Log.e("WalletManager", "wipe did not run to its end (${t.javaClass.simpleName})")
                WipeReport(seedGone = false, everythingCleared = false)
            }
            if (report.seedGone) {
                runCatching { pinManager.clearWipePending() }.onFailure {
                    android.util.Log.e("WalletManager", "owed-wipe flag not released (${it.javaClass.simpleName})")
                }
            }
            if (report.verified) {
                // PIN-STORE review item 2: a PIN store that is still on disk after its clear leaves the old
                // PIN hash and the wipe-after-N setting behind, so the wipe is NOT verified: the caller
                // marks the erasure owed and the next launch runs this again until the clear lands.
                val pinCleared = runCatching { pinManager.clearPin() }.onFailure {
                    android.util.Log.e("WalletManager", "PIN store not cleared (${it.javaClass.simpleName}); the wipe is not verified")
                }.isSuccess
                if (!pinCleared) return@withContext report.copy(everythingCleared = false)
            }
            report
        }

    /**
     * The way out of an owed wipe that will not complete.
     *
     * While a wipe is owed the unlock screen takes no credential and retries the wipe instead of
     * opening the wallet. That hold is bounded, because a store that will not take its write must
     * never add up to a device that can no longer be opened at all. After the bound the screen
     * asks this and then acts on the answer:
     *
     *  - **true** — no record of ANY wallet is on this device (the wipe's own first step,
     *    [eraseEveryRecord]), so there is nothing left for the owed wipe to hold the screen for.
     *    Every listed wallet's seed key is deleted first, as the wipe's second step, but a key that
     *    will not go, or a Keystore that cannot be listed, does not hold the screen: a key with no
     *    record protects nothing. The flag is released (and only the flag: the PIN store is
     *    untouched, as after any wipe that could not be verified) so onboarding can be offered and
     *    a wallet made from here on does not inherit a wipe owed to its predecessor.
     *  - **false** — a record of some wallet is still on this device (one PIN guards every wallet,
     *    so it does not matter which), so the hold has nothing left to
     *    protect and the screen stands down and takes the PIN, which opens that wallet: a refused
     *    write leaves this process reading what the store's file still holds (see
     *    [AndroidWalletDataEraser]), so a load from the record finds it. The screen still acts on
     *    whether the wallet actually loaded, rather than showing a wallet with nothing in it.
     *    Either way the wipe stays owed: the launch backstop and each later entry to the unlock
     *    screen retry it.
     *
     * The evidence is the stores' own answer to the wipe's first step ([eraseEveryRecord]), asked once more, and not
     * the record read-back on its own. So only a store that TAKES the removal counts as a device
     * with no wallet left, and a store that still refuses its write keeps its owner on the unlock
     * screen — never at onboarding over a wallet that is still there.
     *
     * Runs to its end once started (NonCancellable). The caller picks the thread. A PIN store that
     * refuses the release is reported and the way out is still taken: being able to reach the app
     * at all comes first.
     */
    suspend fun releaseOwedWipeIfNoWalletIsLeft(
        pinManager: app.aroundtheblock.wallet.core.security.PinManager,
    ): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        // Every wallet's record, by the wipe's own first step: one PIN guards them all, so a record of
        // ANY wallet still here is a wallet the owed wipe still holds the screen for. Unknown is
        // "still here": the screen stands down and the PIN decides.
        val records = eraseEveryRecord()
        if (!records.gone) return@withContext false
        // The keys are attempted, as the wipe's second step, but do not decide: a key with no record
        // protects nothing, and one that will not go must not hold a device that has no wallet left
        // at the unlock screen for ever (the PIN would open nothing). The owed erasure retries it.
        deleteSeedKeys(records)
        // The flag goes, but the secrets the unverified wipes left (Hub token, DB key) are still owed
        // their erasure: the next launch finishes it (4.1.2 row 33).
        runCatching { markErasureOwed() }.onFailure {
            android.util.Log.e("WalletManager", "erasure not marked owed (${it.javaClass.simpleName})")
        }
        runCatching { pinManager.clearWipePending() }.onFailure {
            android.util.Log.e("WalletManager", "owed-wipe flag not released (${it.javaClass.simpleName})")
        }
        true
    }

    // ── Seed persistence ────────────────────────────────────────

    /**
     * A wallet record's secrets, sealed before anything is written, under one door: the auth-bound key
     * where the device allows it (docs/specs/keystore-auth-binding.md), else the legacy unbound key.
     * Wallet creation never blocks on binding (the API 28 lesson from 256522c2): ANY failure on the
     * bound door — keygen refused, a lapsed auth window, a vendor quirk — falls back to the legacy one.
     */
    /** [layerKeyId]: the data key the seed is sealed under inside the Keystore's seal, or null when it is not layered. */
    private class SealedRecord(val authBound: Boolean, val seed: EncryptedData, val passphrase: EncryptedData?, val layerKeyId: String?)

    /**
     * KS-BIND. Asked by the step that is about to write a NEW wallet record (PIN setup, after the
     * PIN, for a create and for a first-run restore): can the record be sealed under the auth-bound key right
     * now, and if not, would one device-credential prompt make it possible?
     *
     * Invariant: on a device with a secure lock screen the new record is wrapped under the
     * auth-bound key from creation. The bound key opens for SEED_KEY_AUTH_WINDOW_SECS after any
     * device authentication, so this probes it with a throwaway encryption: an open window answers
     * READY and the record write that follows lands bound with no prompt; a lapsed one answers
     * NEEDS_DEVICE_CREDENTIAL and the caller prompts once, then writes.
     *
     * Writes nothing to the wallet record and reads no secret: a stored record (any existing
     * wallet) is left exactly as it was. Creates the auth-bound key if it is absent, as the seal
     * itself would. Never throws: anything unexpected is UNAVAILABLE, and the seal then falls back
     * to the legacy key as it always has (onboarding is never blocked on binding).
     */
    fun prepareSeedKeyForNewRecord(): SeedKeyReadiness {
        val secure = try { keyStoreManager.isDeviceSecure() } catch (e: Exception) { false }
        if (!secure) {
            android.util.Log.i("WalletManager", "KS-BIND: no secure lock screen; the new record uses the legacy key")
            return SeedKeyReadiness.NO_LOCK_SCREEN
        }
        val probe = probeAuthBoundKey()
        val readiness = seedKeyReadinessFor(deviceSecure = true, probe = probe)
        android.util.Log.i("WalletManager", "KS-BIND: auth-bound key probe=$probe readiness=$readiness")
        return readiness
    }

    /**
     * KS-LOCK-WARN. The user has just set a device screen lock (the no-screen-lock warning sent them
     * to Android settings and they came back with the wallet open). Move the open wallet's seed onto
     * the auth-bound key now, rather than at the next cold start: decrypting a legacy record runs the
     * same verified re-wrap [loadSeed] always runs ([migrateSeedKeyIfNeeded]), and the decrypted bytes
     * are zeroed at once. Nothing new is written by this function itself.
     *
     * Best effort and never throws: a bound record, no record, no lock screen yet, or a key window
     * that has not opened (the re-wrap's encrypt needs a device unlock in the last
     * SEED_KEY_AUTH_WINDOW_SECS) all leave the record exactly as it is, and the unchanged
     * migration still runs at the next cold start. True only when the record is bound afterwards.
     */
    fun bindSeedKeyNowIfPending(): Boolean = try {
        when {
            !hasSavedWallet() -> false
            seedIsAuthBound() -> true
            !keyStoreManager.isDeviceSecure() -> false
            else -> {
                loadOuterSeed()?.fill(0)
                seedIsAuthBound().also {
                    android.util.Log.i("WalletManager", "KS-LOCK-WARN: wallet key bound after a new screen lock=$it")
                }
            }
        }
    } catch (e: Exception) {
        android.util.Log.w("WalletManager", "KS-LOCK-WARN: binding deferred to the next start (${e::class.java.simpleName})")
        false
    }

    private fun probeAuthBoundKey(): AuthBoundProbe = try {
        if (!keyStoreManager.createAuthBoundKey()) {
            AuthBoundProbe.UNAVAILABLE
        } else {
            keyStoreManager.encryptAuthBound(ByteArray(16))
            AuthBoundProbe.READY
        }
    } catch (e: KeystoreUserAuthRequiredException) {
        AuthBoundProbe.AUTH_REQUIRED
    } catch (e: KeystoreKeyInvalidatedException) {
        AuthBoundProbe.INVALIDATED
    } catch (e: Exception) {
        AuthBoundProbe.UNAVAILABLE
    }

    /**
     * KS-BIND. Whether the stored seed is wrapped under the key bound to the device lock, for the
     * Security-settings status line and the no-lock-screen notice. Reads no secret.
     *
     * The record alone is not evidence: removing the device lock invalidates the auth-bound key for
     * good (API 31+ deletes it), and a lock set again later does not bring it back. So the key is
     * asked too ([boundKeyState]); only a key that still opens may be reported BOUND.
     */
    fun seedKeyStatus(): SeedKeyStatus {
        if (!hasSavedWallet()) return SeedKeyStatus.NO_WALLET
        return seedKeyStatusFor(
            hasWallet = true,
            recordBound = seedIsAuthBound(),
            boundKey = boundKeyState(),
            deviceSecure = try { keyStoreManager.isDeviceSecure() } catch (e: Exception) { false },
        )
    }

    /**
     * KS-BIND. What the auth-bound key answers to a throwaway ENCRYPT: it encrypts (window open), or
     * refuses with not-authenticated (window lapsed) — both mean it still opens; a permanently
     * invalidated or absent key never will. Writes nothing and reads no secret; never prompts.
     */
    private fun boundKeyState(): BoundKeyState {
        when (keyStoreManager.authBoundKeyExists()) {
            null -> return BoundKeyState.UNKNOWN
            false -> return BoundKeyState.ABSENT
            true -> {}
        }
        return try {
            keyStoreManager.encryptAuthBound(ByteArray(16))
            BoundKeyState.USABLE
        } catch (e: Exception) {
            boundKeyStateOnFailure(e, keyStoreManager.authBoundKeyExists())
        }
    }

    /**
     * KS-BIND. A read under the auth-bound key failed with [e], which is not one of the typed auth
     * exceptions. When the key is gone or permanently invalidated by the same rule the status line
     * uses ([boundKeyStateOnFailure]), throw [KeystoreKeyInvalidatedException] so the unlock path says
     * "lock removed: restore from your recovery phrase" rather than a generic failure. Otherwise
     * return, and the caller keeps its retryable outcome. Nothing is deleted either way.
     */
    private fun throwIfBoundKeyLost(e: Exception) {
        if (boundKeyStateOnFailure(e, keyStoreManager.authBoundKeyExists()).neverOpens) {
            android.util.Log.w("WalletManager", "KS-BIND: auth-bound key gone or invalidated (${e::class.java.simpleName}); record kept")
            // A missing key alone is no proof while the phone still has its lock ([KeystoreKeyInvalidatedException.proven]).
            val proven = keystoreAuthFailureOf(e) == KeystoreAuthFailure.INVALIDATED || keyStoreManager.deviceLockIsOff()
            throw KeystoreKeyInvalidatedException(e, proven)
        }
    }

    private fun sealRecord(mnemonicBytes: ByteArray, passphrase: ByteArray?, rewrite: Boolean): SealedRecord {
        // PIN-LAYER: with the data key held (a PIN typed in this process), the seed is sealed in the
        // inner envelope first, and the Keystore seals the envelope. With none held it is sealed as
        // today and is layered at a later read that has the key ([layerRecordIfKeyHeld]).
        val dataKey = PinLayerKey.copy() ?: return sealOuter(mnemonicBytes, passphrase, layerKeyId = null, rewrite)
        var inner: ByteArray? = null
        try {
            inner = PinSeedLayer.sealInner(mnemonicBytes, dataKey, pinLayerContext())
            return sealOuter(inner, passphrase, layerKeyId = DataKeyHolder.idOf(dataKey), rewrite)
        } finally {
            dataKey.fill(0)
            inner?.fill(0)
        }
    }

    /** The AAD that binds an inner envelope to this wallet's record (one data key serves every wallet). */
    private fun pinLayerContext(): ByteArray = WalletStores.seedRecordPrefs(scope).toByteArray(Charsets.UTF_8)

    /** The Keystore half of [sealRecord]: [seedBytes] (the mnemonic, or its inner envelope) and the passphrase. */
    private fun sealOuter(seedBytes: ByteArray, passphrase: ByteArray?, layerKeyId: String?, rewrite: Boolean): SealedRecord {
        val mnemonicBytes = seedBytes
        // [rewrite]: a wallet's stored record is sealed anew, so the key it is sealed under is there. It is
        // used, never made: a Keystore lookup that failed can read as "no such key", and a new key under
        // that alias would leave the stored record unreadable if this write then did not land. A record
        // bound to the device lock stays bound: when that key does not seal now, this throws.
        val boundNow = rewrite && seedIsAuthBound()
        if (boundNow || keyStoreManager.createAuthBoundKey()) {
            try {
                return SealedRecord(
                    authBound = true,
                    seed = keyStoreManager.encryptAuthBound(mnemonicBytes),
                    passphrase = passphrase?.let { keyStoreManager.encryptAuthBound(it) },
                    layerKeyId = layerKeyId,
                )
            } catch (e: Exception) {
                if (boundNow) throw e
                android.util.Log.w("WalletManager", "auth-bound blob write failed (${e::class.java.simpleName}) — using legacy key")
            }
        }
        if (!rewrite) keyStoreManager.createKey()
        return SealedRecord(
            authBound = false,
            seed = keyStoreManager.encrypt(mnemonicBytes),
            passphrase = passphrase?.let { keyStoreManager.encrypt(it) },
            layerKeyId = layerKeyId,
        )
    }

    /**
     * Writes a wallet's record — the seed, whether there is a passphrase and its envelope, the creation
     * time, the wallet's identity and the record's version — with ONE checked commit, every field
     * prepared first (AND-005). True only when the write landed and reads back as written. Otherwise
     * this process is put back to what the store held before, so "wallet exists" stays false for a
     * record that never reached the disk, in this process and the next.
     *
     * The passphrase is stored rather than prompted because [restoreFromDisk] runs from resume and
     * BootGuard paths with no UI attached; the cost is stated in the spec: a stored passphrase protects
     * the written BACKUP, not the device, because it sits behind the same door as the mnemonic. A null
     * or empty passphrase is "no passphrase" — BIP39 treats absent and empty identically (salt =
     * "mnemonic"), so the two must remain the same wallet.
     */
    private fun writeSeedRecord(mnemonicBytes: ByteArray, passphrase: ByteArray?, creationTimeSecs: Long, origin: String): Boolean {
        val sealed = sealForNewRecord(mnemonicBytes, passphrase, rewrite = true) ?: return false
        // Its one caller rewrites the record of the SAME wallet: every key the record does not own stays.
        namingAcrossReseal(bytesToHex(sealed.seed.ciphertext))
        return storeSeedRecord(sealed, mnemonicBytes, passphrase, creationTimeSecs, origin, PropertiesWrite.Keep)
    }

    /** The seal half of [writeSeedRecord]: null (logged) when nothing could seal the record. */
    private fun sealForNewRecord(mnemonicBytes: ByteArray, passphrase: ByteArray?, rewrite: Boolean = false): SealedRecord? = try {
        sealRecord(mnemonicBytes, passphrase?.takeIf { it.isNotEmpty() }, rewrite)
    } catch (e: Exception) {
        android.util.Log.e("WalletManager", "wallet record not sealed (${e::class.java.simpleName}); no wallet was made")
        null
    }

    /** The store half of [writeSeedRecord], for a record [sealed] from the same [mnemonicBytes] and [passphrase]. */
    private fun storeSeedRecord(
        sealed: SealedRecord,
        mnemonicBytes: ByteArray,
        passphrase: ByteArray?,
        creationTimeSecs: Long,
        origin: String,
        properties: PropertiesWrite,
    ): Boolean {
        // A created wallet has the created row, whatever asks: never account trees, never another root.
        if (properties is PropertiesWrite.New && origin != ORIGIN_RESTORED && properties.properties != WalletIdentityProperties.forCreated()) {
            android.util.Log.e("WalletManager", "wallet record not stored: restore-only properties were given for a wallet that was not restored")
            return false
        }
        val pass = passphrase?.takeIf { it.isNotEmpty() }
        val identity = identityOf(mnemonicBytes, pass)
        val fields = if (sealed.authBound) V2_ENVELOPE_FIELDS else LEGACY_ENVELOPE_FIELDS
        val (seedCt, seedIv) = fields
        val (passCt, passIv) = fields.drop(2)
        val seedHex = bytesToHex(sealed.seed.ciphertext)
        val held = prefs.all
        val edit = prefs.edit()
        // A record is written whole: nothing of an earlier one survives it.
        SEED_RECORD_FIELDS.forEach { edit.remove(it) }
        edit.putString(seedCt, seedHex).putString(seedIv, bytesToHex(sealed.seed.iv))
        sealed.passphrase?.let { edit.putString(passCt, bytesToHex(it.ciphertext)).putString(passIv, bytesToHex(it.iv)) }
        identity?.let { edit.putString(KEY_FINGERPRINT_V2, it) }
        sealed.layerKeyId?.let { id ->
            edit.putString(KEY_LAYER_KEY_ID, id)
            identity?.let { edit.putString(KEY_LAYER_IDENTITY, it) }
        }
        edit.putLong(KEY_CREATION_TIME, creationTimeSecs)
            .putBoolean(KEY_HAS_PASSPHRASE, sealed.passphrase != null)
            .putInt(KEY_RECORD_VERSION, SEED_RECORD_VERSION)
            .putString(KEY_ORIGIN, origin)
        if (!scope.isLegacy) edit.putString(KEY_NETWORK, if (scope.testnet) WalletStores.NETWORK_TESTNET else WalletStores.NETWORK_MAINNET)
        // The properties (`watched_accounts` and the Digi-ID keys), in the record's one commit. A new
        // record holds exactly what it was given, so a key left in the file by an earlier wallet does
        // not reach this one; a rewrite of the same wallet does not touch any of them.
        if (properties is PropertiesWrite.New) {
            val accounts = properties.properties.watchedAccounts
            edit.remove(WatchedAccounts.KEY).remove(WatchedAccounts.ADDED_LATER_KEY)
            if (accounts.isNotEmpty()) edit.putStringSet(WatchedAccounts.KEY, WatchedAccount.storedNames(accounts).toMutableSet())
            WalletIdentityStore.stage(edit, properties.properties)
        }
        val landed = edit.commit()
        val readsBack = landed &&
            prefs.getInt(KEY_RECORD_VERSION, 0) == SEED_RECORD_VERSION &&
            prefs.getString(seedCt, null) == seedHex &&
            prefs.getString(KEY_LAYER_KEY_ID, null) == sealed.layerKeyId &&
            prefs.contains(KEY_HAS_PASSPHRASE) && prefs.getBoolean(KEY_HAS_PASSPHRASE, false) == (sealed.passphrase != null) &&
            prefs.getLong(KEY_CREATION_TIME, -1L) == creationTimeSecs &&
            (
                properties !is PropertiesWrite.New || (
                    WatchedAccounts.read(prefs) == WatchedAccounts.Read.Known(properties.properties.watchedAccounts) &&
                        WalletIdentityStore.readsBack(prefs, properties.properties)
                    )
                )
        if (readsBack) return true
        android.util.Log.e("WalletManager", "wallet record not stored (landed=$landed); no wallet was made")
        putBack(held)
        return false
    }

    /**
     * After a write to the record store that did not land or did not read back: put [held] — what the
     * store showed before — back into this process's view, and onto disk if that write lands. The file
     * never took the refused write, so this process then reads what the file holds.
     */
    private fun putBack(held: Map<String, *>): Boolean {
        val editor = prefs.edit().clear()
        for ((key, value) in held) {
            when (value) {
                is String -> editor.putString(key, value)
                is Long -> editor.putLong(key, value)
                is Int -> editor.putInt(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        val landed = editor.commit()
        if (!landed) android.util.Log.w("WalletManager", "wallet store: a refused write was put back in this process only")
        return landed
    }

    /** True when the seed blob lives under the auth-bound key. */
    private fun seedIsAuthBound(): Boolean = prefs.contains("encrypted_seed_v2")

    /**
     * Re-wrap an existing wallet's blobs onto the auth-bound key. Runs on the
     * foreground legacy-decrypt path (loadSeed), where the mnemonic is in hand
     * anyway. Verified before destructive: the v2 blob must round-trip decrypt
     * equal BEFORE the legacy blob and key are removed. Every failure aborts
     * quietly and is retried on a later unlock.
     *
     * The legacy key also wrapped the database password's record on installs from before that record
     * had a key of its own (PER-001): the record is moved onto its own key, read back and verified
     * ([releaseDatabaseKey]) before the legacy key is deleted, and while that has not happened the key
     * stays. A passphrase envelope that is there but cannot be read stops the migration, keeping the
     * envelope and the key: dropping it would turn the wallet into a different one.
     */
    private fun migrateSeedKeyIfNeeded(mnemonicBytes: ByteArray) {
        if (seedIsAuthBound()) return
        synchronized(SEED_MIGRATION_LOCKS.computeIfAbsent(WalletStores.seedRecordPrefs(scope)) { Any() }) {
            // Re-checked inside: a migration that finished while this one waited left a v2 record,
            // and this one must not generate a second key over it.
            if (seedIsAuthBound()) return
            migrateSeedKeyLocked(mnemonicBytes)
        }
    }

    /** [migrateSeedKeyIfNeeded]'s body, under its lock. */
    private fun migrateSeedKeyLocked(mnemonicBytes: ByteArray) {
        try {
            if (!keyStoreManager.createAuthBoundKey()) return
            val enc = keyStoreManager.encryptAuthBound(mnemonicBytes)
            val check = keyStoreManager.decryptAuthBound(enc)
            val ok = check.contentEquals(mnemonicBytes)
            check.fill(0)
            if (!ok) {
                android.util.Log.e("WalletManager", "key-wrap migration verify failed — keeping legacy key")
                return
            }
            // Passphrase blob moves through the same door as the mnemonic.
            var passCt: String? = null; var passIv: String? = null
            val legacyEnvelope = envelopeAt("encrypted_pass", "encrypted_pass_iv", authBound = false)
            if (legacyEnvelope != null) {
                val pass = try {
                    keyStoreManager.decrypt(legacyEnvelope.data)
                } catch (e: Exception) {
                    android.util.Log.w("WalletManager", "key-wrap migration deferred: an envelope did not read (${e::class.java.simpleName})")
                    return
                }
                try {
                    if (pass.isNotEmpty()) {
                        val pEnc = keyStoreManager.encryptAuthBound(pass)
                        val pCheck = keyStoreManager.decryptAuthBound(pEnc)
                        val pOk = pCheck.contentEquals(pass)
                        pCheck.fill(0)
                        if (!pOk) return
                        passCt = bytesToHex(pEnc.ciphertext); passIv = bytesToHex(pEnc.iv)
                    }
                } finally {
                    pass.fill(0)
                }
            }
            val edit = prefs.edit()
                .putString("encrypted_seed_v2", bytesToHex(enc.ciphertext))
                .putString("encrypted_seed_iv_v2", bytesToHex(enc.iv))
            if (passCt != null) edit.putString("encrypted_pass_v2", passCt).putString("encrypted_pass_iv_v2", passIv)
            namingAcrossReseal(bytesToHex(enc.ciphertext))
            // commit(): the v2 blob must be ON DISK before anything legacy is removed.
            if (!edit.commit()) return
            prefs.edit()
                .remove("encrypted_seed").remove("encrypted_seed_iv")
                .remove("encrypted_pass").remove("encrypted_pass_iv")
                .commit()
            // The database password's record, re-wrapped under its own key and verified, BEFORE the key
            // that wrapped it is deleted. If that has not happened the key stays, and it is not asked
            // for again: the seed has moved, so this migration does not run again. The record still
            // moves at the next start (WalletDatabaseOpener); the legacy key then wraps nothing and
            // stays until a wipe.
            if (!releaseDatabaseKey()) {
                android.util.Log.w("WalletManager", "legacy key kept: the database key record still depends on it")
                return
            }
            keyStoreManager.deleteLegacyKey()
            android.util.Log.i("WalletManager", "wallet blob re-wrapped onto auth-bound key")
        } catch (e: Exception) {
            // Includes KeystoreUserAuthRequiredException (window lapsed mid-migration):
            // quiet abort, wallet stays on the legacy key until a later unlock.
            android.util.Log.w("WalletManager", "key-wrap migration deferred (${e::class.java.simpleName})")
        }
    }

    /** What the stored record says about the wallet's optional BIP39 passphrase. */
    private sealed class StoredPassphrase {
        data object None : StoredPassphrase()

        /** NFKD UTF-8 bytes. **The caller owns them and must `fill(0)` them.** [legacyNul]: the record holds
         *  a passphrase with a NUL, and [bytes] are the part before it (see [openEnvelope]). */
        class Present(val bytes: ByteArray, val legacyNul: Boolean = false) : StoredPassphrase()

        /** The record cannot say: an error, never "no passphrase" — that would be a different wallet. */
        class Unknown(val why: String) : StoredPassphrase()
    }

    /** A passphrase envelope as stored, under the auth-bound key ([authBound]) or the legacy one. */
    private class Envelope(val data: EncryptedData, val authBound: Boolean)

    /** The envelope stored under [ctKey]/[ivKey], or null when there is none. Throws when it is malformed. */
    private fun envelopeAt(ctKey: String, ivKey: String, authBound: Boolean): Envelope? {
        val ct = prefs.getString(ctKey, null)
        val iv = prefs.getString(ivKey, null)
        if (ct == null && iv == null) return null
        require(ct != null && iv != null) { "half an envelope" }
        return Envelope(EncryptedData(hexToBytes(ct), hexToBytes(iv)), authBound)
    }

    /**
     * What the record says about the passphrase (AND-005).
     *
     * A record written by this release carries a version marker and says whether the wallet has a
     * passphrase; its envelope must then be there and read, and none must be there when it says none.
     * A record with no version marker comes from an earlier release. Its envelope is read if it holds
     * one. Without one it is "no passphrase" only where the record itself shows its passphrase write
     * landed: every earlier release wrote the seed, then the passphrase (or its removal), then the
     * creation time, each write a full snapshot of the store — so a creation time on disk means the
     * passphrase write before it landed too; and a mnemonic-based fingerprint (v1) was only ever written
     * by releases that had no passphrases. Anything else is [StoredPassphrase.Unknown].
     *
     * @throws KeystoreUserAuthRequiredException / KeystoreKeyInvalidatedException as [loadSeed].
     */
    private fun storedPassphrase(): StoredPassphrase {
        val envelope = try {
            envelopeAt("encrypted_pass_v2", "encrypted_pass_iv_v2", authBound = true)
                ?: envelopeAt("encrypted_pass", "encrypted_pass_iv", authBound = false)
        } catch (e: Exception) {
            return StoredPassphrase.Unknown("envelope malformed")
        }
        if (prefs.getInt(KEY_RECORD_VERSION, 0) >= 1) {
            if (!prefs.contains(KEY_HAS_PASSPHRASE)) return StoredPassphrase.Unknown("versioned record without its flag")
            val says = prefs.getBoolean(KEY_HAS_PASSPHRASE, false)
            return when {
                says && envelope == null -> StoredPassphrase.Unknown("record says it has one and holds none")
                !says && envelope != null -> StoredPassphrase.Unknown("record says it has none and holds one")
                envelope == null -> StoredPassphrase.None
                else -> openEnvelope(envelope).let {
                    if (it === StoredPassphrase.None) StoredPassphrase.Unknown("record says it has one and holds an empty one") else it
                }
            }
        }
        if (envelope != null) return openEnvelope(envelope)
        if (prefs.contains(KEY_CREATION_TIME) || prefs.contains(KEY_FINGERPRINT_V1)) return StoredPassphrase.None
        return StoredPassphrase.Unknown("record from an earlier release does not show its write completed")
    }

    /** [storedPassphrase] for [restoreFromDisk], which holds [seedBytes]: zeroed when the read throws. */
    private fun storedPassphraseZeroingOnThrow(seedBytes: ByteArray): StoredPassphrase = try {
        storedPassphrase()
    } catch (t: Throwable) {
        seedBytes.fill(0)
        throw t
    }

    private fun openEnvelope(envelope: Envelope): StoredPassphrase {
        val bytes = try {
            if (envelope.authBound) keyStoreManager.decryptAuthBound(envelope.data) else keyStoreManager.decrypt(envelope.data)
        } catch (e: KeystoreUserAuthRequiredException) {
            throw e
        } catch (e: KeystoreKeyInvalidatedException) {
            throw e
        } catch (e: Exception) {
            if (envelope.authBound) throwIfBoundKeyLost(e)
            return StoredPassphrase.Unknown("envelope did not read (${e::class.java.simpleName})")
        }
        if (bytes.isEmpty()) return StoredPassphrase.None
        // A release before 4.1.2 read the passphrase as a C string, so a record holding one with a NUL opened the
        // wallet of the part before it -- where its funds are. 4.1.2 refused such a passphrase outright and the
        // wallet stopped opening (review R13). Every reader gets the part before the NUL (possibly empty: the
        // wallet of no passphrase); migrateLegacyNulPassphrase rewrites the record once to hold it.
        if (Bip39Passphrase.hasNul(bytes)) {
            val before = Bip39Passphrase.beforeNul(bytes)
            bytes.fill(0)
            return StoredPassphrase.Present(before, legacyNul = true)
        }
        return StoredPassphrase.Present(bytes)
    }

    /**
     * @throws KeystoreUserAuthRequiredException when the auth-bound key needs a fresh
     *   device unlock — foreground callers prompt (DEVICE_CREDENTIAL|BIOMETRIC_STRONG)
     *   and retry; swallowing it to null made the case indistinguishable from corruption.
     * @throws KeystoreKeyInvalidatedException when the device lock screen was removed —
     *   only the written recovery phrase recovers the wallet, and the UI says exactly that.
     */
    private fun loadSeed(layer: Boolean = true): ByteArray? {
        val outer = loadOuterSeed() ?: return null
        if (!PinSeedLayer.isInnerEnvelope(outer)) {
            if (layer) layerRecordIfKeyHeld(outer)
            return outer
        }
        // PIN-LAYER: the Keystore opened the envelope; the data key opens the seed.
        val dataKey = PinLayerKey.copy()
        if (dataKey == null) {
            outer.fill(0)
            throw PinLayerLockedException()
        }
        return try {
            PinSeedLayer.openInner(outer, dataKey, pinLayerContext())
        } catch (e: java.security.GeneralSecurityException) {
            // The held key is not this record's (a PIN store replaced after the record was layered).
            runCatching { android.util.Log.w("WalletManager", "PIN-LAYER: the held data key does not open this record") }
            throw PinLayerLockedException()
        } finally {
            dataKey.fill(0)
            outer.fill(0)
        }
    }

    /** What the Keystore's seal holds: an inner envelope (true), a plain mnemonic (false), or null when it cannot be read now. */
    private fun outerIsEnvelope(): Boolean? = try {
        loadOuterSeed()?.let { outer -> PinSeedLayer.isInnerEnvelope(outer).also { outer.fill(0) } }
    } catch (e: Exception) {
        null
    }

    /** True when the stored seed is sealed under the PIN layer. Decrypts the outer seal only; never throws. */
    fun recordIsPinLayered(): Boolean = outerIsEnvelope() == true

    /**
     * How this wallet's record stands to the PIN layer in this process. The record's own plain fields
     * answer for nearly every call; only one that would be said not to open is looked at behind the
     * Keystore's seal first, since a release before the layer may have replaced it. Never throws.
     */
    fun pinLayerState(): PinLayerState {
        val sealedUnder = prefs.getString(KEY_LAYER_KEY_ID, null)
        if (sealedUnder == null || !hasSavedWallet()) return PinLayerState.NOT_LAYERED
        val held = PinLayerKey.heldId()
        if (held == sealedUnder) return PinLayerState.OPENS
        if (outerIsEnvelope() == false) return PinLayerState.NOT_LAYERED
        return if (held == null) PinLayerState.LOCKED else PinLayerState.NEEDS_PHRASE
    }

    /** PIN-LAYER: layers this record now if it is still plain and the data key is held ([layerRecordIfKeyHeld]). Never throws. */
    fun layerIfPlain() {
        if (!PinLayerKey.held() || !hasSavedWallet() || prefs.contains(KEY_LAYER_KEY_ID)) return
        try {
            loadSeed()?.fill(0)
        } catch (e: Exception) {
            runCatching { android.util.Log.i("WalletManager", "PIN-LAYER: a wallet stays as it is until a later unlock (${e::class.java.simpleName})") }
        }
    }

    /**
     * PIN-LAYER: the record just opened is layered and is [identity]'s. What it says in the open is made
     * true again: 4.1.6, run over it after a downgrade, cannot read the envelope and writes the identity of
     * a wallet that does not exist (the callers rewrite [KEY_FINGERPRINT_V2] themselves).
     */
    private fun keepLayerIdentity(identity: String) {
        val id = PinLayerKey.heldId() ?: return
        if (prefs.getString(KEY_LAYER_KEY_ID, null) == id && layerIdentity() == identity) return
        if (!recordIsPinLayered()) return
        if (!prefs.edit().putString(KEY_LAYER_KEY_ID, id).putString(KEY_LAYER_IDENTITY, identity).commit()) {
            runCatching { android.util.Log.w("WalletManager", "PIN-LAYER: the layer's own identity was not written; tried again at the next unlock") }
        }
    }

    /**
     * PIN-LAYER migration (spec, "The key step at an unlock"): a plain record read while the data key is held is sealed again with the inner layer. Verified
     * before destructive: the new seal must open, outer and inner, to [mnemonicBytes] before the record
     * is replaced, and a record bound to the device lock is never rewritten onto the unbound key. Any
     * failure keeps the plain record exactly as it was and is retried at a later read. Never throws.
     */
    private fun layerRecordIfKeyHeld(mnemonicBytes: ByteArray) {
        if (!PinLayerKey.held() || WipeGuard.wiping) return
        try {
            synchronized(SEED_MIGRATION_LOCKS.computeIfAbsent(WalletStores.seedRecordPrefs(scope)) { Any() }) {
                // Re-checked inside: a migration that finished while this one waited left a layered record.
                val current = loadOuterSeed() ?: return
                val stillPlain = try {
                    !PinSeedLayer.isInnerEnvelope(current) && current.contentEquals(mnemonicBytes)
                } finally {
                    current.fill(0)
                }
                if (!stillPlain) return
                val stored = storedPassphrase()
                if (stored is StoredPassphrase.Unknown) return
                val pass = (stored as? StoredPassphrase.Present)?.bytes
                try {
                    // The layered record must carry this wallet's identity: the forgotten-PIN path can
                    // compare nothing else once the seed is behind the layer.
                    val identity = identityOf(mnemonicBytes, pass) ?: return
                    if (recordIdentity()?.let { it != identity } == true) return
                    val sealed = sealForNewRecord(mnemonicBytes, pass, rewrite = true) ?: return
                    if (!sealOpensTo(sealed, mnemonicBytes)) {
                        runCatching { android.util.Log.e("WalletManager", "PIN-LAYER: the layered seal did not verify; record kept as it was") }
                        return
                    }
                    val origin = prefs.getString(KEY_ORIGIN, null) ?: ORIGIN_RESTORED
                    namingAcrossReseal(bytesToHex(sealed.seed.ciphertext))
                    val landed = storeSeedRecord(sealed, mnemonicBytes, pass, prefs.getLong(KEY_CREATION_TIME, 0L), origin, PropertiesWrite.Keep)
                    runCatching { android.util.Log.i("WalletManager", "PIN-LAYER: wallet record layered=$landed") }
                } finally {
                    pass?.fill(0)
                }
            }
        } catch (e: Exception) {
            runCatching { android.util.Log.w("WalletManager", "PIN-LAYER: layering deferred (${e::class.java.simpleName})") }
        } catch (e: OutOfMemoryError) {
            runCatching { android.util.Log.w("WalletManager", "PIN-LAYER: layering deferred (no memory)") }
        }
    }

    /** [sealed] decrypts under its key and opens, through the held data key, to exactly [mnemonicBytes]. */
    private fun sealOpensTo(sealed: SealedRecord, mnemonicBytes: ByteArray): Boolean {
        val outer = if (sealed.authBound) keyStoreManager.decryptAuthBound(sealed.seed) else keyStoreManager.decrypt(sealed.seed)
        val dataKey = PinLayerKey.copy() ?: run { outer.fill(0); return false }
        return try {
            if (!PinSeedLayer.isInnerEnvelope(outer)) return false
            val opened = PinSeedLayer.openInner(outer, dataKey, pinLayerContext())
            try { opened.contentEquals(mnemonicBytes) } finally { opened.fill(0) }
        } catch (e: java.security.GeneralSecurityException) {
            false
        } finally {
            outer.fill(0)
            dataKey.fill(0)
        }
    }

    /**
     * PIN-LAYER, the forgotten-PIN path (owner decision 2026-12-28: restore from the recovery phrase
     * is the only way back). The record is layered and no key in this process opens it, because the
     * key was wrapped under the PIN that is gone. [mnemonic] + [passphrase], typed by the user, are
     * written as this wallet's record again, sealed as today (the new PIN layers it at its next read).
     *
     * Refused (false, nothing written) unless the record is layered, no held key opens it, and what was
     * typed derives exactly the identity the record stores ([recordIdentity], or [layerIdentity], which a
     * downgrade to 4.1.6 leaves alone): only the same wallet ever replaces it. The creation time, origin and the wallet's properties stay as they were. The
     * caller owns and zeroes both arrays.
     *
     * @throws KeystoreUserAuthRequiredException / KeystoreKeyInvalidatedException as [loadSeed].
     */
    fun rebuildLayeredRecordFromPhrase(mnemonic: ByteArray, passphrase: ByteArray?): Boolean {
        val pass = passphrase?.takeIf { it.isNotEmpty() }
        val stored = setOfNotNull(recordIdentity(), layerIdentity())
        if (stored.isEmpty()) return false
        // The Keystore's refusals (the device-lock prompt, a key lost with the lock) reach the caller,
        // which asks for the device lock and tries again.
        val outer = loadOuterSeed() ?: return false
        val layered = try { PinSeedLayer.isInnerEnvelope(outer) } finally { outer.fill(0) }
        if (!layered) return false
        try {
            loadSeed()?.fill(0)
            return false // a held key opens it: nothing to rebuild
        } catch (e: PinLayerLockedException) {
            // the case this is for
        }
        if (identityOf(mnemonic, pass) !in stored) return false
        val origin = prefs.getString(KEY_ORIGIN, null) ?: ORIGIN_RESTORED
        val creation = prefs.getLong(KEY_CREATION_TIME, 0L)
        val sealed = sealForNewRecord(mnemonic, pass, rewrite = true) ?: return false
        namingAcrossReseal(bytesToHex(sealed.seed.ciphertext))
        return storeSeedRecord(sealed, mnemonic, pass, creation, origin, PropertiesWrite.Keep).also {
            runCatching { android.util.Log.i("WalletManager", "PIN-LAYER: wallet record rebuilt=$it") }
        }
    }

    /** The Keystore half of [loadSeed]: the mnemonic, or its inner envelope on a layered record. */
    private fun loadOuterSeed(): ByteArray? {
        val ctV2 = prefs.getString("encrypted_seed_v2", null)
        val ivV2 = prefs.getString("encrypted_seed_iv_v2", null)
        if (ctV2 != null && ivV2 != null) {
            return try {
                keyStoreManager.decryptAuthBound(EncryptedData(hexToBytes(ctV2), hexToBytes(ivV2)))
            } catch (e: KeystoreUserAuthRequiredException) {
                throw e
            } catch (e: KeystoreKeyInvalidatedException) {
                throw e
            } catch (e: Exception) {
                throwIfBoundKeyLost(e)
                null
            }
        }
        val ciphertextHex = prefs.getString("encrypted_seed", null) ?: return null
        val ivHex = prefs.getString("encrypted_seed_iv", null) ?: return null
        return try {
            val encrypted = EncryptedData(
                ciphertext = hexToBytes(ciphertextHex),
                iv = hexToBytes(ivHex)
            )
            keyStoreManager.decrypt(encrypted)?.also { migrateSeedKeyIfNeeded(it) }
        } catch (e: Exception) {
            null
        }
    }

    /** SeedViewScreen's decrypt path — v2-aware, replacing its raw prefs reads.
     *  Caller owns the bytes and must fill(0). Throws like [loadSeed]. */
    fun decryptStoredMnemonic(): ByteArray? = loadSeed()

    /**
     * The stored passphrase as NFKD UTF-8 bytes, or null when this wallet has none. **The caller owns
     * the result and must `fill(0)` it.** Throws like [loadSeed], and [IllegalStateException] when the
     * record cannot say whether the wallet has one — that is an error, never "none".
     */
    fun decryptStoredPassphrase(): ByteArray? = when (val stored = storedPassphrase()) {
        is StoredPassphrase.Present -> stored.bytes
        StoredPassphrase.None -> if (noPassphraseContradicted()) error("wallet record incomplete: its identity is another wallet's") else null
        is StoredPassphrase.Unknown -> error("wallet record incomplete: ${stored.why}")
    }

    /**
     * True when this wallet's record says it was made by a restore on this device. False for a
     * created wallet and for a record written before 4.1.2, which does not say. Reads the one
     * plain `wallet_origin` field: no key is asked and nothing is decrypted.
     */
    fun wasRestored(): Boolean = prefs.getString(KEY_ORIGIN, null) == ORIGIN_RESTORED

    /** The creation time this wallet's record holds (unix seconds), or null when it holds none. A plain field. */
    fun storedCreationTimeSecs(): Long? = prefs.getLong(KEY_CREATION_TIME, 0L).takeIf { it > 0L }

    /**
     * This network's height for [dateSecs], as the core picks a wallet's birth ([AccountScanPolicy.floorForDate]),
     * or the loaded wallet's own birth when that is lower; null when either cannot be asked.
     */
    fun accountScanHeight(dateSecs: Long): Long? = runCatching {
        AccountScanPolicy.floorForDate(dateSecs, checkpointTimeNative)?.let { minOf(it, birthHeightNative()) }
    }.getOrNull()

    /**
     * The account trees this wallet's record names (NATIVE-FOREIGN-FAMILIES): [WatchedAccounts.Read.Known],
     * empty for nearly every wallet, or [WatchedAccounts.Read.Unreadable] when the value is there and
     * cannot be read. The wallet is then open with its own three trees, and the caller says the setting
     * could not be read. A plain field: no key is asked and nothing is decrypted.
     */
    fun watchedAccounts(): WatchedAccounts.Read = WatchedAccounts.read(prefs)

    /**
     * This wallet's Digi-ID properties and account trees (COINOMI-DIGIID-APP A1): absent keys read as
     * [WalletIdentityProperties.UPGRADE_ROW]'s values; a value that is there and cannot be read
     * answers [WalletIdentityStore.Read.Unreadable], never a default. Reading writes nothing. A plain
     * field: no key is asked and nothing is decrypted.
     */
    fun identityProperties(): WalletIdentityStore.Read = WalletIdentityStore.read(prefs)

    /**
     * Turn Coinomi-compatible sign-in [on] or off for this wallet
     * ([WalletIdentityProperties.withCoinomiSignIn]): one checked commit of the Digi-ID keys, read
     * back, and put back when it did not land. `watched_accounts` and every other key of the record
     * stay as they are. False, with nothing written, when there is no record or any property cannot
     * be read. Ending sessions signed with the old identity is the caller's, before this.
     */
    fun setCoinomiSignIn(on: Boolean): Boolean = changeSignIn { it.withCoinomiSignIn(on) }

    /**
     * Set this wallet's site-key root alone ([WalletIdentityProperties.withSiteKeyRoot], the Settings
     * row "Site sign-in keys"): the same one checked commit as [setCoinomiSignIn], under the same
     * refusals, and refused as well while DigiScope is signed per-site (Coinomi-compatible sign-in
     * on). Ending sessions signed with the old keys is the caller's, before this.
     */
    fun setSiteKeyRoot(root: app.aroundtheblock.wallet.core.digiid.SiteKeyRoot): Boolean = changeSignIn { it.withSiteKeyRoot(root) }

    /** One checked commit of the Digi-ID keys to what [to] makes of the record's readable properties; null refuses. */
    private fun changeSignIn(to: (WalletIdentityProperties) -> WalletIdentityProperties?): Boolean = synchronized(WALLET_WRITE_LOCK) {
        val current = (WalletIdentityStore.read(prefs) as? WalletIdentityStore.Read.Known)?.properties
        if (current == null) {
            android.util.Log.w("WalletManager", "Digi-ID sign-in not changed: a stored property cannot be read")
            return false
        }
        val target = to(current)
        if (target == null) {
            android.util.Log.w("WalletManager", "Digi-ID sign-in not changed: not a change this wallet's setting allows")
            return false
        }
        val landed = WalletIdentityStore.write(prefs, target, holdsRecord = hasSavedWallet())
        if (!landed) android.util.Log.w("WalletManager", "Digi-ID sign-in not changed: the write did not land")
        landed
    }

    /**
     * Add account trees to this wallet's record: add-only, one checked commit ([WatchedAccounts.add]),
     * and only after [height], where the scan for them starts, is stored (0, "I don't remember", is
     * genesis). So a process that dies at any point finds the floor beside the setting and the next
     * start can run the scan. Refused, with the setting not written, when the floor does not land.
     *
     * Refused, with nothing written, unless the record says the wallet was made by a restore
     * ([wasRestored]): a created wallet can never have the setting. Also for a negative height and for a
     * setting that is there and cannot be read. It changes nothing in the loaded wallet; the caller
     * follows it with [rebuildForAccounts] and the restart. Until then no send starts.
     *
     * The legacy wallet's record serves both networks and [height] is a height on this one only, so the
     * other network gets [dateSecs], the date the user chose (unix seconds), which its next start turns
     * into its own height. Null is "I don't remember": the other network gets the genesis floor.
     */
    fun addWatchedAccounts(accounts: Set<WatchedAccount>, height: Long, dateSecs: Long?): Boolean {
        if (!wasRestored()) {
            android.util.Log.w("WalletManager", "account trees not added: the wallet was not made by a restore")
            return false
        }
        if (accounts.isEmpty()) return true
        if (dateSecs != null && dateSecs <= 0L) return false
        val floor = AccountScanPolicy.floorForHeight(height) ?: return false
        val current = (WatchedAccounts.read(prefs) as? WatchedAccounts.Read.Known)?.accounts ?: return false
        // A name not watched until now was never scanned: whatever the record says of it is stale. Nothing
        // else loses its coverage before the setting lands, so a write below that fails, or a process that
        // dies between two of them, leaves the wallet as it was. Once it has landed the scan is owed.
        val added = accounts - current
        val names = WatchedAccount.storedNames(added)
        val others = networksOfRecord() - scope
        // A repeat pick (nothing added) has no setting still to land: it takes coverage back on both
        // networks at once. When the second write fails the first is put back, so "not added" changed
        // nothing; if even that fails, the other network refuses sends until it has scanned again.
        val keep = added.isNotEmpty()
        val putBack = others.map { HistoryRebuildOnUpgrade.holdAccountsRecord(context, it) }
        val otherStored = others.all { other ->
            if (dateSecs != null) {
                HistoryRebuildOnUpgrade.setAccountsScanDate(context, dateSecs, other, names, keepOthers = keep)
            } else {
                HistoryRebuildOnUpgrade.setAccountsScanFloor(context, AccountScanPolicy.GENESIS_FLOOR, other, names, keepOthersWhenLowered = keep)
            }
        }
        val stored = otherStored &&
            HistoryRebuildOnUpgrade.setAccountsScanFloor(context, floor, scope, names, keepOthersWhenLowered = keep)
        if (!stored) {
            if (otherStored) putBack.forEach { it() }
            android.util.Log.w("WalletManager", "account trees not added: the scan floor could not be stored")
            return false
        }
        return WatchedAccounts.add(prefs, accounts)
    }

    /**
     * Rewrite a record whose stored passphrase holds a NUL (see [openEnvelope]) to hold the part before it, the
     * wallet it has always opened. One checked write ([writeSeedRecord]); true only when it landed. False, and
     * nothing written, for any other record. Called after an unlock opened the wallet (4.1.3, review R13).
     */
    fun migrateLegacyNulPassphrase(): Boolean {
        val stored = runCatching { storedPassphrase() }.getOrNull()
        if (stored !is StoredPassphrase.Present || !stored.legacyNul) {
            (stored as? StoredPassphrase.Present)?.bytes?.fill(0)
            return false
        }
        val mnemonic = runCatching { loadSeed() }.getOrNull()
        if (mnemonic == null) { stored.bytes.fill(0); return false }
        return try {
            val origin = prefs.getString(KEY_ORIGIN, null) ?: ORIGIN_RESTORED
            writeSeedRecord(mnemonic, stored.bytes, prefs.getLong(KEY_CREATION_TIME, 0L), origin).also {
                android.util.Log.i("WalletManager", "legacy wallet record rewritten to the wallet it opens (landed=$it)")
            }
        } finally {
            stored.bytes.fill(0)
            mnemonic.fill(0)
        }
    }

    /** The record's own identity (fingerprint v2) is not the wallet [identitySeed] opens. */
    private fun identityContradicts(identitySeed: ByteArray): Boolean =
        prefs.getString(KEY_FINGERPRINT_V2, null)?.let { it != SeedFingerprint.v2(identitySeed) } ?: false

    /** The record reads "no passphrase", and its own identity is not the wallet that opens with none. */
    private fun noPassphraseContradicted(): Boolean {
        if (!prefs.contains(KEY_FINGERPRINT_V2)) return false
        // No layering from here: the migration itself asks storedPassphrase, which asks this.
        val mnemonicBytes = loadSeed(layer = false) ?: return false
        return try {
            deriveSeedForIdentity(mnemonicBytes, null)?.let { derived ->
                try {
                    identityContradicts(derived)
                } finally {
                    derived.fill(0)
                }
            } ?: false
        } finally {
            mnemonicBytes.fill(0)
        }
    }

    /**
     * Load the wallet's **64-byte BIP39 seed** for re-runnable recovery flows
     * (classify / sweep). The on-disk secret is the BIP39 *mnemonic* (see
     * [writeSeedRecord]); this decrypts it via the existing [loadSeed] path and
     * converts it once via [NativeBridge.mnemonicToSeed], zeroing the decrypted
     * mnemonic bytes before returning.
     *
     * CRITICAL-3: the returned array is the caller's responsibility to
     * `fill(0)` when done.
     *
     * @return the 64-byte BIP39 seed, or null if no wallet exists, decrypt
     *   failed, the record cannot say whether it has a passphrase, or seed
     *   derivation failed.
     */
    fun loadBip39Seed(): ByteArray? = loadDerived(seedNative)

    /**
     * What Recover funds works with on this wallet's own phrase: [loadBip39Seed]'s 64 bytes and, when the wallet
     * has no passphrase, the 32-byte key Komodo Wallet makes from the same phrase (KOMODO-PHRASE). The same
     * refusals, the same exceptions, and the caller's to `fill(0)`.
     */
    fun loadRecoverySecret(): ByteArray? = loadDerived(recoverySecretNative)

    /** [derive] of the stored phrase and passphrase; its answer's first 64 bytes are the BIP39 seed. */
    private fun loadDerived(derive: (ByteArray, ByteArray?) -> ByteArray?): ByteArray? {
        val mnemonicBytes = loadSeed() ?: return null
        return try {
            // Carries the wallet's stored passphrase, if it has one — a passphrase wallet's
            // recovery/sweep seed must match the seed it actually derives from.
            val stored = storedPassphrase()
            val pass = when (stored) {
                is StoredPassphrase.Unknown -> {
                    android.util.Log.w("WalletManager", "wallet record incomplete (${stored.why}); recovery key not derived")
                    return null
                }
                is StoredPassphrase.Present -> stored.bytes
                StoredPassphrase.None -> null
            }
            val seed = try {
                derive(mnemonicBytes, pass)
            } finally {
                pass?.fill(0)
            }
            when {
                seed == null || seed.isEmpty() -> null
                // The record reads "no passphrase" but its own identity is another wallet's.
                stored === StoredPassphrase.None && seedPartContradicts(seed) -> {
                    seed.fill(0)
                    android.util.Log.w("WalletManager", "wallet record contradicts its own identity; recovery key not derived")
                    null
                }
                else -> seed
            }
        } catch (e: KeystoreUserAuthRequiredException) {
            throw e // the caller prompts for the device lock and retries (RecoverFunds)
        } catch (e: KeystoreKeyInvalidatedException) {
            throw e // the caller says the lock was removed: restore from the phrase
        } catch (e: Exception) {
            null
        } finally {
            mnemonicBytes.fill(0)
        }
    }

    /** [identityContradicts] of the BIP39 seed at the head of [secret]. */
    private fun seedPartContradicts(secret: ByteArray): Boolean {
        if (secret.size <= 64) return identityContradicts(secret)
        val seed = secret.copyOf(64)
        return try { identityContradicts(seed) } finally { seed.fill(0) }
    }

    // ── Sync data management ────────────────────────────────────

    /** `internal` (not `private`) so [WalletManagerClearSyncDataTest] can call it
     *  directly without instantiating createWallet/recoverWallet's native path. */
    internal fun clearSyncData(keepAccountsFloor: Boolean = false, keepSendEvidence: Boolean): Boolean {
        // TX-QUEUE PR 5 (design 7.2): another wallet's send marks and records name its payees, and a record the new
        // wallet does not hold would be shown to it as a missing send. Both networks: a record serves both.
        if (!keepSendEvidence) {
            val marksGone = networksOfRecord().map { app.aroundtheblock.wallet.core.send.SendMarks(context, it).clear() }.all { it }
            val recordsGone = runCatching { OutgoingTxStore(context, scope).clearEveryNetwork() }.getOrDefault(false)
            // PR 6 (design 7.2): another wallet's waiting send is its note of a payee: cleared by name, both networks.
            val waitingGone = networksOfRecord().map { app.aroundtheblock.wallet.core.send.WaitingSendStore(context, it).clear() }.all { it }
            if (!marksGone || !recordsGone || !waitingGone) android.util.Log.w("WalletManager", "an earlier wallet's send records were not fully cleared")
        } else {
            // PR 6 (design 7.2): the same wallet keeps its waiting send, which then opens with the "history was rebuilt"
            // notice: its history is about to be cleared. Before the clear, so a death between them still says it.
            if (!noteHistoryClearedForWaitingSend()) android.util.Log.w("WalletManager", "the waiting send was not told the history was cleared")
        }
        // NATIVE-FOREIGN-FAMILIES: another wallet's account scan record goes whatever else lands. In its
        // own commit, so it depends on none of the clears below. False when it could not be dropped: the
        // caller must not open a wallet over it.
        val uncovered = forgetAccountsCovered()
        // A new wallet (create, recover, seed change) has not reached Synced in this session.
        syncFrontierSession.reset()
        // commit(), not apply(): the one-time history rebuild is stamped not needed below, and
        // that stamp must not reach disk before the clear it relies on — nor at all if the
        // clear did not land.
        // The display currency used to live in this file and is a device setting: a create or a
        // restore keeps it (owner decision, 2026-11-12), so move it out before the clear.
        app.aroundtheblock.wallet.core.settings.DisplayCurrencyPrefs.moveFromLegacy(context, storageSuffix(scope, StoreScope.NETWORK))
        // TX-CKPT-CAP: the transaction checkpoint moved out of dgb_sync_data; a new wallet must not restore the
        // previous wallet's history from it. Deleted BEFORE the file is cleared: the "rolled back" marks in that
        // file go with the checkpoint that may hold a marked send (TX-QUEUE 5.6), so they are kept while it
        // survives, and a death between the two steps leaves both.
        val checkpointGone = runCatching { SavedTransactionsStore.delete(context, scope) }.getOrDefault(false)
        val cleared = RolledBackSends.clearSyncFile(
            context.getSharedPreferences(WalletStores.prefsName("dgb_sync_data", scope), Context.MODE_PRIVATE),
            checkpointGone,
        )
        // TX-QUEUE D5 (design 5.2): the saved "history complete" went with that file; off in memory too, so a
        // wallet object still loaded cannot start a send on a history this clear just declared gone.
        app.aroundtheblock.wallet.core.sync.SendHistory.clearInMemory()
        // Drop ChainTipStore's in-memory mirror too — see the note in
        // AndroidWalletDataEraser.eraseSyncData. This helper backs createWallet and recoverWallet,
        // so without it a restored seed would inherit the previous wallet's confirmation counts
        // until the process happened to restart.
        app.aroundtheblock.wallet.core.sync.ChainTipStore.invalidateCache()
        // I2 review (MINOR): the saved-blocks window moved out of dgb_sync_data
        // into a file (SavedBlockStore) — the .clear() above no longer reaches it.
        // Without this, a fresh wallet (createWallet/recoverWallet) or a
        // seed-fingerprint-mismatch restore (restoreFromDisk) would inherit the
        // PREVIOUS wallet's saved-blocks window from disk.
        SavedBlockStore.delete(context, scope)
        // STORE-DURABILITY review: the scan ledger records which heights were evaluated for ONE wallet,
        // so after a seed change it is the wrong wallet's record; the header chain goes with it. Deleted
        // here, through delete() (epoch bump, tmp first), rather than left to the next start's restore
        // preflight to find (HEADER_WINDOW_MISSING) once the block window above is gone.
        app.aroundtheblock.wallet.core.sync.FilterHeaderStore.delete(context, scope)
        app.aroundtheblock.wallet.core.sync.CfScanLedgerStore.delete(context, scope)
        // A new wallet (create, recover, seed change): every record cached from here on is
        // written by this build, so the one-time rebuild after an update has nothing to do. The
        // floor a previous wallet's rebuild recorded does not belong to this one.
        if (cleared) {
            if (!HistoryRebuildOnUpgrade.markNotNeeded(context, forgetFloor = true, scope = scope, keepAccountsFloor = keepAccountsFloor)) {
                // On disk the rebuild stays as it was and the old floors stay: both only cost a longer scan.
                runCatching { android.util.Log.w(HistoryRebuildOnUpgrade.TAG, "the rebuild state of the earlier wallet was not reset on disk") }
            }
        } else {
            runCatching { android.util.Log.w(HistoryRebuildOnUpgrade.TAG, "sync data clear did not land; the one-time rebuild stays armed") }
        }
        return uncovered
    }

    /** The identities this scope's stores carry now: the seed record's, and what the marks and records say. */
    private fun sendEvidenceOwners(): Set<String> = sendStoreOwners() + setOfNotNull(recordIdentity())

    /**
     * At an unlock, asked before this start writes its own fingerprint: are the records of sends the wallet's whose
     * identity is [derived] ([v1]: its mnemonic's fingerprint)?
     *
     *  - Named by a v2 fingerprint: when it is this one.
     *  - Named by a v1: the wallet had no passphrase then. The same mnemonic is the same wallet when no passphrase
     *    opens it now, and another one when one does.
     *  - Named by the seed record it had ([recordName]: the one here now): when that record is still the one. A
     *    restore that died after the naming replaced nothing. A record sealed anew is named by both ([namingAcrossReseal]).
     *  - Not named: from before PR 5. The marks' owner goes first, then the seed record's fingerprints. With
     *    neither, the seed record is still the one that was here when they were written, since a later one is never
     *    stored before they are named: they are.
     */
    private fun sendRecordsAre(derived: String, v1: String, hasPassphrase: Boolean, recordName: String): Boolean {
        val owner = OutgoingTxStore(context, scope).owner()
        val marks = marksOwners()
        val stored = storedFingerprints()
        return when {
            owner == derived -> true
            owner == OutgoingTxStore.OWNER_V1 + v1 -> !hasPassphrase
            owner != null -> recordName in owner
            derived in marks -> true
            marks.isNotEmpty() -> false
            stored.v2 != null -> stored.v2 == derived
            stored.v1 != null -> stored.v1 == v1
            else -> true
        }
    }

    /** Names the seed record here now by its sealed seed (the ciphertext, which no other record repeats). */
    private fun seedRecordName(): String =
        recordNameOf(prefs.getString("encrypted_seed_v2", null) ?: prefs.getString("encrypted_seed", null).orEmpty())

    private fun recordNameOf(sealedSeedHex: String): String = OutgoingTxStore.OWNER_RECORD + SeedFingerprint.v1(sealedSeedHex.toByteArray())

    /**
     * The same wallet's seed is about to be sealed anew as [sealedSeedHex], which changes its record's name. Records
     * of sends named by the record name both first, so they are this wallet's whichever of the two a death leaves.
     * One that does not land does not stop the sealing: an unlock reads the name before it seals ([restoreFromDisk]).
     */
    private fun namingAcrossReseal(sealedSeedHex: String) {
        runCatching {
            val records = OutgoingTxStore(context, scope)
            val now = seedRecordName()
            if (records.owner()?.let { it.startsWith(OutgoingTxStore.OWNER_RECORD) && now in it } == true) {
                records.nameOwner(now + recordNameOf(sealedSeedHex))
            }
        }
    }

    /**
     * At every unlock, before anything reads them: the send evidence on disk is the loaded wallet's, or goes. A
     * restore of another phrase may have died before its clear, or its clear may not have landed. Records that are
     * this wallet's ([recordsAreMine]) name it from now on, and stay even when that does not land. Erased: the user
     * is told, as after the restore. An erase that does not land leaves records no reader is given, and is tried at
     * the next unlock.
     */
    private fun settleSendEvidence(identity: String, recordsAreMine: Boolean) {
        runCatching {
            val records = OutgoingTxStore(context, scope)
            if (recordsAreMine) records.judgedMine(identity)
            val told = identity in marksOwners()
            val foreignLeft = { !recordsAreMine && !records.ownedBy(identity) }
            if (dropForeignSendEvidence(identity, keepRecords = recordsAreMine) || (foreignLeft() && !told)) markRestored()
        }.onFailure { android.util.Log.w("WalletManager", "send evidence not settled", it) }
    }

    /** Erases what is not [identity]'s: the records of sends (not with [keepRecords]), and each network's marks. True
     *  when some of it was and is gone. */
    private fun dropForeignSendEvidence(identity: String, keepRecords: Boolean): Boolean {
        val records = OutgoingTxStore(context, scope)
        var dropped = !keepRecords && !records.ownedBy(identity) && records.clearEveryNetwork()
        for (network in networksOfRecord()) {
            val marks = app.aroundtheblock.wallet.core.send.SendMarks(context, network)
            val owner = marks.ownerOnDisk()
            if (owner != null && owner != identity && marks.clear()) dropped = true
            // PR 6: another wallet's waiting send goes too (design 7.1: never shown, deleted).
            val waiting = app.aroundtheblock.wallet.core.send.WaitingSendStore(context, network)
            val waitingOwner = waiting.ownerOnDisk()
            if (waitingOwner != null && waitingOwner != identity && waiting.clear()) dropped = true
        }
        return dropped
    }

    /** A wallet was created here: no notes or contacts on this record's networks are its own. */
    private fun deleteUserRecords() = eachUserRecords { it.delete() }

    /**
     * The wallet here is [identity]: notes and contacts of another one go, unread, on each network. [replaced]: it took
     * another wallet's place, so a file that cannot say whose it is goes too. One that will not go is shown to nobody
     * (its owner is not this wallet) and is tried again at the next unlock.
     */
    private fun deleteForeignUserRecords(identity: String, replaced: Boolean) = eachUserRecords { it.deleteUnlessOf(identity, replaced) }

    private fun eachUserRecords(gone: (app.aroundtheblock.wallet.core.records.UserRecordsStore) -> Boolean) {
        for (network in networksOfRecord()) {
            val done = runCatching { gone(app.aroundtheblock.wallet.core.records.UserRecordsStore(context, network)) }.getOrDefault(false)
            if (!done) android.util.Log.w("WalletManager", "an earlier wallet's notes were not deleted; tried again at the next unlock")
        }
    }

    /** PR 6: a waiting send of this record's networks opens with the "history was rebuilt" notice. True when it was
     *  written, or none is waiting. */
    private fun noteHistoryClearedForWaitingSend(): Boolean =
        networksOfRecord().map { runCatching { app.aroundtheblock.wallet.core.send.WaitingSendStore(context, it).noteHistoryCleared() }.getOrDefault(false) }.all { it }

    /** Whose each network's waiting send says it is (PR 6). */
    private fun waitingOwners(): Set<String> =
        networksOfRecord().mapNotNullTo(HashSet()) { app.aroundtheblock.wallet.core.send.WaitingSendStore(context, it).ownerOnDisk() }

    private fun marksOwners(): Set<String> =
        networksOfRecord().mapNotNullTo(HashSet()) { app.aroundtheblock.wallet.core.send.SendMarks(context, it).ownerOnDisk() }

    /** Whose the send marks (on each network) and the records say they are. */
    private fun sendStoreOwners(): Set<String> = marksOwners() + waitingOwners() + setOfNotNull(OutgoingTxStore(context, scope).owner())

    /**
     * Before another seed record is stored here: the records of sends name the wallet they belong to. Answers what
     * takes that back when no record is stored after all, or null when it did not land: nothing may be stored then.
     */
    private fun nameSendRecordsOwner(): (() -> Unit)? {
        val records = OutgoingTxStore(context, scope)
        if (records.isEmpty() || records.owner() != null) return { }
        val owner = recordIdentity() ?: marksOwners().singleOrNull()
            ?: recordFingerprintV1()?.let { OutgoingTxStore.OWNER_V1 + it } ?: seedRecordName()
        if (!records.nameOwner(owner)) {
            android.util.Log.w("WalletManager", "the records of sends could not be named; no wallet was made")
            return null
        }
        return { runCatching { records.forgetOwner() } }
    }

    /** [app.aroundtheblock.wallet.core.send.SendRemoval.resolveAtLoad] for the wallet just loaded, before any peer. */
    private fun resolveUnfinishedRemovals() {
        runCatching {
            WalletTxPersister.withSaveLock(scope) {
                val overLimit = runCatching {
                    SavedTransactionsCheckpoint.isRefused(
                        context.getSharedPreferences(WalletStores.prefsName("dgb_diag", scope), Context.MODE_PRIVATE), scope.testnet,
                    )
                }.getOrDefault(false)
                app.aroundtheblock.wallet.core.send.SendRemoval.resolveAtLoad(
                    walletSends, app.aroundtheblock.wallet.core.send.SendMarks(context, scope), overLimit,
                )
                // TX-QUEUE PR 8 (design 6.4, the start table): each "cancel requested" mark against the wallet just loaded.
                // Nothing is saved or published here; the sync loop rolls a cancel forward.
                app.aroundtheblock.wallet.core.send.CancelSend.tend(context, scope, atLoad = true, wallet = walletSends, saver = sendSaver())
            }
        }.onFailure { android.util.Log.w("WalletManager", "unfinished removals not resolved", it) }
    }

    /** The "restored" mark (design 7.2), on every network this record serves: the phrase was restored for both.
     *  Tried twice; the restore screen has said the same already. */
    private fun markRestored() {
        for (network in networksOfRecord()) {
            val marks = app.aroundtheblock.wallet.core.send.SendMarks(context, network)
            if (!marks.markRestored(nowMs()) && !marks.markRestored(nowMs())) {
                android.util.Log.w("WalletManager", "the restored mark was not written")
            }
        }
    }

    /** The networks this wallet's record serves: both for the legacy wallet, its own for any other. */
    private fun networksOfRecord(): Set<WalletScope> =
        if (scope.isLegacy) setOf(WalletScope.legacy(false), WalletScope.legacy(true)) else setOf(scope)

    /** Drop `accounts_covered` on every network this record serves: true when none is then on disk. */
    private fun forgetAccountsCovered(): Boolean {
        val gone = networksOfRecord().map { runCatching { HistoryRebuildOnUpgrade.dropAccountsCovered(context, it) }.getOrDefault(false) }.all { it }
        if (!gone) runCatching { android.util.Log.w("WalletManager", "an earlier wallet's account scan record could not be dropped") }
        return gone
    }

    /**
     * The wallet's identity, so restarts can tell whether the seed changed: [SeedFingerprint.v2] of the
     * DERIVED seed, not the mnemonic — a BIP39 passphrase lets one mnemonic open many wallets, which
     * would all share a mnemonic-based fingerprint and silently inherit each other's sync data. See
     * [SeedFingerprint] for why it is versioned rather than replaced. Part of the record
     * ([writeSeedRecord]); null when the seed cannot be derived.
     */
    private fun identityOf(mnemonicBytes: ByteArray, passphrase: ByteArray?): String? {
        val derived = deriveSeedForIdentity(mnemonicBytes, passphrase) ?: return null
        return try {
            SeedFingerprint.v2(derived)
        } finally {
            derived.fill(0)
        }
    }

    private fun storedFingerprints() = SeedFingerprint.Stored(
        v1 = prefs.getString(KEY_FINGERPRINT_V1, null),
        v2 = prefs.getString(KEY_FINGERPRINT_V2, null),
    )

    /**
     * The 64-byte seed for a mnemonic under [passphrase] (usually none). Caller must zero the result.
     */
    private fun deriveSeedForIdentity(mnemonicBytes: ByteArray, passphrase: ByteArray?): ByteArray? = try {
        seedNative(mnemonicBytes, passphrase)?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        null
    }

    // ── Hex utilities ────────────────────────────────────────────

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/** How long a wipe waits for a write of the saved transactions that is under way. */
private const val WIPE_DRAIN_MS = 3_000L
