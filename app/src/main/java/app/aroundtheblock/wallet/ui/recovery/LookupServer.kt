package app.aroundtheblock.wallet.ui.recovery

import app.aroundtheblock.wallet.core.network.DigiScopePins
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
