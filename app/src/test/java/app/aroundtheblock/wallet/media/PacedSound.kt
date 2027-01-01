package app.aroundtheblock.wallet.media

import android.media.AudioTrack
import android.os.SystemClock
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioTrack

/**
 * A sound output that takes as long as the sound lasts, on Robolectric's clock. Its own one has played whatever it was
 * given at once: the player's position then jumps by all that was read ahead, past what it has, and stands there.
 */
@Implements(AudioTrack::class)
class PacedSound : ShadowAudioTrack() {
    @RealObject private lateinit var track: AudioTrack
    private var played = 0.0
    private var lookedAt = SystemClock.uptimeMillis()

    @Synchronized
    @Implementation
    override fun getPlaybackHeadPosition(): Int {
        val now = SystemClock.uptimeMillis()
        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) played += (now - lookedAt) * track.sampleRate / 1_000.0
        lookedAt = now
        played = minOf(played, super.getPlaybackHeadPosition().toDouble())
        return played.toInt()
    }
}
