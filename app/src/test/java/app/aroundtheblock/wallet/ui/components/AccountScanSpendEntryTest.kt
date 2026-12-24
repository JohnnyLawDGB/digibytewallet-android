package app.aroundtheblock.wallet.ui.components

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NATIVE-FOREIGN-FAMILIES, design 8.2: `SpendAuth.authorizeSpend` is the ONE entry every spend-class
 * action passes before its credential prompt, and a wallet whose account scan is owed is refused
 * there: no prompt, the answer of a declined prompt, nothing signed.
 *
 * The spend-class actions and where each reaches the entry:
 *
 *  | action                | screen                           | call under the answer      |
 *  |-----------------------|----------------------------------|----------------------------|
 *  | DGB send              | wallet/SendScreen.kt             | viewModel.send             |
 *  | DigiDollar send       | wallet/SendScreen.kt             | viewModel.sendDigiDollar   |
 *  | DigiAsset send        | asset/AssetSendScreen.kt         | viewModel.sendAssetTransfer|
 *  | sweep                 | recovery/RecoverFundsScreen.kt   | vm.sweep                   |
 *  | recovery (asset) move | recovery/RecoverFundsScreen.kt   | vm.sweepForeign            |
 *
 * [SpendGateWiringTest] proves each of those calls stands under the answer of its screen's prompt and
 * that the prompt of these three screens is `authorizeSpend`. This file proves what `authorizeSpend`
 * does with the question, and that the things that are not sends (Digi-ID, Hub sign-in, node
 * pairing, wallet management) are not refused by it. The three sends build their transaction at
 * review, before this entry; the same question is asked there, in core, before anything is built
 * (`AccountScanSendRefusalTest`, which also holds the red arm).
 */
class AccountScanSpendEntryTest {

    private val main = File("src/main/java/app/aroundtheblock/wallet")
    private fun gate(rel: String): KotlinSourceGate = KotlinSourceGate.of(File(main, rel).readText())

    // ── the decision ──────────────────────────────────────────────────────

    @Test fun `the prompt is reached only when a spend may start`() {
        assertTrue(spendAllowedBeforePrompt { true })
        assertFalse(spendAllowedBeforePrompt { false })
    }

    @Test fun `a question that cannot be answered is a refusal`() {
        assertFalse(spendAllowedBeforePrompt { throw IllegalStateException("the record could not be read") })
    }

    // ── the entry ─────────────────────────────────────────────────────────

    private val spendAuth by lazy { gate("ui/components/SpendAuth.kt").code }

    private fun body(signature: String, next: String): String {
        val start = spendAuth.indexOf(signature)
        val end = spendAuth.indexOf(next, start + 1)
        assertTrue("scanner is blind: $signature", start >= 0 && end > start)
        return spendAuth.substring(start, end)
    }

    @Test fun `authorizeSpend asks before any prompt and answers false without one`() {
        val entry = body("suspend fun authorizeSpend(", "suspend fun authorize(")
        val asked = entry.indexOf("if (!spendAllowedBeforePrompt { vm.spendMayStart(spendsWalletCoins, fromRequest) })")
        val refused = entry.indexOf("return false")
        val prompt = entry.indexOf("return authorize(activity, title, subtitle)")
        assertTrue("scanner is blind: $entry", asked >= 0 && refused >= 0 && prompt >= 0)
        assertTrue("the prompt comes before the question", asked < refused && refused < prompt)
        assertEquals("authorizeSpend reaches a prompt some other way", 1, Regex("""\bauthorize\s*\(""").findAll(entry).count())
        for (prompting in listOf("biometricAuth", "awaitPin", "authorizeWithPin")) {
            assertFalse("authorizeSpend prompts by itself ($prompting)", entry.contains(prompting))
        }
    }

    @Test fun `the question is the account scan policy over the active wallet, then the send gate`() {
        val vm = body("fun spendMayStart(", "fun showSpendWaits(")
        assertTrue(vm.contains("AccountScan.sendAllowed(appContext)"))
        // TX-QUEUE (PR 4): the wallet's send gate, read from the core, in the same answer.
        assertTrue(vm.contains("SendAdmission.answer(\n            AccountScan.sendAllowed(appContext), SendGate.read(), spendsWalletCoins,"))
        // TX-QUEUE (PR 6, D4): and the waiting request, which lets through only its own review, by identity (F1).
        assertTrue(vm.contains("val waiting = runCatching { app.aroundtheblock.wallet.service.WaitingSendWatch.store(appContext).read().request }.getOrNull()"))
        assertTrue(vm.contains("ownRequest = app.aroundtheblock.wallet.core.send.WaitingSends.ownReview(fromRequest, waiting),"))
        assertTrue(vm.contains("is SendAdmission.Answer.Start"))
    }

    @Test fun `the plain prompt is not changed - identity actions are not refused`() {
        val plain = body("suspend fun authorize(", "suspend fun authorizeWithPin(")
        assertFalse(plain.contains("spendMayStart"))
        assertFalse(plain.contains("spendAllowedBeforePrompt"))
    }

    // ── who goes through which entry ──────────────────────────────────────

