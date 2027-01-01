package app.aroundtheblock.wallet.media

import android.media.AudioFormat
import android.media.AudioTrack
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import app.aroundtheblock.wallet.core.media.MediaContainer
import app.aroundtheblock.wallet.core.media.MediaFileCheck
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Why nothing plays any more. */
enum class PlaybackEnd {
    /** It played to its end. */
    FINISHED,

    /** Lock, leaving, another tap, a wallet switch, a wipe, or the user: nothing to explain. */
    STOPPED,

    /** A codec, or a kind of one, that this wallet or this phone does not play. */
    CANNOT_PLAY_FORMAT,
    PROTECTED,
    PICTURE_TOO_LARGE,

    /** Within the wallet's limits, and over those of this phone's decoder. */
    PICTURE_TOO_LARGE_FOR_PHONE,

    /** Smaller than any standard size, and this phone's decoder did not take it. */
    PICTURE_TOO_SMALL,
    TOO_LONG,

    /** It had played for [MediaLimits.MAX_PLAY_MS]. */
    TIME_LIMIT,
    LOW_MEMORY,

    /** The file could not be read or parsed. */
    BROKEN,

    /** This phone's decoder or sound output gave up, or nothing moved any more. The file may be good, and may play on another phone. */
    PHONE_FAILED,
}

/** Ends the load. Carries no text: what a file says about itself is not repeated anywhere. */
internal class MediaRefused(val why: PlaybackEnd) : IOException(why.name)

object MediaLimits {
    /**
     * The largest picture, either way up: the one place for it. 1080x2400 is what tall phones record of their screen
     * (owner, 2027-01-01), and 1080 lines are coded as 1088, in blocks of 16. The two together are the cap on pixels,
     * 2,611,200: a quarter more than 1920x1088, and 1440x2400 is out.
     */
    const val LONG_SIDE = 2_400
    const val SHORT_SIDE = 1_088
    const val MAX_FRAME_RATE = 60
    const val MAX_CHANNELS = 8
    val SAMPLE_RATES = 8_000..192_000
    const val MAX_TRACKS = MediaFileCheck.MAX_TRACKS
    const val MAX_PLAY_MS = MediaFileCheck.MAX_PLAY_SECONDS * 1_000L

    /** One coded picture or piece of sound, and what a parser may hold back before it hands one over. */
    const val MAX_SAMPLE_BYTES = MediaFileCheck.MAX_SAMPLE_BYTES.toInt()

    /**
     * What a parser may read before there is sound or a picture: twice the largest header. An MP4 can name a
     * track of chapter titles, which Media3 reads whole first, as often as the track says; there is no switch for it.
     */
    const val MAX_PREPARE_BYTES = 8L * 1024 * 1024

    /** What the player reads ahead, and what it can never go over, whatever a file does. */
    const val BUFFER_BYTES = 16 * 1024 * 1024
    const val MAX_BUFFERED_BYTES = 32 * 1024 * 1024

    /** Free heap below this ends playback. Starting needs [MAX_BUFFERED_BYTES] more. */
    const val HEAP_FLOOR = 64L * 1024 * 1024
    const val MAX_HEAP_GROWTH = 64L * 1024 * 1024

    const val OPEN_MS = 10_000L
    const val NO_PROGRESS_MS = 5_000

    /** Under the smallest standard picture, 128x96 either way up. Some phones' decoders do not start for one, and others do. */
    fun small(width: Int, height: Int) = width > 0 && height > 0 && (max(width, height) < 128 || min(width, height) < 96)

    /** Asked of the size a file says, of the one H.264 codes, and of the one a decoder reports. */
    fun fits(width: Int, height: Int) = width > 0 && height > 0 && max(width, height) <= LONG_SIDE && min(width, height) <= SHORT_SIDE

    /**
     * How wide a picture of [width] is shown. A file names the shape of its pixels as it likes, also none or one
     * two billion wide. Beyond four to one it is not believed, and the pixels are square.
     */
    fun shownWidth(width: Int, pixelShape: Float): Int = (width * if (pixelShape in 0.25f..4f) pixelShape else 1f).roundToInt()
}

/**
 * What a track may be. Asked for every format a container parser hands over, before the player sees it, so no
 * decoder is made for a refused one; also for a format that changes later in the file.
 */
