package app.aroundtheblock.wallet.ui.onboarding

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
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** "This phrase came from another wallet app": what each restore hands to the record, and that no answer goes stale. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingWatchedAccountsTest {

    private val walletManager = mockk<WalletManager>(relaxed = true)
    private val pinManager = mockk<PinManager>(relaxed = true)
    private val scanService = mockk<RecoveryScanService>(relaxed = true)
    private val provisioner = mockk<WalletProvisioner>(relaxed = true)
    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val other = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private val both = WatchedAccount.entries.toSet()
    private val entry = WalletEntry("0123456789abcdef", null, 2, false, 1L, WalletOrigin.RESTORED, 1, EntryState.PENDING)

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(ActiveWallet)
        every { ActiveWallet.scope(any()) } returns WalletScope.legacy(false)
        every { walletManager.recoverWallet(any(), any(), any(), any()) } returns true
        every { provisioner.prepareSeedKey(any(), any()) } returns (entry to SeedKeyReadiness.READY)
        every { provisioner.add(any(), any(), any(), any(), any()) } returns AddResult.Added(entry)
    }

    @After fun tearDown() {
        unmockkObject(ActiveWallet)
        Dispatchers.resetMain()
    }

    private fun vm(mode: OnboardingMode = OnboardingMode.FIRST_RUN) =
        onboardingViewModel(walletManager, pinManager, scanService, mode = mode, provisioner = provisioner)
            .apply { setRecoveryMnemonic(phrase) }

    private fun <T> settle(start: ((T) -> Unit) -> Unit): T {
        val out = AtomicReference<T>()
        val done = CountDownLatch(1)
        start { out.set(it); done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        return out.get()
    }

    @Test fun `a first run hands over the tick and the quarter's date, off by default`() {
        val quarter = recoveryQuarterOptions(recoveryDateOptions.single { it.year == 2021 }, Long.MAX_VALUE)[1].timestamp
        for ((tick, set) in listOf(true to both, false to emptySet())) {
            val vm = vm().apply { setRecoveryAnswer(quarter, tick) }
            assertTrue(settle { vm.recoverWallet(it) })
            verify(exactly = 1) { walletManager.recoverWallet(phrase, quarter, null, WalletIdentityProperties.forRestoredUnasked(set)) }
        }
        val untouched = vm().apply { setRecoveryTimestamp(7L) }
        assertTrue(settle { untouched.recoverWallet(it) })
        verify(exactly = 1) { walletManager.recoverWallet(phrase, 7L, null, WalletIdentityProperties.forRestoredUnasked(emptySet())) }
    }

    @Test fun `an added wallet's record gets the tick`() {
        for ((tick, set) in listOf(true to both, false to emptySet())) {
            val vm = vm(OnboardingMode.ADD).apply { setRecoveryAnswer(9L, tick) }
            settle<AddResult> { vm.commitAdd(null, it) }
            verify(exactly = 1) { provisioner.add(any(), phrase, null, 9L, WalletIdentityProperties.forRestoredUnasked(set)) }
        }
    }

    @Test fun `a new phrase drops the answer, in both modes`() {
        val first = vm().apply { setRecoveryAnswer(9L, true); setRecoveryMnemonic(other) }
        settle<Boolean> { first.recoverWallet(it) }
        verify(exactly = 1) { walletManager.recoverWallet(other, 9L, null, WalletIdentityProperties.forRestoredUnasked(emptySet())) }
        val add = vm(OnboardingMode.ADD).apply { setRecoveryAnswer(9L, true); setRecoveryMnemonic(other) }
        settle<AddResult> { add.commitAdd(null, it) }
        verify(exactly = 1) { provisioner.add(any(), other, null, 9L, WalletIdentityProperties.forRestoredUnasked(emptySet())) }
    }

    @Test fun `pressing Start again replaces the answer, with another year or without the tick`() {
        val vm = vm().apply { setRecoveryAnswer(9L, true); setRecoveryAnswer(11L, false) }
        settle<Boolean> { vm.recoverWallet(it) }
        verify(exactly = 1) { walletManager.recoverWallet(phrase, 11L, null, WalletIdentityProperties.forRestoredUnasked(emptySet())) }
    }

    @Test fun `a created wallet never gets it, whatever was answered`() {
        val vm = vm(OnboardingMode.ADD).apply { setRecoveryAnswer(9L, true) }
        // The flow turned back to a create: its origin says so.
        OnboardingViewModel::class.java.getDeclaredField("_origin").apply { isAccessible = true }.set(vm, WalletOrigin.CREATED)
        settle<AddResult> { vm.commitAdd(null, it) }
        verify(exactly = 1) { provisioner.add(any(), any(), any(), any(), WalletIdentityProperties.forRestoredUnasked(emptySet())) }

        val code = gate("ui/onboarding/OnboardingViewModel.kt").code
        assertTrue(Regex("""_origin = WalletOrigin\.CREATED\s+clearRestoreAnswer\(\)""").containsMatchIn(code))
        assertTrue(code.contains("walletManager.createWallet(phrase, pass)"))
    }

    @Test fun `a failed restore with the tick says what to do, and the answer goes with the phrase`() {
        every { walletManager.recoverWallet(any(), any(), any(), any()) } returns false
        val vm = vm().apply { setRecoveryAnswer(9L, true) }
        assertFalse(settle { vm.recoverWallet(it) })
        assertTrue((vm.uiState.value as OnboardingUiState.Error).otherAppRestore)
        settle<Boolean> { vm.recoverWallet(it) }
        verify(exactly = 1) { walletManager.recoverWallet(any(), any(), any(), WalletIdentityProperties.forRestoredUnasked(both)) }
        assertEquals(OnboardingViewModel.RestoreAnswer(), vm.restoreAnswer.value)

        val plain = vm().apply { setRecoveryAnswer(9L, false) }
        assertFalse(settle { plain.recoverWallet(it) })
        assertFalse((plain.uiState.value as OnboardingUiState.Error).otherAppRestore)
    }

    @Test fun `the date and the tick start empty, survive a refused PIN, and go only with the phrase`() {
        val answer = OnboardingViewModel.RestoreAnswer(RecoveryDateChoice().pressYear(recoveryDateOptions.first()), true)
        val vm = vm()
        assertEquals(OnboardingViewModel.RestoreAnswer(), vm.restoreAnswer.value)
        vm.setRestoreAnswer(answer)
        // A stored PIN guards a wallet and this flow does not hold it: refused, nothing wiped.
        every { pinManager.hasPin() } returns true
        val registry = mockk<app.aroundtheblock.wallet.core.wallets.WalletRegistry>(relaxed = true)
        val guarded = OnboardingViewModel(
            walletManager,
            mockk { every { mustKeepPin() } returns true },
            scanService, androidx.lifecycle.SavedStateHandle(mapOf("mode" to "first_run")),
            provisioner, mockk(relaxed = true), registry, mockk(relaxed = true), mockk(relaxed = true),
            app.aroundtheblock.wallet.ForegroundVisits(),
        ).apply { setRecoveryMnemonic(phrase); setRestoreAnswer(answer); setRecoveryAnswer(9L, true) }
        assertFalse(settle { guarded.recoverWallet(it) })
        verify(exactly = 0) { walletManager.recoverWallet(any(), any(), any(), any()) }
        assertEquals(answer, guarded.restoreAnswer.value)
        assertEquals(phrase, guarded.getMnemonicWords().joinToString(" "))

        assertTrue(settle { vm.recoverWallet(it) })
        assertEquals("the phrase is wiped", OnboardingViewModel.RestoreAnswer(), vm.restoreAnswer.value)
        val changed = vm().apply { setRestoreAnswer(answer); setRecoveryMnemonic(other) }
        assertEquals(OnboardingViewModel.RestoreAnswer(), changed.restoreAnswer.value)
    }

    @Test fun `one restore at a time - a second call gets the first one's answer, and a later phrase can run`() {
        val inside = CountDownLatch(1)
        val go = CountDownLatch(1)
        every { walletManager.recoverWallet(any(), any(), any(), any()) } answers {
            inside.countDown(); go.await(5, TimeUnit.SECONDS); false
        }
        val vm = vm().apply { setRecoveryAnswer(9L, true) }
        val answers = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val done = CountDownLatch(2)
        vm.recoverWallet { answers += it; done.countDown() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        vm.recoverWallet { answers += it; done.countDown() }
        go.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(false, false), answers)
        verify(exactly = 1) { walletManager.recoverWallet(any(), any(), any(), any()) }

        // A retry with nothing left to restore reaches no wallet; a phrase entered again does.
        assertFalse(settle { vm.recoverWallet(it) })
        verify(exactly = 1) { walletManager.recoverWallet(any(), any(), any(), any()) }
        every { walletManager.recoverWallet(any(), any(), any(), any()) } returns true
        vm.setRecoveryMnemonic(phrase)
        vm.setRecoveryAnswer(9L, true)
        assertTrue(settle { vm.recoverWallet(it) })
        // And a tap after the restore that succeeded is told so, with nothing run again.
        assertTrue(settle { vm.recoverWallet(it) })
        verify(exactly = 2) { walletManager.recoverWallet(any(), any(), any(), any()) }
    }

    @Test fun `a restore stuck at a lock prompt whose answer went to a gone screen can be started again, and never twice`() {
        val promptUp = CountDownLatch(1)
        val writing = CountDownLatch(1)
        val go = CountDownLatch(1)
        val writes = java.util.concurrent.atomic.AtomicInteger()
        every { walletManager.recoverWallet(any(), any(), any(), any()) } answers {
            writes.incrementAndGet(); writing.countDown(); go.await(5, TimeUnit.SECONDS); true
        }
        every { walletManager.prepareSeedKeyForNewRecord() } returns SeedKeyReadiness.NEEDS_DEVICE_CREDENTIAL
        val vm = vm().apply { setRecoveryAnswer(9L, true) }
        val old = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        // The gone screen's prompt: it answers late, after Start was pressed again.
        val lateAnswer = kotlinx.coroutines.CompletableDeferred<Unit>()
        vm.recoverWallet(seedKeyPrompt = { promptUp.countDown(); lateAnswer.await() }) { old += it }
        assertTrue(promptUp.await(5, TimeUnit.SECONDS))
        assertEquals(0, writes.get())

        // The screen is recreated and Start is pressed again: the stuck run stops, this one runs.
        val answers = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val done = CountDownLatch(2)
        vm.recoverWallet(seedKeyPrompt = null) { answers += it; done.countDown() }
        assertEquals("the stuck run was not answered", listOf(false), old)
        assertTrue(writing.await(5, TimeUnit.SECONDS))
        lateAnswer.complete(Unit)
        // A third press, same phrase, while this one writes: it joins.
        vm.recoverWallet(seedKeyPrompt = null) { answers += it; done.countDown() }
        go.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)   // room for a run that was not stopped to reach its write
        assertEquals(listOf(true, true), answers)
        assertEquals("a restore was written twice", 1, writes.get())
        assertEquals(listOf(false), old)
    }

    @Test fun `another phrase entered while a restore writes does not join it, and waits`() {
        val writing = CountDownLatch(1)
        val go = CountDownLatch(1)
        every { walletManager.recoverWallet(any(), any(), any(), any()) } answers {
            writing.countDown(); go.await(5, TimeUnit.SECONDS); false
        }
        val vm = vm().apply { setRecoveryAnswer(9L, true) }
        val first = CountDownLatch(1)
        vm.recoverWallet { first.countDown() }
        assertTrue(writing.await(5, TimeUnit.SECONDS))
        // Back to the phrase screen, another phrase, Start again.
        vm.setRecoveryMnemonic(other)
        vm.setRecoveryAnswer(9L, false)
        val refused = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        vm.recoverWallet { refused.set(it) }
        assertEquals("another phrase joined a restore it is not", false, refused.get())
        go.countDown()
        assertTrue(first.await(5, TimeUnit.SECONDS))
        verify(exactly = 0) { walletManager.recoverWallet(other, any(), any(), any()) }
        // Once it has ended the other phrase can run.
        every { walletManager.recoverWallet(any(), any(), any(), any()) } returns true
        vm.setRecoveryMnemonic(other)
        assertTrue(settle { vm.recoverWallet(it) })
        verify(exactly = 1) { walletManager.recoverWallet(other, any(), any(), any()) }
    }

    private fun gate(rel: String) = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet", rel).readText())

    /** A gate: the screen is Compose and does not run on the JVM. */
    @Test fun `the screen shows the answer the ViewModel holds, and hands it over as shown`() {
        val screen = gate("ui/onboarding/RecoveryDateScreen.kt")
        assertTrue(screen.code.contains("val shown by viewModel.restoreAnswer.collectAsStateWithLifecycle()"))
        assertTrue(screen.code.contains("val choice = shown.choice") && screen.code.contains("val fromOtherApp = shown.fromOtherApp"))
        val press = screen.calls("viewModel.setRecoveryAnswer").single()
        assertEquals("fromOtherApp", press.arguments.last())
        assertTrue(press.arguments.first().startsWith("selectedOption?.timestamp"))
        assertTrue(screen.calls("viewModel.setRecoveryTimestamp").isEmpty())
        assertTrue(screen.code.contains("onChange = { viewModel.setRestoreAnswer(shown.copy(fromOtherApp = it)) }"))
        assertTrue(screen.code.contains("viewModel.setRestoreAnswer(shown.copy(choice = it))"))
        assertTrue(screen.code.contains("if (it.otherAppRestore) stringResource(R.string.restore_other_app_failed)"))
        // No created-wallet screen offers it.
        for (rel in listOf("OnboardingScreen", "SeedDisplayScreen", "SeedVerifyScreen", "PinSetupScreen", "PassphraseScreen")) {
            assertFalse(rel, gate("ui/onboarding/$rel.kt").code.contains("restore_other_app"))
        }
    }
}
