package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.network.DigiScopePins
import app.aroundtheblock.wallet.core.network.DigistampPins
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The server a Recover funds lookup goes to, as the notice names it. [endpoint] is the exact
 * address requests use; a lookup starts only while it is still the one the user was shown.
 */
data class LookupServer(val endpoint: String, val name: String, val isDigiScope: Boolean) {
    companion object {
        /** [endpoint] is `DgbNodeClient.endpoint()`: the configured server, or DigiScope. */
        fun of(endpoint: String): LookupServer {
            val url = endpoint.toHttpUrlOrNull()
            if (url?.host == DigiScopePins.HOST) {
                return LookupServer(endpoint, "DigiScope (${DigiScopePins.HOST})", isDigiScope = true)
            }
            val name = when {
                // Shown without any user name or password the address carries.
                url == null -> endpoint.substringAfterLast('@')
                url.port == HttpUrl.defaultPort(url.scheme) -> url.host
                else -> "${url.host}:${url.port}"
            }
            return LookupServer(endpoint, name, isDigiScope = false)
        }
    }
}

/** What the notice before a lookup says: what is sent, then who gets it. [text] resolves a string. */
internal fun lookupNotice(server: LookupServer, text: (Int, Array<out Any>) -> String): List<String> {
    fun t(id: Int, vararg args: Any) = text(id, args)
    return listOf(
        t(R.string.rf_notice_body, t(R.string.rf_scan_for_funds)),
        if (server.isDigiScope) t(R.string.rf_notice_server, server.name)
        else t(R.string.rf_notice_server_custom, server.name, t(R.string.set_scan_funds)),
    )
}

/**
 * Said above the Sweep button. Moving coins reads their transactions from the asset servers
 * (AppModule.provideAssetNetworkClient and assetStackSource), whatever lookup server is set. The
 * transfer-rule check before an asset moves walks its history back to the issuance
 * (AssetManager.verifyTransferRulesForTx), so earlier transactions' IDs go there too.
 */
internal fun sweepNotice(text: (Int, Array<out Any>) -> String): String =
    text(R.string.rf_notice_sweep, arrayOf(DigistampPins.HOST, DigiScopePins.HOST)) + " " +
        text(R.string.rf_notice_sweep_rules, emptyArray())
