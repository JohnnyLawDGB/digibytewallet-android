package app.aroundtheblock.wallet.media

import androidx.media3.common.MimeTypes
import app.aroundtheblock.wallet.core.media.MediaContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The formats an MP4 may hold are listed twice: the check before opening names them as the file does (`avc1`), the
 * player as Media3 does (`video/avc`). A format on one list only is either refused after the whole download, or
 * handed to a parser nobody checked it for.
 */
class FormatListsGateTest {
    private val source = File("../core/src/main/java/app/aroundtheblock/wallet/core/media/MediaFileCheck.kt").readText()

    private fun listed(name: String): List<String> {
        val list = Regex("""val $name = setOf\(([^)]*)\)""").find(source)?.groupValues?.get(1)
        assertTrue("$name is no longer a plain list in MediaFileCheck", list != null)
        return list!!.split(',').map { it.trim().trim('"') }.filter { it.isNotEmpty() }
    }

    /** What a sound or picture entry is. `mp4a` is what its `esds` says; `encv` and `enca` stand for a protected one. */
    private val named = mapOf(
        "avc1" to MimeTypes.VIDEO_H264, "avc3" to MimeTypes.VIDEO_H264, "vp08" to MimeTypes.VIDEO_VP8, "vp09" to MimeTypes.VIDEO_VP9,
        ".mp3" to MimeTypes.AUDIO_MPEG, "Opus" to MimeTypes.AUDIO_OPUS,
    )
    private val standIns = setOf("mp4a", "encv", "enca")

    @Test fun `the check and the player list the same formats for MP4`() {
        val entries = listed("VIDEO_ENTRIES") + listed("AUDIO_ENTRIES") - standIns
        assertEquals("an entry this test does not know", emptyList<String>(), entries.filter { it !in named })
        val types = (listed("AAC_OPUS_VORBIS") + listed("MPEG_AUDIO")).map { MimeTypes.getMimeTypeFromMp4ObjectType(Integer.decode(it)) }
        assertEquals(TrackRules.FORMATS.getValue(MediaContainer.MP4), (entries.map(named::getValue) + types).toSet())
    }

    @Test fun `every container has a list`() = assertEquals(MediaContainer.entries.toSet(), TrackRules.FORMATS.keys)
}
