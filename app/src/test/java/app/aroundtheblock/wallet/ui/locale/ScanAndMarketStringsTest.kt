package app.aroundtheblock.wallet.ui.locale

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The funds scan's result lines (ReconcileScreen) and the Market's Tor notice (DigistampScreen)
 * read their text from string resources, which exist in every language ([LocaleResourceParityTest]
 * checks the other locales against English). ReconcileScreen as a whole is in
 * [OnboardingHardcodedStringTest]'s list since RECONCILE-SCREEN-I18N; these lines stay pinned here
 * by their English text, and the scan's stages and failures, which that scan cannot see, by name.
 */
class ScanAndMarketStringsTest {

    private val srcRoot = File("src/main/java/app/aroundtheblock/wallet")
    private val english = File("src/main/res/values/strings_wallet.xml").readText()

    /** Key → English text. */
    private val scanStrings = linkedMapOf(
        "reconcile_outputs_found" to "Outputs found on chain",
        "reconcile_found_not_compared" to "Found on chain, not compared",
        "reconcile_in_balance" to "Counted in balance",
        "reconcile_wallet_balance" to "Wallet balance",
        "reconcile_matches_wallet_balance" to "Matches the wallet\\'s balance.",
        "reconcile_does_not_match_wallet_balance" to "Does not match the wallet\\'s balance: see below.",
        "reconcile_held_asset" to "Held for a DigiAsset",
        "reconcile_held_unknown" to "Held: asset state unknown",
        "reconcile_proven_plain" to "Plain DGB, spendable after restart",
        "reconcile_digidollar_outputs" to "DigiDollar outputs",
        "reconcile_immature" to "Immature (not yet spendable)",
        "reconcile_pending" to "Pending in the wallet",
        "reconcile_not_in_wallet" to "Not in this wallet",
        "reconcile_wallet_only" to "In the wallet, not reported by the node",
        "reconcile_no_missing_funds" to "No missing funds found.",
        // The history half refused or failed, or the wallet too large for the server: said, never left out.
        "reconcile_incomplete_title" to "Scan incomplete",
        "reconcile_history_not_read" to "The address history could not be read, so this scan checked unspent coins only. " +
            "A missing DigiDollar or DigiAsset transaction would not show here. Try again later.",
        "reconcile_history_partial" to "The address history could not be checked in full. A missing DigiDollar or " +
            "DigiAsset transaction may not show here. Try again later.",
        "reconcile_history_partial_rescan" to "The address history could not be checked in full. A missing DigiDollar or " +
            "DigiAsset transaction may not show here.",
        "reconcile_history_too_large" to "This wallet\\'s address history is too large for the lookup server, so this scan " +
            "checked unspent coins only. A missing DigiDollar or DigiAsset transaction would not show here.",
        "reconcile_fail_too_large" to "This wallet is too large for the lookup server, so the scan could not finish. This is " +
            "not a network problem, and your coins are not affected. “%1\$s” below looks for missing transactions without that server.",
        "reconcile_txs_already_in_wallet" to "Transactions already in wallet",
        "reconcile_txs_not_added" to "Transactions not added (not this wallet\\'s)",
        "reconcile_stage_comparing" to "Comparing with the wallet…",
        "reconcile_rebuild_body" to "If confirmations, ordering, or balance still look wrong, this clears the local " +
            "transaction cache and re-scans the whole chain with compact filters — re-detecting and block-stamping " +
            "every transaction from on-chain data. Your seed and coins are untouched; everything is rebuilt from " +
            "the chain. The app restarts and the rescan runs from your wallet\\'s birth, so it takes a while to finish.",
        "reconcile_rebuild_in_progress" to "Rebuilding — clearing cache, restarting…",
        "reconcile_rebuild_button" to "Full rebuild from chain (rescan)",
        // the rebuild's confirm label is the rescan-from-a-height one, a single copy
        "reconcile_unprovable_confirm" to "Tap again to confirm — clears the cache and restarts",
        // A rebuild that stopped before clearing anything (BRChainRebuild.h's stop rules) says so.
        "reconcile_rebuild_not_started" to "Nothing was rebuilt. A step the rebuild needs did not complete, so " +
            "nothing was cleared and your wallet is as it was. Try again.",
    )

    private val marketStrings = linkedMapOf(
        "market_tor_notice_title" to "Market is not routed through Tor",
        "market_tor_notice_body" to "Market is not routed through Tor; the site will see your IP address.",
        "market_tor_notice_continue" to "Continue",
    )

    private fun englishText(key: String): String? =
        Regex("""<string name="$key">(.*?)</string>""").find(english)?.groupValues?.get(1)

