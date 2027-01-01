package app.aroundtheblock.wallet.media

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.wav.WavExtractor
import app.aroundtheblock.wallet.core.media.MediaContainer
import kotlin.math.max

/**
 * A container parser between two guards. What comes out of [parser] reaches the player only through
 * [HeldOutput], and what it reads comes through [HeldInput].
 *
 * @param canSeek false when a place the file itself names must not be read as the start of a box: the checks
 *   before opening ([app.aroundtheblock.wallet.core.media.MediaFileCheck]) followed the boxes in order.
 */
@OptIn(UnstableApi::class)
internal class HeldExtractor(
    private val parser: Extractor,
    private val container: MediaContainer,
    private val buffered: () -> Int,
    private val canSeek: Boolean = true,
) : Extractor {
    private var output: HeldOutput? = null

    /** Bytes read before the first sound or picture came out. */
    private var preparing = 0L

    private fun held(input: ExtractorInput) = HeldInput(input) { bytes ->
        if (output?.begun != true) {
            preparing += bytes
            if (preparing > MediaLimits.MAX_PREPARE_BYTES) throw MediaRefused(PlaybackEnd.BROKEN)
        }
    }

    override fun sniff(input: ExtractorInput) = parser.sniff(held(input))
    override fun getSniffFailureDetails() = parser.sniffFailureDetails
    override fun init(output: ExtractorOutput) = parser.init(HeldOutput(output, container, buffered, canSeek).also { this.output = it })
    override fun read(input: ExtractorInput, seekPosition: PositionHolder) = parser.read(held(input), seekPosition)
    override fun seek(position: Long, timeUs: Long) { output?.restarted(); parser.seek(position, timeUs) }
    override fun release() = parser.release()
    override fun getUnderlyingImplementation(): Extractor = parser.underlyingImplementation

    companion object {
        /** The parsers for [container] and for nothing else. MP4 has two, for the two ways one is laid out. */
        fun of(container: MediaContainer, buffered: () -> Int): Array<Extractor> {
            fun held(parser: Extractor, canSeek: Boolean = true): Extractor = HeldExtractor(parser, container, buffered, canSeek)
            val noText = SubtitleParser.Factory.UNSUPPORTED
            return when (container) {
                MediaContainer.MP4 -> arrayOf(
                    held(Mp4Extractor(noText, Mp4Extractor.FLAG_DISABLE_ARTWORK_METADATA)),
                    held(FragmentedMp4Extractor(noText, FragmentedMp4Extractor.FLAG_DISABLE_ARTWORK_METADATA), canSeek = false),
                )
                MediaContainer.MP3 -> arrayOf(held(Mp3Extractor(Mp3Extractor.FLAG_DISABLE_ID3_METADATA or Mp3Extractor.FLAG_DISABLE_ARTWORK_METADATA)))
                MediaContainer.WAV -> arrayOf(held(WavExtractor()))
            }
        }
    }
}

/**
 * Refuses a length no honest parser asks for: a negative one, or a look far ahead, which is held in memory.
 * [onRead] hears of the bytes a parser takes for itself: samples go to the player another way, and what is skipped is not read.
 */
@OptIn(UnstableApi::class)
internal class HeldInput(input: ExtractorInput, private val onRead: (Int) -> Unit) : ForwardingExtractorInput(input) {
    private fun ahead(length: Int) {
        if (length < 0 || peekPosition - position + length > MAX_AHEAD) throw MediaRefused(PlaybackEnd.BROKEN)
    }

    override fun readFully(target: ByteArray, offset: Int, length: Int) { onRead(length); super.readFully(target, offset, length) }
    override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
        onRead(length)
        return super.readFully(target, offset, length, allowEndOfInput)
    }

    private fun forward(length: Int) { if (length < 0) throw MediaRefused(PlaybackEnd.BROKEN) }

    override fun peek(target: ByteArray, offset: Int, length: Int): Int { ahead(length); return super.peek(target, offset, length) }
    override fun peekFully(target: ByteArray, offset: Int, length: Int) { ahead(length); super.peekFully(target, offset, length) }
    override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
        ahead(length)
        return super.peekFully(target, offset, length, allowEndOfInput)
    }
    override fun advancePeekPosition(length: Int) { ahead(length); super.advancePeekPosition(length) }
    override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean): Boolean { ahead(length); return super.advancePeekPosition(length, allowEndOfInput) }
    override fun skip(length: Int): Int { forward(length); return super.skip(length) }
    override fun skipFully(length: Int) { forward(length); super.skipFully(length) }
    override fun skipFully(length: Int, allowEndOfInput: Boolean): Boolean { forward(length); return super.skipFully(length, allowEndOfInput) }

    private companion object { const val MAX_AHEAD = 1024L * 1024 }
}

/**
 * Lets sound and pictures through, each format after [TrackRules], and nothing else: no subtitle, picture or
 * tag, and none of the text a file says about itself.
 */
