package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.security.LostPinOutcome
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel
import app.aroundtheblock.wallet.ui.navigation.WALLET_ROUTE
import app.aroundtheblock.wallet.ui.navigation.WalletToOpen
import io.mockk.every
import io.mockk.mockk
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
        assertEquals(PhraseStep.BackToUnlock(accepted = true), phraseStep(LostPinOutcome.Repaired("w1", false)))
        assertEquals("the owed wipe is left waiting", PhraseStep.BackToUnlock(accepted = false), phraseStep(LostPinOutcome.WipeOwed))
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
        assertTrue("can’t be opened again." in body(File("src/main/res/values/strings_wallet.xml")))
        // The loss is a sentence of its own, the last: one more than English would have without it.
        for (f in files) assertEquals(f.path, 6, Regex("""[.。।]""").findAll(body(f)).count())
    }

    @Test fun `the notice shows on the wallet screen of an unlocked wallet until it is answered`() {
        var owed = true
        val pins = mockk<PinManager>()
        every { pins.layerNoticeOwed() } answers { owed }
        every { pins.layerNoticeAnswered() } answers { owed = false }
        val vm = LayerNoticeViewModel(pins)
        fun at(route: String?, state: WalletState): Boolean = runBlocking { vm.arrivedAt(route, state); vm.shown.value }
        assertFalse(at("unlock", WalletState.Locked))
        assertFalse(at(WALLET_ROUTE, WalletState.Locked))
        assertFalse(at("send", WalletState.Unlocked))
        assertTrue(at(WALLET_ROUTE, WalletState.Unlocked))
        assertTrue("a stop before the answer lost it", runBlocking { LayerNoticeViewModel(pins).run { arrivedAt(WALLET_ROUTE, WalletState.Unlocked); shown.value } })
        vm.answered()
        assertFalse(vm.shown.value)
        assertFalse(at(WALLET_ROUTE, WalletState.Unlocked))
    }
}
