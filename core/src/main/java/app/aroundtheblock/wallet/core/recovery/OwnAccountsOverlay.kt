package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.reconcile.WalletOutpointCode
import app.aroundtheblock.wallet.core.wallets.WatchedAccount

/**
 * Recover funds on this wallet's own phrase when the wallet counts account trees as its own
 * (NATIVE-FOREIGN-FAMILIES, design 9.3): what the scan found on the BIP44 DGB or BIP49 DGB path is
 * offered for sweep only where the wallet does not already hold it. What stays is a coin past the
 * window the wallet watches, offered as today.
 *
 * A per-wallet overlay on the scan's answer. [DerivationProfile.BUILT_INS] and the scan, sign and
 * sweep code do not change. A wallet opened with no account trees (`accountBits` 0) gets the
 * answer unchanged, and so does every other path; a foreign phrase never comes here.
 */
object OwnAccountsOverlay {

    /** The wallet holds the output, or a wallet transaction already spent it: never offered. */
    private val KNOWN_TO_WALLET = setOf(
        WalletOutpointCode.SPENT,
        WalletOutpointCode.IN_BALANCE,
        WalletOutpointCode.HELD,
        WalletOutpointCode.DIGIDOLLAR,
        WalletOutpointCode.IMMATURE,
        WalletOutpointCode.PENDING,
    )

    /**
     * The wallet does not count the output: offered.
     *
     * CONFLICTED is here too. It means the wallet holds the transaction that made the output but
     * judges it invalid (`BRWalletTransactionIsValid`: only an unconfirmed transaction can be, e.g.
     * one whose inputs another wallet transaction spends). Such an output is in no balance and no
     * coin selection, and any wallet transaction spending it descends from an invalid one and is
     * invalid itself, so the wallet never selects or counts it. The server reports it unspent on
     * chain, so the wallet's view is the stale one. A sweep of it cannot spend twice anything the
     * wallet counts; at worst the network refuses the sweep, and nothing is lost.
     */
    private val NOT_THE_WALLETS = setOf(
        WalletOutpointCode.NOT_HELD,
        WalletOutpointCode.NOT_CREDITED,
        WalletOutpointCode.CONFLICTED,
    )

    /** `m/44'/20'/0'` and `m/49'/20'/0'`, hardened, as [DerivationProfile.prefixPath] holds them. */
    private val BIP44_DGB = intArrayOf(44 or HARD, 20 or HARD, 0 or HARD)
    private val BIP49_DGB = intArrayOf(49 or HARD, 20 or HARD, 0 or HARD)
    private const val HARD = 0x80000000.toInt()

    /** The account tree whose coins [profile] finds, or null for every other path. */
    fun accountOf(profile: DerivationProfile): WatchedAccount? {
        if (profile.hmacKey != DerivationProfile.HMAC_STANDARD) return null
        return when {
            profile.prefixPath.contentEquals(BIP44_DGB) -> WatchedAccount.COINOMI_BIP44
            profile.prefixPath.contentEquals(BIP49_DGB) -> WatchedAccount.COINOMI_BIP49
            else -> null
        }
    }

    /** Whether the loaded wallet ([accountBits], `NativeBridge.walletAccounts()`) counts [profile]'s tree. */
    fun covers(profile: DerivationProfile, accountBits: Int): Boolean =
        accountOf(profile)?.let { (accountBits and it.bit) != 0 } ?: false

    /**
     * @param done what the own-phrase scan found.
     * @param accountBits the account trees the loaded wallet was opened with (`NativeBridge.walletAccounts()`).
     * @param walletCodes where the wallet's balance rule puts each `txid|vout`, one
     *   [WalletOutpointCode] per line (`NativeBridge.classifyOutpoints`); null when it cannot answer.
     *
     * A path the wallet could not be asked about offers nothing and is reported as not checked
     * ([RecoveryScanService.ProfileResult.reachableBackend] false), as is a path with an output the
     * wallet could not read (UNREADABLE, or a code this build does not know).
     */
    fun apply(
        done: RecoveryScanService.State.Done,
        accountBits: Int,
        walletCodes: (Array<String>) -> IntArray?,
    ): Result {
        if (accountBits == 0) return Result(done, emptyList())
        val beyond = ArrayList<String>()
        val results = done.results.map { r ->
            if (r.utxos.isEmpty() || !covers(r.profile, accountBits)) return@map r
            val lines = r.utxos.map { "${it.txid.lowercase()}|${it.vout}" }.toTypedArray()
            val codes = try {
                walletCodes(lines)
            } catch (e: Exception) {
                null
            }
            if (codes == null || codes.size != lines.size) {
                return@map r.copy(utxos = emptyList(), reachableBackend = false)
            }
            var unsure = false
            val kept = r.utxos.filterIndexed { i, _ ->
                when (codes[i]) {
                    in NOT_THE_WALLETS -> true
                    in KNOWN_TO_WALLET -> false
                    else -> { unsure = true; false }
                }
            }
            if (kept.isNotEmpty()) beyond += r.profile.label
            r.copy(utxos = kept, reachableBackend = r.reachableBackend && !unsure)
        }
        return Result(done.copy(results = results), beyond)
    }

    /**
     * @param done the scan's answer without what the wallet holds.
     * @param beyondWindow labels of the paths the wallet counts on which something it does not hold
     *   was found: further out than the wallet looks.
     */
    data class Result(val done: RecoveryScanService.State.Done, val beyondWindow: List<String>)
}
