package app.aroundtheblock.wallet.core.tor

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.InMemoryPrefs
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * MARKET-WEBVIEW-TOR: [TorManager.settingChanges] counts the changes of the Tor setting in this
 * process. The Market's reset follows it, so it must count every real change (the screen refuses to
 * open while a change is not handled), no write that leaves the value as it was, and it must move
 * before the setting's flow shows the new value.
 */
class TorSettingChangesTest {

    private val prefs = InMemoryPrefs()
    private lateinit var tor: TorManager

    @Before fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.getSharedPreferences(any(), any()) } returns prefs
        tor = TorManager(ctx)
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    @Test fun `each real change of the setting is counted once`() {
        assertEquals(0L, tor.settingChanges.value)
        tor.isEnabled = true
        assertEquals(1L, tor.settingChanges.value)
        tor.isEnabled = false
        assertEquals(2L, tor.settingChanges.value)
        tor.isEnabled = true
        assertEquals(3L, tor.settingChanges.value)
    }

    @Test fun `a write of the same value is not a change`() {
        tor.isEnabled = false
        assertEquals("off written over off counted", 0L, tor.settingChanges.value)
        tor.isEnabled = true
        tor.isEnabled = true
        assertEquals("on written over on counted", 1L, tor.settingChanges.value)
        tor.applyNewInstallDefaults()
        assertEquals("the new-install default over a written setting counted", 1L, tor.settingChanges.value)
    }

    /** Source order: in the setter the count moves before the setting's flow shows the new value, so
     *  a collector of [TorManager.enabled] never sees a new setting with no count for it. (The file's
     *  edit stays the setter's first statement, as AppWideSettingsSourceGateTest requires.) */
    @Test fun `the setter counts the change before the flow shows the value`() {
        val src = java.io.File("src/main/java/app/aroundtheblock/wallet/core/tor/TorManager.kt").readText()
        val setter = src.substring(src.indexOf("var isEnabled: Boolean")).let { it.substring(0, it.indexOf("var upgradePromptShown")) }
        val count = setter.indexOf("_settingChanges.update")
        assertTrue("the setter does not count the change", count >= 0)
        assertTrue("the flow shows the value before the change is counted", count < setter.indexOf("_enabled.value = value"))
    }

    @Test fun `the count is the process's, not the file's`() {
        tor.isEnabled = true
        val again = TorManager(mockk<Context>(relaxed = true).also { every { it.getSharedPreferences(any(), any()) } returns prefs })
        assertEquals("a new process starts from no change", 0L, again.settingChanges.value)
        assertEquals(true, again.isEnabled)
    }
}
