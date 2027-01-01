package app.aroundtheblock.wallet.ui.asset

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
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
import app.aroundtheblock.wallet.media.MediaLimits
import app.aroundtheblock.wallet.media.PlaybackWatchTest
import app.aroundtheblock.wallet.media.StandInDecoders
import app.aroundtheblock.wallet.media.mediaBytes
import app.aroundtheblock.wallet.media.silentWav
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.Locale
import java.util.concurrent.TimeUnit

/** The card as it is drawn, read through what a screen reader is given. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssetMediaCardTest {
    @get:Rule val tmp = TemporaryFolder()

    private val wallet = MutableStateFlow<WalletState>(WalletState.Unlocked)
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val heap = PlaybackWatchTest.FakeHeap()
    private val decoders = StandInDecoders()
    private val stops = ArrayList<MediaStop>()
    private var fetched = 0
    private lateinit var consent: MediaConsent
    private var answer = CompletableDeferred<MediaOutcome>()
    private val player by lazy { AssetMediaPlayer(RuntimeEnvironment.getApplication(), "legacy", wallet, 34, decoders.selector, heap) }
    private val playback by lazy {
        AssetMediaPlayback({ _, c, _ -> fetched++; consent = c; answer = CompletableDeferred(); answer.await() }, { stops += it }, player, { true }, { true }, scope, { 0L })
    }
    private val song = AssetMediaFile("ipfs://song", AssetMediaKind.AUDIO, "WAV", "cid-song", MediaOffer.PLAY)
    private val video = AssetMediaFile("ipfs://video", AssetMediaKind.VIDEO, "MP4", "cid-video", MediaOffer.PLAY)
    private var files by mutableStateOf(listOf(song))

    private val controller = Robolectric.buildActivity(ComponentActivity::class.java)
    private val activity get() = controller.get()

    /** Else a frame moves the clock by itself, and a progress bar that goes round never lets the looper rest. */
    @Before fun frames() { ShadowChoreographer.setPaused(true); ShadowChoreographer.setFrameDelay(Duration.ofMillis(16)) }

    private fun show(vararg shown: AssetMediaFile = arrayOf(song)) {
        files = shown.toList()
        controller.setup()
        activity.setContent {
            MaterialTheme {
                AssetMediaOnScreen(playback, files)
                Column(Modifier.verticalScroll(rememberScrollState())) { files.forEach { AssetMediaCard(it, null, playback) } }
            }
        }
        idle(100)
    }

    @After fun tearDown() { playback.stop(MediaStop.LEFT); scope.cancel(); decoders.clear(); idle(100) }

    /** A frame is drawn once for each call, so the last of it goes in steps. */
    private fun idle(ms: Long) {
        val looper = shadowOf(Looper.getMainLooper())
        if (ms > 200) looper.idleFor(ms - 200, TimeUnit.MILLISECONDS)
        repeat((minOf(ms, 200) / 20).toInt()) { looper.idleFor(20, TimeUnit.MILLISECONDS) }
    }
    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) { assertTrue("never: $what", System.nanoTime() < end); idle(20); Thread.sleep(2) }
    }

    private fun roots(view: View): List<ViewRootForTest> =
        listOfNotNull(view as? ViewRootForTest) + ((view as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { roots(g.getChildAt(it)) } } ?: emptyList())
    private fun tree(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::tree)
    private fun nodes(window: View = activity.window.decorView) = roots(window).flatMap { tree(it.semanticsOwner.rootSemanticsNode) }

    private fun SemanticsNode.words(): List<String> =
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun text(id: Int, vararg args: Any) = activity.getString(id, *args)
    private fun says(id: Int, vararg args: Any) = nodes().any { text(id, *args) in it.words() }
    private fun button(id: Int, window: View = activity.window.decorView) =
        nodes(window).singleOrNull { text(id) in it.words() && SemanticsActions.OnClick in it.config }
    private fun press(id: Int, window: View = activity.window.decorView) {
        val node = button(id, window) ?: throw AssertionError("no ${text(id)} among ${nodes(window).flatMap { it.words() }}")
        node.config[SemanticsActions.OnClick].action!!.invoke()
        idle(100)
    }
    private fun slider() = nodes().singleOrNull { SemanticsActions.SetProgress in it.config }

    private fun ready(bytes: ByteArray) = tmp.newFile().apply { writeBytes(bytes) }
        .let { MediaOutcome.Ready(it, MediaFileCheck.read(it) as MediaFile, MediaCheck.BY_SERVER) }

    private fun plays(file: AssetMediaFile, bytes: ByteArray) {
        show(file)
        press(R.string.am_play)
        answer.complete(ready(bytes))
        until("playing") { button(R.string.am_pause) != null }
    }

    private fun screenHeld(view: View = activity.window.decorView): Boolean =
        view.keepScreenOn || (view as? ViewGroup)?.let { g -> (0 until g.childCount).any { screenHeld(g.getChildAt(it)) } } == true

    @Test fun `before the tap there is a Play button, and nothing has been asked`() {
        show(song, video)
        idle(60_000)
        assertEquals(0, fetched)
        assertEquals(2, nodes().count { text(R.string.am_play) in it.words() })
        assertFalse(screenHeld())
    }

    @Test fun `a file that is not offered says why and has no Play button`() {
        show()
        for ((offer, words) in mapOf(
            MediaOffer.NOT_OPENED to R.string.am_not_opened, MediaOffer.NOT_ON_IPFS to R.string.am_not_ipfs,
            MediaOffer.IN_A_FOLDER to R.string.am_in_folder, MediaOffer.NOT_ON_THIS_ANDROID to R.string.am_old_android,
        )) {
            files = listOf(song.copy(offer = offer))
            idle(100)
            assertTrue("$offer", says(words))
            assertNull("$offer", button(R.string.am_play))
        }
    }

    @Test fun `while it downloads there is progress and a Cancel, and no screen is held`() {
        show()
        press(R.string.am_play)
        scope.launch { consent.download(AgreedSize(7_300_000), TorRoute.Direct) }
        idle(100)
        assertTrue(says(R.string.am_q_metered))
        press(R.string.am_q_download)
        val progress = nodes().single { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null }
        assertEquals(0f, progress.config[SemanticsProperties.ProgressBarRangeInfo].current)
        assertFalse(screenHeld())
        press(R.string.am_cancel_download)
        assertEquals(MediaStop.CANCELLED, stops.last())
        assertNotNull(button(R.string.am_play))
    }

    @Test fun `a question is read aloud whole, once, and its Cancel comes first`() {
        show()
        press(R.string.am_play)
        scope.launch { consent.directWithTorOn() }
        idle(100)
        val asked = nodes().single { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }
        assertEquals(listOf(text(R.string.am_q_tor_off), text(R.string.am_q_metered), text(R.string.am_q_size_up_to, "34 MB")), asked.words())
        val buttons = nodes().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }.map { it.words().last() }
        assertEquals(listOf(text(R.string.common_cancel), text(R.string.am_q_download)), buttons)
    }

    @Test fun `a message is read aloud, and has Try again only when it may`() {
        show()
        for ((outcome, words) in listOf(
            MediaOutcome.TooLarge(40_000_000) to text(R.string.am_too_large_size, "34 MB", "40 MB"),
            MediaOutcome.TooLarge(null) to text(R.string.am_too_large, "34 MB"),
            MediaOutcome.Failed to text(R.string.am_failed),
        )) {
            press(R.string.am_play)
            answer.complete(outcome)
            idle(100)
            assertEquals(listOf(words), nodes().single { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }.words())
            assertEquals("$outcome", outcome == MediaOutcome.Failed, button(R.string.am_try_again) != null)
            playback.stop(MediaStop.LEFT); idle(100)
        }
    }

    @Test fun `while a song plays the screen is held, and not when it is paused, locked or over`() {
        plays(song, silentWav(100))
        assertTrue(screenHeld())
        assertTrue(says(R.string.am_check_server))
        assertNull("a song has no full screen", button(R.string.am_full_screen))
        press(R.string.am_pause)
        until("paused") { button(R.string.am_play) != null }
        assertFalse("paused", screenHeld())
        press(R.string.am_play)
        until("playing") { button(R.string.am_pause) != null }
        assertTrue(screenHeld())
        wallet.value = WalletState.Locked
        idle(100)
        assertFalse("locked", screenHeld())
        assertNull(button(R.string.am_pause))
        assertNotNull("the card is as before the tap", button(R.string.am_play))
    }

    @Test fun `the screen is let go after 30 minutes, whatever the player says`() {
        var on by mutableStateOf(true)
        controller.setup()
        activity.setContent { HoldScreenOn(on) }
        idle(100)
        idle(MediaLimits.MAX_PLAY_MS - 1_000)
        assertTrue(screenHeld())
        idle(2_000)
        assertFalse(screenHeld())
        on = false; idle(100); on = true; idle(100)
        assertTrue("another playback", screenHeld())
    }

    @Test fun `the scrubber says where it is in words, and moves`() {
        plays(song, silentWav(100))
        press(R.string.am_pause)
        val s = slider()!!
        assertEquals(listOf(text(R.string.am_position)), s.config[SemanticsProperties.ContentDescription])
        s.config[SemanticsActions.SetProgress].action!!.invoke(65_000f)
        until("moved") { slider()!!.config.getOrNull(SemanticsProperties.StateDescription) == "1 minute, 5 seconds of 1 minute, 40 seconds" }
    }

    @Test fun `a file that cannot be moved in has no scrubber`() {
        plays(video, mediaBytes("fragmented.mp4"))
        assertNull(slider())
    }

    @Test fun `a video goes to full screen and back in one playback, and holds that window's screen too`() {
        plays(video, mediaBytes("plain.mp4"))
        // The file is short: paused at its front, and played for a moment only.
        press(R.string.am_pause)
        playback.seekTo(0)
        press(R.string.am_full_screen)
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.isShowing)
        val window = dialog.window!!.decorView
        assertFalse(screenHeld(window))
        playback.resume()
        until("held") { screenHeld(window) }
        playback.pause()
        until("let go") { !screenHeld(window) }
        assertNotNull(button(R.string.am_play, window))
        assertNull(button(R.string.am_full_screen, window))
        press(R.string.am_close, window)
        assertFalse(dialog.isShowing)
        assertNotNull(button(R.string.am_play))
        assertEquals("one download", 1, fetched)
    }

    @Test fun `leaving the app, and losing the asset, end it`() {
        plays(song, silentWav(100))
        controller.pause().stop()
        idle(100)
        assertNull(playback.active.value)
        controller.start().resume()
        idle(100)
        press(R.string.am_play)
        answer.complete(ready(silentWav(100)))
        until("playing") { button(R.string.am_pause) != null }
        files = listOf(video)
        idle(100)
        assertNull("the asset no longer has it", playback.active.value)
        assertFalse(screenHeld())
    }

    @Test fun `leaving the app stops a download, before anything is drawn again`() {
        show()
        press(R.string.am_play)
        controller.pause().stop()
        assertEquals(MediaStop.BACKGROUND, stops.last())
        assertNull(playback.active.value)
    }

    @Test fun `a wipe while it plays ends it`() {
        plays(song, silentWav(100))
        AssetMediaStores.close("another")
        idle(100)
        assertNotNull(button(R.string.am_play))
        assertFalse(screenHeld())
    }

    /** 320 dp wide, letters at twice their size, and the longest words of the app's languages. */
    @Test fun `on a small screen with large letters nothing is cut and every button can be hit`() {
        for (language in listOf("en", "de", "ru")) check(language)
    }

    private fun check(language: String) {
        RuntimeEnvironment.setQualifiers("+$language")
        RuntimeEnvironment.setFontScale(2f)
        val small = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        fun look(what: String) {
            idle(100)
            val all = nodes(small.window.decorView)
            assertTrue("$language $what: something is drawn", all.size > 2)
            for (node in all) {
                val at = "$language, $what: ${node.words()}"
                assertTrue("$at is off the screen: ${node.boundsInRoot}", node.boundsInRoot.left >= 0 && node.boundsInRoot.right <= 320)
                if (SemanticsActions.OnClick in node.config) assertTrue("$at is ${node.size}", node.size.height >= 48 && node.size.width >= 48)
            }
            for (node in roots(small.window.decorView).flatMap { tree(it.semanticsOwner.unmergedRootSemanticsNode) }) {
                val laid = ArrayList<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(laid)
                for (text in laid) {
                    val cut = text.didOverflowHeight || (0 until text.lineCount).any { text.isLineEllipsized(it) || text.getLineRight(it) > text.size.width + 1 }
                    assertFalse("$language, $what: ${node.words()} is cut", cut)
                }
            }
        }
        small.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { files.forEach { AssetMediaCard(it, 7_300_000, playback) } } } }
        files = listOf(video) + MediaOffer.entries.map { song.copy(url = "ipfs://$it", offer = it) }
        look("before")
        playback.play(video, small)
        look("getting")
        scope.launch { consent.directWithTorOn() }
        look("asking")
        answer.complete(MediaOutcome.TooLarge(40_000_000))
        look("a message")
        playback.play(video, small)
        answer.complete(ready(mediaBytes("plain.mp4")))
        until("$language: has a picture") { (playback.active.value?.state as? MediaCardState.Playing)?.at?.hasPicture == true }
        playback.pause()
        look("playing")
        playback.stop(MediaStop.LEFT)
    }

    @Test fun `no size a file names makes a layout no screen can have`() {
        assertEquals(16f / 9, pictureShape(1_920, 1_080), 0.001f)
        assertEquals(9f / 16, pictureShape(1_080, 1_920), 0.001f)
        val odd = listOf(0, 1, -1, 1_080, Int.MAX_VALUE, Int.MIN_VALUE)
        for (w in odd) for (h in odd) assertTrue("$w x $h: ${pictureShape(w, h)}", pictureShape(w, h) in 0.2f..5f)
    }

    @Test fun `time is in words in every language the app has`() {
        for (tag in app.aroundtheblock.wallet.core.locale.AppLocale.SUPPORTED.map { it.tag }) {
            val spoken = spokenTime(65_000, Locale.forLanguageTag(tag))
            assertTrue("$tag: $spoken", "5" in spoken || "५" in spoken)
        }
        assertEquals("5 seconds", spokenTime(5_900, Locale.ENGLISH))
    }
}
