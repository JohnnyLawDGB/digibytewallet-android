package app.aroundtheblock.wallet.ui.asset

import android.app.Application
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WalletSessionStop
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.core.media.AssetMediaDownloads
import app.aroundtheblock.wallet.core.media.AssetMediaStores
import app.aroundtheblock.wallet.core.model.AssetMediaKind
import app.aroundtheblock.wallet.core.tor.TorManager
import app.aroundtheblock.wallet.media.AssetMediaPlayer
import app.aroundtheblock.wallet.media.StandInDecoders
import app.aroundtheblock.wallet.media.silentWav
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The app's own download and player together, with a server of the test's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class AssetMediaWholeTapTest {
    private val context = RuntimeEnvironment.getApplication()
    private val wallet = MutableStateFlow<WalletState>(WalletState.Unlocked)
    private val wipe = ArrayList<WalletSessionStop>()
    private val manager = mockk<WalletManager> {
        every { walletState } returns wallet
        every { addSessionStop(any()) } answers { wipe += firstArg<WalletSessionStop>() }
    }
    private val file = silentWav(100)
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
    private val player = AssetMediaPlayer(context, "legacy", wallet, 34, decoders.selector)
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val playback = AssetMediaDownloads.create(context, server, TorManager(context), manager).let {
        AssetMediaPlayback(it::fetch, it::stop, player, { true }, { false }, scope)
    }
    private val song = AssetMediaFile("ipfs://song", AssetMediaKind.AUDIO, "WAV", "bafybeictgnjgm4gm3lweojytk3fvkcvuqyruwex5viklo4upsxxj5jcdx4", MediaOffer.PLAY)
    private val screen = object : LifecycleOwner {
        override val lifecycle: Lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    @After fun tearDown() {
        go.countDown(); player.stop(); scope.cancel(); decoders.clear()
        // A wipe closes the store until the process ends, and these tests share theirs with others.
        AssetMediaStores::class.java.declaredMethods.single { it.name.startsWith("resetForTest") }.invoke(AssetMediaStores)
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) { assertTrue("never: $what", System.nanoTime() < end); shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS); Thread.sleep(2) }
    }
    private val playing get() = (playback.active.value?.state as? MediaCardState.Playing)?.at?.playing == true
    private fun kept() = File(context.cacheDir, "asset_media").list().orEmpty().toList()

    @Test fun `one tap is one HEAD and one GET to DigiScope, and playing it again asks nobody`() {
        assertEquals("before the tap", emptyList<String>(), asked.toList())
        playback.play(song, screen)
        until("playing") { playing }
        assertEquals(listOf("HEAD api.digiscope.me", "GET api.digiscope.me"), asked.toList())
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
}
