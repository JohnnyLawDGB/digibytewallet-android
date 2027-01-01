package app.aroundtheblock.wallet.ui.onboarding

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source gate for onboarding in ADD mode: adding a wallet beside the ones the app holds reuses the
 * onboarding screens, and must never set or clear the app PIN, never write the running wallet's
 * record, and never run the opt-in recovery scan (whose disclosure does not say it links wallets).
 *
 * Each rule is a branch the screens take on [OnboardingViewModel.mode]; this pins that the branch
 * is there and that the ADD arm goes where it must. What the add itself writes is covered by
 * `WalletProvisionerTest` in `core`.
 */
class AddModeGateTest {

    private val root = File("src/main/java/app/aroundtheblock/wallet")
    private fun gate(rel: String) = KotlinSourceGate.of(File(root, rel).readText())

    private val firstRun = "viewModel.mode == OnboardingMode.FIRST_RUN"

    /** The `else` arm written straight after [branch], or null when there is none. */
    private fun KotlinSourceGate.elseArm(branch: IntRange): IntRange? {
        val rest = code.substring(branch.last + 1)
        val at = Regex("""^\s*else\s*\{""").find(rest) ?: return null
        return blockAt(branch.last + 1 + at.range.last)
    }

    /** The navigations in [within] whose first argument is written as [target]. */
    private fun KotlinSourceGate.navigationsTo(target: String, within: IntRange = code.indices) =
        calls("navController.navigate", within).filter { it.arguments.firstOrNull() == target }

    /** The body of `fun [name](`, from its opening brace to its closing one. */
    private fun KotlinSourceGate.bodyOf(name: String, signatureStart: String = "fun $name("): IntRange {
        val start = code.indexOf(signatureStart).takeIf { it >= 0 } ?: error("no $signatureStart")
        var depth = 0
        var at = start + signatureStart.length - 1
        while (true) {
            when (code[at]) {
                '(' -> depth++
                ')' -> if (--depth == 0) break
            }
            at++
        }
        val open = code.indexOf('{', at)
        return blockAt(open) ?: error("unbalanced body of $name")
    }

    @Test fun `add mode never reaches PIN setup`() {
        for (rel in listOf("ui/onboarding/PassphraseScreen.kt", "ui/onboarding/RecoveryDateScreen.kt")) {
            val src = gate(rel)
            val toPin = src.navigationsTo("\"pin_setup\"")
            assertTrue("scanner is blind: $rel no longer navigates to pin_setup", toPin.isNotEmpty())
            val branches = src.branchesOn(firstRun)
            for (nav in toPin) {
                val branch = branches.firstOrNull { nav.range.first in it }
                assertTrue("$rel navigates to pin_setup outside the FIRST_RUN branch", branch != null)
                val otherwise = src.elseArm(branch!!)
                assertTrue("$rel: the FIRST_RUN branch has no ADD arm", otherwise != null)
                val addTargets = src.calls("navController.navigate", otherwise!!).mapNotNull { it.arguments.firstOrNull() }
                assertTrue(
                    "$rel: the ADD arm does not go to the add commit or the quick start: $addTargets",
                    addTargets.any { it == "ADD_COMMIT_ROUTE" || it == "QUICK_START_ROUTE" },
                )
                assertTrue("$rel: the ADD arm reaches pin_setup", addTargets.none { it == "\"pin_setup\"" })
            }
        }
    }

    @Test fun `add mode never reaches the recovery scan`() {
        // COINOMI-DIGIID-APP U1: the phrase screen goes to "Where is this phrase from?" in both modes,
        // and that screen is where the two modes part, so the rule is read there.
        val phraseScreen = gate("ui/onboarding/MnemonicInputScreen.kt")
        assertTrue("the phrase screen opens the recovery scan itself", phraseScreen.navigationsTo("\"recovery_scan\"").isEmpty())
        assertTrue("the phrase screen skips the question", phraseScreen.navigationsTo("\"recovery_date\"").isEmpty())
        assertEquals("scanner is blind: the phrase screen no longer opens the question", 2, phraseScreen.navigationsTo("RESTORE_SOURCE_ROUTE").size)
        val src = gate("ui/onboarding/PhraseSourceScreen.kt")
        val toScan = src.navigationsTo("\"recovery_scan\"")
        assertEquals("scanner is blind: the question no longer opens the recovery scan", 1, toScan.size)
        val branch = src.branchesOn(firstRun).firstOrNull { toScan.single().range.first in it }
        assertTrue("the recovery scan is opened outside the FIRST_RUN branch", branch != null)
        val otherwise = src.elseArm(branch!!) ?: error("the FIRST_RUN branch has no ADD arm")
        assertEquals("the ADD arm does not go straight to the birth date", 1, src.navigationsTo("\"recovery_date\"", otherwise).size)
        assertTrue("the ADD arm opens the recovery scan", src.navigationsTo("\"recovery_scan\"", otherwise).isEmpty())
    }

