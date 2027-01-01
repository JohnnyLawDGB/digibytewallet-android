package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.core.digiid.PhraseSource
import app.aroundtheblock.wallet.core.recovery.DerivationProfile
import app.aroundtheblock.wallet.core.recovery.LegacySweepService
import app.aroundtheblock.wallet.core.recovery.PassphraseScanVerdict
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.ui.onboarding.profileUnchecked
import app.aroundtheblock.wallet.ui.onboarding.showsKomodoNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** KOMODO-PHRASE: what the screens say about the Komodo Wallet format and about a sweep split in several. */
class KomodoPhraseScreenTest {

    private val languages = File("src/main/res").listFiles { f -> f.isDirectory && File(f, "strings_wallet.xml").isFile }!!
        .map { File(it, "strings_wallet.xml") }.filter { it.readText().contains("rf_scan_for_funds") }

    private fun text(file: File, key: String) =
        Regex("""<string name="$key">([^<]*)</string>""").find(file.readText())?.groupValues?.get(1)?.replace("\\'", "'")
            ?: error("${file.parentFile.name}: no $key")

    private fun outcome(part: Int, parts: Int, txid: String?) = LegacySweepService.SweepOutcome(
        DerivationProfile.KOMODO, null, txid, 1L, 1, null,
        if (txid == null) LegacySweepService.BroadcastState.FAILED else LegacySweepService.BroadcastState.PENDING,
        part = part, parts = parts,
    )

    @Test fun `a split sweep that stopped is neither submitted nor nothing`() {
        assertEquals(1 to 3, splitProgress(listOf(outcome(1, 3, "a"), outcome(2, 3, null), outcome(3, 3, null))))
        assertNull("all sent", splitProgress(listOf(outcome(1, 2, "a"), outcome(2, 2, "b"))))
        assertNull("none sent", splitProgress(listOf(outcome(1, 2, null), outcome(2, 2, null))))
        assertNull("not split", splitProgress(listOf(outcome(1, 1, "a"), outcome(1, 1, null))))
    }

    @Test fun `too large for the server is not none found, and not a network problem`() {
        val v = EmptyFindings.of(emptyList(), emptyList(), null, null, tooLargePaths = listOf("Komodo Wallet (AtomicDEX)"))
        assertEquals(EmptyFindings.PATHS_TOO_LARGE, v)
        assertTrue(v.incomplete)
        assertEquals(EmptyFindings.PATHS_TOO_LARGE,
            EmptyFindings.of(listOf("x"), listOf("y"), PassphraseScanVerdict.Outcome.NONE_ANYWHERE, null, listOf("z")))
    }

    /** Coins that are there and not shown are never "no recoverable funds". */
    @Test fun `coins left alone are said, and every later step leaves them alone`() {
        val v = EmptyFindings.of(emptyList(), emptyList(), null, null, leftAlone = 3)
        assertEquals(EmptyFindings.COINS_LEFT_ALONE, v)
        assertTrue(v.incomplete)
        val vm = gate("ui/recovery/RecoverFundsViewModel.kt").code
        assertTrue(vm.contains("unsure.dropFrom("))
        assertTrue(vm.contains("unsure.dollars((scanService.state.value as? RecoveryScanService.State.Done)?.digiDollar)"))
        assertTrue(vm.contains("excludeOutpoints = claimedOutpoints + unsure.outpoints(),"))
        assertEquals("both tabs", 2, Regex("""leftAlone = [os]\.leftAlone""").findAll(vm).count())
    }

    @Test fun `a format not looked at is drawn as not checked, one that answered empty is not`() {
        fun result(p: DerivationProfile, addresses: List<String>, reached: Boolean = true) =
            RecoveryScanService.ProfileResult(p, addresses, emptyList(), emptyList(), emptyMap(), reachableBackend = reached)
        assertTrue(profileUnchecked(result(DerivationProfile.KOMODO, emptyList())))
        assertFalse(profileUnchecked(result(DerivationProfile.KOMODO, listOf("D"))))
        assertFalse(profileUnchecked(result(DerivationProfile.BUILT_INS[0], emptyList())))
        assertTrue(profileUnchecked(result(DerivationProfile.BUILT_INS[0], listOf("D"), reached = false)))
    }

