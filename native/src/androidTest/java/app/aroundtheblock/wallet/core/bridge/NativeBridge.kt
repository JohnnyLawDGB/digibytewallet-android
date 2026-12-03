package app.aroundtheblock.wallet.core.bridge

/**
 * Test-only copy of NativeBridge for instrumented tests in the native module.
 * The canonical version lives in core/src/main/java/app/aroundtheblock/wallet/core/bridge/.
 */
object NativeBridge {
    init { System.loadLibrary("core-lib") }

    external fun setNetwork(isTestnet: Boolean)
    external fun generateMnemonic(entropyBits: Int): String?
    external fun lockSession()
    /** Get a receive address. format: 0=legacy(D), 1=p2sh-segwit(S), 2=bech32/P2WPKH(dgb1q),
     *  3=Taproot/P2TR(dgb1p) — BIP86 (m/86'/20'/0'). */
    external fun getReceiveAddress(index: Int, format: Int): String?
    external fun getDigiDollarReceiveAddress(): String?
    external fun getChangeAddress(index: Int, format: Int): String?
    external fun getBalance(): Long
    external fun getDigiDollarBalance(): Long
    external fun createTransaction(toAddress: String, amountSatoshis: Long, feePerKb: Long): ByteArray?
    external fun signTransaction(unsignedTx: ByteArray): ByteArray?
    external fun publishTransaction(signedTx: ByteArray): String?
    external fun sendApprovedDigiDollar(
        tdAddress: String, cents: Long, approvedFeeSats: Long, stem: Boolean, stemmedOut: IntArray,
    ): String?
    external fun isValidDigiDollarAddress(addr: String): Boolean
    external fun getEstimatedFee(priority: Int): Long
    external fun setSocksProxy(host: String, port: Int)
    external fun clearSocksProxy()
    external fun startSync()
    external fun stopSync()
    external fun rescan()
    external fun isStatusStale(): Boolean
    external fun getPeerCount(): Int
    external fun getEstimatedBlockHeight(): Long
    external fun getLastBlockHeight(): Long
    external fun setCallbackHandler(handler: NativeCallback)
    external fun isValidAddress(address: String): Boolean
    external fun isAssetTransaction(rawTx: ByteArray): Boolean
    external fun getTransactionCount(): Int
    external fun getTransactionDetails(): String
    external fun loadSavedBlocks(data: ByteArray): Int
    external fun loadSavedPeers(data: ByteArray): Int
    external fun getSerializedTransactions(): ByteArray?
    external fun loadSerializedTransactions(data: ByteArray): Int
    /** Signatures must match the production declaration (phrase + passphrase ByteArray?) or the
     *  JNI lookup fails with UnsatisfiedLinkError — the same silent drift noted on mnemonicToSeed. */
    external fun createWalletFromBytes(phraseBytes: ByteArray, passphrase: ByteArray?): Boolean
    external fun recoverWalletFromBytes(phraseBytes: ByteArray, creationTimestamp: Long, passphrase: ByteArray?, accounts: Int): Boolean
    /** The restore of a stored wallet: the only call that builds a wallet from loadSerializedTransactions' records. */
    external fun restoreWalletFromBytes(phraseBytes: ByteArray, creationTimestamp: Long, passphrase: ByteArray?, accounts: Int): Boolean
    external fun walletAccounts(): Int
    external fun accountsBalance(): Long
    external fun getWalletBirthCheckpointHeight(): Long
    external fun isWalletLoaded(): Boolean
    external fun dumpAllAddresses(): String
    external fun walletContainsAddress(address: String): Boolean
    external fun registerRawTransaction(rawTx: ByteArray, blockHeight: Long, blockTimestamp: Long): Boolean
    /** NOTE: `passphrase` is a ByteArray, matching the production declaration. It was left as
     *  String? here through the v4.0.67 passphrase refactor, which made the JNI signature stop
     *  matching the C — every instrumented test touching it would have thrown
     *  UnsatisfiedLinkError. Nothing caught it because androidTest has no CI runner. */
    external fun mnemonicToSeed(phraseBytes: ByteArray, passphrase: ByteArray?): ByteArray?
    external fun deriveAddresses(seedBytes: ByteArray, hmacKey: String, prefixPath: IntArray, gapExternal: Int, gapInternal: Int, addressFormat: Int): Array<String>?
    external fun derivePrivateKeyWIF(seedBytes: ByteArray, hmacKey: String, fullPath: IntArray): String?
    external fun addressToScriptPubKey(address: String): ByteArray?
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
    external fun getRawTransactionOutputs(rawTx: ByteArray): Array<String>?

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

    external fun isRawTransactionSigned(rawTxHex: String): Boolean
}
