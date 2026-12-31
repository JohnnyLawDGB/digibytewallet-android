package app.aroundtheblock.wallet.core.media

import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Whether this process may keep media files for a wallet, and the one way such directories are deleted.
 *
 * An erase [close]s a wallet's store before it deletes: from then until the process ends no directory is
 * made and no file gets its final name for that wallet, whatever a download was doing ([ifOpen]). A file
 * that was open at the time is deleted under its writer and gone when the writer lets go of it.
 */
object AssetMediaStores {
    /** Something that writes media files of one wallet: stopped, and waited for, before they are erased. */
    internal interface Writer {
        val walletId: String
        fun stopAndWait()
    }

    private val lock = Any()
    private val closed = HashSet<String>()
    private var allClosed = false
    private var emptiedAtStart = false
    private val writers = CopyOnWriteArraySet<Writer>()

    internal fun register(writer: Writer) { writers += writer }

    /** Runs [block] while [scope]'s store cannot be closed, or answers null: it is closed, or a wipe has begun. */
    internal fun <T : Any> ifOpen(scope: WalletScope, block: () -> T?): T? = synchronized(lock) {
        if (allClosed || scope.walletId in closed || WipeGuard.wiping) null else block()
    }

    /** No media is kept for [walletId] any more in this process. Returns once its writer has stopped, within a bound. */
    fun close(walletId: String) {
        synchronized(lock) { closed += walletId }
        writers.filter { it.walletId == walletId }.forEach { it.stopAndWait() }
    }

    /** [close] for every wallet. */
    fun closeAll() {
        synchronized(lock) { allClosed = true }
        writers.forEach { it.stopAndWait() }
    }

    /**
     * Files live as long as the process that fetched them (owner, 2026-12-31): what an earlier one left is
     * deleted, once, before this one writes any. Called at process start, and again by the first writer.
     */
    fun emptyAtStart(cacheDir: File): Unit = synchronized(lock) {
        if (!emptiedAtStart) {
            emptiedAtStart = true
            emptyAll(cacheDir)
        }
    }

    /** Deletes every wallet's media directory in [cacheDir]. True when none is left, looked for again. */
    internal fun emptyAll(cacheDir: File): Boolean {
        fun present(): List<File>? =
            if (!cacheDir.exists()) emptyList() else cacheDir.listFiles()?.filter { WalletStores.isWalletCacheDir(it.name) }
        present()?.forEach(::delete)
        return present()?.isEmpty() ?: false
    }

    /**
     * Deletes [dir] and the plain files in it. Nothing else belongs there: anything else is not followed and
     * not deleted, and then the directory is still there. True when it is gone.
     */
    internal fun delete(dir: File): Boolean {
        if (Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            dir.listFiles()?.filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }?.forEach { it.delete() }
        }
        dir.delete()
        return !isThere(dir)
    }

    /** A link that leads nowhere is there too. */
    internal fun isThere(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** A new process holds nothing from the one before; tests model a launch with this. */
    internal fun resetForTest() = synchronized(lock) {
        closed.clear(); writers.clear()
        allClosed = false; emptiedAtStart = false
    }
}
