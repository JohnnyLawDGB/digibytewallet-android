package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.SeedKeyReadiness
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import app.aroundtheblock.wallet.ui.navigation.LOST_PIN_PHRASE_ROUTE
import app.aroundtheblock.wallet.ui.navigation.startDestinationFor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * RESTORE-PIN-FIRST. Invariant: a first-run restore never leaves a seed record on the device without
 * the app PIN; the PIN is stored before the record is written
 * (`docs/superpowers/specs/2026-12-24-restore-pin-first-note.md`, §3).
 *
 * The restore is driven as its two screens drive it, read from their source: Start on the date screen
 * runs the restore only if [RecoveryDateScreen] calls it, and PIN setup runs it after the PIN only if
 * [PinSetupScreen] does. The ViewModel and `OnboardingPin` are the real ones; the device is a fake disk
 * of two slots, the PIN and the seed record. At each point a kill could land ([Disk] snapshots taken
 * inside the flow), the test asserts what is on disk and where the next cold start goes
 * (`startDestinationFor`, with the process mark gone as after any kill). No point may be the lost-PIN
 * state, a record with no PIN.
 *
 * `PinManager.setPin` is internal to core, so the PIN slot is filled when the ViewModel reports that
 * the PIN landed, as `OnboardingKeepsPinTest` does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RestorePinFirstTest {

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val pin = "246813"

    /** What is on the device. */
    data class Disk(val pin: Boolean, val record: Boolean)

    private var pinStored = false
    private var recordStored = false
    private fun disk() = Disk(pinStored, recordStored)

    /** The disk as it stood at each point a kill could land, by the note's row name. */
    private val seen = linkedMapOf<String, Disk>()

    private val walletManager = mockk<WalletManager>(relaxed = true)
    private val pinManager = mockk<PinManager>(relaxed = true)
    private val registry = mockk<WalletRegistry>(relaxed = true)
    private var prompts = 0

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { pinManager.hasPin() } answers { pinStored }
        every { pinManager.storeAvailable } returns true
        every { registry.anyRecordExists() } answers { recordStored }
        // The auth window has lapsed: KS-BIND's one prompt is shown.
        every { walletManager.prepareSeedKeyForNewRecord() } returns SeedKeyReadiness.NEEDS_DEVICE_CREDENTIAL
        every { walletManager.recoverWallet(any(), any(), any(), any()) } answers {
            seen["R3 native restored, record not yet written"] = disk()
            recordStored = true
            seen["R4 record written, before the restore returns"] = disk()
            true
        }
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private val prompt: suspend () -> Unit = {
        prompts++
        seen["R2 seed-key prompt up"] = disk()
    }

    private fun vm(): OnboardingViewModel =
        onboardingViewModel(walletManager, pinManager, mockk<RecoveryScanService>(relaxed = true), registry = registry, pinHeld = false)
            .also { it.setRecoveryMnemonic(phrase) }.answeredOwnPhrase()

    private fun await(start: ((Boolean) -> Unit) -> Unit): Boolean {
        val done = CountDownLatch(1)
        var answer = false
        start { answer = it; done.countDown() }
        assertTrue("no answer", done.await(5, TimeUnit.SECONDS))
        return answer
    }

    private fun source(rel: String) =
        KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/ui/onboarding/$rel").readText())

    /** Whether Start on the date screen writes the wallet (it did before RESTORE-PIN-FIRST). */
    private val startWrites = source("RecoveryDateScreen.kt").calls("viewModel.recoverWallet").isNotEmpty()

    /** Whether PIN setup writes the restored wallet once the PIN has landed. */
    private val pinStepRestores = source("PinSetupScreen.kt").calls("viewModel.recoverWallet").isNotEmpty()

    /** Start Recovery, as the date screen does it. */
    private fun pressStart(vm: OnboardingViewModel) {
        vm.setRecoveryTimestamp(1_704_067_200L)
        if (startWrites) await { vm.recoverWallet(prompt, it) }
    }

    /** The PIN typed twice, as PIN setup does it: the PIN, then (on success) the restore. */
    private fun confirmPin(vm: OnboardingViewModel): Boolean {
        val stored = await { vm.setPin(pin, it) }
        if (stored) pinStoredByFlow()
        seen["R5a PIN stored, before the restore"] = disk()
        if (stored && pinStepRestores) await { vm.recoverWallet(prompt, it) }
        return stored
    }

    private fun pinStoredByFlow() { pinStored = true }

    /** A whole restore, the note's rows recorded on the way. */
    private fun restore(): OnboardingViewModel {
        val vm = vm()
        seen["R1 before Start"] = disk()
        pressStart(vm)
        seen["R1b after Start, before the PIN"] = disk()
        confirmPin(vm)
        seen["R5 the restore has returned"] = disk()
        return vm
    }

    /** Where a cold start after a kill on [d] goes: the process mark died with the process. */
    private fun startAfterKill(d: Disk): String = startDestinationFor(
        if (d.record) WalletState.Locked else WalletState.NoWallet,
        storeAvailable = true,
        anyRecord = d.record,
        markHonoured = { false },
    ) { d.pin }.route

    private fun assertRow(row: String, expected: Disk, route: String) {
        val d = seen[row] ?: error("the flow never reached '$row'; reached: ${seen.keys}")
        assertEquals("$row: on disk", expected, d)
        assertNotEquals("$row: a kill here leaves a record with no PIN", Disk(pin = false, record = true), d)
        assertEquals("$row: the next start", route, startAfterKill(d))
    }

    private val onboarding = onboardingRoute(OnboardingMode.FIRST_RUN)

    // ── one test per row of the note's table (§3) ──────────────────────────────────────────────

    @Test fun `R1 a kill between Start and the PIN leaves nothing, and the next start is onboarding`() {
        restore()
        assertRow("R1 before Start", Disk(pin = false, record = false), onboarding)
        assertRow("R1b after Start, before the PIN", Disk(pin = false, record = false), onboarding)
    }

    @Test fun `R2 the seed-key prompt comes after the PIN, before the record`() {
        restore()
        assertRow("R2 seed-key prompt up", Disk(pin = true, record = false), onboarding)
    }

    @Test fun `R3 a kill in the native restore before the record leaves the PIN only, and onboarding replaces it`() {
        restore()
        assertRow("R3 native restored, record not yet written", Disk(pin = true, record = false), onboarding)
    }

    @Test fun `R4 a kill after the record is written leaves it behind its PIN, and the next start unlocks`() {
        restore()
        assertRow("R4 record written, before the restore returns", Disk(pin = true, record = true), "unlock")
    }

    /** A guard: before this change a real restore set the process mark, so its PIN landed too. */
    @Test fun `R5 a finished restore is a wallet behind its PIN`() {
        restore()
        assertRow("R5 the restore has returned", Disk(pin = true, record = true), "unlock")
        verify(exactly = 1) { walletManager.recoverWallet(phrase, 1_704_067_200L, any(), any()) }
    }

    /** The store's write is core-internal; a PIN step that throws is what PIN setup sees when it did not land. */
    @Test fun `R6 a PIN that does not land writes no record`() {
        val vm = vm()
        pressStart(vm)
        every { registry.anyRecordExists() } throws IllegalStateException("the PIN store write failed")
        assertFalse("the PIN was reported stored", await { vm.setPin(pin, it) })
        every { registry.anyRecordExists() } answers { recordStored }
        assertEquals(Disk(pin = false, record = false), disk())
        assertEquals(onboarding, startAfterKill(disk()))
        verify(exactly = 0) { walletManager.recoverWallet(any(), any(), any(), any()) }
    }

    @Test fun `no point of the restore is the lost-PIN state`() {
        restore()
        for ((row, d) in seen) {
            assertNotEquals("$row starts on the lost-PIN phrase screen", LOST_PIN_PHRASE_ROUTE, startAfterKill(d))
        }
    }

    // ── KS-BIND: still one prompt ─────────────────────────────────────────────────────────────

    @Test fun `a restore shows the seed-key prompt once`() {
        restore()
        assertEquals("KS-BIND's prompt was shown more or less than once", 1, prompts)
    }

    // ── the order, mutated ─────────────────────────────────────────────────────────────────────

    /** The old order, or any new caller: a restore asked for before this flow holds the PIN writes nothing. */
    @Test fun `a restore asked for before the PIN writes nothing and prompts for nothing`() {
        val vm = vm()
        vm.setRecoveryTimestamp(1_704_067_200L)
        assertFalse("a restore went through with no PIN", await { vm.recoverWallet(prompt, it) })
        verify(exactly = 0) { walletManager.recoverWallet(any(), any(), any(), any()) }
        verify(exactly = 0) { walletManager.prepareSeedKeyForNewRecord() }
        assertEquals("the refused restore prompted", 0, prompts)
        assertEquals(Disk(pin = false, record = false), disk())
        assertTrue("the refused restore threw the phrase away", vm.restorePhraseHeld.value)
    }

    /** The same refusal once the app has left the foreground after the PIN: PIN setup asks for it again. */
    @Test fun `a PIN held in an earlier stay in the foreground does not open the restore`() {
        val visits = app.aroundtheblock.wallet.ForegroundVisits()
        val vm = onboardingViewModel(walletManager, pinManager, mockk(relaxed = true), registry = registry, foregroundVisits = visits, pinHeld = false)
            .also { it.setRecoveryMnemonic(phrase) }.answeredOwnPhrase()
        assertTrue(await { vm.setPin(pin, it) })
        pinStoredByFlow()
        visits.left()
        assertFalse(await { vm.recoverWallet(prompt, it) })
        verify(exactly = 0) { walletManager.recoverWallet(any(), any(), any(), any()) }
    }

    /** By name, not only as a call followed by a bracket: a trailing lambda or a reference counts too (F5). */
    @Test fun `the date screen writes nothing and prompts for nothing`() {
        val date = source("RecoveryDateScreen.kt").code
        for (name in listOf("recoverWallet", "createWallet", "seedKeyPromptFor", "prepareSeedKeyThenPrompt")) {
            val found = Regex("""(?<!\w)$name(?!\w)""").findAll(date).map { it.range.first }.toList()
            assertEquals("the date screen names $name (at $found)", emptyList<Int>(), found)
        }
    }

    // ── PIN setup's write is the restore for an entered phrase (F1) ──────────────────────────

    /** [OnboardingViewModel.generateMnemonic], waited for: it generates off the main thread. */
    private fun generated(vm: OnboardingViewModel) {
        vm.generateMnemonic()
        val until = System.currentTimeMillis() + 5_000
        while (vm.uiState.value != OnboardingUiState.MnemonicReady) {
            assertTrue("no phrase was generated", System.currentTimeMillis() < until)
            Thread.sleep(10)
        }
    }

    @Test fun `an entered phrase is written as a restore, a generated one as a create`() {
        val vm = vm()
        assertTrue("an entered phrase is not written as a restore", vm.writesRestore())
        vm.mnemonicGenerator = { phrase }
        generated(vm)
        assertFalse("a generated phrase is written as a restore", vm.writesRestore())
        vm.setRecoveryMnemonic(phrase)
        assertTrue("an entered phrase after a generated one is not written as a restore", vm.writesRestore())
    }

    @Test fun `PIN setup restores exactly when the ViewModel says the phrase was entered`() {
        val screen = source("PinSetupScreen.kt")
        assertTrue(
            "restoring is not bound to the ViewModel's answer",
            Regex("""val\s+restoring\s*=\s*remember\s*\{\s*viewModel\.writesRestore\(\)\s*\}""").containsMatchIn(screen.code),
        )
        assertEquals("restoring is assigned elsewhere", 1, Regex("""(?<!\w)restoring\s*=(?!=)""").findAll(screen.code).count())
        val branch = screen.branchesOn("restoring").singleOrNull() ?: error("PIN setup has no branch on restoring alone")
        val restore = screen.calls("viewModel.recoverWallet").single()
        val create = screen.calls("viewModel.createWallet").single()
        assertTrue("the restore runs outside the restoring branch", restore.range.first in branch)
        assertFalse("the create runs inside the restoring branch", create.range.first in branch)
        val rest = screen.code.substring(branch.last + 1)
        val elseAt = Regex("""^\s*else\s*\{""").find(rest) ?: error("the restoring branch has no else")
        val otherwise = screen.blockAt(branch.last + 1 + elseAt.range.last) ?: error("unbalanced else")
        assertTrue("the create is not the restoring branch's else", create.range.first in otherwise)
    }

    // ── Q4: the create stands behind the PIN too ──────────────────────────────────────────────

    @Test fun `a create asked for before the PIN writes nothing and prompts for nothing`() {
        val vm = vm()
        vm.mnemonicGenerator = { phrase }
        generated(vm)
        assertFalse("a create went through with no PIN", await { vm.createWallet(prompt, it) })
        verify(exactly = 0) { walletManager.createWallet(any(), any()) }
        verify(exactly = 0) { walletManager.prepareSeedKeyForNewRecord() }
        assertEquals(0, prompts)

        assertTrue(await { vm.setPin(pin, it) })
        every { walletManager.createWallet(any(), any()) } returns true
        assertTrue("the create after its PIN was refused", await { vm.createWallet(prompt, it) })
        verify(exactly = 1) { walletManager.createWallet(phrase, any()) }
    }

    @Test fun `the restore clears no PIN`() {
        val vm = source("OnboardingViewModel.kt")
        assertEquals("the restore clears a PIN (it would be the one just set)", emptyList<String>(), vm.calls("onboardingPin.clearStalePin").map { it.text })
    }

    @Test fun `PIN setup runs the restore under the stored-wallet answer, as the create`() {
        val screen = source("PinSetupScreen.kt")
        val restores = screen.calls("viewModel.recoverWallet")
        assertEquals("PIN setup does not run the restore", 1, restores.size)
        val ask = screen.calls("walletManager.pinSetupCreatesWallet").single()
        val guarded = screen.guardedBy(ask) ?: error("scanner is blind: the stored-wallet answer guards nothing")
        assertTrue("the restore runs outside the branch the stored-wallet answer opens", restores.single().range.first in guarded)
    }
}
