package app.aroundtheblock.wallet.core.bridge

/**
 * JNI bridge to the DigiByte C core (digibytewallet-core).
 * All cryptographic operations and peer-to-peer networking happen in native code.
 * Raw keys NEVER cross this boundary — only addresses, signed transactions, and status.
 */
object NativeBridge {
    init { System.loadLibrary("core-lib") }

    // === Network selection ===
    /** Runtime mainnet/testnet selection. MUST be called before any wallet or
     *  peer-manager creation (BRSetNetwork selects chain params + address
     *  encoding). Default is mainnet (false) — the C core itself defaults to
     *  mainnet even if this is never called, so existing behavior is
     *  unchanged unless the caller explicitly passes true. */
    external fun setNetwork(isTestnet: Boolean)

    // === Wallet operations ===
    /** Generate BIP39 mnemonic. entropyBits: 128 = 12 words, 256 = 24 words */
    external fun generateMnemonic(entropyBits: Int): String?

    /** Validate a BIP39 recovery phrase, including the checksum (not just wordlist
     *  membership). Returns false for phrases whose words are all valid but whose
     *  checksum doesn't match — i.e. a typo'd/invalid seed. Touches no wallet state. */
    external fun isValidMnemonic(phrase: String): Boolean

    /** Create wallet from mnemonic as ByteArray (UTF-8). Avoids JVM String heap leak.
     *  Drops a pending [loadSerializedTransactions] load first: a wallet is never built from records
     *  loaded for another one. */
    external fun createWalletFromBytes(phraseBytes: ByteArray, passphrase: ByteArray?): Boolean

    /** Recover wallet from a mnemonic the user entered, as ByteArray (UTF-8). Avoids JVM String heap
     *  leak. Drops a pending [loadSerializedTransactions] load first and builds from no saved records;
     *  the restore of the stored wallet is [restoreWalletFromBytes]. [accounts]: as there. */
    external fun recoverWalletFromBytes(
        phraseBytes: ByteArray,
        creationTimestamp: Long,
        passphrase: ByteArray?,
        accounts: Int,
    ): Boolean

    /** Restore the stored wallet from its mnemonic (UTF-8 ByteArray) and the records
     *  [loadSerializedTransactions] loaded for it — WalletManager.restoreFromDisk, its only caller. The
     *  only native call that builds a wallet from loaded records.
     *
     *  [accounts] is the account trees to open beside the wallet's three, as `BR_WALLET_ACCOUNT_*` bits
     *  ([app.aroundtheblock.wallet.core.wallets.WatchedAccount.bit]); its only source is the wallet's seed
     *  record. 0 is the open every wallet had before account trees existed, call for call. A bit the
     *  core does not know refuses the open and leaves the loaded wallet as it was.
     *  [createWalletFromBytes] has no such argument: a created wallet cannot carry the bits. */
    external fun restoreWalletFromBytes(
        phraseBytes: ByteArray,
        creationTimestamp: Long,
        passphrase: ByteArray?,
        accounts: Int,
    ): Boolean

    /** The account trees the loaded wallet was opened with, as `BR_WALLET_ACCOUNT_*` bits; 0 with none
     *  and with no wallet loaded. Read-only. */
    external fun walletAccounts(): Int

    /** Satoshis on the account chains. For display only: no spend reads it. 0 with no wallet loaded. */
    external fun accountsBalance(): Long

    /** Lock the session — zeros all derived keys from C core memory. */
    external fun lockSession()

    /** Get a receive address. format: 0=legacy(D), 1=p2sh-segwit(S), 2=bech32/P2WPKH(dgb1q),
     *  3=Taproot/P2TR(dgb1p) — BIP86 (m/86'/20'/0'). */
    external fun getReceiveAddress(index: Int, format: Int): String?

    /** Pin addresses into the wallet's permanent BIP158 watch set (every Receive-screen
     *  address). Ensures a receive to an address that later falls outside the derived
     *  gap window is still scanned in every block. Idempotent; invalid entries ignored. */
    external fun addWatchedAddresses(addrs: Array<String>)

    /** The wallet's canonical DigiDollar receive address (TD… testnet / DD… mainnet, Base58Check).
     *  Encodes the BIP86 owner key m/86'/20'/0'/0/0's tap-tweaked output key — the same key as the
     *  first P2TR address, so received DigiDollar is watched and spendable. Null if session locked. */
    external fun getDigiDollarReceiveAddress(): String?

    /** This wallet's DigiDollar taproot output key X(Q), as hex — the same key
     *  [getDigiDollarReceiveAddress] returns in its "DD…" form.
     *
     *  A transfer's recipient field takes the raw 32-byte key rather than the address form, so
     *  recovery needs it this way to address dollars coming home from a foreign seed. Expressed
     *  from the same derivation rather than derived again, so the two cannot disagree about where
     *  this wallet's dollars land. Null when the session is locked. */
    external fun getDigiDollarTaprootKeyHex(): String?

    /** Get a change address. format: 0=legacy(D), 1=p2sh-segwit(S), 2=bech32(dgb1). */
    external fun getChangeAddress(index: Int, format: Int): String?

    /** Get current wallet balance in satoshis. */
    external fun getBalance(): Long

    /** Get current DigiDollar balance in cents (USD). 0 if none. */
    external fun getDigiDollarBalance(): Long

    // === Transaction operations ===
    /** Create an unsigned transaction. Returns serialized tx bytes or null on failure. */
    external fun createTransaction(toAddress: String, amountSatoshis: Long, feePerKb: Long): ByteArray?

    /** Sign a transaction. Returns signed tx bytes or null on failure. Bytes whose inputs name one
     *  outpoint twice are refused before anything is signed (FOREIGN-ASSET-DISTINCT). */
    external fun signTransaction(unsignedTx: ByteArray): ByteArray?

    /** Publish (broadcast) a signed transaction. Returns txid hex string or null on failure. A null the send
     *  gate caused is recorded for the txid as EPERM ([getPublishResult], PublishOutcome.Kind.GATE_REFUSED):
     *  the bridge's own refusal, and the core's (a send the wallet holds as invalid is never returned as a txid). */
    external fun publishTransaction(signedTx: ByteArray): String?

    /**
     * TX-QUEUE (design 5.6 step 3): puts a signed send of this wallet into the wallet behind the send gate,
     * WITHOUT publishing it, so its save can land before it goes on the network. 0: the wallet took it in this
     * call (the only answer on which the caller may take it back); 3: the wallet held it as its own before this
     * call (never taken back); 1: the send gate refused it (nothing held, EPERM recorded for its txid); 2: the
     * gate let it pass and the wallet does not hold it as its own (a sweep to another wallet's address): nothing
     * to save; -1: nothing done (no wallet or peer manager, bytes that are not one signed transaction, or a send
     * of the wallet's coin the wallet did not take). Any other number is read as -1. The numbers are the bridge's
     * `send_answers.h`. Called by [app.aroundtheblock.wallet.core.send.SendOrder] only.
     */
    external fun registerSend(signedTx: ByteArray): Int

    /**
     * TX-QUEUE D7 (design 5.6, "How the in-flight record is loaded", rule 3): offers the send saved in the
     * in-flight record of a wallet above the checkpoint limit to the wallet, by a plain (trusted) registration:
     * a load of a send this wallet signed, not a new send. Publishes nothing. 0: the wallet holds it as one of
     * its own (placed); 1: not placed yet (its coins are not known); -1: nothing done (no wallet, or bytes that
     * are not one signed transaction). Called by [app.aroundtheblock.wallet.core.send.InFlightSend] only.
     */
    external fun placeInFlightSend(signedTx: ByteArray, timestamp: Long): Int

    // --- pkg 2.1 ---
    // The fee shown is the fee signed. A DGB send is built and quoted before the credential prompt
    // ([createTransaction] + [quoteTransaction]) and the prepared bytes are signed after it
    // ([signPreparedTransaction]), which checks them against the approved fee first.

    /** `[fee, vsize]` of unsigned bytes the wallet built: the fee is the transaction's inputs minus its
     *  outputs, the vsize the size it was priced at, signatures estimated. Null when the bytes do not
     *  parse or an input is not a transaction the wallet holds (the fee is then unknown). */
    external fun quoteTransaction(unsignedTx: ByteArray): LongArray?

    /** Sign prepared unsigned bytes, or null: only the send that was approved. Refuses, before
     *  signing, bytes whose outputs are not [amountSats] to [toAddress] plus change to a wallet
     *  address, that do not pay exactly [approvedFeeSats], or that spend a coin which is no longer
     *  one of the wallet's spendable plain coins; and refuses to hand back a signed transaction that
     *  fails the same check. Bytes whose inputs name one outpoint twice are refused first, before
     *  anything is signed (FOREIGN-ASSET-DISTINCT). */
    external fun signPreparedTransaction(unsignedTx: ByteArray, toAddress: String, amountSats: Long, approvedFeeSats: Long): ByteArray?

    /** True when the network has refused [txid] on evidence no single peer can supply: peers in at
     *  least two network groups rejected it as invalid, non-standard or dust, and no peer has relayed
     *  or announced it. One peer's rejection is never enough. */
    external fun isRefusedByNetwork(txid: String): Boolean

    /**
     * The current peer manager's generation: how many the bridge has built in this process, as of this
     * one (every build bumps it), or 0 while none exists. A rebuilt manager starts with no relay
     * evidence, so the stranded-send sweep's refusal hold ties each sighting to a generation and never
     * completes a hold on one that it started on another (core/sync/RefusalHold).
     */
    external fun peerManagerGeneration(): Long
    // --- /pkg 2.1 ---

    // --- pkg 3.5 ---
    // The fee a DigiDollar send's confirmation shows is the fee of the transfer that is signed. A transfer
    // cannot be held across the credential prompt as bytes (DigiDollar inputs are zero-value and the
    // serializer leaves a zero input amount out), so review builds it, reads what it pays and frees it
    // ([previewDigiDollar]), and after the prompt it is built again and signed only when it is the
    // approved send at the approved fee ([signApprovedDigiDollar]).