    @Test fun `add mode never clears the PIN`() {
        val vm = gate("ui/onboarding/OnboardingViewModel.kt")
        val body = vm.bodyOf("commitAdd")
        assertTrue("scanner is blind: commitAdd adds nothing", vm.calls("provisioner.add", body).size == 1)
        assertTrue("commitAdd touches the app PIN", !Regex("""(?i)pin(?:Manager)?\s*\.""").containsMatchIn(vm.code.substring(body)))
    }

    /**
     * F31, and INT-2026-11-19-B: no onboarding path replaces or clears the app PIN while any wallet
     * record exists. The rule is `OnboardingPin`'s (core, `OnboardingPinTest`); this pins that the
     * ViewModel has no way to the PIN but that, so no caller can clear or set around it.
     */
    @Test fun `the onboarding ViewModel reaches the PIN only through the guard, and clears none`() {
        val vm = gate("ui/onboarding/OnboardingViewModel.kt")
        assertTrue("the onboarding ViewModel holds the PIN manager itself", !Regex("""(?<!\w)[pP]inManager(?!\w)""").containsMatchIn(vm.code))
        // RESTORE-PIN-FIRST: the restore stores its PIN before its record, so it clears no stale one.
        assertEquals("the restore clears a PIN", emptyList<String>(), vm.calls("onboardingPin.clearStalePin").map { it.text })
        val body = vm.bodyOf("recoverWallet", "fun recoverWallet(seedKeyPrompt")
        assertTrue("recoverWallet does not refuse ADD mode", vm.calls("check", body).any { it.arguments == listOf("mode == OnboardingMode.FIRST_RUN") })
        // Every use of the guard, by name: nothing else of it is reachable from here.
        val uses = Regex("""onboardingPin\s*\.\s*(\w+)""").findAll(vm.code).map { it.groupValues[1] }.toSet()
        // #217: setFingerprint stores the fingerprint answer beside the PIN; it touches no PIN.
        assertEquals(setOf("mustKeepPin", "setFirstPin", "setFingerprint"), uses)
    }

    /** INT-2026-11-19-B: the only PIN replace the app can reach outside onboarding is Settings' change of a verified PIN. */
    @Test fun `only Security settings replaces a PIN`() {
        val replace = Regex("""\.\s*changePin\s*\(""")
        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("scanner is blind: no sources", files.size > 50)
        val callers = files.filter { replace.containsMatchIn(KotlinSourceGate.of(it.readText()).code) }.map { it.relativeTo(root).path }.sorted()
        assertEquals(listOf("ui/settings/SecuritySettingsScreen.kt", "ui/settings/SettingsViewModel.kt"), callers)
    }