    private val spendScreens = listOf("ui/wallet/SendScreen.kt", "ui/asset/AssetSendScreen.kt", "ui/recovery/RecoverFundsScreen.kt")
    private val identityScreens = listOf(
        "ui/digiid/DigiIdConfirmScreen.kt", "ui/hub/ProfileView.kt", "ui/hub/ChatView.kt",
        "ui/settings/NodePairConfirmScreen.kt", "ui/wallets/ManageWalletsScreen.kt",
        // Turns account trees on and starts their search: nothing is spent, and it must run while sends are refused.
        "ui/settings/WatchAccountsScreen.kt",
        // COINOMI-DIGIID-APP U2: changes which key signs in to sites. Nothing is spent, so an owed scan does not refuse it.
        "ui/settings/DigiIdSettingsScreen.kt",
    )
    private val plainPrompt = Regex("""\.\s*authorize\s*\(""")
    private val spendPrompt = Regex("""\.\s*authorizeSpend\s*\(""")

    @Test fun `every spend-class screen prompts through authorizeSpend and never through the plain prompt`() {
        for (rel in spendScreens) {
            val code = gate(rel).code
            assertTrue("$rel does not go through authorizeSpend", spendPrompt.containsMatchIn(code))
            assertFalse("$rel still has a prompt the owed-scan refusal does not cover", plainPrompt.containsMatchIn(code))
        }
        assertEquals("DGB and DigiDollar", 2, spendPrompt.findAll(gate("ui/wallet/SendScreen.kt").code).count())
    }

    @Test fun `no identity screen is refused by an owed scan`() {
        for (rel in identityScreens) {
            val code = gate(rel).code
            assertTrue("scanner is blind: $rel has no prompt", plainPrompt.containsMatchIn(code))
            assertFalse("$rel is not a send and must not be refused as one", spendPrompt.containsMatchIn(code))
        }
    }

    @Test fun `no other screen prompts for a spend on its own`() {
        val known = (spendScreens + identityScreens).map { File(main, it).canonicalPath }.toSet()
        val others = File(main, "ui").walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.canonicalPath !in known && it.name != "SpendAuth.kt" }
            .filter { f -> KotlinSourceGate.of(f.readText()).code.let { plainPrompt.containsMatchIn(it) || spendPrompt.containsMatchIn(it) } }
            .map { it.name }.toList()
        assertEquals("a screen this gate does not know prompts for an action: say here whether it spends", emptyList<String>(), others)
    }

    @Test fun `the scanner sees a spend screen left on the plain prompt`() {
        val unfixed = KotlinSourceGate.of("val spendAuth = rememberSpendAuth()\nif (spendAuth.authorize(a, t, s)) viewModel.send(x)").code
        assertTrue(plainPrompt.containsMatchIn(unfixed))
        assertFalse(spendPrompt.containsMatchIn(unfixed))
        val fixed = KotlinSourceGate.of("if (spendAuth.authorizeSpend(a, t, s)) viewModel.send(x)").code
        assertFalse(plainPrompt.containsMatchIn(fixed))
        // And a mention in a comment or a literal is no call.
        val commented = KotlinSourceGate.of("// spendAuth.authorizeSpend(a)\nval s = \"x.authorizeSpend(\"").code
        assertFalse(spendPrompt.containsMatchIn(commented))
    }

    // ── the process ───────────────────────────────────────────────────────

    @Test fun `the application installs the send gate before anything can send`() {
        val app = gate("DigiByteApp.kt").code
        val install = app.indexOf("AccountScan.installSendGate(this)")
        val sync = app.indexOf("scheduleBackgroundSync()")
        assertTrue("scanner is blind", install >= 0 && sync >= 0)
        assertTrue("the gate is installed after background work is scheduled", install < sync)
        val line = app.lineSequence().first { it.contains("AccountScan.installSendGate(this)") }
        assertFalse("a failed install must not be swallowed: the gate would be silently absent", line.contains("runCatching"))
    }

    @Test fun `the sync start carries the account floor before its floor step, and covers once the scan start is settled`() {
        val service = gate("service/SyncService.kt").code
        val carry = service.indexOf("AccountScan.carryFloorAtFirstSync(")
        val floor = service.indexOf("HistoryRebuildOnUpgrade.floorHint(this@SyncService)")
        val birth = service.indexOf("val birthHeight = compactFilterBirthHeight(")
        val cover = service.indexOf("AccountScan.coverAtFirstSync(")
        val arm = service.indexOf("NativeBridge.enableAutoCompactFilterFetch(birthHeight)")
        assertTrue("scanner is blind", listOf(carry, floor, birth, cover, arm).all { it >= 0 })
        assertEquals(listOf(carry, floor, birth, cover, arm), listOf(carry, floor, birth, cover, arm).sorted())
        for (at in listOf(carry, cover)) {
            val call = service.substring(at, service.indexOf("scope = walletScope", at))
            assertTrue(call.contains("wasSynced = hasReachedSynced") && call.contains("savedTip = savedTip"))
        }
        assertTrue(service.substring(cover, arm).contains("scanStart = birthHeight"))
    }
}
