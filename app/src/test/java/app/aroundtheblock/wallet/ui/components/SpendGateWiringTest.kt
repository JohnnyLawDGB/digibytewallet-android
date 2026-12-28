package app.aroundtheblock.wallet.ui.components

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-level WIRING gate, not a behaviour test: it proves each value-moving / identity
 * screen references the shared gate, and that no screen still performs the "no biometric →
 * proceed" branch on its own. The behaviour of the gate itself is covered by
 * [SpendAuthPolicyTest]; this exists because the sites were found ungated one at a time (the
 * three Hub posting screens last, BB-2026-10-10-superisme #1), and a new site (or a refactor of an old one)
 * that quietly drops the gate compiles.
 *
 * It reads code, not text: a reference in a comment or a literal is no reference. And it reads
 * what the gate's answer decides — on each screen the answer is, by itself, the condition the
 * screen's value-moving or identity calls stand under, and none of those calls stands anywhere
 * else.
 */
class SpendGateWiringTest {

    private val uiRoot = File("src/main/java/app/aroundtheblock/wallet/ui")

    /** Each gated screen, and the calls on it that move value or sign for an identity. */
    private val gatedCalls = mapOf(
        "wallet/SendScreen.kt" to listOf("viewModel.send", "viewModel.sendDigiDollar"), // DGB send + DigiDollar send
        "asset/AssetSendScreen.kt" to listOf("viewModel.sendAssetTransfer"),            // DigiAsset send
        "digiid/DigiIdConfirmScreen.kt" to listOf("viewModel.authenticate"),            // Digi-ID approve
        "recovery/RecoverFundsScreen.kt" to listOf("vm.sweep", "vm.sweepForeign"),      // native / external / foreign sweep
        "hub/ProfileView.kt" to listOf("viewModel.quickLogin"),                         // Hub quick-login (identity signing)
        "hub/ChatView.kt" to listOf("viewModel.sendMessage"),                           // Hub chat message (identity signing)
        "settings/NodePairConfirmScreen.kt" to listOf("viewModel.pairFromUri"),         // own-node pairing
        "settings/DigiIdSettingsScreen.kt" to listOf("viewModel.change"),               // which key signs in to sites (COINOMI-DIGIID-APP U2)
        "components/CancelSend.kt" to listOf("flow.approve"),                           // "Cancel this send" (TX-QUEUE PR 8)
    )

    private val gatedScreens = gatedCalls.keys.toList()

    /**
     * The screens whose gated calls SPEND. They prompt through `authorizeSpend`, the one entry that
     * refuses a wallet whose history is not complete before any prompt (NATIVE-FOREIGN-FAMILIES;
     * `AccountScanSpendEntryTest` holds that side). The identity screens spend nothing and prompt
     * through `authorize`. A screen on the wrong entry is reported by the tests below: its prompt is
     * "never called".
     */
    private val spendScreens = setOf("wallet/SendScreen.kt", "asset/AssetSendScreen.kt", "recovery/RecoverFundsScreen.kt")

    private fun promptOf(rel: String): String = when (rel) {
        in spendScreens -> "authorizeSpend"
        // A cancel is a spend the send gate does not refuse: it replaces the send the gate waits on (D6).
        "components/CancelSend.kt" -> "authorizeCancel"
        else -> "authorize"
    }

    /** Any call of either entry, on anything. */
    private val anyPrompt = Regex("""\.\s*authorize(?:Spend|Cancel)?\s*\(""")

    /** The screen as code: comments and the text inside literals reference nothing. */
    private fun gate(rel: String): KotlinSourceGate = KotlinSourceGate.of(File(uiRoot, rel).readText())

    @Test
    fun `every value-moving or identity screen goes through rememberSpendAuth`() {
        val missing = gatedScreens.filterNot { rel ->
            val screen = gate(rel)
            screen.calls("rememberSpendAuth").isNotEmpty() && Regex("""\.\s*${promptOf(rel)}\s*\(""").containsMatchIn(screen.code)
        }
        assertTrue("screens that do not consult the shared spend gate: $missing", missing.isEmpty())
    }

    /**
     * Consulting the gate is not enough; its answer has to decide. On every gated screen each
     * `authorize` call is made on the screen's own gate, its answer is the WHOLE condition of a
     * branch — `if (answer) act`, or `if (!answer) return` and then the act — and every call in
     * [gatedCalls] stands under such an answer: one that stands beside it, or after it, is
     * reported. A local function that calls its parameter under the answer (`gated { … }`)
     * passes the answer on to the block it is given.
     */
    @Test
    fun `the gate's answer is, by itself, the condition every gated call stands under`() {
        val gaps = mutableListOf<String>()
        for ((rel, gatedOnThisScreen) in gatedCalls) {
            val screen = gate(rel)
            val holder = Regex("""val\s+(\w+)\s*=\s*rememberSpendAuth\s*\(""").find(screen.code)?.groupValues?.get(1)
            if (holder == null) { gaps += "$rel: the gate is not held in a value the scan can follow"; continue }
            val entry = promptOf(rel)
            val prompts = screen.calls("$holder.$entry")
            if (prompts.isEmpty()) gaps += "$rel: `$holder.$entry(` is never called"
            if (anyPrompt.findAll(screen.code).count() != prompts.size) {
                gaps += "$rel: a prompt is called on something other than `$holder`, or through the other entry than `$entry`"
            }
            val allowed = mutableListOf<IntRange>()
            for (prompt in prompts) {
                val under = screen.guardedBy(prompt)
                if (under == null) {
                    gaps += "$rel: the answer of `${KotlinSourceGate.squeeze(prompt.text)}` is not, by itself, the condition of a branch"
                } else {
                    allowed += under
                }
            }
            // `fun gated(action: () -> Unit)`: when `action()` stands under the answer, so does the block of each `gated { … }`.
            for (passedOn in Regex("""fun\s+(\w+)\s*\(\s*(\w+)\s*:\s*\(\s*\)\s*->\s*Unit\s*\)""").findAll(screen.code).toList()) {
                val (function, parameter) = passedOn.destructured
                val invoked = screen.calls(parameter)
                if (invoked.isEmpty() || !invoked.all { call -> allowed.any { call.range.first in it && call.range.last in it } }) continue
                for (use in Regex("""(?<!\w)$function\s*\{""").findAll(screen.code)) {
                    screen.blockAt(use.range.last)?.let { allowed += it }
                }
            }
            for (callee in gatedOnThisScreen) {
                val calls = screen.calls(callee)
                if (calls.isEmpty()) gaps += "$rel: cannot find `$callee(` — the gate is blind, not clean"
                for (call in calls) {
                    if (allowed.none { call.range.first in it && call.range.last in it }) {
                        val line = screen.code.substring(0, call.range.first).count { it == '\n' } + 1
                        gaps += "$rel:$line: `${KotlinSourceGate.squeeze(call.text)}` does not stand under the gate's answer"
                    }
                }
            }
        }
        assertTrue(gaps.joinToString("\n", prefix = "\n"), gaps.isEmpty())
    }

    @Test
    fun `no screen authenticates with BiometricAuth on its own any more`() {
        // The per-screen biometric branches are exactly where "no biometric → proceed"
        // lived. Three files use BiometricAuth for something other than a spend: unlock
        // (the PIN screen IS the fallback), PIN setup (biometric enrolment) and Security
        // settings (PIN + biometric, stricter). Excluded by name so a fourth is noticed.
        val legitimate = setOf("UnlockScreen.kt", "PinSetupScreen.kt", "SecuritySettingsScreen.kt", "SpendAuth.kt")
        val offenders = uiRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filterNot { it.name in legitimate }
            .filter { it.readText().contains("biometricAuth.authenticate(") }
            .map { it.path }
            .toList()
        assertTrue("screens calling BiometricAuth directly: $offenders", offenders.isEmpty())
    }

    @Test
    fun `the Dialogs host is placed in each gated screen's tree`() {
        val missing = gatedScreens.filterNot { rel ->
            Regex("""\.\s*Dialogs\s*\(\s*\)""").containsMatchIn(gate(rel).code)
        }
        assertTrue("screens whose PIN dialog can never render: $missing", missing.isEmpty())
    }
}
