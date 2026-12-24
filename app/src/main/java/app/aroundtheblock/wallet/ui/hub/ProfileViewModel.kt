package app.aroundtheblock.wallet.ui.hub

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.digiscope.DigiScopeProfile
import app.aroundtheblock.wallet.core.digiscope.HubLogin
import app.aroundtheblock.wallet.core.digiscope.ProfileLoad
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed class ProfileState {
    data object Loading : ProfileState()
    data object NotLoggedIn : ProfileState()
    data class NoHandle(val address: String, val tipBalance: Long) : ProfileState()
    data class HasProfile(val profile: DigiScopeProfile) : ProfileState()
    data class Error(val message: String) : ProfileState()

    /** Quick login signed nothing: the wallet is locked, or its Digi-ID setting cannot be read. */
    data object SignRefused : ProfileState()

    /**
     * The server answered 503: sign-in is off there for now. [signedIn] when this phone still holds a
     * session, which a 503 never ends: there is then nothing to sign in to again.
     */
    data class Unavailable(val signedIn: Boolean) : ProfileState()

    /** The server answered the sign-in with 403: most often, this wallet has no DigiScope account. */
    data object LoginRefused : ProfileState()

    /** Quick login did not go through for any other reason. */
    data object LoginFailed : ProfileState()
}

@HiltViewModel
class ProfileViewModel @Inject constructor(
    private val digiScopeClient: DigiScopeClient,
    private val hubWebSocket: app.aroundtheblock.wallet.core.hub.HubWebSocket,
    private val cachedMessageDao: app.aroundtheblock.wallet.core.db.dao.CachedMessageDao,
    private val digiScopeIdentity: app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity,
) : ViewModel() {

    private val _profileState = MutableStateFlow<ProfileState>(ProfileState.Loading)
    val profileState: StateFlow<ProfileState> = _profileState.asStateFlow()

    // Handle registration UI state
    private val _handleInput = MutableStateFlow("")
    val handleInput: StateFlow<String> = _handleInput.asStateFlow()

    private val _handleAvailable = MutableStateFlow<Boolean?>(null)
    val handleAvailable: StateFlow<Boolean?> = _handleAvailable.asStateFlow()

    private val _isCheckingHandle = MutableStateFlow(false)
    val isCheckingHandle: StateFlow<Boolean> = _isCheckingHandle.asStateFlow()

    private val _isRegistering = MutableStateFlow(false)
    val isRegistering: StateFlow<Boolean> = _isRegistering.asStateFlow()

    private val _registrationError = MutableStateFlow<String?>(null)
    val registrationError: StateFlow<String?> = _registrationError.asStateFlow()

    // Handle validation regex: 3-20 chars, alphanumeric + underscore
    private val handleRegex = Regex("^[a-zA-Z0-9_]{3,20}$")

    init {
        loadProfile()
    }

    // ── Quick login (no QR scan) ────────────────────────────────────────

    fun quickLogin() {
        _profileState.value = ProfileState.Loading
        viewModelScope.launch {
            when (digiScopeClient.signIn()) {
                HubLogin.SIGNED_IN -> loadProfile()
                HubLogin.UNAVAILABLE -> _profileState.value = ProfileState.Unavailable(signedIn = digiScopeClient.isLoggedIn())
                HubLogin.REFUSED -> _profileState.value = ProfileState.LoginRefused
                // Nothing could be signed (locked, or the Digi-ID setting unreadable): say that, not "connection".
                HubLogin.FAILED -> _profileState.value =
                    if (digiScopeIdentity.address() == null) ProfileState.SignRefused else ProfileState.LoginFailed
            }
        }
    }

    // ── Profile loading ───────────────────────────────────────────────────

    fun loadProfile() {
        if (!digiScopeClient.isLoggedIn()) {
            _profileState.value = ProfileState.NotLoggedIn
            return
        }

        _profileState.value = ProfileState.Loading
        viewModelScope.launch {
            _profileState.value = when (val answer = digiScopeClient.loadProfile()) {
                is ProfileLoad.Loaded ->
                    if (answer.profile.handle == null) ProfileState.NoHandle(
                        address = answer.profile.address,
                        tipBalance = answer.profile.tipBalance
                    )
                    else ProfileState.HasProfile(answer.profile)
                ProfileLoad.Unavailable -> ProfileState.Unavailable(signedIn = true)
                // If token was cleared by 401, show login screen instead of error
                ProfileLoad.Failed ->
                    if (!digiScopeClient.isLoggedIn()) ProfileState.NotLoggedIn
                    else ProfileState.Error("Failed to load profile. Check your connection.")
            }
        }
    }

    // ── Handle input ──────────────────────────────────────────────────────

    fun onHandleInputChange(value: String) {
        // Only allow valid chars, max 20
        val filtered = value.filter { it.isLetterOrDigit() || it == '_' }.take(20)
        _handleInput.value = filtered
        _handleAvailable.value = null
        _registrationError.value = null
    }

    fun isHandleFormatValid(): Boolean = handleRegex.matches(_handleInput.value)

    // ── Availability check ────────────────────────────────────────────────

    fun checkAvailability() {
        val handle = _handleInput.value
        if (!handleRegex.matches(handle)) {
            _registrationError.value = "Handle must be 3-20 alphanumeric characters or underscores"
            return
        }

        _isCheckingHandle.value = true
        _handleAvailable.value = null
        _registrationError.value = null

        viewModelScope.launch {
            val available = digiScopeClient.checkHandleAvailable(handle)
            _handleAvailable.value = available
            _isCheckingHandle.value = false
            if (!available) {
                _registrationError.value = "\"$handle\" is already taken"
            }
        }
    }

    // ── Handle registration ────────────────────────────────────────────────

    fun registerHandle() {
        val handle = _handleInput.value
        if (!handleRegex.matches(handle)) {
            _registrationError.value = "Handle must be 3-20 alphanumeric characters or underscores"
            return
        }
        if (_handleAvailable.value != true) {
            _registrationError.value = "Please check availability first"
            return
        }

        _isRegistering.value = true
        _registrationError.value = null

        viewModelScope.launch {
            val success = digiScopeClient.registerHandle(handle)
            _isRegistering.value = false
            if (success) {
                // Reload profile to show the new handle
                loadProfile()
            } else {
                _registrationError.value = "Registration failed. Try a different handle."
            }
        }
    }

    // ── Logout / unlink ───────────────────────────────────────────────────

    /**
     * Ends the Hub session on this phone (4.1.2 row 8, N4): the chat socket is closed first, so nothing
     * more is sent or received on it, then the session is forgotten and revoked, and the cached chat
     * messages are deleted. The same order as the wallet wipe (IdentitySessionEraser).
     */
    fun logout() {
        hubWebSocket.disconnect()
        digiScopeClient.logout()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { cachedMessageDao.deleteAll() }
                .onFailure { android.util.Log.w("ProfileViewModel", "chat cache not cleared: ${it.javaClass.simpleName}") }
        }
        _profileState.value = ProfileState.NotLoggedIn
        _handleInput.value = ""
        _handleAvailable.value = null
        _registrationError.value = null
    }

    fun clearRegistrationError() {
        _registrationError.value = null
    }
}
