package app.aroundtheblock.wallet.media

import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import app.aroundtheblock.wallet.ui.navigation.shouldAutoLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Playing holds the auto-lock off, and only playing does. */
class PlaybackActivityTest {
    private val minute = 60_000L

    /** Ticks as MainActivity does, every 5 seconds from a touch at 0, and answers when it locks. */
    private fun locksAt(timeout: Long = minute, playing: (Long) -> Boolean): Long {
        val activity = PlaybackActivity()
        return (5_000L..120 * minute step 5_000).first { now ->
            val used = activity.lastUsedAt(touchedAt = 0, playing = playing(now), now = now)
            shouldAutoLock(WalletState.Unlocked, true, used, 0, now, timeout)
        }
    }

    @Test fun `nothing playing, and it locks as it always did`() = assertEquals(minute, locksAt { false })

    @Test fun `it locks the usual time after the file ends or is paused`() =
        assertEquals(4 * minute + minute, locksAt { it <= 4 * minute })

    @Test fun `it locks 30 minutes and the usual time after the last touch, whatever says it still plays`() =
        assertEquals(31 * minute, locksAt { true })

    @Test fun `a touch is never made older`() {
        val activity = PlaybackActivity()
        activity.lastUsedAt(0, true, 10)
        assertEquals(500, activity.lastUsedAt(500, false, 600))
    }

    @Test fun `the activity asks the player itself, at each tick`() {
        val main = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/MainActivity.kt").readText())
        val used = main.calls("playbackActivity.lastUsedAt").single()
        assertEquals("maxOf(lastInteractionMs, unlockedAtMs)", used.named["touchedAt"])
        assertEquals("(mediaPlayer.state.value as? PlaybackState.Ready)?.playing == true", used.named["playing"])
        assertTrue("last" in main.calls("shouldAutoLock").single().arguments)
    }
}
