package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.security.LostPinOutcome
import app.aroundtheblock.wallet.core.security.PinLayerWallets
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel
import app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown
import app.aroundtheblock.wallet.ui.navigation.WALLET_ROUTE
import app.aroundtheblock.wallet.ui.navigation.WalletToOpen
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What the phrase screen does with each outcome, where a PIN-only setup goes, and when the notice shows. */
class PhraseFlowTest {

    @Test fun `each outcome leads where it must`() {
        assertEquals(PhraseStep.Go("pin_setup?pinOnly=false"), phraseStep(LostPinOutcome.Opened(pinOnly = false)))
        assertEquals(PhraseStep.Go("pin_setup?pinOnly=true&open=w1:true"), phraseStep(LostPinOutcome.OpenAfterPin("w1", true)))
        assertEquals(PhraseStep.BackToUnlock, phraseStep(LostPinOutcome.Repaired("w1", false)))
        assertEquals(PhraseStep.Say(R.string.lost_pin_mismatch, 9L), phraseStep(LostPinOutcome.WrongPhrase(9L)))
        assertEquals(PhraseStep.Say(R.string.phrase_passphrase_differs), phraseStep(LostPinOutcome.PassphraseDiffers()))
        assertEquals(PhraseStep.Say(R.string.phrase_is_testnet), phraseStep(LostPinOutcome.TestnetPhrase))
        assertEquals(PhraseStep.Say(null, 9L), phraseStep(LostPinOutcome.LockedOut(9L)))
        assertEquals(PhraseStep.KeyLost, phraseStep(LostPinOutcome.KeyLost))
    }

    @Test fun `after the PIN the proven wallet is opened, or the unlock screen offers it`() {
        val then = WalletToOpen("w1", true)
        var opened: WalletToOpen? = null
        assertNull("the app goes elsewhere while it restarts", afterPinOnly(then) { opened = it; true })
        assertEquals(then, opened)
        assertEquals("unlock", afterPinOnly(then) { false })
    }

    @Test fun `each door has its own text, and Forgot PIN says what is lost, in every language`() {
        assertEquals(R.string.forgot_pin_body, phraseBody(PhraseAsk.FORGOT_PIN))
        assertEquals(PhraseAsk.entries.size, PhraseAsk.entries.map(::phraseBody).distinct().size)
        fun body(file: File) = Regex("""<string name="forgot_pin_body">(.*?)</string>""").find(file.readText())!!.groupValues[1]
        val files = File("src/main/res").listFiles()!!.map { File(it, "strings_wallet.xml") }.filter { it.isFile }
        assertEquals(13, files.size)
        assertTrue("can’t be opened with the new PIN." in body(File("src/main/res/values/strings_wallet.xml")))
        // The loss is a sentence of its own, the last: one more than English would have without it.
        for (f in files) assertEquals(f.path, 6, Regex("""[.。।]""").findAll(body(f)).count())
    }

    private val pins = mockk<PinManager>()
    private val wallets = mockk<PinLayerWallets>(relaxed = true)
    private var owed = false
    private var awaiting = false
    private fun notices(): LayerNoticeViewModel {
        every { pins.layerNoticeOwed() } answers { owed }
        every { pins.layerNoticeAnswered() } answers { owed = false }
        every { pins.awaitingFirstPin() } answers { awaiting }
        return LayerNoticeViewModel(pins, wallets)
    }
    private fun LayerNoticeViewModel.at(route: String?, state: WalletState): Shown = runBlocking { arrivedAt(route, state); shown.value }

    @Test fun `the notice shows on the wallet screen of an unlocked wallet until it is answered`() {
        owed = true
        val vm = notices()
        for ((route, state) in listOf("unlock" to WalletState.Locked, WALLET_ROUTE to WalletState.Locked, "send" to WalletState.Unlocked)) {
            assertEquals(Shown.NOTHING, vm.at(route, state))
        }
        assertEquals(Shown.NOTICE, vm.at(WALLET_ROUTE, WalletState.Unlocked))
        assertEquals("a stop before the answer lost it", Shown.NOTICE, notices().at(WALLET_ROUTE, WalletState.Unlocked))
        vm.answered()
        assertEquals(Shown.NOTHING, vm.shown.value)
        assertEquals(Shown.NOTHING, vm.at(WALLET_ROUTE, WalletState.Unlocked))
    }

    @Test fun `the PIN is asked for at each unlock by fingerprint, and Not now goes on`() {
        awaiting = true
        val vm = notices()
        repeat(2) {
            assertEquals(Shown.NOTHING, vm.at("unlock", WalletState.Locked))
            assertEquals(Shown.ENTER_PIN, vm.at(WALLET_ROUTE, WalletState.Unlocked))
            vm.notNow()
            assertEquals(Shown.NOTHING, vm.shown.value)
            assertEquals("asked again within one unlock", Shown.NOTHING, vm.at(WALLET_ROUTE, WalletState.Unlocked))
        }
        vm.at("unlock", WalletState.Locked); vm.at(WALLET_ROUTE, WalletState.Unlocked)
        awaiting = false; owed = true // the PIN made the key
        runBlocking { vm.pinEntered() }
        verify(exactly = 1) { wallets.layerEvery() }
        assertEquals(Shown.NOTICE, vm.shown.value)
    }
}
