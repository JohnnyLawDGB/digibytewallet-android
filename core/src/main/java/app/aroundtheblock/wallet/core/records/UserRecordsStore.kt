package app.aroundtheblock.wallet.core.records

import android.content.Context
import android.util.Log
import app.aroundtheblock.wallet.core.WalletTxPersister
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.security.KeystorePinStoreCipher
import app.aroundtheblock.wallet.core.sync.DurableFile
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.SecretKey

/** Seals and opens a `user_records` file's contents. Production is [KeystoreUserRecordsCipher]; tests use a software key. */
internal interface UserRecordsCipher {
    /**
     * [mayCreateKey] is asked when there is no key, just before one is made. It answers true only when there is no
     * file: with one on disk, a key that is not there now must fail the write. A new key under the same alias would
     * make the file already there unreadable for good.
     */
    fun seal(plain: ByteArray, aad: ByteArray, mayCreateKey: () -> Boolean): ByteArray

    /** Throws when [sealed] is not what [seal] made under this key with this [aad], or the key is gone. */
    fun open(sealed: ByteArray, aad: ByteArray): ByteArray

    /** Deletes the key: for one a save made while a wipe ran. */
    fun deleteKey()
}

/** AES-256-GCM under one Keystore key ([WalletStores.userRecordsAlias]), sealed as the PIN store's file is. */
internal class KeystoreUserRecordsCipher(private val alias: String) : UserRecordsCipher {
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun existingKey(): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

    override fun deleteKey() = keyStore().deleteEntry(alias)

    override fun seal(plain: ByteArray, aad: ByteArray, mayCreateKey: () -> Boolean): ByteArray {
        val key = existingKey()
            ?: if (mayCreateKey()) KeystorePinStoreCipher.createKey(alias) else throw GeneralSecurityException("the records key is not there")
        return KeystorePinStoreCipher.sealWith(key, plain, aad)
    }

    override fun open(sealed: ByteArray, aad: ByteArray): ByteArray =
        KeystorePinStoreCipher.openWith(existingKey() ?: throw GeneralSecurityException("the records key is not there"), sealed, aad)
}

/**
 * What the user wrote for one wallet on one network ([UserRecords]): `user_records<suffix>.bin` in `filesDir`,
 * the only copy there is. Design: `docs/superpowers/specs/2026-12-31-address-book-notes-export-design.md`.
 *
 * Layout: "DGBR", a version byte, the owner's v2 fingerprint (32 bytes), then the sealed [UserRecordsCodec] bytes. The
 * header is in the clear, and authenticated with the rest, so that whose file it is can be told without the key.
 * It must stay readable in every later version of the format.
 *
 *  - [read] never writes and never deletes. A file that is there and cannot be read (another version, a bad tag,
 *    no key, a Keystore fault, another wallet's) is [Read.Unavailable]: it is left as it is and nothing is saved.
 *  - A change reads the file first and replaces it whole through [DurableFile.write], under the wallet's save lock,
 *    and not once a wipe has begun ([WipeGuard]). When it did not land the file is as it was.
 *  - Only a create, a restore of another phrase, an unlock that finds another wallet's file, a removal and the wipe
 *    delete it. The rebuilds and the crash-loop breaker keep it.
 */
