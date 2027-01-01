package app.aroundtheblock.wallet.media

/**
 * A file that plays counts as using the wallet, for the auto-lock (owner, 2026-12-31): while it plays and not
 * while it is paused, and for at most [MediaLimits.MAX_PLAY_MS] after the last touch, whatever the player says.
 */
class PlaybackActivity {
    private var lastPlayingAt: Long? = null

    /** When the wallet was last in use, as of [now]. [touchedAt] is the last touch or unlock. All on one clock. */
    fun lastUsedAt(touchedAt: Long, playing: Boolean, now: Long): Long {
        if (playing) lastPlayingAt = now
        val played = lastPlayingAt ?: return touchedAt
        return maxOf(touchedAt, minOf(played, touchedAt + MediaLimits.MAX_PLAY_MS))
    }
}
