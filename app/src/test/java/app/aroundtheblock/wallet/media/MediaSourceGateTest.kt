package app.aroundtheblock.wallet.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Media3 is used in one package, and there only its small parts. The cheap half of the check: what a built app
 * really holds is read by scripts/check-media-apk.py.
 */
class MediaSourceGateTest {
    private val sources = listOf("src/main", "src/play", "src/sideload", "../core/src/main")
        .flatMap { File(it).walk().filter { f -> f.extension == "kt" || f.extension == "java" } }
    private val player = sources.filter { it.invariantSeparatorsPath.contains("app/aroundtheblock/wallet/media/") }

    /** The lines of [this] that are code. */
    private fun File.code() = readLines().filterNot { line -> line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }

    private fun naming(files: List<File>, vararg words: String) =
        files.flatMap { f -> f.code().filter { line -> words.any { it in line } }.map { "${f.name}: ${it.trim()}" } }

    @Test fun `only the player's package names Media3`() {
        assertTrue("found the player", player.size >= 4)
        assertEquals(emptyList<String>(), naming(sources - player.toSet(), "androidx.media3"))
    }

    @Test fun `no session, wake lock, web page, address or default set of parts`() = assertEquals(emptyList<String>(), naming(player,
        "MediaSession", "setWakeMode", "WakeLock", "WebView", "JavascriptInterface", "startForeground", "NotificationManager",
        "http", "java.net", "ContentResolver", "FileDataSource", "DefaultDataSource", "DefaultMediaSourceFactory", "DefaultExtractorsFactory",
        "DefaultRenderersFactory", "DefaultDrmSessionManager", "DefaultBandwidthMeter", "setMediaItem", "ExoPlayer.Builder(context)", "EventLogger",
    ))

    @Test fun `one Media3 artifact is asked for, outside tests`() {
        val asked = listOf("app", "core", "native", "game").flatMap { File("../$it/build.gradle.kts").readLines() }.map { it.trim() }
            .filter { "media3" in it && !it.startsWith("//") && !it.startsWith("testImplementation") }
        assertEquals(listOf("implementation(libs.androidx.media3.exoplayer)"), asked)
    }

    @Test fun `a switch of wallet ends the media before the process is ended`() {
        val module = File("src/main/java/app/aroundtheblock/wallet/di/AppModule.kt").code().joinToString("\n")
        val switcher = module.substring(module.indexOf("fun provideWalletSwitcher(")).substringBefore("@Provides")
        val close = switcher.indexOf("AssetMediaStores.closeAll()")
        assertTrue("closed, then restarted", close >= 0 && close < switcher.indexOf("AppRestart.restart(context)"))
    }
}
