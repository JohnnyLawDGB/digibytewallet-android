package app.aroundtheblock.wallet.ui.digiid

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.model.DigiIdResult.Error
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** DIGIID-403-WORDS: what the approval screen says and offers once a site has refused the login. */
class DigiIdRefusedTest {

    private val refusals = listOf(Error.DIGISCOPE_REFUSED, Error.UNAUTHORIZED, Error.FORBIDDEN)

    /** A screen without its comments, so a commented-out line proves nothing. */
    private val screen = KotlinSourceGate
        .of(File("src/main/java/app/aroundtheblock/wallet/ui/digiid/DigiIdConfirmScreen.kt").readText()).code
    private val failure = screen.substringAfter("is DigiIdResult.Error ->").substringBefore("private fun ConfirmContent(")

    @Test fun `a refused request is used up, and every other failure can be tried again`() {
        for (code in refusals) {
            assertTrue("$code", requestIsUsedUp(code))
            assertEquals("$code", R.string.signin_refused_title, failureTitleFor(code))
        }
        for (code in listOf(-1, 1, Error.IDENTITY_UNREADABLE, Error.ADDRESS_CHANGED, 400, 404, 429, 500, Error.SERVICE_UNAVAILABLE)) {
            assertFalse("$code", requestIsUsedUp(code))
        }
    }

    @Test fun `a used-up request is closed, not offered again`() {
        assertTrue(Regex("""val usedUp = requestIsUsedUp\(currentResult\.code\)""").containsMatchIn(failure))
        assertTrue(Regex("""button\s*=\s*if\s*\(usedUp\)\s*R\.string\.did_close\s*else\s*R\.string\.did_try_again""").containsMatchIn(failure))
        assertTrue("Close clears the result first, so Approve flashes",
            Regex("""onDone\s*=\s*\{\s*if\s*\(usedUp\)\s*onNavigateBack\(\)\s*else\s*viewModel\.clearResult\(\)\s*\}""").containsMatchIn(failure))
        val drawn = screen.substringAfter("private fun ResultContent(")
        assertTrue("the result does not scroll", ".verticalScroll(rememberScrollState())" in drawn)
        assertTrue("the button passed in is not the one drawn", Regex("""text\s*=\s*stringResource\(button\)""").containsMatchIn(drawn))
    }

    @Test fun `DigiScope's words are for DigiScope only, and another site is named`() {
        assertTrue(Regex("""Error\.DIGISCOPE_REFUSED -> stringResource\(R\.string\.digiscope_signin_refused\)""").containsMatchIn(failure))
        assertTrue(Regex("""Error\.UNAUTHORIZED, DigiIdResult\.Error\.FORBIDDEN ->\s*stringResource\(R\.string\.signin_refused, request\.domain\)""").containsMatchIn(failure))
    }
}
