package app.aroundtheblock.wallet.core.media

import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest

/** The directory media files are kept in: whose it is, how long and how much it holds, and what is opened from it. */
class AssetMediaCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun newProcess() { AssetMediaStores.resetForTest(); WipeGuard.resetForTest() }
    @After fun endProcess() = newProcess()

    private val legacy = WalletScope.legacy(false)
    private val other = WalletScope("0123456789abcdef", false)
    private val media = MediaTestFiles.good
    private val dagPb = MediaTestFiles.cid(media)
    private val raw = MediaTestFiles.cid(media, 0x55)

    private fun AssetMediaCache.keep(cid: String, bytes: ByteArray = media, size: Long = bytes.size.toLong()): File? {
        begin(cid, size)?.writeBytes(bytes) ?: return null
        return accept(cid, size, MessageDigest.getInstance("SHA-256").digest(bytes)) { false }
    }

    @Test fun `each wallet and network has a directory of its own`() {
        val names = listOf(legacy, WalletScope.legacy(true), other, other.copy(testnet = true))
            .map { WalletStores.cacheDirName("asset_media", it) }
        assertEquals(listOf("asset_media", "asset_media_testnet", "asset_media_0123456789abcdef", "asset_media_0123456789abcdef_testnet"), names)
        assertTrue(names.all(WalletStores::isWalletCacheDir))
        assertEquals(emptyList<String>(), listOf("asset_mediax", "WebView", "tor", "image_cache").filter(WalletStores::isWalletCacheDir))
    }

    @Test fun `a kept file is opened again, and nothing but it is written`() {
        val cache = AssetMediaCache(tmp.root, legacy)
        assertNull(cache.open(raw))
        val file = cache.keep(raw)
        assertEquals(file to MediaFile(MediaContainer.MP4), cache.open(raw))
        assertEquals("no .state file, no .part", listOf("asset_media", "asset_media/$raw.media"), tmp.root.everything())
    }

    @Test fun `a file changed on disk is refused and deleted, whichever kind its CID is`() {
        val cache = AssetMediaCache(tmp.root, legacy)
        for (cid in listOf(raw, dagPb)) {
            val file = cache.keep(cid)!!
            // The same length, and still a well-formed MP4: only the hash can tell.
            file.writeBytes(media.copyOf().also { it[it.size - 1] = 1 })
            assertEquals("precondition: the structure still passes", MediaFile(MediaContainer.MP4), MediaFileCheck.read(file))
            assertNull(cid, cache.open(cid))
            assertEquals(listOf("asset_media"), tmp.root.everything())
        }
    }

    @Test fun `a stop while a kept file is looked at decides nothing about it`() {
        val cache = AssetMediaCache(tmp.root, legacy)
        val file = cache.keep(raw)!!
        // In the hash, and then in the check behind it.
        for (at in 1..3) {
            var asked = 0
            assertNull(cache.open(raw) { ++asked >= at })
            assertTrue("deleted", file.exists())
        }
        assertNotNull(cache.open(raw))
    }

    @Test fun `a kept file goes only when it is shown to be another, not when it could not be read`() {
        val cache = AssetMediaCache(tmp.root, legacy)
        val file = cache.keep(raw)!!
        for (passing in listOf(IOException("read failed"), OutOfMemoryError("short"))) for (at in 1..3) {
            var asked = 0
            // Once: in the hash, and then in the check behind it.
            val opened = runCatching { cache.open(raw) { if (++asked == at) throw passing; false } }
            assertEquals("$passing at $at", passing, opened.exceptionOrNull())
            assertTrue("$passing at $at: deleted", file.exists())
            assertEquals("the next tap has it", file to MediaFile(MediaContainer.MP4), cache.open(raw))
        }
        assertTrue(file.delete())
        assertNull("one that is gone is gone", cache.open(raw))
    }

    @Test fun `a kept file that cannot be read twice running makes way for another download`() {
        val cache = AssetMediaCache(tmp.root, legacy)
        val file = cache.keep(raw)!!
        var asked = 0
        fun once(with: Throwable) = runCatching { asked = 0; cache.open(raw) { if (++asked == 1) throw with; false } }
        val bad = IOException("read failed")
        assertEquals(bad, once(bad).exceptionOrNull())
        assertNotNull("a good read in between counts anew", cache.open(raw))
        assertEquals(bad, once(bad).exceptionOrNull())
        repeat(3) { assertTrue("short memory is not the file's fault", once(OutOfMemoryError()).exceptionOrNull() is OutOfMemoryError) }
        assertTrue(file.exists())
        assertEquals("the second time", null, once(bad).getOrThrow())
        assertEquals(listOf("asset_media"), tmp.root.everything())
        assertNotNull("and the next download is kept", cache.keep(raw))
        assertNotNull(cache.open(raw))
    }

    @Test fun `a raw file is held to its CID, not to what this process noted of it`() {
        val cache = AssetMediaCache(tmp.root, legacy)
        val changed = media.copyOf().also { it[it.size - 1] = 1 }
        assertNotNull(cache.keep(raw, changed))
        assertNull(cache.open(raw))
    }

    @Test fun `a file this process did not fetch is not opened`() {
        File(tmp.root, "asset_media").mkdirs()
        File(tmp.root, "asset_media/$raw.media").writeBytes(media)
        assertNull(AssetMediaCache(tmp.root, legacy).open(raw))
    }

    @Test fun `a file lives as long as the process`() {
        assertNotNull(AssetMediaCache(tmp.root, other).keep(raw))
        File(tmp.root, "asset_media_testnet").mkdirs()
        File(tmp.root, "asset_media_testnet/$raw.part").writeBytes(media)
        File(tmp.root, "WebView").mkdirs()

        AssetMediaStores.resetForTest()
        AssetMediaStores.emptyAtStart(tmp.root)
        assertEquals("every wallet's, and nothing else", listOf("WebView"), tmp.root.everything())

        // Once: what this process has written since is not touched.
        AssetMediaCache(tmp.root, legacy).keep(raw)
        AssetMediaStores.emptyAtStart(tmp.root)
        assertTrue(File(tmp.root, "asset_media/$raw.media").exists())
    }

    @Test fun `the first writer empties what an earlier process left, when the start did not`() {
        File(tmp.root, "asset_media_testnet").mkdirs()
        File(tmp.root, "asset_media_testnet/$raw.media").writeBytes(media)
        AssetMediaCache(tmp.root, legacy).keep(dagPb)
        assertEquals(listOf("asset_media", "asset_media/$dagPb.media"), tmp.root.everything())
    }

    @Test fun `two wallets do not see each other's files`() {
        assertNotNull(AssetMediaCache(tmp.root, legacy).keep(raw))
        assertNull(AssetMediaCache(tmp.root, other).open(raw))
    }

    /** Sizes are said, not written: the files are sparse. */
    @Test fun `the file longest unopened goes first, until the new one fits 96 MiB`() {
        val cache = AssetMediaCache(tmp.root, legacy)
        val cids = (0..3).map { MediaTestFiles.cid(byteArrayOf(it.toByte())) }
        val size = AssetMediaFetcher.MAX_BYTES
        val whole = ByteArray(1 shl 16)
        fun keep(cid: String): File {
            val part = cache.begin(cid, size)!!
            part.writeBytes(MediaTestFiles.cat(media, MediaTestFiles.lying("free", size - media.size)))
            RandomAccessFile(part, "rw").use { it.setLength(size) }
            val sha = MessageDigest.getInstance("SHA-256")
            part.inputStream().use { i -> while (true) { val n = i.read(whole); if (n < 0) break; sha.update(whole, 0, n) } }
            return cache.accept(cid, size, sha.digest()) { false }!!
        }
        val files = cids.take(3).map(::keep)
        assertEquals("three of 32 MiB fit", listOf(true, true, true), files.map { it.exists() })
        assertNotNull("precondition: opened, so no longer the oldest", cache.open(cids[0]))

        val last = keep(cids[3])

        assertEquals(listOf(true, false, true, true), (files + last).map { it.exists() })
        assertTrue(File(tmp.root, "asset_media").listFiles()!!.sumOf { it.length() } <= AssetMediaCache.MAX_KEPT)
        assertNull("an evicted file is not remembered", cache.open(cids[1]))
    }

    @Test fun `256 MiB stay free beside the file`() {
        var free = 0L
        val cache = AssetMediaCache(tmp.root, legacy, freeBytes = { free })
        free = AssetMediaCache.FREE_FLOOR + 999
        assertEquals(listOf(true, false), listOf(999L, 1_000L).map(cache::hasSpaceFor))
    }

    @Test fun `nothing is written for a closed store, a wipe, a removed wallet, or another wallet's`() {
        val blocks = mapOf<String, () -> AssetMediaCache>(
            "closed" to { AssetMediaStores.close("legacy"); AssetMediaCache(tmp.root, legacy) },
            "all closed" to { AssetMediaStores.closeAll(); AssetMediaCache(tmp.root, legacy) },
            "wiping" to { WipeGuard.begin(); AssetMediaCache(tmp.root, legacy) },
            "not in use" to { AssetMediaCache(tmp.root, legacy, inUse = { false }) },
        )
        for ((why, cache) in blocks) {
            assertNull(why, cache().begin(raw, 1))
            assertEquals(why, emptyList<String>(), tmp.root.everything())
            newProcess()
        }
        AssetMediaStores.close(other.walletId)
        assertNotNull("another wallet's erase closed this one", AssetMediaCache(tmp.root, legacy).keep(raw))
    }

    @Test fun `a file that was being written when its store closed gets no final name`() {
        val cache = AssetMediaCache(tmp.root, legacy)
        val part = cache.begin(raw, 1)!!
        part.writeBytes(media)
        AssetMediaStores.close("legacy")
        assertNull(cache.accept(raw, media.size.toLong(), ByteArray(32)) { false })
        assertEquals(listOf("asset_media", "asset_media/$raw.part"), tmp.root.everything())
        assertTrue(AssetMediaStores.delete(File(tmp.root, "asset_media")))
    }

    @Test fun `deleting follows no link, and says what it left`() {
        val outside = tmp.newFolder("outside").also { File(it, "keep").writeText("x") }
        val cacheDir = tmp.newFolder("cache")
        val dir = File(cacheDir, "asset_media").apply { mkdirs() }
        File(dir, "a.media").writeText("x")
        Files.createSymbolicLink(File(dir, "link").toPath(), outside.toPath())
        assertEquals(false, AssetMediaStores.emptyAll(cacheDir))
        assertEquals("only the plain file went", listOf("asset_media", "asset_media/link"), cacheDir.walkTopDown().maxDepth(2).filter { it != cacheDir }.map { it.relativeTo(cacheDir).path }.sorted().toList())
        assertTrue(File(outside, "keep").exists())

        File(dir, "link").delete(); dir.delete()
        Files.createSymbolicLink(dir.toPath(), outside.toPath())
        assertEquals("a link in the directory's place goes; where it leads does not", true, AssetMediaStores.emptyAll(cacheDir))
        assertTrue(File(outside, "keep").exists())
        assertEquals("no cache directory at all is nothing left", true, AssetMediaStores.emptyAll(File(tmp.root, "none")))
    }
}
