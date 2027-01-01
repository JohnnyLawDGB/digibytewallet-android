package app.aroundtheblock.wallet.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.min

/**
 * The only thing the player can read: the bytes of [file] from [start] on. It has no way to open an address,
 * another file or a content provider, so nothing written in a file can make it. It is asked for [URI], which
 * names no file; anything else is refused.
 *
 * [letGo] closes the file at once, from any thread, and it is never opened again: the file can then be deleted
 * whatever the player is still doing.
 */
@OptIn(UnstableApi::class)
internal class OneFileSource(private val file: File, private val start: Long) : DataSource.Factory {
    private val open = HashSet<RandomAccessFile>()
    private var gone = false

    fun letGo(): Unit = synchronized(open) {
        gone = true
        open.forEach { runCatching { it.close() } }
        open.clear()
    }

    private fun openFile(): RandomAccessFile = synchronized(open) {
        if (gone) throw IOException("let go")
        // The message of a missing file is its path.
        val opened = try { RandomAccessFile(file, "r") } catch (_: IOException) { throw IOException("not there") }
        opened.also { open += it }
    }

    override fun createDataSource(): DataSource = Source()

    private inner class Source : DataSource {
        private var input: RandomAccessFile? = null
        private var left = 0L

        override fun open(dataSpec: DataSpec): Long {
            if (dataSpec.uri != URI) throw IOException("not the file")
            val opened = openFile()
            input = opened
            val available = opened.length() - start - dataSpec.position
            if (dataSpec.position < 0 || available < 0) throw EOFException()
            opened.seek(start + dataSpec.position)
            left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else min(dataSpec.length, available)
            return left
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (left == 0L) return C.RESULT_END_OF_INPUT
            val from = input ?: throw IOException("not open")
            val read = from.read(buffer, offset, min(left, length.toLong()).toInt())
            if (read < 0) throw EOFException()
            left -= read
            return read
        }

        override fun close() {
            val closing = input ?: return
            input = null
            synchronized(open) { open -= closing }
            closing.close()
        }

        override fun getUri(): Uri? = if (input != null) URI else null
        override fun addTransferListener(transferListener: TransferListener) = Unit
    }

    companion object {
        val URI: Uri = Uri.parse("asset-media:file")
    }
}
