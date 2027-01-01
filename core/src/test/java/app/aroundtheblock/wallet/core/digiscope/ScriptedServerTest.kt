package app.aroundtheblock.wallet.core.digiscope

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class ScriptedServerTest {

    /**
     * Requests come in on their own threads (two logouts of one sign-in change do), and none may be
     * missing from [ScriptedServer.seen]: a test that counts them then says a request was never sent.
     */
    @Test fun `requests that arrive together are all recorded`() {
        val server = ScriptedServer { ScriptedServer.Answer(200) }
        val client = server.client()
        val start = CountDownLatch(1)
        val threads = List(8) { t ->
            thread {
                start.await()
                repeat(500) { client.newCall(Request.Builder().url("https://api.digiscope.me/$t/$it").build()).execute().close() }
            }
        }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(8 * 500, server.seen.toList().filterNotNull().map { it.url }.toSet().size)
        assertEquals(8 * 500, server.answers.toList().size)
    }
}
