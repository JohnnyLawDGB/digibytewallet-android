package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.R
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
                walletManager = mockk(relaxed = true),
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

    /** Every place in the screen that can start a lookup is one of the four button taps. */
    @Test fun `the screen starts a lookup only from a button under the notice`() {
        val screen = KotlinSourceGate.of(
            File("src/main/java/app/aroundtheblock/wallet/ui/recovery/RecoverFundsScreen.kt").readText(),
        )
        val code = screen.code
        fun mentions(word: String, within: IntRange = code.indices) =
            Regex("\\b$word\\b").findAll(code).count { it.range.first in within }

        assertEquals("{ vm.classify(server) }", screen.calls("OwnScanNotice").single().named["onScan"])
        assertTrue(screen.calls("ErrorBody").single().named.getValue("onRetry").contains("({ vm.retryClassify() })"))
        val entries = screen.calls("PhraseEntry")
        assertEquals(2, entries.size)
        for (entry in entries) {
            assertEquals("server", entry.named["server"])
            assertEquals(1, screen.calls("vm.classifyForeign", within = screen.trailingBlock(entry)!!).size)
        }
        // Nothing else names them: a method reference or an alias is a mention too.
        assertEquals(1, mentions("classify"))
        assertEquals(1, mentions("retryClassify"))
        assertEquals(2, mentions("classifyForeign"))
        assertFalse("a reference to the ViewModel's methods", Regex("\\bvm\\s*::").containsMatchIn(code))

        assertTrue(code.contains("val server by vm.lookupServer.collectAsState()"))
        for ((from, until) in listOf("private fun OwnScanNotice(" to "private fun LookupNotice(", "private fun PhraseEntry(" to null)) {
            val at = code.indexOf(from)
            assertTrue(from, at >= 0)
            val body = at until (until?.let { code.indexOf(it) } ?: code.length)
            val notice = screen.calls("LookupNotice", within = body).single()
            val button = screen.calls("Button", within = body).single()
            assertEquals(listOf("server"), notice.arguments)
            assertEquals("onScan", button.named["onClick"])
            assertTrue("the notice is not above the button", notice.range.first < button.range.first)
            assertEquals("the parameter and the button, nothing else", 2, mentions("onScan", body))
        }
        // What the notice draws is lookupNotice's lines, all of them.
        val drawn = code.indexOf("private fun LookupNotice(") until code.indexOf("private fun ScanningBody(")
        assertEquals("server", screen.calls("lookupNotice", within = drawn).single().arguments.single())
        assertEquals("line", screen.calls("Text", within = drawn).single().arguments.first())
        // And the sweep's own line is above the Sweep button.
        val sweep = code.indexOf("R.string.rf_sweep)")
        val line = code.indexOf("Text(sweepNotice {")
        assertTrue("the sweep line is not above the Sweep button", line in 0 until sweep)
    }

    // ── What the notice says, from the shipped strings of every language ─────

    private val languages: List<File> by lazy {
        File("src/main/res").listFiles()!!.map { File(it, "strings_wallet.xml") }
            .filter { it.isFile && it.readText().contains("\"rf_title\"") }.also { assertEquals(13, it.size) }
    }

    /** Resolves R.string ids from one language's file, as the device would. */
    private fun textOf(f: File): (Int, Array<out Any>) -> String {
        val xml = f.readText()
        return { id, args ->
            val key = R.string::class.java.fields.single { it.getInt(null) == id }.name
            val raw = Regex("<string name=\"$key\">(.*?)</string>").find(xml)?.groupValues?.get(1)
                ?: throw AssertionError("$f has no $key")
            String.format(raw.replace("\\'", "'"), *args)
        }
    }

    @Test fun `the notice says what is sent and names the server really asked`() {
        configured = "https://node.example:8443/api"
        val custom = viewModel().lookupServer.value
        configured = DgbNodeClient.DEFAULT_BASE_URL
        val digiScope = viewModel().lookupServer.value
        for (f in languages) {
            val text = textOf(f)
            val (body, server) = lookupNotice(custom, text)
            assertTrue("$f: $server", server.contains("node.example:8443"))
            assertTrue("$f: $server", server.contains(text(R.string.set_scan_funds, emptyArray())))
            assertFalse("$f", (body + server).contains("digiscope", ignoreCase = true))
            val (body2, server2) = lookupNotice(digiScope, text)
            assertTrue("$f: $server2", server2.contains("DigiScope (api.digiscope.me)"))
            assertEquals(body, body2)
            // What is sent takes more than the button's name, which the line also carries.
            val button = text(R.string.rf_scan_for_funds, emptyArray())
            assertTrue("$f: $body", body.contains(button) && body.length > button.length + 60)
            assertTrue("$f: $body", body.contains("ID") || listOf("идентификаторы", "identifiants", "mã ", "kimliklerini").any { it in body })
            assertTrue("$f", text(R.string.rf_notice_own, emptyArray()).isNotBlank())
            assertFalse("$f", text(R.string.set_recover_other_sub, emptyArray()).contains("digiscope", ignoreCase = true))
        }
    }

    @Test fun `the sweep line names both asset servers`() {
        for (f in languages) {
            val line = sweepNotice(textOf(f))
            assertTrue("$f: $line", line.contains("assets.digistamp.co") && line.contains("api.digiscope.me"))
            // The rule check walks an asset's history: the line says earlier transactions' IDs go too.
            val rules = textOf(f)(R.string.rf_notice_sweep_rules, emptyArray())
            assertTrue("$f: $line", rules.isNotBlank() && line.endsWith(rules))
        }
        assertTrue(sweepNotice(textOf(languages.single { it.parentFile.name == "values" })).contains("IDs of earlier transactions in that asset's history"))
        // The hosts the app's asset client is built on.
        for ((url, host) in listOf(
            app.aroundtheblock.wallet.core.asset.network.DigistampAssetClient.DEFAULT_BASE_URL to "assets.digistamp.co",
            app.aroundtheblock.wallet.core.asset.network.DigiScopeAssetClient.DEFAULT_BASE_URL to "api.digiscope.me",
        )) assertTrue(url.startsWith("https://$host/"))
    }
}
