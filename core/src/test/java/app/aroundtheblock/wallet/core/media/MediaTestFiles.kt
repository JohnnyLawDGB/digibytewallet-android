package app.aroundtheblock.wallet.core.media

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import kotlin.concurrent.thread

/** Small media files, good and hostile, built byte by byte. */
internal object MediaTestFiles {
    fun u32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    fun u64(v: Long) = u32(v ushr 32) + u32(v and 0xFFFFFFFFL)
    fun cat(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> parts.forEach(o::write) }.toByteArray()
    private fun ascii(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    fun box(type: String, vararg body: ByteArray) = cat(*body).let { cat(u32(it.size + 8L), ascii(type), it) }
    /** A box that says it is [declared] bytes long and holds [body]. */
    fun lying(type: String, declared: Long, vararg body: ByteArray) = cat(u32(declared), ascii(type), *body)
    /** A table box: version 0, [count] entries said, [entries] held. */
    fun table(type: String, count: Long, vararg entries: ByteArray) = box(type, u32(0), u32(count), *entries)

    fun ftyp(brand: String = "isom") = box("ftyp", ascii(brand), u32(0), ascii("isom"))
    val mdat = box("mdat", ByteArray(64))
    fun stbl(vararg inside: ByteArray) = box("stbl", *inside)
    fun trak(vararg inside: ByteArray) = box("trak", box("mdia", box("minf", *inside)))
    fun stsz(size: Long, count: Long, vararg sizes: ByteArray) = box("stsz", u32(0), u32(size), u32(count), *sizes)
    fun mp4(vararg moov: ByteArray) = cat(ftyp(), box("moov", *moov), mdat)
    fun audioEntry(vararg inside: ByteArray, type: String = "mp4a") = table("stsd", 1, box(type, ByteArray(28), *inside))
    fun videoEntry(vararg inside: ByteArray, type: String = "avc1") = table("stsd", 1, box(type, ByteArray(78), *inside))
    /** An `esds` whose decoder setup says it is [setup] bytes (under 2^28) and holds [held], behind an [address] of that length. */
    fun esds(setup: Int, held: Int = 5, address: Int? = null, format: Int = 0x40) = box("esds", u32(0),
        byteArrayOf(3, 25, 0, 1, if (address == null) 0 else 0x40), address?.let { byteArrayOf(it.toByte()) + ByteArray(it) } ?: ByteArray(0),
        byteArrayOf(4, 17, format.toByte()), ByteArray(12),
        byteArrayOf(5, (setup shr 21 or 0x80).toByte(), (setup shr 14 or 0x80).toByte(), (setup shr 7 or 0x80).toByte(), (setup and 0x7F).toByte()),
        ByteArray(held))

    val good: ByteArray get() = mp4(trak(stbl(audioEntry(esds(5)), table("stts", 1, ByteArray(8)), stsz(0, 2, u32(10), u32(20)))))

    /** An ID3v2.3 header that says its tag is [length] bytes, then [held] bytes. */
    fun id3(length: Int, held: Int) = cat(ascii("ID3"), byteArrayOf(3, 0, 0,
        (length shr 21 and 0x7F).toByte(), (length shr 14 and 0x7F).toByte(), (length shr 7 and 0x7F).toByte(), (length and 0x7F).toByte()), ByteArray(held))

    fun le32(v: Long) = u32(v).reversedArray()
    /** The first frame of `bare.mp3`, twice: 32 kbit/s at 48 kHz, layer III. */
    val frames: ByteArray get() = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x14, 0xC4.toByte()).let { cat(it, ByteArray(92), it, ByteArray(92)) }

    /** A WAV of [chunks] behind the form type. */
    fun wav(vararg chunks: ByteArray) = cat(*chunks).let { cat(ascii("RIFF"), le32(it.size + 4L), ascii("WAVE"), it) }
    /** A RIFF chunk that says it is [declared] bytes and holds [body]. */
    fun chunk(name: String, declared: Long, vararg body: ByteArray) = cat(ascii(name), le32(declared), *body)
    /** 16 bytes of format: mono, 8 kHz, 16 bit, of [kind]. */
    fun waveFormat(kind: Int) = cat(byteArrayOf(kind.toByte(), (kind shr 8).toByte(), 1, 0), le32(8_000), le32(16_000), byteArrayOf(2, 0, 16, 0))

    /** [count] numbers of four bytes. */
    fun numbers(count: Int, each: (Int) -> Long): ByteArray = java.nio.ByteBuffer.allocate(4 * count).also { b -> repeat(count) { b.putInt(each(it).toInt()) } }.array()

