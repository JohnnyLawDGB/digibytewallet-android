package app.aroundtheblock.wallet.ui.digiid

import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.db.dao.DigiIdHistoryDao
import app.aroundtheblock.wallet.core.digiid.DigiIdManager
import app.aroundtheblock.wallet.core.digiid.DigiIdSigner.Shown
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The approval screen's "Signs in as" row and its approval (COINOMI-DIGIID-APP U3).
 *
 * Everything the screen decides is two pure functions of what the signer answered ([Shown]):
 * [addressRowFor] (what the row draws) and [approvableAddressFor] (whether Approve may be pressed, and the
 * address the approval carries). They are tested here value by value, the ViewModel is run over a mocked
 * DigiIdManager, and a source gate holds the screen to those two functions.
 *
 * WHICH address a request shows (a DigiScope host, any other host, the wallet's root) is the signer's, and
 * is tested once, in core's DigiIdShownAddressTest, over core's one stand-in for the natives.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DigiIdConfirmAddressRowTest {

    private val site = DigiIdRequest.parse("digiid://example.com/callback?x=abc123")!!
    private val every = listOf(
        null, Shown.Address("DAddr", coinomiSignIn = false), Shown.Address("DAddr", coinomiSignIn = true),
        Shown.NoAddress, Shown.Unreadable, Shown.NotSigned,
    )

    private var answer: Shown = Shown.Address("DFirst", coinomiSignIn = false)
    private val dao = mockk<DigiIdHistoryDao>(relaxed = true).also { every { it.getHistory() } returns flowOf(emptyList()) }
    private val manager = mockk<DigiIdManager>().also { m -> coEvery { m.shownIdentity(any()) } answers { answer } }
    private val walletState = MutableStateFlow<WalletState>(WalletState.Locked)
    private val wallet = mockk<WalletManager>().also { every { it.walletState } returns walletState }

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!test() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(what, test())
    }

    private fun vm() = DigiIdViewModel(manager, dao, wallet)

    // ── The row ────────────────────────────────────────────────────────────────────────────────

    @Test fun `an address is shown as it is`() {
        assertEquals(AddressRow("DAddr", placeholder = false, coinomiLine = false), addressRowFor(Shown.Address("DAddr", false)))
    }

    @Test fun `a wallet that can give no address shows the placeholder and no address`() {
        assertEquals(AddressRow(address = null, placeholder = true, coinomiLine = false), addressRowFor(Shown.NoAddress))
    }

    @Test fun `the Coinomi line shows exactly when the signer says Coinomi-compatible sign-in is on`() {
        for (shown in every) {
            assertEquals("$shown", shown is Shown.Address && shown.coinomiSignIn, addressRowFor(shown)?.coinomiLine == true)
        }
    }

    @Test fun `before the address is loaded the row is empty, and a setting that cannot be read or a refused request shows no row`() {
        assertEquals(AddressRow(address = null, placeholder = false, coinomiLine = false), addressRowFor(null))
        assertNull(addressRowFor(Shown.Unreadable))
        assertNull(addressRowFor(Shown.NotSigned))
    }

    // ── The approval ───────────────────────────────────────────────────────────────────────────

    /** Fail closed (review of #346): no state but a shown address can be approved. */
    @Test fun `only a shown address can be approved, and the approval carries that address`() {
        for (shown in every) {
            val expected = (shown as? Shown.Address)?.address
            assertEquals("$shown", expected, approvableAddressFor(shown))
            // What can be approved is what the row shows: never an address the user did not see.
            assertEquals("$shown", addressRowFor(shown)?.address, approvableAddressFor(shown))
        }
    }

    // ── The ViewModel ──────────────────────────────────────────────────────────────────────────

    @Test fun `the ViewModel shows what the manager answers for the request`() {
        val v = vm()
        assertNull(v.identity.value)
        v.loadIdentity(site)
        until("the identity was loaded") { v.identity.value == answer }
        coVerify { manager.shownIdentity(site) }
    }

    /** A row that loaded with no address on a wallet that then opens does not stay as it was. */
    @Test fun `the address is asked for again when the wallet's state changes`() {
        answer = Shown.NoAddress
        val v = vm()
        v.loadIdentity(site)
        until("the first answer") { v.identity.value == Shown.NoAddress }

        answer = Shown.Address("DOpened", coinomiSignIn = false)
        walletState.value = WalletState.Unlocked

        until("the row follows the wallet") { v.identity.value == answer }
        assertEquals("DOpened", approvableAddressFor(v.identity.value))
    }

    /** Two reads can be under way at once (a resume and a wallet state change): only the newest may answer. */
    @Test fun `an earlier read that finishes after a later one does not replace the later answer`() {
        val slow = CompletableDeferred<Shown>()
        var asked = 0
        coEvery { manager.shownIdentity(any()) } coAnswers {
            if (asked++ == 0) slow.await() else Shown.Address("DNewer", coinomiSignIn = true)
        }
        val v = vm()
        v.loadIdentity(site)                       // the earlier read, still waiting
        v.loadIdentity(site)                       // the later read, answered at once
        until("the later answer") { approvableAddressFor(v.identity.value) == "DNewer" }

        slow.complete(Shown.Address("DOlder", coinomiSignIn = false))
        Thread.sleep(100)                          // room for a late write, were there one

        assertEquals(2, asked)
        assertEquals(Shown.Address("DNewer", coinomiSignIn = true), v.identity.value)
    }

    @Test fun `a wallet state change before any request was shown asks for nothing`() {
        vm()
        walletState.value = WalletState.Unlocked
        coVerify(exactly = 0) { manager.shownIdentity(any()) }
    }

    @Test fun `an approval hands the manager the address shown, and a refused one reloads the row`() {
        val v = vm()
        v.loadIdentity(site)
        until("the identity was loaded") { v.identity.value != null }
        val shown = approvableAddressFor(v.identity.value)!!
        val refused = DigiIdResult.Error(DigiIdResult.Error.ADDRESS_CHANGED, "changed")
        coEvery { manager.authenticate(site, shown) } returns refused
        answer = Shown.Address("DSecond", coinomiSignIn = true)   // the setting moved under the screen

        v.authenticate(site, shown, onUsedUp = {})
        until("the login ended") { v.authResult.value != null && !v.isLoading.value }

        coVerify(exactly = 1) { manager.authenticate(site, shown) }
        assertEquals(refused, v.authResult.value)
        until("the row was reloaded") { approvableAddressFor(v.identity.value) == "DSecond" }
    }

    /** DIGIID-403-WORDS: said by the ViewModel, so it is said while the screen is stopped behind the browser. */
    @Test fun `the login says its request is used up after a success or a refusal, and after nothing else`() {
        val results = mapOf(
            DigiIdResult.Success("example.com") to true,
            DigiIdResult.Error(DigiIdResult.Error.DIGISCOPE_REFUSED, "") to true,
            DigiIdResult.Error(401, "") to true,
            DigiIdResult.Error(403, "") to true,
            DigiIdResult.Error(DigiIdResult.Error.ADDRESS_CHANGED, "") to false,
            DigiIdResult.Error(503, "") to false,
            DigiIdResult.Error(-1, "") to false,
        )
        for ((result, expected) in results) {
            coEvery { manager.authenticate(site, "DAddr") } returns result
            var usedUp = false
            val v = vm()
            v.authenticate(site, "DAddr", onUsedUp = { usedUp = true })
            until("the login ended") { v.authResult.value != null && !v.isLoading.value }
            assertEquals("$result", expected, usedUp)
        }
    }

    // ── The screen, as code ────────────────────────────────────────────────────────────────────

    private val screen = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/ui/digiid/DigiIdConfirmScreen.kt").readText())

    @Test fun `the screen draws the row from addressRowFor with the three strings`() {
        for (key in listOf("did_signs_in_as", "did_address_locked", "did_coinomi_signin_on")) {
            assertTrue("R.string.$key is not used", Regex("""R\.string\.$key(?!\w)""").containsMatchIn(screen.code))
        }
        assertEquals(listOf("identity"), screen.calls("addressRowFor").single().arguments)
    }

    /**
     * The address is asked for on every resume, not once: a one-shot effect leaves a row that loaded with no
     * address as it was when the user comes back from unlocking or from Settings.
     */
    @Test fun `the screen asks for the address inside its resume effect, and nowhere else`() {
        assertEquals(1, screen.calls("viewModel.loadIdentity").size)
        assertTrue(
            "viewModel.loadIdentity is not called in a LifecycleResumeEffect",
            Regex("""LifecycleResumeEffect\s*\([^)]*\)\s*\{[^{}]*viewModel\s*\.\s*loadIdentity\s*\(""").containsMatchIn(screen.code),
        )
    }

    /**
     * The three ways the screen could approve what it did not show, each of which once compiled and passed:
     * an approval with another value than the approvable address; Approve enabled by anything else; the
     * button not taking that at all.
     */
    @Test fun `the screen approves only the approvable address`() {
        // One reading of the decision, from the identity on screen.
        assertEquals(listOf("identity"), screen.calls("approvableAddressFor").single().arguments)
        assertTrue(
            "the decision is read once, into `approvable`",
            Regex("""val\s+approvable\s*=\s*approvableAddressFor\s*\(\s*identity\s*\)""").containsMatchIn(screen.code),
        )

        // Approve may be pressed exactly when there is one.
        assertEquals("approvable != null", screen.calls("ConfirmContent").first { "approveEnabled" in it.named }.named["approveEnabled"])
        val approveButton = screen.calls("Button").single { it.named["onClick"] == "onApprove" }
        assertEquals("the Approve button takes it", "approveEnabled", approveButton.named["enabled"])

        // The approval carries it, and nothing else: a press with none does nothing.
        assertTrue(
            "the address approved is `approvable`, or there is no approval",
            Regex("""val\s+address\s*=\s*approvable\s*\?:\s*return@launch""").containsMatchIn(screen.code),
        )
        assertEquals(listOf("request", "address", "onUsedUp"), screen.calls("viewModel.authenticate").single().arguments)
        assertEquals("nothing else on the screen is named `address` or `approvable` by a second declaration",
            1, Regex("""(?<!\w)val\s+address\s*=""").findAll(screen.code).count())
        assertEquals(1, Regex("""(?<!\w)val\s+approvable\s*=""").findAll(screen.code).count())
    }
}
