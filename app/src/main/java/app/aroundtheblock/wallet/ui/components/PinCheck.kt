package app.aroundtheblock.wallet.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinVerifyResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The one way a screen checks the PIN: off the main thread, for each check runs Argon2id up to four times. */
object PinCheck {
    suspend fun verifyPin(pinManager: PinManager, pin: String): PinVerifyResult = withContext(Dispatchers.Default) {
        try {
            pinManager.verifyPin(pin)
        } catch (e: Exception) {
            android.util.Log.e("PinCheck", "the PIN was not checked (${e.javaClass.simpleName})")
            PinVerifyResult.Unavailable
        }
    }
}

/** One PIN check at a time for a keypad: a tap while one runs starts nothing, so it can count nothing. */
class SinglePinCheck(private val scope: CoroutineScope) {
    var running by mutableStateOf(false)
        private set

    /** Runs [check] unless one is running. True when it was started. Call on the main thread. */
    fun launch(check: suspend () -> Unit): Boolean {
        if (running) return false
        running = true
        scope.launch {
            try { check() } finally { running = false }
        }
        return true
    }
}
