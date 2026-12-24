package app.aroundtheblock.wallet.ui.digistamp

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source gate for MARKET-WEBVIEW-TOR: what `MarketTorChangeTest` proves of the reset is wired where
 * it must be, so a later change cannot take it out again.
 *
 *  - the process binds the reset to the Tor setting at start, after the launch isolation;
 *  - the Market screen opens nothing until the latest change is settled: the check comes before the
 *    Tor notice and before the web content, and the content is not in its refusing branch;
 *  - the reset ends the session through `MarketSessionEnd` (the routine that destroys the retained
 *    view and reads the cookie jar back), not through a call of its own.
 */
class MarketTorChangeGateTest {

    private fun read(rel: String) = File("src/main/java/app/aroundtheblock/wallet/$rel").readText()
    private val screen = KotlinSourceGate.of(read("ui/digistamp/DigistampScreen.kt"))

    private fun bodyOf(gate: KotlinSourceGate, name: String): IntRange {
        val declared = Regex("""fun\s+$name\s*\(""").find(gate.code) ?: error("no fun $name")
        var depth = 0
        var at = declared.range.last
        do {
            when (gate.code[at]) {
                '(' -> depth++
                ')' -> depth--
            }
            at++
        } while (depth > 0)
        return gate.blockAt(gate.code.indexOf('{', at)) ?: error("unbalanced body of $name")
    }

    @Test fun `the process binds the reset after the launch isolation`() {
        val app = KotlinSourceGate.of(read("DigiByteApp.kt"))
        val onCreate = bodyOf(app, "onCreate")
        val isolation = app.calls("WebSessionIsolation.isolateAtLaunch", onCreate)
        val bind = app.calls("MarketTorChange.bind", onCreate)
        assertEquals("onCreate does not bind the Market's Tor reset exactly once", 1, bind.size)
        assertEquals(1, isolation.size)
        assertTrue("the reset is bound before the launch isolation", isolation.single().range.first < bind.single().range.first)
    }

    @Test fun `the screen opens nothing until the Tor change is settled`() {
        val entry = bodyOf(screen, "DigistampScreen")
        val settled = screen.calls("MarketTorChange.isSettledNow", entry)
        assertEquals("DigistampScreen does not check the Tor change exactly once", 1, settled.size)
        val asks = screen.calls("MarketTorNotice.mustAsk", entry).single()
        assertTrue(
            "the notice's answer is read before the Tor change is checked (it may be one the change has not taken back)",
            settled.single().range.first < asks.range.first,
        )
        val held = Regex("""val\s+(\w+)\s*=\s*remember\s*\{\s*MarketTorChange\.isSettledNow""").find(screen.code)
            ?: error("the check's answer is not held for the screen")
        val name = held.groupValues[1]
        val refusing = screen.branchesOn("!$name", entry)
        assertEquals("no branch refuses an unsettled change", 1, refusing.size)
        val branch = refusing.single()
        assertTrue("the refusing branch does not leave", screen.calls("onCancel", branch).isNotEmpty())
        val notice = screen.calls("MarketTorNoticeDialog", entry).single()
        val content = screen.calls("DigistampWebContent", entry).single()
        assertTrue("the notice can show before the refusal", branch.first < notice.range.first)
        assertTrue("the web content can show before the refusal", branch.first < content.range.first)
        assertTrue("the web content is in the refusing branch", content.range.first !in branch)
        assertTrue("the notice is in the refusing branch", notice.range.first !in branch)
    }

    @Test fun `the screen asks the gate with the setting's own change count`() {
        val entry = bodyOf(screen, "DigistampScreen")
        val settled = screen.calls("MarketTorChange.isSettledNow", entry).single()
        assertTrue(
            "the gate is not asked with TorManager.settingChanges",
            screen.code.substring(settled.range).contains("settingChanges"),
        )
    }

    @Test fun `the reset ends the session through MarketSessionEnd`() {
        val src = read("ui/digistamp/MarketTorChange.kt")
        assertTrue("the reset does not end the Market session", src.contains("MarketSessionEnd.onDevice"))
        assertTrue("the reset does not mark the web data for the next launch", src.contains("WebSessionIsolation.markTorChanged"))
        assertTrue("the reset does not follow the Tor setting", src.contains("settingChanges"))
    }
}
