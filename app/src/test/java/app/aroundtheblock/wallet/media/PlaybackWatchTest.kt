package app.aroundtheblock.wallet.media

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackWatchTest {
    private var now = 5_000L
    private val heap = FakeHeap()
    private val watch = PlaybackWatch({ now }, heap)

    class FakeHeap : PlaybackWatch.Heap {
        private val mb = 1L shl 20
        override var used = 100 * mb
        override var free = 400 * mb
        var garbage = 0L
        var collected = 0
        override fun collect() { collected++; used -= garbage; free += garbage; garbage = 0 }
        fun use(megabytes: Long, garbage: Boolean = false) {
            used += megabytes * mb; free -= megabytes * mb
            if (garbage) this.garbage += megabytes * mb
        }
    }

    private fun play(ms: Long, positionMs: Long = 0, playing: Boolean = true): PlaybackEnd? { now += ms; return watch.check(true, playing, positionMs) }

    @Test fun `it opens within ten seconds or not at all`() {
        now += 10_000
        assertEquals(null, watch.check(false, false, 0))
        now += 1
        assertEquals(PlaybackEnd.BROKEN, watch.check(false, false, 0))
        assertEquals("open by then", null, watch.check(true, false, 0))
    }

    @Test fun `30 minutes of playing is the end, whatever the file or the position says`() {
        repeat(29) { assertEquals(null, play(60_000)) }
        assertEquals("a pause does not count", null, play(3_600_000, playing = false))
        assertEquals(null, play(59_999))
        assertEquals(PlaybackEnd.TIME_LIMIT, play(1))
    }

    @Test fun `a position of 30 minutes is the end too`() {
        assertEquals(null, play(250, positionMs = 1_799_999))
        assertEquals(PlaybackEnd.TIME_LIMIT, play(250, positionMs = 1_800_000))
    }

    @Test fun `heap that grew and stays grown ends it, garbage does not`() {
        heap.use(65, garbage = true)
        assertEquals(listOf(null, null), listOf(play(250), play(250)))
        assertEquals(1, heap.collected)
        heap.use(65)
        assertEquals(null, play(250))
        assertEquals(PlaybackEnd.LOW_MEMORY, play(250))
    }

    @Test fun `little free heap ends it, and does not let it start`() {
        assertEquals(true, PlaybackWatch.roomToStart(heap))
        heap.use(64); heap.used -= 64L shl 20 // someone else's, taken before
        heap.free = 90L shl 20
        assertEquals("not enough for the player as well", false, PlaybackWatch.roomToStart(heap))
        assertEquals(listOf(null, null), listOf(play(250), play(250)))
        heap.free = 63L shl 20
        assertEquals(listOf(null, PlaybackEnd.LOW_MEMORY), listOf(play(250), play(250)))
    }
}
