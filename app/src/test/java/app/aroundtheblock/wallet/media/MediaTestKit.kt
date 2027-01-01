package app.aroundtheblock.wallet.media

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.EOFException
import java.io.File

/** The real media files, core's and this module's. */
internal fun mediaFile(name: String): File =
    listOf(File("src/test/resources/media", name), File("../core/src/test/resources/media", name)).first { it.isFile }

internal fun mediaBytes(name: String): ByteArray = mediaFile(name).readBytes()

/** Bytes this thread has allocated so far, garbage included. By name: the Android class path has no java.lang.management. */
internal fun allocated(): Long = perThread.invoke(threads, Thread.currentThread().id) as Long
private val threads = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
private val perThread = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)

internal fun cat(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { all, part -> all + part }

/** What a parser handed over, with the sample bytes counted and dropped. */
internal class Received : ExtractorOutput {
    class Track(val type: Int) : TrackOutput {
        val formats = ArrayList<Format>()
        var samples = 0
        var bytes = 0L
        private val sink = ByteArray(8_192)
        override fun format(format: Format) { formats += format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val read = input.read(sink, 0, minOf(length, sink.size))
            if (read == C.RESULT_END_OF_INPUT) { if (allowEndOfInput) return read else throw EOFException() }
            bytes += read
            return read
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { data.skipBytes(length); bytes += length }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { samples++ }
    }

    val tracks = LinkedHashMap<Int, Track>()
    var seekMap: SeekMap? = null
    override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { Track(type) }
    override fun endTracks() = Unit
    override fun seekMap(seekMap: SeekMap) { this.seekMap = seekMap }
}

/** Runs [parsers] over [source] the way the player's loader does: to the end, then again from places the file's own index names. */
internal fun parse(parsers: Array<Extractor>, source: DataSource.Factory, out: Received = Received()): Received =
    out.also { Parsing(parsers, source, it).run { if (start()) for (part in 0..4) moveTo(part / 4.0) } }

/** [parse], but going to 48 places, back and forth, and to the end from each. What each one made this thread allocate. */
internal fun moveAbout(parsers: Array<Extractor>, source: DataSource.Factory, out: Received): List<Long> = Parsing(parsers, source, out).run {
    // A parser may give up on what it finds. What counts is what it allocated by then, and that it ended.
    runCatching { start() }
    (0 until 48).mapNotNull { step ->
        val before = allocated()
        val moved = runCatching { moveTo((step * 29 % 48) / 47.0) }.getOrDefault(true)
        if (moved) allocated() - before else null
    }
}

private class Parsing(private val parsers: Array<Extractor>, private val source: DataSource.Factory, private val out: Received) {
    private lateinit var parser: Extractor

    private fun <T> at(position: Long, use: (DefaultExtractorInput) -> T): T {
        val data = source.createDataSource()
        val length = data.open(DataSpec.Builder().setUri(OneFileSource.URI).setPosition(position).build())
        try { return use(DefaultExtractorInput(data, position, position + length)) } finally { data.close() }
    }

    private fun run(from: Long) {
        val holder = PositionHolder().apply { position = from }
        var turns = 0
        var result = Extractor.RESULT_SEEK
        while (result == Extractor.RESULT_SEEK && turns++ < 1_000) {
            result = at(holder.position) { input ->
                var r = Extractor.RESULT_CONTINUE
                while (r == Extractor.RESULT_CONTINUE) r = parser.read(input, holder)
                r
            }
        }
    }

    /** From the front to the end. False when no parser takes the file. */
    fun start(): Boolean {
        parser = if (parsers.size == 1) parsers[0] else parsers.firstOrNull { p -> at(0) { runCatching { p.sniff(it) }.getOrDefault(false) } } ?: return false
        parser.init(out)
        run(0)
        return true
    }

    /** From [part] of the file's length on, to the end. False when the file cannot be moved in. */
    fun moveTo(part: Double): Boolean {
        val map = out.seekMap ?: return false
        if (!map.isSeekable || map.durationUs == C.TIME_UNSET) return false
        val timeUs = (map.durationUs * part).toLong()
        val point = map.getSeekPoints(timeUs).first
        parser.seek(point.position, timeUs)
        run(point.position)
        return true
    }
}