    /**
     * INT-2026-11-19-B: a first run that keeps the stored PIN asks for it before the phrase is shown
     * or typed, through the app's one PIN dialog (same counter, cooldown and wipe-after-N).
     */
    @Test fun `the first screen takes the current PIN before either flow starts`() {
        val src = gate("ui/onboarding/OnboardingScreen.kt")
        val gated = Regex("""(?<!\w)afterCurrentPin\s*\{""").findAll(src.code).mapNotNull { src.blockAt(it.range.last) }.toList()
        assertEquals("scanner is blind: nothing runs behind the current-PIN step", 2, gated.size)
        val navigations = src.calls("navController.navigate")
        assertEquals("scanner is blind: the first screen starts two flows", 2, navigations.size)
        for (nav in navigations) {
            assertTrue("a flow starts without the current-PIN step: ${nav.text}", gated.any { nav.range.first in it })
        }
        assertTrue(
            "the first screen's current-PIN step is not the shared one",
            Regex("""val\s+afterCurrentPin\s*=\s*rememberCurrentPinStep\s*\(\s*viewModel\s*,\s*navController\s*\)""").containsMatchIn(src.code),
        )
        // No PIN check of its own: the screen never touches the PIN manager.
        assertTrue(!Regex("""(?<!\w)verifyPin\s*\(""").containsMatchIn(src.code))

        // Neither flow can start before it is known whether the PIN is kept: a tap in that window
        // would find nothing owed and open the phrase screens unasked.
        assertEquals(
            "the buttons do not wait for the answer on whether the PIN is kept",
            1, Regex("""val\s+ready\s*=\s*canAdd\s*&&\s*keepsPin\s*!=\s*null\s*\n""").findAll(src.code).count(),
        )
        val buttons = src.calls("Button") + src.calls("OutlinedButton")
        assertEquals("scanner is blind: the first screen has two flow buttons", 2, buttons.size)
        for (button in buttons) {
            assertTrue("a flow button is live before the answer: ${button.arguments}", "enabled = ready" in button.arguments)
            assertTrue("a flow button does not start behind the current-PIN step", gated.any { it.first in button.range })
        }
    }

    /** The step itself: an owed PIN goes through the app's one PIN dialog, and only its yes goes on. */
    @Test fun `the current-PIN step goes on only with the dialog's yes`() {
        val src = gate("ui/onboarding/CurrentPinStep.kt")
        val owed = src.branchesOn("viewModel.currentPinOwed()")
        assertEquals("the current-PIN step does not ask whether the PIN is owed", 1, owed.size)
        val asks = src.calls("spendAuth.authorizeSetup", owed.single())
        assertEquals("an owed PIN is not asked through the app's PIN dialog", 1, asks.size)
        assertEquals("the step asks for a PIN outside the owed branch", 1, src.calls("spendAuth.authorizeSetup").size)
        // PIN only, but for an add the gate lets a fingerprint stand in for (OnboardingCommitAddTest drives it).
        assertEquals("!viewModel.addTakesFingerprint()", asks.single().named["pinOnly"])
        assertTrue("if (pinOnly) authorizeWithPin(subtitle) else authorize(activity, title, subtitle)" in KotlinSourceGate.squeeze(gate("ui/components/SpendAuth.kt").code))
        val accepted = src.guardedBy(asks.single()) ?: error("the PIN dialog's answer guards nothing")
        val marks = src.calls("viewModel.onCurrentPinVerified")
        assertEquals(1, marks.size)
        assertTrue("the PIN is marked entered without the dialog's yes", marks.single().range.first in accepted)
        val goes = src.calls("go", owed.single())
        assertEquals("with the PIN owed, the flow goes on more than once", 1, goes.size)
        assertTrue("with the PIN owed, the flow goes on without the dialog's yes", goes.single().range.first in accepted)
        assertTrue(!Regex("""(?<!\w)verifyPin\s*\(""").containsMatchIn(src.code))

        // An owed PIN that cannot be asked for is not a silent dead end: the screen that says the
        // PIN store cannot be read opens, and never as part of a yes.
        val unreadable = src.branchesOn("!spendAuth.pinCanBeAsked()", owed.single())
        assertEquals("a PIN that cannot be asked for is not told apart from a refused one", 1, unreadable.size)
        val shown = src.calls("navController.navigate", unreadable.single())
        assertEquals("an unreadable PIN store opens no screen", listOf("PIN_STORE_UNAVAILABLE_ROUTE"), shown.map { it.arguments.first() })
        assertTrue("the unreadable-store screen opens on the dialog's yes", unreadable.single().first !in accepted)
    }

    /** The PIN is asked for again at each first-run write when it is no longer held, through the same step. */
    @Test fun `each first-run write stands behind the current-PIN step`() {
        // RESTORE-PIN-FIRST: both writes are PIN setup's; the date screen writes nothing.
        assertTrue("the birth-date screen starts a restore", gate("ui/onboarding/RecoveryDateScreen.kt").calls("viewModel.recoverWallet").isEmpty())
        val setup = gate("ui/onboarding/PinSetupScreen.kt")
        val setupGated = Regex("""(?<!\w)afterCurrentPin\s*\{""").findAll(setup.code).mapNotNull { setup.blockAt(it.range.last) }.toList()
        for (write in listOf("viewModel.createWallet", "viewModel.recoverWallet")) {
            val calls = setup.calls(write)
            assertEquals("scanner is blind: PIN setup has no $write", 1, calls.size)
            assertTrue("$write starts outside the current-PIN step", setupGated.any { calls.single().range.first in it })
        }
        assertTrue(
            "PIN setup's current-PIN step is not the shared one",
            Regex("""val\s+afterCurrentPin\s*=\s*rememberCurrentPinStep\s*\(\s*viewModel\s*,\s*navController\s*,""").containsMatchIn(setup.code),
        )
    }

