package app.aroundtheblock.wallet.core.records

import app.aroundtheblock.wallet.core.ipfs.AssetMetadataService
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** A name for an address (part 2 of the design writes these; the format holds them from the start). */
data class Contact(val kind: Kind, val address: String, val name: String) {
    enum class Kind(internal val code: Int) { DGB(1), DIGIDOLLAR(2) }

    /** Never the name or the address: this can end up in a log line. */
    override fun toString(): String = "Contact(${kind.name})"
}

/** What the user wrote for one wallet on one network: a note for a payment, by txid, and names for addresses. */
data class UserRecords(val notes: Map<String, String> = emptyMap(), val contacts: List<Contact> = emptyList()) {
    val isEmpty: Boolean get() = notes.isEmpty() && contacts.isEmpty()

    /** Counts only: this can end up in a log line. */
    override fun toString(): String = "UserRecords(notes=${notes.size}, contacts=${contacts.size})"

    companion object {
        const val MAX_NOTES = 5_000
        const val MAX_CONTACTS = 1_000

        /** In characters as the user counts them (code points), as asset names are capped. */
        const val MAX_NOTE_LEN = 200
        const val MAX_NAME_LEN = 40

        /**
         * A note as it is stored: plain text by the rule asset names use ([AssetMetadataService.sanitize]),
         * line breaks kept, a tab read as a space. Empty when nothing is left: there is no note then.
         */
        fun cleanNote(text: String): String =
            AssetMetadataService.sanitize(text.replace('\t', ' ').trim(), MAX_NOTE_LEN, allowNewlines = true)?.trim().orEmpty()

        internal fun isTxid(s: String): Boolean = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
    }
}

/**
 * The plaintext of a `user_records` file. Anything malformed, over a bound or trailing refuses to decode:
 * a file this build cannot read whole is one it must not write over.
 */
internal object UserRecordsCodec {
    fun encode(records: UserRecords): ByteArray {
        require(records.notes.size <= UserRecords.MAX_NOTES && records.contacts.size <= UserRecords.MAX_CONTACTS) { "over a bound" }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(records.notes.size)
            for ((txid, text) in records.notes.toSortedMap()) {
                out.writeUTF(txid)
                out.writeUTF(text)
            }
            out.writeInt(records.contacts.size)
            for (c in records.contacts) {
                out.writeByte(c.kind.code)
                out.writeUTF(c.address)
                out.writeUTF(c.name)
            }
        }
        return bytes.toByteArray()
    }

    fun decode(plain: ByteArray): UserRecords {
        val input = DataInputStream(ByteArrayInputStream(plain))
        val notes = LinkedHashMap<String, String>()
        repeat(count(input, UserRecords.MAX_NOTES)) {
            val txid = input.readUTF()
            if (!UserRecords.isTxid(txid)) throw IOException("not a transaction id")
            if (notes.put(txid, input.readUTF()) != null) throw IOException("a transaction twice")
        }
        val contacts = ArrayList<Contact>()
        val addresses = HashSet<String>()
        repeat(count(input, UserRecords.MAX_CONTACTS)) {
            val code = input.readUnsignedByte()
            val kind = Contact.Kind.entries.firstOrNull { it.code == code } ?: throw IOException("unknown kind of address")
            val contact = Contact(kind, input.readUTF(), input.readUTF())
            if (!addresses.add(contact.address)) throw IOException("an address twice")
            contacts += contact
        }
        if (input.read() != -1) throw IOException("trailing bytes")
        return UserRecords(notes, contacts)
    }

    private fun count(input: DataInputStream, max: Int): Int =
        input.readInt().also { if (it < 0 || it > max) throw IOException("implausible count") }
}