    /** `[fee, ddChangeCents, dgbChangeSats, inputCount]` of the transfer of [cents] to [tdAddress] the wallet
     *  would build now: the fee is the transfer's inputs minus its outputs. The transfer is freed before
     *  this returns; nothing is signed, kept or published. Null when it cannot be built (not enough
     *  DigiDollar, not enough DGB for the fee, an amount outside the per-output bounds, not an address). */
    external fun previewDigiDollar(tdAddress: String, cents: Long): LongArray?

    /** Build the transfer of [cents] to [tdAddress] again, and sign it only when it is the approved send:
     *  [cents] to that address, the rest change to this wallet, at exactly [approvedFeeSats] — checked
     *  before signing and again after. The signed transfer (network format), or null when nothing was signed
     *  (the wallet changed while the prompt was up, the session is locked, the send gate holds it back, or it
     *  cannot be built). Nothing is registered or published: TX-QUEUE (design 5.6), the bytes take the order
     *  of every send ([app.aroundtheblock.wallet.core.send.SendOrder]). Its one caller is
     *  [app.aroundtheblock.wallet.core.SpendNative.Bridge]. */
    external fun signApprovedDigiDollar(tdAddress: String, cents: Long, approvedFeeSats: Long): ByteArray?

    /** What the wallet-known tx with this display (BE) txid did, for its activity row:
     *  `[kind, cents, changeCents]` — kind 0 none, 1 minted, 2 sent, 3 received, 4 to the wallet itself,
     *  5 redeemed; cents what was minted, sent, received, moved or burned. Read from the transaction's
     *  DigiDollar type and from whose outputs it pays and spends, never from its DGB movement. Null when
     *  the wallet does not hold the transaction. See [app.aroundtheblock.wallet.core.model.DigiDollarEvent]. */
    external fun digiDollarEvent(txHashHex: String): LongArray?
    // --- /pkg 3.5 ---

    /** True if `addr` is a valid DigiDollar address for the current network (TD… testnet / DD… mainnet). */
    external fun isValidDigiDollarAddress(addr: String): Boolean

    /** DigiDollar type of the wallet-known tx with this display (BE) txid, for the
     *  activity list: 1=MINT, 2=TRANSFER, 3=REDEEM, 0=not a DigiDollar tx (or unknown).
     *  Read-only/display-only — used to label a transaction row DigiDollar vs DGB. */
    external fun digiDollarTxType(txHashHex: String): Int


    // === Dandelion++ broadcast-origin privacy ===
    /** Stem-submit a signed tx to one Dandelion-capable peer. Returns null when it handled
     *  nothing (no capable peer connected, or the tx did not parse): the caller floods via
     *  [publishTransaction]. Otherwise the tx is registered and broadcast, the txid hex is
     *  returned, and `stemmedOut[0]` is the core stem's result: 1 when it was stemmed (arm the
     *  embargo), 0 when the capable peer dropped at the stem itself and the bridge flooded it
     *  instead (no embargo, and no second publish). `stemmedOut` needs at least one element.
     *  A null with `stemmedOut[0]` == -1 (`STEM_GATE_REFUSED`) is a REFUSAL, by the send gate or by the
     *  core's own publish rule (a send the wallet holds as invalid): nothing was published, nothing is
     *  listed, and the caller must neither flood it nor arm an embargo. */
    external fun publishTransactionStem(signedTx: ByteArray, stemmedOut: IntArray): String?
    /** Embargo fallback: flood a previously stem-submitted tx to all peers. */
    external fun fluffTransaction(txid: String)

    /** Drop a tx (and dependents) from the wallet, restoring the balance — used
     *  to clear a phantom unconfirmed send that can never confirm (a double-spend
     *  whose inputs a confirmed tx already used). Returns true if it was present. */
    external fun removeTransaction(txid: String): Boolean

    /** False when the tx's inputs are already spent by another (confirmed) tx —
     *  a double-spend that can never confirm. True for valid or unknown txs. */
    external fun isTransactionValid(txid: String): Boolean

    // === TX-QUEUE (PR 4): the send gate (core BRSendGate.h) ===

    /**
     * The wallet's send gate, `"state:confirmations:txid"`: state 0 open, 1 waiting for the send named by
     * txid (display order) with that many confirmations, 2 history not complete. Null with no wallet.
     * Read through [app.aroundtheblock.wallet.core.send.SendGate], never parsed elsewhere.
     */
    external fun sendGateState(): String?

    /**
     * Sets "history complete" on the wallet in memory. False with no wallet, and while the bridge is in
     * its rescan with the flag still off. Called only from [app.aroundtheblock.wallet.core.send.SendHistory].
     */
    external fun setSendHistoryComplete(): Boolean

    /** Turns "history complete" off on the wallet in memory (its saved transactions were cleared). */
    external fun clearSendHistoryComplete()

    external fun isSendHistoryComplete(): Boolean

    /** True while the bridge runs the rescan it starts after a first sync (SyncTip condition 4). */
    external fun isBridgeRescanning(): Boolean

    /** The verified mark the gate counts confirmations against; 0 with no wallet. */
    external fun getSendGateVerifiedMark(): Long

    /** Seeds the mark from this wallet's own earlier sync; values outside 1..2^32-2 are ignored. */
    external fun seedSendGateVerifiedMark(mark: Long)

    /**
     * At or above 0: the wallet holds [txid] as one of its own, valid, at that height (0: none yet). Below 0, three
     * answers a reader must tell apart ([app.aroundtheblock.wallet.core.send.HeldTx], never compared here by hand):
     * -1 not held as one of its own; -2 held as its own but invalid now (it can still confirm); -3 it cannot be
     * asked (no wallet loaded, a txid that is not one). Only -1 says the wallet does not have the send.
     */
    external fun heldTransactionHeight(txid: String): Long

    /**
     * TX-QUEUE PR 7 (design 6.1): what a republish of [txid] publishes, as the core plans it: its unconfirmed wallet
     * ancestors, parents first, then the send. [planned]: what this pass published already. `[result, "txid|wait", ...]`,
     * read by [app.aroundtheblock.wallet.core.send.StrandedGroup] only; null when it could not be asked. Read-only.
     */
    external fun strandedSendGroup(txid: String, planned: Array<String>): Array<String>?

    /**
     * TX-QUEUE PR 7 (design 6.2): the height a server gave [txid], handed to the core once more; the core's answer
     * ([app.aroundtheblock.wallet.core.send.ReportedConfirmations.RECHECKING] and the others). It never takes the height.
     */
    external fun recheckServerHeight(txid: String, blockHeight: Long): Int

    // === TX-QUEUE: Cancel this send (core BRCancelSend.h). Carried by PR 4 so PR 8 changes no registry. Called only by
    // core/send/CancelSend.kt (PR 8; CancelSendWiringTest)
    // (conflict C2, option (a)). ===

    /** `[result, inputCount, inputTotal, vsize, fee, amount, laterCount]` of a cancel of [txid]; read-only. */
    external fun cancelSendPlan(txid: String, assetDetectionComplete: Boolean): LongArray?

    /** The txids of the sends built on [txid], which a cancel takes with it; null when the plan refuses. */
    external fun cancelSendLater(txid: String, assetDetectionComplete: Boolean): Array<String>?

    /**
     * Cancels the wallet's unconfirmed send [txid] (core `BRPeerManagerCancelSend`): signs a payment of its
     * plain inputs back to the wallet and swaps it in. The figures are the ones the dialog showed; any
     * difference is refused. `resultOut[0]` gets the `BRCancelSendResult`; on 0 the signed cancel's bytes
     * are returned and `removedOut[0]`, when given, the comma-separated txids that left the wallet.
     * **A result of 0 with a null return means "replaced"**: the send was replaced by its cancel and the
     * cancel's bytes could not be handed back. Read `resultOut[0]` first; never read that null as "nothing
     * changed", and never ask again (the send is gone). The sweep publishes the cancel from the wallet's copy.
     * Reads the seed (an unlocked session only); the PIN or biometric is asked before this is called.
     */
    external fun cancelSend(
        txid: String,
        approvedFee: Long,
        approvedAmount: Long,
        approvedLater: Array<String>,
        assetDetectionComplete: Boolean,
        resultOut: IntArray,
        removedOut: Array<String>,
    ): ByteArray?

    /** Number of connected peers that have relayed the given tx back (0 = not yet
     *  propagated) — used to decide whether the embargo must self-fluff. */
    external fun getRelayCount(txid: String): Int
    /** Enable/disable Dandelion stem submission (default on in the core). */
    external fun setDandelionEnabled(enabled: Boolean)
    /** Mark a peer (by IP) as Dandelion-capable — sourced from the seeder + the
     *  priority peer; there is no service bit to detect it from the handshake. */
    external fun addDandelionPeer(ip: String)
    /** True if Dandelion is enabled AND a connected peer is Dandelion-capable. */
    external fun hasDandelionPeer(): Boolean

    // === Fee estimation ===
    /** Get estimated fee in sat/KB. priority: 0=high(next block), 1=medium, 2=low(economy). */
    external fun getEstimatedFee(priority: Int): Long

    // === Tor / SOCKS5 proxy ===
    /** Set SOCKS5 proxy for peer connections. Call BEFORE startSync(). */
    external fun setSocksProxy(host: String, port: Int)

    /** Clear SOCKS5 proxy — peers will connect directly. */
    external fun clearSocksProxy()

    /**
     * While true, peers are reached only through the SOCKS5 proxy: no direct dial, and nothing is
     * sent on a connection opened without it. Clearing the proxy no longer means "connect directly".
     */
    external fun setTorRequired(required: Boolean)

    // === Peer / sync operations ===
    /** Inject a peer by IP address into the saved peers list for priority connection.
     *  Call BEFORE startSync() to ensure the peer is tried on the next connection cycle.
     *
     *  [ip] must be an IPv4 dotted-quad literal (the core's BRSeederPeerAddress); anything
     *  else is not added. [servicesHex] is the peer's advertised service bits (the seeder's
     *  `services_hex` read by [seederServicesParse], e.g. 0x44d for a BIP157/158 filter peer
     *  where bit 0x40 = SERVICES_NODE_COMPACT_FILTERS). Threading this through lets the native
     *  filter-first peer selection recognize and hold filter-capable peers.
     *  Pass 0 when unknown — the core's BRSeederPeerServices tags it
     *  NODE_NETWORK|NODE_COMPACT_FILTERS, so an untagged peer is still treated as
     *  CF-capable (the wallet is CF-only). iOS adds seeder peers with the same functions. */
    external fun injectPeerByIp(ip: String, port: Int, servicesHex: Long)

