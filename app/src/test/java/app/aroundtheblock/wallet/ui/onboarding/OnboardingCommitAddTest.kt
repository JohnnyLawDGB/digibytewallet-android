package app.aroundtheblock.wallet.ui.onboarding

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.SeedKeyReadiness
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.AddResult
import app.aroundtheblock.wallet.core.wallets.EntryState
import app.aroundtheblock.wallet.core.wallets.WalletEntry
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletProvisioner
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * [OnboardingViewModel.commitAdd], run for real over a mocked [WalletProvisioner]: a reservation that
 * gets no answer from the add (a throw, or the ViewModel cleared while the seed-key prompt is up) is
 * given back; the cap is reported; the passphrase is zeroed whatever the outcome; and a second
 * commit while one runs does nothing. `onCleared()` is reached through [ViewModelStore.clear].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingCommitAddTest {

    private val walletManager = mockk<WalletManager>(relaxed = true)
    private val pinManager = mockk<PinManager>(relaxed = true)
    private val scanService = mockk<RecoveryScanService>(relaxed = true)
    private val provisioner = mockk<WalletProvisioner>(relaxed = true)

    private val escaped: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val entry = WalletEntry("0123456789abcdef", null, 2, false, 1L, WalletOrigin.RESTORED, 1, EntryState.PENDING)

    @Before fun setUp() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> escaped += t }
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(ActiveWallet)
        every { ActiveWallet.scope(any()) } returns WalletScope.legacy(false)
        every { provisioner.abandon(any()) } returns true
    }

    /** Every flow made here. One that was cleared still gives back and notes what it must, on a thread of its own. */
    private val flows = mutableListOf<OnboardingViewModel>()

    @After fun tearDown() {
        // Left running, it would meet the next test's main dispatcher, or none.
        runBlocking { withTimeout(10_000) { flows.forEach { vm -> vm.viewModelScope.coroutineContext.job.children.forEach { it.join() } } } }
        unmockkObject(ActiveWallet)
        Dispatchers.resetMain()
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    }

    private fun addingViewModel(): OnboardingViewModel =
        onboardingViewModel(walletManager, pinManager, scanService, mode = OnboardingMode.ADD, provisioner = provisioner).apply {
            flows += this
            setRecoveryMnemonic(phrase)
            answeredOwnPhrase()
            setPassphrase("correct horse battery staple")
        }

    private fun held(vm: OnboardingViewModel): ByteArray? =
        OnboardingViewModel::class.java.getDeclaredField("_passphrase").apply { isAccessible = true }.get(vm) as ByteArray?

    private fun ByteArray.allZero() = all { it == 0.toByte() }

    /** Starts the commit and waits until it answered or let an exception escape. */
    private fun settle(vm: OnboardingViewModel, prompt: (suspend () -> Unit)? = null): AddResult? {
        val result = AtomicReference<AddResult?>(null)
        val done = CountDownLatch(1)
        vm.commitAdd(prompt) { result.set(it); done.countDown() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (done.count > 0 && escaped.isEmpty() && System.nanoTime() < deadline) done.await(20, TimeUnit.MILLISECONDS)
        return result.get()
    }

    /** A prompt that says it is up, then never answers. */
    private fun hangingPrompt(up: CountDownLatch): suspend () -> Unit = {
        up.countDown()
        CompletableDeferred<Unit>().await()
    }

    @Test fun `an add that throws gives the reservation back`() {
        every { provisioner.prepareSeedKey(false, WalletOrigin.RESTORED) } returns (entry to SeedKeyReadiness.READY)
        every { provisioner.add(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("native")
        val vm = addingViewModel()
        val bytes = held(vm)!!

        assertEquals(AddResult.Failed, settle(vm))

        assertTrue("an exception escaped: $escaped", escaped.isEmpty())
        verify(exactly = 1) { provisioner.abandon(entry.id) }
        assertTrue(bytes.allZero())
        assertNull(held(vm))
    }

    @Test fun `clearing the ViewModel while the prompt is up gives the reservation back`() {
        every { provisioner.prepareSeedKey(false, WalletOrigin.RESTORED) } returns (entry to SeedKeyReadiness.NEEDS_DEVICE_CREDENTIAL)
        val vm = addingViewModel()
        val bytes = held(vm)!!
        val up = CountDownLatch(1)
        vm.commitAdd(hangingPrompt(up)) { }
        assertTrue("the prompt never came up", up.await(5, TimeUnit.SECONDS))

        ViewModelStore().apply { put("onboarding", vm) }.clear()

        verify(timeout = 5_000, exactly = 1) { provisioner.abandon(entry.id) }
        verify(exactly = 0) { provisioner.add(any(), any(), any(), any(), any(), any()) }
        assertTrue(bytes.allZero())
        assertTrue("an exception escaped: $escaped", escaped.isEmpty())
    }

    @Test fun `no room on the network is the cap, with nothing to give back`() {
        every { provisioner.prepareSeedKey(false, WalletOrigin.RESTORED) } returns null
        val vm = addingViewModel()
        val bytes = held(vm)!!

        assertEquals(AddResult.CapReached, settle(vm))

        verify(exactly = 0) { provisioner.add(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { provisioner.abandon(any()) }
        assertTrue(bytes.allZero())
    }

    @Test fun `the passphrase is zeroed after every answer of the add`() {
        val answers = listOf(
            AddResult.Added(entry.copy(state = EntryState.READY)),
            AddResult.Duplicate(entry.copy(id = "legacy", state = EntryState.READY)),
            AddResult.Failed,
        )
        for (answer in answers) {
            every { provisioner.prepareSeedKey(false, WalletOrigin.RESTORED) } returns (entry to SeedKeyReadiness.READY)
            val given = AtomicReference<ByteArray?>(null)
            every { provisioner.add(any(), any(), any(), any(), any(), any()) } answers {
                given.set(arg<ByteArray?>(3))
                answer
            }
            val vm = addingViewModel()
            val bytes = held(vm)!!

            assertEquals(answer, settle(vm))

            assertTrue("$answer: the held passphrase is not zero", bytes.allZero())
            assertTrue("$answer: the add's copy is not zero", given.get()!!.allZero())
            assertNull(held(vm))
        }
        // The add answered each time: its own erase covers what it did not keep.
        verify(exactly = 0) { provisioner.abandon(any()) }
    }

    @Test fun `a second commit while one runs does nothing`() {
        every { provisioner.prepareSeedKey(false, WalletOrigin.RESTORED) } returns (entry to SeedKeyReadiness.NEEDS_DEVICE_CREDENTIAL)
        val vm = addingViewModel()
        val up = CountDownLatch(1)
        vm.commitAdd(hangingPrompt(up)) { }
        assertTrue(up.await(5, TimeUnit.SECONDS))

        vm.commitAdd(null) { }

        verify(exactly = 1) { provisioner.prepareSeedKey(any(), any()) }
        ViewModelStore().apply { put("onboarding", vm) }.clear()
        verify(timeout = 5_000, exactly = 1) { provisioner.abandon(entry.id) }
    }

    // ── PIN-LAYER: an open app is not enough to add a wallet ──────────────────────────────────────

    // ── An add cut short is owed to the user ──────────────────────────────────────────────────────

    private val registry = mockk<WalletRegistry>(relaxed = true)

    /** A flow that creates a wallet, its phrase on the screen; [stateAt] is the app's lock state. */
    private fun creating(): OnboardingViewModel {
        every { registry.find(any()) } returns null
        every { provisioner.prepareSeedKey(any(), any()) } returns (entry.copy(origin = WalletOrigin.CREATED) to SeedKeyReadiness.NEEDS_DEVICE_CREDENTIAL)
        return onboardingViewModel(walletManager, pinManager, scanService, mode = OnboardingMode.ADD, provisioner = provisioner, registry = registry).also {
            flows += it
            every { walletManager.walletState } returns state
            OnboardingViewModel::class.java.getDeclaredField("_mnemonic").apply { isAccessible = true }.set(it, phrase.split(" "))
        }
    }
    private fun ViewModelStore.holding(vm: OnboardingViewModel) = apply { put("onboarding", vm) }
    private val locked = app.aroundtheblock.wallet.core.WalletState.Locked

    @Test fun `an add cut short by a lock is noted, however the prompt ends`() {
        // The prompt never answers: the lock clears the flow.
        val up = CountDownLatch(1)
        val vm = creating()
        vm.commitAdd(hangingPrompt(up)) { }
        assertTrue(up.await(5, TimeUnit.SECONDS))
        state.value = locked
        ViewModelStore().holding(vm).clear()
        verify(timeout = 5_000, exactly = 1) { registry.noteInterruptedAdd(WalletOrigin.CREATED) }
        // It answers, to an app that is locked by then.
        state.value = app.aroundtheblock.wallet.core.WalletState.Unlocked
        assertEquals(AddResult.Failed, settle(creating()) { state.value = locked })
        verify(exactly = 2) { registry.noteInterruptedAdd(WalletOrigin.CREATED) }
        assertTrue("an exception escaped: $escaped", escaped.isEmpty())
    }

    @Test fun `an add whose answer the screen shows, or that landed, is not noted`() {
        every { provisioner.add(any(), any(), any(), any(), any(), any()) } returns AddResult.Failed
        assertEquals(AddResult.Failed, settle(creating()))
        every { provisioner.add(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("native")
        assertEquals(AddResult.Failed, settle(creating()))
        every { provisioner.add(any(), any(), any(), any(), any(), any()) } answers { state.value = locked; AddResult.Added(entry) }
        assertTrue(settle(creating()) is AddResult.Added)
        // Cleared while the add lands: the wallet is there, so nobody is told it is not.
        state.value = app.aroundtheblock.wallet.core.WalletState.Unlocked
        val vm = creating()
        every { registry.find(any()) } returns entry.copy(state = EntryState.READY)
        every { provisioner.add(any(), any(), any(), any(), any(), any()) } answers { throw java.util.concurrent.CancellationException() }
        vm.commitAdd(null) { }
        verify(timeout = 5_000) { registry.find(entry.id) }
        Thread.sleep(50)
        verify(exactly = 0) { registry.noteInterruptedAdd(any()) }
    }

    @Test fun `a lock while the new phrase is on the screen is noted, leaving by hand is not`() {
        ViewModelStore().holding(creating()).clear()
        verify(exactly = 0) { registry.noteInterruptedAdd(any()) }
        val vm = creating()
        state.value = locked
        ViewModelStore().holding(vm).clear()
        verify(exactly = 1) { registry.noteInterruptedAdd(WalletOrigin.CREATED) }
        // A phrase the user brought along is still theirs; nothing was written down for this.
        val restoring = creating().apply { setRecoveryMnemonic(phrase) }
        ViewModelStore().holding(restoring).clear()
        verify(exactly = 1) { registry.noteInterruptedAdd(any()) }
    }

    private val visits = app.aroundtheblock.wallet.ForegroundVisits()
    private val state = kotlinx.coroutines.flow.MutableStateFlow<app.aroundtheblock.wallet.core.WalletState>(app.aroundtheblock.wallet.core.WalletState.Unlocked)

    private fun gated(addByFingerprint: Boolean = true, awaitingFirstPin: () -> Boolean = { false }): OnboardingViewModel {
        every { pinManager.awaitingFirstPin() } answers { awaitingFirstPin() }
        every { walletManager.walletState } returns state
        every { provisioner.prepareSeedKey(any(), any()) } returns (entry to SeedKeyReadiness.READY)
        every { provisioner.add(any(), any(), any(), any(), any(), any()) } returns AddResult.Added(entry)
        return onboardingViewModel(
            walletManager, pinManager, scanService, mode = OnboardingMode.ADD, provisioner = provisioner, pinHeld = false, foregroundVisits = visits, addByFingerprint = addByFingerprint,
        ).apply { flows += this; setRecoveryMnemonic(phrase); answeredOwnPhrase() }
    }

    private fun nothingAdded(vm: OnboardingViewModel) {
        assertEquals(AddResult.Failed, settle(vm))
        verify(exactly = 0) { provisioner.add(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `with nothing entered the PIN is owed and the add writes nothing`() {
        val vm = gated()
        assertTrue(vm.currentPinOwed())
        org.junit.Assert.assertFalse("a fingerprint was offered where only the PIN counts", vm.addTakesFingerprint())
        nothingAdded(vm)
    }

    @Test fun `the PIN is good for this stay in the app only`() {
        val vm = gated()
        vm.onCurrentPinVerified()
        org.junit.Assert.assertFalse(vm.currentPinOwed())
        visits.left()
        assertTrue("the app was left and the PIN is not asked for again", vm.currentPinOwed())
        nothingAdded(vm)
    }

    @Test fun `with the PIN entered the add runs and carries it`() {
        val vm = gated()
        vm.onCurrentPinVerified()
        assertTrue(settle(vm) is AddResult.Added)
        verify(exactly = 1) { provisioner.add(any(), app.aroundtheblock.wallet.core.wallets.AddWalletProof.PIN, any(), any(), any(), any()) }
    }

    @Test fun `a wallet locked while the seed-key prompt was up adds nothing`() {
        val vm = gated()
        every { provisioner.prepareSeedKey(any(), any()) } returns (entry to SeedKeyReadiness.NEEDS_DEVICE_CREDENTIAL)
        vm.onCurrentPinVerified()
        assertEquals(AddResult.Failed, settle(vm) { state.value = app.aroundtheblock.wallet.core.WalletState.Locked })
        verify(exactly = 0) { provisioner.add(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 1) { provisioner.abandon(entry.id) }
    }

    @Test fun `a fingerprint is enough until the PIN is first entered, and not a moment longer`() {
        var awaiting = true
        val vm = gated { awaiting }
        assertTrue(vm.currentPinOwed() && vm.addTakesFingerprint())
        vm.onCurrentPinVerified()
        org.junit.Assert.assertFalse(vm.currentPinOwed())
        awaiting = false // the PIN was entered meanwhile, on another prompt
        assertTrue(vm.currentPinOwed())
        nothingAdded(vm)
    }

    @Test fun `with the fingerprint's way closed the add asks for the PIN alone`() {
        var awaiting = true
        val vm = gated(addByFingerprint = false) { awaiting }
        org.junit.Assert.assertFalse(vm.addTakesFingerprint())
        vm.onCurrentPinVerified() // whatever was accepted, it was not the PIN: that ends the state
        assertTrue(vm.currentPinOwed())
        awaiting = false
        vm.onCurrentPinVerified()
        org.junit.Assert.assertFalse(vm.currentPinOwed())
        assertTrue(settle(vm) is AddResult.Added)
    }

    @Test fun `the prompt names the PIN only where it is the PIN that counts`() {
        var awaiting = true
        val vm = gated { awaiting }
        assertEquals(app.aroundtheblock.wallet.R.string.wallet_add_auth_subtitle, vm.proofAskedFor())
        awaiting = false
        assertEquals(app.aroundtheblock.wallet.R.string.sec_verify_pin_sub, vm.proofAskedFor())
    }
}