@OptIn(UnstableApi::class)
internal class HeldOutput(
    private val player: ExtractorOutput,
    private val container: MediaContainer,
    private val buffered: () -> Int,
    private val canSeek: Boolean,
) : ExtractorOutput {
    private val tracks = HashMap<Int, TrackOutput>()
    private var videos = 0
    private var played = 0

    /** Sound or a picture has come out. */
    var begun = false
        private set

    fun restarted() = tracks.values.forEach { (it as? Track)?.restarted() }

    override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) {
        if (tracks.size == MediaLimits.MAX_TRACKS) throw MediaRefused(PlaybackEnd.CANNOT_PLAY_FORMAT)
        if (type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_AUDIO) return@getOrPut DiscardingTrackOutput()
        if (type == C.TRACK_TYPE_VIDEO && ++videos > 1) throw MediaRefused(PlaybackEnd.CANNOT_PLAY_FORMAT)
        played++
        Track(type, player.track(id, type))
    }

    override fun endTracks() {
        if (played == 0) throw MediaRefused(PlaybackEnd.CANNOT_PLAY_FORMAT)
        player.endTracks()
    }

    override fun seekMap(seekMap: SeekMap) {
        notTooLong(seekMap.durationUs)
        player.seekMap(if (canSeek) seekMap else SeekMap.Unseekable(seekMap.durationUs))
    }

    private fun notTooLong(durationUs: Long) {
        if (durationUs != C.TIME_UNSET && durationUs > MediaLimits.MAX_PLAY_MS * 1_000) throw MediaRefused(PlaybackEnd.TOO_LONG)
    }

    private inner class Track(private val type: Int, private val queue: TrackOutput) : TrackOutput {
        /** Bytes no sample has claimed yet. */
        private var loose = 0L
        private var samples = 0L
        private var firstUs = C.TIME_UNSET
        private var lastUs = 0L
        private var mime: String? = null
        private var pictures: PictureReader? = null

        fun restarted() { loose = 0; samples = 0; firstUs = C.TIME_UNSET; pictures = pictures?.let { reader(mime) } }

        override fun durationUs(durationUs: Long) { notTooLong(durationUs); queue.durationUs(durationUs) }

        override fun format(format: Format) {
            TrackRules.refusal(container, type, format)?.let { throw MediaRefused(it) }
            mime = format.sampleMimeType
            pictures = reader(mime)
            queue.format(
                format.buildUpon().setMetadata(null).setLabel(null).setLabels(emptyList()).setLanguage(null)
                    .setChannelMask(TrackRules.speakers(format)).build()
            )
        }

        private fun reader(mime: String?): PictureReader? = when (mime) {
            MimeTypes.VIDEO_H264 -> H264Sizes()
            MimeTypes.VIDEO_VP8 -> Vp8Sizes()
            MimeTypes.VIDEO_VP9 -> Vp9Sizes()
            else -> null
        }

        /** Before any of it is read: a parser asks for the rest of a sample, of the size the file names. */
        private fun coming(length: Int) {
            if (length < 0 || loose + length > MediaLimits.MAX_SAMPLE_BYTES) throw MediaRefused(PlaybackEnd.BROKEN)
        }

        private fun arrived(bytes: Int) {
            loose += bytes
            begun = true
            if (buffered() > MediaLimits.MAX_BUFFERED_BYTES) throw MediaRefused(PlaybackEnd.LOW_MEMORY)
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            coming(length)
            val watched = pictures?.let { pictures ->
                DataReader { buffer, offset, most -> input.read(buffer, offset, most).also { if (it > 0) pictures.feed(buffer, offset, it) } }
            }
            return queue.sampleData(watched ?: input, length, allowEndOfInput, sampleDataPart).also { if (it > 0) arrived(it) }
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            coming(length)
            pictures?.feed(data.data, data.position, length)
            queue.sampleData(data, length, sampleDataPart)
            arrived(length)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            if (cryptoData != null || flags and C.BUFFER_FLAG_ENCRYPTED != 0) throw MediaRefused(PlaybackEnd.PROTECTED)
            // All that was written is this sample's or the next one's. What nobody claims would still lie in front of the decoder's next one.
            if (size < 0 || offset < 0 || size.toLong() + offset != loose) throw MediaRefused(PlaybackEnd.BROKEN)
            loose = offset.toLong()
            pictures?.end()
            if (firstUs == C.TIME_UNSET) { firstUs = timeUs; lastUs = timeUs }
            lastUs = max(lastUs, timeUs)
            // The player keeps a record of each sample and counts only their bytes. Real sound has at most 3 a millisecond.
            if (++samples > SPARE_SAMPLES + (lastUs - firstUs) / 1_000 * SAMPLES_PER_MS) throw MediaRefused(PlaybackEnd.BROKEN)
            queue.sampleMetadata(timeUs, flags, size, offset, null)
        }
    }

    private companion object {
        const val SPARE_SAMPLES = 50_000L
        const val SAMPLES_PER_MS = 4L
    }
}