    private fun literals(rel: String): Set<String> {
        val gate = KotlinSourceGate.of(File(srcRoot, rel).readText())
        return Regex(""""((?:[^"\\]|\\.)*)"""").findAll(gate.written).map { it.groupValues[1] }.toSet()
    }

    @Test fun `every key exists in English with its text`() {
        for ((key, text) in scanStrings + marketStrings) {
            assertEquals("English text of $key", text, englishText(key))
        }
    }

    /**
     * SEND-GATE-SET: the scan's comparison lines show the set the wallet's balance sums, which includes a
     * coin someone else sent that has not confirmed and that no send spends. A label calling that figure
     * "spendable" would disagree with the sender, so the lines are worded as balance, in every language,
     * and the keys that called it spendable are gone.
     */
    @Test fun `the scan's balance lines are not called spendable`() {
        val retired = listOf("reconcile_spendable", "reconcile_wallet_spendable",
            "reconcile_matches_wallet", "reconcile_does_not_match_wallet")
        val res = File("src/main/res")
        val files = res.listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!
            .map { File(it, "strings_wallet.xml") }.filter { it.exists() }
        assertTrue("no strings_wallet.xml found — the gate is blind", files.size >= 13)
        for (f in files) {
            val text = f.readText()
            for (key in retired) assertTrue("${f.parentFile.name} still defines $key", !text.contains("name=\"$key\""))
        }
        val screen = File(srcRoot, "ui/settings/ReconcileScreen.kt").readText()
        for (key in retired) assertTrue("ReconcileScreen still uses R.string.$key", !Regex("""R\.string\.$key\b""").containsMatchIn(screen))
        for (key in listOf("reconcile_in_balance", "reconcile_wallet_balance", "reconcile_matches_wallet_balance",
                           "reconcile_does_not_match_wallet_balance")) {
            val en = englishText(key)
            assertTrue("English $key is missing", en != null)
            assertTrue("English $key calls the balance spendable: $en", !en!!.contains("pendable", ignoreCase = true))
        }
    }

    @Test fun `the scan result reads its lines from resources`() {
        val rel = "ui/settings/ReconcileScreen.kt"
        val source = File(srcRoot, rel).readText()
        val left = literals(rel)
        for ((key, text) in scanStrings) {
            val plain = text.replace("\\'", "'")
            assertTrue("$rel still shows \"$plain\" as a literal", plain !in left)
            assertTrue("$rel does not use R.string.$key", source.contains("R.string.$key"))
        }
    }

    /**
     * The scan's progress line and its failure reason are built in `:core`, which has no string
     * resources, so the hardcoded-string scan of the screen cannot see them: the screen only shows
     * a variable. The service therefore NAMES each stage and each failure it knows, and the screen
     * words them. A stage or failure given as text would reach the screen in English only.
     */
    @Test fun `every scan stage and known failure is named by the service and worded by the screen`() {
        val service = File("../core/src/main/java/app/aroundtheblock/wallet/core/reconcile/ChainReconciliationService.kt").readText()
        val freeText = Regex("""State\.(Scanning|Failed)\(\s*(\w+\s*=\s*)?"[^"]*"""").findAll(service).map { it.value }.toList()
        assertTrue("the service gives a stage or a failure as English text: $freeText", freeText.isEmpty())

        val screen = File(srcRoot, "ui/settings/ReconcileScreen.kt").readText()
        for (enumName in listOf("Stage", "Failure")) {
            val names = Regex("""enum class $enumName \{([^}]*)\}""").find(service)?.groupValues?.get(1)
                ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            assertTrue("the service does not name its ${enumName.lowercase()}s", names.size >= 3)
            for (name in names) {
                assertTrue("the screen does not word $enumName.$name",
                    Regex("""$enumName\.$name\s*->\s*(stringResource|pluralStringResource)\(""").containsMatchIn(screen))
            }
        }
        assertTrue("the service does not name its comparing stage",
            Regex("""State\.Scanning\(\s*Stage\.COMPARING\b""").containsMatchIn(service))
    }

    @Test fun `the Market notice reads its text from resources`() {
        val screen = File(srcRoot, "ui/digistamp/DigistampScreen.kt").readText()
        for (constant in listOf("MarketTorNotice.TITLE", "MarketTorNotice.BODY", "MarketTorNotice.CONTINUE")) {
            assertTrue("DigistampScreen still shows $constant", !screen.contains(constant))
        }
        for (key in marketStrings.keys) {
            assertTrue("DigistampScreen does not use R.string.$key", screen.contains("R.string.$key"))
        }
    }
}
