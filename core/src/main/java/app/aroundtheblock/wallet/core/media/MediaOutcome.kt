package app.aroundtheblock.wallet.core.media

import app.aroundtheblock.wallet.core.ipfs.CidVerifier
import app.aroundtheblock.wallet.core.tor.TorRoute
import java.io.File

/**
 * What vouches for an asset's media file. A function of its CID and of nothing else: never stored, and never
 * [BY_FILE_ID] for a dag-pb CID, however that CID is written.
 */
enum class MediaCheck {
    /** "Checked against the asset's file ID": the CID is the hash of the file's bytes, and they matched it. */
    BY_FILE_ID,

    /** "Served by DigiScope": the CID hashes a tree of blocks. The pinned server is believed. */
    BY_SERVER;

    companion object {
        /** Null for a CID whose file this wallet can neither check nor get unwrapped: it is not asked for. */
        fun of(cid: String, verifier: CidVerifier = CidVerifier()): MediaCheck? = when (verifier.codec(cid)) {
            CidVerifier.CODEC_DAG_PB -> BY_SERVER
            CidVerifier.CODEC_RAW -> if (verifier.newDigest(cid) != null) BY_FILE_ID else null
            else -> null
        }
    }
}

/** The size a download is held to: what the server declared, or the wallet's limit when it declared none. */
data class AgreedSize(val declared: Long?) {
    /** The most that can arrive. */
    val atMost: Long get() = declared ?: AssetMediaFetcher.MAX_BYTES
}

/** The user's answers, asked for in this order. Each is asked at most once for one tap. */
interface MediaConsent {
    /**
     * The Tor setting is on and the app has fallen back to a direct connection. Asked before anything is sent,
     * on every tap (owner, 2026-12-31): the size request already carries the file ID and the device's address.
     */
    suspend fun directWithTorOn(): Boolean

    /** Asked before the file itself. Whether the user is shown a question (mobile data, Tor) is the screen's to decide. */
    suspend fun download(size: AgreedSize, route: TorRoute): Boolean
}

/** Why a download was stopped. */
enum class MediaStop { ROUTE_CHANGED, LOCKED, BACKGROUND, LEFT, CANCELLED, WALLET_SWITCH, REPLACED, CLOSED }

/** How one tap ended. Whatever is not [Ready] kept nothing. */
sealed interface MediaOutcome {
    /** [media] was read from the file's bytes just now, and [file] is to be opened as that and from [MediaFile.start]. */
    data class Ready(val file: File, val media: MediaFile, val check: MediaCheck) : MediaOutcome

    /** Not a CID, or one of a kind this wallet cannot check. Nothing was requested. */
    data object CannotCheck : MediaOutcome

    /** The server does not have the file. It is asked again after [askAgainAt] (wall clock, milliseconds). */
    data class NotHere(val askAgainAt: Long) : MediaOutcome

    /** Over [AssetMediaFetcher.MAX_BYTES]; [declared] is what the server said, when it said. */
    data class TooLarge(val declared: Long?) : MediaOutcome
    data object LargerThanSaid : MediaOutcome

    /** The server is busy, for [retryAfterMs] more when it said how long. */
    data class Busy(val retryAfterMs: Long?) : MediaOutcome
    data object WaitingForTor : MediaOutcome
    data object NoSpace : MediaOutcome
    data object Declined : MediaOutcome
    data class Stopped(val why: MediaStop) : MediaOutcome

    /** The bytes do not hash to the CID. */
    data object WrongFile : MediaOutcome
    data object NotMedia : MediaOutcome

    /** A video or a song in a format this wallet does not play ([FileRefusal.FORMAT_NOT_PLAYED]). */
    data object FormatNotPlayed : MediaOutcome

    data object Protected : MediaOutcome

    /** Longer than [MediaFileCheck.MAX_PLAY_SECONDS]. */
    data object TooLong : MediaOutcome

    /** Anything that may be different a moment later: a timeout, a broken connection, an error of the server's. */
    data object Failed : MediaOutcome
}
