package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.reconcile.NodeAnswer
import app.aroundtheblock.wallet.core.reconcile.UtxoEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs a multi-profile derivation scan during seed restore.
 *
 * Flow:
 *   1. Convert mnemonic + passphrase to 64-byte BIP39 seed (once, locally).
 *   2. For each [DerivationProfile] in [profiles], derive external + internal
 *      addresses under the profile's prefix + HMAC key.
 *   3. Query the [UtxoSource] for UTXOs on each profile's address set.
 *   4. Aggregate results per profile and surface totals + per-UTXO detail
 *      for the UI.
 *
 * The seed is zeroed in Kotlin heap memory when scanning finishes or fails.
 * (The native side already zeros the copy it used.)
 */
class RecoveryScanService(
    private val utxoSource: UtxoSource,
    private val profiles: List<DerivationProfile> = DerivationProfile.RECOVERY,
    /** How far each path's window widens and when its answer is finished: the core's rule. */
    private val gapRule: RecoveryGapRule = RecoveryGapRule.Core,
) {
    sealed class State {
        object Idle : State()
        data class Scanning(val stage: String, val progress: Float = 0f) : State()
        data class Done(
            val results: List<ProfileResult>,
            /**
             * What the wallet holds in DigiDollar, or null when the lookup could not be made (never
             * a zero). Carried at wallet level rather than per profile: DigiDollar always lives at
             * m/86'/20'/0' regardless of which derivation the plain DGB sits on.
             */
            val digiDollar: DigiDollarScan.Result? = null,
            /** Coins not in [results] because a transaction of this session may be spending them ([UnsureSends]). */
            val leftAlone: Int = 0,
        ) : State() {
            val totalBalanceSat: Long = results.sumOf { it.totalSat }
            val nonNativeWithFunds: List<ProfileResult> =
                results.filter { !it.profile.isNative && it.totalSat > 0 }
            val nativeResult: ProfileResult? = results.firstOrNull { it.profile.isNative }

            /** Every funded profile (native included) — the set to sweep when
             *  recovering a DIFFERENT wallet's phrase, where the native BIP84
             *  funds are foreign to this wallet and must be swept too. (The
             *  own-seed path uses [nonNativeWithFunds] instead, since native
             *  funds are already in this wallet.) BIP49 funded profiles are
             *  included here but are deferred inside the sweeper. */
            val allWithFunds: List<ProfileResult> =
                results.filter { it.totalSat > 0 }

            /** True iff every profile that we tried to reach the backend for
             *  came back as `reachableBackend=false`. UI uses this to show
             *  "Couldn't reach reconcile endpoint" rather than misleading
             *  "No funds detected". */
            val allBackendUnreachable: Boolean =
                results.isNotEmpty() &&
                results.filter { it.addresses.isNotEmpty() }
                    .all { !it.reachableBackend }

            /**
             * ANY profile we asked about and could not reach.
             *
             * [allBackendUnreachable] only fires on a total outage, so a scan where one path
             * failed and the rest came back empty reported a confident "No recoverable funds
             * found" — a definite answer to a question it had not finished asking. That is how a
             * real bug stayed hidden: one profile's request was rejected, five others legitimately
             * found nothing, and the wallet said no funds while half a billion sats sat on the
             * path that failed.
             *
             * Finding funds does not clear this either: a balance from two paths with a third
             * silently unchecked reads as "that's everything".
             */
            val anyBackendUnreachable: Boolean =
                results.any { it.addresses.isNotEmpty() && !it.reachableBackend }

            /** Names of the paths that could not be checked and may answer another time, so the user is
             *  told WHICH. One refused for its size is in [tooLargeProfileLabels] instead. */
            val unreachableProfileLabels: List<String> =
                results.filter { it.addresses.isNotEmpty() && !it.reachableBackend && !it.tooLarge }
                    .map { it.profile.label }

            /** Paths holding more than the server will list: not checked, and not by trying again either. */
            val tooLargeProfileLabels: List<String> =
                results.filter { it.tooLarge }.map { it.profile.label }

            /**
             * KOMODO-PHRASE: the phrase key was not looked at, because the phrase was given with a
             * passphrase (`NativeBridge.recoverySecretFromPhrase`). Said on screen: not looked at is not empty.
             */
            val phraseKeySkipped: Boolean =
                results.any { it.profile.isPhraseKey && it.addresses.isEmpty() }

            /** Paths whose window the scan's cap stopped while the far end was still in use
             *  ([RecoveryGapRule]): there may be more on them than this answer shows. */
            val cappedProfileLabels: List<String> =
                results.filter { it.capped }.map { it.profile.label }
        }
        data class Failed(val reason: String) : State()
    }

    data class ProfileResult(
        val profile: DerivationProfile,
        val addresses: List<String>,
        /** Same addresses as [addresses] but each tagged with its true
         *  (chain,index) from derivation. The sweeper reads THIS — never the
         *  positional index of [addresses] — so dropped empty slots can't
         *  mis-map an input to the wrong child key (bug #3). */
        val derivedAddresses: List<DerivedAddress>,
        val utxos: List<UtxoEntry>,
        val rawTxs: Map<String, app.aroundtheblock.wallet.core.reconcile.RawTxEntry>,
        /** False when the reconcile call returned null (network/timeout/etc.).
         *  Distinguishes "we asked and got nothing" from "we never got an
         *  answer" — critical for honest UX during backend outages. */
        val reachableBackend: Boolean = true,
        /** The window reached its cap with the far end still in use ([RecoveryGapRule]): not a
         *  finished answer for this path. */
        val capped: Boolean = false,
        /** The server refused this path for its size ([NodeAnswer.TooLarge]); [reachableBackend] is then false. */
        val tooLarge: Boolean = false,
    ) {
        val totalSat: Long = utxos.sumOf { it.amountSatoshi }
    }

    /**
     * What a wallet holds in DigiDollar, at m/86'/20'/0'.
     *
     * A shorter gap than the DGB profiles use (the core's, through [DigiDollarGapRule]): DigiDollar
     * receive addresses are handed out one at a time by a wallet that has only ever had one DD
     * address per index, so the long tail the plain-DGB scan needs is wasted round-trips here:
     * each address is its own request rather than part of a batch.
     *
     * [addressesFor] gives a round's addresses: the first `external` of chain 0, then the first
     * `internal` of chain 1. It is a parameter because the two callers hold different things:
     * Recover funds holds its caller's seed and derives each round ([digiDollarOfSeed]); the phrase
     * scan derived every address the rule can ask for and zeroed its seed before the first request
     * ([digiDollarOfAddresses]).
     *
     * With [stopAtFirstUnanswered] the scan ends at the first address the endpoint did not answer
     * for, with `reachable = false`: for a caller that shows a figure only when every address
     * answered, nothing asked after that can change what it shows, and each further request can
     * take the client's whole timeout.
     */
    private suspend fun scanDigiDollar(
        stopAtFirstUnanswered: Boolean,
        addressesFor: (external: Int, internal: Int) -> List<DigiDollarAddress>?,
    ): DigiDollarScan.Result? {
        // Each chain's window widens while its far end is in use ([DigiDollarGapRule], the core's
        // rule): DigiDollar change walks the internal chain one index per send, past any fixed
        // window (4.1.2 row 19). Lookups are asked once per address, however many times the window
        // grows; the round bound stops a lookup that keeps the far end in use.
        val lookup = DigiDollarHoldingLookup(stopAtFirstUnanswered) { utxoSource.fetchDigiDollar(it) }
        var external = DigiDollarGapRule.start(0)
        var internal = DigiDollarGapRule.start(1)
        val bound = DigiDollarGapRule.roundBound()
        var round = 0
        while (true) {
            round++
            val addresses = addressesFor(external, internal)
            if (addresses.isNullOrEmpty()) return null

            val used = HashSet<DigiDollarAddress>()
            val result = DigiDollarScan.assemble(
                addresses = addresses,
                holdingFor = { a ->
                    val h = lookup.holdingFor(a.ddAddress)
                    if (h != null && h.txids.isNotEmpty()) used += a
                    h
                },
                outputsFor = { utxoSource.fetchOutputs(it) },
                inputsFor = { utxoSource.fetchInputs(it) },
                versionFor = { utxoSource.fetchVersion(it) },
            )
            // An address went unanswered and the caller asked to stop there: `result.reachable` is
            // already false, and no wider window is asked for.
            if (lookup.stopped) return result
            val usedExternal = used.filter { it.chain == 0 }.maxOfOrNull { it.index }
            val usedInternal = used.filter { it.chain == 1 }.maxOfOrNull { it.index }
            val nextExternal = DigiDollarGapRule.next(0, external, usedExternal)
            val nextInternal = DigiDollarGapRule.next(1, internal, usedInternal)
            when (DigiDollarGapRule.outcome(external, internal, nextExternal, nextInternal, usedExternal, usedInternal, round, bound)) {
                RecoveryGapRule.ASK_AGAIN -> {
                    external = nextExternal
                    internal = nextInternal
                }
                RecoveryGapRule.FINISHED -> return result
                // Stopped by the cap or the round bound rather than by a gap past the last use (or an
                // outcome this build does not know): not a finished answer.
                else -> return result.copy(reachable = false)
            }
        }
    }

    /** Recover funds: the caller's seed, each round's window derived from it, every address asked
     *  (a partial answer still tells the user what was found). */
    private suspend fun digiDollarOfSeed(seedBytes: ByteArray): DigiDollarScan.Result? =
        scanDigiDollar(stopAtFirstUnanswered = false) { external, internal ->
            DigiDollarAddress.parseAll(NativeBridge.deriveDigiDollarAddresses(seedBytes, external, internal))
        }

    /**
     * Every DigiDollar address the rule can ever ask for ([DigiDollarGapRule.cap] per chain), derived
     * in one local step so the phrase scan can zero its seed before the first DigiDollar request.
     * Only the addresses a round's window covers are sent anywhere. Null when none could be derived.
     */
    private fun digiDollarAddressesToCap(seedBytes: ByteArray): List<DigiDollarAddress>? =
        DigiDollarAddress.parseAll(
            NativeBridge.deriveDigiDollarAddresses(seedBytes, DigiDollarGapRule.cap(0), DigiDollarGapRule.cap(1)),
        ).takeIf { it.isNotEmpty() }

    /** The phrase scan: no seed, the windows taken from [all] ([digiDollarAddressesToCap]), ended at
     *  the first unanswered address. */
    private suspend fun digiDollarOfAddresses(all: List<DigiDollarAddress>): DigiDollarScan.Result? =
        scanDigiDollar(stopAtFirstUnanswered = true) { external, internal -> digiDollarWindow(all, external, internal) }

    /**
     * [classifyDerived] with each path's window widened while its far end is in use (4.1.3 G1). A
     * fixed window lost every coin past it and the scan still said it was done. [derive] derives the
     * given profiles at their own gaps; [outputScripts] lists the output scripts (hex) of the
     * transactions a lookup returned, which is how an address paid but since emptied counts as used.
     * Each round asks again only for the paths [gapRule] says to (the core's BRRecoveryGapOutcome);
     * a path it calls capped is marked capped.
     */
    internal suspend fun classifyWidening(
        derive: (List<DerivationProfile>) -> Map<DerivationProfile, List<DerivedAddress>>,
        outputScripts: (ProfileResult) -> Set<String>,
        scriptOf: (String) -> String? = ::scriptHexOf,
    ): State.Done {
        // Each round asks again only for the paths whose window grew; the others keep their answer.
        val answer = arrayOfNulls<ProfileResult>(profiles.size)
        var pending = profiles.indices.associateWith { profiles[it] }
        // The phrase key's single address is no window: it is neither widened nor counted in the bound.
        val windowed = profiles.filterNot { it.isPhraseKey }
        val bound = gapRule.roundBound(windowed.minOfOrNull { it.gapExternal } ?: 0, windowed.minOfOrNull { it.gapInternal } ?: 0)
        var round = 0
        var last: State.Done? = null
        while (pending.isNotEmpty()) {
            val order = pending.keys.toList()
            val done = classifyDerived(derive(order.map { pending.getValue(it) }))
            last = done
            val next = LinkedHashMap<Int, DerivationProfile>()
            round++
            for ((k, r) in done.results.withIndex()) {
                val idx = order[k]
                val p = pending.getValue(idx)
                if (!r.reachableBackend || r.derivedAddresses.isEmpty() || p.isPhraseKey) { answer[idx] = r; continue }
                val scripts = outputScripts(r)
                val used = r.utxos.mapTo(HashSet()) { it.address }
                if (scripts.isNotEmpty()) {
                    for (d in r.derivedAddresses) if (d.address !in used && scriptOf(d.address) in scripts) used += d.address
                }
                val usedExt = highestUsed(r.derivedAddresses, used, 0)
                val usedInt = highestUsed(r.derivedAddresses, used, 1)
                val ext = gapRule.next(0, p.gapExternal, usedExt)
                val int = gapRule.next(1, p.gapInternal, usedInt)
                when (gapRule.outcome(p.gapExternal, p.gapInternal, ext, int, usedExt, usedInt, round, bound)) {
                    RecoveryGapRule.ASK_AGAIN -> next[idx] = p.copy(gapExternal = ext, gapInternal = int)
                    RecoveryGapRule.FINISHED -> answer[idx] = r
                    else -> answer[idx] = r.copy(capped = true)
                }
            }
            pending = next
        }
        val results = answer.filterNotNull()
        val merged = (last ?: State.Done(emptyList())).copy(results = results)
        _state.value = merged
        return merged
    }

    /** The highest index on [chain] (0 external, 1 internal) among [derived] whose address is in
     *  [used], or null when none is: the "used" input the core's gap rule is asked with. */
    internal fun highestUsed(derived: List<DerivedAddress>, used: Set<String>, chain: Int): Int? =
        derived.filter { it.chain == chain && it.address in used }.maxOfOrNull { it.index }

    /** Output scripts (hex, lowercase) of every transaction a lookup returned for [r]. Parsed natively. */
    private fun outputScriptsOf(r: ProfileResult): Set<String> {
        val out = HashSet<String>()
        for (raw in r.rawTxs.values) {
            val bytes = runCatching { hexToBytes(raw.hex) }.getOrNull() ?: continue
            val lines = runCatching { NativeBridge.getRawTransactionOutputs(bytes) }.getOrNull() ?: continue
            for (l in lines) l.split('|').getOrNull(2)?.lowercase()?.let { out += it }
        }
        return out
    }

    private fun scriptHexOf(address: String): String? =
        runCatching { NativeBridge.addressToScriptPubKey(address) }.getOrNull()
            ?.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray = requireNotNull(hexBytesOrNull(hex))

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** #8: RecoveryScanService is a @Singleton, so the onboarding path's
     *  informational scan and RecoverFundsViewModel.classify share this
     *  instance. Cache the last usable Done keyed by the derived-address set AND
     *  by who answered ([UtxoSource.answerSource]: one server's answer is never
     *  shown as another's) so
     *  the second, structurally-identical classify is served without a second
     *  round of reconcile-backend calls (the endpoint is 429-prone). A
     *  different seed/profile produces a different key → cache miss → re-scan. */
    private data class ClassifyCache(
        val key: Map<DerivationProfile, List<DerivedAddress>>,
        val source: String,
        val done: State.Done,
    )
    private val cacheLock = Any()
    private var lastClassify: ClassifyCache? = null
    /** How often [forgetAnswers] ran: an answer asked for before it must not be kept after it. */
    private var forgotten = 0L

    /**
     * Drops the remembered answer, and any a scan now running would leave. To be called when coins are about to be
     * moved and again when that has ended, however it ended: what was found before is then no longer what is there.
     * This instance lives as long as the process, so without it every later scan of the same phrase showed the first
     * answer again: coins already sent, which the signer refuses, with the rest out of reach behind them.
     */
    fun forgetAnswers() = synchronized(cacheLock) {
        forgotten++
        lastClassify = null
    }

    /**
     * Post-derivation classification: for each profile's already-derived
     * address list, query [utxoSource] and assemble [ProfileResult]s.
     * Callable from a unit test with a [FakeUtxoSource] — no JNI needed.
     *
     * Emits per-profile [State.Scanning] progress and returns [State.Done].
     */
    suspend fun classifyDerived(
        derivedByProfile: Map<DerivationProfile, List<DerivedAddress>>,
    ): State.Done {
        val source = utxoSource.answerSource()
        val (remembered, askedAfter) = synchronized(cacheLock) { lastClassify to forgotten }
        remembered?.let { cached ->
            if (cached.key == derivedByProfile && cached.source == source) {
                _state.value = cached.done
                return cached.done
            }
        }
        val profileAddrs = derivedByProfile.entries.toList()
        val results = mutableListOf<ProfileResult>()

        // Serialize per-profile reconciles. Backend dev's note 2026-04-25:
        // the digiscope reconcile endpoint serializes requests internally
        // and rejects concurrent ones with HTTP 429. Firing 6 profiles in
        // parallel from one wallet was both slower (queue + retries) and
        // poisoned the backend's circuit breaker. One at a time is faster
        // in practice and friendlier to the shared infra.
        for ((i, entry) in profileAddrs.withIndex()) {
            val (profile, derived) = entry
            val addrs = derived.map { it.address }
            _state.value = State.Scanning(
                "Reconciling profile ${i + 1}/${profileAddrs.size}: ${profile.label}",
                0.4f + (0.5f * i / profileAddrs.size.coerceAtLeast(1)),
            )
            val result = if (derived.isEmpty()) {
                // No addresses derived for this profile (rare: BIP49 etc.
                // when JNI returns empty). Treat as "checked, empty"
                // rather than backend-failure.
                ProfileResult(profile, addrs, derived, emptyList(), emptyMap(), reachableBackend = true)
            } else {
                val answer = utxoSource.fetchUtxosAnswer(addrs)
                val fetched = answer.orNull()
                ProfileResult(
                    profile = profile,
                    addresses = addrs,
                    derivedAddresses = derived,
                    // Deduped at the door: the reconcile endpoint has returned one outpoint
                    // twice (confirmed AND h=0). Left alone it double-counts the balance and,
                    // worse, makes the sweep spend the same input twice — invalid by consensus,
                    // so the whole transaction is rejected for a reason that points nowhere near
                    // a duplicated JSON row.
                    // On the taproot chain a zero-value output is a DigiDollar token output, which the
                    // DigiDollar path recovers (DigiDollarScan); as a plain coin it would only make the
                    // sweep refuse the whole profile ("non-positive amount"). 4.1.2 row 34.
                    utxos = UtxoDedup.byOutpoint(fetched?.utxos ?: emptyList())
                        .filter { profile.addressFormat != DerivationProfile.P2TR || it.amountSatoshi > 0L },
                    rawTxs = fetched?.rawTxs ?: emptyMap(),
                    reachableBackend = fetched != null,
                    tooLarge = answer == NodeAnswer.TooLarge,
                )
            }
            results.add(result)
        }

        val done = State.Done(results)
        // Only cache when EVERY non-empty profile was reachable, so a PARTIAL
        // outage (some profiles reconciled, some didn't) isn't memoized — the
        // Recover-Funds retry then re-queries and can pick up funds on the
        // profiles that failed the first time. allBackendUnreachable (the
        // total-outage case) is a subset of this, so it stays uncached too.
        val allReachable = done.results.all { it.addresses.isEmpty() || it.reachableBackend }
        // A server changed while the lookups ran gives a mixed answer: not kept.
        if (allReachable && utxoSource.answerSource() == source) {
            synchronized(cacheLock) {
                if (forgotten == askedAfter) lastClassify = ClassifyCache(derivedByProfile, source, done)
            }
        }
        return done
    }

    /**
     * The one "classify, then DigiDollar" path, shared by [scanFromSeed] and [scan]: every profile's
     * plain DGB ([classifyWidening]), then what the seed holds in DigiDollar.
     *
     * DigiDollar is looked up separately because it is invisible to the UTXO path: a token output
     * carries zero satoshis and reconcile filters those out of the set entirely. Without this the
     * wallet is emptied of DGB and assets while its dollars sit untouched and unmentioned, and a
     * restore's quick scan reports a wallet holding dollars as holding none.
     *
     * A DigiDollar lookup that throws is a lookup that was not made: `digiDollar` is then null,
     * never zero, and the DGB answer stands. Only a cancellation passes through.
     *
     * [digiDollar] defaults to Recover funds' lookup ([digiDollarOfSeed]); the phrase scan passes its
     * own, which zeroes the seed it owns before asking anything ([scanPhrase]).
     *
     * [seedBytes] is the caller's and is NOT zeroed here. The parameters after it are what the scan
     * asks the native side, replaced in host-JVM tests, where NativeBridge cannot load.
     */
    internal suspend fun classifyThenDigiDollar(
        seedBytes: ByteArray,
        derive: (ByteArray, List<DerivationProfile>) -> Map<DerivationProfile, List<DerivedAddress>> = ::deriveAllProfiles,
        outputScripts: (ProfileResult) -> Set<String> = ::outputScriptsOf,
        scriptOf: (String) -> String? = ::scriptHexOf,
        digiDollar: suspend (ByteArray) -> DigiDollarScan.Result? = ::digiDollarOfSeed,
    ): State.Done {
        val done = classifyWidening(
            derive = { ps -> derive(seedBytes, ps) },
            outputScripts = outputScripts,
            scriptOf = scriptOf,
        )
        val dd = try {
            digiDollar(seedBytes)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            null
        }
        val withDollars = done.copy(digiDollar = dd)
        _state.value = withDollars
        return withDollars
    }

    /**
     * Derives each profile's addresses from [seedBytes] via JNI, classifies them and looks up
     * DigiDollar ([classifyThenDigiDollar]). The seed bytes are owned by the caller — this
     * function does NOT zero [seedBytes].
     */
    suspend fun scanFromSeed(
        seedBytes: ByteArray,
    ): State = withContext(Dispatchers.IO) {
        try {
            _state.value = State.Scanning(
                "Deriving addresses across ${profiles.size} paths…", 0.1f
            )
            classifyThenDigiDollar(seedBytes)
        } catch (t: Throwable) {
            val failed = State.Failed(t.message ?: t.javaClass.simpleName)
            _state.value = failed
            failed
        }
    }

    /**
     * The phrase path: the onboarding recovery scan and a restore's quick start. Derives the seed,
     * runs [classifyThenDigiDollar] with it, and zeroes it, however the scan ends.
     *
     * [digiDollar] is whether DigiDollar is looked up as well. Only the quick start asks: it shows
     * the figure. The onboarding recovery scan's screen reports DGB only, so it does not send the
     * wallet's DigiDollar addresses anywhere for an answer nobody would see. Without it,
     * `State.Done.digiDollar` is null: not looked up, never a zero.
     *
     * The DigiDollar lookup here is bounded, unlike Recover funds' ([scanFromSeed]):
     *  - the seed's last use is deriving the DigiDollar addresses, all of them in one local step
     *    ([digiDollarAddressesToCap]). It is zeroed before the first DigiDollar request, so its
     *    lifetime does not depend on how the endpoint behaves;
     *  - the lookup ends at the first address that could not be asked ([digiDollarOfAddresses]);
     *  - the whole lookup has [QUICK_DIGI_DOLLAR_BUDGET_MS]. Past it the scan returns its DGB answer
     *    with `digiDollar` null ("could not be checked"), and the request still in flight is left
     *    to end on its own: it holds addresses, not the seed.
     */
    suspend fun scan(
        mnemonic: String,
        /** NFKD UTF-8 bytes, or null. Caller owns and zeroes them. */
        passphrase: ByteArray? = null,
        digiDollar: Boolean = false,
    ): State = scanPhrase(mnemonic, passphrase, digiDollar)

    /** [scan], with what it asks the native side as parameters (see [classifyThenDigiDollar]), the
     *  two halves of its DigiDollar lookup and that lookup's time budget. */
    internal suspend fun scanPhrase(
        mnemonic: String,
        passphrase: ByteArray?,
        digiDollar: Boolean,
        seedOf: (ByteArray, ByteArray?) -> ByteArray? = { phrase, pass -> NativeBridge.recoverySecretFromPhrase(phrase, pass) },
        derive: (ByteArray, List<DerivationProfile>) -> Map<DerivationProfile, List<DerivedAddress>> = ::deriveAllProfiles,
        outputScripts: (ProfileResult) -> Set<String> = ::outputScriptsOf,
        scriptOf: (String) -> String? = ::scriptHexOf,
        digiDollarAddresses: (ByteArray) -> List<DigiDollarAddress>? = ::digiDollarAddressesToCap,
        digiDollarLookup: suspend (List<DigiDollarAddress>) -> DigiDollarScan.Result? = ::digiDollarOfAddresses,
        digiDollarBudgetMs: Long = QUICK_DIGI_DOLLAR_BUDGET_MS,
    ): State = withContext(Dispatchers.IO) {
        val phraseBytes = normalizedPhrase(mnemonic).toByteArray(Charsets.UTF_8)
        var seed: ByteArray? = null
        try {
            _state.value = State.Scanning("Deriving seed…", 0f)
            seed = seedOf(phraseBytes, passphrase)
            if (seed == null || seed.isEmpty()) {
                val failed = State.Failed("Could not derive seed from mnemonic")
                _state.value = failed
                return@withContext failed
            }
            val capturedSeed = seed

            _state.value = State.Scanning(
                "Deriving addresses across ${profiles.size} paths…", 0.1f
            )

            _state.value = State.Scanning("Querying node for UTXOs…", 0.4f)

            // The seed is needed while the DGB windows widen and, last, for the DigiDollar addresses.
            // It is zeroed there, before any DigiDollar request, and again in finally.
            val done = classifyThenDigiDollar(capturedSeed, derive, outputScripts, scriptOf) { s ->
                val addresses = try {
                    if (digiDollar) digiDollarAddresses(s) else null
                } finally {
                    s.fill(0)
                }
                addresses?.let { withinBudget(digiDollarBudgetMs) { digiDollarLookup(it) } }
            }
            capturedSeed.fill(0)
            seed = null
            _state.value = done
            done
        } catch (t: Throwable) {
            val failed = State.Failed(t.message ?: t.javaClass.simpleName)
            _state.value = failed
            failed
        } finally {
            seed?.fill(0)
            phraseBytes.fill(0)
        }
    }

    /**
     * [block]'s answer, or null once [ms] have passed. [block] runs on a worker of its own, because a
     * timeout cannot interrupt a blocking network call: the wait ends on time and the worker is
     * cancelled, its request in flight ending on the client's own timeout with its answer dropped.
     * So [block] must hold nothing that has to be cleaned up when the scan ends: never the seed.
     * What [block] throws is thrown here; this coroutine's cancellation cancels the worker.
     */
    private suspend fun <T> withinBudget(ms: Long, block: suspend () -> T?): T? {
        val work = CoroutineScope(Dispatchers.IO).async { block() }
        try {
            return withTimeoutOrNull(ms) { work.await() }
        } finally {
            work.cancel()
        }
    }

    companion object {
        /**
         * The phrase scan's whole DigiDollar lookup, in milliseconds. A judgement, not a measurement
         * of every link: the lookup is one request per address, 30 for a wallet with nothing near
         * the end of its windows, each well under a second against api.digiscope.me on a direct
         * connection, so a minute leaves room for a slow link or Tor and still ends a stalled
         * endpoint (15 s to connect, 120 s a call, per request) while the user is on the screen.
         */
        const val QUICK_DIGI_DOLLAR_BUDGET_MS = 60_000L
    }

    /**
     * Derives addresses for every profile from [seedBytes] via JNI.
     * Returns a LinkedHashMap preserving profile ordering (matches [profiles]).
     * The seed is NOT zeroed here — callers control lifetime.
     */
    private fun deriveAllProfiles(
        seedBytes: ByteArray,
        ps: List<DerivationProfile> = profiles,
    ): Map<DerivationProfile, List<DerivedAddress>> {
        val result = LinkedHashMap<DerivationProfile, List<DerivedAddress>>(ps.size)
        for (profile in ps) {
            // Every encoding this profile can appear as, not just its default. A format is a way
            // of writing a key, not a different key — coins at a non-default encoding were
            // invisible, and recovery reported "no funds found" rather than admitting it had not
            // looked. See DerivationProfile.extraAddressFormats on P2SH.
            val formats = listOf(profile.addressFormat) + profile.extraAddressFormats
            val derived = LinkedHashMap<String, DerivedAddress>()
            for (format in formats) {
                val arr = NativeBridge.deriveAddresses(
                    seedBytes,
                    profile.hmacKey,
                    profile.prefixPath,
                    profile.gapExternal,
                    profile.gapInternal,
                    format,
                ) ?: emptyArray()
                // Keyed by address so an encoding coinciding with another is not queried twice.
                // chain/index are identical across encodings of one key, so whichever entry wins
                // carries the same signing position.
                for (d in mapDerived(arr, profile.gapExternal)) derived.putIfAbsent(d.address, d)
            }
            result[profile] = derived.values.toList()
        }
        return result
    }
}

/**
 * Tag each raw derived address with its true (chain,index) from its RAW array
 * position — external[0..gapExternal-1] then internal[…] — and drop empty
 * slots. Computing (chain,index) BEFORE filtering is the #3 fix: a dropped
 * empty slot can no longer shift a surviving address onto the wrong child key.
 * Pure + JNI-free so it is unit-testable.
 */
internal fun mapDerived(raw: Array<String>, gapExternal: Int): List<DerivedAddress> =
    raw.mapIndexedNotNull { pos, addr ->
        when {
            addr.isEmpty() -> null
            pos < gapExternal -> DerivedAddress(addr, chain = 0, index = pos)
            else -> DerivedAddress(addr, chain = 1, index = pos - gapExternal)
        }
    }

/** The phrase as Recover funds reads it: lower case, words joined by one space. The phrase key hashes this
 *  very string, so every entry point goes through here. */
fun normalizedPhrase(entered: String): String =
    entered.trim().split(Regex("\\s+")).joinToString(" ") { it.lowercase() }

/** The first [external] addresses of chain 0, then the first [internal] of chain 1, of [all]: one
 *  round's window out of addresses derived once, in the order a derivation of that window gives. */
internal fun digiDollarWindow(all: List<DigiDollarAddress>, external: Int, internal: Int): List<DigiDollarAddress> =
    all.filter { it.chain == 0 && it.index < external } + all.filter { it.chain == 1 && it.index < internal }
