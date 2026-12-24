package app.aroundtheblock.wallet.ui.settings

import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.Change
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.HubEnd
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.Result
import app.aroundtheblock.wallet.core.digiid.DigiScopeIdentityKind
import app.aroundtheblock.wallet.core.digiid.PhraseSource
import app.aroundtheblock.wallet.core.digiid.SiteKeyRoot
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore.Read
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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

/**
 * COINOMI-DIGIID-APP U2, Settings → Digi-ID, through the view-model: what the switch and the row
 * "Site sign-in keys" show for each kind of wallet, which warning the dialog carries, and what the
 * screen says when a step fails. The action itself, over real stores, is the core's
 * `CoinomiSignInChangeTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoinomiSignInToggleTest {

    private val both = WatchedAccount.entries.toSet()
    private var stored: Read = Read.Known(WalletIdentityProperties.UPGRADE_ROW)
    private var hasRecord = true
    private val applies: (Change) -> Result = { c ->
        stored = Read.Known(c.appliedTo((stored as Read.Known).properties)!!); Result.CHANGED
    }
    private var answer: (Change) -> Result = applies
    private val asked = mutableListOf<Change>()
    private val notices = MutableStateFlow<DigiIdNotice?>(null)

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm(change: suspend (Change) -> Result = { c -> asked += c; answer(c) }) = DigiIdSettingsViewModel(
        read = { stored },
        hasRecord = { hasRecord },
        change = change,
        walletName = { "Savings" },
        io = Dispatchers.Unconfined,
        notices = notices,
    )

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!test() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(what, test())
    }

    private fun shownFor(properties: WalletIdentityProperties): DigiIdSettingsViewModel.Shown {
        stored = Read.Known(properties)
        return vm().also { it.refresh() }.shown.value!!
    }

    private fun row(root: SiteKeyRoot, scope: DigiScopeIdentityKind, watched: Set<WatchedAccount> = emptySet(), previous: SiteKeyRoot? = null) =
        WalletIdentityProperties(root, scope, watched, previous)

    // ── the switch and the row, for each kind of wallet ───────────────────

    @Test fun `the switch and the row for each kind of wallet, and which warning the switch carries`() {
        data class Case(
            val what: String, val row: WalletIdentityProperties,
            val switch: DigiIdSwitch, val allSites: Boolean, val keys: SiteKeysRow, val root: SiteKeyRoot,
        )
        val cases = listOf(
            Case("created here", WalletIdentityProperties.forCreated(), DigiIdSwitch.OFF, true, SiteKeysRow.CAN_CHANGE, SiteKeyRoot.DIGIBYTE),
            Case("restored as HoldFast", WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST), DigiIdSwitch.OFF, true, SiteKeysRow.CAN_CHANGE, SiteKeyRoot.DIGIBYTE),
            Case("restored as Not sure", WalletIdentityProperties.forRestored(PhraseSource.NOT_SURE), DigiIdSwitch.OFF, true, SiteKeysRow.CAN_CHANGE, SiteKeyRoot.DIGIBYTE),
            Case("restored as Coinomi", WalletIdentityProperties.forRestored(PhraseSource.COINOMI), DigiIdSwitch.ON, false, SiteKeysRow.SWITCH_ON, SiteKeyRoot.STANDARD),
            Case("restored as Another wallet", WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET), DigiIdSwitch.OFF, false, SiteKeysRow.CAN_CHANGE, SiteKeyRoot.STANDARD),
            Case("upgraded from before the properties", WalletIdentityProperties.UPGRADE_ROW, DigiIdSwitch.OFF, true, SiteKeysRow.CAN_CHANGE, SiteKeyRoot.DIGIBYTE),
            Case("turned on from the app's own keys", row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE), DigiIdSwitch.ON, true, SiteKeysRow.SWITCH_ON, SiteKeyRoot.STANDARD),
            Case("turned on from the standard keys", row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, both, SiteKeyRoot.STANDARD), DigiIdSwitch.ON, false, SiteKeysRow.SWITCH_ON, SiteKeyRoot.STANDARD),
            // No path makes this pair. If a record holds it the switch reads Off and the row stays shut.
            Case("the app's keys with a per-site DigiScope identity", row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SITE), DigiIdSwitch.OFF, true, SiteKeysRow.SITE_UNDER_APP_KEYS, SiteKeyRoot.DIGIBYTE),
        )
        for (c in cases) {
            val shown = shownFor(c.row)
            assertEquals(c.what, c.switch, shown.switch)
            assertEquals("${c.what}: the all-sites warning shows exactly when the site-key root changes", c.allSites, shown.changesEverySite)
            assertEquals(c.what, c.keys, shown.siteKeys)
            assertEquals(c.what, c.root, shown.siteKeyRoot)
            assertEquals(c.what, "Savings", shown.walletName)
            assertTrue(c.what, shown.switch.canChange)
        }
    }

    /** Review round 2, item 7: "turn the switch off" is not said to a wallet whose switch is off. */
    @Test fun `a locked row gives a reason that is true for its state`() {
        assertNull(SiteKeysRow.CAN_CHANGE.reason)
        assertEquals(R.string.digiid_site_keys_locked, SiteKeysRow.SWITCH_ON.reason)
        assertEquals(R.string.digiid_site_keys_unsupported, SiteKeysRow.SITE_UNDER_APP_KEYS.reason)
        val odd = shownFor(row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SITE))
        assertEquals("the switch is off, so the reason must not ask to turn it off", DigiIdSwitch.OFF, odd.switch)
        assertEquals(R.string.digiid_site_keys_unsupported, odd.siteKeys.reason)
        assertFalse(odd.siteKeys.canChange)
        val screen = File(main, "ui/settings/DigiIdSettingsScreen.kt").readText()
        assertTrue("the screen shows a reason of its own choosing", screen.contains("siteKeys.reason?.let"))
        assertFalse(screen.contains("R.string.digiid_site_keys_locked"))
    }

    /** Review round 2, item 3: the app's own keys are named as the restore question names them. */
    @Test fun `the app's own keys carry the restore question's words, with the app's name as the argument`() {
        val screen = code("ui/settings/DigiIdSettingsScreen.kt")
        assertEquals(1, screen.calls("stringResource").count { it.arguments.firstOrNull() == "R.string.restore_source_holdfast" && it.arguments.getOrNull(1) == "stringResource(R.string.app_name_display)" })
        val strings = File("src/main/res/values/strings_wallet.xml").readText()
        assertFalse("a second name for the same keys", strings.contains("digiid_site_keys_digibyte"))
    }

    @Test fun `the warning's text is the all-sites one exactly when the root changes`() {
        assertEquals(R.string.digiid_change_all_sites, changeBody(changesEverySite = true))
        assertEquals(R.string.digiid_change_scope_only, changeBody(changesEverySite = false))
    }

    @Test fun `a setting that cannot be read disables both controls and is never written`() {
        for (keys in listOf(setOf("digiid_site_key_root"), setOf("watched_accounts"))) {
            stored = Read.Unreadable(keys)
            val vm = vm().also { it.refresh() }
            val shown = vm.shown.value!!
            assertEquals(DigiIdSwitch.UNREADABLE, shown.switch)
            assertEquals(SiteKeysRow.UNREADABLE, shown.siteKeys)
            assertFalse(shown.switch.canChange || shown.siteKeys.canChange)

            vm.change(Change.CoinomiSignIn(true)); vm.change(Change.CoinomiSignIn(false))
            SiteKeyRoot.entries.forEach { vm.change(Change.SiteKeys(it)) }

            assertEquals("the change ran over a setting that cannot be read", emptyList<Change>(), asked)
        }
    }

    @Test fun `no wallet record, or a read that throws, shows the disabled controls`() {
        hasRecord = false
        assertEquals(DigiIdSwitch.UNREADABLE, vm().also { it.refresh() }.shown.value!!.switch)
        hasRecord = true
        val throwing = DigiIdSettingsViewModel({ throw IllegalStateException() }, { true }, { Result.CHANGED }, { null }, Dispatchers.Unconfined, notices)
        assertEquals(DigiIdSwitch.UNREADABLE, throwing.also { it.refresh() }.shown.value!!.switch)
    }

    // ── the change ────────────────────────────────────────────────────────

    @Test fun `each transition through the view-model ends on the table's row, with no notice`() {
        val on = row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE)
        val vm = vm().also { it.refresh() }

        vm.change(Change.CoinomiSignIn(true))
        until("the change finished") { !vm.running.value && vm.shown.value?.switch == DigiIdSwitch.ON }
        assertEquals(Read.Known(on), stored)
        assertNull(vm.notice.value)

        vm.change(Change.CoinomiSignIn(false))
        until("the change finished") { !vm.running.value && vm.shown.value?.switch == DigiIdSwitch.OFF }
        assertEquals(Read.Known(WalletIdentityProperties.UPGRADE_ROW), stored)

        vm.change(Change.SiteKeys(SiteKeyRoot.STANDARD))
        until("the change finished") { !vm.running.value && vm.shown.value?.siteKeyRoot == SiteKeyRoot.STANDARD }
        assertEquals(Read.Known(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED)), stored)
        assertEquals(listOf(Change.CoinomiSignIn(true), Change.CoinomiSignIn(false), Change.SiteKeys(SiteKeyRoot.STANDARD)), asked)
    }

    @Test fun `asking for what a control already shows runs nothing`() {
        val vm = vm().also { it.refresh() }
        vm.change(Change.CoinomiSignIn(false))
        vm.change(Change.SiteKeys(SiteKeyRoot.DIGIBYTE))
        assertEquals(emptyList<Change>(), asked)
    }

    @Test fun `the row cannot be asked while the switch is on`() {
        stored = Read.Known(WalletIdentityProperties.forRestored(PhraseSource.COINOMI))
        val vm = vm().also { it.refresh() }
        SiteKeyRoot.entries.forEach { vm.change(Change.SiteKeys(it)) }
        assertEquals(emptyList<Change>(), asked)
    }

    @Test fun `each failed step leaves the controls where they were and says what was ended`() {
        val texts = mapOf(
            Result.HUB_NOT_ENDED to R.string.digiid_change_failed_hub,
            Result.HUB_CACHE_NOT_CLEARED to R.string.digiid_change_failed_chat,
            Result.MARKET_NOT_ENDED to R.string.digiid_change_failed_market,
            Result.MARKET_NOT_ENDED_HUB_UNTOUCHED to R.string.digiid_change_failed_market_only,
            Result.NOT_COMMITTED to R.string.digiid_change_failed,
            Result.NOT_COMMITTED_MARKET_ENDED to R.string.digiid_change_failed_both,
            Result.NOT_COMMITTED_ONLY_MARKET_ENDED to R.string.digiid_change_failed_market_out,
            Result.UNREADABLE to R.string.digiid_settings_unreadable,
            Result.NOT_ALLOWED to R.string.digiid_site_keys_locked,
        )
        for ((result, text) in texts) {
            stored = Read.Known(WalletIdentityProperties.UPGRADE_ROW)
            answer = { result }
            val vm = vm().also { it.refresh() }

            vm.change(Change.CoinomiSignIn(true))
            until("$result: the change finished") { !vm.running.value && vm.notice.value != null }

            assertEquals("$result", text, vm.notice.value!!.text)
            assertEquals("$result: the switch moved", DigiIdSwitch.OFF, vm.shown.value!!.switch)
        }
        assertEquals("a result with no text of its own here", Result.entries.toSet() - Result.CHANGED - Result.ALREADY, texts.keys)
    }

    /** Review round 2: the row's texts say nothing of a Hub sign-out, which the row does not do. */
    @Test fun `the row's texts do not speak of signing out of the Hub`() {
        val strings = File("src/main/res/values/strings_wallet.xml").readText()
        fun text(key: String) = Regex("""<string name="$key">(.*?)</string>""").find(strings)!!.groupValues[1]
        for (key in listOf("digiid_change_failed_market_only", "digiid_change_failed_market_out")) {
            assertFalse("$key: ${text(key)}", text(key).contains("Hub"))
        }
        assertFalse(text("digiid_site_keys_body").contains("signed out of the Hub"))
        assertTrue(text("digiid_site_keys_body").contains("signed out of the Market"))
        assertTrue("the chat-cache text says the user is signed out", text("digiid_change_failed_chat").contains("signed out of the Hub"))
        assertFalse("and does not say the sign-in is still on the phone", text("digiid_change_failed_chat").contains("could not be removed"))
    }

    @Test fun `every result has its own notice, and success has none`() {
        assertNull(noticeFor(Result.CHANGED))
        assertNull(noticeFor(Result.ALREADY))
        val failures = Result.entries - Result.CHANGED - Result.ALREADY
        assertEquals("two results share a notice", failures.size, failures.mapNotNull(::noticeFor).toSet().size)
        assertEquals("two notices share a text", DigiIdNotice.entries.size, DigiIdNotice.entries.map { it.text }.toSet().size)
    }

    /** A step that throws past the action's own handling: nothing is claimed about which sessions ended. */
    @Test fun `a change that stops at an unknown step says so, and not that the Hub was signed out`() {
        answer = { throw IllegalStateException("unknown") }
        val vm = vm().also { it.refresh() }
        vm.change(Change.CoinomiSignIn(true))
        until("the change finished") { !vm.running.value && vm.notice.value != null }
        assertEquals(DigiIdNotice.UNKNOWN, vm.notice.value)
        assertEquals(R.string.digiid_change_unknown, vm.notice.value!!.text)
    }

    @Test fun `a notice is cleared by the next change`() {
        answer = { Result.NOT_COMMITTED }
        val vm = vm().also { it.refresh() }
        vm.change(Change.CoinomiSignIn(true))
        until("failed") { vm.notice.value == DigiIdNotice.COMMIT }
        answer = applies
        vm.change(Change.CoinomiSignIn(true))
        until("changed") { vm.shown.value?.switch == DigiIdSwitch.ON }
        assertNull(vm.notice.value)
    }

    /** A lock replaces the screen and its view-model; the unlock reopens the screen (`LockGatePolicy`). */
    @Test fun `a notice outlives the view-model that raised it, so it is still there after a lock`() {
        answer = { Result.NOT_COMMITTED_MARKET_ENDED }
        val first = vm().also { it.refresh() }
        first.change(Change.CoinomiSignIn(true))
        until("failed") { first.notice.value == DigiIdNotice.COMMIT_BOTH }

        val reopened = vm().also { it.refresh() }

        assertEquals(DigiIdNotice.COMMIT_BOTH, reopened.notice.value)
        val vmSource = File(main, "ui/settings/DigiIdSettingsViewModel.kt").readText()
        assertTrue("the app's view-model keeps the notice in itself", vmSource.contains("notices: MutableStateFlow<DigiIdNotice?> = DigiIdSettingsNotices.current"))
        assertFalse("the app passes its own holder", Regex("""notices\s*=""").containsMatchIn(KotlinSourceGate.of(vmSource).code))
    }

    /**
     * A lock while a change runs clears the view-model and cancels it mid-way. Sessions may have been
     * ended by then, so the reopened screen must say the change did not finish.
     */
    @Test fun `a change a lock interrupts leaves a notice for the reopened screen`() {
        val reached = CompletableDeferred<Unit>()
        val vm = vm(change = { reached.complete(Unit); awaitCancellation() }).also { it.refresh() }
        vm.change(Change.CoinomiSignIn(true))
        until("the change is running") { reached.isCompleted && vm.running.value }
        assertNull("nothing is said while it runs", notices.value)

        vm.viewModelScope.cancel()

        until("the interrupted change ended") { !vm.running.value }
        assertEquals(DigiIdNotice.UNKNOWN, vm().notice.value)
    }

    /** The lock lands after the change came to an answer: that answer is what is said, not "did not finish". */
    @Test fun `a change that had its answer when the lock came keeps that answer`() {
        for ((result, said) in listOf(Result.CHANGED to null, Result.NOT_COMMITTED to DigiIdNotice.COMMIT)) {
            notices.value = null
            lateinit var vm: DigiIdSettingsViewModel
            vm = vm(change = { vm.viewModelScope.cancel(); result }).also { it.refresh() }
            vm.change(Change.CoinomiSignIn(true))
            until("ended") { !vm.running.value }
            assertEquals("$result", said, vm().notice.value)
        }
    }

    // ── when a notice is dropped (review round 2, item 6) ─────────────────

    private fun legs(vararg routes: String?): DigiIdNoticeLeg? =
        routes.fold<String?, DigiIdNoticeLeg?>(null) { leg, route -> digiIdNoticeLeg(leg, route, "settings_digiid", "unlock", "wallet") }

    @Test fun `a notice lives along the lock's own way back to the screen`() {
        assertEquals(DigiIdNoticeLeg.ON_SCREEN, legs("settings_digiid"))
        assertEquals(DigiIdNoticeLeg.LOCKED, legs("settings_digiid", "unlock"))
        assertEquals(DigiIdNoticeLeg.UNLOCKED, legs("settings_digiid", "unlock", "wallet"))
        assertEquals(DigiIdNoticeLeg.ON_SCREEN, legs("settings_digiid", "unlock", "wallet", "settings_digiid"))
        assertEquals("a second lock on the way", DigiIdNoticeLeg.LOCKED, legs("settings_digiid", "unlock", "unlock"))
        assertEquals("no destination yet changes nothing", DigiIdNoticeLeg.ON_SCREEN, legs("settings_digiid", null))
    }

    @Test fun `leaving the screen by any other route drops the notice`() {
        val left = listOf(
            listOf("settings_digiid", "settings"),                              // Back, the top-bar arrow
            listOf("settings_digiid", "wallet"),                                // a tab, with no lock in between
            listOf("settings_digiid", "digiid_confirm/{uri}"),                  // a digiid: link while the screen is open
            listOf("settings_digiid", "unlock", "wallet", "digiid_confirm/{uri}"), // a link kept through the unlock
            listOf("settings_digiid", "unlock", "wallet", "hub"),               // unlocked, then somewhere else
            listOf("settings_digiid", "unlock", "onboarding"),                  // wiped at the unlock
            listOf("wallet", "unlock"),                                         // a lock that did not start on the screen
        )
        for (path in left) assertNull("$path", legs(*path.toTypedArray()))
        assertNull("once dropped, the way back does not bring it back as held", legs("settings_digiid", "settings", "unlock"))
        // Review round 3, 3b: the lock's way back is walked once. A second lock, on the wallet home
        // the first unlock landed on, is a lock on the wallet home: nothing resumes the screen from it.
        assertNull("a lock on the wallet home kept the notice", legs("settings_digiid", "unlock", "wallet", "unlock"))
        assertNull(legs("settings_digiid", "unlock", "wallet", "unlock", "wallet"))
    }

    @Test fun `the navigation drops the notice on every change of destination, by that rule`() {
        val nav = code("ui/navigation/AppNavigation.kt")
        val rule = nav.calls("app.aroundtheblock.wallet.ui.settings.digiIdNoticeLeg").single()
        assertEquals("currentRoute", rule.arguments[1])
        assertEquals("\"settings_digiid\"", rule.named["digiIdRoute"])
        assertEquals("\"unlock\"", rule.named["unlockRoute"])
        assertEquals("Screen.Wallet.route", rule.named["homeRoute"])
        assertTrue(Regex("""LaunchedEffect\(currentRoute\)\s*\{\s*digiIdNoticeLeg\s*=""").containsMatchIn(nav.code))
        assertTrue(nav.code.contains("if (digiIdNoticeLeg == null) app.aroundtheblock.wallet.ui.settings.DigiIdSettingsNotices.current.value = null"))
        val screen = File(main, "ui/settings/DigiIdSettingsScreen.kt").readText()
        assertFalse("the screen clears the notice itself, which only covers the routes it knows", screen.contains("dismissNotice"))
    }

    // ── ending the Hub session on the phone ───────────────────────────────

    @Test fun `the Hub session is ended socket first, then the token, then the cached messages`() {
        val calls = mutableListOf<String>()
        val ended = runBlocking {
            endHubSessionOnPhone({ calls += "socket" }, { calls += "token"; true }, { calls += "cache" })
        }
        assertEquals(HubEnd.ENDED, ended)
        assertEquals(listOf("socket", "token", "cache"), calls)
    }

    @Test fun `each part that fails is told apart, and every part is still attempted`() {
        data class Case(val what: String, val socket: () -> Unit, val token: () -> Boolean, val cache: suspend () -> Unit, val end: HubEnd)
        val ok = { }
        val cases = listOf(
            Case("the token erase is not confirmed", ok, { false }, { }, HubEnd.NOT_ENDED),
            Case("the token erase throws", ok, { throw IllegalStateException() }, { }, HubEnd.NOT_ENDED),
            // The user IS signed out here: only the saved messages remain, and the text must say that.
            Case("the cached messages cannot be deleted", ok, { true }, { throw IllegalStateException("db") }, HubEnd.ENDED_CACHE_KEPT),
            Case("neither the erase nor the cache", ok, { false }, { throw IllegalStateException("db") }, HubEnd.NOT_ENDED),
            Case("the socket throws", { throw IllegalStateException() }, { true }, { }, HubEnd.NOT_ENDED),
        )
        for (c in cases) {
            val calls = mutableListOf<String>()
            val ended = runBlocking {
                endHubSessionOnPhone({ calls += "socket"; c.socket() }, { calls += "token"; c.token() }, { calls += "cache"; c.cache() })
            }
            assertEquals(c.what, c.end, ended)
            assertEquals(c.what, listOf("socket", "token", "cache"), calls)
        }
    }

    // ── source gates: the wiring a JVM test cannot run ────────────────────

    private val main = File("src/main/java/app/aroundtheblock/wallet")
    private fun code(rel: String) = KotlinSourceGate.of(File(main, rel).readText())

    @Test fun `the app builds the change from this wallet's own manager, Hub client, socket and message cache`() {
        val vm = code("ui/settings/DigiIdSettingsViewModel.kt")
        val built = vm.calls("CoinomiSignInChange").single()
        assertEquals("walletManager::identityProperties", built.named["read"])
        assertEquals("CoinomiSignInChange.committer(walletManager)", built.named["commit"])
        assertEquals("digiScopeClient::releaseLogins", built.named["releaseHub"])
        val hub = vm.calls("endHubSessionOnPhone", built.valueRange("endHubSession")!!).single()
        assertEquals("hubWebSocket::disconnect", hub.named["closeSocket"])
        assertEquals("{ digiScopeClient.logoutConfirmed(holdLogins = true) }", hub.named["logoutAndHold"])
        assertEquals("cachedMessageDao::deleteAll", hub.named["clearCachedMessages"])
        assertEquals("the unchecked logout is used", 0, vm.calls("digiScopeClient.logout").size)
        val market = built.valueRange("endMarketSession")!!
        assertEquals(1, vm.calls("MarketSessionEnd.onDevice", market).size)
        assertTrue("the WebView calls are not made on the main thread", "Dispatchers.Main" in vm.code.substring(market))
    }

    /**
     * Review round 1: the gate's wiring test is satisfied by a control that asks for the PIN at once.
     * The warning is not optional: the prompt is reached only from the dialog's confirm button, and a
     * control only opens the dialog.
     */
    @Test fun `no control reaches the PIN prompt or the change without the dialog`() {
        val screen = code("ui/settings/DigiIdSettingsScreen.kt")
        val dialog = screen.calls("AlertDialog").single()
        val confirm = dialog.valueRange("confirmButton")!!
        val prompts = screen.calls("spendAuth.authorize")
        assertEquals("one prompt, for both controls", 1, prompts.size)
        assertTrue("the prompt is not in the dialog's confirm button", prompts.all { it.range.first in confirm && it.range.last in confirm })
        val changes = screen.calls("viewModel.change")
        assertTrue("the change is not in the dialog's confirm button", changes.isNotEmpty() && changes.all { it.range.first in confirm })
        // Each control only records what was asked.
        val switch = screen.calls("Switch").single()
        assertEquals("{ asking = Change.CoinomiSignIn(it) }", switch.named["onCheckedChange"])
        val opens = Regex("""asking\s*=\s*Change\.""").findAll(screen.code).count()
        assertEquals("the switch and the row each open the dialog, and nothing else does", 2, opens)
        assertTrue("the dialog is shown only for something asked", Regex("""asking\?\.let\s*\{\s*change\s*->""").containsMatchIn(screen.code))
        assertTrue("the dialog is not inside the asked-for block", dialog.range.first > screen.code.indexOf("asking?.let"))
    }

    @Test fun `the route and the row are there, and the row is under Security`() {
        val nav = File(main, "ui/navigation/AppNavigation.kt").readText()
        assertTrue(nav.contains("composable(\"settings_digiid\")"))
        assertTrue("the route is not in the full-screen list", Regex("""fullScreenRoutes = setOf\([^)]*"settings_digiid"""").containsMatchIn(nav))
        val settings = File(main, "ui/settings/SettingsScreen.kt").readText()
        val security = settings.substring(settings.indexOf("R.string.set_cat_security"), settings.indexOf("R.string.set_cat_network"))
        assertTrue(security.contains("R.string.set_digiid") && security.contains("\"settings_digiid\""))
    }

    @Test fun `nothing on the screen or in the view-model logs`() {
        for (rel in listOf("ui/settings/DigiIdSettingsScreen.kt", "ui/settings/DigiIdSettingsViewModel.kt", "MarketSessionEnd.kt")) {
            val logged = Regex("""Log\.\w+\(([^)]*)\)""").findAll(File(main, rel).readText()).map { it.groupValues[1] }.toList()
            assertTrue("$rel logs a value: $logged", logged.none { "$" in it && "simpleName" !in it })
        }
    }
}
