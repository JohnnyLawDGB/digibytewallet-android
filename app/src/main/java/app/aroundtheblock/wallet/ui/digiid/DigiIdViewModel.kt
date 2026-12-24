package app.aroundtheblock.wallet.ui.digiid

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.db.dao.DigiIdHistoryDao
import app.aroundtheblock.wallet.core.db.entity.DigiIdHistoryEntity
import app.aroundtheblock.wallet.core.digiid.DigiIdManager
import app.aroundtheblock.wallet.core.digiid.DigiIdSigner
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DigiIdViewModel @Inject constructor(
    private val digiIdManager: DigiIdManager,
    private val historyDao: DigiIdHistoryDao,
    walletManager: WalletManager,
) : ViewModel() {

    /** Live-updating list of past Digi-ID logins, newest first. */
    val history: StateFlow<List<DigiIdHistoryEntity>> = historyDao.getHistory()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _authResult = MutableStateFlow<DigiIdResult?>(null)
    val authResult: StateFlow<DigiIdResult?> = _authResult.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _identity = MutableStateFlow<DigiIdSigner.Shown?>(null)

    /**
     * The identity a login to the request on screen would be signed with: its address, and whether
     * Coinomi-compatible sign-in is on (U3). Null until [loadIdentity] has answered.
     */
    val identity: StateFlow<DigiIdSigner.Shown?> = _identity.asStateFlow()

    /** The request on screen: the one [identity] is about, and is asked about again when the wallet changes. */
    private var shownRequest: DigiIdRequest? = null

    /** The read of [identity] under way, if any. Main thread only, as every caller of [loadIdentity] is. */
    private var identityLoad: Job? = null

    init {
        // A row that loaded with no address (the wallet could give none yet) must not stay that way once
        // the wallet opens: with no address shown there is nothing to approve. The first value is the
        // state at construction, before any request is on screen.
        viewModelScope.launch {
            walletManager.walletState.drop(1).collect { shownRequest?.let { loadIdentity(it) } }
        }
    }

    /**
     * Derives the address [request] would be signed with, off the main thread (DigiIdManager). Signs nothing.
     * The screen calls it when it appears and on every resume. The value on screen stays until the new one
     * arrives.
     *
     * Only the newest read may answer: a resume and a wallet state change can ask at the same moment, and
     * an earlier read that finishes last must not put its older answer back. The earlier one is cancelled,
     * so it never reaches the assignment.
     */
    fun loadIdentity(request: DigiIdRequest) {
        shownRequest = request
        identityLoad?.cancel()
        identityLoad = viewModelScope.launch { _identity.value = digiIdManager.shownIdentity(request) }
    }

    /**
     * Signs in to the site [request] names, with the identity the core chooses for this wallet (DigiIdSigner).
     * [shownAddress] is the address the screen showed ([approvableAddressFor]): a login that would sign as
     * another posts nothing (question 14). After a failed login the address is derived again, so the screen shows what a second
     * approval would sign as.
     *
     * [onUsedUp] runs when the site has taken or refused the request ([requestIsUsedUp]). It is called from
     * here and not from the screen, which draws nothing while the user is in the browser.
     */
    fun authenticate(request: DigiIdRequest, shownAddress: String, onUsedUp: () -> Unit) {
        viewModelScope.launch {
            _isLoading.value = true
            _authResult.value = null
            val result = digiIdManager.authenticate(request, shownAddress)
            if (requestIsUsedUp(result)) onUsedUp()
            if (result is DigiIdResult.Error) loadIdentity(request)
            _authResult.value = result
            _isLoading.value = false
        }
    }

    fun clearResult() {
        _authResult.value = null
    }
}

/**
 * The approval screen's "Signs in as" row. [address] is shown when there is one; [placeholder] shows
 * "Unlock the wallet to see the address" in its place (no address can be derived now: locked, not
 * initialised, or a failed derivation); [coinomiLine] adds "Coinomi-compatible sign-in is on for this wallet".
 */
internal data class AddressRow(val address: String?, val placeholder: Boolean, val coinomiLine: Boolean)

/**
 * The one decision the screen draws the row from. Null is no row: a setting that cannot be read or a
 * request the core does not sign has no address, and approving it says why. Before the address has
 * loaded ([shown] null) the row is there and empty, so the screen does not jump.
 * [DigiIdSigner.Shown.NoAddress] is "no address can be derived now", which the placeholder's text calls
 * locked: it is also what a wallet that is not initialised, or a derivation that failed, answers.
 */
internal fun addressRowFor(shown: DigiIdSigner.Shown?): AddressRow? = when (shown) {
    null -> AddressRow(address = null, placeholder = false, coinomiLine = false)
    is DigiIdSigner.Shown.Address -> AddressRow(shown.address, placeholder = false, coinomiLine = shown.coinomiSignIn)
    DigiIdSigner.Shown.NoAddress -> AddressRow(address = null, placeholder = true, coinomiLine = false)
    DigiIdSigner.Shown.Unreadable, DigiIdSigner.Shown.NotSigned -> null
}

/** The title over a failed login: what happened, as far as [code] ([DigiIdResult.Error.code]) says. */
@StringRes
internal fun failureTitleFor(code: Int): Int = when (code) {
    DigiIdResult.Error.SERVICE_UNAVAILABLE -> R.string.signin_unavailable_title
    DigiIdResult.Error.DIGISCOPE_REFUSED, DigiIdResult.Error.UNAUTHORIZED, DigiIdResult.Error.FORBIDDEN -> R.string.signin_refused_title
    else -> R.string.did_failed
}

/**
 * Whether the site has decided on this request, so that approving it again can only fail: a 401 or a 403,
 * DigiScope's included. The result screen then closes. Every other failure goes back to the approval:
 * nothing was posted (codes 1 to 3), no answer came, or the answer was not a decision on this login.
 */
internal fun requestIsUsedUp(code: Int): Boolean = when (code) {
    DigiIdResult.Error.DIGISCOPE_REFUSED, DigiIdResult.Error.UNAUTHORIZED, DigiIdResult.Error.FORBIDDEN -> true
    else -> false
}

/** Whether [result] leaves nothing to approve again: the login succeeded, or the site refused it. */
internal fun requestIsUsedUp(result: DigiIdResult): Boolean = when (result) {
    is DigiIdResult.Success -> true
    is DigiIdResult.Error -> requestIsUsedUp(result.code)
}

/**
 * The approval's two decisions in one value: Approve may be pressed exactly when this is not null, and
 * the approval carries exactly this address. Only an address that is on the screen can be approved; while
 * it is loading, when the wallet can give none, when the setting cannot be read and when the core does
 * not sign the request, there is nothing to approve (fail closed, review of #346).
 */
internal fun approvableAddressFor(shown: DigiIdSigner.Shown?): String? = (shown as? DigiIdSigner.Shown.Address)?.address