    /** Pin a peer the wallet chose (the tip-stall and BIP158 watchdogs' pick from the seeder's
     *  pool). Released before every rescan (`rescan_pin_policy.h`): since core #118 a rescan keeps
     *  a pinned download peer, which is right only for the user's own node. The user's own node is
     *  pinned with [setOwnNodePinnedPeer]. When [exclusive] is true, the next startSync() suppresses
     *  the priority-peer prepend so the wallet dials ONLY this peer (an exclusive pin is never
     *  released by a rescan). Does NOT itself add the peer to the live pool — callers must ALSO call
     *  injectPeerByIp for that. */
    external fun setPinnedPeer(ip: String, port: Int, exclusive: Boolean)

    /** Pin the user's own node, as [setPinnedPeer] does, and mark the pin as the own node's, so a
     *  rescan keeps it as the download peer instead of releasing it (RESCAN-KEEPS-PINNED-PEER).
     *  Called only by SyncService.injectCustomNode. */
    external fun setOwnNodePinnedPeer(ip: String, port: Int, exclusive: Boolean)

    /** Whether the user's own node is the ONLY peer allowed ("Only my node", and no session
     *  escape). Said apart from the pin: while it is on and no own node is pinned (its address is
     *  not known), the wallet dials nobody. Remembered for every later peer manager; turning it on
     *  hangs up on every other peer at once. Say it before the first startSync() and before adding
     *  peers. Takes the native peer lock: never on the main thread. */
    external fun setOwnNodeOnly(only: Boolean)

    /** Clear the pinned own-node and exclusive-dialing flag — resumes normal
     *  priority-peer + seeder-sourced pool behavior on the next startSync(), unless
     *  [setOwnNodeOnly] is on: then nobody is dialled until the own node is pinned again. */
    external fun clearPinnedPeer()

    /** [clearPinnedPeer], but only when the pin is the own node's ([setOwnNodePinnedPeer]): a peer a
     *  watchdog pinned stays. */
    external fun releaseOwnNodePin()

    /** 0=UNKNOWN, 1=CONNECTING, 2=CONNECTED_NOT_SERVING, 3=SERVING (BRComputeCFPeerStatus). */
    external fun compactFilterPeerStatus(ip: String, port: Int): Int

    /** One own-node health poll through the core (BROwnNodeHealthObserve): [cfPeerStatus] from
     *  [compactFilterPeerStatus], [track] the caller's LongArray(3) run record (all zero for a
     *  newly paired node; the core updates it), [nowSecs] a monotonic clock in seconds. Returns
     *  1 CONNECTING, 2 SERVING, 3 DARK, or -1 if [track] is not 3 longs. A node that has not
     *  connected for 60 s reads DARK, not CONNECTING. */
    external fun ownNodeHealthObserve(track: LongArray, cfPeerStatus: Int, nowSecs: Long): Int

    /** BROwnNodeWatchdogMayPin: false while an own node is pinned, so the sync watchdogs neither
     *  pin a canon peer over it nor clear its pin slot. */
    external fun ownNodeWatchdogMayPin(ownNodePinned: Boolean): Boolean

    /** BRSeederShouldRefresh: whether a cached seeder list fetched at [lastFetchMs] (0: never) and
     *  holding [cachedCount] peers is fetched again at [nowMs] — when it is empty or more than one
     *  hour (BR_SEEDER_REFRESH_MS) old. The one copy of the rule; iOS calls the same function. */
    external fun seederShouldRefresh(lastFetchMs: Long, nowMs: Long, cachedCount: Int): Boolean

    /** BRSeederServicesParse: a seeder peer's `services_hex` (e.g. "0x44d") as service bits, or 0
     *  ("unknown") when [servicesHex] is null or cannot be read — ASCII space trimmed, one
     *  "0x"/"0X" removed, then 1 to 16 hex digits that fit a Long. Never negative. The one copy
     *  of the rule; iOS calls the same function. Pass the result to [injectPeerByIp]. */
    external fun seederServicesParse(servicesHex: String?): Long

    /** BRSeederPeersAccepted: how many of a seeder answer's [listed] peers are read, stored and
     *  added: the first BR_SEEDER_MAX_PEERS (1024) at most. The one copy of the rule; iOS calls
     *  the same function. Read no more than this many entries of an answer. */
    external fun seederPeersAccepted(listed: Int): Int

    /** BRSeederPoolDrop: how many of its OLDEST entries a cached pool of [pooled] peers drops so
     *  that [adding] new ones fit within BR_SEEDER_POOL_MAX_PEERS (4096). At most [pooled]. */
    external fun seederPoolDrop(pooled: Int, adding: Int): Int

    /** BRStaleSendOldEnough: a send with [timestampS] (seconds; 0: none) is old enough at [nowS] to
     *  ask the node whether it ever relayed -- above 0 and one day (BR_STALE_SEND_MIN_AGE_S) old or
     *  more, the difference wrapping as a Long does. The one copy of the rule (4.1.3, R8); iOS calls
     *  the same function. */
    external fun staleSendOldEnough(timestampS: Long, nowS: Long): Boolean

    /** BRStaleSendIsStale: old enough ([staleSendOldEnough]) and [neverRelayed]. The stale-send
     *  clear removes such a send, which gives its coins back. */
    external fun staleSendIsStale(timestampS: Long, nowS: Long, neverRelayed: Boolean): Boolean

    /** BRStaleSendNextStep: from the node's answers so far, what [app.aroundtheblock.wallet.core.reconcile.DgbNodeClient.sendNeverRelayed]
     *  asks next or its verdict. [txStatus] is a BRStaleSendTxStatus (0: not asked yet),
     *  [lastInputAnswer] the BRStaleSendInputAnswer for input [inputsAsked] - 1. Returns a
     *  BRStaleSendStep: 0 not shown, 1 never relayed, 2 ask the txid, 3 ask input [inputsAsked]. */
    external fun staleSendNextStep(pinnedNode: Boolean, inputCount: Int, txStatus: Int, inputsAsked: Int, lastInputAnswer: Int): Int

    /** BRRecoveryGapNext: the window [count] (addresses 0 until count) of the recovery scan's
     *  [chain] (0 external, 1 internal) grows to, given [highestUsed] (negative: nothing used) —
     *  a gap (100 external, 50 internal) past the last use, by at least a whole gap, up to the cap
     *  (2000 / 1000); [count] when it already reaches a gap past it. The one copy of the rule
     *  (BRRecoveryGapWindow.h); iOS calls the same function. */
    external fun recoveryGapNext(chain: Int, count: Int, highestUsed: Int): Int

    /** BRRecoveryGapOutcome: what one round's answer is for a path whose windows were
     *  [externalCount]/[internalCount] and should now be [nextExternal]/[nextInternal]
     *  ([recoveryGapNext]), with highest used indices [usedExternal]/[usedInternal] (negative:
     *  none), on [round] (from 1) of at most [bound] ([recoveryGapRoundBound]): 0 ask again,
     *  1 finished, 2 capped (not a finished answer). Any other value is to be read as capped. */
    external fun recoveryGapOutcome(
        externalCount: Int, internalCount: Int, nextExternal: Int, nextInternal: Int,
        usedExternal: Int, usedInternal: Int, round: Int, bound: Int,
    ): Int

    /** BRRecoveryGapScanRoundBound: more rounds than any path's windows can take to reach their
     *  caps from the smallest starting windows [startExternal]/[startInternal] (0 and 0 when there
     *  are no paths). */
    external fun recoveryGapRoundBound(startExternal: Int, startInternal: Int): Int

    /** BRRecoveryDigiDollarGapStart: the window the DigiDollar recovery scan's [chain] (0 external,
     *  1 internal) starts at, its gap (20 external, 10 internal); 0 for any other chain. The one
     *  copy of the rule (BRRecoveryGapWindow.h); iOS calls the same function. */
    external fun recoveryDigiDollarGapStart(chain: Int): Int

    /** BRRecoveryDigiDollarWholeGapNext: the window [count] of the DigiDollar scan's [chain] grows to,
     *  given [highestUsed] (negative: nothing used) — the chain's gap past the last use, by at
     *  least a whole gap, up to the cap (1000); [count] when it already reaches a gap past it. */
    external fun recoveryDigiDollarWholeGapNext(chain: Int, count: Int, highestUsed: Int): Int

    /** BRRecoveryDigiDollarWholeGapOutcome: what one round of the DigiDollar scan is, its windows having
     *  been [externalCount]/[internalCount] and now [nextExternal]/[nextInternal]
     *  ([recoveryDigiDollarWholeGapNext]), with highest used indices [usedExternal]/[usedInternal]
     *  (negative: none), on [round] (from 1) of at most [bound] ([recoveryDigiDollarGapRoundBound]):
     *  0 ask again, 1 finished, 2 capped (not a finished answer). Any other value is to be read as
     *  capped. */
    external fun recoveryDigiDollarWholeGapOutcome(
        externalCount: Int, internalCount: Int, nextExternal: Int, nextInternal: Int,
        usedExternal: Int, usedInternal: Int, round: Int, bound: Int,
    ): Int

    /** BRRecoveryDigiDollarGapRoundBound: more rounds than the DigiDollar scan's windows can take
     *  to reach the cap from their starting windows, growing by a whole gap (101). */
    external fun recoveryDigiDollarGapRoundBound(): Int

    /** Start SPV sync — connects to peers and begins header/transaction sync. */
    external fun startSync()
    /** Flag the peer manager for a clean recreate on the next startSync() — recovers
     *  from a stuck manager (0 peers that won't reconnect after long idle/Doze).
     *  Call this immediately before startSync(). */
    external fun forceReconnect()

    /** Demand-side load-spread: set the target peer connection count. Hold the full set while
     *  catching up (fast sync + wedge buffer), then drop to a few once synced so idle wallets
     *  stop pinning slots on the shared filter-node fleet. Reducing gently disconnects the
     *  excess (never the download peer or pinned own-node); increasing tops back up. */
    external fun setMaxPeerConnections(count: Int)

    /** Stop SPV sync — disconnects from all peers. */
    external fun stopSync()

