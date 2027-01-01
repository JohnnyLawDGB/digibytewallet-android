package app.aroundtheblock.wallet.core.media

import app.aroundtheblock.wallet.core.ipfs.CidVerifier
import app.aroundtheblock.wallet.core.ipfs.GatewayMissMemory
import app.aroundtheblock.wallet.core.ipfs.IpfsClient
import app.aroundtheblock.wallet.core.network.BoundedBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.Sink
import okio.Timeout
import java.io.OutputStream
import java.security.MessageDigest

/** Ends a fetch with what the user is told. No stack trace: it is an answer, not a fault. */
internal class MediaRefused(val outcome: MediaOutcome) : Exception() {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Asks for an asset's media file: one `HEAD` for its size, one `GET` for its bytes, of ONE host, the pinned
 * DigiScope gateway (owner, 2026-12-31). No public gateway is asked for any kind of CID, no redirect is
 * followed, and nothing is asked twice.
 */
internal class AssetMediaFetcher(
    shared: OkHttpClient,
    private val gateway: String = IpfsClient.TRUSTED_GATEWAYS.single(),
    clock: () -> Long = System::currentTimeMillis,
    private val verifier: CidVerifier = CidVerifier(),
) {
    /** The shared client's routing, lookups, pins and pool, with no redirect and with each request held to its session. */
    internal val client: OkHttpClient = shared.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(MediaSession.Gate)
        .addNetworkInterceptor(MediaSession.Gate)
        .build()

    /** Its own, not [IpfsClient]'s: that one also remembers a file too large to be a picture as "not here". */
    private val misses = GatewayMissMemory(IpfsClient.MISS_FIRST_MS, IpfsClient.MISS_TTL_MS, IpfsClient.MISS_MAX_ENTRIES, clock)

    /** While the server's "not here" for [cid] is remembered: when it is asked again. */
    fun askAgainAt(cid: String): Long? = misses.rememberedUntil(gateway, cid)

    fun size(cid: String, session: MediaSession): AgreedSize =
        session.exchange(client.newCall(session.bind(request(cid).head())), SIZE_TIMEOUT_MS) { response ->
            accept(cid, response)
            AgreedSize(declaredLength(response)?.also(::checkSize))
        }

    /** What arrived: its length, its SHA-256, and whether it is the CID's file (true when the CID cannot say). */
    class Received(val size: Long, val sha256: ByteArray, val matchesCid: Boolean)

    /** Writes the file to [out], which it does not close. */
    fun download(cid: String, agreed: AgreedSize, session: MediaSession, out: OutputStream, onBytes: (Long) -> Unit): Received =
        session.exchange(client.newCall(session.bind(request(cid))), DOWNLOAD_TIMEOUT_MS) { response ->
            accept(cid, response)
            val declared = declaredLength(response)?.also(::checkSize)
            if (agreed.declared != null && declared != null && declared != agreed.declared) {
                throw MediaRefused(if (declared > agreed.declared) MediaOutcome.LargerThanSaid else MediaOutcome.Failed)
            }
            val said = agreed.declared ?: declared
            val sha256 = MessageDigest.getInstance("SHA-256")
            val ofCid = if (MediaCheck.of(cid, verifier) == MediaCheck.BY_FILE_ID) verifier.newDigest(cid) else null
            val sink = HashingSink(out, listOfNotNull(sha256, ofCid), onBytes)
            val body = response.body ?: throw MediaRefused(MediaOutcome.Failed)
            val size = BoundedBody.copyTo(body, said ?: MAX_BYTES, sink)
                ?: throw MediaRefused(if (said != null) MediaOutcome.LargerThanSaid else MediaOutcome.TooLarge(null))
            // A cut answer is not the file. With no length, only a marked end says that it is all there.
            if (if (said != null) size != said else !IpfsClient.endIsMarked(response, -1)) throw MediaRefused(MediaOutcome.Failed)
            Received(size, sha256.digest(), ofCid == null || verifier.matches(cid, ofCid.digest()))
        }

    /**
     * `identity`: set by the caller, it also keeps OkHttp from inflating anything, so the bytes counted are the
     * bytes that crossed the network.
     */
    private fun request(cid: String): Request.Builder = Request.Builder()
        .url(IpfsClient.gatewayUrl(gateway, cid) ?: throw MediaRefused(MediaOutcome.CannotCheck))
        .header("Accept", "application/vnd.ipld.raw")
        .header("Accept-Encoding", "identity")

    /** Refuses every answer but a plain, whole one. */
    private fun accept(cid: String, response: Response) {
        val code = response.code
        if (IpfsClient.isMiss(code)) {
            misses.remember(gateway, cid)
            throw MediaRefused(misses.rememberedUntil(gateway, cid)?.let(MediaOutcome::NotHere) ?: MediaOutcome.Failed)
        }
        if (code == 429) throw MediaRefused(MediaOutcome.Busy(retryAfterMs(response)))
        val encoded = response.headers("Content-Encoding").any { !it.trim().equals("identity", ignoreCase = true) }
        if (code != 200 || encoded) throw MediaRefused(MediaOutcome.Failed)
        misses.forget(gateway, cid)
    }

    private fun checkSize(declared: Long) {
        if (declared > MAX_BYTES) throw MediaRefused(MediaOutcome.TooLarge(declared))
        if (declared == 0L) throw MediaRefused(MediaOutcome.NotMedia)
    }

    /** Read from the header: OkHttp answers 0 for the body of a `HEAD`. One that is no single number refuses the answer. */
    private fun declaredLength(response: Response): Long? {
        val said = response.headers("Content-Length").map { it.trim() }.distinct()
        if (said.isEmpty()) return null
        val digits = said.singleOrNull()?.takeIf { text -> text.isNotEmpty() && text.all { it in '0'..'9' } }
        // More digits than a Long holds is a length, and over any limit.
        return (digits ?: throw MediaRefused(MediaOutcome.Failed)).toLongOrNull() ?: Long.MAX_VALUE
    }

    private fun retryAfterMs(response: Response): Long? =
        response.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            ?.coerceAtMost(MAX_RETRY_AFTER_S)?.times(1_000)

    private class HashingSink(
        private val out: OutputStream,
        private val digests: List<MessageDigest>,
        private val onBytes: (Long) -> Unit,
    ) : Sink {
        private var total = 0L
        override fun write(source: Buffer, byteCount: Long) {
            val bytes = source.readByteArray(byteCount)
            digests.forEach { it.update(bytes) }
            out.write(bytes)
            total += byteCount
            onBytes(total)
        }
        override fun flush() = out.flush()
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    companion object {
        /** The largest file the wallet plays: 32 MiB. */
        const val MAX_BYTES = 32L * 1024 * 1024
        const val DOWNLOAD_TIMEOUT_MS = 10L * 60_000
        /** Leaves room for the shared client's 30 second wait for Tor. */
        const val SIZE_TIMEOUT_MS = 45_000L
        /** A server cannot put "Try again" off for longer than this. */
        const val MAX_RETRY_AFTER_S = 3_600L
    }
}
