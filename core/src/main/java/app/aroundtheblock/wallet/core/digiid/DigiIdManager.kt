package app.aroundtheblock.wallet.core.digiid

import android.util.Log
import app.aroundtheblock.wallet.core.db.dao.DigiIdHistoryDao
import app.aroundtheblock.wallet.core.db.entity.DigiIdHistoryEntity
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

private const val TAG = "DigiIdManager"

class DigiIdManager(
    baseClient: OkHttpClient,
    private val historyDao: DigiIdHistoryDao,
    private val digiScopeClient: DigiScopeClient,
    /**
     * The one Digi-ID signer. It hands the request's host and callback and this wallet's
     * properties to the core, which chooses the identity and signs; this class decides nothing
     * about which key signs.
     */
    private val signer: DigiIdSigner,
) {
    // Derived from the shared client, so its Tor proxy and timeouts carry over. Redirects are not
    // followed: the signed login goes to the host the user approved, or nowhere. The pinner is the
    // shared client's DigiScope pins plus DigiStamp's two hosts (MARKET-SIGNIN-ID-HOST): the Market
    // signs in at id.digistamp.co, so the signed answer posted there is pinned. A site with no
    // pins here gets ordinary TLS validation, as before.
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .certificatePinner(app.aroundtheblock.wallet.core.network.DigistampPins.certificatePinner())
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /**
     * What the approval screen shows for [request] before the user approves: the address the login would
     * be signed with (U3). Off the main thread: the signer derives a key for it. Nothing is signed.
     */
    suspend fun shownIdentity(request: DigiIdRequest): DigiIdSigner.Shown =
        withContext(Dispatchers.IO) { signer.shownFor(request) }

    /**
     * Signs in to the site [request] names. [shownAddress] is the address the approval screen showed the
     * user for this request ([shownIdentity]); when the signature is by any other address, nothing is
     * posted and the login fails (question 14). It is not optional: an approval is of an address the user
     * saw, so a caller that showed none has nothing to approve, and anything it passes matches no wallet.
     */
    suspend fun authenticate(request: DigiIdRequest, shownAddress: String): DigiIdResult = withContext(Dispatchers.IO) {
        try {
            // ── Security: validate callback domain matches URI ──
            // CRITICAL-4: The callback URL is derived from the scanned QR.
            // Verify it points to exactly the domain shown to the user — the same parsed URL
            // is what the POST below is built from, so the host checked is the host contacted.
            val callback = request.callbackHttpUrl
            if (callback.host != request.domain || callback.username.isNotEmpty() || callback.password.isNotEmpty()) {
                Log.e(TAG, "Callback host mismatch: ${callback.host} vs ${request.domain}")
                return@withContext DigiIdResult.Error(1, "Callback domain doesn't match — possible phishing")
            }

            // HIGH-3: Block plaintext HTTP callbacks — signatures must never travel in cleartext
            if (request.isUnsecure) {
                Log.w(TAG, "Rejecting insecure (HTTP) Digi-ID callback to ${request.domain}")
                return@withContext DigiIdResult.Error(1, "Insecure (HTTP) authentication not allowed")
            }

            // Sign the original digiid:// URI (includes nonce). Which identity signs is the core's
            // choice (BRDigiIdChooseIdentity) for this request's host and callback and this wallet's
            // properties; the history below records which kind signed, it does not decide it.
            val address: String
            val signature: String
            val kind: DigiIdSigner.Kind
            when (val signed = signer.signRequest(request)) {
                is DigiIdSigner.Signed.Answer -> {
                    address = signed.address
                    signature = signed.signature
                    kind = signed.kind
                }
                DigiIdSigner.Signed.Unreadable -> {
                    // Question 7: a stored value this build cannot read signs nothing, and says so.
                    Log.e(TAG, "Digi-ID: this wallet's Digi-ID setting cannot be read; nothing signed")
                    return@withContext DigiIdResult.Error(
                        DigiIdResult.Error.IDENTITY_UNREADABLE,
                        "This wallet's Digi-ID setting cannot be read, so nothing was signed",
                    )
                }
                DigiIdSigner.Signed.Refused -> {
                    Log.e(TAG, "Digi-ID: nothing signed — wallet locked or not initialized")
                    return@withContext DigiIdResult.Error(1, "Wallet is locked — cannot sign")
                }
            }

            // Question 14: the user approved the address on the screen. The wallet's setting can move
            // between the screen and the approval (the Settings toggle); a signature by another address
            // is dropped here, before anything is posted or recorded. Addresses are not logged.
            if (address != shownAddress) {
                Log.e(TAG, "Digi-ID: the signing address is not the one shown; nothing posted")
                return@withContext DigiIdResult.Error(
                    DigiIdResult.Error.ADDRESS_CHANGED,
                    "The sign-in address changed since it was shown, so nothing was sent",
                )
            }

            Log.d(TAG, "Digi-ID: authenticating with ${request.domain}")

            val json = JSONObject().apply {
                put("uri", request.rawUri)
                put("address", address)
                put("signature", signature)
            }

            val body = json.toString().toRequestBody("application/json".toMediaType())
            val httpRequest = Request.Builder()
                .url(callback)
                .post(body)
                .build()

            val response = httpClient.newCall(httpRequest).execute()
            // Only the status decides the result: the answer's body is closed unread.
            response.close()
            val success = response.isSuccessful

            // MEDIUM-2: Don't log response body — could contain tokens or attacker content
            Log.d(TAG, "Digi-ID response: ${response.code}")

            // Persist to history regardless of outcome
            historyDao.insert(
                DigiIdHistoryEntity(
                    domain = request.domain,
                    callbackUrl = request.callbackUrl,
                    address = address,
                    timestamp = System.currentTimeMillis() / 1000,
                    success = success,
                    derivation = if (kind == DigiIdSigner.Kind.SHARED) "legacy" else "site"
                )
            )

            if (success) {
                // If this was a DigiScope login, authenticate the WALLET's own
                // identity with the backend to get a Hub session token.
                // The callback token belongs to whoever's browser generated the QR —
                // the wallet needs its own session tied to its own address.
                // It comes from a fresh challenge (4.1.2 row 37): the server takes a challenge
                // once, so re-posting the approved one for the wallet's session was always refused
                // (401) and the Hub stayed disconnected. Quick login signs as DigiScopeIdentity, the
                // identity the core chose for this login too (DigiScopeIdentityTest), so the token
                // stored is the account this login reached. The core's list says what DigiScope is.
                if (signer.isDigiScopeHost(request.domain)) {
                    Log.i(TAG, "DigiScope domain — authenticating wallet identity for Hub")
                    if (digiScopeClient.quickLogin()) {
                        Log.i(TAG, "Hub JWT obtained for wallet identity")
                    } else {
                        Log.w(TAG, "Hub JWT login failed — Hub will be disconnected")
                    }
                }
                DigiIdResult.Success(request.domain)
            } else if (response.code == DigiIdResult.Error.SERVICE_UNAVAILABLE) {
                // Not a rejection, at any site: the server has sign-in off for now. The screen words it.
                DigiIdResult.Error(response.code, "Sign-in is temporarily unavailable")
            } else if (response.code == DigiIdResult.Error.FORBIDDEN && signer.isDigiScopeHost(request.domain)) {
                // DigiScope answers so when the wallet has no account there. No session is touched.
                DigiIdResult.Error(DigiIdResult.Error.DIGISCOPE_REFUSED, "DigiScope did not sign this wallet in")
            } else {
                DigiIdResult.Error(response.code, "Authentication rejected by server (${response.code})")
            }
        } catch (e: Exception) {
            Log.e(TAG, "authenticate failed", e)
            DigiIdResult.Error(-1, e.message ?: "Authentication failed")
        }
    }
}
