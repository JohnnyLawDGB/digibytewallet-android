package app.aroundtheblock.wallet.media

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
 *
 * A description that two readers could take in two ways is refused, so that the decoder cannot find another size in
 * it than this does: a number longer than 32 bits, a value outside what the standard allows, one that ends early, and
 * a profile that is not played, whose fields may be others.
 */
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
                if (byte and 0x1F == SPS || byte and 0x1F == SUBSET_SPS) held = 0
            } else if (held >= 0) {
                hold(held < MAX_DESCRIPTION)
                description[held++] = byte.toByte()
            }
            last = (last shl 8 or byte) and 0xFFFFFF
            if (last == START_CODE) { end(); unitBegins = true }
        }
    }

    fun end() {
        if (held >= 0) judge(Bits(held))
        held = -1
        last = NOTHING
        unitBegins = false
    }

    /** `seq_parameter_set_data` as H.264 7.3.2.1.1 has it, with the ranges of 7.4.2.1.1, as far as the sizes and the flag behind them. */
    private fun judge(bits: Bits) {
        val profile = bits.take(8)
        if (profile !in PLAYED) refuse(PlaybackEnd.CANNOT_PLAY_FORMAT)
        bits.take(16) // constraints, level
        bits.number(0..31) // id
        var chroma = 1
        if (profile == HIGH) {
            chroma = bits.number(0..3)
            val deep = bits.number(0..6) + bits.number(0..6)
            // Of these, the profile itself allows grey and 4:2:0 in 8 bits.
            if (chroma > 1 || deep > 0) refuse(PlaybackEnd.CANNOT_PLAY_FORMAT)
            bits.flag() // lossless
            if (bits.flag()) repeat(8) { if (bits.flag()) skipScaling(bits, if (it < 6) 16 else 64) }
        }
        bits.number(0..12) // log2 of the largest frame number
        when (bits.number(0..2)) { // how the order of pictures is told
            0 -> bits.number(0..12)
            1 -> {
                bits.flag()
                bits.signed(); bits.signed()
                repeat(bits.number(0..255)) { bits.signed() }
            }
        }
        bits.number(0..16) // pictures it refers to
        bits.flag()
        val width = bits.number(0..MOST_BLOCKS) * 16 + 16
        val units = bits.number(0..MOST_BLOCKS) + 1
        val whole = bits.flag()
        val height = units * if (whole) 16 else 32
        if (!whole) bits.flag()
        bits.flag()
        val crop = if (bits.flag()) List(4) { bits.number(0..MOST_BLOCKS * 16) } else listOf(0, 0, 0, 0)
        bits.flag() // whether more follows, about how it is shown
        // Sizes in whole blocks of 16: 1080 lines are coded as 1088.
        if (max(width, height) > MediaLimits.LONG_SIDE || min(width, height) > CODED_SHORT_SIDE) refuse(PlaybackEnd.PICTURE_TOO_LARGE)
        val across = if (chroma == 1) 2 else 1
        val down = across * if (whole) 1 else 2
        hold((crop[0] + crop[1]) * across < width && (crop[2] + crop[3]) * down < height)
    }

    private fun skipScaling(bits: Bits, size: Int) {
        var last = 8
        var next = 8
        repeat(size) {
            if (next != 0) next = (last + bits.signed(-128..127) + 256) % 256
            if (next != 0) last = next
        }
    }

    /** The bits of the first [length] bytes of [description], without what an encoder puts between zeros, up to the bit that ends them. */
    private inner class Bits(length: Int) {
        private val bytes = ByteArray(length)
        private val end: Int
        private var at = 0

        init {
            var size = 0
            var zeros = 0
            for (index in 0 until length) {
                val byte = description[index].toInt()
                if (zeros == 2) {
                    // Two zeros and a 0 or a 1: the unit ended. And a 3 stands only in front of 0 to 3, or last.
                    if (byte == 0 || byte == 1) break
                    hold(byte != 2)
                    if (byte == 3) {
                        hold(index + 1 == length || description[index + 1] in 0..3)
                        zeros = 0
                        continue
                    }
                }
                bytes[size++] = byte.toByte()
                zeros = if (byte == 0) zeros + 1 else 0
            }
            var bit = size * 8 - 1
            while (bit >= 0 && !bitAt(bit)) bit--
            end = bit
        }

        private fun bitAt(place: Int) = bytes[place / 8].toInt() shr (7 - place % 8) and 1 == 1

        fun flag(): Boolean { hold(at < end); return bitAt(at++) }

        fun take(count: Int): Int { var value = 0; repeat(count) { value = value shl 1 or if (flag()) 1 else 0 }; return value }

        private fun number(): Long {
            var zeros = 0
            while (!flag()) hold(++zeros <= 31)
            var value = 1L
            repeat(zeros) { value = value shl 1 or if (flag()) 1 else 0 }
            return value - 1
        }

        fun number(allowed: IntRange): Int = number().let { hold(it in allowed.first..allowed.last); it.toInt() }

        fun signed(allowed: IntRange = Int.MIN_VALUE..Int.MAX_VALUE): Int = number().let {
            val value = if (it % 2 == 0L) -(it / 2) else it / 2 + 1
            hold(value in allowed.first..allowed.last)
            value.toInt()
        }
    }

    private fun refuse(why: PlaybackEnd): Nothing = throw MediaRefused(why)
    private fun hold(ok: Boolean) { if (!ok) refuse(PlaybackEnd.BROKEN) }

    private companion object {
        const val START_CODE = 1
        const val NOTHING = 0xFFFFFF
        const val SPS = 7
        /** That of a second view or layer. It begins as the other does, and mostly with a profile that is not played. */
        const val SUBSET_SPS = 15
        /** An honest one is under a hundred bytes. */
        const val MAX_DESCRIPTION = 4_096
        const val CODED_SHORT_SIDE = 1_088
        /** Far beyond the largest level: larger is not a size. */
        const val MOST_BLOCKS = 4_095
        const val HIGH = 100
        /** Baseline, Main, Extended and High. Not High 10 and the 4:2:2 and 4:4:4 ones, which phones do not decode. */
        val PLAYED = setOf(66, 77, 88, HIGH)
    }
}
