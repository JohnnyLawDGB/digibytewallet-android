package app.aroundtheblock.wallet.media

import kotlin.math.abs

/**
 * What is asked four times a second from the tap until the player is gone. The time limits are the clock's and
 * the player's position, never the length a file says it has.
 */
internal class PlaybackWatch(
    private val clockMs: () -> Long,
    private val heap: Heap = Heap.OfThisProcess,
) {
    /** In bytes. */
    interface Heap {
        val used: Long
        val free: Long
        fun collect()

        object OfThisProcess : Heap {
            private val runtime = Runtime.getRuntime()
            override val used get() = runtime.totalMemory() - runtime.freeMemory()
            override val free get() = runtime.maxMemory() - used
            override fun collect() = runtime.gc()
        }
    }

    private val openedAt = clockMs()
    private val usedBefore = heap.used
    private var lastAt = openedAt
    private var playedMs = 0L
    private var short = false
    private var place: Long? = null
    private var stillMs = 0L

    /** Why playback must end now, or null. [playing] is whether it has been since the last call. */
    fun check(ready: Boolean, playing: Boolean, positionMs: Long): PlaybackEnd? {
        val now = clockMs()
        val passed = now - lastAt
        if (playing) playedMs += passed
        lastAt = now
        // Of a long time between two looks nothing is known: the main thread was away.
        // The sound's place is worked out between two reports of the output, so one that stands still trembles a little.
        val still = playing && place?.let { abs(positionMs - it) < MOVED_MS } == true
        if (still) stillMs += minOf(passed, LOOK_MS) else { stillMs = 0; place = positionMs.takeIf { playing } }
        return when {
            !ready && now - openedAt > MediaLimits.OPEN_MS -> PlaybackEnd.BROKEN
            positionMs >= MediaLimits.MAX_PLAY_MS || playedMs >= MediaLimits.MAX_PLAY_MS -> PlaybackEnd.TIME_LIMIT
            stillMs >= MediaLimits.NO_PROGRESS_MS -> PlaybackEnd.PHONE_FAILED
            stillShort() -> PlaybackEnd.LOW_MEMORY
            else -> null
        }
    }

    /** What is in use counts what nobody holds any more. So the first time it is over, that is collected; the second time counts. */
    private fun stillShort(): Boolean {
        val before = short
        short = heap.used - usedBefore > MediaLimits.MAX_HEAP_GROWTH || heap.free < MediaLimits.HEAP_FLOOR
        if (short && !before) heap.collect()
        return short && before
    }

    companion object {
        private const val LOOK_MS = 1_000L

        /** Less than this from where it was first seen is the same place. A file that plays is past it in a tenth of a second. */
        private const val MOVED_MS = 100L

        fun roomToStart(heap: Heap = Heap.OfThisProcess): Boolean {
            val needed = MediaLimits.HEAP_FLOOR + MediaLimits.MAX_BUFFERED_BYTES
            if (heap.free < needed) heap.collect()
            return heap.free >= needed
        }
    }
}
