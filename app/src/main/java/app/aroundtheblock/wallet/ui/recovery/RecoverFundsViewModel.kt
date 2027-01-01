package app.aroundtheblock.wallet.ui.recovery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.recovery.DestResolution
import app.aroundtheblock.wallet.core.recovery.LegacySweepService
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.core.recovery.SeedProvider
import app.aroundtheblock.wallet.core.recovery.SweepDestination
import app.aroundtheblock.wallet.core.recovery.resolve
import app.aroundtheblock.wallet.core.recovery.sweepSet
import app.aroundtheblock.wallet.core.security.KeystoreKeyInvalidatedException
import app.aroundtheblock.wallet.core.security.KeystoreUserAuthRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Drives the shared Recover-Funds UI (the Compose screen is Task 6). Owns the
 * seed lifecycle and orchestrates classify -> sweep.
 *
 * CRITICAL-3 seed handling:
 *  - The seed is loaded fresh for each operation (classify and sweep) and
 *    `fill(0)`-zeroed in a `finally` on BOTH paths.
 *  - [SeedProvider.loadSeed] returns the recovery secret: the 64-byte BIP39 seed and, without a
 *    passphrase, the phrase key Komodo Wallet uses (the conversion happens once inside the
 *    provider; see `WalletManager.loadRecoverySecret`). One array, zeroed in one place.
 *  - [RecoveryScanService.scanFromSeed] / [LegacySweepService.sweepFromSeed] do
 *    NOT zero the seed and are NOT internally guaranteed to be on an IO
 *    dispatcher by contract, so each invocation is wrapped in
 *    `withContext(Dispatchers.IO)` (they do blocking JNI + network work).
 *
 * Depends on the concrete [RecoveryScanService] (Hilt-injected) and constructs
 * a stateless [LegacySweepService] per sweep.
 */
