package app.aroundtheblock.wallet.ui.navigation

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Integration review item 5. Invariant: on the lost-PIN path (a wallet stored, no PIN), a wallet key
 * that is gone (KeystoreKeyInvalidatedException: the device lock was removed) shows the restore
 * message, unlock_device_lock_removed, and never PinSetupScreen, which with the record still stored
 * could only fail with pin_err_wallet.
 */
class LostPinKeyLostGateTest {
    private val src = File("src/main/java/app/aroundtheblock/wallet/ui/navigation/AppNavigation.kt").readText()
    private val pinSetup = src.substringAfter("navArgument(PIN_ONLY_ARG)").substringBefore("composable(PIN_STORE_UNAVAILABLE_ROUTE)")

    @Test fun `an invalidated key on the lost-PIN path sets the key-lost state`() {
        val catchBlock = pinSetup.substringAfter("catch (e: app.aroundtheblock.wallet.core.security.KeystoreKeyInvalidatedException)")
            .substringBefore("lostPinRestorePending.value = false")
        assertTrue("the invalidated-key catch must route to the restore message", catchBlock.contains("keyLost = true"))
    }

    @Test fun `the key-lost state shows the restore message before PinSetupScreen can be reached`() {
        val keyLost = pinSetup.indexOf("if (keyLost)")
        assertTrue("no key-lost branch", keyLost >= 0)
        val branch = pinSetup.substring(keyLost).substringBefore("} else if (restoring)")
        assertTrue("the key-lost branch must show unlock_device_lock_removed", branch.contains("R.string.unlock_device_lock_removed"))
        assertTrue("the key-lost branch must not show PinSetupScreen", !branch.contains("PinSetupScreen("))
        assertTrue("PinSetupScreen comes after the key-lost branch", pinSetup.indexOf("PinSetupScreen(") > keyLost)
    }

    /** LOST-PIN-PHRASE-FIRST: after a phrase matched, a key gone with the device lock still shows the restore message. */
    @Test fun `the phrase screen shows the key-lost message, and no PIN setup, when the key is gone`() {
        val screen = File("src/main/java/app/aroundtheblock/wallet/ui/onboarding/LostPinPhraseScreen.kt").readText()
        assertTrue("KeyLost does not set the key-lost state", Regex("""LostPinOutcome\.KeyLost\s*->\s*keyLost = true""").containsMatchIn(screen))
        val branch = screen.substringAfter("if (keyLost) {").substringBefore("return@Box")
        assertTrue("the key-lost branch must show unlock_device_lock_removed", branch.contains("R.string.unlock_device_lock_removed"))
        assertTrue("the key-lost branch must not navigate", !branch.contains("navigate("))
    }
}