@OptIn(UnstableApi::class)
internal object TrackRules {
    /** What each container may hold. MP4's are the ones [MediaFileCheck] lets through (`FormatListsGateTest`). */
    val FORMATS: Map<MediaContainer, Set<String>> = mapOf(
        MediaContainer.MP4 to setOf(
            MimeTypes.VIDEO_H264, MimeTypes.VIDEO_VP8, MimeTypes.VIDEO_VP9,
            MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_OPUS, MimeTypes.AUDIO_VORBIS,
        ),
        MediaContainer.MP3 to setOf(MimeTypes.AUDIO_MPEG),
        MediaContainer.WAV to setOf(MimeTypes.AUDIO_RAW),
    )

    /**
     * Which speakers [format] is for, when Android takes that list, and else unset: then Media3 uses Android's own for
     * the number of channels. A WAV of more than 16 bits names them, one of one channel the speaker in the middle, which
     * Android does not know for one channel, and Media3 then fails instead of leaving it out. Android is asked, as Media3
     * will: a list of our own would be a second copy of its rules, which change with the version.
     */
    fun speakers(format: Format): Int = format.channelMask.takeIf {
        it != Format.NO_VALUE && AudioTrack.getMinBufferSize(format.sampleRate, it, AudioFormat.ENCODING_PCM_16BIT) != AudioTrack.ERROR_BAD_VALUE
    } ?: Format.NO_VALUE

    /** PCM needs no decoder. */
    private val DECODED = FORMATS.values.flatten().toSet() - MimeTypes.AUDIO_RAW

    /** Null when [format] may be played as a track of [type] out of a [container]. */
    fun refusal(container: MediaContainer, type: Int, format: Format): PlaybackEnd? = when {
        format.drmInitData != null -> PlaybackEnd.PROTECTED
        format.maxInputSize > MediaLimits.MAX_SAMPLE_BYTES -> PlaybackEnd.BROKEN
        format.sampleMimeType !in FORMATS.getValue(container) || MimeTypes.getTrackType(format.sampleMimeType) != type -> PlaybackEnd.CANNOT_PLAY_FORMAT
        type == C.TRACK_TYPE_VIDEO -> video(format)
        else -> audio(format)
    }

    private fun video(format: Format): PlaybackEnd? = when {
        format.width <= 0 || format.height <= 0 -> PlaybackEnd.BROKEN
        !MediaLimits.fits(format.width, format.height) -> PlaybackEnd.PICTURE_TOO_LARGE
        // A rate worked out from a rounded duration can be a little over. One not declared cannot be judged.
        format.frameRate != Format.NO_VALUE.toFloat() && format.frameRate.roundToInt() > MediaLimits.MAX_FRAME_RATE -> PlaybackEnd.CANNOT_PLAY_FORMAT
        format.sampleMimeType == MimeTypes.VIDEO_VP9 && vp9Profile(format) != 0 -> PlaybackEnd.CANNOT_PLAY_FORMAT
        else -> setup(format)
    }

    /** As the file has it, and 0 when it says nothing. Media3 hands it on as the decoder's setup: 1, 1, the profile. The pictures say it too: [Vp9Profiles]. */
    private fun vp9Profile(format: Format): Int =
        format.initializationData.firstOrNull()?.takeIf { it.size >= 3 && it[0] == 1.toByte() && it[1] == 1.toByte() }?.get(2)?.toInt() ?: 0

    /** H.264 names the size again in the setup the decoder goes by ([H264Sizes]). VP8 and VP9 name it only in the pictures. */
    private fun setup(format: Format): PlaybackEnd? = if (format.sampleMimeType != MimeTypes.VIDEO_H264) null else try {
        format.initializationData.forEach { bytes -> H264Sizes().run { feed(bytes, 0, bytes.size); end() } }
        null
    } catch (e: MediaRefused) {
        e.why
    }

    private fun audio(format: Format): PlaybackEnd? = when {
        format.channelCount !in 1..MediaLimits.MAX_CHANNELS || format.sampleRate !in MediaLimits.SAMPLE_RATES -> PlaybackEnd.CANNOT_PLAY_FORMAT
        else -> null
    }

    /**
     * The phone's decoders for the codecs above, in the phone's own order, and none for anything else: a second
     * lock behind [refusal].
     */
    fun decoders(phone: MediaCodecSelector = MediaCodecSelector.DEFAULT) = MediaCodecSelector { mime, secure, tunneling ->
        if (secure || tunneling || mime !in DECODED) emptyList<MediaCodecInfo>() else phone.getDecoderInfos(mime, false, false)
    }
}
