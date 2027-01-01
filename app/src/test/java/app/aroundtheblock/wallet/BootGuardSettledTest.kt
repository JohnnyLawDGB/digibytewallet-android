package app.aroundtheblock.wallet

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** No stranger's file is opened while a crash would read as a corrupt wallet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class BootGuardSettledTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test fun `settled only once the start is healthy and no restore is watched`() {
        val seen = ArrayList<Boolean>()
        fun look() { seen += BootGuard.settled(context) }
        BootGuard.beginBoot(context); look()
        BootGuard.beginRestore(context); look()
        BootGuard.markBootHealthy(context); look()
        BootGuard.markRestoreHealthy(context); look()
        BootGuard.beginRestore(context); look()
        assertEquals(listOf(false, false, false, true, false), seen)
    }
}
