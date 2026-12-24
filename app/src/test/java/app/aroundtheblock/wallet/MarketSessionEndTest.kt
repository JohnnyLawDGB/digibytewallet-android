package app.aroundtheblock.wallet

import android.util.Log
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [MarketSessionEnd]: ending the Market's web session where the caller has to KNOW it ended
 * (COINOMI-DIGIID-APP U2, before a wallet's site keys change). True only when the retained view was
 * released, the cookie store answered its removal, and neither DigiStamp host has a cookie left.
 * Anything short of that is false, and the caller commits nothing. The WebView calls need a device;
 * here they are the seams the production builder fills in.
 */
class MarketSessionEndTest {

    @Before fun silenceLog() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
    }

    @After fun restoreLog() = unmockkStatic(Log::class)

    private val market = "https://assets.digistamp.co"
    private val signIn = "https://id.digistamp.co"

    /** A cookie jar and the calls made on it. */
    private inner class Jar(vararg held: Pair<String, String>) {
        val cookies = linkedMapOf(*held)
        val calls = mutableListOf<String>()
        var answers = true
        var removes = true
        var viewThrows = false
        var removeThrows: Throwable? = null
        var flushThrows = false
        var filesGone = true

        fun end(waitMs: Long = 200): Boolean = runBlocking {
            MarketSessionEnd(
                releaseRetainedView = { calls += "view"; if (viewThrows) throw IllegalStateException("view") },
                removeCookies = { answered ->
                    calls += "remove"
                    removeThrows?.let { throw it }
                    if (removes) cookies.clear()
                    if (answers) answered()
                },
                flushCookies = { calls += "flush"; if (flushThrows) throw IllegalStateException("flush") },
                clearWebStorage = { calls += "storage" },
                cookiesOf = { url -> calls += "read:$url"; cookies[url] },
                removeSessionFiles = { calls += "files"; filesGone },
                answerWaitMs = waitMs,
            ).end()
        }
    }

    @Test fun `both hosts are named, as the wallet's own list names them`() {
        assertEquals(listOf(market, signIn), MarketSessionEnd.ORIGINS)
    }

    @Test fun `a session that is cleared and reads back empty on both hosts is ended`() {
        val jar = Jar(market to "session=abc", signIn to "sid=def")
        assertTrue(jar.end())
        assertEquals(listOf("view", "remove", "flush", "storage", "read:$market", "read:$signIn"), jar.calls)
    }

    @Test fun `no session at all is ended too`() {
        assertTrue(Jar().end())
    }

    @Test fun `a cookie left on either host is not ended`() {
        for (left in listOf(market, signIn)) {
            val jar = Jar(left to "session=abc").apply { removes = false }
            assertFalse("a cookie was left on $left", jar.end())
        }
    }

    @Test fun `a cookie store that never answers the removal is not ended`() {
        val jar = Jar(market to "session=abc").apply { answers = false }
        assertFalse(jar.end(waitMs = 50))
        assertFalse("the session's files were removed under a live WebView", "files" in jar.calls)
    }

    @Test fun `a retained view that cannot be released is not ended, and the jar is still cleared`() {
        val jar = Jar(market to "session=abc").apply { viewThrows = true }
        assertFalse(jar.end())
        assertTrue("the jar was skipped", "remove" in jar.calls)
        assertTrue(jar.cookies.isEmpty())
    }

    @Test fun `a failure after the cookie store took the removal is not ended, and no file is removed`() {
        val jar = Jar(market to "session=abc").apply { flushThrows = true }
        assertFalse(jar.end())
        assertFalse("files" in jar.calls)
    }

    @Test fun `with no WebView implementation the session's files are removed, and that result is the answer`() {
        for (gone in listOf(true, false)) {
            val jar = Jar().apply { removeThrows = RuntimeException("MissingWebViewPackageException"); filesGone = gone }
            assertEquals(gone, jar.end())
            assertEquals(listOf("view", "remove", "files"), jar.calls)
        }
    }

    @Test fun `blank cookie text counts as none`() {
        assertTrue(Jar(market to "  ").apply { removes = false }.end())
    }
}
