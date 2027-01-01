package app.aroundtheblock.wallet.media

import android.app.Application
import androidx.media3.common.util.ConditionVariable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class PlayingTestLimitTest {
    private fun run(seconds: Long, test: () -> Unit) = PlayingTestLimit(seconds)
        .apply(object : Statement() { override fun evaluate() = test() }, Description.createTestDescription(javaClass, "the one that hangs")).evaluate()

    @Test fun `a test that hangs fails by its name, where Media3 waits for its own thread too`() {
        val waits = listOf<() -> Unit>({ Thread.sleep(60_000) }, { ConditionVariable().blockUninterruptible(500) })
        for (wait in waits) {
            val failed = assertThrows(AssertionError::class.java) { run(1, wait) }
            assertEquals("the one that hangs: still running after 1 seconds", failed.message)
            assertTrue("where it hung", failed.stackTrace.any { it.className == javaClass.name || "PlayingTestLimitTest" in it.className })
            assertFalse("the next test is not interrupted", Thread.currentThread().isInterrupted)
        }
    }

    @Test fun `any other test ends as it ends`() {
        run(60) {}
        val own = IllegalStateException("its own")
        assertSame(own, assertThrows(IllegalStateException::class.java) { run(60) { throw own } })
    }
}
