package app.aroundtheblock.wallet.ui.hub

import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity
import app.aroundtheblock.wallet.core.digiscope.HubLogin
import app.aroundtheblock.wallet.core.digiscope.ProfileLoad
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

    @Test fun `the Digi-ID screen draws a 503 from string resources`() {
        val screen = File("src/main/java/app/aroundtheblock/wallet/ui/digiid/DigiIdConfirmScreen.kt").readText()
        assertTrue(Regex("""SERVICE_UNAVAILABLE -> stringResource\(R\.string\.signin_unavailable, request\.domain\)""").containsMatchIn(screen))
        assertTrue("the screen's title still says the login failed", "R.string.signin_unavailable_title" in screen)
    }
}
