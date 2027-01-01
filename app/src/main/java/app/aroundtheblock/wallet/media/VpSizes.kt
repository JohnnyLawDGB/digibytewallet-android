package app.aroundtheblock.wallet.media

/** Reads coded pictures on their way to the decoder, in any pieces, and ends playback for one that is not played. */
internal interface PictureReader {
    fun feed(bytes: ByteArray, from: Int, count: Int)

    /** A sample is whole. */
    fun end()
}

/**
 * VP8 and VP9 have no setup that says how large the pictures are: each picture that does not take its size from
 * another says it, in its first ten bytes. They are read before the decoder has them. It tells a size only once there
 * is somewhere to show the picture, and a card that is scrolled away is nowhere.
 *
 * Of each sample the first picture is read. VP8 has no more than one. VP9 can pack hidden ones with the one that is
 * shown, and those behind the first are not looked for.
 */
internal abstract class VpSizes : PictureReader {
    private val first = ByteArray(FIRST)
    private var held = 0

    override fun feed(bytes: ByteArray, from: Int, count: Int) {
        if (held == FIRST || count <= 0) return
        val taken = minOf(count, FIRST - held)
        System.arraycopy(bytes, from, first, held, taken)
        held += taken
        if (held == FIRST) judge(Bits(FIRST))
    }

    override fun end() {
        if (held in 1 until FIRST) judge(Bits(held))
        held = 0
    }

    protected abstract fun judge(bits: Bits)

    protected fun size(width: Int, height: Int) {
        hold(width > 0 && height > 0)
        if (!MediaLimits.fits(width, height)) throw MediaRefused(PlaybackEnd.PICTURE_TOO_LARGE)
    }

    /** What cannot be read could be another size to the decoder. */
    protected fun hold(ok: Boolean) { if (!ok) throw MediaRefused(PlaybackEnd.BROKEN) }

    protected inner class Bits(private val length: Int) {
        private var at = 0
        fun flag() = take(1) == 1
        fun take(count: Int): Int {
            hold(at + count <= length * 8)
            var value = 0
            repeat(count) { value = value shl 1 or (first[at / 8].toInt() shr (7 - at % 8) and 1); at++ }
            return value
        }
    }

    private companion object { const val FIRST = 10 }
}

/** RFC 6386, 9.1. */
internal class Vp8Sizes : VpSizes() {
    override fun judge(bits: Bits) {
        bits.take(7)
        if (bits.flag()) return // built from others
        bits.take(16)
        hold(bits.take(24) == 0x9D012A)
        size(side(bits), side(bits))
    }

    /** The low byte first, and how it is to be scaled on top. */
    private fun side(bits: Bits): Int = bits.take(8) or (bits.take(8) and 0x3F shl 8)
}

/**
 * The VP9 bitstream specification, 6.2, as far as the size. Profile 0 only, which is what phones decode: the others are
 * 4:2:2, 4:4:4 and more than 8 bits. The file says the profile too ([TrackRules]), and need not be right.
 */
internal class Vp9Sizes : VpSizes() {
    override fun judge(bits: Bits) {
        hold(bits.take(2) == 2)
        if (bits.take(2) != 0) throw MediaRefused(PlaybackEnd.CANNOT_PLAY_FORMAT)
        if (bits.flag()) return // one of before, shown again
        val key = !bits.flag()
        val shown = bits.flag()
        val resilient = bits.flag()
        if (key) {
            hold(bits.take(24) == SYNC)
            if (bits.take(3) == RGB) throw MediaRefused(PlaybackEnd.CANNOT_PLAY_FORMAT)
            bits.flag() // the range of its colours
        } else {
            val whole = !shown && bits.flag()
            if (!resilient) bits.take(2)
            if (whole) hold(bits.take(24) == SYNC)
            bits.take(8) // which of the kept pictures it replaces
            if (!whole) {
                bits.take(12) // the three it is built from
                repeat(3) { if (bits.flag()) return } // as large as one of them
            }
        }
        size(bits.take(16) + 1, bits.take(16) + 1)
    }

    private companion object {
        const val SYNC = 0x498342
        const val RGB = 7
    }
}
