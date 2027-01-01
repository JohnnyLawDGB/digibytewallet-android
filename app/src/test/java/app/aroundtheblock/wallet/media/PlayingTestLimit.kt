package app.aroundtheblock.wallet.media

import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Ends a test that plays a file and hangs, and fails it by name. JUnit's own timeout runs the test on another thread,
 * which cannot be Robolectric's main one. So this one stays there, and past [seconds] of real time another thread gets
 * it going: an interrupt ends a wait or a sleep, and Media3 waits for its playback thread without looking at
 * interrupts, for half a second of a clock that stands still here unless somebody moves it.
 *
 * The limit is for a loaded CI machine: these tests take seconds, and give up waiting by themselves after 60.
 */
class PlayingTestLimit(private val seconds: Long = 240) : TestRule {
    override fun apply(test: Statement, description: Description) = object : Statement() {
        override fun evaluate() {
            val running = Thread.currentThread()
            val over = CountDownLatch(1)
            var stuckAt: Array<StackTraceElement>? = null
            val watch = Thread({
                if (over.await(seconds, TimeUnit.SECONDS)) return@Thread
                stuckAt = running.stackTrace
                while (!over.await(20, TimeUnit.MILLISECONDS)) {
                    running.interrupt()
                    ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
                }
            }, "PlayingTestLimit").apply { isDaemon = true; start() }
            val outcome = runCatching { test.evaluate() }
            over.countDown()
            // An interrupt can still be on its way, or have come with nothing left to wait for.
            while (watch.isAlive) runCatching { watch.join() }
            Thread.interrupted()
            stuckAt?.let { at ->
                throw AssertionError("${description.methodName}: still running after $seconds seconds").apply { stackTrace = at; outcome.exceptionOrNull()?.let(::addSuppressed) }
            }
            outcome.getOrThrow()
        }
    }
}
