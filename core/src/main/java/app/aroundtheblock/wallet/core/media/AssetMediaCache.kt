package app.aroundtheblock.wallet.core.media

import android.content.Context
import app.aroundtheblock.wallet.core.ipfs.CidVerifier
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.EntryState
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The media files this process downloaded for one wallet: `asset_media<suffix>` in cacheDir, a finished
 * file as `<cid>.media` and one on its way as `<cid>.part`.
 *
 * A file is used again only by the process that fetched it. What it held is remembered in memory, and every
 * [open] hashes the file again: against the CID when the CID is the file's hash, else against what this
 * process received. A file this process did not fetch is never opened, whatever its name.
 */
internal class AssetMediaCache(
    private val cacheDir: File,
    private val scope: WalletScope,
    /** False when this process runs another wallet, or this one is being removed. */
    private val inUse: () -> Boolean = { true },
    private val freeBytes: () -> Long = { cacheDir.usableSpace },
    private val verifier: CidVerifier = CidVerifier(),
) {
    constructor(context: Context, scope: WalletScope) : this(
        context.cacheDir,
        scope,
        inUse = {
            ActiveWallet.scope(context) == scope &&
                ActiveWallet.registry(context).find(scope.walletId)?.state != EntryState.REMOVING
        },
    )

    /** What a kept file was when it arrived. */
    private class Kept(val size: Long, val sha256: ByteArray) {
        /** The last time it was opened, reading it failed. */
        var readFailed = false
    }

    /** Least recently opened first. */
    private val kept = LinkedHashMap<String, Kept>(16, 0.75f, true)

    private val dir = File(cacheDir, WalletStores.cacheDirName("asset_media", scope))
    private fun media(cid: String) = File(dir, "$cid.media")
    private fun part(cid: String) = File(dir, "$cid.part")

    /** The disk can take [bytes] more and still leave [FREE_FLOOR] for the wallet's own saves. */
    fun hasSpaceFor(bytes: Long): Boolean = freeBytes() >= bytes + FREE_FLOOR

    /** Whether a file could be kept now: the store is not closed, and this process runs its wallet. */
    fun isOpen(): Boolean = AssetMediaStores.ifOpen(scope) { inUse() } == true

    /** The empty `.part` file for [cid], with room made for [bytes]; null when this wallet's store is closed. */
    fun begin(cid: String, bytes: Long): File? = writable {
        makeRoomFor(bytes)
        part(cid).takeIf { it.delete(); it.createNewFile() }
    }

    /** Gives the finished `.part` of [cid] its final name; null when the store is closed or [stopped]. */
    fun accept(cid: String, size: Long, sha256: ByteArray, stopped: () -> Boolean): File? = writable {
        if (stopped() || !part(cid).renameTo(media(cid))) return@writable null
        kept[cid] = Kept(size, sha256)
        media(cid)
    }

    fun discard(cid: String) { part(cid).delete() }

    /**
     * The kept file of [cid] when it is still what was downloaded. One that is shown not to be is deleted, and that
     * is null. Null too, soon after [stopped] says so, and then nothing was decided about the file. A read that fails
     * and a memory that is short are thrown, and leave the file where it is; but one whose read fails twice running
     * is deleted, so that a new download can take its place.
     */
    @Synchronized
    fun open(cid: String, stopped: () -> Boolean = { false }): Pair<File, MediaFile>? {
        val known = kept[cid] ?: return null
        val file = media(cid)
        val media = try {
            (if (file.length() == known.size && unchanged(cid, file, known, stopped)) MediaFileCheck.read(file, stopped) as? MediaFile else null)
                .also { known.readFailed = false }
        } catch (e: IOException) {
            if (!stopped() && !known.readFailed) {
                known.readFailed = true
                throw e
            }
            null
        }
        if (media == null && stopped()) return null
        if (media == null) {
            file.delete()
            kept -= cid
        }
        return media?.let { file to it }
    }

    private fun unchanged(cid: String, file: File, known: Kept, stopped: () -> Boolean): Boolean {
        val byFileId = MediaCheck.of(cid, verifier) == MediaCheck.BY_FILE_ID
        val digest = (if (byFileId) verifier.newDigest(cid) else MessageDigest.getInstance("SHA-256")) ?: return false
        file.inputStream().use { input ->
            val buffer = ByteArray(8_192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (stopped()) return false
                digest.update(buffer, 0, n)
            }
        }
        val now = digest.digest()
        return if (byFileId) verifier.matches(cid, now) else MessageDigest.isEqual(now, known.sha256)
    }

    /** The ONE place the directory is made, and the only way to a write in it. */
    private fun <T : Any> writable(write: () -> T?): T? = synchronized(this) {
        AssetMediaStores.emptyAtStart(cacheDir)
        AssetMediaStores.ifOpen(scope) { if (inUse() && (dir.isDirectory || dir.mkdirs())) write() else null }
    }

    /** Files this process does not know go first, then the ones longest unopened, until [bytes] more fit [MAX_KEPT]. */
    private fun makeRoomFor(bytes: Long) {
        dir.listFiles()?.filter { it.name.removeSuffix(".media") !in kept }?.forEach { it.delete() }
        val oldest = kept.entries.iterator()
        var held = kept.values.sumOf { it.size }
        while (held + bytes > MAX_KEPT && oldest.hasNext()) {
            val (cid, file) = oldest.next()
            media(cid).delete()
            held -= file.size
            oldest.remove()
        }
    }

    companion object {
        /** The most media kept, for all wallets: only the running one's directory can hold any. */
        const val MAX_KEPT = 96L * 1024 * 1024

        /** Left free on the partition the wallet saves its blocks, history and database on. */
        const val FREE_FLOOR = 256L * 1024 * 1024
    }
}