    /** Rescan blockchain from the wallet's creation checkpoint.
     *  Triggers BRPeerManagerRescan — reconnects with fresh bloom filter
     *  to find transactions matching the wallet's addresses. */
    external fun rescan()

    /**
     * The peers that are not disconnected: handshaken ones AND ones still dialling or mid-handshake.
     * For recovery decisions only ("0" = no socket open or opening; a manager with a dial in flight
     * is not dead and must not be rebuilt as if it were). Never show this number: a screen shows
     * [getHandshakedPeerCount].
     */
    external fun getPeerCount(): Int

    /**
     * PEER-COUNT-HANDSHAKED: the peers whose version/verack handshake has completed. The count a
     * screen or notification shows as "N peers", and the one that says a peer can be talked to.
     * Never more than [getPeerCount]. Lock-free, safe on the main thread.
     */
    external fun getHandshakedPeerCount(): Int

    /** Send a keepalive ping to every connected peer so idle CF filter-peer connections aren't
     *  dropped by the remote node / NAT inactivity timeout. Call periodically (~every 10-20s). */
    /** Serialize the peer re-dial penalty set (address, port, absolute deadline) so it
     *  survives a process restart. Without it every cold start re-dials peers the last
     *  session already learned were behind. Null when there is nothing live to save. */
    external fun serializePeerPenalties(): ByteArray?

    /** Restore penalties saved by [serializePeerPenalties]. Entries whose window has
     *  lapsed are dropped on read, so a blob from a wallet that sat closed for an hour
     *  restores nothing. Returns how many were restored. */
    external fun loadPeerPenalties(blob: ByteArray): Int

    external fun keepAlivePeers()

    /** Get estimated network block height. */
    external fun getEstimatedBlockHeight(): Long

    /** Get last synced block height. */
    external fun getLastBlockHeight(): Long

    /**
     * Highest block height in the in-memory saved-blocks set, or 0 if none
     * loaded. Safe to call before startSync() (does not require the peer
     * manager). Use this — not getLastBlockHeight() — when picking a BIP 158
     * birth height during onStartCommand, where the peer manager doesn't
     * yet exist.
     */
    external fun getSavedBlocksTip(): Long

    /**
     * Height of the latest hardcoded chain checkpoint that's at least a week
     * before the loaded wallet's creation timestamp. Returns 0 if no wallet
     * is loaded. Mirrors the SPV chain-download anchor — use this as the
     * BIP 158 birth height for fresh wallets that haven't persisted any
     * blocks yet.
     */
    external fun getWalletBirthCheckpointHeight(): Long

    /**
     * Timestamp (unix seconds) of the highest compiled block checkpoint at or below [height]
     * on the active network, 0 if none. Needs no wallet. A creation time no later than this
     * makes the header anchor a checkpoint at or below [height] (the anchor is the latest
     * checkpoint more than a week older than the creation time).
     */
    external fun getCheckpointTimeAtOrBelow(height: Long): Long

    /** Register callback handler for native events. */
    external fun setCallbackHandler(handler: NativeCallback)

    // === Peer penalty persistence (test-support only) ===
    /**
     * The C Keep/Clear/Store decision from [BRPeerPenaltyPersist.h]: 0 = Keep, 1 = Clear,
     * 2 = Store.
     *
     * **Not for production use — call [app.aroundtheblock.wallet.core.sync.PeerPenaltyPersist] instead.**
     */
    external fun peerPenaltyDecide(blob: ByteArray?): Int

    /** The same decision from a length alone. */
    external fun peerPenaltyDecideLength(length: Int): Int

    /**
     * `BR_PEER_PENALTY_HEADER_BYTES` — the bytes an EMPTY penalty set still serializes to.
     *
     * Exists so `PeerPenaltyPersistParityTest` can assert
     * [app.aroundtheblock.wallet.core.sync.PeerPenaltyPersist]'s `HEADER_BYTES` against the real wire
     * format. It is not a policy choice; it is a fact about `BRPeerPenaltySerialize`.
     */
    external fun peerPenaltyHeaderBytes(): Int

    /** `BR_PEER_PENALTY_ENTRY_BYTES` — the per-entry stride (16 addr + 2 port + 8 time). */
    external fun peerPenaltyEntryBytes(): Int

    // === Recreate sequence (test-support only) ===
    /**
     * The mid-session peer-manager recreate order, from [BRRecreateSequence.h].
     *
     * **Not for production use — call [app.aroundtheblock.wallet.core.sync.RecreateSequence] instead.**
     * Unlike the other push-downs the C side is a *specification*, not an executor: the five
     * steps are `suspend` lambdas and cannot be driven from a C callback without blocking a
     * coroutine thread inside JNI. C owns the order; each platform keeps its own executor.
     * `RecreateSequenceParityTest` asserts the Kotlin executor visits them in this order.
     */
    external fun recreateStepCount(): Int

    /** The step at an ordinal position, or -1 out of range. */
    external fun recreateStepAt(index: Int): Int

    /** Stable label for a step, or null for an unknown one. */
    external fun recreateStepName(step: Int): String?

    /** Whether the executor must continue after this step fails. */
    external fun recreateContinuesAfterFailure(step: Int): Boolean

    // === Publish outcome (test-support only) ===
    /**
     * The C publish errno mapping ([BRPublishOutcome.h]) packed into an int:
     * bits 0-2 = kind ordinal, bit 3 = shouldRetry, bit 4 = isTerminal.
     *
     * **Not for production use — call [app.aroundtheblock.wallet.core.sync.PublishOutcome] instead.**
     */
    external fun publishOutcomeOf(error: Int): Int

    /**
     * This platform's errno value: 0 = EINVAL, 1 = ENOTCONN, 2 = ETIMEDOUT, 3 = the send gate's
     * `BR_SEND_GATE_EPUBLISH`. 0 if out of range.
     *
     * Exists so `PublishOutcomeParityTest` can assert [app.aroundtheblock.wallet.core.sync.PublishOutcome]'s
     * hardcoded constants against the platform rather than against a comment. They are Linux
     * values, which are correct on Android and wrong on Darwin (57/60) — the C header switches
     * on `<errno.h>` symbols so iOS needs no second table.
     */
    external fun publishErrnoValue(index: Int): Int

    /**
     * `BR_PUBLISH_AWAIT_POLL_MS` and `BR_PUBLISH_AWAIT_TIMEOUT_MS`: the verdict wait a send screen
     * gives a send it just published ([app.aroundtheblock.wallet.core.sync.PublishOutcome.await]'s
     * defaults). Exist so `PublishOutcomeParityTest` holds that wait to the header iOS imports.
     */
    external fun publishAwaitPollMs(): Int

    external fun publishAwaitTimeoutMs(): Int

    // === Stranded-send refusal hold (test-support only) ===
    /**
     * The C action for a recorded send ([BRStrandedSend.h]'s `BRStrandedRefusalActionFor`): 0 = keep,
     * 1 = remove and unlock.
     *
     * **Not for production use — call [app.aroundtheblock.wallet.core.sync.PublishOutcome.actionFor] instead.**
     * This exists so `StrandedRefusalParityTest` can bind the Kotlin mirror to the C header, which is
     * the source of truth (iOS imports it). Pure function: no wallet state, no lock.
     */
    external fun strandedRefusalActionFor(publishError: Int, plainDgb: Boolean, refusedByPeers: Boolean): Int

    /** The C plain-DGB gate (`BRStrandedSendIsPlainDgb`), for [app.aroundtheblock.wallet.core.sync.PublishOutcome.isPlainDgb]. */
    external fun strandedSendIsPlainDgb(held: Boolean, containsAsset: Boolean, digiDollarType: Int): Boolean

    /** `BR_STRANDED_REFUSAL_HOLD_MS`, so [app.aroundtheblock.wallet.core.sync.RefusalHold.HOLD_MS] is asserted against the header. */
    external fun strandedRefusalHoldMs(): Long

    /**
     * One send's observations replayed through the C refusal hold (`BRStrandedRefusalHoldObserve`),
     * each answer 0 or 1. Per step, [flags]: bit 0 refused, bit 1 [managerBefore] known, bit 2
     * [managerAfter] known, bit 3 forget the send first. Null for arrays of unequal length.
     */
    external fun strandedRefusalHoldRun(
        holdMs: Long,
        nowMs: LongArray,
        managerBefore: LongArray,
        managerAfter: LongArray,
        flags: IntArray,
    ): IntArray?

    // === CF recovery policy (test-support only) ===
    /**
     * The C compact-filter recovery table ([BRCFRecoveryPolicy.h]) as a bitmask:
     * bit 0 = dropFilterChain, bit 1 = dropScanLedger.
     *
     * **Not for production use — call [app.aroundtheblock.wallet.core.sync.CfRecoveryPolicy] instead.**
     * This exists so `CfRecoveryPolicyParityTest` can compare the two tables on a device.
     * The C header is the source of truth (iOS imports it directly, so Swift adds no third
     * copy); the Kotlin object is a mirror kept because it is covered by a host-JVM unit
     * test and NativeBridge cannot load on a host JVM. Routing production through here
     * would move that suite onto a device for no behavioural gain.
     *
     * Pure function of its argument: no wallet state, no lock, safe before a wallet exists.
     * Out-of-range values are passed through deliberately so the header's default case
     * stays observable.
     */
    external fun cfRecoveryDecide(reason: Int): Int

    // === Dust policy (test-support only) ===
    /**
     * The C dust line for an output paying [script], in satoshis ([BRDustPolicy.h]'s
     * `BRDustThreshold`); -1 if the array could not be read.
     *
     * **Not for production use — call [app.aroundtheblock.wallet.core.send.DustPolicy] instead.**
     * This exists so `DustPolicyParityTest` can bind the Kotlin mirror to the C header, which is
     * the source of truth (iOS imports it). Pure function: no wallet state, no lock.
     */
    external fun dustThreshold(script: ByteArray?): Long

    /** The C decision for one output, packed: bit 0 = isDust, bit 1 = isDigiDollarExempt; -1 if unreadable. */
    external fun dustDecide(amount: Long, script: ByteArray?, txIsDigiDollar: Boolean): Int

    /** The core's `BRDigiDollarTxType` for a transaction of this [version]: 1-3, or 0 for none. */
    external fun dustDigiDollarTxType(version: Int): Int

