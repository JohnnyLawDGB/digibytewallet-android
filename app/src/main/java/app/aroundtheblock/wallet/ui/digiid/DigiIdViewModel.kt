package app.aroundtheblock.wallet.ui.digiid

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import app.aroundtheblock.wallet.core.db.dao.DigiIdHistoryDao
import app.aroundtheblock.wallet.core.db.entity.DigiIdHistoryEntity
import app.aroundtheblock.wallet.core.digiid.DigiIdManager
import app.aroundtheblock.wallet.core.digiid.DigiIdSigner
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DigiIdViewModel @Inject constructor(
    private val digiIdManager: DigiIdManager,
    private val historyDao: DigiIdHistoryDao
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

    /** Derives the address [request] would be signed with, off the main thread (DigiIdManager). Signs nothing. */
    fun loadIdentity(request: DigiIdRequest) {
        viewModelScope.launch { _identity.value = digiIdManager.shownIdentity(request) }
    }

    /**
     * Signs in to the site [request] names, with the identity the core chooses for this wallet (DigiIdSigner).
     * [shownAddress] is the address the screen showed: a login that would sign as another posts nothing
     * (question 14). After a failed login the address is derived again, so the screen shows what a second
     * approval would sign as.
     */
    fun authenticate(request: DigiIdRequest, shownAddress: String?) {
        viewModelScope.launch {
            _isLoading.value = true
            _authResult.value = null
            val result = digiIdManager.authenticate(request, shownAddress)
            if (result is DigiIdResult.Error) _identity.value = digiIdManager.shownIdentity(request)
            _authResult.value = result
            _isLoading.value = false
        }
    }

    fun clearResult() {
        _authResult.value = null
    }
}

/**
 * The approval screen's "Signs in as" row. [address] is shown when there is one; [locked] shows the
 * placeholder in its place; [coinomiLine] adds "Coinomi-compatible sign-in is on for this wallet".
 */
internal data class AddressRow(val address: String?, val locked: Boolean, val coinomiLine: Boolean)

/**
 * The one decision the screen draws the row from. Null is no row: a setting that cannot be read or a
 * request the core does not sign has no address, and approving it says why. Before the address has
 * loaded ([shown] null) the row is there and empty, so the screen does not jump.
 */
internal fun addressRowFor(shown: DigiIdSigner.Shown?): AddressRow? = when (shown) {
    null -> AddressRow(address = null, locked = false, coinomiLine = false)
    is DigiIdSigner.Shown.Address -> AddressRow(shown.address, locked = false, coinomiLine = shown.coinomiSignIn)
    DigiIdSigner.Shown.Locked -> AddressRow(address = null, locked = true, coinomiLine = false)
    DigiIdSigner.Shown.Unreadable, DigiIdSigner.Shown.NotSigned -> null
}
