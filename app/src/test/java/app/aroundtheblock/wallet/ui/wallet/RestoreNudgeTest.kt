package app.aroundtheblock.wallet.ui.wallet

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The "restored, but no funds found?" card: shown to a restored wallet that has synced and holds
 * nothing, to no other wallet, and never again once dismissed or once the wallet has shown funds.
 * And it only offers the other-formats check: no code of the card starts it.
 */
class RestoreNudgeTest {

    private fun decide(
        restored: Boolean = true,
        synced: Boolean = true,
        walletLoaded: Boolean = true,
        transactionCount: Int = 0,
        balanceSat: Long = 0L,
        digiDollarCents: Long = 0L,
        closed: Boolean = false,
    ) = RestoreNudge.of(restored, synced, walletLoaded, transactionCount, balanceSat, digiDollarCents, closed)

    @Test fun `a restored wallet that synced and holds nothing is shown the card`() {
        assertEquals(RestoreNudge.SHOW, decide())
    }

    @Test fun `a created wallet never sees it`() {
        assertEquals(RestoreNudge.CLOSED, decide(restored = false))
    }

    @Test fun `not before the wallet's own sync has finished`() {
        assertEquals(RestoreNudge.HIDE, decide(synced = false))
    }

    @Test fun `not while the native wallet is not loaded, whose zero counts say nothing`() {
        assertEquals(RestoreNudge.HIDE, decide(walletLoaded = false))
        // And an unloaded wallet's zeros do not close the card either way.
        assertEquals(RestoreNudge.HIDE, decide(walletLoaded = false, synced = false))
    }

    @Test fun `a dismissed card stays away`() {
        assertEquals(RestoreNudge.CLOSED, decide(closed = true))
    }

    @Test fun `a wallet that shows a transaction closes the card for good`() {
        assertEquals(RestoreNudge.CLOSED, decide(transactionCount = 1))
        // Also one that was spent back to nothing, and one found before the sync finished.
        assertEquals(RestoreNudge.CLOSED, decide(transactionCount = 2, balanceSat = 0L))
        assertEquals(RestoreNudge.CLOSED, decide(transactionCount = 1, synced = false))
    }

    @Test fun `a balance of either kind closes it for good`() {
        assertEquals(RestoreNudge.CLOSED, decide(balanceSat = 1L))
        assertEquals(RestoreNudge.CLOSED, decide(digiDollarCents = 100L))
    }

    /** Closed outranks everything: no later state of the wallet reopens the card. */
    @Test fun `once closed, no state of the wallet brings it back`() {
        for (synced in listOf(false, true)) for (loaded in listOf(false, true)) for (txs in listOf(0, 3)) for (sat in listOf(0L, 5L)) {
            val decision = decide(synced = synced, walletLoaded = loaded, transactionCount = txs, balanceSat = sat, closed = true)
            assertEquals("synced=$synced loaded=$loaded txs=$txs sat=$sat", RestoreNudge.CLOSED, decision)
        }
    }

    // ── The stored "closed" is written until it lands ──

    @Test fun `nothing is written while nothing is owed`() {
        var writes = 0
        val w = OwedWrite { writes++; true }
        assertTrue(w.attemptIfOwed())
        assertEquals(0, writes)
    }

    @Test fun `a write that does not land stays owed and is tried again until it lands, then never again`() {
        val answers = ArrayDeque(listOf(false, false, true))
        var writes = 0
        val w = OwedWrite { writes++; answers.removeFirst() }
        w.owe()
        assertFalse(w.attemptIfOwed())
        assertTrue(w.isOwed)
        assertFalse(w.attemptIfOwed())
        assertTrue(w.attemptIfOwed())
        assertFalse(w.isOwed)
        assertTrue(w.attemptIfOwed())
        assertEquals("written again after it landed", 3, writes)
    }

    @Test fun `a write that throws stays owed`() {
        var fail = true
        val w = OwedWrite { if (fail) error("disk") else true }
        w.owe()
        assertFalse(w.attemptIfOwed())
        assertTrue(w.isOwed)
        fail = false
        assertTrue(w.attemptIfOwed())
    }

    /** The close is owed in both ways the card closes, and every poll retries it, also once closed. */
    @Test fun `a close whose write failed is retried by every later poll`() {
        val code = viewModel.code
        val update = code.substring(code.indexOf("private fun updateRestoreNudge("), code.indexOf("fun dismissRestoreNudge("))
        val dismiss = code.substring(code.indexOf("fun dismissRestoreNudge("))
        assertTrue("a poll that closes the card does not owe the write", update.contains("restoreNudgeCloseWrite.owe()"))
        assertTrue("Dismiss does not owe the write", dismiss.substringBefore("private fun pollNativeBalance(").contains("restoreNudgeCloseWrite.owe()"))
        // The retry is the poll's first act, before anything can return or decide.
        val firstRetry = update.indexOf("restoreNudgeCloseWrite.attemptIfOwed()")
        assertTrue(firstRetry >= 0 && firstRetry < update.indexOf("restoreNudgeClosed"))
        assertFalse("a poll can leave before the retry", update.substring(0, firstRetry).contains("return"))
        // The store is written nowhere else: no result is dropped.
        assertEquals(1, viewModel.calls("app.aroundtheblock.wallet.core.wallets.RestoreNudgeStore.close").size)
    }

