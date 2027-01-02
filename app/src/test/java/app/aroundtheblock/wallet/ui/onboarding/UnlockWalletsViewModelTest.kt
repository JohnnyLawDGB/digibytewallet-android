package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.WalletSwitcher
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.security.KeystoreKeyInvalidatedException
import app.aroundtheblock.wallet.core.security.KeystoreUserAuthRequiredException
import app.aroundtheblock.wallet.core.security.PinLayerLockedException
import app.aroundtheblock.wallet.core.security.PinLayerState
import app.aroundtheblock.wallet.core.security.PinLayerWallets
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinVerifyResult
import app.aroundtheblock.wallet.core.wallets.EntryState
import app.aroundtheblock.wallet.core.wallets.WalletEntry
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The unlock screen's decisions, driven: what each answer and each credential does. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnlockWalletsViewModelTest {

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() = Dispatchers.resetMain()

    private val pins = mockk<PinManager>()
    private val wm = mockk<WalletManager>()
    private val wallets = mockk<PinLayerWallets>()
    private val switcher = mockk<WalletSwitcher>()
    private val done = mutableListOf<String>()
    private var awaiting = false
    private var state = PinLayerState.NOT_LAYERED
    private var restore: () -> Boolean = { done += "restore"; true }
    private val working = WalletEntry("a1", "Savings", 2, false, 0L, WalletOrigin.CREATED, 1, EntryState.READY)

    private fun vm(answer: PinVerifyResult = PinVerifyResult.Success, ready: Boolean = false, stored: Boolean = true): UnlockWalletsViewModel {
        every { pins.verifyPin(any()) } returns answer
        every { pins.fingerprintAllowed() } returns true
        every { pins.awaitingFirstPin() } returns awaiting
        every { pins.fingerprintOpenedWallet() } answers { done += "by fingerprint" }
        every { wm.pinLayerState() } returns state
        every { wm.hasSavedWallet() } returns stored
        every { wm.isWalletReady() } returns ready
        every { wm.unlockFromUi() } answers { done += "lift" }
        every { wallets.layerEvery() } answers { done += "layer" }
        every { wallets.othersThan(any()) } returns listOf(PinLayerWallets.Other(working, WalletScope("a1b2c3d4a1b2c3d4", false), needsPhrase = false))
        return UnlockWalletsViewModel(pins, wm, wallets, switcher, mockk(relaxed = true), { restore() }, { WalletScope.legacy(false) }, { "Wallet $it" }, Dispatchers.Unconfined)
    }

    private fun UnlockWalletsViewModel.pin(wipeUnfinished: Boolean = false, lock: suspend () -> Boolean = { error("no prompt is due") }) =
        runBlocking { enterPin("482913", wipeUnfinished, lock) }

    @Test fun `a right PIN opens the wallet, then layers the others`() {
        assertEquals(UnlockStep.ToWallet, vm().pin())
        assertEquals("the other wallets were not layered", listOf("restore", "layer"), done)
    }

    @Test fun `a lost key still opens a wallet that is not sealed under it`() {
        assertEquals(UnlockStep.ToWallet, vm(PinVerifyResult.KeyLost).pin())
        assertEquals("restore", done.first())
    }

    @Test fun `a key step that failed opens nothing and says try again, never restore`() {
        assertEquals(UnlockStep.Say(R.string.pin_key_not_ready), vm(PinVerifyResult.KeyNotReady).pin())
        assertEquals(emptyList<String>(), done)
    }

    @Test fun `a PIN that was not right, or not checked, opens nothing`() {
        val answers = mapOf(
            PinVerifyResult.Wrong(1, null) to UnlockStep.AttemptsLeft(3),
            PinVerifyResult.Wrong(4, 99L) to UnlockStep.CountDown(99L),
            PinVerifyResult.LockedOut(77L) to UnlockStep.CountDown(77L),
            PinVerifyResult.Unavailable to UnlockStep.Say(R.string.pin_check_unavailable),
            PinVerifyResult.ShouldWipe to UnlockStep.RunOwedWipe,
        )
        for ((answer, step) in answers) assertEquals(step, vm(answer).pin())
        assertEquals(emptyList<String>(), done)
    }

    @Test fun `a closed wallet says it needs its phrase and offers the others`() {
        restore = { throw PinLayerLockedException() }
        for (answer in listOf(PinVerifyResult.Success, PinVerifyResult.KeyLost)) {
            val vm = vm(answer)
            assertEquals(UnlockStep.Say(R.string.unlock_pin_layer_locked, ClosedWallet.NEEDS_PHRASE), vm.pin())
            assertEquals("no way to the other wallets", listOf(OtherWalletRow("a1", false, "Savings", false)), vm.others.value)
        }
        assertEquals(emptyList<String>(), done)
    }

    @Test fun `a wallet that does not read offers the others, and not its phrase`() {
        restore = { false }
        assertEquals(UnlockStep.Say(R.string.unlock_err_failed, ClosedWallet.UNREADABLE), vm().pin())
        assertEquals(UnlockStep.Say(R.string.wipe_incomplete), vm().pin(wipeUnfinished = true))
    }

    @Test fun `with no wallet stored a right PIN opens nothing, whatever this process still holds`() {
        assertTrue(vm(ready = true, stored = false).pin() is UnlockStep.Say)
        assertEquals(emptyList<String>(), done)
    }

    @Test fun `a fingerprint lifts the lock over an open wallet and never reads one from disk`() {
        fun by(vm: UnlockWalletsViewModel, has: Boolean = true) = runBlocking { vm.fingerprintAccepted(has) { error("no prompt is due") } }
        assertEquals(UnlockStep.ToWallet, by(vm(ready = true)))
        assertEquals(listOf("lift", "by fingerprint"), done)
        done.clear()
        assertNull(by(vm(ready = false)))
        assertNull(by(vm(ready = true), has = false))
        val cooling = vm(ready = true)
        every { pins.fingerprintAllowed() } returns false
        assertFalse(cooling.mayAct(true))
        assertNull("a cooldown that began under the prompt did not hold", by(cooling))
        assertEquals(emptyList<String>(), done)
        // Gone from memory between the question and the open.
        val gone = vm()
        every { wm.isWalletReady() } returnsMany listOf(true, false, false)
        assertEquals(UnlockStep.Say(R.string.unlock_subtitle), by(gone))
        assertEquals(emptyList<String>(), done)
    }

    @Test fun `a lapsed device lock is asked for once, and the PIN is not checked again`() {
        var asked = 0
        restore = { done += "restore"; if (done.size == 1) throw KeystoreUserAuthRequiredException(RuntimeException()) else true }
        assertEquals(UnlockStep.ToWallet, vm().pin { asked++; true })
        assertEquals(1, asked)
        restore = { throw KeystoreUserAuthRequiredException(RuntimeException()) }
        assertEquals(UnlockStep.Say(R.string.unlock_err_failed), vm().pin { asked++; true })
        assertEquals("the prompt was repeated", 2, asked)
        assertEquals(UnlockStep.Say(R.string.unlock_err_failed), vm().pin { asked++; false })
        verify(exactly = 3) { pins.verifyPin(any()) }
        confirmVerified(pins)
    }

    @Test fun `a removed device lock and any other fault have their own words`() {
        restore = { throw KeystoreKeyInvalidatedException(RuntimeException()) }
        val vm = vm()
        assertEquals(UnlockStep.Say(R.string.unlock_key_gone_others, ClosedWallet.KEY_GONE), vm.pin())
        assertEquals("the text sends the user to another wallet", 1, vm.others.value.size)
        // Told to open another wallet only where there is one.
        val alone = vm()
        every { wallets.othersThan(any()) } returns emptyList()
        assertEquals(UnlockStep.Say(R.string.unlock_key_gone, ClosedWallet.KEY_GONE), alone.pin())
        // A list that cannot be read may hold one: the text that speaks of several.
        every { wallets.othersThan(any()) } throws IllegalStateException("the registry cannot be read")
        assertEquals(UnlockStep.Say(R.string.unlock_key_gone_others, ClosedWallet.KEY_GONE), alone.pin())
        assertEquals(emptyList<OtherWalletRow>(), alone.others.value)
        // Not found, and not proven gone: try again, whatever else is on the phone.
        restore = { throw KeystoreKeyInvalidatedException(RuntimeException(), proven = false) }
        val unsure = vm()
        assertEquals(UnlockStep.Say(R.string.unlock_key_not_found, ClosedWallet.KEY_GONE), unsure.pin())
        assertEquals("no way to the other wallets", 1, unsure.others.value.size)
        restore = { throw OutOfMemoryError() }
        assertEquals(UnlockStep.Say(R.string.unlock_err_failed), vm().pin())
    }

    @Test fun `another wallet is opened on its own network`() {
        every { switcher.open("a1", true) } returns WalletSwitcher.Result.RESTARTING
        every { switcher.open("a2", false) } returns WalletSwitcher.Result.NOT_SAVED
        assertTrue(vm().open(OtherWalletRow("a1", true, "", false)))
        assertFalse(vm().open(OtherWalletRow("a2", false, "", false)))
    }

    @Test fun `before the first PIN a fingerprint opens a plain wallet from disk, and layers nothing`() {
        awaiting = true
        val by = { vm: UnlockWalletsViewModel -> runBlocking { vm.fingerprintAccepted(true) { error("no prompt is due") } } }
        assertEquals(UnlockStep.ToWallet, by(vm()))
        assertEquals(listOf("restore", "by fingerprint"), done)
        done.clear()
        for (closed in PinLayerState.entries - PinLayerState.NOT_LAYERED) {
            state = closed
            assertNull("$closed", by(vm()))
        }
        assertEquals(emptyList<String>(), done)
    }
}
