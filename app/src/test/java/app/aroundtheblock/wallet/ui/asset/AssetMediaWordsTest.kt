package app.aroundtheblock.wallet.ui.asset

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.media.AgreedSize
import app.aroundtheblock.wallet.core.media.MediaOutcome
import app.aroundtheblock.wallet.core.media.MediaStop
import app.aroundtheblock.wallet.core.tor.TorRoute
import app.aroundtheblock.wallet.media.PlaybackEnd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which text each ending gets, and what is asked before a download. */
class AssetMediaWordsTest {
    private val now = 1_000_000L
    private val limit = 32L * 1024 * 1024

    @Test fun `each way a fetch ends has its own text, and Try again only where a tap can do something`() {
        val expected = mapOf(
            MediaOutcome.CannotCheck to (R.string.am_cannot_check to false),
            MediaOutcome.TooLarge(null) to (R.string.am_too_large to false),
            MediaOutcome.LargerThanSaid to (R.string.am_larger_than_said to false),
            MediaOutcome.Busy(null) to (R.string.am_busy to true),
            MediaOutcome.WaitingForTor to (R.string.am_no_tor to true),
            MediaOutcome.NoSpace to (R.string.am_no_space to true),
            MediaOutcome.Stopped(MediaStop.ROUTE_CHANGED) to (R.string.am_route_changed to true),
            MediaOutcome.Stopped(MediaStop.CLOSED) to (R.string.am_closed to false),
            MediaOutcome.WrongFile to (R.string.am_wrong_file to false),
            MediaOutcome.NotMedia to (R.string.am_not_media to false),
            MediaOutcome.FormatNotPlayed to (R.string.am_format to false),
            MediaOutcome.Protected to (R.string.am_protected to false),
            MediaOutcome.TooLong to (R.string.am_too_long to false),
            MediaOutcome.Failed to (R.string.am_failed to true),
        )
        for ((outcome, text) in expected) assertEquals("$outcome", text, AssetMediaWords.of(outcome, now)!!.run { this.text to again })
        assertEquals("no two share one", expected.size, expected.values.map { it.first }.toSet().size)
    }

    @Test fun `what the user did, or cannot see, is not explained`() {
        val silent = MediaStop.entries - MediaStop.ROUTE_CHANGED - MediaStop.CLOSED
        for (why in silent) assertNull("$why", AssetMediaWords.of(MediaOutcome.Stopped(why), now))
        assertNull(AssetMediaWords.of(MediaOutcome.Declined, now))
        for (end in listOf(PlaybackEnd.FINISHED, PlaybackEnd.STOPPED)) assertNull("$end", AssetMediaWords.of(end))
    }

    @Test fun `a wait names its end and offers nothing before it`() {
        assertEquals(MediaMessage(R.string.am_not_here, again = false, notBefore = 77L), AssetMediaWords.of(MediaOutcome.NotHere(77L), now))
        assertEquals(MediaMessage(R.string.am_busy_until, again = false, notBefore = now + 5_000), AssetMediaWords.of(MediaOutcome.Busy(5_000), now))
        assertEquals(R.string.am_busy, AssetMediaWords.of(MediaOutcome.Busy(0), now)!!.text)
    }

    @Test fun `a size is named only when it reads as more than the limit`() {
        assertEquals(40_000_000L, AssetMediaWords.of(MediaOutcome.TooLarge(40_000_000), now)!!.size)
        // Both would read "34 MB"; and a server may say any number at all.
        for (size in listOf(limit + 1, Long.MAX_VALUE)) assertEquals(MediaMessage(R.string.am_too_large, again = false), AssetMediaWords.of(MediaOutcome.TooLarge(size), now))
    }

    @Test fun `each way playback ends has a text of its own`() {
        val said = (PlaybackEnd.entries - PlaybackEnd.FINISHED - PlaybackEnd.STOPPED).associateWith { AssetMediaWords.of(it)!! }
        assertEquals(said.size, said.values.map { it.text }.toSet().size)
        assertEquals(setOf(PlaybackEnd.TIME_LIMIT, PlaybackEnd.LOW_MEMORY, PlaybackEnd.BROKEN, PlaybackEnd.PHONE_FAILED), said.filterValues { it.again }.keys)
        // The same fact before and after opening.
        assertEquals(AssetMediaWords.of(MediaOutcome.TooLong, now), said[PlaybackEnd.TOO_LONG])
        assertEquals(AssetMediaWords.of(MediaOutcome.Protected, now), said[PlaybackEnd.PROTECTED])
    }

    private val socks = TorRoute.Socks(9050)
    private val size = AgreedSize(7_300_000)

    @Test fun `nothing is asked on an unmetered direct connection with Tor off`() =
        assertNull(AssetMediaWords.beforeDownload(size, TorRoute.Direct, metered = false, asked = null))

    @Test fun `every notice that applies is in one question, with the size that is enforced`() {
        assertEquals(MediaQuestion(false, overTor = true, metered = true, size = 7_300_000, exact = true), AssetMediaWords.beforeDownload(size, socks, true, null))
        assertEquals(MediaQuestion(false, overTor = true, metered = false, size = limit, exact = false), AssetMediaWords.beforeDownload(AgreedSize(null), socks, false, null))
        assertEquals(MediaQuestion(false, overTor = false, metered = true, size = 7_300_000, exact = true), AssetMediaWords.beforeDownload(size, TorRoute.Direct, true, null))
        assertEquals(MediaQuestion(torIsOff = true, overTor = false, metered = true, size = limit, exact = false), AssetMediaWords.beforeGoingDirect(true))
    }

    @Test fun `what was agreed to before the size was known is not asked again, and what is new is`() {
        assertNull(AssetMediaWords.beforeDownload(size, TorRoute.Direct, true, AssetMediaWords.beforeGoingDirect(true)))
        assertNull(AssetMediaWords.beforeDownload(size, TorRoute.Direct, false, AssetMediaWords.beforeGoingDirect(false)))
        assertEquals(true, AssetMediaWords.beforeDownload(size, TorRoute.Direct, true, AssetMediaWords.beforeGoingDirect(false))?.metered)
    }

    @Test(timeout = 10_000) fun `any number a server can say is rounded, and no size is less than nothing`() {
        for (bytes in listOf(Long.MAX_VALUE, Long.MAX_VALUE / 900, 900_000_000_000_000_001)) assertEquals(1_000_000_000_000_000, AssetMediaWords.roundedUp(bytes))
        for (bytes in listOf(Long.MIN_VALUE, -1, 0)) assertEquals(0, AssetMediaWords.roundedUp(bytes))
    }

    @Test fun `a size shown is never less than what can arrive`() {
        assertEquals(34_000_000L, AssetMediaWords.roundedUp(limit))
        assertEquals(7_400_000L, AssetMediaWords.roundedUp(7_300_001))
        assertEquals(7_300_000L, AssetMediaWords.roundedUp(7_300_000))
        for (bytes in listOf(1L, 999, 999_999, 9_999_999, 12_345_678)) assertTrue("$bytes", AssetMediaWords.roundedUp(bytes) >= bytes)
    }
}
