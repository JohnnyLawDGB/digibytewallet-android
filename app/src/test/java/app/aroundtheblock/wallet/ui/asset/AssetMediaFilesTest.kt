package app.aroundtheblock.wallet.ui.asset

import app.aroundtheblock.wallet.core.model.AssetMediaEntry
import app.aroundtheblock.wallet.core.model.AssetMediaKind.AUDIO
import app.aroundtheblock.wallet.core.model.AssetMediaKind.OTHER
import app.aroundtheblock.wallet.core.model.AssetMediaKind.VIDEO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What the detail screen lists of an asset's files, and what its picture offers (ASSET-MEDIA-FIXES, MEDIA-UI). */
class AssetMediaFilesTest {

    private val VIDEO_CID = "bafybeiedl6y2tkbftdlxbmetyr3dn64arfyq3inlbieima2ungs2mxgga4"
    private val PNG = AssetMediaEntry("ipfs://bafybeifeb3vptov2gqtldebynhp47x5u7f4rc3iooe7iplozplenqirf7u", "image/png", "icon")
    private val MP4 = AssetMediaEntry("ipfs://$VIDEO_CID", "video/mp4", "file")
    private val MP3 = AssetMediaEntry("ipfs://bafybeictgnjgm4gm3lweojytk3fvkcvuqyruwex5viklo4upsxxj5jcdx4", "audio/mpeg", "icon")

    private fun only(entry: AssetMediaEntry, android: Int = 34) = AssetMediaFiles.of(listOf(entry), android).files.single()

    @Test fun `a video and a song are each offered, named by their declared type`() {
        val listed = AssetMediaFiles.of(listOf(PNG, MP4, MP3), 34)
        assertEquals(listOf(VIDEO to "MP4", AUDIO to "MP3"), listed.files.map { it.kind to it.type })
        assertEquals(listOf(MediaOffer.PLAY, MediaOffer.PLAY), listed.files.map { it.offer })
        assertEquals(VIDEO_CID, listed.files[0].fileId)
        assertFalse(listed.more)
    }

    @Test fun `pictures and files nothing is said about get no card`() {
        val files = listOf(PNG, AssetMediaEntry("ipfs://$VIDEO_CID", null, "file"), PNG.copy(mimeType = "image/gif"))
        assertEquals(AssetMediaFiles.Listed(emptyList(), false), AssetMediaFiles.of(files, 34))
        assertEquals(AssetMediaFiles.Listed(emptyList(), false), AssetMediaFiles.of(emptyList(), 34))
    }

    @Test fun `what the wallet has no reader for is named and not offered`() {
        for (type in listOf("video/webm", "audio/ogg", "audio/flac", "video/x-matroska")) {
            assertEquals(type, MediaOffer.NOT_OPENED, only(MP4.copy(mimeType = type)).offer)
        }
        for ((type, name) in listOf("application/pdf" to "PDF", "text/html" to "HTML", "image/svg+xml" to "SVG", "model/gltf-binary" to "model/gltf-binary")) {
            assertEquals(type, AssetMediaFile(MP4.url, OTHER, name, VIDEO_CID, MediaOffer.NOT_OPENED), only(MP4.copy(mimeType = type)))
        }
    }

    @Test fun `a file that is not one IPFS object is never offered, and a folder's ID is not called the file's`() {
        val web = only(MP4.copy(url = "https://example.com/a.mp4"))
        assertEquals(MediaOffer.NOT_ON_IPFS to null, web.offer to web.fileId)
        val inside = only(MP4.copy(url = "ipfs://$VIDEO_CID/a.mp4"))
        assertEquals(MediaOffer.IN_A_FOLDER to null, inside.offer to inside.fileId)
    }

    @Test fun `no Play on Android 8, nor on 9 until it is measured`() {
        assertEquals(
            listOf(MediaOffer.NOT_ON_THIS_ANDROID, MediaOffer.NOT_ON_THIS_ANDROID, MediaOffer.NOT_ON_THIS_ANDROID, MediaOffer.PLAY),
            listOf(26, 27, 28, 29).map { only(MP4, it).offer },
        )
    }

    @Test fun `a type is a stranger's text, shown only when it looks like one`() {
        assertEquals("audio/x-something", AssetMediaFiles.typeName("audio/x-something"))
        for (odd in listOf("video/verified by DigiByte", "video/" + "a".repeat(60), "video/<b>", "", "video")) assertNull(odd, AssetMediaFiles.typeName(odd))
    }

    @Test fun `a file declared twice is one card, and what is not shown is said`() {
        assertEquals(1, AssetMediaFiles.of(listOf(MP3, MP3.copy(name = "again")), 34).files.size)
        fun songs(n: Int) = AssetMediaFiles.of((1..n).map { MP3.copy(url = "ipfs://song$it") }, 34)
        assertEquals(4 to false, songs(4).run { files.size to more })
        assertEquals(4 to true, songs(5).run { files.size to more })
    }

    @Test fun `the list's mark is for a video or a song`() {
        assertTrue(AssetMediaFiles.hasVideoOrSong(listOf(PNG, MP3)))
        assertFalse(AssetMediaFiles.hasVideoOrSong(listOf(PNG, MP4.copy(mimeType = "application/pdf"))))
    }

    // ── source gates: the picture, as before ─────────────────────────────

    private fun source(name: String) = File("src/main/java/app/aroundtheblock/wallet/ui/asset/$name").readText()

    @Test fun `the hero opens the viewer only once a picture is on screen`() {
        val screen = source("AssetDetailScreen.kt")
        // Whether the stored string names a CID says nothing about whether a picture loaded.
        assertFalse("tappability must not come from the resolver", screen.contains("AssetImageResolver.resolve"))
        assertTrue(screen.contains("onPictureShown = { pictureShown = it }"))
        assertTrue(screen.contains("if (pictureShown) {"))
        assertTrue("the viewer is composed only while there is a picture", screen.contains("if (showMediaViewer && pictureShown)"))

        val icon = source("AssetIcon.kt")
        assertTrue(icon.contains("onSuccess = { onPictureShown?.invoke(true) }"))
        assertTrue(icon.contains("onError = { onPictureShown?.invoke(false) }"))
    }

    @Test fun `a viewer whose picture fails closes instead of staying black`() {
        assertTrue(source("AssetMediaViewer.kt").contains("onError = { onDismiss() }"))
    }

    /** Asset media never gets a page or the browser, and the one player is the wallet's own. */
    @Test fun `no web view, no other player and no browser hand-off in the asset screens`() {
        val names = File("src/main/java/app/aroundtheblock/wallet/ui/asset").list()!!.filter { it.startsWith("AssetMedia") } +
            listOf("AssetDetailScreen.kt", "AssetIcon.kt", "IpfsFetcher.kt")
        assertTrue("found them", names.size >= 7)
        for (name in names) {
            // The bridge API's name is put together here and never written out: scripts/check-no-js-bridge.sh
            // (CI) refuses the word anywhere under app/, this file included.
            val bridgeApi = "add" + "Javascript" + "Interface"
            for (banned in listOf("WebView", "android.media", "VideoView", "ExoPlayer", "media3", "ACTION_VIEW", "openExternalUrl(", bridgeApi)) {
                assertFalse("$name mentions $banned", source(name).contains(banned))
            }
        }
    }
}
