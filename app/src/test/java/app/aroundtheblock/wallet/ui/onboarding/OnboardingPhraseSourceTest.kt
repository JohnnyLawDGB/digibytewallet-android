package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind
import app.aroundtheblock.wallet.core.digiid.PhraseSource
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot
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
import io.mockk.clearMocks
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * COINOMI-DIGIID-APP U1, "Where is this phrase from?": the answer decides the identity row a restore
 * hands to the record's writer, in the first run and when adding a wallet; a restore with no answer
 * writes nothing; a created wallet is never asked and never takes a restore's answer.
 *
 * The rows are written out here value for value (the design's table, amended 2026-12-01), not taken
 * from `forRestored`, so a change to that table fails this test too. What the writer does with a row
 * is the core's `SeedRecordIdentityFieldsTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingPhraseSourceTest {

    private val walletManager = mockk<WalletManager>(relaxed = true)
    private val pinManager = mockk<PinManager>(relaxed = true)
    private val scanService = mockk<RecoveryScanService>(relaxed = true)
    private val provisioner = mockk<WalletProvisioner>(relaxed = true)
    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val other = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private val both = setOf(WatchedAccount.COINOMI_BIP44, WatchedAccount.COINOMI_BIP49)
    private val entry = WalletEntry("0123456789abcdef", null, 2, false, 1L, WalletOrigin.RESTORED, 1, EntryState.PENDING)

    private val rows = mapOf(
        PhraseSource.HOLDFAST to WalletIdentityProperties(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED, emptySet()),
        PhraseSource.COINOMI to WalletIdentityProperties(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, both),
        PhraseSource.OTHER_WALLET to WalletIdentityProperties(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED, both),
        PhraseSource.NOT_SURE to WalletIdentityProperties(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED, emptySet()),
    )

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(ActiveWallet)
        every { ActiveWallet.scope(any()) } returns WalletScope.legacy(false)
        every { walletManager.recoverWallet(any(), any(), any(), any()) } returns true
        every { provisioner.prepareSeedKey(any(), any()) } returns (entry to SeedKeyReadiness.READY)
        every { provisioner.add(any(), any(), any(), any(), any(), any()) } returns AddResult.Added(entry)
    }

    @After fun tearDown() {
        unmockkObject(ActiveWallet)
        Dispatchers.resetMain()
    }

    private fun vm(mode: OnboardingMode = OnboardingMode.FIRST_RUN) =
        onboardingViewModel(walletManager, pinManager, scanService, mode = mode, provisioner = provisioner)
            .apply { setRecoveryMnemonic(phrase); setRecoveryTimestamp(9L) }

    private fun <T> settle(start: ((T) -> Unit) -> Unit): T {
        val out = AtomicReference<T>()
        val done = CountDownLatch(1)
        start { out.set(it); done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        return out.get()
    }

    @Test fun `the table has all four answers`() {
        assertEquals(PhraseSource.entries.toSet(), rows.keys)
    }

    @Test fun `a first run hands the writer the row of each answer`() {
        for ((source, row) in rows) {
            val vm = vm().apply { setPhraseSource(source) }
            assertTrue("$source", settle { vm.recoverWallet(it) })
            verify(exactly = 1) { walletManager.recoverWallet(any(), any(), any(), any()) }
            verify(exactly = 1) { walletManager.recoverWallet(phrase, 9L, null, row) }
            // HoldFast and Not sure give one row: each answer is counted on its own.
            clearMocks(walletManager, answers = false)
        }
    }

    @Test fun `a first run with no answer restores nothing, keeps the phrase, and runs once answered`() {
        val vm = vm()
        assertNull(vm.restoreAnswer.value.source)
        assertFalse(settle { vm.recoverWallet(it) })
        verify(exactly = 0) { walletManager.recoverWallet(any(), any(), any(), any()) }
        verify(exactly = 0) { walletManager.prepareSeedKeyForNewRecord() }
        assertTrue(vm.uiState.value is OnboardingUiState.Error)
        assertEquals(phrase, vm.getMnemonicWords().joinToString(" "))

        vm.setPhraseSource(PhraseSource.COINOMI)
        assertTrue(settle { vm.recoverWallet(it) })
        verify(exactly = 1) { walletManager.recoverWallet(phrase, 9L, null, rows.getValue(PhraseSource.COINOMI)) }
    }

    @Test fun `an added wallet's record gets the row of each answer`() {
        for ((source, row) in rows) {
            val vm = vm(OnboardingMode.ADD).apply { setPhraseSource(source) }
            assertTrue("$source", settle<AddResult> { vm.commitAdd(null, it) } is AddResult.Added)
            verify(exactly = 1) { provisioner.add(any(), any(), any(), any(), any(), any()) }
            verify(exactly = 1) { provisioner.add(any(), any(), phrase, null, 9L, row) }
            clearMocks(provisioner, answers = false)
        }
    }

    @Test fun `an added restore with no answer fails with nothing reserved and nothing written`() {
        val vm = vm(OnboardingMode.ADD)
        assertEquals(AddResult.Failed, settle<AddResult> { vm.commitAdd(null, it) })
        verify(exactly = 0) { provisioner.prepareSeedKey(any(), any()) }
        verify(exactly = 0) { provisioner.add(any(), any(), any(), any(), any(), any()) }
        assertTrue("the phrase outlived the failed add", vm.getMnemonicWords().isEmpty())
    }

    /**
     * What tells a created wallet from a restore that was not asked: both would carry the same row,
     * but the create is written with no answer and the restore is refused. And a create never takes
     * the answer a restore left behind.
     */
    @Test fun `a created wallet is written with no answer and never takes a restore's answer`() {
        fun created(answer: PhraseSource?) = vm(OnboardingMode.ADD).apply {
            answer?.let(::setPhraseSource)
            // The flow turned back to a create: its origin says so.
            OnboardingViewModel::class.java.getDeclaredField("_origin").apply { isAccessible = true }.set(this, WalletOrigin.CREATED)
        }
        val unasked = created(null)
        assertTrue(settle<AddResult> { unasked.commitAdd(null, it) } is AddResult.Added)
        val stale = created(PhraseSource.COINOMI)
        assertTrue(settle<AddResult> { stale.commitAdd(null, it) } is AddResult.Added)
        verify(exactly = 2) { provisioner.add(any(), any(), phrase, null, any(), WalletIdentityProperties.forCreated()) }
        verify(exactly = 0) { provisioner.add(any(), any(), any(), any(), any(), rows.getValue(PhraseSource.COINOMI)) }

        val code = gate("ui/onboarding/OnboardingViewModel.kt").code
        // A new phrase of the app's own drops the answer, and the first-run create takes no identity at all.
        assertTrue(Regex("""_origin = WalletOrigin\.CREATED\s+clearRestoreAnswer\(\)""").containsMatchIn(code))
        assertTrue(code.contains("walletManager.createWallet(phrase, pass)"))
        assertFalse("a restore is still written unasked", code.contains("forRestoredUnasked"))
    }

    @Test fun `a new phrase drops the answer, in both modes`() {
        val first = vm().apply { setPhraseSource(PhraseSource.COINOMI); setRecoveryMnemonic(other) }
        assertNull(first.restoreAnswer.value.source)
        assertFalse(settle { first.recoverWallet(it) })
        verify(exactly = 0) { walletManager.recoverWallet(any(), any(), any(), any()) }

        val add = vm(OnboardingMode.ADD).apply { setPhraseSource(PhraseSource.COINOMI); setRecoveryMnemonic(other) }
        assertNull(add.restoreAnswer.value.source)
        assertEquals(AddResult.Failed, settle<AddResult> { add.commitAdd(null, it) })
        verify(exactly = 0) { provisioner.add(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `the answer can be changed until the restore, and goes with the phrase after it`() {
        val vm = vm().apply { setPhraseSource(PhraseSource.COINOMI); setPhraseSource(PhraseSource.OTHER_WALLET) }
        assertEquals(PhraseSource.OTHER_WALLET, vm.restoreAnswer.value.source)
        assertTrue(settle { vm.recoverWallet(it) })
        verify(exactly = 1) { walletManager.recoverWallet(phrase, 9L, null, rows.getValue(PhraseSource.OTHER_WALLET)) }
        assertNull("the answer outlived the phrase", vm.restoreAnswer.value.source)

        val add = vm(OnboardingMode.ADD).apply { setPhraseSource(PhraseSource.COINOMI) }
        settle<AddResult> { add.commitAdd(null, it) }
        assertNull("the answer outlived the added phrase", add.restoreAnswer.value.source)
    }

    @Test fun `a failed restore says what to do only when the answer watches other accounts`() {
        every { walletManager.recoverWallet(any(), any(), any(), any()) } returns false
        for ((source, row) in rows) {
            val vm = vm().apply { setPhraseSource(source) }
            assertFalse(settle { vm.recoverWallet(it) })
            assertEquals("$source", row.watchedAccounts.isNotEmpty(), (vm.uiState.value as OnboardingUiState.Error).otherAppRestore)
        }
    }

    /** Review round 1: which answers show the note about the coin search, answer by answer. */
    @Test fun `the coin-search note shows for Coinomi and Another wallet, and for nothing else`() {
        assertTrue(showsCoinSearchNote(PhraseSource.COINOMI))
        assertTrue(showsCoinSearchNote(PhraseSource.OTHER_WALLET))
        assertFalse(showsCoinSearchNote(PhraseSource.HOLDFAST))
        assertFalse(showsCoinSearchNote(PhraseSource.NOT_SURE))
        assertFalse("no answer yet", showsCoinSearchNote(null))
        // It follows the row the restore writes: an answer shows the note exactly when its record watches accounts.
        for ((source, row) in rows) assertEquals("$source", row.watchedAccounts.isNotEmpty(), showsCoinSearchNote(source))

        // The screen shows the note on that decision alone, as the whole condition of one branch.
        val screen = gate("ui/onboarding/PhraseSourceScreen.kt")
        val note = screen.code.indexOf("R.string.restore_source_watch_note")
        assertTrue(note >= 0 && screen.code.indexOf("R.string.restore_source_watch_note", note + 1) < 0)
        val branches = screen.branchesOn("showsCoinSearchNote(selected)")
        assertEquals(1, branches.size)
        assertTrue("the note is shown outside the decision", note in branches.single())
        assertEquals("the decision is used elsewhere", 1, screen.calls("showsCoinSearchNote").size)
        assertFalse("the screen decides for itself", screen.code.contains("watchedAccounts"))
    }

    @Test fun `a restore with no answer says to go back and answer, in the user's language`() {
        val vm = vm()
        assertFalse(settle { vm.recoverWallet(it) })
        assertTrue((vm.uiState.value as OnboardingUiState.Error).sourceUnanswered)
        // Any other failure does not say so.
        every { walletManager.recoverWallet(any(), any(), any(), any()) } returns false
        val failed = vm().apply { setPhraseSource(PhraseSource.HOLDFAST) }
        assertFalse(settle { failed.recoverWallet(it) })
        assertFalse((failed.uiState.value as OnboardingUiState.Error).sourceUnanswered)

        // The two flags are asked before the raw (English) message, and that message is the last resort only.
        val screen = gate("ui/onboarding/RecoveryDateScreen.kt")
        val squeezed = KotlinSourceGate.squeeze(screen.code)
        assertTrue(
            squeezed.contains(
                "when { it.sourceUnanswered -> stringResource(R.string.restore_source_unanswered) " +
                    "it.otherAppRestore -> stringResource(R.string.restore_other_app_failed) else -> it.message }",
            ),
        )
        assertEquals("the raw message is shown somewhere else too", 1, Regex("""\.message\b""").findAll(screen.code).count())
        val xml = File("src/main/res/values/strings_wallet.xml").readText()
        val text = Regex("<string name=\"restore_source_unanswered\">(.*?)</string>").find(xml)?.groupValues?.get(1) ?: error("no restore_source_unanswered")
        assertTrue(text, text.contains("Go back") && text.contains("where this phrase is from"))
    }

    /**
     * A failed restore wipes the phrase and the answer. Back from the date screen then lands on the
     * question with nothing to restore: it must send the user to phrase entry, not let them answer,
     * pick a date and press Start for nothing.
     */
    @Test fun `the question with no phrase held goes back to phrase entry`() {
        fun needs(vm: OnboardingViewModel) = questionNeedsPhraseEntry(vm.restorePhraseHeld.value, vm.uiState.value)
        val fresh = onboardingViewModel(walletManager, pinManager, scanService)
        assertFalse(fresh.restorePhraseHeld.value)
        assertTrue("a ViewModel made anew has nothing to ask about", needs(fresh))
        assertTrue(vm().restorePhraseHeld.value)
        assertFalse(needs(vm()))
        assertFalse(onboardingViewModel(walletManager, pinManager, scanService).apply { setRecoveryMnemonic("  ") }.restorePhraseHeld.value)

        every { walletManager.recoverWallet(any(), any(), any(), any()) } returns false
        val failed = vm().apply { setPhraseSource(PhraseSource.COINOMI) }
        assertFalse(settle { failed.recoverWallet(it) })
        assertFalse("a failed restore still holds its phrase", failed.restorePhraseHeld.value)
        assertTrue(needs(failed))
        every { provisioner.add(any(), any(), any(), any(), any(), any()) } returns AddResult.Failed
        val add = vm(OnboardingMode.ADD).apply { setPhraseSource(PhraseSource.COINOMI) }
        settle<AddResult> { add.commitAdd(null, it) }
        assertFalse("a failed add still holds its phrase", add.restorePhraseHeld.value)
        assertTrue(needs(add))
        // A restore refused for want of an answer keeps the phrase: the user answers and goes on.
        val unanswered = vm()
        assertFalse(settle { unanswered.recoverWallet(it) })
        assertTrue(unanswered.restorePhraseHeld.value)
        assertFalse(needs(unanswered))
        // A phrase entered again is held again.
        failed.setRecoveryMnemonic(phrase)
        assertFalse(needs(failed))

        // The decision itself: never while a phrase is held, never while a write runs or after one landed.
        for (state in listOf(OnboardingUiState.Idle, OnboardingUiState.Loading, OnboardingUiState.WalletCreated, OnboardingUiState.Error("x"))) {
            assertFalse("$state", questionNeedsPhraseEntry(phraseHeld = true, state))
        }
        assertTrue(questionNeedsPhraseEntry(phraseHeld = false, OnboardingUiState.Idle))
        assertTrue(questionNeedsPhraseEntry(phraseHeld = false, OnboardingUiState.Error("x")))
        assertTrue(questionNeedsPhraseEntry(phraseHeld = false, OnboardingUiState.Error("x", sourceUnanswered = true)))
        assertFalse("the wallet is written: the flow is leaving", questionNeedsPhraseEntry(phraseHeld = false, OnboardingUiState.WalletCreated))
        assertFalse("a write is still running", questionNeedsPhraseEntry(phraseHeld = false, OnboardingUiState.Loading))
    }

    /**
     * Review round 2: Start is pressed, the user goes Back to the question while the restore still
     * writes, and the restore then fails and wipes the phrase. The question is already on screen, so
     * a check made only when it opened would not run again: the decision must change at the wipe.
     */
    @Test fun `a restore that fails while the question is back on screen sends the user to phrase entry then`() {
        fun needs(vm: OnboardingViewModel) = questionNeedsPhraseEntry(vm.restorePhraseHeld.value, vm.uiState.value)
        for (lands in listOf(false, true)) {
            val writing = CountDownLatch(1)
            val go = CountDownLatch(1)
            every { walletManager.recoverWallet(any(), any(), any(), any()) } answers { writing.countDown(); go.await(5, TimeUnit.SECONDS); lands }
            val vm = vm().apply { setPhraseSource(PhraseSource.COINOMI) }
            val seen = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
            val done = CountDownLatch(1)
            vm.recoverWallet { done.countDown() }
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            // Back on the question while it writes: nothing to do yet.
            assertTrue(vm.restorePhraseHeld.value)
            assertFalse("redirected while the restore writes", needs(vm))
            seen += needs(vm)
            go.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse(vm.restorePhraseHeld.value)
            assertEquals(if (lands) "a restore that landed sent the user back to phrase entry" else "the failed restore left the question a dead end", !lands, needs(vm))
        }

        // The screen acts on that decision whenever it changes, not only when it opens.
        val screen = gate("ui/onboarding/PhraseSourceScreen.kt")
        assertTrue(screen.code.contains("val phraseHeld by viewModel.restorePhraseHeld.collectAsStateWithLifecycle()"))
        assertTrue(screen.code.contains("val uiState by viewModel.uiState.collectAsStateWithLifecycle()"))
        assertTrue(screen.code.contains("val needsPhraseEntry = questionNeedsPhraseEntry(phraseHeld, uiState)"))
        val effect = screen.calls("LaunchedEffect").single()
        assertEquals("the check is not keyed on the decision", listOf("needsPhraseEntry"), effect.arguments)
        val guard = screen.branchesOn("needsPhraseEntry")
        assertEquals(1, guard.size)
        assertTrue("the check is outside the effect", guard.single().first in screen.trailingBlock(effect)!!)
        // Back to phrase entry itself, which stays on the stack: not past it to the first onboarding screen.
        val back = screen.calls("navController.popBackStack", guard.single())
        assertEquals(1, back.size)
        assertEquals(listOf("\"mnemonic_input\"", "inclusive = false"), back.single().arguments)
        val forward = screen.navigationsTo("\"mnemonic_input\"").single()
        assertTrue("the fallback is outside the guard", forward.range.first in guard.single())
    }

    // ── Gates: the screens are Compose and do not run on the JVM ─────────────

    private val root = File("src/main/java/app/aroundtheblock/wallet")
    private fun gate(rel: String) = KotlinSourceGate.of(File(root, rel).readText())
    private fun KotlinSourceGate.navigationsTo(target: String, within: IntRange = code.indices) =
        calls("navController.navigate", within).filter { it.arguments.firstOrNull() == target }

    @Test fun `the question shows the ViewModel's answer, preselects nothing, and Continue waits for one`() {
        val screen = gate("ui/onboarding/PhraseSourceScreen.kt")
        assertTrue(screen.code.contains("val shown by viewModel.restoreAnswer.collectAsStateWithLifecycle()"))
        assertTrue(screen.code.contains("val selected = shown.source"))
        assertTrue(screen.code.contains("enabled = selected != null"))
        // The only write of an answer is a press on one of the four options.
        val writes = screen.calls("viewModel.setPhraseSource")
        assertEquals(1, writes.size)
        assertEquals(listOf("source"), writes.single().arguments)
        for (source in PhraseSource.entries) assertTrue("$source is not offered", screen.code.contains("PhraseSource.${source.name}"))
        assertEquals("four options, each one radio", 1, Regex("""selectable\(\s*selected = \w+,\s*role = Role\.RadioButton""").findAll(screen.code).count())
        // The ViewModel starts with none, and nothing but the screen's press and the clear writes one.
        assertNull(OnboardingViewModel.RestoreAnswer().source)
    }

    @Test fun `the phrase screen goes to the question in both modes, and the question goes on by mode`() {
        val phraseScreen = gate("ui/onboarding/MnemonicInputScreen.kt")
        assertEquals("first run and ADD", 2, phraseScreen.navigationsTo("RESTORE_SOURCE_ROUTE").size)
        assertEquals("the phrase screen has another way on", 2, phraseScreen.calls("navController.navigate").size)

        val question = gate("ui/onboarding/PhraseSourceScreen.kt")
        val firstRun = "viewModel.mode == OnboardingMode.FIRST_RUN"
        val toScan = question.navigationsTo("\"recovery_scan\"")
        assertEquals(1, toScan.size)
        val branch = question.branchesOn(firstRun).firstOrNull { toScan.single().range.first in it }
        assertTrue("the recovery scan is opened outside the FIRST_RUN branch", branch != null)
        assertEquals(1, question.navigationsTo("\"recovery_date\"").size)
        assertFalse("the ADD arm is inside the FIRST_RUN branch", question.navigationsTo("\"recovery_date\"").single().range.first in branch!!)
        // Its only other navigation is the way back to phrase entry when no phrase is held.
        assertEquals(3, question.calls("navController.navigate").size)
        assertEquals(1, question.navigationsTo("\"mnemonic_input\"").size)
    }

    @Test fun `the route is a setup route with the shared ViewModel, and no created-wallet screen opens it`() {
        assertEquals("restore_source", RESTORE_SOURCE_ROUTE)
        val nav = gate("ui/navigation/AppNavigation.kt")
        val composable = nav.calls("composable").single { it.arguments.firstOrNull() == "RESTORE_SOURCE_ROUTE" }
        val body = nav.trailingBlock(composable)!!
        assertTrue(nav.code.substring(body).contains("navController.getBackStackEntry(ONBOARDING_ROUTE)"))
        assertTrue(nav.code.substring(body).contains("PhraseSourceScreen(navController = navController, viewModel = sharedViewModel)"))
        val fullScreen = nav.written.substring(nav.written.indexOf("private val fullScreenRoutes"), nav.written.indexOf("\"unlock\","))
        assertTrue("the question shows the bottom bar", fullScreen.contains("RESTORE_SOURCE_ROUTE"))
        for (rel in listOf("OnboardingScreen", "SeedDisplayScreen", "SeedVerifyScreen", "PinSetupScreen", "PassphraseScreen")) {
            val code = gate("ui/onboarding/$rel.kt").code
            assertFalse(rel, code.contains("RESTORE_SOURCE_ROUTE") || code.contains("PhraseSource"))
        }
    }

    @Test fun `the date screen no longer asks about another wallet app, and hands over the date alone`() {
        val screen = gate("ui/onboarding/RecoveryDateScreen.kt")
        assertFalse(screen.code.contains("Checkbox"))
        assertFalse(screen.code.contains("restore_other_app_title") || screen.code.contains("restore_other_app_body"))
        val press = screen.calls("viewModel.setRecoveryTimestamp").single()
        assertTrue(press.arguments.single().startsWith("selectedOption?.timestamp"))
        assertTrue(screen.code.contains("it.otherAppRestore -> stringResource(R.string.restore_other_app_failed)"))
    }

    @Test fun `every language names the wallets in the note and points only Not sure at Settings`() {
        val dirs = File("src/main/res").listFiles { f -> f.isDirectory && f.name.startsWith("values") && File(f, "strings_wallet.xml").exists() }!!
        assertEquals(13, dirs.size)
        for (dir in dirs) {
            val xml = File(dir, "strings_wallet.xml").readText()
            fun text(key: String) = Regex("<string name=\"$key\">(.*?)</string>").find(xml)?.groupValues?.get(1) ?: error("${dir.name}: no $key")
            for (name in listOf("Coinomi", "Ledger", "Trezor", "Securus")) assertTrue("${dir.name} $name", text("restore_source_watch_note").contains(name))
            assertFalse(dir.name, text("restore_source_holdfast_sub").contains("%"))
            assertTrue(dir.name, text("restore_source_unsure_sub").contains("%1\$s"))
        }
    }

    /** What an answer that watches other accounts must say before it is given (it cannot be undone). */
    @Test fun `the English text says what must be said`() {
        val xml = File("src/main/res/values/strings_wallet.xml").readText()
        fun text(key: String) = Regex("<string name=\"$key\">(.*?)</string>").find(xml)?.groupValues?.get(1) ?: error("no $key")
        assertEquals("Where is this phrase from?", text("restore_source_title"))
        assertEquals("%1\$s or the DigiByte app", text("restore_source_holdfast"))
        assertEquals("Coinomi", text("restore_source_coinomi"))
        assertEquals("Another wallet", text("restore_source_other"))
        assertEquals("Not sure", text("restore_source_unsure"))
        val note = text("restore_source_watch_note")
        assertTrue(note, note.contains("cannot be turned off") && note.contains("search") && !note.contains("Nothing is sent"))
        // It is the coin search that cannot be turned off; the sign-in the same screen decides can be changed later.
        assertTrue(note, note.contains("That search cannot be turned off later"))
        // The two answers that watch nothing say where to look if coins are missing, by the Settings row's own label.
        // Only "Not sure" says where to look if coins are missing, by the Settings row's own label. A phrase
        // of this app's own is not sent there: that search costs a rescan, holds sends, and cannot be undone.
        assertTrue(text("restore_source_unsure_sub").contains("If coins are missing") && text("restore_source_unsure_sub").contains("%1\$s"))
        assertEquals("Signs in to sites as this app always has.", text("restore_source_holdfast_sub"))
        // It promises what the wallet watches and no more: the wallets it is known to fit, and "older address types".
        for (name in listOf("Coinomi", "Ledger", "Trezor", "Securus")) assertTrue(name, note.contains(name))
        assertTrue(note, note.contains("older address types") && !note.contains("that wallet used"))
        assertTrue(note, note.contains("count and spend") && note.contains("It runs on this phone. A DigiAsset it finds is looked up at DigiStamp and DigiScope") && note.contains("Stop using the phrase in the other app"))
        assertTrue(text("restore_source_unsure_sub").contains("Coinomi-compatible sign-in later in Settings"))
        assertFalse("the body still says the coins are the same either way", text("restore_source_body").contains("same either way"))
        val screen = gate("ui/onboarding/PhraseSourceScreen.kt")
        assertTrue(screen.code.contains("R.string.restore_source_watch_note"))
        assertTrue(screen.code.contains("stringResource(R.string.restore_source_holdfast, stringResource(R.string.app_name_display))"))
        assertTrue(screen.code.contains("PhraseSource.HOLDFAST -> stringResource(R.string.restore_source_holdfast_sub)"))
        assertEquals("the Settings row is named by another answer too", 1, Regex("""R\.string\.set_watch_accounts""").findAll(screen.code).count())
        assertTrue(screen.code.contains("stringResource(R.string.restore_source_unsure_sub, stringResource(R.string.set_watch_accounts))"))
    }
}