class UserRecordsStore internal constructor(
    private val file: File,
    private val cipher: UserRecordsCipher,
    /** The loaded wallet's v2 fingerprint, or null when it cannot be read now. */
    private val owner: () -> String?,
    private val scope: WalletScope,
    /** What kind of address a contact's is, or null when Send would not take it ([ContactAddress.kindOf]). */
    private val kindOf: (String) -> Contact.Kind? = ContactAddress::kindOf,
) {
    constructor(context: Context, scope: WalletScope) : this(
        file(context, scope),
        KeystoreUserRecordsCipher(WalletStores.userRecordsAlias(scope)),
        {
            context.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE)
                .getString("seed_fingerprint_v2", null)
        },
        scope,
    )

    sealed interface Read {
        data class Known(val records: UserRecords) : Read

        /** Whose the file is, or what it holds, cannot be told now. Nothing is shown and nothing can be saved. */
        data object Unavailable : Read
    }

    enum class Save {
        SAVED,
        /** The bound on how many there may be is reached. Nothing changed. */
        FULL,
        /** The file cannot be read now, so it is not written over. Nothing changed. */
        UNAVAILABLE,
        /** The address is not one Send takes on this network. Nothing changed. */
        INVALID_ADDRESS,
        /** The name reads as an address ([ContactAddress.readsAsAddress]). Nothing changed. */
        NAME_IS_ADDRESS,
        /** Another contact has this address already. Nothing changed. */
        ADDRESS_TAKEN,
        /** The write did not land, the contact to change is not there, or a wipe has begun. Nothing changed. */
        FAILED,
    }

    private val tmp = File(file.path + ".tmp")

    fun read(): Read = locked { readFile() }

    /** Sets the note of the payment [txid]; a [text] with nothing left in it removes the note. */
    fun setNote(txid: String, text: String): Save {
        if (!UserRecords.isTxid(txid)) return Save.FAILED
        val note = UserRecords.cleanNote(text)
        return change { now ->
            when {
                note.isEmpty() -> now.copy(notes = now.notes - txid)
                txid !in now.notes && now.notes.size >= UserRecords.MAX_NOTES -> null
                else -> now.copy(notes = now.notes + (txid to note))
            }
        }
    }

    /**
     * Saves [name] for [address], in place of [was] when a contact is changed. The address is checked here, whatever
     * screen it came from, and a contact that has it already is never replaced: that would be a silent overwrite.
     */
    fun saveContact(address: String, name: String, was: Contact? = null): Save {
        val kind = kindOf(address) ?: return Save.INVALID_ADDRESS
        val contact = Contact(kind, ContactAddress.canonical(address), UserRecords.cleanName(name))
        if (contact.name.isEmpty()) return Save.FAILED
        if (ContactAddress.readsAsAddress(contact.name, kindOf)) return Save.NAME_IS_ADDRESS
        var refused = Save.FULL
        val did = change { now ->
            val at = now.contacts.indexOf(was)
            when {
                was != null && at < 0 -> { refused = Save.FAILED; null }
                now.contacts.any { it.address == contact.address && it != was } -> { refused = Save.ADDRESS_TAKEN; null }
                was != null -> now.copy(contacts = now.contacts.toMutableList().also { it[at] = contact })
                now.contacts.size >= UserRecords.MAX_CONTACTS -> null
                else -> now.copy(contacts = now.contacts + contact)
            }
        }
        return if (did == Save.FULL) refused else did
    }

    /** Removes [contact]; one that is not there is as removed as it can be. */
    fun deleteContact(contact: Contact): Save = change { it.copy(contacts = it.contacts - contact) }

    /** [edit] answers the records to store, or null when a bound refuses them. */
    internal fun change(edit: (UserRecords) -> UserRecords?): Save = locked {
        // True from the moment a wipe begins, also after it has ended.
        val wiped = WipeGuard.stopSince()
        if (wiped()) return@locked Save.FAILED
        val now = (readFile() as? Read.Known)?.records ?: return@locked Save.UNAVAILABLE
        val next = edit(now) ?: return@locked Save.FULL
        val header = ownerBytes()?.let(::headerOf) ?: return@locked Save.UNAVAILABLE
        when {
            next == now -> Save.SAVED
            next.isEmpty -> if (deleteFile()) Save.SAVED else Save.FAILED
            else -> if (write(next, header, wiped)) Save.SAVED else Save.FAILED
        }
    }

    /**
     * A wipe waits for this wallet's lock, but not without end: one that went on while a first save was stalled has
     * looked for the key and found none. So no key is made once [wiped], and one that was made here goes again, with
     * what was written under it.
     */
    private fun write(records: UserRecords, header: ByteArray, wiped: () -> Boolean): Boolean {
        var keyMade = false
        val mayCreateKey = { (!file.exists() && !wiped()).also { if (it) keyMade = true } }
        val landed = (1..WRITE_ATTEMPTS).any { !wiped() && writeOnce(records, header, mayCreateKey, wiped) }
        if (!keyMade || !wiped()) return landed
        deleteFile()
        try {
            cipher.deleteKey()
        } catch (t: Throwable) {
            Log.w(TAG, "a key made while a wipe ran was not deleted (${t.javaClass.simpleName})")
        }
        return false
    }

    private fun writeOnce(records: UserRecords, header: ByteArray, mayCreateKey: () -> Boolean, wiped: () -> Boolean): Boolean = try {
        val sealed = cipher.seal(UserRecordsCodec.encode(records), header, mayCreateKey)
        // Asked again: sealing can take longer than a wipe waits for this lock.
        !wiped() && DurableFile.write(file, tmp, header + sealed)
    } catch (t: Throwable) {
        Log.w(TAG, "write not landed (${t.javaClass.simpleName})")
        false
    }

    /** Deletes the file and its `.tmp`, whoever they belong to. True when neither is on the device. */
    fun delete(): Boolean = locked { deleteFile() }

    /**
     * The wallet stored here now is [identity]: a file that names another wallet is deleted, unread. One that names
     * nobody (a damaged header) goes only when the caller knows the wallet is a new one here ([replaced]). True when
     * no file of another wallet is left.
     */
    fun deleteUnlessOf(identity: String, replaced: Boolean): Boolean = locked {
        when (val whose = ownerOnDisk()) {
            Whose.Nobody -> true
            Whose.Unknown -> !replaced || deleteFile()
            is Whose.Of -> whose.identity == identity || deleteFile()
        }
    }

    private sealed interface Whose {
        data object Nobody : Whose
        data object Unknown : Whose
        class Of(val identity: String) : Whose
    }

    /** From the header alone. A `.tmp` with no file beside it was never the store's: the next write replaces it. */
    private fun ownerOnDisk(): Whose {
        if (!file.exists()) return if (tmp.exists()) Whose.Unknown else Whose.Nobody
        val head = try {
            file.inputStream().use { input ->
                val bytes = ByteArray(HEADER_BYTES)
                var at = 0
                while (at < bytes.size) { val n = input.read(bytes, at, bytes.size - at); if (n < 0) break; at += n }
                bytes.takeIf { at == bytes.size }
            }
        } catch (t: Throwable) {
            null
        }
        if (head == null || !MAGIC.indices.all { head[it] == MAGIC[it] }) return Whose.Unknown
        return Whose.Of(head.copyOfRange(MAGIC.size + 1, HEADER_BYTES).joinToString("") { "%02x".format(it) })
    }

    private fun readFile(): Read {
        val mine = ownerBytes()?.let(::headerOf) ?: return Read.Unavailable
        return try {
            if (!file.exists()) return Read.Known(UserRecords())
            val bytes = file.readBytes()
            // The same magic, version and owner, or it is not one this build may open for this wallet.
            if (bytes.size < HEADER_BYTES || !bytes.copyOf(HEADER_BYTES).contentEquals(mine)) return Read.Unavailable
            Read.Known(UserRecordsCodec.decode(cipher.open(bytes.copyOfRange(HEADER_BYTES, bytes.size), mine)))
        } catch (t: Throwable) {
            Log.w(TAG, "not readable now (${t.javaClass.simpleName}); left as it is")
            Read.Unavailable
        }
    }

    private fun deleteFile(): Boolean {
        DurableFile.delete(file, tmp)
        runCatching { DurableFile.syncDir(file.parentFile) }
        return !file.exists() && !tmp.exists()
    }

    private fun ownerBytes(): ByteArray? {
        val hex = runCatching(owner).getOrNull()?.takeIf { it.length == 2 * OWNER_BYTES } ?: return null
        return runCatching { hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()
    }

    private fun headerOf(owner: ByteArray): ByteArray = MAGIC + VERSION + owner

    private fun <T> locked(block: () -> T): T = WalletTxPersister.withSaveLock(scope, block)

    companion object {
        private const val TAG = "UserRecords"
        private const val FILE_BASE = "user_records"
        private val MAGIC = "DGBR".toByteArray(Charsets.US_ASCII)
        private const val VERSION: Byte = 1
        private const val OWNER_BYTES = 32
        private val HEADER_BYTES = MAGIC.size + 1 + OWNER_BYTES

        /** The first and one immediate retry: a Keystore call can fail for a moment, as for the PIN store. */
        private const val WRITE_ATTEMPTS = 2

        fun file(context: Context, scope: WalletScope): File = File(context.filesDir, WalletStores.fileName(FILE_BASE, scope))
    }
}
