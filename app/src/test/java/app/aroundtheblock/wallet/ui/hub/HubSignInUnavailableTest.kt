package app.aroundtheblock.wallet.ui.hub

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity
import app.aroundtheblock.wallet.core.digiscope.HubLogin
import app.aroundtheblock.wallet.core.digiscope.ProfileLoad
import app.aroundtheblock.wallet.core.model.DigiIdResult
import app.aroundtheblock.wallet.ui.digiid.failureTitleFor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** What the Chat tab says when DigiScope sign-in answers 503, and when a sign-in fails. */
@OptIn(ExperimentalCoroutinesApi::class)
class HubSignInUnavailableTest {

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() = Dispatchers.resetMain()

    private val client = mockk<DigiScopeClient>(relaxed = true)
    private val identity = mockk<DigiScopeIdentity>(relaxed = true)
    private fun vm() = ProfileViewModel(client, mockk(relaxed = true), mockk(relaxed = true), identity)

    @Test fun `a sign-in the server has switched off is unavailable, even while nothing could be signed`() {
        every { client.isLoggedIn() } returns false
        coEvery { client.signIn() } returns HubLogin.UNAVAILABLE
        for (address in listOf("Didentity", null)) {
            every { identity.address() } returns address
            assertEquals(ProfileState.Unavailable(signedIn = false), vm().apply { quickLogin() }.profileState.value)
        }
    }

    @Test fun `a sign-in that fails keeps its own state`() {
        every { client.isLoggedIn() } returns false
        every { identity.address() } returns "Didentity"
        coEvery { client.signIn() } returns HubLogin.FAILED
        assertEquals(ProfileState.LoginFailed, vm().apply { quickLogin() }.profileState.value)
    }

    @Test fun `a sign-in the server refuses has its own state, drawn in our own words, with a new sign-in to start`() {
        every { client.isLoggedIn() } returns false
        every { identity.address() } returns "Didentity"
        coEvery { client.signIn() } returns HubLogin.REFUSED
        assertEquals(ProfileState.LoginRefused, vm().apply { quickLogin() }.profileState.value)
        verify(exactly = 0) { client.logout() }
        val branch = code("hub/ProfileView.kt").substringAfter("is ProfileState.LoginRefused ->").substringBefore("is ProfileState.")
        assertTrue(branch, "R.string.digiscope_signin_refused" in branch)
        assertTrue(branch, Regex("""onAction\s*=\s*signIn\b""").containsMatchIn(branch))
    }

    @Test fun `a profile the server has switched off is unavailable and the session is kept`() {
        every { client.isLoggedIn() } returns true
        coEvery { client.loadProfile() } returns ProfileLoad.Unavailable
        assertEquals(ProfileState.Unavailable(signedIn = true), vm().profileState.value)
        verify(exactly = 0) { client.logout() }
    }

    /** The states are drawn: before this, a failed sign-in made the whole card disappear. */
    @Test fun `the Chat tab draws both states from string resources`() {
        val view = File("src/main/java/app/aroundtheblock/wallet/ui/hub/ProfileView.kt").readText()
        for (expected in listOf("is ProfileState.Unavailable ->", "is ProfileState.LoginFailed ->",
            "R.string.signin_unavailable, \"DigiScope\"", "R.string.hub_signin_failed")) {
            assertTrue("ProfileView.kt has no `$expected`", expected in view)
        }
    }

    /** Signed out, a 503 keeps the sign-in button, so the user can try again; signed in there is nothing to press. */
    @Test fun `the card for a 503 has the sign-in button only when signed out`() {
        val view = code("hub/ProfileView.kt")
        val branch = view.substringAfter("is ProfileState.Unavailable ->").substringBefore("is ProfileState.")
        assertTrue(branch, Regex("""action\s*=\s*if\s*\(\s*state\.signedIn\s*\)\s*null\s*else\s*stringResource\(R\.string\.hub_signin_button\)""").containsMatchIn(branch))
        assertTrue(branch, Regex("""onAction\s*=\s*signIn\b""").containsMatchIn(branch))
        val card = view.substringAfter("private fun AccountPromptCard(").substringBefore("\n@Composable")
        assertTrue("the card draws its button without an action, or never", Regex("""if\s*\(\s*action\s*!=\s*null\s*\)\s*\{[^}]*\bButton\(""").containsMatchIn(card))
    }

    /** The title is the login's own for every failure but a 503 and a refusal (DigiIdRefusedTest), and the screen draws the title it is given. */
    @Test fun `the Digi-ID screen's title says unavailable for a 503 and failed for anything else`() {
        val screen = code("digiid/DigiIdConfirmScreen.kt")
        val failure = screen.substringAfter("is DigiIdResult.Error ->")
        assertTrue(Regex("""title\s*=\s*failureTitleFor\(currentResult\.code\)""").containsMatchIn(failure))
        assertEquals(R.string.signin_unavailable_title, failureTitleFor(DigiIdResult.Error.SERVICE_UNAVAILABLE))
        for (code in listOf(-1, 1, 2, 3, 400, 404, 429, 500, 502)) assertEquals("$code", R.string.did_failed, failureTitleFor(code))
        val drawn = screen.substringAfter("private fun ResultContent(")
        assertTrue("the title passed in is not the one drawn", Regex("""text\s*=\s*stringResource\(title\)""").containsMatchIn(drawn))
    }

    /** A screen without its comments, so a commented-out line proves nothing. */
    private fun code(screen: String): String = app.aroundtheblock.wallet.ui.KotlinSourceGate
        .of(File("src/main/java/app/aroundtheblock/wallet/ui/$screen").readText()).code

    @Test fun `the Digi-ID screen draws a 503 from string resources`() {
        val screen = File("src/main/java/app/aroundtheblock/wallet/ui/digiid/DigiIdConfirmScreen.kt").readText()
        assertTrue(Regex("""SERVICE_UNAVAILABLE -> stringResource\(R\.string\.signin_unavailable, request\.domain\)""").containsMatchIn(screen))
    }
}