    // ── Wiring and the privacy rule (source gates: no Compose harness in this repo) ──

    private val main = File("src/main/java/app/aroundtheblock/wallet")
    private val viewModel = KotlinSourceGate.of(File(main, "ui/wallet/WalletViewModel.kt").readText())
    private val screen = KotlinSourceGate.of(File(main, "ui/wallet/WalletScreen.kt").readText())

    @Test fun `the wallet screen shows one card, from the ViewModel's decision`() {
        assertEquals(1, viewModel.calls("RestoreNudge.of").size)
        assertEquals(1, screen.calls("RestoreNudgeBanner").size)
        val banner = screen.calls("RestoreNudgeBanner").single()
        // Design 9.4: the card stays with the trees on (coins may be on a format not tracked), and
        // only "Look in this wallet" goes; the decision itself does not read the trees.
        assertEquals("if (restoreNudgeLookHere) onNavigateWatchAccounts else null", banner.named["onLookHere"])
        assertFalse(viewModel.calls("RestoreNudge.of").single().named.containsKey("accountTreesOff"))
        assertEquals("onNavigateRecoverFunds", banner.named["onCheck"])
        assertEquals("viewModel::dismissRestoreNudge", banner.named["onDismiss"])
        assertEquals("restoreNudgeServer", banner.named["server"])
        // The button is offered only when the setting reads and holds none.
        assertTrue(Regex("""_restoreNudgeLookHere\.value = runCatching \{\s*\(walletManager\.watchedAccounts\(\) as\? app\.aroundtheblock\.wallet\.core\.wallets\.WatchedAccounts\.Read\.Known\)\s*\?\.accounts\?\.isEmpty\(\) == true\s*\}\.getOrDefault\(false\)""").containsMatchIn(viewModel.code))
        assertTrue(screen.code.contains("restoreNudgeBody(server, lookHere = onLookHere != null)"))
        assertTrue(screen.code.contains("if (onLookHere != null) {"))
        // The server named is the one Recover funds would ask.
        assertTrue(viewModel.code.contains("LookupServer.of(dgbNodeClient.endpoint()).name"))
        // Look in this wallet comes first.
        val code = screen.code
        val card = code.substring(code.indexOf("private fun RestoreNudgeBanner("))
        assertTrue(card.indexOf("onClick = onLookHere") in 0 until card.indexOf("onClick = onCheck"))
    }

    @Test fun `look in this wallet opens the account-trees flow once`() {
        val nav = File(main, "ui/navigation/AppNavigation.kt").readText()
        assertTrue(Regex("""onNavigateWatchAccounts\s*=\s*\{\s*navController\.navigate\("watch_accounts"\)\s*\{\s*launchSingleTop\s*=\s*true\s*\}\s*\}""").containsMatchIn(nav))
    }

    /**
     * A wallet that finishes loading or syncing while a poll runs must not have that poll's zeros
     * judged as its own: "loaded" and "synced" are read before the poll's balance and rows.
     */
    @Test fun `loaded and synced are read before the counts they qualify`() {
        val code = viewModel.code
        val poll = code.indexOf("private fun pollNativeBalance(")
        assertTrue(poll >= 0)
        fun at(what: String) = code.indexOf(what, poll).also { assertTrue("the poll has no $what", it >= 0) }
        val loaded = at("val loadedBeforePoll")
        val synced = at("val syncedBeforePoll")
        val counts = listOf("NativeBridge.getBalance(", "NativeBridge.getDigiDollarBalance(", "NativeBridge.getTransactionRows(").map(::at)
        assertTrue("loaded is read after a count", counts.all { loaded < it })
        assertTrue("synced is read after a count", counts.all { synced < it })
        val decided = viewModel.calls("updateRestoreNudge").single { it.range.first > poll }
        assertEquals(listOf("syncedBeforePoll", "loadedBeforePoll"), decided.arguments.take(2))
        assertTrue("the decision is taken before the counts are read", decided.range.first > counts.max())
        // And the values the names promise.
        assertTrue(Regex("""val loadedBeforePoll = nudgeOpen && nativeWalletLoaded\(\)""").containsMatchIn(code))
        assertTrue(Regex("""val syncedBeforePoll = nudgeOpen && prefs\.getBoolean\(""").containsMatchIn(code))
    }

    /** A dismissal is under the same lock as a poll's answer, and closed always hides the card. */
    @Test fun `a dismissal cannot be overwritten by a poll that was already running`() {
        val code = viewModel.code
        val dismiss = code.substring(code.indexOf("fun dismissRestoreNudge("), code.indexOf("/** Live balance").takeIf { it >= 0 } ?: code.length)
        assertTrue(Regex("""synchronized\(restoreNudgeLock\)""").containsMatchIn(dismiss))
        val update = code.substring(code.indexOf("private fun updateRestoreNudge("), code.indexOf("fun dismissRestoreNudge("))
        // Every write of the flow in a poll is inside the lock, after the closed check.
        val lock = update.lastIndexOf("synchronized(restoreNudgeLock)")
        assertTrue(lock >= 0)
        assertEquals("a poll writes the card outside the lock", -1, update.substring(0, lock).indexOf("_restoreNudge.value"))
        assertTrue(update.indexOf("val wasClosed = restoreNudgeClosed == true", lock) in lock until update.indexOf("_restoreNudge.value", lock))
    }

