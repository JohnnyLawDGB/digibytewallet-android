package app.aroundtheblock.wallet.ui.asset

import android.app.Application
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.media.AgreedSize
import app.aroundtheblock.wallet.core.media.AssetMediaStores
import app.aroundtheblock.wallet.core.media.MediaCheck
import app.aroundtheblock.wallet.core.media.MediaConsent
import app.aroundtheblock.wallet.core.media.MediaFile
import app.aroundtheblock.wallet.core.media.MediaFileCheck
import app.aroundtheblock.wallet.core.media.MediaOutcome
import app.aroundtheblock.wallet.core.media.MediaStop
import app.aroundtheblock.wallet.core.model.AssetMediaKind
import app.aroundtheblock.wallet.core.tor.TorRoute
import app.aroundtheblock.wallet.media.AssetMediaPlayer
import app.aroundtheblock.wallet.media.PlaybackEnd
import app.aroundtheblock.wallet.media.PlaybackState
import app.aroundtheblock.wallet.media.PacedSound
import app.aroundtheblock.wallet.media.PlaybackWatchTest
import app.aroundtheblock.wallet.media.PlayingTestLimit
import app.aroundtheblock.wallet.media.LONG_SONG
import app.aroundtheblock.wallet.media.StandInDecoders
import app.aroundtheblock.wallet.media.settleMain
import app.aroundtheblock.wallet.media.mediaBytes
import app.aroundtheblock.wallet.media.waitOnMain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** A tap from the gate to the end, with the real player and a fetch the test answers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [PacedSound::class], manifest = Config.NONE)
class AssetMediaPlaybackTest {
    @get:Rule(order = -1) val limit = PlayingTestLimit()
    @get:Rule val tmp = TemporaryFolder()

    private class Screen : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    /** One call of the fetch. */
    private class Fetch(val cid: String, val consent: MediaConsent, val onBytes: (Long) -> Unit) {
        val answer = CompletableDeferred<MediaOutcome>()
        var cancelled = false
    }

    private val screen = Screen()
    private val wallet = MutableStateFlow<WalletState>(WalletState.Unlocked)
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val fetches = ArrayList<Fetch>()
    private val stops = ArrayList<MediaStop>()
    private val heap = PlaybackWatchTest.FakeHeap()
    private val decoders = StandInDecoders()
    private var settled = true
    private var metered = false
    private var clock = 0L

    private val players = ArrayList<AssetMediaPlayer>()
    private fun playback(android: Int = 34): AssetMediaPlayback {
        val player = AssetMediaPlayer(RuntimeEnvironment.getApplication(), "legacy", wallet, android, decoders.selector, heap).also { players += it }
        return AssetMediaPlayback(
            fetch = { cid, consent, onBytes ->
                val call = Fetch(cid, consent, onBytes).also { fetches += it }
                try { call.answer.await() } finally { call.cancelled = !call.answer.isCompleted }
            },
            stopFetch = { stops += it }, player, { settled }, { metered }, scope, { clock },
        )
    }

    @After fun tearDown() { scope.cancel(); players.forEach { it.stop() }; decoders.clear(); settleMain() }

    private val song = AssetMediaFile("ipfs://song", AssetMediaKind.AUDIO, "WAV", "cid-song", MediaOffer.PLAY)
    private val video = AssetMediaFile("ipfs://video", AssetMediaKind.VIDEO, "MP4", "cid-video", MediaOffer.PLAY)

    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun until(what: String, done: () -> Boolean) = waitOnMain({ what }, done)

    private val AssetMediaPlayback.state get() = active.value?.state
    private val AssetMediaPlayback.said get() = (state as? MediaCardState.Said)?.message?.text
    private fun ready(bytes: ByteArray): MediaOutcome.Ready =
        tmp.newFile().apply { writeBytes(bytes) }.let { MediaOutcome.Ready(it, MediaFileCheck.read(it) as MediaFile, MediaCheck.BY_SERVER) }

    private fun AssetMediaPlayback.playingLong() = apply {
        play(song, screen)
        fetches.last().answer.complete(ready(LONG_SONG))
        until("playing") { (state as? MediaCardState.Playing)?.at?.playing == true }
    }

    @Test fun `nothing is fetched before a tap, or for a file that is not offered`() {
        val p = playback()
        for (offer in MediaOffer.entries - MediaOffer.PLAY) p.play(song.copy(offer = offer), screen)
        idle(60_000)
        assertEquals(0, fetches.size)
        assertNull(p.active.value)
    }

    @Test fun `while the wallet is starting a tap fetches nothing and says so, and the next one plays`() {
        settled = false
        val p = playback()
        p.play(song, screen)
        assertEquals(R.string.am_starting to 0, p.said to fetches.size)
        settled = true
        p.play(song, screen)
        assertEquals(listOf("cid-song"), fetches.map { it.cid })
    }

    @Test fun `nothing is fetched for a phone or a heap that cannot play it`() {
        val old = playback(android = 28)
        old.play(song, screen)
        assertEquals(R.string.am_cannot_play_format, old.said)
        heap.free = 80L shl 20
        val p = playback()
        p.play(song, screen)
        assertEquals(R.string.am_low_memory to 0, p.said to fetches.size)
    }

    @Test fun `a download shows what has arrived, and after Cancel nothing more`() {
        val p = playback()
        p.play(song, screen)
        assertEquals(MediaCardState.Getting(0, null), p.state)
        val f = fetches.single()
        val agreed = scope.async { f.consent.download(AgreedSize(1_000), TorRoute.Direct) }
        assertEquals("nothing to ask", true, agreed.now())
        f.onBytes(400); idle(300)
        assertEquals(MediaCardState.Getting(400, 1_000), p.state)
        f.onBytes(600)
        p.stop(MediaStop.CANCELLED)
        idle(1_000)
        assertNull(p.active.value)
        assertEquals(true to MediaStop.CANCELLED, f.cancelled to stops.last())
    }

