package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.core.reconcile.DgbNodeClient
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.core.recovery.SeedProvider
import app.aroundtheblock.wallet.core.security.KeystoreUserAuthRequiredException
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * RF-SCAN-NOTICE: no lookup until the user was told which server is asked and tapped. The
 * ViewModel's side runs for real; the composable's side is a source gate (no Compose harness here).
 */
class RecoverFundsScanNoticeTest {

    @get:Rule
    val mainStandIn = MainThreadStandIn()

    private val scan: RecoveryScanService = mockk(relaxed = true)
    private var configured = DgbNodeClient.DEFAULT_BASE_URL
    private val node: DgbNodeClient = mockk<DgbNodeClient>().also { every { it.endpoint() } answers { configured } }
    private var seed: () -> ByteArray? = { ByteArray(64) { 1 } }

    private fun viewModel(): RecoverFundsViewModel {
        coEvery { scan.scanFromSeed(any()) } returns RecoveryScanService.State.Done(emptyList())
        return mainStandIn.track(
            RecoverFundsViewModel(
                scanService = scan,
                seedProvider = object : SeedProvider { override fun loadSeed() = seed() },
                outgoingTxStore = mockk(relaxed = true),
                walletTxPersister = mockk(relaxed = true),
                assetNetworkClient = mockk(relaxed = true),
                assetManager = mockk(relaxed = true),
                nodeClient = node,
            ).also { it.phraseIsValid = { true }; it.seedFromPhrase = { _, _ -> ByteArray(64) { 2 } } },
        )
    }

    private fun onMain(block: () -> Unit) {
        mainStandIn.dispatcher.executor.let { (it as java.util.concurrent.ExecutorService).submit(block).get(5, TimeUnit.SECONDS) }
    }

    private fun lookups(n: Int) = coVerify(exactly = n) { scan.scanFromSeed(any()) }

