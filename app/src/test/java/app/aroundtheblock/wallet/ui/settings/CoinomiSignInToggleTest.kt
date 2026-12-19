package app.aroundtheblock.wallet.ui.settings

import app.aroundtheblock.wallet.R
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

/**
 * COINOMI-DIGIID-APP U2, Settings → Digi-ID, through the view-model: what the switch shows for each
 * kind of wallet, which warning the dialog carries, and what the screen says when a step fails.
 * The action itself, over real stores, is the core's `CoinomiSignInChangeTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoinomiSignInToggleTest {

    private val both = WatchedAccount.entries.toSet()
    private var stored: Read = Read.Known(WalletIdentityProperties.UPGRADE_ROW)
    private var hasRecord = true
    private var answer: (Boolean) -> Result = { on ->
        stored = Read.Known((stored as Read.Known).properties.withCoinomiSignIn(on)); Result.CHANGED
    }
    private val asked = mutableListOf<Boolean>()

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm() = DigiIdSettingsViewModel(
        read = { stored },
        hasRecord = { hasRecord },
        change = { on -> asked += on; answer(on) },
        walletName = { "Savings" },
        io = Dispatchers.Unconfined,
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

    // ── the switch, for each kind of wallet ───────────────────────────────

    @Test fun `the switch for each kind of wallet, and which warning its change carries`() {
        data class Case(val what: String, val row: WalletIdentityProperties, val switch: DigiIdSwitch, val allSites: Boolean)
        val cases = listOf(
            Case("created here", WalletIdentityProperties.forCreated(), DigiIdSwitch.OFF, allSites = true),
            Case("restored as HoldFast", WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST), DigiIdSwitch.OFF, allSites = true),
            Case("restored as Not sure", WalletIdentityProperties.forRestored(PhraseSource.NOT_SURE), DigiIdSwitch.OFF, allSites = true),
            Case("restored as Coinomi", WalletIdentityProperties.forRestored(PhraseSource.COINOMI), DigiIdSwitch.ON, allSites = false),
            Case("restored as Another wallet", WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET), DigiIdSwitch.OFF, allSites = false),
            Case("upgraded from before the properties", WalletIdentityProperties.UPGRADE_ROW, DigiIdSwitch.OFF, allSites = true),
            Case(
                "turned on from the app's own keys",
                WalletIdentityProperties(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, emptySet(), SiteKeyRoot.DIGIBYTE),
                DigiIdSwitch.ON, allSites = true,
            ),
            Case(
                "turned on from the standard keys",
                WalletIdentityProperties(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, both, SiteKeyRoot.STANDARD),
                DigiIdSwitch.ON, allSites = false,
            ),
        )
        for (c in cases) {
            val shown = shownFor(c.row)
            assertEquals(c.what, c.switch, shown.switch)
            assertEquals("${c.what}: the all-sites warning shows exactly when the site-key root changes", c.allSites, shown.changesEverySite)
            assertEquals(c.what, "Savings", shown.walletName)
            assertTrue(c.what, shown.switch.canChange)
        }
    }

    @Test fun `the warning's text is the all-sites one exactly when the root changes`() {
        assertEquals(R.string.digiid_change_all_sites, changeBody(changesEverySite = true))
        assertEquals(R.string.digiid_change_scope_only, changeBody(changesEverySite = false))
    }

    @Test fun `a setting that cannot be read shows a disabled switch and is never written`() {
        for (keys in listOf(setOf("digiid_site_key_root"), setOf("watched_accounts"))) {
            stored = Read.Unreadable(keys)
            val vm = vm().also { it.refresh() }
            assertEquals(DigiIdSwitch.UNREADABLE, vm.shown.value!!.switch)
            assertFalse(vm.shown.value!!.switch.canChange)

            vm.change(true); vm.change(false)

            assertEquals("the change ran over a setting that cannot be read", emptyList<Boolean>(), asked)
        }
    }

    @Test fun `no wallet record, or a read that throws, shows the disabled switch`() {
        hasRecord = false
        assertEquals(DigiIdSwitch.UNREADABLE, vm().also { it.refresh() }.shown.value!!.switch)
        hasRecord = true
        val throwing = DigiIdSettingsViewModel({ throw IllegalStateException() }, { true }, { Result.CHANGED }, { null }, Dispatchers.Unconfined)
        assertEquals(DigiIdSwitch.UNREADABLE, throwing.also { it.refresh() }.shown.value!!.switch)
    }

    // ── the change ────────────────────────────────────────────────────────

    @Test fun `each transition through the view-model ends on the table's row, with no failure shown`() {
        val on = WalletIdentityProperties(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, emptySet(), SiteKeyRoot.DIGIBYTE)
        val vm = vm().also { it.refresh() }

        vm.change(true)
        until("the change finished") { !vm.running.value && vm.shown.value?.switch == DigiIdSwitch.ON }
        assertEquals(Read.Known(on), stored)
        assertNull(vm.failure.value)

        vm.change(false)
        until("the change finished") { !vm.running.value && vm.shown.value?.switch == DigiIdSwitch.OFF }
        assertEquals(Read.Known(WalletIdentityProperties.UPGRADE_ROW), stored)
        assertEquals(listOf(true, false), asked)
    }

    @Test fun `asking for what the switch already shows runs nothing`() {
        val vm = vm().also { it.refresh() }
        vm.change(false)
        assertEquals(emptyList<Boolean>(), asked)
    }

    @Test fun `each failed step leaves the switch where it was and says what happened`() {
        val texts = mapOf(
            Result.HUB_NOT_ENDED to R.string.digiid_change_failed_hub,
            Result.MARKET_NOT_ENDED to R.string.digiid_change_failed_market,
            Result.NOT_COMMITTED to R.string.digiid_change_failed,
            Result.UNREADABLE to R.string.digiid_settings_unreadable,
        )
        for ((result, text) in texts) {
            stored = Read.Known(WalletIdentityProperties.UPGRADE_ROW)
            answer = { result }
            val vm = vm().also { it.refresh() }

            vm.change(true)
            until("$result: the change finished") { !vm.running.value && vm.failure.value != null }

            assertEquals("$result", text, failureText(vm.failure.value!!))
            assertEquals("$result: the switch moved", DigiIdSwitch.OFF, vm.shown.value!!.switch)
        }
    }

    @Test fun `every result has its text, and success has none`() {
        assertNull(failureText(Result.CHANGED))
        assertNull(failureText(Result.ALREADY))
        assertEquals(Result.entries.size - 2, Result.entries.mapNotNull(::failureText).toSet().size)
    }

    @Test fun `a failure is cleared by the next change that lands`() {
        answer = { Result.NOT_COMMITTED }
        val vm = vm().also { it.refresh() }
        vm.change(true)
        until("failed") { vm.failure.value == Result.NOT_COMMITTED }
        answer = { on -> stored = Read.Known((stored as Read.Known).properties.withCoinomiSignIn(on)); Result.CHANGED }
        vm.change(true)
        until("changed") { vm.shown.value?.switch == DigiIdSwitch.ON }
        assertNull(vm.failure.value)
    }

    // ── source gates: the wiring a JVM test cannot run ────────────────────

    private val main = File("src/main/java/app/aroundtheblock/wallet")
    private fun code(rel: String) = KotlinSourceGate.of(File(main, rel).readText())

    @Test fun `the app builds the change from this wallet's own manager, Hub client and socket, sign-outs before the commit`() {
        val vm = code("ui/settings/DigiIdSettingsViewModel.kt")
        val built = vm.calls("CoinomiSignInChange").single()
        assertEquals("walletManager::identityProperties", built.named["read"])
        assertEquals("walletManager::setCoinomiSignIn", built.named["commit"])
        val hub = built.valueRange("endHubSession")!!
        val socket = vm.calls("hubWebSocket.disconnect", hub).single()
        val logout = vm.calls("digiScopeClient.logoutConfirmed", hub).single()
        assertTrue("the socket is closed before the token is erased", socket.range.first < logout.range.first)
        assertTrue("the Hub step's answer is not the erase's", vm.code.substring(hub).trimEnd().removeSuffix("}").trimEnd().endsWith("digiScopeClient.logoutConfirmed()"))
        assertEquals("the unchecked logout is used", 0, vm.calls("digiScopeClient.logout").size)
        val market = built.valueRange("endMarketSession")!!
        assertEquals(1, vm.calls("MarketSessionEnd.onDevice", market).size)
        assertTrue("the WebView calls are not made on the main thread", "Dispatchers.Main" in vm.code.substring(market))
    }

    @Test fun `the route and the row are there, and the row is under Security`() {
        val nav = File(main, "ui/navigation/AppNavigation.kt").readText()
        assertTrue(nav.contains("composable(\"settings_digiid\")"))
        assertEquals("the route is not in the full-screen list", 2, Regex("\"settings_digiid\"").findAll(nav).count())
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