    /** `BR_DUST_RELAY_FEE_PER_KB`, so `DustPolicy.DUST_RELAY_FEE_PER_KB` is asserted against the header. */
    external fun dustRelayFeePerKb(): Long

    // === Fee quote (test-support only) ===
    /**
     * The C fee request ([BRFeePolicy.h]'s `BRFeeRequestFor`) for the fee field as UTF-8 bytes:
     * `[request, totalSats]`, request 0 = none, 1 = the default rate, 2 = a custom total;
     * `[-1, 0]` if the bytes could not be read.
     *
     * **Not for production use — call [app.aroundtheblock.wallet.core.send.FeeRequest] and
     * [app.aroundtheblock.wallet.core.send.FeeQuote] instead.** These exist so
     * `FeeQuoteParityTest` can bind the Kotlin mirror to the C header, which is the source of
     * truth (iOS imports it). Pure functions: no wallet state, no lock.
     */
    external fun feeRequestFor(custom: Boolean, utf8: ByteArray?): LongArray?

    /** `BRFeeRateForTotal`: floor(total × 1000 / vsize) in sat/kB, 0 without a size or a total. */
    external fun feeRateForTotal(totalSats: Long, vsize: Long): Long

    /** `BRFeeRateForCustomTotal`: the rate a custom total is built at, never below 1. */
    external fun feeRateForCustomTotal(totalSats: Long, builtVsize: Long): Long

    /** `BRFeeQuoteRaised`: the built transaction pays more than the custom total typed. */
    external fun feeQuoteRaised(custom: Boolean, typedTotalSats: Long, feeSats: Long): Boolean

    /** The core's `DEFAULT_FEE_PER_KB`, so `FeeQuote.DEFAULT_FEE_PER_KB` is asserted against it. */
    external fun feeDefaultPerKb(): Long

    // === Digi-ID signing: the choice-driven natives (Coinomi design steps 2, tasks A2 and A3) ===
    // The only message-signing natives. C makes the choice (BRDigiIdChooseIdentity, the one copy of
    // the DigiScope list) and signs in the same call, so no Kotlin code decides which key signs.
    // [host] is the request's PARSED domain; [callbackUri] its callback URL (scheme://host/path, no
    // query), or null for DigiScope with no request. [digiScopeIdentity] and [siteKeyRoot] are the
    // signing wallet's two properties as their wire numbers (DigiIdWire). One Kotlin file calls them,
    // core/digiid/DigiIdSigner.kt (IdentitySigningSitesGateTest). The three natives of 4.1.5 that
    // signed with a key Kotlin picked were removed in A3.

