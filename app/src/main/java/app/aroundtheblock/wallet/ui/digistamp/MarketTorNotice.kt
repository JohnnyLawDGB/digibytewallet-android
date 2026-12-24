package app.aroundtheblock.wallet.ui.digistamp

/**
 * Whether the Market screen must first say that it is not routed through Tor.
 *
 * The Market is a WebView, and a WebView's network stack does not use the app's proxy: with the
 * user's Tor setting on, the site still sees the device's own address. So while the setting is on
 * the screen asks before anything loads. A "Continue" holds for the rest of the session (the
 * process) or until the Tor setting next changes, whichever is first ([forget], called by
 * `MarketTorChange`); "Cancel" leaves the screen and asks again next time.
 *
 * The text is in the string resources, in every language: `market_tor_notice_title`,
 * `market_tor_notice_body` and `market_tor_notice_continue`.
 */
object MarketTorNotice {

    @Volatile private var acceptedThisSession = false

    /** True when the notice must be shown before the Market loads. */
    fun mustAsk(torEnabled: Boolean): Boolean = torEnabled && !acceptedThisSession

    /** The user chose Continue: do not ask again this session. */
    fun accept() {
        acceptedThisSession = true
    }

    /** The Tor setting changed (MARKET-WEBVIEW-TOR): a Continue given before it answers nothing now. */
    fun forget() {
        acceptedThisSession = false
    }

    /** Test seam: forget the session's answer. */
    internal fun resetForTest() = forget()
}
