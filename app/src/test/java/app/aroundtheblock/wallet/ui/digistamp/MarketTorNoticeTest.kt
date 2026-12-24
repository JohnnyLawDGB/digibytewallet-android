package app.aroundtheblock.wallet.ui.digistamp

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [MarketTorNotice]: asked while the Tor setting is on, until the user continues once this session. */
class MarketTorNoticeTest {

    @After fun reset() = MarketTorNotice.resetForTest()

    @Test fun `with Tor off the Market loads without the notice`() {
        assertFalse(MarketTorNotice.mustAsk(torEnabled = false))
    }

    @Test fun `with Tor on the notice is shown until the user continues`() {
        assertTrue(MarketTorNotice.mustAsk(torEnabled = true))
        assertTrue("asking does not answer", MarketTorNotice.mustAsk(torEnabled = true))
        MarketTorNotice.accept()
        assertFalse("Continue holds for the session", MarketTorNotice.mustAsk(torEnabled = true))
    }

    /** MARKET-WEBVIEW-TOR: a Tor change forgets the answer, so the next visit with Tor on asks again. */
    @Test fun `a forgotten answer asks again`() {
        MarketTorNotice.accept()
        MarketTorNotice.forget()
        assertTrue("a Continue outlived a Tor change", MarketTorNotice.mustAsk(torEnabled = true))
    }

    @Test fun `the notice says what the site sees`() {
        val english = java.io.File("src/main/res/values/strings_wallet.xml").readText()
        val body = Regex("""<string name="market_tor_notice_body">(.*?)</string>""").find(english)?.groupValues?.get(1)
        assertTrue("no market_tor_notice_body", body != null)
        assertTrue(body!!.contains("not routed through Tor"))
        assertTrue(body.contains("IP address"))
    }
}
