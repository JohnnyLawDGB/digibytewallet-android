package app.aroundtheblock.wallet.core.model

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class DigiIdRequest(
    val rawUri: String,       // original digiid://... URI (signed + echoed in POST)
    val callbackUrl: String,  // https/http callback, verbatim; the per-site key's derivation input
    val nonce: String,
    val isUnsecure: Boolean,  // http vs https
    val domain: String,       // shown to the user; always callbackHttpUrl.host
    val callbackHttpUrl: HttpUrl  // the one parse of callbackUrl: the check and the POST use it
) {
    companion object {
        /**
         * MSG-LEN: the longest Digi-ID URI taken in, in UTF-16 units. A real one is a callback URL and a
         * nonce, a few hundred characters; the largest QR code holds 2,953 bytes. 4,096 is above both and
         * far below the 0xffff where a signed message's length needs a longer compact size. A longer URI
         * is refused at intake, the deep link and every other path, since all of them parse here.
         */
        const val MAX_URI_LENGTH = 4096

        /** MSG-LEN: whether [uri] is short enough to be taken in as a Digi-ID request at all. */
        fun withinLengthCap(uri: String): Boolean = uri.length <= MAX_URI_LENGTH

        fun parse(uri: String): DigiIdRequest? {
            if (!withinLengthCap(uri)) return null
            if (!uri.startsWith("digiid://")) return null
            val withoutScheme = uri.removePrefix("digiid://")
            val parts = withoutScheme.split("?", limit = 2)
            val callbackPath = parts[0]
            val params = if (parts.size > 1) {
                parts[1].split("&").associate {
                    val kv = it.split("=", limit = 2)
                    kv[0] to (kv.getOrNull(1) ?: "")
                }
            } else emptyMap()

            val nonce = params["x"] ?: return null
            val unsecure = params["u"] == "1"
            val scheme = if (unsecure) "http" else "https"
            // Kept verbatim: the per-site identity key is derived from this exact string, so a
            // respelling of an ordinary callback would silently move its users to a new identity.
            val callbackUrl = "$scheme://$callbackPath"

            // CRITICAL-4: the domain shown, the host checked and the host the POST connects to are
            // one value, taken from this single parse. It is OkHttp's parse because OkHttp makes
            // the request, and the authority is accepted only when its text already IS that host.
            val url = callbackUrl.toHttpUrlOrNull() ?: return null
            if (!isPlainAuthority(callbackPath.substringBefore('/'), url)) return null

            return DigiIdRequest(uri.trim(), callbackUrl, nonce, unsecure, url.host, url)
        }

        /**
         * True when [authority] (the text between `digiid://` and the first `/`) is exactly
         * `host` or `host:port` as OkHttp parsed it, up to letter case. That refuses:
         *  - user info (`name@host`, `name:port@host`) — OkHttp connects to the part after `@`;
         *  - anything outside printable ASCII — OkHttp maps such a host through IDNA, so the host
         *    it contacts is not the text that was shown;
         *  - any other spelling OkHttp rewrites (percent escapes, a backslash, a fragment, a port
         *    with leading zeros, a bracketed IPv6 literal).
         */
        private fun isPlainAuthority(authority: String, url: HttpUrl): Boolean {
            if (authority.isEmpty() || authority.any { it.code !in 0x21..0x7e }) return false
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
            val expected = if (':' in authority) "${url.host}:${url.port}" else url.host
            return authority.lowercase() == expected
        }
    }
}

sealed class DigiIdResult {
    data class Success(val domain: String) : DigiIdResult()
    data class Error(val code: Int, val message: String) : DigiIdResult() {
        companion object {
            /**
             * This wallet's Digi-ID setting is stored and this build cannot read it, so nothing was
             * signed (COINOMI-DIGIID-APP question 7). The screen says so in the user's language.
             * Not an HTTP status (those are 100 and up), and not 1 or -1.
             */
            const val IDENTITY_UNREADABLE = 2

            /**
             * The wallet would sign as another address than the one the approval screen showed, so
             * nothing was posted (COINOMI-DIGIID-APP question 14). The screen says so in the user's
             * language and shows the address again.
             */
            const val ADDRESS_CHANGED = 3

            /**
             * The site answered the login with HTTP 503: its sign-in is off for now. That is what the
             * status means at any site, so the screen says so for every one of them, in the user's
             * language, and not that the login was rejected.
             */
            const val SERVICE_UNAVAILABLE = 503

            /**
             * DigiScope (the core's list of hosts) answered the login with HTTP 403. The signature was
             * good; most often the wallet has no account there and new ones are not open, but a rate
             * limit answers the same, so the screen names the account as a possible reason only. Not an
             * HTTP status, so that it is told apart from any other site's 403 ([FORBIDDEN]).
             */
            const val DIGISCOPE_REFUSED = 4

            /** The site did not accept the login (HTTP 401). The request is used up. */
            const val UNAUTHORIZED = 401

            /** A site other than DigiScope refused the login (HTTP 403). The request is used up. */
            const val FORBIDDEN = 403
        }
    }
}