    @Test fun `the restore question points a Komodo user at Recover funds`() {
        assertEquals(setOf(PhraseSource.OTHER_WALLET, PhraseSource.NOT_SURE), PhraseSource.entries.filter { showsKomodoNote(it) }.toSet())
        assertFalse(showsKomodoNote(null))
    }

    @Test fun `every language names Komodo where it helps, with the placeholders in place`() {
        assertEquals(13, languages.size)
        for (f in languages) {
            val lang = f.parentFile.name
            for (key in listOf("rf_komodo_note", "rf_phrase_key_skipped", "restore_source_komodo_note", "restore_other_body",
                "restore_nudge_body", "restore_nudge_body_on")) {
                assertTrue("$lang $key", text(f, key).contains("Komodo Wallet (AtomicDEX)"))
            }
            fun holders(key: String) = Regex("""%\d\${'$'}[ds]""").findAll(text(f, key)).map { it.value }.toSortedSet().toList()
            assertEquals(lang, listOf("%1\$s", "%2\$s"), holders("rf_phrase_key_skipped"))
            assertEquals(lang, listOf("%1\$s"), holders("restore_source_komodo_note"))
            for (key in listOf("rf_outside_again", "rf_fail_not_built", "rf_fail_sync_first", "rf_fail_held_for_dd", "rf_fail_held_for_assets")) assertEquals(lang, emptyList<String>(), holders(key))
            assertEquals(lang, listOf("%1\$s"), holders("rf_path_too_large"))
            assertEquals(lang, listOf("%1\$d"), holders("rf_left_alone"))
            assertEquals(lang, listOf("%1\$d", "%2\$s", "%3\$s"), holders("rf_preview"))
            assertEquals(lang, listOf("%1\$d", "%2\$s"), holders("rf_small_left"))
            assertEquals(lang, listOf("%1\$d", "%2\$d"), holders("rf_part"))
            assertEquals(lang, listOf("%1\$d", "%2\$d"), holders("rf_sweep_partly_body"))
            // The entry says what it cannot take.
            assertTrue(lang, text(f, "rf_komodo_note").let { it.contains("12") && it.contains("24") })
        }
    }

    @Test fun `the coin search note does not claim to find Komodo's coins`() {
        for (f in languages) assertFalse(f.parentFile.name, text(f, "restore_source_watch_note").contains("Komodo"))
    }

    private fun gate(path: String) = app.aroundtheblock.wallet.ui.KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/$path").readText())

    /** "Not checked" is said on both screens, on the scan's own word and nothing else. */
    @Test fun `both screens say that Komodo was not checked`() {
        for ((path, condition) in listOf("ui/recovery/RecoverFundsScreen.kt" to "phraseKeySkipped", "ui/onboarding/RecoveryScanScreen.kt" to "state.phraseKeySkipped")) {
            val screen = gate(path)
            val branch = screen.branchesOn(condition).single()
            val said = screen.calls(if ("recovery/Recover" in path) "komodoSkippedText" else "app.aroundtheblock.wallet.ui.recovery.komodoSkippedText")
                .filter { it.range.first in branch }
            assertEquals(path, 1, said.size)
        }
        val vm = gate("ui/recovery/RecoverFundsViewModel.kt").code
        assertEquals("both tabs", 2, Regex("""phraseKeySkipped = [os]\.phraseKeySkipped""").findAll(vm).count())
        assertTrue(gate("ui/recovery/RecoverFundsScreen.kt").code.contains("phraseKeySkipped = s.phraseKeySkipped"))
    }