    /** The PIN entered for a setup does not outlive the stay in the foreground: leaving is counted where the app is stopped. */
    @Test fun `leaving the foreground is counted when the app stops`() {
        val src = gate("MainActivity.kt")
        val body = src.bodyOf("onStop")
        val left = src.calls("foregroundVisits.left")
        assertEquals("scanner is blind: nothing counts the app leaving the foreground", 1, left.size)
        assertTrue("leaving the foreground is not counted in onStop", left.single().range.first in body)
        val unless = src.branchesOn("!isChangingConfigurations", body)
        assertEquals(1, unless.size)
        assertTrue("leaving is counted under a condition other than a configuration change", left.single().range.first in unless.single())
        assertEquals("the count stands under a second condition", body, src.enclosingBlock(left.single().range.first))
    }

    /** The PIN-only entry of the spend gate is the same dialog, and the gate has one PIN check. */
    @Test fun `the PIN-only gate is the spend gate's own dialog`() {
        val src = gate("ui/components/SpendAuth.kt")
        val body = src.bodyOf("authorizeWithPin")
        assertEquals("authorizeWithPin does not open the shared PIN dialog", 1, src.calls("awaitPin", body).size)
        assertTrue("authorizeWithPin runs without a stored PIN", src.calls("vm.hasPin", body).isNotEmpty())
        assertEquals("the spend gate checks a PIN in more than one place", 1, src.calls("vm.verifyPin").size)
        assertEquals("the spend gate's wipe-after-N is not in its one dialog", 1, src.calls("vm.wipeWallet").size)

        // With no PIN readable the gate answers no, and its only yes is the dialog's.
        val none = src.branchesOn("!vm.hasPin()", body)
        assertEquals("authorizeWithPin does not branch on a missing PIN", 1, none.size)
        assertTrue("the dialog opens with no PIN to check", src.calls("awaitPin", none.single()).isEmpty())
        val returns = Regex("""(?<!\w)return(?!\w)[^\n]*""").findAll(src.code.substring(body)).map { KotlinSourceGate.squeeze(it.value) }.toList()
        assertEquals("authorizeWithPin answers something other than no, or the dialog's answer", listOf("return false", "return awaitPin(subtitle)"), returns)
        assertTrue("the no is not the missing PIN's answer", Regex("""return\s+false""").containsMatchIn(src.code.substring(none.single())))
    }

    /** A flow that keeps the PIN shows no PIN keypad and stores no PIN. */
    @Test fun `PIN setup shows its keypad only when the flow sets a PIN`() {
        val src = gate("ui/onboarding/PinSetupScreen.kt")
        val sets = src.branchesOn("keepsPin == false")
        assertEquals("PIN setup does not branch on whether the flow keeps the PIN", 1, sets.size)
        val keypads = src.calls("PinEntryContent")
        assertEquals("scanner is blind: PIN setup shows no keypad", 1, keypads.size)
        assertTrue("the keypad is shown to a flow that keeps the PIN", keypads.single().range.first in sets.single())
        val stores = src.calls("viewModel.setPin")
        assertEquals("scanner is blind: PIN setup stores no PIN", 1, stores.size)
        assertTrue("a PIN is stored outside the keypad's branch", stores.single().range.first in sets.single())
        val kept = src.branchesOn("keepsPin == true")
        assertEquals(1, kept.size)
        assertTrue("the kept-PIN branch stores a PIN", src.calls("viewModel.setPin", kept.single()).isEmpty())
        assertEquals("the kept-PIN branch does not go on to the wallet", 1, src.calls("createThenGoOn", kept.single()).size)

        // The biometric offer belongs to setting a PIN: a flow that keeps the stored one is not shown it.
        val offers = Regex("""step\s*=\s*PinStep\.BIOMETRIC""").findAll(src.code).toList()
        assertEquals("scanner is blind: PIN setup offers no biometric step", 1, offers.size)
        val offered = src.branchesOn("keepsPin != true && biometricAvailable && activity != null")
        assertEquals("the biometric offer is not held back from a flow that keeps the PIN", 1, offered.size)
        assertTrue("the biometric offer is made outside that branch", offers.single().range.first in offered.single())
    }