    /** "address|base64signature" for [message], signed with the identity THE CHOICE names, or
     *  null: no wallet, locked, an unknown property, no host, a host off the list with no callback, or a
     *  callback whose authority is not [host] (or [host]:port): host and callback must be one request's. */
    external fun digiIdSign(message: String, host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String?

    /** The P2PKH address [digiIdSign] would sign with for the same arguments, nothing signed; null as there. */
    external fun digiIdAddress(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String?

    /** Which identity [digiIdSign] would sign with: DigiIdWire.KIND_REFUSED (0), KIND_SHARED (1) or
     *  KIND_SITE (2). Needs no seed: answers while locked. */
    external fun digiIdIdentityKind(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): Int

    /** True when [host] is exactly one of DigiScope's two hosts (BRDigiIdIsDigiScopeHost). Needs no seed. */
    external fun isDigiScopeHost(host: String): Boolean

    // === Wallet state ===
    /** Returns true if the C core wallet is initialized (g_wallet != NULL). */
    external fun isWalletLoaded(): Boolean

    // === Transaction persistence ===
    /** Serialize all wallet transactions to a byte array for persistence. */
    external fun getSerializedTransactions(): ByteArray?

    /** Load previously saved transactions for [restoreWalletFromBytes], which must follow. Creating a
     *  wallet or recovering one from a phrase drops a pending load. */
    external fun loadSerializedTransactions(data: ByteArray): Int

    // === Validation ===
    /** Validate a DigiByte address. Returns true if valid for current network. */
    external fun isValidAddress(address: String): Boolean

    /** Load previously saved blocks into the C core before startSync.
     *  Data format: serialized by bridge_saveBlocks in jni_peer.c */
    external fun loadSavedBlocks(data: ByteArray): Int

    /** Release the startSync peer-manager creation gate. MUST be called once the
     *  saved-blocks load step is done (even if there were none) so a racing
     *  early startSync can't build the manager with no blocks and floor the
     *  chain at the birth checkpoint. */
    external fun markSavedBlocksLoadComplete()

    /** Suppress the one-time post-first-sync rescan, which re-floors the chain
     *  to the birth checkpoint. Call at startup for wallets that have synced
     *  before (has_synced) and resume at the saved tip. */
    external fun markInitialSyncDone()

    /** Load previously saved peers into the C core before startSync. */
    external fun loadSavedPeers(data: ByteArray): Int

    /** Get number of transactions known to the C core wallet. */
    external fun getTransactionCount(): Int

    /** Returns every wallet-known transaction hash (display-order hex).
     *  Used by AssetManager.sweepKnownTransactionsForAssets to backfill
     *  asset rows for transactions we've already ingested. Unlike
     *  [getTransactionDetails] there's no 50-recent cap. */
    external fun getAllTransactionHashes(): Array<String>?

    /** Get transaction details as pipe-separated string.
     *  Format per line: "txHash|amount|fee|blockHeight|timestamp" */
    external fun getTransactionDetails(): String

    /** The activity list's rows as the shared core computes them (BRTxRows.h): the newest [limit],
     *  newest first, in the core's order, which the app never re-sorts. One line each,
     *  "txid|amount|fee|blockHeight|shownTimestamp|sent|received|rule"; parse with
     *  [app.aroundtheblock.wallet.core.TransactionRows.parse]. [nowSecs] is the date a pending row
     *  shows. DISPLAY ONLY: crediting, asset ingestion, notification gating and the stranded-send
     *  sweep read [getTransactionDetails], never this. */
    external fun getTransactionRows(nowSecs: Long, limit: Int): String

    // === Asset detection ===
    /** Returns true if the raw serialized transaction contains a DigiAsset OP_RETURN. */
    external fun isAssetTransaction(rawTx: ByteArray): Boolean


    /** Walks the outputs of a wallet-known transaction and returns each as
     *  "vout|satoshis|scriptHex". Returns null if the wallet hasn't seen
     *  this txid or [txHashHex] is malformed. Used by native asset
     *  detection on SPV receive to avoid round-tripping raw bytes. */
    external fun getTransactionOutputsForHash(txHashHex: String): Array<String>?

    /** The outputs of a transaction the wallet does NOT know, parsed from raw bytes, in the same
     *  "vout|satoshis|scriptHex" form as [getTransactionOutputsForHash].
     *
     *  Recovery needs this: a seed the user is migrating away from has no transactions registered
     *  in `BRWallet`, so the only way to read its outputs is from the raw parent transactions the
     *  scan already fetched. Parsing happens natively, through the same hardened parser every
     *  other raw-tx path uses, rather than in a second Kotlin parser fed attacker-supplied bytes.
     *
     *  Null on a parse failure or an empty array — never partial output. */
    external fun getRawTransactionOutputs(rawTx: ByteArray): Array<String>?

    /** The same `"<vout>|<satoshis>|<scriptHex>"` listing for the draft [createTransaction] just
     *  built, before it is signed. The draft is in the wallet's internal unsigned form, which
     *  [getRawTransactionOutputs] (network format only, 4.1.2 row 9) cannot read — the send review
     *  pointed at it refused every DGB send. Only ever the builder's own bytes. */
    external fun getBuiltTransactionOutputs(unsignedTx: ByteArray): Array<String>?

    /** What a transaction SPENDS, one `"prevTxidHex|prevVout"` per input, prev txid in display
     *  order.
     *
     *  The DigiDollar endpoint lists every transaction that touched an address — spends as well
     *  as receives — beside a single live balance, so a receive whose token output is already
     *  gone is still listed and still locates. Reading these inputs is what proves it spent. The
     *  spend is always in the same list; it is why the transaction is on the address at all.
     *
     *  Null on a parse failure or an empty array — never partial output. */
    external fun getRawTransactionInputs(rawTx: ByteArray): Array<String>?

    // ---------- Raw transaction id ----------

    /** The id of the transaction in [rawTx] — display-order lowercase hex, the form a txid is
     *  requested by — or null when the bytes are not exactly one complete signed transaction
     *  (the parser refuses them, reads them as unsigned, or they carry anything beyond it).
     *
     *  The id is the one the core parser computes over the serialization WITHOUT witness data,
     *  which is what a txid names; for a transaction with a witness it is not the hash of the
     *  bytes as fetched. Parsing happens natively, like every other path fed remote bytes.
     *
     *  A transaction fetched by id is accepted only when this returns the id it was requested
     *  by; see [app.aroundtheblock.wallet.core.asset.network.MultiEndpointAssetClient]. */
    external fun rawTransactionId(rawTx: ByteArray): String?

    /** The wallet's spendable NATIVE DigiByte UTXOs (excludes asset/DD dust) as
     *  newline-separated "txidHex|vout|amountSats|scriptPubKeyHex" lines, "" if none.
     *  Sovereign source for the DigiAsset-send DGB fee — the Room is_asset=0 partition
     *  isn't reliably populated (empty on a synced wallet → "Not enough DGB for fee"). */
    external fun getSpendableDigiByteUtxos(): String

    /** Walks the inputs of a wallet-known transaction and returns each as
     *  "prevTxidHex|prevVout" (display-order hex). Used by asset-id
     *  derivation for issuance txs (we need the first input's outpoint)
     *  and by the future M3 parent-walk to recurse toward issuance. */
    external fun getTransactionInputsForHash(txHashHex: String): Array<String>?

    /**
     * The recorded result of publishing [txHashHex], or **-1 when no verdict has arrived**.
     *
     * `BRPeerManagerPublishTx` reports acceptance and failure only through an async callback
     * that fires on a peer thread, so the result cannot be returned from the publish call —
     * it has to be asked for afterwards. 0 means a peer relayed the transaction back to us
     * (genuine acceptance); non-zero is an errno. Map it through
     * [app.aroundtheblock.wallet.core.sync.PublishOutcome] rather than comparing here, and note that -1
     * (pending) must NEVER be read as success — that is the false-success this exists to
     * remove.
     */
    external fun getPublishResult(txHashHex: String): Int

    /** Returns the full serialized bytes of a wallet-known transaction, or
     *  null if the txid isn't in BRWallet. Fast-path for the M3 parent-walk —
     *  when a parent tx happens to be our own send, avoids a network
     *  round-trip. */
    external fun getSerializedTransactionForHash(txHashHex: String): ByteArray?

    /** Derive a DigiAsset v3 asset ID from its issuance transaction's first
     *  input outpoint. Locked path only (common case — matches La/Lh/Ld
     *  prefixes); unlocked path requires the spent output's scriptPubKey
     *  and returns null until M3 parent-walk is wired.
     *
     *  @param aggregation  0 = aggregatable, 1 = hybrid, 2 = dispersed
     *  @param divisibility 0..7 (decimal places from issuance flags) */
    external fun deriveIssuanceAssetId(
        firstInputTxidHex: String,
        firstInputVout: Int,
        locked: Boolean,
        aggregation: Int,
        divisibility: Int,
    ): String?

    // === BIP84 Derivation ===
    /** Returns the BIP84 derivation path string, e.g. "m/84'/20'/0'" */
    external fun getDerivationPath(): String

    /** Returns true if the wallet has UTXOs on the legacy m/0H key tree */
    external fun hasLegacyFunds(): Boolean

    /** Diagnostic: returns all wallet addresses (BIP84 external + internal +
     *  legacy chains) newline-separated, for on-chain cross-checking when
     *  debugging "expected balance higher than detected" scenarios. */
    external fun dumpAllAddresses(): String

    /**
     * Counters from the most recent BIP158 filter-element build, pipe-separated:
     * `addrs|elements|derived|watched|dropped|allocFailures|firstDroppedPrefix`,
     * or `""` if no build has happened yet.
     *
     * `derived`/`watched` splits the element count BY SOURCE. There is no DigiDollar
     * bucket: a DD token output is a plain P2TR script, so its element is emitted by the
     * taproot chain and counts as derived.
     *
     * `dropped` should always be 0. Non-zero means an address in the wallet has no
     * encodable scriptPubKey — i.e. `BRAddressIsValid` and `BRAddressScriptPubKey` have
     * diverged and the compact-filter match set is quietly smaller than the address set,
     * which is exactly how a missed receive hides. `firstDroppedPrefix` is 6 characters
     * only, never a full address, since this is surfaced to logs.
     *
     * Cheap and lock-free; safe to poll.
     */
    external fun getFilterElementStats(): String

    /** Sovereign, chain-derived state for an asset outpoint — see
     *  [app.aroundtheblock.wallet.core.asset.AssetSpentState]: 0 = SPENT, 1 = HELD, -1 = UNDETECTED
     *  (funding tx unknown — leave the persisted flag unchanged), -2 = CONFLICTED (the
     *  funding tx is known but invalid, i.e. a stuck send that was re-sent; its outputs
     *  will never exist on-chain), -3 = OTHER_FAMILY (ONE-FAMILY: a DigiDollar output, or an
     *  output of a transaction marked both DigiDollar and DigiAsset). Reads the authoritative
     *  spentOutputs set plus transaction validity, not the asset-UTXO array. */
    external fun outpointSpentState(txHashHex: String, vout: Int): Int

    /** Where the wallet's balance rule put each outpoint ("txidHex|vout", display order), one code
     *  per line in order: 1 in balance (the set the DGB balance sums; SEND-GATE-SET), 2 held (carries DigiAsset units, explicitly or registered),
     *  3 DigiDollar, 4 immature coin generation, 5 not credited (does not pay a derived address),
     *  6 in a pending transaction, 0 spent by a wallet transaction, -1 transaction not held,
     *  -2 transaction held but invalid, -3 line unreadable. Null when no wallet is loaded. See
     *  [app.aroundtheblock.wallet.core.reconcile.WalletOutpointCode]. */
    external fun classifyOutpoints(outpoints: Array<String>): IntArray?

    /** Per "txid|vout", whether a transaction this wallet holds spends that output, whoever's coin it is: 1, 0, or -3
     *  (the line does not read). [classifyOutpoints] cannot say it of another wallet's coin: it answers NOT_HELD, as
     *  the wallet does not hold the transaction the coin came from. Null with no wallet. */
    external fun spentOutpoints(outpoints: Array<String>): IntArray?

    /** How many of the outputs the wallet's balance sums are NOT among [outpoints] ("txidHex|vout"),
     *  and their total satoshis, as [count, sat]: the part of the balance a scan's source did not
     *  report. Lists no outpoint. Null when no wallet is loaded. (SEND-GATE-SET: named for the set
     *  the balance sums, not for what a send may spend.) */
    external fun balanceCoinsNotListed(outpoints: Array<String>): LongArray?

    /** Hold an outpoint OUT of the spendable DGB UTXO set because it carries DigiAsset
     *  units the native tx-local classifier cannot see — chiefly implicit change, the
     *  units a transfer's instructions leave unassigned, which the protocol credits to
     *  the transaction's LAST output. Without this a plain DGB send can select the
     *  output and destroy the asset silently. Idempotent; NOT persistent across process
     *  restart, so registrations are replayed from the local asset rows after the wallet
     *  loads. Returns true if this call newly excluded the outpoint. */
    external fun registerAssetOutpoint(txHashHex: String, vout: Int): Boolean

    /** Injects a node-verified transaction into the wallet. Used by the
     *  chain reconciliation service to repair state when the SPV bloom
     *  scan misses a tx but we see it on-chain. Caller must merkle-proof
     *  verify against trusted headers first. Returns true if the tx was
     *  registered (new + belongs to wallet), false otherwise (dup, bad
     *  parse, unsigned, foreign, or first seen at a height nothing the
     *  wallet holds can check: see [takeUnprovableServerHeight]). */
    external fun registerRawTransaction(
        rawTx: ByteArray,
        blockHeight: Long,
        blockTimestamp: Long
    ): Boolean

    /** The lowest confirmation height a server reported, since the last call, that nothing the wallet
     *  holds can check (below every header it holds, or below the filter chain's start); 0 = none. The
     *  call clears it. A transaction first seen at such a height is not kept: a scan from that height
     *  is what proves it (4.1.3 row 1). */
    external fun takeUnprovableServerHeight(): Long

    /** This install's key for transaction log tags ([app.aroundtheblock.wallet.core.LogTag]); 32 bytes. */
    external fun setLogTagKey(key: ByteArray)

    /** Promote an already-registered, still-unconfirmed wallet tx to its real
     *  confirming height (txid-driven — no raw hex needed). Used by the txid-based
     *  confirmation-reconcile to recover a stuck-"Pending" tx even when the node's
     *  UTXO enumeration never surfaces it (e.g. a 0-value DigiDollar token output).
     *  Re-runs the balance update, releasing a withheld DD/asset credit. Returns
     *  true only if a known, unconfirmed tx was promoted with a confirmed height. */
    external fun confirmTransaction(
        txHashHex: String,
        blockHeight: Long,
        blockTimestamp: Long
    ): Boolean

    // ── Universal Restore — stateless key derivation ──────────────────────────
    //
    // These functions probe arbitrary derivation paths during seed restore
    // (BIP44 DGB, BIP44 wrong-coin, BIP49, legacy m/0H with "Bitcoin seed" or
    // "DigiByte seed" HMAC). They do NOT touch wallet state and are safe to
    // call before a wallet is created. Seeds are zeroed in native memory
    // before the native buffer is released.

    /** Derive the 64-byte BIP39 seed from a mnemonic + optional passphrase.
     *  Caller must `fill(0)` the returned ByteArray when done. */
    external fun mnemonicToSeed(phraseBytes: ByteArray, passphrase: ByteArray?): ByteArray?

    /** What Recover funds hands each of its steps (KOMODO-PHRASE): without a passphrase the BIP39 seed
     *  followed by the 32-byte key Komodo Wallet makes from the phrase itself (96 bytes), with one the
     *  seed alone (64). Takes the place of the seed in [deriveAddresses], [deriveDigiDollarAddresses] and
     *  the recovery signers. The phrase is hashed exactly as given: normalise it first.
     *  Caller must `fill(0)` the returned ByteArray when done. Null when it cannot be derived. */
    external fun recoverySecretFromPhrase(phraseBytes: ByteArray, passphrase: ByteArray?): ByteArray?

    /** Which coin goes in which sweep transaction (the core's BRLegacySweepPlan.h):
     *  `[n, fee of transaction 0 … n-1, then per coin its transaction's number, or -1 when it is left]`.
     *  Null for no coins. Read through `core/recovery/SweepPlan`. */
    external fun legacySweepPlan(amounts: LongArray, feePerKb: Long): LongArray?

    /** Derive external + internal addresses under a hardened path prefix.
     *  Returns external[0..gapExternal-1] followed by internal[0..gapInternal-1].
     *  Empty strings at positions where derivation failed (rare).
     *  [addressFormat]: 0=P2PKH (D-prefix), 1=P2WPKH bech32 (dgb1q...),
     *  2=P2SH-P2WPKH (S-prefix wrapped segwit), 3=P2TR bech32m (dgb1p..., BIP86).
     *
     *  Format 3 exists so recovery can see DigiDollar: a DD token output is an ordinary P2TR
     *  script at m/86'/20'/0'. Until it was added this returned an empty string for every
     *  format-3 position, so those addresses were never derived, never queried, and a wallet
     *  holding DigiDollar reported nothing about it. */
    external fun deriveAddresses(
        seedBytes: ByteArray,
        hmacKey: String,
        prefixPath: IntArray,
        gapExternal: Int,
        gapInternal: Int,
        addressFormat: Int
    ): Array<String>?

    /** Derive a WIF-encoded private key at an arbitrary full path. Used by
     *  the legacy-path sweeper when signing inputs from non-native
     *  derivation addresses. Returns null on bad input. */
    external fun derivePrivateKeyWIF(
        seedBytes: ByteArray,
        hmacKey: String,
        fullPath: IntArray
    ): String?

    /** Build and sign a sweep transaction that moves all listed UTXOs into a
     *  single output to [destAddress]. Used by LegacySweepService after the
     *  Universal Restore scan finds funds on non-native derivation paths.
     *
     *  All arrays must be the same length (one entry per input UTXO).
     *  [prefixPath] is the hardened derivation prefix for the source path;
     *  per-input [chainIndices] and [addressIndices] complete each full path.
     *  [scriptPubKeysHex] is the scriptPubKey of each UTXO (hex-encoded).
     *
     *  Returns the signed tx as a hex string, or null on any failure
     *  (bad parse, sign mismatch, dust threshold, or unsupported script
     *  type). P2PKH, P2WPKH and BIP49 P2SH-P2WPKH inputs are all signed by
     *  the underlying BRTransactionSign (`bip49_sign_kat`). */
    /** Resolve a DigiByte address (legacy D... or bech32 dgb1q...) into its
     *  scriptPubKey bytes. Used by the asset-UTXO refresh path to populate
     *  UtxoEntity.scriptPubKey from listunspent responses that only carry
     *  the address string. Returns null for invalid addresses. */
    external fun addressToScriptPubKey(address: String): ByteArray?

    /** Build, sign, and serialize a DigiAsset transfer transaction from
     *  pre-selected inputs and pre-constructed outputs (including the
     *  DA OP_RETURN). Asset inputs MUST come first in the inputs list —
     *  the DA instruction stream walks inputs in order.
     *
     *  outputAddresses[i] may be the empty string ("") to indicate that
     *  outputScriptsHex[i] is the raw scriptPubKey to use for that output
     *  (e.g. for the OP_RETURN). Otherwise the address is resolved via
     *  BRAddressScriptPubKey and outputScriptsHex[i] is ignored.
     *
     *  ASSET-SIGN-GATE: [approvedToAddress] is the recipient the confirmation showed and
     *  [approvedRecipientSats] the DGB its output carries (the DigiAsset marker); [planFeeSats] is the
     *  fee of the plan being signed and [approvedMaxFeeSats] the fee the confirmation showed. Native
     *  refuses, before signing and again on the signed transaction, unless every input is a wallet or
     *  held-asset coin at the amount the wallet holds, the recipient is paid by exactly one output at
     *  [approvedRecipientSats], every other output pays the wallet or is the one zero-value data
     *  output, the fee is exactly [planFeeSats], and [planFeeSats] is no more than
     *  [approvedMaxFeeSats]. (The plan's fee alone would check the plan against itself; the
     *  approved fee is what bounds it.)
     *
     *  Returns signed tx hex, or null on any failure (invalid address,
     *  hex parse error, signing failure, a refused approval check, etc.). */
    external fun buildAndSignAssetTransferTx(
        inputTxidsHex: Array<String>,
        inputVouts: IntArray,
        inputAmounts: LongArray,
        inputScriptPubKeysHex: Array<String>,
        outputAddresses: Array<String>,
        outputAmounts: LongArray,
        outputScriptsHex: Array<String>,
        approvedToAddress: String,
        approvedRecipientSats: Long,
        planFeeSats: Long,
        approvedMaxFeeSats: Long,
    ): String?

    /**
     * Build and sign a transaction from a FOREIGN seed with caller-specified outputs.
     *
     * [buildAndSignLegacySweep] derives keys from any seed but produces one plain output;
     * [buildAndSignAssetTransferTx] builds DigiAsset outputs but signs with the CURRENT wallet.
     * Moving an asset out of a wallet the user is migrating from needs both, which is this.
     *
     * An empty entry in [outputAddresses] means that output is a raw script taken from
     * [outputScriptsHex] instead — that is how the DigiAsset OP_RETURN marker is passed.
     *
     * THE FEE IS IMPLIED: `sum(amounts) - sum(outputAmounts)`. A caller that omits a change
     * output does not get an error, it burns the remainder. Native refuses a fee below what the
     * transaction's size needs (it would never relay) AND one far above it (value being lost
     * silently), so a missing change output fails loudly instead of costing the user coins.
     *
     * Every input must name a different outpoint (FOREIGN-ASSET-DISTINCT): a list that names one
     * twice is refused before anything is signed and before a coin is claimed.
     *
     * @return signed transaction hex, or null on any refusal — reasons are logged natively.
     */
    external fun buildAndSignForeignAssetTransfer(
        seedBytes: ByteArray,
        hmacKey: String,
        prefixPath: IntArray,
        txidsHex: Array<String>,
        vouts: IntArray,
        amounts: LongArray,
        chainIndices: IntArray,
        addressIndices: IntArray,
        scriptPubKeysHex: Array<String>,
        outputAddresses: Array<String>,
        outputAmounts: LongArray,
        outputScriptsHex: Array<String>,
        feePerKb: Long,
    ): String?

    /**
     * A foreign seed's DigiDollar addresses at m/86'/20'/0', in BOTH encodings.
     *
     * One entry per address: `"<ddAddress>|<taprootOutputKeyHex>|<chain>|<index>"`, external chain
     * first then internal, matching [deriveAddresses].
     *
     * Both forms come back together deliberately. They are the same taproot output key written
     * two ways and each half serves a different step — the "DD…" form is what the backend's
     * DigiDollar endpoint is keyed by, while X(Q) locates the token output inside a transaction
     * and fills the recipient field of a transfer. Deriving them separately would let them drift,
     * and a mismatch means looking up one wallet's dollars while trying to spend another's.
     */
    external fun deriveDigiDollarAddresses(
        seedBytes: ByteArray,
        gapExternal: Int,
        gapInternal: Int,
    ): Array<String>?

    // --- pkg 4.3 ---
    /**
     * Build and sign a DigiDollar TRANSFER from a FOREIGN seed.
     *
     * Separate from [buildAndSignForeignAssetTransfer] for two structural reasons. A DigiDollar
     * token output is zero-value by construction — the cents live in the OP_RETURN, not the
     * satoshi amount — and that signer rejects any input with amount <= 0. And a DD transaction
     * is identified by its nVersion (0x02000770), which the asset builder cannot express.
     *
     * A derivation per fee input on purpose: the dollars sit at m/86'/20'/0' while the DGB paying
     * their fee sits wherever the scan found it, and one transfer's fee may need coins found under
     * two profiles. The DD prefix is fixed internally; fee input `i` carries its own HMAC key
     * ([feeHmacKeys]`[i]`) and prefix ([feePrefixPaths]`[i]`) besides its chain and index. Every
     * fee array has one entry per fee input, or nothing is signed.
     *
     * Moves the WHOLE balance — [cents] is everything the DD inputs hold, so there is no DD
     * change. The fee is at least 0.1 DGB, this wallet's policy (copied from DigiByte Core's
     * DigiDollar builder); below that the transfer is refused here.
     *
     * Before signing (DD-FEE-CEIL) the assembled transfer must name every input outpoint once and
     * pay a fee that is not below the required fee (that floor, or what its size needs at
     * [feePerKb]), not above [approvedMaxFeeSats], and not above three times the required fee
     * whatever was approved. Otherwise nothing is signed and no coin is claimed.
     *
     * @param recipientKeyHex the destination's 32-byte taproot output key, hex. Used verbatim.
     * @param feePerKb the rate the transfer was sized at, satoshis per 1000 bytes: above zero and at
     *   most 1,000,000 (ten times the rate the wallet sizes at), or nothing is signed.
     * @param approvedMaxFeeSats the most the transfer may pay: the fee of the plan being signed.
     * @return signed transaction hex, or null on any refusal — reasons are logged natively.
     */
    external fun buildAndSignForeignDigiDollarTransfer(
        seedBytes: ByteArray,
        ddTxidsHex: Array<String>,
        ddVouts: IntArray,
        ddScriptsHex: Array<String>,
        ddChains: IntArray,
        ddIndices: IntArray,
        feeHmacKeys: Array<String>,
        feePrefixPaths: Array<IntArray>,
        feeTxidsHex: Array<String>,
        feeVouts: IntArray,
        feeAmounts: LongArray,
        feeScriptsHex: Array<String>,
        feeChains: IntArray,
        feeIndices: IntArray,
        recipientKeyHex: String,
        changeAddress: String?,
        changeAmount: Long,
        cents: Long,
        feePerKb: Long,
        approvedMaxFeeSats: Long,
    ): String?
    // --- /pkg 4.3 ---

    /** Build and sign a sweep of the listed outpoints to [destAddress], or null on any refusal. Every
     *  input must name a different outpoint (FOREIGN-ASSET-DISTINCT): a list that names one twice is
     *  refused before anything is signed and before a coin is claimed. */
    external fun buildAndSignLegacySweep(
        seedBytes: ByteArray,
        hmacKey: String,
        prefixPath: IntArray,
        txidsHex: Array<String>,
        vouts: IntArray,
        amounts: LongArray,
        chainIndices: IntArray,
        addressIndices: IntArray,
        scriptPubKeysHex: Array<String>,
        destAddress: String,
        feePerKb: Long,
    ): String?

    /**
     * Test-support: re-parse a serialized tx (hex) and return
     * BRTransactionIsSigned(). Used by the Layer-B signed-tx KAT.
     */
    external fun isRawTransactionSigned(rawTxHex: String): Boolean

    // ---------- BIP 158 sync mode ----------
    // The wallet is CF-only: SyncService always calls setSyncMode(COMPACT_FILTERS_ONLY)
    // before startSync (syncModeFor unconditionally returns COMPACT_FILTERS_ONLY — see
    // CustomNode.kt), and the native pending-mode default (jni_peer.c g_pendingSyncMode)
    // is pinned to COMPACT_FILTERS_ONLY as defense-in-depth in case a call site is ever
    // missed. BLOOM_ONLY/BOTH remain in the enum below for ABI compatibility (native int
    // cast) but are never selected by the wallet.

    /** Sync mode constants — keep in sync with BRSyncMode in BRPeerManager.h */
    object SyncMode {
        const val BLOOM_ONLY = 0            // legacy BIP 37 SPV
        const val COMPACT_FILTERS_ONLY = 1  // BIP 157/158 only
        const val BOTH = 2                  // both paths in parallel
    }

    /** Must be called after the peer manager exists (after wallet load) and
     *  before startSync. Switching modes mid-sync requires a stop+start. */
    external fun setSyncMode(mode: Int)
    external fun getSyncMode(): Int

    /** Current cfheaders chain tip height (0 if no headers received yet).
     *  Used by the watchdog to detect "no BIP158 progress." */
    external fun getCFChainTipHeight(): Int

    // --- pkg 5.2: filter-header corroboration (observe-only) ---
    // Lock-free status mirrors, refreshed with the others (see [isStatusStale]).
    // Neither value drives any behaviour; they are read for logcat / Network Info.

    /** Highest 1000-multiple height above the top compiled filter-header checkpoint
     *  at which a filter peer OTHER than the one supplying our cfheaders returned the
     *  same filter header we hold. 0 = no second-source confirmation yet this session. */
    external fun getCFCorroboratedThrough(): Int

    /** Number of cfcheckpt replies this session that disagreed with our filter-header
     *  chain at some height. Observed and logged only; nothing is rejected on it. */
    external fun getCFCheckptDisagreeCount(): Int

    /** True if the lock-free status mirrors (peer count, block heights, CF tip,
     *  sync mode — read via [getPeerCount], [getLastBlockHeight], etc.) have not
     *  been refreshed within the staleness bound, or never this session. The
     *  value getters always return the last mirrored sample; this is the ONLY
     *  staleness channel (never an in-band sentinel). A frozen sync loop reads
     *  stale here — the intended supervisor signal. Reads are lock-free
     *  (atomic-only), decoupled from PEER_GUARD/teardown. */
    external fun isStatusStale(): Boolean

    /**
     * Who holds the native peer-manager lock and for how long — `"<seconds>s <func>:<line>"`, or
     * null when it is free.
     *
     * Safe to call from a thread already blocked behind that lock: the native side takes NO lock
     * and never dereferences the peer manager, it reads file-static atomics. That is essential,
     * because the intended caller is the keepalive path at the exact moment `keepAlivePeers` is
     * wedged inside JNI — anything that tried to acquire the lock would wedge identically.
     *
     * The release-time `[CF-SLOW]` profiler cannot cover this: it logs on unlock, so a lock that is
     * never released prints nothing. Three device runs showed 40+ minute holds and zero [CF-SLOW].
     */
    external fun lockHolderInfo(): String?

    /** Re-anchor the compact-filter chain at the block floor when cfTip is stuck
     *  below the downloaded chain (legacy deficit). Returns true if re-anchored. */
    external fun reanchorCompactFilterChainAtFloor(): Boolean

    /** Proactively re-issue a full-locator getheaders to all connected peers to
     *  un-stick a FROZEN block-header tip (all other getheaders senders are reactive
     *  — once idle at a stale estimatedHeight, a tip with live-but-silent peers never
     *  advances). Called by the tip-stall watchdog. Returns the peer count sent to.
     *  Benign no-op on a healthy at-tip wallet (peers reply 0 headers). */
    external fun rerequestHeadersFromTip(): Int

    /** Serialize the in-memory filter-header chain. Returns null if no chain
     *  exists yet or sync mode is BLOOM_ONLY. Persist this blob to durable
     *  storage so it can be restored via setCompactFilterChain on next open. */
    external fun getCompactFilterChain(): ByteArray?

    /** Restore a previously persisted filter-header chain. Returns false on
     *  malformed input. Must be called before startSync. */
    external fun setCompactFilterChain(data: ByteArray): Boolean

    /** Ask any connected filter-capable peer for cfilters over an inclusive
     *  height range. Returns number of blocks actually requested (capped at
     *  MAX_CFILTERS_RESULTS = 1000). */
    external fun requestCompactFilters(startHeight: Long, stopHeight: Long): Long

    /** Enable automatic cfilter requesting. Every successful cfheaders batch
     *  triggers a cfilter request for the new range starting at
     *  max(startHeight, lastRequested+1), capped at MAX_CFILTERS_RESULTS.
     *  Pass the wallet's birth height (0 to scan from genesis). */
    external fun enableAutoCompactFilterFetch(startHeight: Long)
    external fun disableAutoCompactFilterFetch()

    /** CF scan-ledger counters: [scannedThrough, outstanding, gaveUp, pending]
     *  (length 4). Phase-1 observe-only. */
    external fun getCfScanLedgerCounts(): LongArray

    /** CF scan-ledger hole ranges as flattened inclusive pairs
     *  [start0,end0,start1,end1,...] (may be empty). Phase-1 observe-only. */
    external fun getCfScanLedgerHoleRanges(): LongArray

    /** Restore a previously persisted CF scan ledger. Returns false on malformed
     *  input OR if called before startSync (the native peer manager must exist). */
    external fun restoreCfScanLedger(data: ByteArray): Boolean

    /** CF scan frontier: lowest height the scan still needs a header retained
     *  for == max(scannedThrough+1, abandonedBelow). This — NOT scannedThrough
     *  alone — is the paced-convoy fetch's fetch frontier. 0 if the peer
     *  manager doesn't exist yet. */
    external fun getLowestNeededHeight(): Long

    /** CF retention hard-floor watermark: heights below this have been
     *  permanently abandoned (too deep to retain) and are never re-requested.
     *  Monotonic. 0 if the peer manager doesn't exist yet. */
    external fun getAbandonedBelow(): Long

    /**
     * The scan ledger's start height — the lowest height it has ever been responsible for.
     *
     * `scannedThrough` is a CONTIGUOUS high-water mark measured from here, so
     * "scannedThrough >= X" only proves X was evaluated when `start <= X`. Concluding a
     * range was covered by a ledger that was re-initialised ABOVE it is the false
     * "all clear" this guards against.
     */
    external fun getScanLedgerStart(): Long

    /**
     * One step of the abandoned-band backfill: retire whatever the resident block headers
     * already allow, then request the next stretch of headers underneath the band. Returns
     * the heights retired by THIS call.
     *
     * Safe to call on every tick and safe to call forever — it re-derives everything from
     * the scan ledger and the block set, so a missed tick, a dropped peer or a process
     * restart costs time, never correctness. Does nothing when there is no abandoned band
     * or no connected peer.
     */
    external fun backfillAbandonedBandStep(): Long

    /** SPAN below the watermark (max(abandonedBelow - start, 0)) — **not** the number of
     *  heights abandoned, and not sound as a measurement. It over-reports (the span includes
     *  heights that were scanned normally, which is why the banner renders a RANGE and never
     *  a count), and it reads ZERO right after the biggest abandonment event, because the
     *  cfheaders floor snap re-Inits the ledger and moves `start` up to the same floor.
     *  Use [getAbandonedHeightsTotal]. 0 if the peer manager doesn't exist yet. */
    external fun getAbandonedCount(): Long

    /** TOTAL heights this session has actually written off, summed from what the native
     *  ledger reports as dropped on each surfacing event. Survives the three mid-session
     *  ledger re-Inits that zero [getAbandonedCount]; resets only for a genuinely new
     *  wallet (fresh / wipe / rescan). This is the number to trust when judging whether a
     *  retention change reduced abandonment. 0 if the peer manager doesn't exist yet. */
    external fun getAbandonedHeightsTotal(): Long

    /** Returns 1 while native retry recovery owns the hole that pins the compact-filter
     *  scan frontier, and 0 otherwise. Recovery retries indefinitely rather than writing
     *  off history, so destructive watchdog actions must remain suppressed while active. */
    external fun getConvoyAbandonmentPending(): Int

    /** Resume cursor reconciliation (paced-convoy fetch, spec Part B1-resume).
     *  enableAutoCompactFilterFetch arms the forward-fetch cursor at
     *  birthHeight-1 BEFORE the persisted CF scan ledger is restored via
     *  restoreCfScanLedger, which can set scannedThrough far above birthHeight.
     *  Call this ONCE, immediately after restoreCfScanLedger, to snap the
     *  cursor up to the restored scan frontier (LowestNeededHeight-1) — else
     *  the next forward fetch re-requests already-scanned history from
     *  birthHeight and drags scannedThrough back down, silently discarding the
     *  persisted progress. Returns the resulting cursor (post-snap), 0 if the
     *  peer manager doesn't exist.
     *
     *  NOT raise-only any more (fix wave C-1): on a resume the native arming clamp
     *  lands on the SAVED-BLOCKS TIP (a resumed manager's in-memory chain is the
     *  checkpoints plus the persisted [savedTip-299 .. savedTip] run, so a deep birth
     *  height cannot resolve), which put both the cursor and autoFetchCFiltersStart ~CF_CONVOY_WINDOW
     *  ABOVE the restored scan frontier and made the next forward fetch start there —
     *  marking ~10,000 never-requested heights scanned, silently. This call now also
     *  lowers them back to the frontier and SURFACES any still-needed history below
     *  the in-memory block floor as abandoned (visible via getAbandonedBelow ->
     *  CfAbandonmentStore banner -> rescan/reconcile), so nothing is ever marked
     *  scanned without being scanned or surfaced. */
    external fun snapAutoFetchThroughToScanFrontier(): Long

    /** Current forward-fetch cursor (autoFetchCFiltersThrough). For before/after
     *  logging around snapAutoFetchThroughToScanFrontier. 0 if the peer manager
     *  doesn't exist yet. */
    external fun getAutoFetchCFiltersThrough(): Long

    /** Native `CF_CONVOY_WINDOW` (BRPeerManager.h): the max the block-header /
     *  cfheader frontier may lead the CF SCAN frontier before the fetch gate
     *  suppresses the tip-racing continuations. Read at runtime rather than mirrored
     *  in Kotlin — a Kotlin copy that drifts LOW makes the watchdogs read "window not
     *  full", drop the tip-frozen conjunct and escalate during a healthy paced
     *  descent. Pure constant reader: valid before the peer manager exists. */
    external fun getConvoyWindow(): Int

    /** Native `CF_CONVOY_REARM_MAX` (BRPeerManager.h): fresh retry cycles the B2 valve
     *  grants a gaveUp hole before it may abandon it. The spec's tuning signal tells
     *  the operator to RAISE this in the C header; read at runtime so the Kotlin
     *  suppression bound (`CF_CONVOY_REARM_MAX + 1`) tracks it instead of releasing
     *  early and escalating the tip-stall watchdog into a still-productive valve.
     *  Pure constant reader: valid before the peer manager exists. */
    external fun getConvoyRearmMax(): Int
}