@HiltViewModel
class RecoverFundsViewModel @Inject constructor(
    private val scanService: RecoveryScanService,
    private val seedProvider: SeedProvider,
    private val outgoingTxStore: app.aroundtheblock.wallet.core.OutgoingTxStore,
    private val walletTxPersister: app.aroundtheblock.wallet.core.WalletTxPersister,
    private val assetNetworkClient: app.aroundtheblock.wallet.core.asset.network.AssetNetworkClient,
    private val assetManager: app.aroundtheblock.wallet.core.asset.AssetManager,
    /** The client the scan's lookups go through; read here only for the server it will ask. */
    private val nodeClient: app.aroundtheblock.wallet.core.reconcile.DgbNodeClient,
    /** Read for whether this wallet was restored and counts account trees; never written here. */
    private val walletManager: app.aroundtheblock.wallet.core.WalletManager,
) : ViewModel() {

    sealed class UiState {
        data object Idle : UiState()
        data object Classifying : UiState()
        data class Findings(
            val findings: List<RecoveryScanService.ProfileResult>,
            val totalSat: Long,
            val backendUnreachable: Boolean,
            /** Some derivation paths could not be checked. The findings below are therefore
             *  incomplete, and "no funds" must not be presented as a settled answer. */
            val partialFailurePaths: List<String> = emptyList(),
            /** Paths whose scan window hit its cap with the far end still in use (4.1.3 G1): there
             *  may be more on them than shown. */
            val cappedPaths: List<String> = emptyList(),
            val isForeign: Boolean = false,
            /**
             * How many outpoints look asset-bearing, counted from the raw parent transactions the
             * scan ALREADY fetched — no extra network. Used to warn before the recovery runs,
             * because moving an asset is irreversible and the user should be told first.
             *
             * Coarse in the same direction as ForeignUtxoAssetClassifier: it counts outpoints
             * whose parent transaction carries a DigiAsset marker. Over-counting warns about an
             * asset that turns out to be plain change; under-counting would fail to warn at all.
             */
            val assetOutpointCount: Int = 0,
            /**
             * What the scan found in DigiDollar, BEFORE any move is attempted.
             *
             * Carried here because a DigiDollar token output holds ZERO satoshis: it never lands
             * in [findings], so a wallet whose only value is dollars produced an empty findings
             * list and the screen answered "no funds found" over real money — with no button to
             * move it. Measured on mainnet against a wallet holding $1.00 and no DGB.
             */
            val digiDollar: app.aroundtheblock.wallet.core.recovery.DigiDollarScan.Result? = null,
            /**
             * Own phrase, account trees on: the paths the wallet counts on which the scan found
             * something the wallet does not hold, further out than it looks (design 9.3). What the
             * wallet holds there is not in [findings].
             */
            val beyondWindowPaths: List<String> = emptyList(),
            /**
             * Own phrase of a restored wallet with the account trees off, and a find on BIP44 DGB or
             * BIP49 DGB: the screen offers to count them in this wallet (design 9.3), above Sweep.
             */
            val offerCountHere: Boolean = false,
            /** Paths the lookup server refused for their size: not checked, and not by trying again. */
            val tooLargePaths: List<String> = emptyList(),
            /** The Komodo Wallet format was not looked at, because the phrase has a passphrase. */
            val phraseKeySkipped: Boolean = false,
            /** Coins not shown, because a transaction of this session may be spending them ([UnsureSends]). */
            val leftAlone: Int = 0,
            /** What the sweep would do: transactions, fee, what arrives, what stays. Null when it cannot be told. */
            val preview: app.aroundtheblock.wallet.core.recovery.SweepPreview? = null,
        ) : UiState()
        data object Sweeping : UiState()

        /** Splitting the wallet's DGB so every asset has an output to pay its own transfer with.
         *  Its own state because it is the one step that waits on a confirmation. */
        data class SplittingForAssets(val feeOutputCount: Int) : UiState()
        data class Done(
            val outcomes: List<LegacySweepService.SweepOutcome>,
            /** What happened to each DigiAsset, in the phase that ran BEFORE the sweep. */
            val assetMoves: List<app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.Move> = emptyList(),
            /** What happened to the wallet's DigiDollar, or null when it holds none. */
            val digiDollar: app.aroundtheblock.wallet.core.recovery.DigiDollarTransferService.Result? = null,
            /**
             * K1-RECOVERY: the DGB split that gives each asset its own fee was refused or failed, so
             * no asset moved. Null when no split was needed or it went out. Carried to the screen
             * because the reason used to be dropped here and the user was never told why.
             */
            val assetFanOut: app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.FanOut? = null,
            /** The coins went to an address outside this wallet: what the sweep spent is not in its history, so a scan
             *  run before the lookup server has seen it can list those coins again. */
            val toOutside: Boolean = false,
        ) : UiState()
        data class Error(val reason: String) : UiState()

        /**
         * This wallet's seed key is bound to device authentication and needs a fresh one before
         * the seed can be read. The screen answers with the device-credential prompt and reports
         * the outcome through [onDeviceCredentialResult]; the step that asked then runs once more.
         *
         * [request] counts the times the prompt was asked for while this step waits
         * ([askDeviceCredentialAgain]); each is a new state, so the screen shows the prompt anew.
         */
        data class NeedsDeviceCredential(val request: Int = 0) : UiState()
    }

    /** [UiState.Error] reasons for an own-wallet seed that could not be read. The screen maps
     *  each to its message. */
    object SeedReason {
        /** The provider returned no seed, or failed in any way other than the two below. */
        const val UNAVAILABLE = "Wallet seed unavailable"

        /** The device credential was declined, could not be shown, or did not open the key. */
        const val CREDENTIAL_NOT_CONFIRMED = "Wallet seed unavailable: device credential not confirmed"

        /** The device lock was removed, so the key is gone for good; only the phrase restores. */
        const val KEY_INVALIDATED = "Wallet key invalidated: device lock removed"

        /** Whether trying again can succeed after [reason]: not once the key is gone for good. */
        fun offersRetry(reason: String): Boolean = reason != KEY_INVALIDATED
    }



    /**
     * Decides which of the foreign seed's UTXOs may be spent as plain DGB.
     *
     * A DigiAsset lives on a specific UTXO; sweeping it as ordinary DGB destroys it. The raw
     * transaction comes from the asset provider and the marker check from the native parser —
     * the same one the wallet's own asset detection uses.
     */
    private fun assetClassifier() = app.aroundtheblock.wallet.core.recovery.ForeignUtxoAssetClassifier(
        fetchRawTx = { txid -> assetNetworkClient.getRawTransaction(txid) },
        isAssetTx = { raw -> app.aroundtheblock.wallet.core.bridge.NativeBridge.isAssetTransaction(raw) },
        // Walks the foreign transaction to its issuance and asks the proxy. Anything that does
        // not come back NONE stays on the old seed (see ForeignAssetTransferService.moveAssets).
        resolveRuleState = { txid -> assetManager.verifyTransferRulesForTx(txid) },
        // ONE-FAMILY: a "DD" / OP_DIGIDOLLAR OP_RETURN marks a DigiDollar transaction as well as nVersion.
        rawOutputScripts = { raw ->
            val lines = app.aroundtheblock.wallet.core.bridge.NativeBridge.getRawTransactionOutputs(raw)
            val scripts = lines?.map { line ->
                line.split("|", limit = 3).getOrNull(2)?.let(app.aroundtheblock.wallet.core.recovery.DigiDollarHolding::hexBytes)
            }
            if (scripts == null || scripts.any { it == null }) null else scripts.filterNotNull()
        },
        // The scan's own answer carried the parents; bytes bound to their txid need no second request.
        txidOf = app.aroundtheblock.wallet.core.recovery.RawTxBinding.transactionId,
    )

    /** Everything one recovery pass did: assets moved, DGB swept, dollars moved. */
    data class RecoveryOutcome(
        val assetMoves: List<app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.Move>,
        val swept: LegacySweepService.Result,
        val digiDollar: app.aroundtheblock.wallet.core.recovery.DigiDollarTransferService.Result?,
        /** A split that was refused or failed ([UiState.Done.assetFanOut]); null otherwise. */
        val assetFanOut: app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.FanOut? = null,
    )

    private val _state = MutableStateFlow<UiState>(UiState.Idle)
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * Classification result from the most recent [classify], used by [sweep].
     * This is the source of truth for "funds found" — never infer that from a
     * sweep outcome's `inputCount`.
     */
    private var lastFindings: List<RecoveryScanService.ProfileResult> = emptyList()

    /**
     * The phrase entered for a wallet that is not this one, and the NFKD UTF-8 bytes of its
     * passphrase (null when none was given). The sweep derives the scanned seed again, so they are
     * held from a scan whose findings offer a sweep until [sweepForeign] takes them — and for
     * nothing else. A scan that ends any other way lets them go, as do a mode switch ([reset]) and
     * the screen going away ([onCleared]); the passphrase bytes are zeroed whenever they are let
     * go. Never persisted, so process death leaves nothing. A JVM String cannot be zeroed — the
     * limit restore accepts too.
     */
    private var pendingForeignMnemonic: String? = null
    private var pendingForeignPassphrase: ByteArray? = null

    /**
     * Why a passphrase restore came back empty. Null when no passphrase was supplied.
     *
     * Wired here rather than only in OnboardingViewModel because THIS is the flow a user
     * actually reaches — the onboarding copy was unreachable in production.
     */
    private val _passphraseVerdict =
        MutableStateFlow<app.aroundtheblock.wallet.core.recovery.PassphraseScanVerdict.Outcome?>(null)
    val passphraseVerdict: StateFlow<app.aroundtheblock.wallet.core.recovery.PassphraseScanVerdict.Outcome?> =
        _passphraseVerdict

    // The coroutine launched by whichever of classify/sweep/classifyForeign/
    // sweepForeign is currently in flight. reset() cancels it so a stale scan
    // or sweep can't complete afterwards and overwrite the Idle state it just
    // set. Cancellation still runs each method's `finally` block, so the seed
    // is zeroed either way.
    private var activeJob: kotlinx.coroutines.Job? = null

    /** The own-wallet step waiting on [UiState.NeedsDeviceCredential], run once when the
     *  credential is confirmed. Cleared by the answer and by [reset]. */
    private var credentialRetry: (() -> Unit)? = null

    /**
     * RF-SCAN-NOTICE: the server the notice on screen names. A lookup starts only from a tap that
     * hands back the server that was shown, and only while it is still the one requests go to.
     */
    private val _lookupServer = MutableStateFlow(currentServer())
    val lookupServer: StateFlow<LookupServer> = _lookupServer.asStateFlow()

    /** The server the user was shown when they started the own-wallet scan, for its retries. */
    private var toldServer: LookupServer? = null

    private fun currentServer() = LookupServer.of(nodeClient.endpoint())

    /** The screen is being shown: name the server as it is configured now. Sends nothing. */
    fun refreshLookupServer() {
        _lookupServer.value = currentServer()
    }

    /** Whether [shown] is still the server asked. If not, the notice comes back with the new one. */
    private fun mayAsk(shown: LookupServer?): Boolean {
        val now = currentServer()
        if (shown == now) return true
        _lookupServer.value = now
        _state.value = UiState.Idle
        return false
    }

    /** Return to Idle, cancel any in-flight scan/sweep, and drop any held foreign phrase (mode switch). */
    fun reset() {
        activeJob?.cancel()
        credentialRetry = null
        toldServer = null
        dropForeignPhrase()
        _passphraseVerdict.value = null
        _state.value = UiState.Idle
    }

    /**
     * The screen is gone — Back, leaving, or the lock clearing the back stack — and with it every
     * step that could use a held phrase. The scope's work is already cancelled by now; a step that
     * was running lets go of its own copy as it stops.
     */
    override fun onCleared() {
        dropForeignPhrase()
        super.onCleared()
    }

    /** Lets go of a held foreign phrase: the reference dropped, the passphrase bytes zeroed. */
    private fun dropForeignPhrase() {
        pendingForeignMnemonic = null
        pendingForeignPassphrase?.fill(0)
        pendingForeignPassphrase = null
    }

    /**
     * The screen's answer to [UiState.NeedsDeviceCredential]. Confirmed: the step that asked runs
     * once more. Declined, or no prompt could be shown: a message the user can retry from, and
     * nothing else runs. An answer that arrives when nothing is waiting is ignored.
     */
    fun onDeviceCredentialResult(confirmed: Boolean) {
        if (_state.value !is UiState.NeedsDeviceCredential) return
        val retry = credentialRetry
        credentialRetry = null
        if (confirmed && retry != null) retry()
        else _state.value = UiState.Error(SeedReason.CREDENTIAL_NOT_CONFIRMED)
    }

    /**
     * The screen's way to show the device-credential prompt again for the step that is waiting,
     * for when no answer is on its way (the system may decline to show a prompt at all, and then
     * never answers). The waiting step is kept, and still runs at most once. Ignored when nothing
     * is waiting.
     */
    fun askDeviceCredentialAgain() {
        val waiting = _state.value as? UiState.NeedsDeviceCredential ?: return
        _state.value = UiState.NeedsDeviceCredential(waiting.request + 1)
    }

    /**
     * Reads THIS wallet's seed for one own-wallet step, or settles the screen and returns null.
     *
     * Outside the key's device-authentication window the provider throws by design. The first
     * time, the screen is asked for the device credential and [retry] runs the same step once
     * more after it is confirmed ([afterCredential] true). A key still refused after that prompt,
     * or one the device invalidated for good, ends in a message; every outcome leaves the screen
     * in a state it can render. No seed exists on those paths; a returned seed is the caller's
     * to zero.
     */
    private fun loadOwnSeed(afterCredential: Boolean, retry: () -> Unit): ByteArray? {
        val seed = try {
            seedProvider.loadSeed()
        } catch (e: KeystoreUserAuthRequiredException) {
            if (afterCredential) {
                _state.value = UiState.Error(SeedReason.CREDENTIAL_NOT_CONFIRMED)
            } else {
                credentialRetry = retry
                _state.value = UiState.NeedsDeviceCredential()
            }
            return null
        } catch (e: KeystoreKeyInvalidatedException) {
            _state.value = UiState.Error(SeedReason.KEY_INVALIDATED)
            return null
        } catch (e: Exception) {
            null
        }
        if (seed == null) _state.value = UiState.Error(SeedReason.UNAVAILABLE)
        return seed
    }

    /** The tap on the own-wallet notice: [shown] is the server it named. */
    fun classify(shown: LookupServer) {
        toldServer = shown
        classifyOwn(afterCredential = false)
    }

    /** Retry after an error: the server the user was told of before, or the notice again. */
    fun retryClassify() = classifyOwn(afterCredential = false)

    private fun classifyOwn(afterCredential: Boolean) {
        if (!mayAsk(toldServer)) return
        // The user asked for a scan: what the last one found is not the answer, coins may have arrived since. Once,
        // here, and not inside the scan, whose own rounds may still share an answer.
        scanService.forgetAnswers()
        _state.value = UiState.Classifying
        activeJob = viewModelScope.launch {
            val seed = loadOwnSeed(afterCredential) { classifyOwn(afterCredential = true) }
                ?: return@launch
            try {
                // seed = 64-byte BIP39 seed (scanFromSeed takes ONLY the seed —
                // no passphrase argument).
                when (val s = withContext(Dispatchers.IO) { scanService.scanFromSeed(seed) }) {
                    is RecoveryScanService.State.Done -> {
                        val offer = withContext(Dispatchers.IO) { ownOffer(s) }
                        val o = offer.done
                        lastFindings = o.nonNativeWithFunds
                        _state.value = if (o.allBackendUnreachable) {
                            UiState.Error("Couldn't reach the lookup service — try again")
                        } else {
                            val work = withContext(Dispatchers.IO) { review(o.nonNativeWithFunds) }
                            UiState.Findings(
                                findings = o.nonNativeWithFunds,
                                totalSat = o.totalBalanceSat,
                                backendUnreachable = false,
                                partialFailurePaths = o.unreachableProfileLabels,
                                cappedPaths = o.cappedProfileLabels,
                                assetOutpointCount = work.assetOutpoints,
                                tooLargePaths = o.tooLargeProfileLabels,
                                phraseKeySkipped = o.phraseKeySkipped,
                                leftAlone = o.leftAlone,
                                preview = work.preview,
                                beyondWindowPaths = offer.beyondWindow,
                                offerCountHere = o.nonNativeWithFunds.any {
                                    app.aroundtheblock.wallet.core.recovery.OwnAccountsOverlay.accountOf(it.profile) != null
                                } && withContext(Dispatchers.IO) { accountTreesOffered() },
                                // Deliberately NOT carried on the own-wallet tab. DigiDollar
                                // lives at m/86' of THIS seed, which this wallet already watches
                                // — reporting it as a recovery finding claims money is missing
                                // when it is in hand, and offers to move it to itself.
                            )
                        }
                    }
                    is RecoveryScanService.State.Failed -> _state.value = UiState.Error(s.reason)
                    else -> _state.value = UiState.Error("Scan did not complete")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.value = UiState.Error(t.message ?: "Scan failed")
            } finally {
                seed.fill(0)
            }
        }
    }

    /**
     * Turns the chosen sweep destination into an address: this wallet's own receive address, or
     * a validated external one. Held in one place so unit tests, which run without the native
     * library, can stand in for the two native calls and exercise everything after them.
     */
    internal var destinationResolver: (SweepDestination) -> DestResolution = { d ->
        d.resolve(
            nativeSupplier = { NativeBridge.getReceiveAddress(0, format = 2) },
            validator = { NativeBridge.isValidAddress(it) },
        )
    }

    /**
     * The two native calls an entered phrase goes through: whether it is a valid phrase, and the
     * secret it gives with its passphrase ([NativeBridge.recoverySecretFromPhrase]). Held here for the reason [destinationResolver] is: unit
     * tests run without the native library and stand in for them.
     */
    internal var phraseIsValid: (String) -> Boolean = { NativeBridge.isValidMnemonic(it) }
    internal var seedFromPhrase: (ByteArray, ByteArray?) -> ByteArray? =
        { phrase, passphrase -> NativeBridge.recoverySecretFromPhrase(phrase, passphrase) }

    /**
     * The account trees the loaded wallet counts (`BR_WALLET_ACCOUNT_*` bits). When it cannot be
     * asked, every tree is assumed: the overlay then withholds what it cannot clear rather than
     * offer to sweep what the wallet may hold. Replaced in unit tests, as the two above.
     */
    internal var walletAccountBits: () -> Int = {
        runCatching { NativeBridge.walletAccounts() }.getOrElse {
            app.aroundtheblock.wallet.core.wallets.WatchedAccount.bits(
                app.aroundtheblock.wallet.core.wallets.WatchedAccount.entries.toSet(),
            )
        }
    }

    /** Where the wallet's balance rule puts each "txid|vout" ([NativeBridge.classifyOutpoints]). */
    internal var walletOutpointCodes: (Array<String>) -> IntArray? = { NativeBridge.classifyOutpoints(it) }

    /** What the sweep of these findings would do ([SweepPreview]); null when it cannot be told. Replaced in unit
     *  tests, as the natives above. */
    internal var sweepPreviewOf: (List<RecoveryScanService.ProfileResult>) -> app.aroundtheblock.wallet.core.recovery.SweepPreview? =
        { found -> runCatching { app.aroundtheblock.wallet.core.recovery.SweepPreview.of(found) }.getOrNull() }

    private class Review(val assetOutpoints: Int, val preview: app.aroundtheblock.wallet.core.recovery.SweepPreview?)

    /** Reads every parent transaction of [found]: thousands of them on a busy address, so never on the main thread. */
    private fun review(found: List<RecoveryScanService.ProfileResult>) =
        Review(countAssetOutpoints(found), found.takeIf { it.isNotEmpty() }?.let(sweepPreviewOf))

    /** A scan's answer without the coins this wallet's own transactions already spend, and without those a
     *  transaction of this session may be spending. */
    private fun unspentHere(s: RecoveryScanService.State.Done) =
        unsure.dropFrom(app.aroundtheblock.wallet.core.recovery.SpentByThisWallet.dropFrom(s, spentOutpoints))

    private val unsure = app.aroundtheblock.wallet.core.recovery.UnsureSends.session

    /** Per "txid|vout", whether one of this wallet's transactions spends it ([NativeBridge.spentOutpoints]). Replaced in
     *  unit tests, as the natives above. */
    internal var spentOutpoints: (Array<String>) -> IntArray? = { NativeBridge.spentOutpoints(it) }

    /** This wallet's DigiDollar key and its receive address, where a DigiDollar move pays to. Replaced in unit tests, as
     *  the natives above. */
    internal var digiDollarKey: () -> String? = { NativeBridge.getDigiDollarTaprootKeyHex() }
    internal var ownReceiveAddress: () -> String? = { NativeBridge.getReceiveAddress(0, format = 2) }

    /** The two services that move coins, made for each round of a run. Replaced in unit tests, which read what the
     *  recovery hands them. */
    internal var assetMoverOf: (
        app.aroundtheblock.wallet.core.recovery.ForeignUtxoAssetClassifier,
    ) -> app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService = { classifier ->
        app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService(
            assetClassifier = classifier,
            outgoingTxStore = outgoingTxStore,
            walletTxPersister = walletTxPersister,
            // Every input of a move is checked against the indexer, and the rule gate runs on
            // the asset actually there (see ForeignAssetTransferService.stackOf).
            stackOf = { txid, vout -> assetManager.assetStackOf(txid, vout) },
            ruleStateOf = { assetId -> assetManager.transferRuleState(assetId) },
        )
    }
    internal var sweeperOf: (app.aroundtheblock.wallet.core.recovery.ForeignUtxoAssetClassifier) -> LegacySweepService = {
        LegacySweepService(outgoingTxStore, walletTxPersister, it, failBroadcast = SweepTrial.failBroadcast())
    }

    /** The wait between two looks for a fee split. Shortened in unit tests. */
    internal var fanOutPollMs: Long = FANOUT_POLL_INTERVAL_MS

    /** Restored, and the account trees are off (the setting reads, and holds none). */
    private fun accountTreesOffered(): Boolean = runCatching {
        walletManager.wasRestored() &&
            (walletManager.watchedAccounts() as? app.aroundtheblock.wallet.core.wallets.WatchedAccounts.Read.Known)
                ?.accounts?.isEmpty() == true
    }.getOrDefault(false)

    /**
     * What Recover funds offers from this wallet's own phrase: the paths other than this wallet's
     * own, without anything the wallet already holds on the account trees it counts
     * ([app.aroundtheblock.wallet.core.recovery.OwnAccountsOverlay]). Every own-phrase answer goes
     * through here, the re-scan after an asset split as well.
     */
    private fun ownOffer(s: RecoveryScanService.State.Done) =
        app.aroundtheblock.wallet.core.recovery.OwnAccountsOverlay.apply(unspentHere(s), walletAccountBits(), walletOutpointCodes)

    fun sweep(destination: SweepDestination) = sweepOwn(destination, afterCredential = false)

    private fun sweepOwn(destination: SweepDestination, afterCredential: Boolean) {
        val findings = lastFindings
        if (findings.isEmpty()) {
            _state.value = UiState.Error("Nothing to recover")
            return
        }
        when (val res = destinationResolver(destination)) {
            is DestResolution.Invalid -> _state.value = UiState.Error(res.reason)
            is DestResolution.Ok -> {
                _state.value = UiState.Sweeping
                // A Native destination is this wallet's own fresh receive address,
                // so the sweep is a self-transfer that increases the balance — tag
                // its record as one (OutgoingTxStore.Record.isSelfTransfer). External
                // destinations are real sends.
                val destIsSelf = destination is SweepDestination.Native
                activeJob = viewModelScope.launch {
                    val seed = loadOwnSeed(afterCredential) {
                        sweepOwn(destination, afterCredential = true)
                    } ?: return@launch
                    try {
                        val outcome = withContext(Dispatchers.IO) {
                            runRecovery(seed, findings, res.address, destIsSelf, isForeign = false)
                        }
                        _state.value = UiState.Done(
                            outcome.swept.outcomes, outcome.assetMoves, outcome.digiDollar, outcome.assetFanOut,
                            toOutside = !destIsSelf,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        _state.value = UiState.Error(t.message ?: "Sweep failed")
                    } finally {
                        seed.fill(0)
                    }
                }
            }
        }
    }

    /**
     * Count outpoints whose parent transaction carries a DigiAsset marker.
     *
     * Reads the raw transactions the scan already fetched, so this costs no network — the marker
     * check is a native call over bytes we hold. That is what makes it usable on the findings
     * screen, before the user commits to anything.
     */
    private fun countAssetOutpoints(results: List<RecoveryScanService.ProfileResult>): Int =
        results.sumOf { r ->
            r.utxos.count { u ->
                val raw = r.rawTxs[u.txid]?.hex?.let { app.aroundtheblock.wallet.core.recovery.hexBytesOrNull(it) } ?: return@count false
                runCatching { NativeBridge.isAssetTransaction(raw) }.getOrDefault(false)
            }
        }

    /**
     * The recovery itself: move the DigiAssets, then sweep what they did not spend.
     *
     * Order matters and is the whole point. Sweeping first forced something to hold DGB back so
     * the assets could pay their own transfer fee, and that hold-back had to guess the fee before
     * the transfer existed. Moving first means the plans are built while every coin is still
     * there, so the sweep's input set is the exact complement of what they claimed — nothing is
     * estimated. See RecoverySequence.
     */
    private suspend fun runRecovery(
        seed: ByteArray,
        findings: List<RecoveryScanService.ProfileResult>,
        destAddress: String,
        destIsSelf: Boolean,
        isForeign: Boolean,
    ): RecoveryOutcome {
        // From here the scan's answer is about coins that are being moved. Dropped now, so nothing reads it while
        // they move, and again at the end, however it ends: the next scan asks the server.
        scanService.forgetAnswers()
        try {
            return moveAndSweep(seed, findings, destAddress, destIsSelf, isForeign)
        } finally {
            scanService.forgetAnswers()
        }
    }

    private suspend fun moveAndSweep(
        seed: ByteArray,
        findings: List<RecoveryScanService.ProfileResult>,
        destAddress: String,
        destIsSelf: Boolean,
        isForeign: Boolean,
    ): RecoveryOutcome {
        val classifier = assetClassifier()
        var current = findings

        // At most one split. A wallet with more assets than spendable outputs needs its DGB
        // divided before anything can move; after that round there is an output per asset, so a
        // second split can never be required. Bounding it means a bug cannot loop on the user's
        // money.
        var fanOutTxid: String? = null
        // What a round before the split already did: said at the end, whatever the next round does.
        val before = mutableListOf<app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.Move>()
        repeat(2) {
            // Classified ONCE per round for both phases. Each pass fetches every parent
            // transaction, so classifying twice for one round doubles the work for one answer.
            val verdicts = classifier.classify(
                current.flatMap { it.utxos }, app.aroundtheblock.wallet.core.recovery.suppliedParents(current),
            )

            val moveResult = assetMoverOf(classifier).moveAssets(
                seedBytes = seed,
                results = current,
                destAddress = destAddress,
                destIsSelf = destIsSelf,
                precomputedVerdicts = verdicts,
            )

            val fan = moveResult.fanOut
            if (fan is app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.FanOut.Broadcast) {
                // Its outputs are unconfirmed, and DigiByte inherits Bitcoin's
                // limitdescendantcount — dozens of unconfirmed children of one parent would be
                // rejected outright. So wait for it, then re-scan rather than trying to predict
                // the new UTXO set: the chain is the authority on what the split produced.
                fanOutTxid = fan.txid
                before += moveResult.moves.filter { it.moved || it.spentInputs.isNotEmpty() }
                _state.value = UiState.SplittingForAssets(fan.feeOutputCount)
                val rescanned = awaitFanOutThenRescan(seed, fan.txid)
                if (rescanned == null) {
                    // The split is on the wire and will confirm; we simply could not see it in
                    // time. Nothing is lost — re-running recovery finds the new outputs, because
                    // the split paid the source wallet's own addresses.
                    return RecoveryOutcome(before, LegacySweepService.Result(emptyList()), null)
                }
                current = if (isForeign) unspentHere(rescanned).allWithFunds else ownOffer(rescanned).done.nonNativeWithFunds
                _state.value = UiState.Sweeping
                return@repeat
            }
            // Refused (not enough proven plain DGB to split) or Failed: no asset moved this round.
            // The sweep below still runs on the plain DGB, unless the split could not even be made (below); the
            // reason goes to the screen.
            val fanStopped = fan.takeIf {
                it is app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.FanOut.Refused ||
                    it is app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.FanOut.Failed
            }

            val exclusions = app.aroundtheblock.wallet.core.recovery.RecoverySequence.sweepExclusions(
                (before + moveResult.moves).map {
                    app.aroundtheblock.wallet.core.recovery.RecoverySequence.MoveRecord(
                        outpoint = it.outpoint,
                        spentInputs = it.spentInputs,
                        broadcast = it.moved,
                    )
                }
            )

            // DigiDollar moves alongside the assets and BEFORE the sweep, for the same reason:
            // the DGB paying its consensus fee is exactly what the sweep would otherwise take.
            // Its inputs join the same exclusion set.
            // Foreign only. On the own-wallet path the source and destination m/86' keys are the
            // same key, so a "move" would spend the 0.1 DGB consensus fee to send the dollars to
            // where they already are.
            // Once it has chosen its coins, an error is its own outcome and names them. One before that leaves the
            // sweep out: the dollars are still there, and the sweep could take the DGB their fee needs.
            var dollarsNotSettled = false
            val dd = if (isForeign) {
                try {
                    moveDigiDollar(seed, current, destIsSelf, verdicts, exclusions)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    dollarsNotSettled = true
                    val found = (scanService.state.value as? RecoveryScanService.State.Done)?.digiDollar
                    app.aroundtheblock.wallet.core.recovery.DigiDollarTransferService.Result(
                        cents = found?.cents ?: 0L, txid = null,
                        failureReason = LegacySweepService.NOT_BUILT_REASON,
                        unlocatableCents = found?.unlocatableCents ?: 0L, reachable = found?.reachable ?: false,
                    )
                }
            } else null

            // The same for a split that could not be made: nothing was sent, the assets are still there, and the
            // sweep would take the DGB their fees need.
            val splitNotMade =
                (fan as? app.aroundtheblock.wallet.core.recovery.ForeignAssetTransferService.FanOut.Failed)?.notMade == true
            val heldFor = when {
                dollarsNotSettled -> LegacySweepService.HELD_FOR_DIGIDOLLAR_REASON
                splitNotMade -> LegacySweepService.HELD_FOR_ASSETS_REASON
                else -> null
            }
            val swept = if (heldFor != null) LegacySweepService.held(current, heldFor) else sweeperOf(classifier).sweepFromSeed(
                seedBytes = seed,
                nonNativeResults = current,
                destAddress = destAddress,
                excludeOutpoints = exclusions + dd?.spentInputs.orEmpty().toSet(),
                precomputedVerdicts = verdicts,
                destIsSelf = destIsSelf,
            )
            return RecoveryOutcome(before + moveResult.moves, swept, dd, fanStopped)
        }

        // Both rounds asked to split, which should be impossible: after one split there is an
        // output per asset. Reported rather than looped on.
        return RecoveryOutcome(before, LegacySweepService.Result(emptyList()), null)
    }

    /**
     * Move whatever DigiDollar this seed holds.
     *
     * Null when there is nothing to say — no dollars and a reachable lookup. Anything else is
     * reported, including dollars we found and could not move: a recovery that empties a wallet
     * of DGB while staying silent about its dollars is the failure this whole path exists to fix.
     *
     * @param verdicts         this round's classification — the same map the sweep is handed.
     * @param claimedOutpoints what the DigiAsset moves of this round claimed — the same set the
     *                         sweep excludes.
     */
    private suspend fun moveDigiDollar(
        seed: ByteArray,
        findings: List<RecoveryScanService.ProfileResult>,
        destIsSelf: Boolean,
        verdicts: Map<app.aroundtheblock.wallet.core.reconcile.UtxoEntry,
            app.aroundtheblock.wallet.core.recovery.ForeignUtxoAssetClassifier.Verdict>,
        claimedOutpoints: Set<String>,
    ): app.aroundtheblock.wallet.core.recovery.DigiDollarTransferService.Result? {
        if (!destIsSelf) return null   // DigiDollar always comes home; there is no external form
        val scan = unsure.dollars((scanService.state.value as? RecoveryScanService.State.Done)?.digiDollar)
            ?: return null
        if (!scan.hasDollars && scan.reachable) return null
        // No dollars known and a lookup that failed: there is nothing to move, so nothing below can fail to move it.
        // The screen says that DigiDollar could not be checked.
        if (!scan.hasDollars) {
            return app.aroundtheblock.wallet.core.recovery.DigiDollarTransferService.Result(0L, null, null, reachable = false)
        }

        // The destination is THIS wallet's DigiDollar address — the BIP86 taproot key it already
        // watches — so the dollars land somewhere the wallet can see and spend.
        // Without either the dollars cannot be moved now. That is not "no dollars": thrown, it is the caller's
        // "not settled", which reports them and holds the sweep.
        val recipient = checkNotNull(digiDollarKey()) { "no DigiDollar key for this wallet" }
        val change = checkNotNull(ownReceiveAddress()) { "no receive address for this wallet" }

        // The fee comes from the plain DGB the scan found, wherever it lives. The selection is
        // handed the verdicts and the claimed outpoints, so it applies the partition and the
        // exclusions the sweep applies: only classified, plain, unclaimed outputs pay the fee.
        //
        // An EMPTY selection is passed through rather than returned on: a wallet with dollars and
        // no DGB used to bail out here, so its dollars went unmentioned — the silence this path
        // exists to end. The transfer service refuses it honestly and reports the balance.
        val fee = app.aroundtheblock.wallet.core.recovery.DigiDollarFeeSelection.from(
            findings = findings,
            verdicts = verdicts,
            excludeOutpoints = claimedOutpoints + unsure.outpoints(),
            // Enough is decided by DigiDollarTransferPlan for THIS transfer — asked with the scan
            // and the addresses the move below is given — so selection stops where the fee is
            // covered at the transfer's real size.
            covers = { picked ->
                app.aroundtheblock.wallet.core.recovery.DigiDollarTransferService.feeInputsSuffice(
                    scan = scan,
                    feeInputs = picked,
                    recipientKeyHex = recipient,
                    changeAddress = change,
                )
            },
            // Each fee coin signed at the amount its parent transaction states (4.1.2 row 17).
            parents = app.aroundtheblock.wallet.core.recovery.RawTxBinding.native(),
        )

        return app.aroundtheblock.wallet.core.recovery.DigiDollarTransferService(
            outgoingTxStore = outgoingTxStore,
            walletTxPersister = walletTxPersister,
        ).move(
            seedBytes = seed,
            scan = scan,
            feeInputs = fee.inputs,
            // Each fee coin's own derivation: coins found under two profiles may pay one fee.
            feeProfiles = fee.profiles,
            recipientKeyHex = recipient,
            changeAddress = change,
        )
    }

    /**
     * Wait for the fee-output split to confirm, then re-scan.
     *
     * Re-scanning rather than predicting: the split spent inputs and created outputs, so the UTXO
     * list held in memory is stale the moment it broadcasts. The chain is the authority on what it
     * produced, and a re-scan is self-correcting if anything about the split differed from plan.
     *
     * Returns null on timeout — not a failure. The split is signed and on the wire; it pays the
     * SOURCE wallet's own addresses, so re-running recovery later simply finds the new outputs.
     * Nothing is stranded and nothing double-spends.
     */
    private suspend fun awaitFanOutThenRescan(
        seed: ByteArray,
        fanOutTxid: String,
    ): RecoveryScanService.State.Done? {
        repeat(FANOUT_CONFIRM_POLLS) {
            delay(fanOutPollMs)
            // Each poll asks the server: a remembered answer would be the one from before the split.
            scanService.forgetAnswers()
            val scanned = withContext(Dispatchers.IO) { scanService.scanFromSeed(seed) }
            if (scanned is RecoveryScanService.State.Done) {
                // The split has landed once its outputs are visible as spendable UTXOs.
                val seen = scanned.results.any { r -> r.utxos.any { it.txid == fanOutTxid } }
                if (seen) return scanned
            }
        }
        return null
    }


    /**
     * Scan a DIFFERENT wallet's phrase (not this wallet's stored seed).
     *
     * The phrase and its passphrase are held afterwards only when the findings offer a sweep, the
     * one step that uses them again; any other outcome lets them go here.
     *
     * [shown] is the server the notice above the Scan button named.
     */
    fun classifyForeign(mnemonic: String, passphrase: String?, shown: LookupServer) {
        // Whatever an earlier scan held is not this scan's.
        dropForeignPhrase()
        if (!mayAsk(shown)) return
        val phrase = app.aroundtheblock.wallet.core.recovery.normalizedPhrase(mnemonic)
        if (!phraseIsValid(phrase)) {
            _state.value = UiState.Error("That doesn't look like a valid recovery phrase.")
            return
        }
        val preparedPassphrase = app.aroundtheblock.wallet.core.Bip39Passphrase.prepare(passphrase)
        scanService.forgetAnswers()   // as classifyOwn: a tap on Scan asks the server
        _state.value = UiState.Classifying
        activeJob = viewModelScope.launch {
            var seed: ByteArray? = null
            var heldForSweep = false
            try {
                val derived = deriveForeignSeed(phrase, preparedPassphrase) ?: run {
                    _state.value = UiState.Error("Could not derive keys from that phrase."); return@launch
                }
                seed = derived
                when (val scanned = withContext(Dispatchers.IO) { scanService.scanFromSeed(derived) }) {
                    is RecoveryScanService.State.Done -> {
                        val s = withContext(Dispatchers.IO) { unspentHere(scanned) }
                        val set = sweepSet(s, isForeign = true)      // includes native
                        val total = set.sumOf { it.totalSat }

                        // NO second scan of the same phrase WITHOUT the passphrase. It would tell a typo
                        // from an empty wallet, but it sends a second wallet's addresses to the backend
                        // from the same IP — and people who use a passphrase include those who keep a
                        // decoy on the bare phrase, which that would link to the hidden one. The user
                        // agreed to scan this phrase, once. The screen says what an empty passphrase
                        // result can mean instead.
                        _passphraseVerdict.value =
                            if (preparedPassphrase == null) null
                            else app.aroundtheblock.wallet.core.recovery.PassphraseScanVerdict.of(
                                withPassphraseSat = total,
                                withoutPassphraseSat = null,
                                // DigiDollar counts (DS-FAIL-NOT-EMPTY): a lookup not made is not "nothing".
                                incomplete = scanIncomplete(s.unreachableProfileLabels + s.tooLargeProfileLabels, s.cappedProfileLabels, s.digiDollar),
                            )

                        if (s.allBackendUnreachable) {
                            _state.value = UiState.Error("Couldn't reach the lookup service — try again")
                        } else {
                            // The sweep derives this seed again, so the phrase is held for it — and
                            // only when these findings offer one. A scan that finished before this
                            // one (a second press of Scan) gives up what it held.
                            if (app.aroundtheblock.wallet.core.recovery.RecoverableValue.exists(set.size, s.digiDollar)) {
                                dropForeignPhrase()
                                pendingForeignMnemonic = phrase
                                pendingForeignPassphrase = preparedPassphrase
                                heldForSweep = true
                            }
                            val work = withContext(Dispatchers.IO) { review(set) }
                            _state.value = UiState.Findings(
                                findings = set, totalSat = total,
                                backendUnreachable = false, isForeign = true,
                                partialFailurePaths = s.unreachableProfileLabels,
                                cappedPaths = s.cappedProfileLabels,
                                assetOutpointCount = work.assetOutpoints,
                                tooLargePaths = s.tooLargeProfileLabels,
                                phraseKeySkipped = s.phraseKeySkipped,
                                leftAlone = s.leftAlone,
                                preview = work.preview,
                                // Null is a lookup that was not made: shown as "could not be checked".
                                digiDollar = foreignDigiDollarShown(s.digiDollar),
                            )
                        }
                    }
                    is RecoveryScanService.State.Failed -> _state.value = UiState.Error(scanned.reason)
                    else -> _state.value = UiState.Error("Scan did not complete")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.value = UiState.Error(t.message ?: "Scan failed")
            } finally {
                seed?.fill(0)
                if (!heldForSweep) preparedPassphrase?.fill(0)
            }
        }
    }

    /** The seed of an entered phrase. The phrase's bytes exist only for this call. */
    private fun deriveForeignSeed(phrase: String, passphrase: ByteArray?): ByteArray? {
        val bytes = phrase.toByteArray()
        return try {
            seedFromPhrase(bytes, passphrase)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Sweep the previously-scanned foreign phrase into THIS wallet (native).
     *
     * This is the step the phrase was held for, and it takes it: from the moment the sweep starts
     * nothing else holds it, the passphrase bytes are zeroed once the seed is derived, and the seed
     * when the sweep ends, however it ends. A sweep that cannot start lets the phrase go too — a
     * new attempt starts from a new scan.
     */
    fun sweepForeign() {
        if (pendingForeignMnemonic == null) {
            dropForeignPhrase()
            _state.value = UiState.Error("Enter a recovery phrase and scan first."); return
        }
        val shown = _state.value as? UiState.Findings
        val findings = shown?.findings ?: emptyList()
        // Dollars alone are enough to run. A DigiDollar token output carries zero satoshis and so
        // never lands in [findings]; gating on findings alone meant a wallet holding only dollars
        // could not be recovered at all — there was nothing to press.
        if (!app.aroundtheblock.wallet.core.recovery.RecoverableValue.exists(findings.size, shown?.digiDollar)) {
            dropForeignPhrase()
            _state.value = UiState.Error("Nothing to recover"); return
        }
        val dest = destinationResolver(SweepDestination.Native)
        if (dest !is DestResolution.Ok) {
            dropForeignPhrase()
            _state.value = UiState.Error("Could not get a destination address"); return
        }
        _state.value = UiState.Sweeping
        activeJob = viewModelScope.launch {
            // Taken here rather than before the launch: a sweep cancelled before it starts leaves
            // the phrase where reset() and onCleared() let it go.
            val phrase = pendingForeignMnemonic ?: run {
                _state.value = UiState.Error("Enter a recovery phrase and scan first."); return@launch
            }
            val passphrase = pendingForeignPassphrase
            pendingForeignMnemonic = null
            pendingForeignPassphrase = null
            var seed: ByteArray? = null
            try {
                val derived = try {
                    deriveForeignSeed(phrase, passphrase)
                } finally {
                    passphrase?.fill(0)
                }
                if (derived == null) {
                    _state.value = UiState.Error("Could not derive keys from that phrase."); return@launch
                }
                seed = derived
                val outcome = withContext(Dispatchers.IO) {
                    // foreign: all-funded incl. native; lands in THIS wallet -> receive
                    runRecovery(derived, findings, dest.address, destIsSelf = true, isForeign = true)
                }
                _state.value = UiState.Done(
                    outcome.swept.outcomes, outcome.assetMoves, outcome.digiDollar, outcome.assetFanOut,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.value = UiState.Error(t.message ?: "Sweep failed")
            } finally {
                seed?.fill(0)
                _passphraseVerdict.value = null
            }
        }
    }


    private companion object {
        /** ~15s blocks on DigiByte, so this allows roughly three minutes for the split to land.
         *  Timing out is not a failure — the split is signed, broadcast, and pays the source
         *  wallet's own addresses, so a later run finds its outputs. */
        const val FANOUT_CONFIRM_POLLS = 18
        const val FANOUT_POLL_INTERVAL_MS = 10_000L
    }
}
