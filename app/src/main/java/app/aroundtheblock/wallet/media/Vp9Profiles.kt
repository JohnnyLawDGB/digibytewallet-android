package app.aroundtheblock.wallet.media

/** Reads coded pictures on their way to the decoder, in any pieces, and ends playback for one that is not played. */
internal interface PictureReader {
    fun feed(bytes: ByteArray, from: Int, count: Int)

    /** A sample is whole. */
    fun end()
}

/**
 * VP9 in profile 0 only, which is what phones decode: the others are 4:2:2, 4:4:4 and more than 8 bits. A file names
 * the profile once ([TrackRules]), and need not be right: every picture names it again, in its first byte.
 */
internal class Vp9Profiles : PictureReader {
    private var begins = true

    override fun feed(bytes: ByteArray, from: Int, count: Int) {
        if (!begins || count <= 0) return
        begins = false
        // Two bits that are always 10, then the profile, its low bit first. What does not begin so is the decoder's to refuse.
        val first = bytes[from].toInt() and 0xFF
        if (first shr 6 == 2 && first and 0x30 != 0) throw MediaRefused(PlaybackEnd.CANNOT_PLAY_FORMAT)
    }

    override fun end() { begins = true }
}
