package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.security.LostPinOutcome
import app.aroundtheblock.wallet.core.security.PinLayerWallets
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel
import app.aroundtheblock.wallet.ui.components.LayerNoticeViewModel.Shown
import app.aroundtheblock.wallet.ui.components.newWalletHelps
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
        assertEquals(PhraseStep.Say(R.string.phrase_is_testnet), phraseStep(LostPinOutcome.TestnetPhrase))
        assertEquals(PhraseStep.Say(null, 9L), phraseStep(LostPinOutcome.LockedOut(9L)))
        assertEquals(PhraseStep.KeyLost, phraseStep(LostPinOutcome.KeyLost))
        assertEquals("a key that may be there is said to be gone", PhraseStep.Say(R.string.unlock_key_not_found), phraseStep(LostPinOutcome.KeyNotFound))
    }

    @Test fun `the phrase screen speaks of one wallet only when it is known to be the only one`() {
        val recovery = mockk<app.aroundtheblock.wallet.core.security.LostPinRecovery>()
        val vm = LostPinPhraseViewModel(recovery, mockk(), mockk(), mockk())
        for ((only, said) in listOf(true to KeyGone.ONLY_WALLET, false to KeyGone.OTHERS)) {
            every { recovery.onlyOneWallet() } returns only
            assertEquals(said, runBlocking { vm.keyGone() })
        }
    }

    /** Followed to the letter these erase wallets, so what each one names is held, in English. */
    @Test fun `what is said of a lost key names all that goes, and one not found names no erasing`() {
        val en = { name: String -> everyBody(name).entries.single { "/values/" in it.key }.value }
        for (name in listOf("unlock_key_gone", "unlock_key_gone_others")) {
            for (needed in listOf("clear this app’s storage", "the phrase of each one, and its passphrase if it has one", "payment notes", "contacts")) assertTrue("$name: $needed", needed in en(name))
        }
        everyBody("unlock_key_gone"); everyBody("unlock_key_gone_others")
        for (word in listOf("storage", "erase", "clear", "remove")) assertTrue(word, word !in en("unlock_key_not_found").lowercase())
        for (name in listOf("wallet_not_added_created", "wallet_not_added_restored")) assertTrue("If the wallet is in your list, keep its phrase." in en(name))
    }

    @Test fun `after the PIN the proven wallet is opened, or the unlock screen offers it`() {
        val then = WalletToOpen("w1", true)
        var opened: WalletToOpen? = null
        assertNull("the app goes elsewhere while it restarts", afterPinOnly(then) { opened = it; true })
        assertEquals(then, opened)
        assertEquals("unlock", afterPinOnly(then) { false })
    }

    private fun everyBody(name: String): Map<String, String> = File("src/main/res").listFiles()!!.map { File(it, "strings_wallet.xml") }
        .filter { it.isFile }.associate { f -> f.path to Regex("""<string name="$name">(.*?)</string>""").find(f.readText())!!.groupValues[1] }
        .also { assertEquals(13, it.size) }

    private fun sentences(text: String) = Regex(""".*?[.。।]""").findAll(text).map { it.value.trim() }.toList()

    @Test fun `each door has its own text, and Forgot PIN says what really happens to the other wallets`() {
        val doors = PhraseAsk.entries.map { phraseBody(it, beforeFirstPin = false) }
        assertEquals(PhraseAsk.entries.size, doors.distinct().size)
        assertEquals(R.string.forgot_pin_body, phraseBody(PhraseAsk.FORGOT_PIN, beforeFirstPin = false))
        assertEquals(R.string.forgot_pin_body_before_first_pin, phraseBody(PhraseAsk.FORGOT_PIN, beforeFirstPin = true))
        // The other two doors say the same in either state.
        for (asks in PhraseAsk.entries - PhraseAsk.FORGOT_PIN) assertEquals(phraseBody(asks, false), phraseBody(asks, true))

        val sealed = everyBody("forgot_pin_body"); val plain = everyBody("forgot_pin_body_before_first_pin")
        for ((file, text) in sealed) {
            val s = sentences(text); val p = sentences(plain.getValue(file))
            assertEquals(file, 6, s.size)
            assertEquals("$file: the same up to what happens afterwards, and only one thing then", s.take(4), p.dropLast(1))
            assertTrue("$file: before the first PIN nothing is lost", p.last() !in s)
        }
        assertTrue("A wallet whose phrase you don’t have can’t be opened." in sealed.entries.single { "/values/" in it.key }.value)
        assertTrue("every wallet on this phone opens with the new PIN." in plain.entries.single { "/values/" in it.key }.value)
    }

    @Test fun `the phrase screen asks which of the two holds now`() {
        val recovery = mockk<app.aroundtheblock.wallet.core.security.LostPinRecovery>()
        val vm = LostPinPhraseViewModel(recovery, mockk(), mockk(), mockk())
        for ((before, body) in listOf(true to R.string.forgot_pin_body_before_first_pin, false to R.string.forgot_pin_body)) {
            every { recovery.beforeFirstPin() } returns before
            assertEquals(body, runBlocking { vm.body(PhraseAsk.FORGOT_PIN) })
        }
    }

    private val pins = mockk<PinManager>()
    private val wallets = mockk<PinLayerWallets>(relaxed = true)
    private var owed = false
    private var awaiting = false
    private var cutShort: (() -> WalletOrigin)? = null
    private fun notices(offer: Boolean = false, helps: () -> Boolean = { true }): LayerNoticeViewModel {
        every { pins.layerNoticeOwed() } answers { owed }
        every { pins.layerNoticeAnswered() } answers { owed = false }
        every { pins.awaitingFirstPin() } answers { awaiting }
        return LayerNoticeViewModel(pins, wallets, helps, offer, { cutShort?.invoke() }, { cutShort = null })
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

    @Test fun `View phrase is no answer until the phrase was shown`() {
        owed = true
        val vm = notices()
        vm.at(WALLET_ROUTE, WalletState.Unlocked)
        vm.viewingPhrase()
        assertEquals("the notice covers the way to the phrase", Shown.NOTHING, vm.shown.value)
        assertEquals(Shown.NOTHING, vm.at("settings_security", WalletState.Unlocked))
        assertEquals("cancelled there, it was taken as answered", Shown.NOTICE, vm.at(WALLET_ROUTE, WalletState.Unlocked))
        vm.viewingPhrase()
        pins.layerNoticeAnswered() // the phrase screen showed it
        assertEquals(Shown.NOTHING, vm.at(WALLET_ROUTE, WalletState.Unlocked))
    }

    @Test fun `an add that was cut short is said first, after the next unlock, until it was read`() {
        owed = true
        for ((origin, said) in listOf(WalletOrigin.CREATED to Shown.WALLET_NOT_ADDED, WalletOrigin.RESTORED to Shown.WALLET_NOT_RESTORED)) {
            cutShort = { origin }
            val vm = notices()
            assertEquals(Shown.NOTHING, vm.at("unlock", WalletState.Locked))
            assertEquals(said, vm.at(WALLET_ROUTE, WalletState.Unlocked))
            assertEquals("another process", said, notices().at(WALLET_ROUTE, WalletState.Unlocked))
            runBlocking { vm.notAddedRead() }
            assertEquals("what else is owed was lost", Shown.NOTICE, vm.shown.value)
        }
        cutShort = { error("the registry cannot be read") }
        assertEquals(Shown.NOTICE, notices().at(WALLET_ROUTE, WalletState.Unlocked))
    }

    @Test fun `the PIN is asked for at each unlock by fingerprint, and Not now goes on`() {
        awaiting = true
        val vm = notices()
        repeat(2) {
            assertEquals(Shown.NOTHING, vm.at("unlock", WalletState.Locked))
            assertEquals(Shown.ENTER_PIN_OR_SEND, vm.at(WALLET_ROUTE, WalletState.Unlocked))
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

    @Test fun `a new wallet is offered only when it is decided and would help`() {
        awaiting = true
        fun shown(offer: Boolean, helps: () -> Boolean) = notices(offer, helps).at(WALLET_ROUTE, WalletState.Unlocked)
        assertEquals(Shown.ENTER_PIN_OR_NEW_WALLET, shown(offer = true) { true })
        assertEquals("every slot is used", Shown.ENTER_PIN_OR_SEND, shown(offer = true) { false })
        assertEquals(Shown.ENTER_PIN_OR_SEND, shown(offer = true) { error("the registry cannot be read") })
        assertEquals(Shown.ENTER_PIN_OR_SEND, shown(offer = false) { true })
    }

    @Test fun `a new wallet helps with a free slot, and on testnet only without a mainnet wallet`() {
        val registry = mockk<app.aroundtheblock.wallet.core.wallets.WalletRegistry>()
        for (room in listOf(true, false)) for (mainnet in listOf(true, false)) {
            every { registry.canReserve(any()) } returns room
            every { registry.list(false) } returns if (mainnet) listOf(mockk()) else emptyList()
            assertEquals(room, newWalletHelps(registry, testnet = false))
            assertEquals(room && !mainnet, newWalletHelps(registry, testnet = true))
        }
    }
}
