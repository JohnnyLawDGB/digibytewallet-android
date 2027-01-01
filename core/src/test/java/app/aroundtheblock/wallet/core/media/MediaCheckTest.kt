package app.aroundtheblock.wallet.core.media

import app.aroundtheblock.wallet.core.ipfs.CidVerifier
import app.aroundtheblock.wallet.core.ipfs.GatewayMissMemory
import app.aroundtheblock.wallet.core.ipfs.IpfsClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** Which files may ever be called checked, and of whom media may be asked. */
class MediaCheckTest {
    private val content = "a file".toByteArray()
    private val dagPb = 0x70
    private val raw = 0x55

    @Test fun `a dag-pb CID is never checked by its file ID, however it is written`() {
        val spellings = listOf(MediaTestFiles.cid(content)) + "bzf".map { MediaTestFiles.cid(content, dagPb, it) }
        assertEquals("precondition: only one looks like dag-pb", 1, spellings.count { it.startsWith("bafybe") })
        assertEquals(spellings.map { MediaCheck.BY_SERVER }, spellings.map { MediaCheck.of(it) })
    }

    @Test fun `a raw CID is checked by its file ID with either hash, in every multibase`() {
        for (function in listOf(0x12, 0x13)) for (base in "bzf") {
            assertEquals(MediaCheck.BY_FILE_ID, MediaCheck.of(MediaTestFiles.cid(content, raw, base, function)))
        }
    }

    @Test fun `any other hash, codec or text has no check`() {
        val none = listOf(
            MediaTestFiles.cid(content, raw, function = 0x00), // identity
            MediaTestFiles.cid(content, raw, function = 0x11), MediaTestFiles.cid(content, raw, function = 0x14),
            MediaTestFiles.cid(content, raw, cut = 12), // a shortened digest matches nothing
            MediaTestFiles.cid(content, 0x71), MediaTestFiles.cid(content, 0x29),
            "null", "", "https://example.com/x.mp4",
        )
        assertEquals(none.map { null }, none.map { MediaCheck.of(it) })
    }

    @Test fun `a streamed digest is held to the CID's`() {
        val verifier = CidVerifier()
        for (function in listOf(0x12, 0x13)) {
            val cid = MediaTestFiles.cid(content, raw, function = function)
            val digest = verifier.newDigest(cid)!!
            content.forEach(digest::update)
            assertTrue(verifier.matches(cid, digest.digest()))
            assertFalse(verifier.matches(cid, digest.digest("another".toByteArray())))
        }
        assertFalse(verifier.matches("null", MessageDigest.getInstance("SHA-256").digest(content)))
    }

    @Test fun `media is asked of the DigiScope gateway and of no other`() {
        assertEquals(listOf("https://api.digiscope.me/api/ipfs/{cid}"), IpfsClient.TRUSTED_GATEWAYS)
    }

    @Test fun `a remembered miss says when it ends, and then nothing`() {
        var now = 1_000L
        val misses = GatewayMissMemory(firstMs = 100, maxMs = 400, maxEntries = 4) { now }
        assertNull(misses.rememberedUntil("g", "c"))
        misses.remember("g", "c")
        assertEquals(1_100L, misses.rememberedUntil("g", "c"))
        now = 1_099
        assertEquals("the end does not move", 1_100L, misses.rememberedUntil("g", "c"))
        now = 1_100
        assertNull(misses.rememberedUntil("g", "c"))
        misses.remember("g", "c")
        assertEquals("the second wait is twice as long", 1_300L, misses.rememberedUntil("g", "c"))
        assertNull(misses.rememberedUntil("another", "c"))
    }
}
