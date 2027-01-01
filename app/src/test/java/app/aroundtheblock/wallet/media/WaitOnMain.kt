package app.aroundtheblock.wallet.media

import android.os.Looper
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/**
 * Runs the main thread until [done]. Robolectric's clock goes no faster than the real one meanwhile: the player's
 * limits (5 seconds without progress, 10 to open) go by that clock, and its loading thread works in real time.
 */
internal fun waitOnMain(what: () -> String, done: () -> Boolean) {
    var last = System.nanoTime()
    val end = last + 60_000_000_000
    while (!done()) {
        assertTrue("never: ${what()}", last < end)
        Thread.sleep(5)
        val now = System.nanoTime()
        val passed = (now - last) / 1_000_000
        // Time a loaded machine took away from this process was not the loading thread's either.
        shadowOf(Looper.getMainLooper()).idleFor(minOf(passed, 20), TimeUnit.MILLISECONDS)
        last = now
    }
}

/**
 * For the end of a test that drew something, or held Compose state. Compose keeps one dispatcher for the process, and
 * Robolectric drops what is still posted when a test ends: a dispatcher that waits for a dropped message never draws
 * again, in any later test.
 */
internal fun settleMain() = repeat(20) { shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS) }
