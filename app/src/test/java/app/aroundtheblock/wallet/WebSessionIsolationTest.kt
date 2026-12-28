package app.aroundtheblock.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WebSessionIsolationTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun webDir(): File = tmp.newFolder("app_webview").also { File(it, "Cookies").writeText("A") }

    @Test fun `owner A active B clears the web data and sets owner B`() {
        val dir = webDir(); var owner: String? = "A"
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "B").run())
        assertFalse(dir.exists()); assertEquals("B", owner)
    }

    @Test fun `owner equals active deletes nothing`() {
        val dir = webDir(); var owner: String? = "B"
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "B").run())
        assertTrue(File(dir, "Cookies").exists())
    }

    @Test fun `an absent owner with web data clears it`() {
        val dir = webDir(); var owner: String? = null
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "B").run())
        assertFalse(dir.exists()); assertEquals("B", owner)
    }

    @Test fun `upgrade with only legacy adopts it as owner without deleting`() {
        val dir = webDir(); var owner: String? = null
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "legacy", { true }).run())
        assertTrue(File(dir, "Cookies").exists()); assertEquals("legacy", owner)
    }

    @Test fun `absent owner with another wallet present clears even if legacy is active`() {
        val dir = webDir(); var owner: String? = null
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "legacy", { false }).run())
        assertFalse(dir.exists()); assertEquals("legacy", owner)
    }

    @Test fun `absent owner with only legacy but another wallet active clears`() {
        val dir = webDir(); var owner: String? = null
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "B", { true }).run())
        assertFalse(dir.exists())
    }

    @Test fun `a delete that cannot be verified leaves the owner and refuses`() {
        val dir = webDir(); var owner: String? = "A"
        val stuck = object : File(dir.path) {
            override fun exists() = true
        }
        assertFalse(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(stuck) }, "B").run())
        assertEquals("A", owner)
    }

    @Test fun `suffixed profile directories are found`() {
        val data = tmp.newFolder("data"); val cache = tmp.newFolder("cache")
        File(data, "app_webview").mkdir(); File(data, "app_webview_proc").mkdir(); File(data, "other").mkdir()
        val names = WebSessionIsolation.webDataDirs(data, cache).map { it.name }
        assertTrue(names.containsAll(listOf("app_webview", "app_webview_proc", "WebView")) && "other" !in names)
    }

    @Test fun `the web data list covers the Chromium cache and the HTTP auth database`() {
        val data = tmp.newFolder("data2"); val cache = tmp.newFolder("cache2")
        val dirs = WebSessionIsolation.webDataDirs(data, cache)
        assertTrue(File(cache, "org.chromium.android_webview") in dirs)
        assertTrue(File(data, "databases/http_auth.db") in dirs)
    }

    /** After a full wipe a new seed may be created as legacy again: owner == active must not let the
     *  wiped seed's DigiStamp session through. The wipe leaves the sentinel, never the old owner. */
    @Test fun `after a wipe the next launch clears the web data even for legacy`() {
        val dir = webDir(); var owner: String? = "legacy"
        val eraser = IdentitySessionEraser({ true }, { true }, { it() }, markWebDataWiped = { owner = WebSessionIsolation.OWNER_WIPED; true })

        assertTrue(eraser.eraseIdentitySessions())
        assertEquals(WebSessionIsolation.OWNER_WIPED, owner)
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "legacy", { true }).run())
        assertFalse("the wiped seed's web data survived the next launch", dir.exists())
        assertEquals("legacy", owner)
    }

    @Test fun `the sentinel is no wallet id`() {
        assertFalse(app.aroundtheblock.wallet.core.wallets.WalletIds.isValid(WebSessionIsolation.OWNER_WIPED))
    }

    /** MARKET-WEBVIEW-TOR: the Tor reset's mark is an owner no wallet can be, so a launch clears. */
    @Test fun `the Tor change mark is no wallet id and makes the next launch clear`() {
        assertFalse(app.aroundtheblock.wallet.core.wallets.WalletIds.isValid(WebSessionIsolation.OWNER_TOR_CHANGED))
        val dir = webDir(); var owner: String? = WebSessionIsolation.OWNER_TOR_CHANGED
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "legacy", { true }).run())
        assertFalse("web data from before a Tor change survived the next launch", dir.exists())
        assertEquals("legacy", owner)
    }

    /** F2: a Tor change after a wipe that has not reached its next launch keeps the wipe's mark. */
    @Test fun `the Tor mark never replaces a wipe's mark`() {
        var owner: String? = WebSessionIsolation.OWNER_WIPED
        var writes = 0
        assertTrue(WebSessionIsolation.markTorChanged({ owner }, { owner = it; writes++; true }))
        assertEquals("the Tor reset replaced the wipe's mark", WebSessionIsolation.OWNER_WIPED, owner)
        assertEquals(0, writes)

        owner = "legacy"
        assertTrue(WebSessionIsolation.markTorChanged({ owner }, { owner = it; true }))
        assertEquals(WebSessionIsolation.OWNER_TOR_CHANGED, owner)
        assertFalse("a write that did not land was reported", WebSessionIsolation.markTorChanged({ "legacy" }, { false }))
    }

    @Test fun `the Tor reset puts back only its own mark`() {
        var owner: String? = WebSessionIsolation.OWNER_TOR_CHANGED
        assertTrue(WebSessionIsolation.restoreAfterTorChange({ owner }, { owner = it; true }, "B", verified = true))
        assertEquals("B", owner)

        owner = WebSessionIsolation.OWNER_WIPED
        assertTrue(WebSessionIsolation.restoreAfterTorChange({ owner }, { owner = it; true }, "B", verified = true))
        assertEquals("a wipe's mark was overwritten by the Tor reset", WebSessionIsolation.OWNER_WIPED, owner)

        owner = WebSessionIsolation.OWNER_TOR_CHANGED
        assertFalse("a write that did not land was reported", WebSessionIsolation.restoreAfterTorChange({ owner }, { false }, "B", verified = true))
    }

    /** A launch that could not delete the web data has not verified it; a Tor reset must not make up for that. */
    @Test fun `a Tor change after a launch that could not clear leaves the clearing to the next launch`() {
        var owner: String? = "A"
        val dir = webDir()
        val stuck = object : File(dir.path) {
            override fun exists() = true
        }
        fun launch(data: File) = WebSessionIsolation({ owner }, { owner = it; true }, { listOf(data) }, "B").run()
        val verified = launch(stuck)
        assertFalse(verified)

        assertTrue(WebSessionIsolation.markTorChanged({ owner }, { owner = it; true }))
        assertTrue(WebSessionIsolation.restoreAfterTorChange({ owner }, { owner = it; true }, "B", verified))
        assertEquals("the data was handed to a wallet it was never cleared for", WebSessionIsolation.OWNER_TOR_CHANGED, owner)

        File(dir, "Cookies").also { it.parentFile!!.mkdirs() }.writeText("A")
        assertTrue(launch(dir))
        assertFalse("the next launch did not clear", dir.exists())
        assertEquals("B", owner)
    }

    @Test fun `the reset asks what this launch verified`() {
        val src = File("src/main/java/app/aroundtheblock/wallet/WebSessionIsolation.kt").readText()
        val body = src.substring(src.indexOf("fun restoreAfterTorChange(context: Context)"), src.indexOf("@Volatile"))
        assertTrue(body.contains("verified = verified,"))
    }

    @Test fun `marking a Tor change writes the mark with a checked commit`() {
        val editor = io.mockk.mockk<android.content.SharedPreferences.Editor>()
        io.mockk.every { editor.putString(any(), any()) } returns editor
        io.mockk.every { editor.commit() } returns true
        val prefs = io.mockk.mockk<android.content.SharedPreferences> {
            io.mockk.every { edit() } returns editor
            io.mockk.every { getString(WebSessionIsolation.KEY_OWNER, any()) } returns "legacy"
        }
        val ctx = io.mockk.mockk<android.content.Context>(relaxed = true)
        io.mockk.every { ctx.applicationContext } returns ctx
        io.mockk.every { ctx.getSharedPreferences(WebSessionIsolation.PREFS, any()) } returns prefs

        assertTrue(WebSessionIsolation.markTorChanged(ctx))
        io.mockk.verify { editor.putString(WebSessionIsolation.KEY_OWNER, WebSessionIsolation.OWNER_TOR_CHANGED) }
        io.mockk.every { editor.commit() } returns false
        assertFalse(WebSessionIsolation.markTorChanged(ctx))
    }

    @Test fun `marking the web data wiped writes the sentinel with a checked commit`() {
        val editor = io.mockk.mockk<android.content.SharedPreferences.Editor>()
        io.mockk.every { editor.putString(any(), any()) } returns editor
        io.mockk.every { editor.commit() } returns true
        val prefs = io.mockk.mockk<android.content.SharedPreferences> { io.mockk.every { edit() } returns editor }
        val ctx = io.mockk.mockk<android.content.Context>(relaxed = true)
        io.mockk.every { ctx.applicationContext } returns ctx
        io.mockk.every { ctx.getSharedPreferences(WebSessionIsolation.PREFS, any()) } returns prefs

        assertTrue(WebSessionIsolation.markWiped(ctx))
        io.mockk.verify { editor.putString(WebSessionIsolation.KEY_OWNER, WebSessionIsolation.OWNER_WIPED) }
        io.mockk.every { editor.commit() } returns false
        assertFalse("a write that did not land was reported", WebSessionIsolation.markWiped(ctx))
    }

    /**
     * MARKET-SIGNIN-ID-HOST: the Market now holds cookies of two hosts (assets.digistamp.co and
     * id.digistamp.co). The isolation removes the profile directory whole, so there is no per-host
     * step for a second host to be missing from: every file under it goes, whatever it holds.
     */
    @Test fun `the clear takes the whole profile, whichever hosts its cookies are for`() {
        val dir = tmp.newFolder("app_webview")
        val jar = File(dir, "Default").apply { mkdirs() }
        val files = listOf(File(jar, "Cookies"), File(jar, "Cookies-journal"), File(dir, "Default/Local Storage/leveldb/000003.log"))
        files.forEach { it.parentFile!!.mkdirs(); it.writeText("assets.digistamp.co id.digistamp.co") }
        var owner: String? = "A"
        assertTrue(WebSessionIsolation({ owner }, { owner = it; true }, { listOf(dir) }, "B").run())
        files.forEach { assertFalse("${it.name} survived", it.exists()) }
        assertFalse(dir.exists())
    }
}