    private inline fun <reified T> await(vm: RecoverFundsViewModel) {
        val end = System.currentTimeMillis() + 5_000
        while (vm.state.value !is T && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("state is ${vm.state.value}", vm.state.value is T)
        onMain { }
    }

    @Test fun `opening, returning and switching mode look nothing up`() {
        val vm = viewModel()
        onMain { vm.refreshLookupServer(); vm.reset(); vm.refreshLookupServer(); vm.reset() }
        onMain { }
        assertEquals(RecoverFundsViewModel.UiState.Idle, vm.state.value)
        lookups(0)
    }

    @Test fun `a tap under the notice looks up once in each mode`() {
        val own = viewModel()
        onMain { own.classify(own.lookupServer.value) }
        await<RecoverFundsViewModel.UiState.Findings>(own)
        lookups(1)
        val foreign = viewModel()
        onMain { foreign.classifyForeign("words", null, foreign.lookupServer.value) }
        await<RecoverFundsViewModel.UiState.Findings>(foreign)
        lookups(2)
    }

    @Test fun `a server that changed after it was shown is named before it is asked`() {
        val vm = viewModel()
        val shown = vm.lookupServer.value
        configured = "https://node.example:8443/api"
        onMain { vm.classify(shown) }
        onMain { vm.classifyForeign("words", null, shown) }
        onMain { }
        lookups(0)
        assertEquals(RecoverFundsViewModel.UiState.Idle, vm.state.value)
        assertEquals("node.example:8443", vm.lookupServer.value.name)
        onMain { vm.classify(vm.lookupServer.value) }
        await<RecoverFundsViewModel.UiState.Findings>(vm)
        lookups(1)
    }

    @Test fun `a retry asks only the server the user was shown`() {
        val vm = viewModel()
        onMain { vm.retryClassify() }
        assertEquals(RecoverFundsViewModel.UiState.Idle, vm.state.value)
        seed = { null }
        onMain { vm.classify(vm.lookupServer.value) }
        await<RecoverFundsViewModel.UiState.Error>(vm)
        seed = { ByteArray(64) }
        configured = "https://node.example"
        // The setting is read again when the screen is shown; the error on screen names no server.
        onMain { vm.refreshLookupServer(); vm.retryClassify() }
        onMain { }
        assertEquals(RecoverFundsViewModel.UiState.Idle, vm.state.value)
        lookups(0)
    }

    @Test fun `the step after the device credential is held to the same server`() {
        val vm = viewModel()
        seed = { throw KeystoreUserAuthRequiredException(RuntimeException()) }
        onMain { vm.classify(vm.lookupServer.value) }
        await<RecoverFundsViewModel.UiState.NeedsDeviceCredential>(vm)
        seed = { ByteArray(64) }
        configured = "https://node.example"
        onMain { vm.onDeviceCredentialResult(true) }
        onMain { }
        lookups(0)
        assertEquals(RecoverFundsViewModel.UiState.Idle, vm.state.value)
    }

    @Test fun `the server named is the one configured, without its password`() {
        assertEquals("DigiScope (api.digiscope.me)", LookupServer.of(DgbNodeClient.DEFAULT_BASE_URL).name)
        assertTrue(LookupServer.of(DgbNodeClient.DEFAULT_BASE_URL).isDigiScope)
        for ((endpoint, name) in listOf(
            "http://192.168.1.5:3001/api" to "192.168.1.5:3001",
            "https://me:secret@node.example/api" to "node.example",
            "https://api.digiscope.me.example/api" to "api.digiscope.me.example",
            "me:secret@box" to "box",
        )) {
            assertEquals(name, LookupServer.of(endpoint).name)
            assertFalse(LookupServer.of(endpoint).isDigiScope)
        }
    }

    @Test fun `the screen starts a lookup only from a button under the notice`() {
        val screen = KotlinSourceGate.of(
            File("src/main/java/app/aroundtheblock/wallet/ui/recovery/RecoverFundsScreen.kt").readText(),
        )
        val starts = listOf("vm.classify", "vm.classifyForeign", "vm.retryClassify").flatMap { screen.calls(it) }
        assertEquals("own, own retry, and the phrase entry's two states", 4, starts.size)
        val effects = listOf("LaunchedEffect", "DisposableEffect", "SideEffect").flatMap { screen.calls(it) }
            .mapNotNull { screen.trailingBlock(it) }
        assertTrue(effects.isNotEmpty())
        for (start in starts) assertTrue("a lookup starts from an effect", effects.none { start.range.first in it })

        assertEquals("{ vm.classify(server) }", screen.calls("OwnScanNotice").single().named["onScan"])
        for (call in screen.calls("PhraseEntry")) assertEquals("server", call.named["server"])
        for ((from, until) in listOf("private fun OwnScanNotice(" to "private fun LookupNotice(", "private fun PhraseEntry(" to null)) {
            val at = screen.code.indexOf(from)
            assertTrue(from, at >= 0)
            val body = at until (until?.let { screen.code.indexOf(it) } ?: screen.code.length)
            val notice = screen.calls("LookupNotice", within = body).single()
            val button = screen.calls("Button", within = body).single()
            assertEquals("onScan", button.named["onClick"])
            assertTrue("the notice is not above the button", notice.range.first < button.range.first)
        }
    }

    @Test fun `every language says what is sent and which server`() {
        val files = File("src/main/res").listFiles()!!.map { File(it, "strings_wallet.xml") }
            .filter { it.isFile && it.readText().contains("\"rf_title\"") }
        assertEquals(13, files.size)
        for (f in files) {
            fun text(key: String) = Regex("<string name=\"$key\">(.*?)</string>").find(f.readText())?.groupValues?.get(1).orEmpty()
            assertTrue("$f", text("rf_notice_own").isNotBlank())
            assertTrue("$f", text("rf_notice_body").contains("%1\$s"))
            assertTrue("$f", text("rf_notice_server").contains("%1\$s"))
            assertTrue("$f", text("rf_notice_server_custom").let { "%1\$s" in it && "%2\$s" in it })
            assertFalse("$f claims DigiScope whatever is configured", Regex("DigiScope|digiscope").containsMatchIn(
                listOf("rf_notice_own", "rf_notice_body", "rf_notice_server", "rf_notice_server_custom", "set_recover_other_sub").joinToString { text(it) }))
        }
    }
}