    @Test fun `a double tap opens the Recover funds screen once`() {
        val nav = File(main, "ui/navigation/AppNavigation.kt").readText()
        assertTrue(Regex("""onNavigateRecoverFunds\s*=\s*\{\s*navController\.navigate\("recover_funds"\)\s*\{\s*launchSingleTop\s*=\s*true\s*\}\s*\}""").containsMatchIn(nav))
    }

    /** The check sends the phrase's derived addresses to the lookup service: only the user starts it. */
    @Test fun `nothing on the wallet screen or in its ViewModel runs the other-formats check`() {
        val policy = KotlinSourceGate.of(File(main, "ui/wallet/RestoreNudge.kt").readText())
        for ((name, source) in listOf("WalletViewModel" to viewModel, "WalletScreen" to screen, "RestoreNudge" to policy)) {
            for (word in listOf("RecoveryScanService", "scanFromSeed", "RecoverFundsViewModel", "classifyForeign", "runRecoveryScan",
                    "WatchAccountsViewModel", "WatchAccountsFlow", "addWatchedAccounts", "rebuildForAccounts")) {
                assertFalse("$name reaches the other-formats check ($word)", source.code.contains(word))
            }
        }
    }

    private val languages: List<File> by lazy {
        File("src/main/res").listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!
            .map { File(it, "strings_wallet.xml") }.filter { it.isFile && it.readText().contains("restore_other_body") }
            .also { assertEquals("every supported language", 13, it.size) }
    }

    private fun raw(file: File, key: String): String =
        Regex("""<string name="$key">([^<]*)</string>""").find(file.readText())?.groupValues?.get(1)?.replace("\\'", "'")
            ?: error("${file.parentFile.name}: no $key")

    @Test fun `every language names Securus and keeps the disclosure on the restore screen`() {
        for (file in languages) {
            val value = raw(file, "restore_other_body")
            assertTrue("${file.parentFile.name} does not name Securus", value.contains("Securus"))
            assertTrue("${file.parentFile.name} lost the disclosure", value.contains("DigiScope") && value.contains("api.digiscope.me"))
        }
    }

    /**
     * The card, as drawn by [restoreNudgeBody] from each language's file: it names Securus, both
     * buttons, and the server the check really asks, DigiScope or the user's own, never the other.
     */
    @Test fun `every language's card says what each button does and names the server really asked`() {
        val digiScope = app.aroundtheblock.wallet.ui.recovery.LookupServer.of(
            app.aroundtheblock.wallet.core.reconcile.DgbNodeClient.DEFAULT_BASE_URL,
        ).name
        val own = app.aroundtheblock.wallet.ui.recovery.LookupServer.of("https://node.example:8443/api").name
        for (file in languages) {
            val text: (Int, Array<out Any>) -> String = { id, args ->
                val key = app.aroundtheblock.wallet.R.string::class.java.fields.single { it.getInt(null) == id }.name
                String.format(raw(file, key), *args)
            }
            val lang = file.parentFile.name
            val look = raw(file, "restore_nudge_look_here")
            val check = raw(file, "restore_other_check")
            for (lookHere in listOf(true, false)) {
                val withDigiScope = restoreNudgeBody(digiScope, lookHere, text)
                val withOwn = restoreNudgeBody(own, lookHere, text)
                for (body in listOf(withDigiScope, withOwn)) {
                    assertTrue("$lang: $body", body.contains("Securus") && body.contains(check))
                    // The text mentions "Look in this wallet" exactly when the card offers it.
                    assertEquals("$lang lookHere=$lookHere: $body", lookHere, body.contains(look))
                    assertFalse("$lang: an argument was not filled: $body", body.contains("%"))
                }
                assertTrue("$lang: $withDigiScope", withDigiScope.contains("DigiScope (api.digiscope.me)"))
                assertTrue("$lang: $withOwn", withOwn.contains("node.example:8443"))
                assertFalse("$lang names DigiScope for an own server: $withOwn", withOwn.contains("api.digiscope.me", ignoreCase = true))
                // Once, for the search on the phone (OLD-ACCOUNT-SCAN-WORDS): a DigiAsset it finds is looked up there.
                assertEquals("$lang lookHere=$lookHere: $withOwn", if (lookHere) 1 else 0, Regex("DigiScope").findAll(withOwn).count())
            }
            if (lang != "values") assertFalse("$lang: the button is English", look == "Look in this wallet")
            else for (lookHere in listOf(true, false)) {
                val body = restoreNudgeBody(digiScope, lookHere, text)
                assertFalse("the check does not look at every format: $body", body.contains("every format"))
                assertTrue(body, body.contains("checks more formats"))
            }
        }
    }
}
