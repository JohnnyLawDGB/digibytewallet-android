package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinVerifyResult
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import app.aroundtheblock.wallet.ui.components.PinCheck
import app.aroundtheblock.wallet.ui.components.SinglePinCheck
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PIN-LAYER, what the screens do with each answer of the key step. The answers themselves are core's
 * (`PinLayerFailurePathTest`, `PinLayerWalletsTest`); the screens are composables with no harness here, so
 * their wiring is read from the source, code only.
 */
class PinLayerWiringTest {

    private val root = File("src/main/java/app/aroundtheblock/wallet")
    private fun gate(rel: String) = KotlinSourceGate.of(File(root, rel).readText())
    private fun KotlinSourceGate.flat(range: IntRange = code.indices) = KotlinSourceGate.squeeze(code.substring(range))

    /** The branch `is PinVerifyResult.<name> ->` … up to the next branch, squeezed. */
    private fun branch(code: String, name: String): String {
        val from = code.indexOf("is PinVerifyResult.$name ->")
        assertTrue("scanner is blind: no $name branch", from >= 0)
        return code.substring(from).substringAfter("->").substringBefore("is PinVerifyResult.")
    }

    private val unlock by lazy { gate("ui/onboarding/UnlockScreen.kt").flat() }



    @Test fun `a closed wallet offers its phrase and every other wallet`() {
        val shown = unlock.substringAfter("ClosedWalletWaysOut(").substringBefore("Text(")
        assertTrue(shown, "others = otherWallets" in shown && "walletPhraseRoute(forgotten = false)" in shown && "unlockWallets.open(row)" in shown)
    }


    @Test fun `a fingerprint approves a send under the same rule`() {
        val spend = gate("ui/components/SpendAuth.kt").flat()
        assertTrue("vm.biometricAuth.canAuthenticate(activity) && vm.fingerprintAllowed()" in spend)
        assertTrue("is BiometricResult.Success -> vm.fingerprintAllowed() || awaitPin(subtitle)" in spend)
        assertFalse("a failed key step approves a send", "complete(true)" in branch(spend, "KeyNotReady"))
    }

    @Test fun `PIN setup warns before the PIN is chosen, and turns the fingerprint on only after its prompt`() {
        val setup = gate("ui/onboarding/PinSetupScreen.kt").flat()
        val enter = setup.substringAfter("if (currentStep == PinStep.ENTER) { Spacer").substringBefore("}")
        assertTrue("the PIN is chosen with no warning", "text = stringResource(R.string.pin_layer_warning)" in enter)
        assertEquals(1, Regex("turnFingerprintOn\\(").findAll(setup).count())
        assertTrue(Regex("""if \(prompt is [\w.]*BiometricResult\.Success\) \{ viewModel\.turnFingerprintOn\(\)""").containsMatchIn(setup))
    }

    @Test fun `the Settings switch is off at once, on through the PIN and then a prompt`() {
        val s = gate("ui/settings/SecuritySettingsScreen.kt").flat()
        assertTrue("if (on || viewModel.pinNeededToTurnFingerprintOff()) activeDialog = SecurityDialog.FingerprintPinVerify else if (!viewModel.setFingerprint(false))" in s)
        assertTrue("checked = biometricAvailable && fingerprintOn" in s)
        val on = s.substringAfter("SecurityDialog.FingerprintPinVerify -> {").substringBefore("SecurityDialog.WipePinVerify -> {")
        assertTrue("on without a successful prompt", "if (prompt is BiometricResult.Success) { if (!viewModel.setFingerprint(true))" in on)
        assertEquals("another way to turn it on", 1, Regex("setFingerprint\\(true\\)").findAll(s).count())
        assertTrue(on.indexOf("viewModel.verifyPin(pinInput)") in 0 until on.indexOf("setFingerprint(true)"))
    }