    /**
     * A whole track, as a parser needs it: [samples] of 20 ms, each in a chunk of its own at [offset]. Every edit in
     * [edits] shows the track from that sample on; -1 is an empty edit, which delays.
     */
    fun track(
        id: Long, handler: String, entry: ByteArray, samples: Int, sizes: ByteArray, offset: (Int) -> Long = { 40 },
        edits: List<Long> = emptyList(), vararg extra: ByteArray, extraTable: ByteArray = ByteArray(0),
    ): ByteArray = box("trak", box("tkhd", u32(0), u32(0), u32(0), u32(id), ByteArray(68)), *extra,
        if (edits.isEmpty()) ByteArray(0) else box("edts", table("elst", edits.size.toLong(),
            *edits.map { cat(u32(samples * 20L), u32(if (it < 0) it else it * 20), u32(0x10000)) }.toTypedArray())),
        box("mdia", box("mdhd", u32(0), u32(0), u32(0), u32(1_000), u32(samples * 20L), u32(0)), box("hdlr", u32(0), u32(0), ascii(handler), ByteArray(13)),
            box("minf", stbl(entry, table("stts", 1, u32(samples.toLong()), u32(20)), table("stsc", 1, u32(1), u32(1), u32(1)),
                table("stco", samples.toLong(), numbers(samples, offset)), sizes, extraTable))))

    fun mvhd(scale: Long, length: Long) = box("mvhd", ByteArray(12), u32(scale), u32(length), ByteArray(80))
    /** A whole movie of [tracks] that holds [media] bytes behind its header. */
    fun movie(vararg tracks: ByteArray, brand: ByteArray = ftyp(), media: Int = 64) = cat(brand, box("moov", mvhd(1_000, 0), *tracks), box("mdat", ByteArray(media)))

    fun repeated(times: Int, part: ByteArray) = ByteArrayOutputStream().also { o -> repeat(times) { o.write(part) } }.toByteArray()

    /** A CID for [content]: a CIDv0 when [codec] is null, else a CIDv1 in multibase [base] naming hash function [function]. */
    fun cid(content: ByteArray, codec: Int? = null, base: Char = 'b', function: Int = 0x12, cut: Int = 0): String {
        val digest = MessageDigest.getInstance(if (function == 0x13) "SHA-512" else "SHA-256").digest(content).let { it.copyOf(it.size - cut) }
        val multihash = byteArrayOf(function.toByte(), digest.size.toByte()) + digest
        if (codec == null) return base58(multihash)
        val bytes = byteArrayOf(1, codec.toByte()) + multihash
        return when (base) {
            'b' -> "b" + base32(bytes)
            'z' -> "z" + base58(bytes)
            else -> "f" + bytes.joinToString("") { "%02x".format(it) }
        }
    }

    private fun base58(input: ByteArray): String {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var num = BigInteger(1, input)
        val sb = StringBuilder()
        while (num.signum() > 0) { val (q, r) = num.divideAndRemainder(BigInteger.valueOf(58)); sb.append(alphabet[r.toInt()]); num = q }
        input.takeWhile { it == 0.toByte() }.forEach { _ -> sb.append('1') }
        return sb.reverse().toString()
    }

    private fun base32(input: ByteArray): String {
        val bits = input.joinToString("") { (it.toInt() and 0xFF).toString(2).padStart(8, '0') }
        return bits.chunked(5).joinToString("") { "abcdefghijklmnopqrstuvwxyz234567"[it.padEnd(5, '0').toInt(2)].toString() }
    }
}

/** A plain HTTP/1.1 server on loopback. [answer] writes the whole answer; [log] is every request line it read. */
internal class MediaServer(private val answer: MediaServer.(method: String, out: OutputStream) -> Unit) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val open: MutableSet<Socket> = Collections.synchronizedSet(HashSet())
    val port get() = socket.localPort
    val gateway get() = "http://127.0.0.1:$port/api/ipfs/{cid}"
    val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    val headers: MutableList<String> = Collections.synchronizedList(ArrayList())
    val methods get() = log.toList().map { it.substringBefore(' ') }

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val s = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { s.use(::serve) } }
            }
        }
    }

    private fun serve(s: Socket) {
        open += s
        serve(s.getInputStream(), s.getOutputStream())
    }

    fun serve(input: InputStream, out: OutputStream) {
        while (true) {
            val line = line(input) ?: return
            log += line
            while (true) { val h = line(input) ?: return; if (h.isEmpty()) break; headers += h }
            answer(line.substringBefore(' '), out)
            out.flush()
        }
    }

    private fun line(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    override fun close() { socket.close(); open.toList().forEach { runCatching { it.close() } } }
}

internal fun OutputStream.head(status: String, vararg headers: String) =
    write(("HTTP/1.1 $status\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n").toByteArray())

/** Every file and directory below [this], by name. */
internal fun File.everything(): List<String> = walkTopDown().filter { it != this }.map { it.relativeTo(this).path }.sorted().toList()
