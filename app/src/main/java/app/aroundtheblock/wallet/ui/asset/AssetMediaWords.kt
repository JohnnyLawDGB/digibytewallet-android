package app.aroundtheblock.wallet.ui.asset

import androidx.annotation.StringRes
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.media.AgreedSize
import app.aroundtheblock.wallet.core.media.MediaOutcome
import app.aroundtheblock.wallet.core.media.MediaStop
import app.aroundtheblock.wallet.core.tor.TorRoute
import app.aroundtheblock.wallet.media.PlaybackEnd

/**
 * What a card says when a tap did not lead to a file that plays to its end. One sentence or two, true of
 * everything that leads to it.
 */
data class MediaMessage(
    @StringRes val text: Int,
    /** "Try again" is offered now. */
    val again: Boolean,
    /** A size named in the text, in bytes. */
    val size: Long? = null,
    /** Another tap asks nobody before this (wall clock, milliseconds). It is named in the text, and Play is back then. */
    val notBefore: Long? = null,
)

/** What is asked before a download: every notice that applies, once. */
data class MediaQuestion(
    val torIsOff: Boolean,
    val overTor: Boolean,
    val metered: Boolean,
    /** In bytes: the size the server said ([exact]), or the most that can arrive. */
    val size: Long,
    val exact: Boolean,
)

object AssetMediaWords {
    /** The wallet's limit for one file. */
    val MAX_BYTES: Long = AgreedSize(null).atMost

    val STARTING = MediaMessage(R.string.am_starting, again = true)

    /** Null: nothing to say, and the card is as it was before the tap. */
    fun of(outcome: MediaOutcome, now: Long): MediaMessage? = when (outcome) {
        is MediaOutcome.Ready, MediaOutcome.Declined -> null
        MediaOutcome.CannotCheck -> MediaMessage(R.string.am_cannot_check, again = false)
        is MediaOutcome.NotHere -> MediaMessage(R.string.am_not_here, again = false, notBefore = outcome.askAgainAt)
        is MediaOutcome.TooLarge -> tooLarge(outcome.declared)
        MediaOutcome.LargerThanSaid -> MediaMessage(R.string.am_larger_than_said, again = false)
        is MediaOutcome.Busy -> when (val wait = outcome.retryAfterMs?.takeIf { it > 0 }) {
            null -> MediaMessage(R.string.am_busy, again = true)
            else -> MediaMessage(R.string.am_busy_until, again = false, notBefore = now + wait)
        }
        MediaOutcome.WaitingForTor -> MediaMessage(R.string.am_no_tor, again = true)
        MediaOutcome.NoSpace -> MediaMessage(R.string.am_no_space, again = true)
        is MediaOutcome.Stopped -> of(outcome.why)
        MediaOutcome.WrongFile -> MediaMessage(R.string.am_wrong_file, again = false)
        MediaOutcome.NotMedia -> MediaMessage(R.string.am_not_media, again = false)
        MediaOutcome.FormatNotPlayed -> MediaMessage(R.string.am_format, again = false)
        MediaOutcome.Protected -> MediaMessage(R.string.am_protected, again = false)
        MediaOutcome.TooLong -> MediaMessage(R.string.am_too_long, again = false)
        MediaOutcome.Failed -> MediaMessage(R.string.am_failed, again = true)
    }

    private fun of(why: MediaStop): MediaMessage? = when (why) {
        MediaStop.ROUTE_CHANGED -> MediaMessage(R.string.am_route_changed, again = true)
        MediaStop.CLOSED -> MediaMessage(R.string.am_closed, again = false)
        // The user did it, or cannot see the card.
        MediaStop.LOCKED, MediaStop.BACKGROUND, MediaStop.LEFT, MediaStop.CANCELLED, MediaStop.WALLET_SWITCH, MediaStop.REPLACED -> null
    }

    /** The size is named only when it reads as more than the limit does. */
    private fun tooLarge(declared: Long?): MediaMessage = when {
        declared == null || declared > MAX_NAMED_BYTES || roundedUp(declared) <= roundedUp(MAX_BYTES) ->
            MediaMessage(R.string.am_too_large, again = false)
        else -> MediaMessage(R.string.am_too_large_size, again = false, size = declared)
    }

    fun of(end: PlaybackEnd): MediaMessage? = when (end) {
        PlaybackEnd.FINISHED, PlaybackEnd.STOPPED -> null
        PlaybackEnd.CANNOT_PLAY_FORMAT -> MediaMessage(R.string.am_cannot_play_format, again = false)
        PlaybackEnd.PROTECTED -> MediaMessage(R.string.am_protected, again = false)
        PlaybackEnd.PICTURE_TOO_LARGE -> MediaMessage(R.string.am_picture_too_large, again = false)
        PlaybackEnd.PICTURE_TOO_LARGE_FOR_PHONE -> MediaMessage(R.string.am_picture_too_large_phone, again = false)
        PlaybackEnd.PICTURE_TOO_SMALL -> MediaMessage(R.string.am_picture_too_small, again = false)
        PlaybackEnd.TOO_LONG -> MediaMessage(R.string.am_too_long, again = false)
        PlaybackEnd.TIME_LIMIT -> MediaMessage(R.string.am_time_limit, again = true)
        PlaybackEnd.LOW_MEMORY -> MediaMessage(R.string.am_low_memory, again = true)
        PlaybackEnd.BROKEN -> MediaMessage(R.string.am_broken, again = true)
        PlaybackEnd.PHONE_FAILED -> MediaMessage(R.string.am_phone_failed, again = true)
    }

    /** Asked before anything is sent, so the size is not known. Every time (owner, 2026-12-31). */
    fun beforeGoingDirect(metered: Boolean) =
        MediaQuestion(torIsOff = true, overTor = false, metered = metered, size = MAX_BYTES, exact = false)

    /** What is asked with the size known; null for nothing. [asked] is the question this tap has already answered yes to. */
    fun beforeDownload(size: AgreedSize, route: TorRoute, metered: Boolean, asked: MediaQuestion?): MediaQuestion? {
        val overTor = route is TorRoute.Socks
        val meteredIsNew = metered && asked?.metered != true
        if (!overTor && !meteredIsNew) return null
        return MediaQuestion(torIsOff = false, overTor = overTor, metered = metered, size = size.atMost, exact = size.declared != null)
    }

    /**
     * [bytes] as the platform's formatter will show it, but never less: it rounds to the nearest. It goes to the
     * next unit above 900, and shows hundredths below one, tenths below ten, and whole units from there.
     */
    fun roundedUp(bytes: Long): Long {
        // A server can name any number.
        val bytes = bytes.coerceIn(0, MAX_ROUNDED_BYTES)
        var unit = 1L
        while (bytes > 900 * unit && unit < LARGEST_UNIT) unit *= 1_000
        val step = when {
            bytes < unit -> unit / 100
            bytes < 10 * unit -> unit / 10
            else -> unit
        }.coerceAtLeast(1)
        return (bytes + step - 1) / step * step
    }

    private const val MAX_ROUNDED_BYTES = 1_000_000_000_000_000L
    private const val LARGEST_UNIT = 1_000_000_000_000L

    /** A server can say any number. One over this is not worth naming. */
    private const val MAX_NAMED_BYTES = 1_000_000_000_000L
}
