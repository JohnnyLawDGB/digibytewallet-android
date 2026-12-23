package app.aroundtheblock.wallet.core.digiscope

import android.content.Context
import app.aroundtheblock.wallet.core.LogSafe
import app.aroundtheblock.wallet.core.hub.ChatMessage
import app.aroundtheblock.wallet.core.hub.DigiRunnerStats
import app.aroundtheblock.wallet.core.hub.LeaderboardEntry
import app.aroundtheblock.wallet.core.hub.UserInfo
import app.aroundtheblock.wallet.core.network.BoundedBody
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class DigiScopeProfile(
    val handle: String?,
    val address: String,
    val tipBalance: Long
)

/** How a Hub sign-in ended. */
enum class HubLogin {
    SIGNED_IN,

    /** The server answered 503: sign-in is switched off there for now. Nothing is wrong on the phone. */
    UNAVAILABLE,

    /** Anything else: no connection, a refused challenge, nothing signed, a login the server refused. */
    FAILED,
}

/** The answer to a profile request. */
sealed class ProfileLoad {
    data class Loaded(val profile: DigiScopeProfile) : ProfileLoad()

    /** The server answered 503. The session is kept: only a 401 ends it. */
    data object Unavailable : ProfileLoad()
    data object Failed : ProfileLoad()
}

/** The runId of a DigiRunner run as the server issues it: 32 lower-case hex characters. */
internal object DigiRunnerRunId {
    private val FORM = Regex("^[0-9a-f]{32}$")

    /** The runId in the run endpoint's answer, or null when there is none of that form. */
    fun parse(answer: String): String? = try {
        (JSONObject(answer).opt("runId") as? String)?.takeIf { FORM.matches(it) }
    } catch (e: org.json.JSONException) {
        null
    }
}

