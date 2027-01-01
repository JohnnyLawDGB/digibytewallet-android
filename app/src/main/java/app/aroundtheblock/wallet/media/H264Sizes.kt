package app.aroundtheblock.wallet.media

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.ParsableNalUnitBitArray
import kotlin.math.max
import kotlin.math.min

/**
 * Reads every H.264 picture description (SPS) in the bytes on their way to the decoder, and ends playback for one
 * whose pictures are too large. The sizes that count are the CODED ones: what the decoder makes room for. A
 * description also names a crop, and Media3 tells only the size that is left after it, so 4096x2304 cropped to
 * 1920x1080 would pass for that.
 *
 * It looks for start codes as the decoder does, whatever box or sample the bytes came in: a description can also
 * stand inside a sample, or behind another unit. [feed] takes the bytes in any pieces; [end] says a sample is whole.
 */
@OptIn(UnstableApi::class)
internal class H264Sizes {
    /** The last three bytes, for a start code that lies across two pieces. */
    private var last = NOTHING
    /** Just behind a start code: the next byte says what the unit is. */
    private var unitBegins = false
    private val description = ByteArray(MAX_DESCRIPTION)
    private var held = -1

    fun feed(bytes: ByteArray, from: Int, count: Int) {
        for (at in from until from + count) {
            val byte = bytes[at].toInt() and 0xFF
            if (unitBegins) {
                unitBegins = false
                if (byte and 0x1F == SPS) held = 0
            } else if (held in 0 until MAX_DESCRIPTION) {
                description[held++] = byte.toByte()
            }
            last = (last shl 8 or byte) and 0xFFFFFF
            if (last == START_CODE) { end(); unitBegins = true }
        }
    }

    fun end() {
        if (held >= 0) judge(held)
        held = -1
        last = NOTHING
        unitBegins = false
    }

    /** As `seq_parameter_set_data` in H.264 7.3.2.1.1 has it. Reading past the end throws, and ends playback. */
    private fun judge(length: Int) {
        val bits = ParsableNalUnitBitArray(description, 0, length)
        fun number() = bits.readUnsignedExpGolombCodedInt()
        val profile = bits.readBits(8)
        bits.skipBits(16)
        number()
        var chroma = 1
        if (profile in WITH_CHROMA) {
            chroma = number()
            if (chroma == 3) bits.skipBit()
            number(); number()
            bits.skipBit()
            if (bits.readBit()) repeat(if (chroma == 3) 12 else 8) { if (bits.readBit()) skipScaling(bits, if (it < 6) 16 else 64) }
        }
        number()
        when (number()) {
            0 -> number()
            1 -> {
                bits.skipBit()
                bits.readSignedExpGolombCodedInt(); bits.readSignedExpGolombCodedInt()
                val cycle = number()
                hold(cycle in 0..255, PlaybackEnd.BROKEN)
                repeat(cycle) { bits.readSignedExpGolombCodedInt() }
            }
        }
        number()
        bits.skipBit()
        val width = (number().toLong() + 1) * 16
        val units = number().toLong() + 1
        val whole = bits.readBit()
        val height = units * if (whole) 16 else 32
        if (!whole) bits.skipBit()
        // Sizes in whole blocks of 16: 1080 lines are coded as 1088. A number too large to read comes back negative.
        hold(width > 0 && height > 0, PlaybackEnd.BROKEN)
        hold(max(width, height) <= MediaLimits.LONG_SIDE && min(width, height) <= CODED_SHORT_SIDE, PlaybackEnd.PICTURE_TOO_LARGE)
        bits.skipBit()
        if (bits.readBit()) {
            val acrossEach = if (chroma == 1 || chroma == 2) 2 else 1
            val downEach = (if (chroma == 1) 2 else 1) * if (whole) 1 else 2
            val crop = LongArray(4) { number().toLong() }
            hold(crop.all { it >= 0 } && (crop[0] + crop[1]) * acrossEach < width && (crop[2] + crop[3]) * downEach < height, PlaybackEnd.BROKEN)
        }
    }

    private fun skipScaling(bits: ParsableNalUnitBitArray, size: Int) {
        var last = 8
        var next = 8
        repeat(size) {
            if (next != 0) next = (last + bits.readSignedExpGolombCodedInt() + 256) % 256
            if (next != 0) last = next
        }
    }

    private fun hold(ok: Boolean, otherwise: PlaybackEnd) { if (!ok) throw MediaRefused(otherwise) }

    private companion object {
        const val START_CODE = 1
        const val NOTHING = 0xFFFFFF
        const val SPS = 7
        /** What stands in front of the crop is far shorter, scaling lists included. */
        const val MAX_DESCRIPTION = 2_048
        const val CODED_SHORT_SIDE = 1_088
        /** The profiles whose description names a colour format. */
        val WITH_CHROMA = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138)
    }
}
