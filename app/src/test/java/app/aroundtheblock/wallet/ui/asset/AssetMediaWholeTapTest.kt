package app.aroundtheblock.wallet.ui.asset

import android.app.Application
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import app.aroundtheblock.wallet.BootGuard
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletSessionStop
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.media.AssetMediaDownloads
import app.aroundtheblock.wallet.core.asset.rules.RuleCheckState
import app.aroundtheblock.wallet.core.ipfs.IpfsClient
import app.aroundtheblock.wallet.core.media.AssetMediaStores
import app.aroundtheblock.wallet.core.media.MediaStop
import app.aroundtheblock.wallet.core.model.AssetMediaEntry
import app.aroundtheblock.wallet.core.model.AssetMetadata
import app.aroundtheblock.wallet.core.model.OwnedAsset
import app.aroundtheblock.wallet.core.tor.TorManager
import app.aroundtheblock.wallet.media.AssetMediaPlayer
import app.aroundtheblock.wallet.media.PlaybackEnd
import app.aroundtheblock.wallet.media.PlaybackState
import app.aroundtheblock.wallet.media.PacedSound
import app.aroundtheblock.wallet.media.PlaybackWatchTest
import app.aroundtheblock.wallet.media.PlayingTestLimit
import app.aroundtheblock.wallet.media.LONG_SONG
import app.aroundtheblock.wallet.media.StandInDecoders
import app.aroundtheblock.wallet.media.settleMain
import app.aroundtheblock.wallet.media.waitOnMain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The app's own view model, download and player together, and the detail screen over them, with a server of the test's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [PacedSound::class], qualifiers = "w400dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssetMediaWholeTapTest {
    @get:Rule(order = -1) val limit = PlayingTestLimit()
    private val context = RuntimeEnvironment.getApplication()
    private val wallet = MutableStateFlow<WalletState>(WalletState.Unlocked)
    private val wipe = ArrayList<WalletSessionStop>()
    private val manager = mockk<WalletManager> {
        every { walletState } returns wallet
        every { addSessionStop(any()) } answers { wipe += firstArg<WalletSessionStop>() }
    }
    private val file get() = LONG_SONG
    private val asked: MutableList<String> = Collections.synchronizedList(ArrayList())
    /** The file's answer waits for this. */
    private var go = CountDownLatch(0)
    private val server = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        asked += "${request.method} ${request.url.host}"
        if (request.method == "GET") while (!go.await(10, TimeUnit.MILLISECONDS)) if (chain.call().isCanceled()) throw java.io.IOException("Canceled")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").header("Content-Length", "${file.size}")
            .body((if (request.method == "GET") file else ByteArray(0)).toResponseBody()).build()
    }.build()
    private val decoders = StandInDecoders()
    private val player = AssetMediaPlayer(context, "legacy", wallet, 34, decoders.selector, PlaybackWatchTest.FakeHeap())
    /** What the phone says of its connection. */
    private var limited = false
    private val phone = object : ContextWrapper(context) {
        override fun getSystemService(name: String): Any? =
            if (name == CONNECTIVITY_SERVICE) mockk<ConnectivityManager> { every { isActiveNetworkMetered } answers { limited } } else super.getSystemService(name)
    }
    private val models = ViewModelStore()
    private val model = ViewModelProvider(models, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            AssetMediaViewModel(AssetMediaDownloads.create(context, server, TorManager(context), manager), player, phone) as T
    })[AssetMediaViewModel::class.java]
    private val playback = model.playback
    private val declared = AssetMediaEntry("ipfs://bafybeictgnjgm4gm3lweojytk3fvkcvuqyruwex5viklo4upsxxj5jcdx4", "audio/wav", "song")
    private val song = AssetMediaFiles.of(listOf(declared), null, 34).files.single()
    private val screen = object : LifecycleOwner {
        override val lifecycle: Lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    @After fun tearDown() {
        go.countDown(); player.stop(); models.clear(); decoders.clear()
        settleMain()
        // A wipe closes the store until the process ends, and these tests share theirs with others.
        AssetMediaStores::class.java.declaredMethods.single { it.name.startsWith("resetForTest") }.invoke(AssetMediaStores)
    }

    private fun until(what: String, done: () -> Boolean) = waitOnMain({ "$what; at ${atLeaving.size}, ${playback.active.value}, ${asked.size} asked" }, done)
    private val playing get() = (playback.active.value?.state as? MediaCardState.Playing)?.at?.playing == true
    private fun kept() = File(context.cacheDir, "asset_media").list().orEmpty().toList()

    @Test fun `one tap is one HEAD and one GET to DigiScope, and playing it again asks nobody`() {
        assertEquals("before the tap", emptyList<String>(), asked.toList())
        playback.play(song, screen)
        until("playing") { playing }
        assertEquals(listOf("HEAD api.digiscope.me", "GET api.digiscope.me"), asked.toList())
        playback.stop(MediaStop.CANCELLED)
        playback.play(song, screen)
        until("playing again") { playing }
        assertEquals(2, asked.size)
    }

    @Test fun `a wipe while it plays leaves no player and no file, and no other tap works`() {
        playback.play(song, screen)
        until("playing") { playing }
        assertEquals("precondition", 1, kept().size)
        wipe.single().stopForWipe()
        assertTrue(AssetMediaStores::class.java.declaredMethods.single { it.name.startsWith("emptyAll") && it.returnType == Boolean::class.javaPrimitiveType }.invoke(AssetMediaStores, context.cacheDir) as Boolean)
        until("the card is as before") { playback.active.value == null }
        playback.play(song, screen)
        until("said") { playback.active.value?.state is MediaCardState.Said }
        assertEquals("nothing more is asked for", 2, asked.size)
    }

    @Test fun `a lock, or a wipe, while it downloads ends it`() {
        for (end in listOf({ wallet.value = WalletState.Locked }, { wipe.single().stopForWipe() })) {
            wallet.value = WalletState.Unlocked
            go = CountDownLatch(1)
            val before = asked.size
            playback.play(song, screen)
            until("the download") { asked.size == before + 2 }
            end()
            until("ended") { playback.active.value?.state !is MediaCardState.Getting }
            assertEquals(emptyList<String>(), kept().filter { it.endsWith(".media") })
        }
        assertNull((playback.active.value?.state as? MediaCardState.Playing))
    }

    @Test fun `while a crash would read as a corrupt wallet, nothing is asked for`() {
        for ((risk, over) in listOf<Pair<() -> Unit, () -> Unit>>(
            { BootGuard.beginBoot(context) } to { BootGuard.markBootHealthy(context) },
            { BootGuard.beginRestore(context) } to { BootGuard.markRestoreHealthy(context) },
        )) {
            risk()
            playback.play(song, screen)
            assertEquals(MediaCardState.Said(AssetMediaWords.STARTING), playback.active.value?.state)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals(emptyList<String>(), asked.toList())
            over()
        }
        playback.play(song, screen)
        until("playing") { playing }
    }

    @Test fun `on a limited connection it asks before the file, and on another it does not`() {
        limited = true
        playback.play(song, screen)
        until("the question") { playback.active.value?.state is MediaCardState.Asking }
        assertEquals(listOf("HEAD api.digiscope.me"), asked.toList())
        val question = (playback.active.value?.state as MediaCardState.Asking).question
        assertEquals(MediaQuestion(torIsOff = false, overTor = false, metered = true, size = file.size.toLong(), exact = true), question)
        playback.stop(MediaStop.CANCELLED)
        limited = false
        playback.play(song, screen)
        until("playing") { playing }
    }

    @Test fun `the end of the view model ends it`() {
        playback.play(song, screen)
        until("playing") { playing }
        models.clear()
        assertNull(playback.active.value)
        assertEquals(PlaybackEnd.STOPPED, (player.state.value as PlaybackState.Over).why)
    }

    /** What was playing when the screen said where to go. */
    private val atLeaving = ArrayList<Pair<String, ActiveMedia?>>()

    private fun detail(media: List<AssetMediaEntry> = listOf(declared), picture: String? = null): ComponentActivity {
        ShadowChoreographer.setPaused(true); ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val held = OwnedAsset("La1", 1, AssetMetadata("La1", "Song", null, null, issuerAddress = null, imageUrl = picture, media = media), 1)
        val asset = mockk<AssetViewModel>(relaxed = true) {
            every { selectedAsset } returns MutableStateFlow(held)
            every { ownedAssets } returns MutableStateFlow(listOf(held))
            every { assetHistory } returns MutableStateFlow(emptyList())
            every { ruleCheck } returns MutableStateFlow(RuleCheckState.NONE)
            every { knownMediaSize(any()) } returns null
            every { pictureNeverDrawn(any()) } answers { pictureAsked++; pictureIsNone }
        }
        fun to(where: String) { atLeaving += where to playback.active.value }
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { MaterialTheme { AssetDetailScreen("La1", { to("back") }, { to("send") }, { to("market") }, asset, model) } }
        until("drawn") { nodes(activity.window.decorView).any { activity.getString(R.string.ad_info) in it.words() } }
        return activity
    }

    private var pictureAsked = 0
    private var pictureIsNone = false

    /** The app's picture loader is not here, so every picture fails to load. */
    @Test fun `a file stored as the picture is named on the screen only when it is known to be none`() {
        val icon = AssetMediaEntry("ipfs://bafybeiedl6y2tkbftdlxbmetyr3dn64arfyq3inlbieima2ungs2mxgga4", "application/png", "icon")
        val activity = detail(listOf(icon), icon.url)
        fun named() = nodes(activity.window.decorView).any { activity.getString(R.string.am_not_opened) in it.words() }
        until("it did not load") { pictureAsked > 0 }
        settleMain()
        assertFalse("it may only be out of reach", named())
        pictureIsNone = true
        val known = detail(listOf(icon), icon.url)
        until("its card") { nodes(known.window.decorView).any { known.getString(R.string.am_not_opened) in it.words() } }
    }

    @Test fun `the picture's verdict is the one the picture loader left`() {
        val ipfs = IpfsClient(server)
        val asset = AssetViewModel(mockk(relaxed = true), mockk(relaxed = true), ipfs, context)
        assertFalse(asset.pictureNeverDrawn(declared.url))
        ipfs.rememberNotAPicture(declared.url)
        assertTrue(asset.pictureNeverDrawn(declared.url))
        assertEquals("nothing was asked for it", emptyList<String>(), asked.toList())
    }

    @Test fun `Send, Marketplace, Back and the system's back each end it at the tap`() {
        val activity = detail()
        val ways = listOf<Pair<String, () -> Unit>>(
            "send" to { button(activity.getString(R.string.wallet_send), activity.window.decorView)!!.press() },
            "market" to { button(activity.getString(R.string.ad_marketplace), activity.window.decorView)!!.press() },
            "back" to { button(activity.getString(R.string.common_back), activity.window.decorView)!!.press() },
            "back" to { activity.onBackPressedDispatcher.onBackPressed() },
        )
        for ((where, leave) in ways) {
            button(activity.getString(R.string.am_play), activity.window.decorView)!!.press()
            until("playing") { playing && button(activity.getString(R.string.am_pause), activity.window.decorView) != null }
            leave()
            assertEquals(where to null, atLeaving.last())
            until("the card is as before") { button(activity.getString(R.string.am_play), activity.window.decorView) != null }
        }
        assertEquals(ways.map { it.first }, atLeaving.map { it.first })
    }
}
