package app.aroundtheblock.wallet.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * RECONCILE-RESULT-IN-VIEW: after a tap on "Scan for missing funds" the scan's progress and its
 * result are in view without scrolling. They used to be drawn at the very end of the screen, below
 * the stuck-send and rebuild sections, so a tap seemed to do nothing until the user scrolled.
 *
 * Two things hold it, and this gate reads both from the source (a Compose screen this JVM cannot
 * run): the status block sits directly under the scan button, above the stuck-send section, and
 * the screen scrolls that block into view when the scan starts and again when it ends.
 */
class ReconcileResultInViewGateTest {

    private val text = File("src/main/java/app/aroundtheblock/wallet/ui/settings/ReconcileScreen.kt").readText()

    private fun at(what: String): Int {
        val i = text.indexOf(what)
        assertTrue("ReconcileScreen no longer has `$what`; point this gate at the new shape", i >= 0)
        return i
    }

    @Test
    fun `the progress and the result sit directly under the scan button`() {
        val button = at("onClick = runScan")
        val status = at("when (val s = state)")
        val stuck = at("R.string.reconcile_stuck_title")
        val rebuild = at("R.string.reconcile_rebuild_title")
        assertTrue("the scan status is drawn above the scan button", status > button)
        assertTrue("the scan status is drawn below the stuck-send section, out of view after a tap", status < stuck)
        assertTrue("the scan status is drawn below the rebuild section, out of view after a tap", status < rebuild)
        assertEquals("one status block", 1, Regex("""when \(val s = state\)""").findAll(text).count())
    }

    @Test
    fun `the status block is brought into view when the scan starts and when it ends`() {
        val requester = Regex("""val (\w+) = remember \{ BringIntoViewRequester\(\) \}""").find(text)
        assertTrue("the screen holds no BringIntoViewRequester", requester != null)
        val name = requester!!.groupValues[1]
        val status = at("when (val s = state)")
        val attach = at(".bringIntoViewRequester($name)")
        // The modifier belongs to the container that wraps the status block.
        assertTrue("the requester is not attached just above the status block", attach < status && status - attach < 400)
        // Keyed on the kind of state, so it fires once per phase (Scanning, then Done or Failed),
        // not on every progress tick, which would drag a user back who scrolled away.
        assertTrue(
            "the screen does not bring the status into view on each change of phase",
            Regex("""LaunchedEffect\(state::class\)""").containsMatchIn(text) && text.contains("$name.bringIntoView()"),
        )
    }
}