class DigiScopeClient internal constructor(
    baseClient: OkHttpClient,
    context: Context,
    /**
     * Signs a quick-login challenge as this wallet's DigiScope identity and answers
     * "address|signature", or null when the wallet cannot sign. The app passes
     * [DigiScopeIdentity.sign], so quick login signs as the same account a QR login to DigiScope
     * and a Hub post do; a test passes its own. No default: there is no other signer.
     */
    private val signAsDigiScope: (String) -> String?,
    /** This wallet's Hub session store. A test passes one over its own stores. */
    private val tokenStore: HubTokenStore,
) {
    /** The Hub client of the wallet this process runs: its token store is that wallet's own. */
    constructor(baseClient: OkHttpClient, context: Context, signAsDigiScope: (String) -> String?) :
        this(baseClient, context, signAsDigiScope, HubTokenStore(context, ActiveWallet.scope(context)))

    companion object {
        const val BASE_URL = "https://api.digiscope.me/api"

        /** HTTP 503: the server has this switched off for now. It says nothing about the wallet or its session. */
        private const val SERVICE_UNAVAILABLE = 503

        /**
         * The most a single Hub answer may be: 64 KiB — a login challenge or token, a profile, a
         * thread or reply as created, the handle check, game stats and the leaderboard.
         */
        internal const val SMALL_BODY_BYTES = 64L * 1024

        /**
         * The most a Hub list may be: 4 MiB — a page of messages or threads, a thread
         * with its replies. A message is at most 2,000 characters and a thread 5,000.
         */
        internal const val LIST_BODY_BYTES = 4L * 1024 * 1024

        /**
         * [baseClient] with the pins of api.digiscope.me and redirects off: the one way a client that
         * talks to the Hub is built, here and for the revoke that runs without this client
         * ([StoredHubSessionRevoke]).
         */
        internal fun pinned(baseClient: OkHttpClient): OkHttpClient = baseClient.newBuilder()
            .certificatePinner(app.aroundtheblock.wallet.core.network.DigiScopePins.certificatePinner())
            // A pinned host's 3xx is never followed to a host the pins do not cover (4.1.2 row 30, C18).
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        /**
         * The one request that ends a Hub session on the server: [token] sent once to
         * `POST /api/auth/logout` on [client], which is a [pinned] client. Queued, not awaited; the
         * answer is only closed. Never throws.
         */
        internal fun sendLogout(client: OkHttpClient, token: String) {
            try {
                val request = Request.Builder()
                    .url("$BASE_URL/auth/logout")
                    .header("Authorization", "Bearer $token")
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(request).enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        android.util.Log.w("DigiScope", "session revoke not delivered: ${e.javaClass.simpleName}")
                    }
                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        response.use { if (!it.isSuccessful) android.util.Log.w("DigiScope", "session revoke answered ${it.code}") }
                    }
                })
            } catch (e: Exception) {
                android.util.Log.w("DigiScope", "session revoke not sent: ${e.javaClass.simpleName}")
            }
        }
    }

    // Certificate pinning for api.digiscope.me — prevents MITM via rogue CA.
    // Shared pin set — see app.aroundtheblock.wallet.core.network.DigiScopePins (one place to
    // update on rotation, so a stale pin can't linger in one client).
    private val client: OkHttpClient = pinned(baseClient)

    /**
     * The client for the Digi-ID exchange — quick login's challenge and every signed login: the
     * pinned client with redirects off. A signed login reaches the callback it was made for or
     * nowhere: a redirect answer is a failed login and is never followed (ID-002).
     */
    private val digiIdClient: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val appContext: Context = context.applicationContext ?: context

    private var jwtToken: String? = null

    /**
     * Counts the times the Hub session was ended here ([logout], [logoutConfirmed]). A login notes it
     * when it starts and stores its token only if it is still the same: a login that was signed
     * before a sign-out must not put its session back after it (COINOMI-DIGIID-APP U2: the sign-out
     * before a change of signing identity would otherwise be undone by a login signed with the old one).
     */
    private val sessionEpoch = java.util.concurrent.atomic.AtomicInteger(0)
    private val sessionLock = Any()

    /**
     * While true no login stores a token: set by [logoutConfirmed] with `holdLogins`, lifted by
     * [releaseLogins]. A change of the wallet's signing identity holds it from its sign-out until
     * its commit has landed or the change has stopped, so no login signed with the old key can
     * leave a session beside the new setting, not even for the moment before a later sign-out
     * (a process that dies in that moment would keep it).
     */
    @Volatile private var loginsHeld = false

    /** A token whose erase could not be confirmed: kept so the next sign-out can still revoke it. */
    private var unerasedToken: String? = null

    /**
     * A token an ordinary sign-out ([logout], a 401) forgot while its erase did NOT land, or could
     * not be asked: the file still holds the token though the store's view does not, and
     * [logoutConfirmed], which then erases the file, has no other way to name the session to the
     * server. Held only for that: a sign-out whose own erase landed adds nothing here, and what an
     * earlier one left is dropped once a confirmed erase ([logoutConfirmed]) has landed, not before:
     * [HubTokenStore.clear] answering true is no proof about the file. Never logged, never handed out.
     */
    private var lastForgottenToken: String? = null

    /** Whether a forgotten token is still held in memory. For tests: the value itself is never handed out or logged. */
    internal fun forgottenTokenHeld(): Boolean = synchronized(sessionLock) { lastForgottenToken != null }

    init {
        loadToken()
    }

    // ── JWT persistence ───────────────────────────────────────────────────────

    fun persistToken(token: String) = synchronized(sessionLock) {
        tokenStore.save(token)
        jwtToken = token
    }

    private fun persistIfSameSession(token: String, epoch: Int): Boolean = synchronized(sessionLock) {
        if (loginsHeld || sessionEpoch.get() != epoch) return false
        tokenStore.save(token)
        jwtToken = token
        true
    }

    fun loadToken() {
        jwtToken = tokenStore.load()
    }

    // ── Auth ──────────────────────────────────────────────────────────────────

    /**
     * One-tap login — requests a Digi-ID challenge from the server, signs it
     * locally with the wallet's key, and authenticates. No QR scan needed.
     * Returns true on success.
     *
     * It signs with the shared identity key, m/0'/0/0, on purpose: the Hub account is bound to
     * that key's address, and a per-site key would lock the user out of it. What keeps the
     * signature DigiScope's is the check of the challenge before anything is signed (ID-001,
     * [QuickLoginChallengePolicy]); the text checked is the text signed and the text submitted.
     */
    suspend fun quickLogin(): Boolean = signIn() == HubLogin.SIGNED_IN

    /** [quickLogin], saying how it ended: a 503 from either step is [HubLogin.UNAVAILABLE], not a failed login. */
    suspend fun signIn(): HubLogin = withContext(Dispatchers.IO) {
        try {
            // Before anything is signed: a sign-out from here on ends this login too.
            val epoch = sessionEpoch.get()
            // 1. Request challenge
            android.util.Log.i("DigiScope", "quickLogin: requesting challenge")
            val challengeReq = Request.Builder()
                .url("$BASE_URL/auth/digiid/challenge")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val offered = digiIdClient.newCall(challengeReq).execute().use { challengeResp ->
                if (!challengeResp.isSuccessful) {
                    android.util.Log.e("DigiScope", "quickLogin: challenge failed HTTP ${challengeResp.code}")
                    return@withContext if (challengeResp.code == SERVICE_UNAVAILABLE) HubLogin.UNAVAILABLE else HubLogin.FAILED
                }
                val challengeJson = JSONObject(BoundedBody.text(challengeResp.body, SMALL_BODY_BYTES) ?: return@withContext HubLogin.FAILED)
                challengeJson.optString("uri", null)
            }

            // 2. Only a DigiScope login challenge is signed (ID-001)
            val uri = QuickLoginChallengePolicy.accept(offered)
            if (uri == null) {
                android.util.Log.e("DigiScope", "quickLogin: the challenge is not a DigiScope login; nothing signed")
                return@withContext HubLogin.FAILED
            }
            android.util.Log.i("DigiScope", "quickLogin: got challenge, signing")

            // 3. Sign as the wallet's DigiScope identity
            val signResult = signAsDigiScope(uri)
            if (signResult == null) {
                android.util.Log.e("DigiScope", "quickLogin: nothing signed — wallet locked, or its Digi-ID setting unreadable")
                return@withContext HubLogin.FAILED
            }
            val parts = signResult.split("|", limit = 2)
            if (parts.size != 2) return@withContext HubLogin.FAILED
            val address = parts[0]
            val signature = parts[1]
            android.util.Log.i("DigiScope", "quickLogin: signed, submitting callback")

            // 4. Submit to callback
            val ended = loginAt(address, signature, uri, epoch).ended
            android.util.Log.i("DigiScope", "quickLogin: $ended")
            ended
        } catch (e: Exception) {
            // ASSET-LOG-CRLF: not the throwable -- the challenge parse would quote the server body in its trace.
            android.util.Log.e("DigiScope", "quickLogin: exception: ${e::class.java.simpleName}: ${LogSafe.text(e.message)}")
            HubLogin.FAILED
        }
    }

    /**
     * Login to DigiScope using Digi-ID credentials.
     * Returns JWT token on success.
     */
    suspend fun login(address: String, signature: String, uri: String): String? =
        loginAt(address, signature, uri, sessionEpoch.get()).token

    /** A signed login's result: the session token it stored, or why there is none. */
    private class LoginAnswer(val ended: HubLogin, val token: String? = null)

    /** [login] for a session counted at [epoch]: its token is stored only while no sign-out came after. */
    private suspend fun loginAt(address: String, signature: String, uri: String, epoch: Int): LoginAnswer = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject().apply {
                put("address", address)
                put("signature", signature)
                put("uri", uri)
            }
            val body = json.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("$BASE_URL/auth/digiid/callback")
                .post(body)
                .build()

            val token = digiIdClient.newCall(request).execute().use { response ->
                val responseBody = BoundedBody.text(response.body, SMALL_BODY_BYTES)
                // The callback body IS the session JWT — never log it, only the shape of the reply.
                android.util.Log.i("DigiScope", "login callback: HTTP ${response.code} bodyLength=${responseBody?.length ?: -1}")
                if (response.code == SERVICE_UNAVAILABLE) return@withContext LoginAnswer(HubLogin.UNAVAILABLE)
                if (!response.isSuccessful || responseBody == null) return@withContext LoginAnswer(HubLogin.FAILED)

                val responseJson = JSONObject(responseBody)
                // Backend returns sessionToken (not token)
                responseJson.optString("sessionToken",
                    responseJson.optString("token", null))
            }
            if (token != null && !persistIfSameSession(token, epoch)) {
                // The wallet was signed out of the Hub while this login ran. Its session is not kept
                // here, and it is ended on the server as a sign-out ends one.
                android.util.Log.w("DigiScope", "login callback: a sign-out came first; the session is not kept")
                revokeSession(token)
                return@withContext LoginAnswer(HubLogin.FAILED)
            }
            if (token != null) LoginAnswer(HubLogin.SIGNED_IN, token) else LoginAnswer(HubLogin.FAILED)
        } catch (e: Exception) {
            LoginAnswer(HubLogin.FAILED)
        }
    }

    // ── User profile ──────────────────────────────────────────────────────────

    /**
     * Register a pseudonymous handle.
     */
    suspend fun registerHandle(handle: String): Boolean = withContext(Dispatchers.IO) {
        val token = jwtToken ?: return@withContext false
        try {
            val json = JSONObject().apply { put("handle", handle) }
            val body = json.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("$BASE_URL/hub/profile/handle")
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Link a DGB address as the tip wallet.
     */
    suspend fun linkTipWallet(address: String): Boolean = withContext(Dispatchers.IO) {
        val token = jwtToken ?: return@withContext false
        try {
            val json = JSONObject().apply { put("address", address) }
            val body = json.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("$BASE_URL/user/tip/link")
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Get the user's DigiScope profile.
     */
    suspend fun getProfile(): DigiScopeProfile? = (loadProfile() as? ProfileLoad.Loaded)?.profile

    /** [getProfile], telling a 503 (the server has it switched off) from every other failure. */
    suspend fun loadProfile(): ProfileLoad = withContext(Dispatchers.IO) {
        val token = jwtToken ?: return@withContext ProfileLoad.Failed
        try {
            val request = Request.Builder()
                .url("$BASE_URL/hub/profile")
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code == SERVICE_UNAVAILABLE) return@withContext ProfileLoad.Unavailable
                if (!handleAuthResponse(response)) return@withContext ProfileLoad.Failed

                val json = JSONObject(BoundedBody.text(response.body, SMALL_BODY_BYTES) ?: return@withContext ProfileLoad.Failed)
                val profile = json.optJSONObject("profile") ?: json
                ProfileLoad.Loaded(DigiScopeProfile(
                    handle = profile.optString("handle", null),
                    address = profile.optString("address", ""),
                    tipBalance = profile.optLong("tip_balance", profile.optLong("tipBalance", 0))
                ))
            }
        } catch (e: Exception) {
            ProfileLoad.Failed
        }
    }

    // ── Hub REST: messages ────────────────────────────────────────────────────

    /**
     * Fetch recent messages for a channel. Optionally paginate backwards with [before] (Unix ms).
     */
    suspend fun getMessages(channelId: Int, before: Long? = null, limit: Int = 50): List<ChatMessage> =
        withContext(Dispatchers.IO) {
            val token = jwtToken ?: return@withContext emptyList()
            try {
                val urlBuilder = StringBuilder("$BASE_URL/hub/channels/$channelId/messages?limit=$limit")
                if (before != null) urlBuilder.append("&before=$before")

                val request = Request.Builder()
                    .url(urlBuilder.toString())
                    .header("Authorization", "Bearer $token")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext emptyList()

                    val bodyStr = BoundedBody.text(response.body, LIST_BODY_BYTES) ?: return@withContext emptyList()
                    val json = JSONObject(bodyStr)
                    val array = json.optJSONArray("messages") ?: JSONArray(bodyStr)
                    parseChatMessages(array)
                }
            } catch (e: Exception) {
                emptyList()
            }
        }

    // ── Hub REST: moderation ──────────────────────────────────────────────────

    /**
     * Report a message or thread. Exactly one of [messageId] / [threadId] should be non-null.
     */
    suspend fun reportContent(
        messageId: Int? = null,
        threadId: Int? = null,
        reason: String
    ): Boolean = withContext(Dispatchers.IO) {
        val token = jwtToken ?: return@withContext false
        try {
            val json = JSONObject().apply {
                if (messageId != null) put("messageId", messageId)
                if (threadId != null) put("threadId", threadId)
                put("reason", reason)
            }
            val body = json.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("$BASE_URL/hub/report")
                .header("Authorization", "Bearer $token")
                .post(body)
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }

    // ── Hub REST: handle availability ─────────────────────────────────────────

    /**
     * Check whether a hub handle is still available.
     */
    suspend fun checkHandleAvailable(handle: String): Boolean = withContext(Dispatchers.IO) {
        val token = jwtToken ?: return@withContext false
        try {
            val request = Request.Builder()
                .url("$BASE_URL/hub/profile/handle/${handle.trim()}/available")
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext false

                val json = JSONObject(BoundedBody.text(response.body, SMALL_BODY_BYTES) ?: return@withContext false)
                json.optBoolean("available", false)
            }
        } catch (e: Exception) {
            false
        }
    }

    // ── DigiRunner Leaderboard ────────────────────────────────────────────────

    /**
     * Start a DigiRunner run on the server (POST /hub/digirunner/run, answered 201 {"runId"}) and
     * return its runId, which the score of that run is submitted with (DIGIRUNNER-RUNID). Null when
     * signed out, offline, refused, or the server predates runs: the game plays on and the score is
     * submitted without one. The runId and the answer are never logged.
     */
    suspend fun startDigiRunnerRun(): String? = withContext(Dispatchers.IO) {
        val token = jwtToken ?: return@withContext null
        try {
            val request = Request.Builder()
                .url("$BASE_URL/hub/digirunner/run")
                .header("Authorization", "Bearer $token")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    android.util.Log.w("DigiScope", "startRun: HTTP ${response.code}")
                    return@withContext null
                }
                val text = BoundedBody.text(response.body, SMALL_BODY_BYTES) ?: return@withContext null
                DigiRunnerRunId.parse(text)
            }
        } catch (e: Exception) {
            android.util.Log.w("DigiScope", "startRun failed: ${e.javaClass.simpleName}")
            null
        }
    }

    suspend fun submitDigiRunnerScore(score: Int, distance: Int, coins: Int, livesRemaining: Int, runId: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val token = jwtToken
            if (token == null) {
                android.util.Log.e("DigiScope", "submitScore: no token")
                return@withContext false
            }
            android.util.Log.d("DigiScope", "submitScore: score=$score distance=$distance coins=$coins lives=$livesRemaining expected=${distance/100 + coins*5} run=${runId != null}")
            try {
                val json = JSONObject().apply {
                    put("score", score)
                    put("distance", distance)
                    put("coins", coins)
                    put("livesRemaining", livesRemaining)
                    if (runId != null) put("runId", runId)
                }
                val body = json.toString().toRequestBody("application/json".toMediaType())
                val request = Request.Builder()
                    .url("$BASE_URL/hub/digirunner/score")
                    .header("Authorization", "Bearer $token")
                    .post(body)
                    .build()
                client.newCall(request).execute().use { response ->
                    val respBody = BoundedBody.text(response.body, SMALL_BODY_BYTES)
                    android.util.Log.d("DigiScope", "submitScore: ${response.code} — ${LogSafe.text(respBody)}")
                    response.isSuccessful
                }
            } catch (e: Exception) {
                android.util.Log.e("DigiScope", "submitScore exception: ${LogSafe.text(e.message)}")
                false
            }
        }

    suspend fun getDigiRunnerLeaderboard(period: String = "all", limit: Int = 20): List<LeaderboardEntry> =
        withContext(Dispatchers.IO) {
            val token = jwtToken ?: return@withContext emptyList()
            try {
                val request = Request.Builder()
                    .url("$BASE_URL/hub/digirunner/leaderboard?period=$period&limit=$limit")
                    .header("Authorization", "Bearer $token")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext emptyList()
                    val json = JSONObject(BoundedBody.text(response.body, SMALL_BODY_BYTES) ?: return@withContext emptyList())
                    val arr = json.optJSONArray("leaderboard") ?: return@withContext emptyList()
                    (0 until arr.length()).map { i ->
                        val e = arr.getJSONObject(i)
                        LeaderboardEntry(
                            rank = e.optInt("rank", i + 1),
                            handle = e.optString("handle", "Anonymous"),
                            score = e.getInt("score"),
                            distance = e.optInt("distance", 0),
                            coins = e.optInt("coins", 0),
                            createdAt = e.optLong("createdAt", 0)
                        )
                    }
                }
            } catch (e: Exception) { emptyList() }
        }

    suspend fun getDigiRunnerStats(): DigiRunnerStats? = withContext(Dispatchers.IO) {
        val token = jwtToken ?: return@withContext null
        try {
            val request = Request.Builder()
                .url("$BASE_URL/hub/digirunner/me")
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val json = JSONObject(BoundedBody.text(response.body, SMALL_BODY_BYTES) ?: return@withContext null)
                DigiRunnerStats(
                    bestScore = json.optInt("bestScore", 0),
                    bestRank = json.optInt("bestRank", 0),
                    totalGames = json.optInt("totalGames", 0),
                    totalCoins = json.optInt("totalCoins", 0)
                )
            }
        } catch (e: Exception) { null }
    }

    // ── Token helpers ─────────────────────────────────────────────────────────

    /** Check if a response indicates expired session, and clear token if so. */
    private fun handleAuthResponse(response: okhttp3.Response): Boolean {
        if (response.code == 401) {
            // Session expired — clear stale token so isLoggedIn() returns false
            synchronized(sessionLock) {
                val held = jwtToken
                jwtToken = null
                // Kept only while the file may still hold it (the erase did not land or could not be asked).
                if (!runCatching { tokenStore.clear() }.getOrDefault(false)) held?.let { lastForgottenToken = it }
            }
            return false
        }
        return response.isSuccessful
    }

    /** Override in-memory token (e.g. for testing). Use [persistToken] to also save to disk. */
    fun setToken(token: String) { jwtToken = token }
    fun getToken(): String? = jwtToken
    fun isLoggedIn(): Boolean = jwtToken != null

    /**
     * Ends the Hub session on the phone and on the server. The phone forgets the token first, so
     * it is logged out whatever the network does; then the token is sent once to
     * `POST /api/auth/logout`, which deletes the session, so a copy of the token made earlier
     * stops working too. Not followed through a redirect. The answer is only closed: a failed
     * revocation leaves the phone logged out all the same, and the session to expire on its own.
     */
    fun logout() {
        val token = synchronized(sessionLock) {
            sessionEpoch.incrementAndGet()
            val held = jwtToken
            jwtToken = null
            // Kept past this sign-out only while the file may still hold it: the erase did not land
            // or could not be asked. When it landed, the logout sent below is the token's last use.
            if (!runCatching { tokenStore.clear() }.getOrDefault(false)) held?.let { lastForgottenToken = it }
            held
        }
        if (!token.isNullOrBlank()) revokeSession(token)
    }

    /**
     * [logout] for a caller that has to know (COINOMI-DIGIID-APP U2, before a wallet's signing
     * identity changes): true only when the erase of this wallet's token store LANDED and was read
     * back ([HubTokenStore.eraseLanded]; a failed erase stays owed there until one lands). The
     * phone forgets the token first, and the server is told once per call, best effort, whatever the
     * erase answered. The token sent is the running one, else the stored one, else the one a failed
     * erase left behind, else the last one an unchecked sign-out forgot: a retry after a failed erase
     * revokes again, and so does the erase of a token only the file still held. A token this client
     * never held and the store's view no longer shows cannot be named to the server: its file copy
     * is erased all the same, and the session expires on its own.
     *
     * With [holdLogins] no login stores a token from here until [releaseLogins], whatever this
     * answers. A login already in flight never puts a session back ([sessionEpoch]).
     */
    fun logoutConfirmed(holdLogins: Boolean = false): Boolean {
        val (token, erased) = synchronized(sessionLock) {
            if (holdLogins) loginsHeld = true
            sessionEpoch.incrementAndGet()
            val held = jwtToken ?: runCatching { tokenStore.stored() }.getOrNull() ?: unerasedToken ?: lastForgottenToken
            jwtToken = null
            val gone = runCatching { tokenStore.eraseLanded() }.getOrDefault(false)
            unerasedToken = if (gone) null else held
            if (gone) lastForgottenToken = null
            held to gone
        }
        if (!token.isNullOrBlank()) revokeSession(token)
        return erased
    }

    /**
     * Lifts [logoutConfirmed]'s hold. A login that started while it was held (so possibly signed
     * with the identity the change replaced) still stores nothing when it finishes after this.
     */
    fun releaseLogins() = synchronized(sessionLock) {
        sessionEpoch.incrementAndGet()
        loginsHeld = false
    }

    private fun revokeSession(token: String) = sendLogout(digiIdClient, token)

    // ── JSON helpers ──────────────────────────────────────────────────────────

    private fun parseUserInfo(obj: JSONObject?): UserInfo = UserInfo.fromJson(obj)

    private fun parseChatMessages(array: JSONArray): List<ChatMessage> =
        (0 until array.length()).map { i -> parseChatMessage(array.getJSONObject(i)) }

    private fun parseChatMessage(obj: JSONObject): ChatMessage = ChatMessage(
        id = obj.optInt("id"),
        content = obj.getString("content"),
        // A REST history row carries handle / address / is_bot on the row itself; a broadcast nests them in `from`.
        from = parseUserInfo(obj.optJSONObject("from") ?: obj),
        timestamp = parseDatetimeToMs(obj.optString("created_at", obj.optString("timestamp", ""))),
        signature = obj.optString("signature", "")
    )

    /** Parse SQLite DATETIME string ("2026-03-28 00:38:46") or Unix ms to epoch ms. */
    private fun parseDatetimeToMs(value: String): Long {
        if (value.isBlank()) return System.currentTimeMillis()
        // Try as Unix ms (numeric)
        value.toLongOrNull()?.let { return it }
        // Parse as DATETIME string
        return try {
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
            fmt.parse(value)?.time ?: System.currentTimeMillis()
        } catch (e: Exception) {
            System.currentTimeMillis()
        }
    }
}