    /** The wallet's own phrase is read with Komodo's key, and plain parents are not fetched twice. */
    @Test fun `production reads the recovery secret and binds the scan's parents`() {
        val wallet: app.aroundtheblock.wallet.core.WalletManager = io.mockk.mockk()
        io.mockk.every { wallet.loadRecoverySecret() } returns ByteArray(96) { 5 }
        assertEquals(96, app.aroundtheblock.wallet.di.AppModule.provideSeedProvider(wallet).loadSeed()?.size)
        io.mockk.verify(exactly = 0) { wallet.loadBip39Seed() }

        val vm = gate("ui/recovery/RecoverFundsViewModel.kt").code
        assertTrue(Regex("""txidOf = [\w.]*RawTxBinding\.transactionId,""").containsMatchIn(vm))
        assertTrue(Regex("""classifier\.classify\(\s*current\.flatMap \{ it\.utxos \}, [\w.]*suppliedParents\(current\),\s*\)""").containsMatchIn(vm))
    }

    /** The remembered answer is dropped before coins move, after they have, whatever happened, and before each poll. */
    @Test fun `a recovery never leaves the answer from before it`() {
        val vm = gate("ui/recovery/RecoverFundsViewModel.kt").code
        val run = vm.substring(vm.indexOf("private suspend fun runRecovery("), vm.indexOf("private suspend fun moveAndSweep("))
        val order = listOf("scanService.forgetAnswers()", "try {", "return moveAndSweep(", "} finally {", "scanService.forgetAnswers()")
        var at = -1
        for (step in order) { at = run.indexOf(step, at + 1); assertTrue("runRecovery: no $step in its place", at >= 0) }
        assertEquals("moveAndSweep is reached another way", 2, Regex("""\bmoveAndSweep\(""").findAll(vm).count())
        val poll = vm.substring(vm.indexOf("private suspend fun awaitFanOutThenRescan("))
        assertTrue(poll.indexOf("scanService.forgetAnswers()") in 0 until poll.indexOf("scanService.scanFromSeed(seed)"))
    }

    @Test fun `the trial hook exists only in a debug build with the property set`() {
        assertNull(SweepTrial.failBroadcast(debugBuild = false, property = "2"))
        for (off in listOf(null, "", "0", "-1", "x")) assertNull("$off", SweepTrial.failBroadcast(debugBuild = true, property = off))
        val fails = SweepTrial.failBroadcast(debugBuild = true, property = "2\n")!!
        assertEquals(listOf(false, true, false), (1..3).map { fails(it, 3) })
        val trial = gate("ui/recovery/SweepTrial.kt").code
        assertTrue(trial.contains("failBroadcast(BuildConfig.DEBUG, if (BuildConfig.DEBUG) readProperty() else null)"))
        assertEquals("the property is read elsewhere", 2, Regex("""\breadProperty\(""").findAll(trial).count())
    }

    /** What the button does is above the button, and every native read of it is off the main thread. */
    @Test fun `the review is shown before the sweep button and worked out off the main thread`() {
        val screen = File("src/main/java/app/aroundtheblock/wallet/ui/recovery/RecoverFundsScreen.kt").readText()
        val card = screen.indexOf("SweepPreviewCard(preview, ")
        assertTrue(card in 1 until screen.indexOf("text = stringResource(R.string.rf_sweep),"))
        val vm = File("src/main/java/app/aroundtheblock/wallet/ui/recovery/RecoverFundsViewModel.kt").readText()
        assertEquals(2, Regex("""withContext\(Dispatchers\.IO\) \{ review\(""").findAll(vm).count())
        assertEquals("review is called elsewhere", 3, Regex("""\breview\(""").findAll(vm).count())
        assertEquals("countAssetOutpoints is called elsewhere", 2, Regex("""\bcountAssetOutpoints\(""").findAll(vm).count())
    }
}