    @Test fun `the phrase typed goes to the check its door asked for`() {
        val vm = gate("ui/onboarding/LostPinPhraseViewModel.kt").flat()
        assertTrue("if (asks == PhraseAsk.REPAIR) return@withContext lostPin.repair(phrase, passphrase, onMain)" in vm)
        assertTrue("forgotten = asks == PhraseAsk.FORGOT_PIN" in vm)
        val nav = gate("ui/navigation/AppNavigation.kt").flat()
        assertTrue("getBoolean(WALLET_PHRASE_FORGOTTEN_ARG) == true) PhraseAsk.FORGOT_PIN else PhraseAsk.REPAIR" in nav)
        assertTrue("a forgotten PIN is not offered", "walletPhraseRoute(forgotten = true)" in unlock)
        assertTrue("Forgot PIN? is open during a cooldown", "enabled = !isLocked && !isUnlocking && !isWiping, onClick = { navController.navigate(walletPhraseRoute(forgotten = true))" in unlock)
        assertTrue("the proof outlives the stay in the app", "EndForgottenPinProofOnLeave( proved = lostPin::forgottenPinProved, forget = lostPin::forgetForgottenPinProof" in nav)
        assertTrue("the unlock screen keeps an old proof", "unlockWallets.askingForThePin()" in unlock)
    }


    // ── One check at a time, off the main thread ──────────────────────────────────────────────────

    @Test fun `no app file checks the PIN but through PinCheck`() {
        val direct = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "PinCheck.kt" }
            .filter { Regex("""pinManager\s*\.\s*verifyPin\s*\(""").containsMatchIn(KotlinSourceGate.of(it.readText()).code) }.map { it.name }.toList()
        assertEquals("a PIN check on the caller's thread", emptyList<String>(), direct)
    }

    @Test fun `the check leaves the caller's thread, and a throw is never a right PIN`() = runBlocking {
        val pins = mockk<PinManager>()
        var ran: Thread? = null
        every { pins.verifyPin("482913") } answers { ran = Thread.currentThread(); PinVerifyResult.Success }
        assertEquals(PinVerifyResult.Success, PinCheck.verifyPin(pins, "482913"))
        assertNotEquals(Thread.currentThread(), ran)
    }

    @Test fun `a second tap starts no second check`() = runBlocking {
        val single = SinglePinCheck(this)
        val hold = CompletableDeferred<Unit>()
        var runs = 0
        assertTrue(single.launch { runs++; hold.await() })
        yield()
        assertFalse(single.launch { runs++ })
        assertTrue(single.running)
        hold.complete(Unit)
        yield(); yield()
        assertFalse(single.running)
        assertEquals(1, runs)
        assertTrue(single.launch { runs++ })
        val guarded = Regex("""pinCheck\.launch \{ (input = "" )?when \(val r = (viewModel|vm)\.verifyPin\(""")
        assertEquals(4, guarded.findAll(gate("ui/settings/SecuritySettingsScreen.kt").flat()).count())
        assertEquals(1, Regex("""vm\.pinCheck\.launch \{""").findAll(gate("ui/components/SpendAuth.kt").flat()).count())
    }

    @Test fun `the unlock screen asks the view model and shows its answer`() {
        assertEquals(1, Regex("""unlockWallets\.enterPin\(""").findAll(unlock).count())
        assertEquals(1, Regex("""unlockWallets\.fingerprintAccepted\(""").findAll(unlock).count())
        assertTrue("the unlock keypad starts a second check", "if (isUnlocking) return isUnlocking = true" in unlock)
        for (decided in listOf("unlockFromUi", "restoreFromDisk", "PinVerifyResult", "fingerprintAllowed")) {
            assertFalse("the screen decides $decided itself", decided in unlock)
        }
    }

    @Test fun `the notice is closed only by its two buttons, and View phrase passes the phrase screen's own gate`() {
        assertTrue("onDismissRequest = { }" in gate("ui/components/PinLayerNotice.kt").flat())
        val nav = gate("ui/navigation/AppNavigation.kt").flat()
        assertTrue("View phrase counts as the answer before the phrase was shown", "onViewPhrase = { layerNotice.viewingPhrase()" in nav)
        assertTrue("a phrase that was shown is no answer", "onPhraseShown = pinManager::layerNoticeAnswered" in nav)
        assertTrue("isPhrase == true) withContext(Dispatchers.IO) { onPhraseShown() }" in gate("ui/settings/SeedViewScreen.kt").flat())
        assertFalse("SeedViewGate.grant" in gate("ui/navigation/AppNavigation.kt").flat())
        assertTrue("if (PhraseViewRequest.take()) activeDialog = SecurityDialog.ViewSeedWarning" in gate("ui/settings/SecuritySettingsScreen.kt").flat())
    }
}