    /**
     * The kept-PIN step never ends on a screen with no control: after a create that failed it
     * offers the way back to the first screen, after a PIN that was not entered it asks again.
     */
    @Test fun `the kept-PIN step offers a way forward when it did not go on`() {
        val src = gate("ui/onboarding/PinSetupScreen.kt")
        val kept = src.branchesOn("keepsPin == true").single()
        val shown = src.calls("KeptPinContent", kept)
        assertEquals("scanner is blind: the kept-PIN branch shows nothing", 1, shown.size)
        val arguments = shown.single().arguments
        assertTrue("a failed create offers no way back: $arguments", "onStartOver = startOver.takeIf { firstScreenBelow }" in arguments)
        assertTrue("a PIN that was not entered is not asked again: $arguments", "onContinue = start.takeIf { pinDeclined }" in arguments)
        val pops = src.calls("navController.popBackStack")
        // RESTORE-PIN-FIRST: a restore that did not land goes back to the date screen, which says why.
        assertEquals(
            "PIN setup pops somewhere other than the first screen and the restore's date screen",
            setOf("ONBOARDING_ROUTE", "\"recovery_date\""), pops.map { it.arguments.first() }.toSet(),
        )
        val back = pops.filter { it.arguments.first() == "ONBOARDING_ROUTE" }
        assertEquals("scanner is blind: PIN setup pops to nothing", 1, back.size)
        val startOver = Regex("""val\s+startOver\s*:\s*\(\)\s*->\s*Unit\s*=\s*\{""").find(src.code) ?: error("no startOver")
        assertTrue("startOver does not pop to the first screen", back.single().range.first in src.blockAt(startOver.range.last)!!)

        val content = src.bodyOf("KeptPinContent", "private fun KeptPinContent(")
        val buttons = src.calls("Button", content)
        assertEquals("the kept-PIN content has no button", 1, buttons.size)
        assertTrue("the button does not run the offered action", "onClick = action" in buttons.single().arguments)
        assertTrue(
            "after a failure the action is not the way back",
            Regex("""val\s+action\s*=\s*if\s*\(\s*errorMessage\s*!=\s*null\s*\)\s*onStartOver\s+else\s+onContinue""").containsMatchIn(src.code.substring(content)),
        )
    }

    @Test fun `add mode never creates through PIN setup`() {
        val src = gate("ui/onboarding/AddWalletCommitScreen.kt")
        assertTrue("scanner is blind: the commit screen does not commit", src.calls("viewModel.commitAdd").isNotEmpty())
        for (callee in listOf("pinSetupCreatesWallet", "createWallet", "recoverWallet")) {
            assertTrue("the commit screen calls $callee", !Regex("""(?<!\w)$callee\s*\(""").containsMatchIn(src.code))
        }
    }

    @Test fun `no bare onboarding route`() {
        val bare = Regex("""(?:navigate|popUpTo|getBackStackEntry|StartDecision|composable)\s*\(\s*"onboarding"""")
        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("scanner is blind: no sources", files.size > 50)
        val offenders = files.filter { bare.containsMatchIn(KotlinSourceGate.of(it.readText()).written) }
            .map { it.relativeTo(root).path }
        assertEquals("a bare \"onboarding\" route is used; use ONBOARDING_ROUTE / onboardingRoute(...)", emptyList<String>(), offenders)
    }

    @Test fun `the onboarding route names its mode`() {
        assertEquals("onboarding?mode={mode}", ONBOARDING_ROUTE)
        assertEquals("onboarding?mode=first_run", onboardingRoute(OnboardingMode.FIRST_RUN))
        assertEquals("onboarding?mode=add", onboardingRoute(OnboardingMode.ADD))
        assertEquals(OnboardingMode.ADD, OnboardingMode.of("add"))
        // Anything else is the first run: an unknown argument never opens the add flow.
        for (arg in listOf(null, "", "first_run", "ADD", "added")) assertEquals(arg, OnboardingMode.FIRST_RUN, OnboardingMode.of(arg))
    }
}