    @Test fun `with Tor fallen back it asks on every tap, before the fetch goes on, and No leaves the card as it was`() {
        val p = playback()
        repeat(2) {
            p.play(song, screen)
            val f = fetches.last()
            val answer = scope.async { f.consent.directWithTorOn() }
            val asking = p.state as MediaCardState.Asking
            assertTrue(asking.question.torIsOff)
            assertNull("waits", answer.now())
            asking.answer(false); idle()
            assertEquals(false, answer.now())
            f.answer.complete(MediaOutcome.Declined); idle()
            assertNull(p.active.value)
        }
    }

    @Test fun `one yes covers what it named, mobile data included`() {
        metered = true
        val p = playback()
        p.play(song, screen)
        val f = fetches.single()
        val first = scope.async { f.consent.directWithTorOn() }
        (p.state as MediaCardState.Asking).also { assertTrue(it.question.metered) }.answer(true); idle()
        assertEquals(true, first.now())
        assertEquals(true, scope.async { f.consent.download(AgreedSize(1_000), TorRoute.Direct) }.now())
        assertEquals(MediaCardState.Getting(0, 1_000), p.state)
    }

    @Test fun `a question that is stopped is gone`() {
        metered = true
        val p = playback()
        p.play(song, screen)
        scope.async { fetches.single().consent.download(AgreedSize(1_000), TorRoute.Direct) }
        assertTrue(p.state is MediaCardState.Asking)
        fetches.single().answer.complete(MediaOutcome.Stopped(MediaStop.LOCKED)); idle()
        assertNull(p.active.value)
    }

    @Test fun `a file plays to its end and the card offers it again`() {
        val p = playback()
        p.play(song, screen)
        fetches.single().answer.complete(ready(mediaBytes("sound.wav")))
        until("over") { p.active.value == null }
        p.play(song, screen)
        assertEquals(2, fetches.size)
    }

    @Test fun `a video says that it has a picture, and a song that it has none`() {
        val p = playback()
        p.play(video, screen)
        fetches.single().answer.complete(ready(mediaBytes("long.mp4")))
        until("the picture") { (p.state as? MediaCardState.Playing)?.at?.hasPicture == true }
        assertEquals(false, (p.playingLong().state as MediaCardState.Playing).at.hasPicture)
    }

    @Test fun `whatever ends playback from outside leaves the card as before the tap`() {
        val ways = mapOf<String, (AssetMediaPlayback) -> Unit>(
            "lock" to { wallet.value = WalletState.Locked },
            "a wipe, a removal, a switch of wallet" to { AssetMediaStores.close("another") },
            "the screen stops" to { screen.registry.currentState = Lifecycle.State.CREATED },
            "the screen is left" to { it.stop(MediaStop.LEFT) },
        )
        for ((name, end) in ways) {
            wallet.value = WalletState.Unlocked
            screen.registry.currentState = Lifecycle.State.RESUMED
            val p = playback().playingLong()
            end(p); idle()
            assertNull(name, p.active.value)
            assertEquals("$name: the player", PlaybackState.Over(PlaybackEnd.STOPPED), players.last().state.value)
        }
    }

    @Test fun `a tap on another file ends the first`() {
        val p = playback().playingLong()
        p.play(video, screen)
        assertEquals(video.url to MediaCardState.Getting(0, null), p.active.value!!.run { url to state })
        idle(1_000)
        assertEquals("the first file's end says nothing here", video.url, p.active.value!!.url)
    }

    @Test fun `a second tap on the same file changes nothing until the first is cancelled or over`() {
        val p = playback()
        repeat(2) { p.play(song, screen) }
        assertEquals("while it downloads", 1, fetches.size)
        assertEquals("the first goes on", false, fetches.single().cancelled)
        fetches.single().answer.complete(ready(LONG_SONG))
        until("playing") { (p.state as? MediaCardState.Playing)?.at?.playing == true }
        p.play(song, screen)
        assertEquals("while it plays", 1, fetches.size)
        p.stop(MediaStop.CANCELLED)
        p.play(song, screen)
        assertEquals("after a Cancel", 2, fetches.size)
        fetches.last().answer.complete(MediaOutcome.Failed); idle()
        p.play(song, screen)
        assertEquals("Try again", 3, fetches.size)
    }

    @Test fun `a server's wait is over when it said`() {
        val p = playback()
        p.play(song, screen)
        fetches.single().answer.complete(MediaOutcome.NotHere(askAgainAt = 90_000)); idle()
        assertEquals(R.string.am_not_here, p.said)
        p.background()
        idle(60_000)
        assertEquals("the clock has not moved, and the message stays in the background", R.string.am_not_here, p.said)
        clock = 90_000; idle(31_000)
        assertNull(p.active.value)
    }

    @Test fun `whatever a fetch throws ends in words`() {
        val p = playback()
        p.play(song, screen)
        fetches.single().answer.completeExceptionally(IllegalStateException("x")); idle()
        assertEquals(R.string.am_failed, p.said)
    }

    @Test fun `controls reach the player`() {
        val p = playback().playingLong()
        fun at(): PlaybackState.Ready = (p.state as MediaCardState.Playing).at
        p.pause(); until("paused") { !at().playing }
        p.setMuted(true); p.seekTo(20_000); idle()
        assertEquals(Triple(true, 20_000L, true), at().run { Triple(muted, positionMs, canSeek) })
        p.resume(); until("playing") { at().playing }
    }
}

/** What [this] came to, or null while it has not. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun <T> Deferred<T>.now(): T? = if (isCompleted) getCompleted() else null
