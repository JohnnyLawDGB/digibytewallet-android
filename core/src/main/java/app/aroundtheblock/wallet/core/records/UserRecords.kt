package app.aroundtheblock.wallet.core.records

import app.aroundtheblock.wallet.core.ipfs.AssetMetadataService
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * A name the user gave an address, kept in its canonical spelling ([ContactAddress.canonical]). A name is only ever
 * looked up from an address, to be shown beside it: no payment is made from one.
 */
data class Contact(val kind: Kind, val address: String, val name: String) {
    enum class Kind(internal val code: Int) { DGB(1), DIGIDOLLAR(2) }

    /** Never the name or the address: this can end up in a log line. */
    override fun toString(): String = "Contact(${kind.name})"
}

/** What the user wrote for one wallet on one network: a note for a payment, by txid, and names for addresses. */
data class UserRecords(val notes: Map<String, String> = emptyMap(), val contacts: List<Contact> = emptyList()) {
    val isEmpty: Boolean get() = notes.isEmpty() && contacts.isEmpty()

    private val byAddress: Map<String, Contact> by lazy { contacts.associateBy { it.address } }

    /** The contact of exactly this address, in any spelling of it; null when there is none. Never one that looks like it. */
    fun contactOf(address: String): Contact? =
        if (address.isBlank() || contacts.isEmpty()) null else byAddress[ContactAddress.canonical(address)]

    /** Counts only: this can end up in a log line. */
    override fun toString(): String = "UserRecords(notes=${notes.size}, contacts=${contacts.size})"

    companion object {
        const val MAX_NOTES = 5_000
        const val MAX_CONTACTS = 1_000

        /** In characters as the user counts them (code points), as asset names are capped. */
        const val MAX_NOTE_LEN = 200
        const val MAX_NAME_LEN = 40

        /**
         * A note as it is stored: the user's own text, by the rule asset names use
         * ([AssetMetadataService.isDisplaySafe]) with one difference: what joins or shapes the characters beside it
         * ([shapes]) is kept, so that joined emoji and the spellings of Hindi and other scripts come back as typed.
         * An asset's name is an issuer's text, where such a character can hide a difference; a note is not.
         * Line breaks are kept, a tab is read as a space. Empty when nothing visible is left: there is no note then.
         */
        fun cleanNote(text: String): String = clean(text, MAX_NOTE_LEN, lineBreaks = true)

        /** A contact's name as it is stored: by the rule of a note, on one line and shorter. Empty when nothing is left. */
        fun cleanName(text: String): String = clean(text, MAX_NAME_LEN, lineBreaks = false)

        private fun clean(text: String, max: Int, lineBreaks: Boolean): String {
            val kept = StringBuilder(minOf(text.length, 2 * max))
            var visible = false
            var at = 0
            while (at < text.length) {
                val cp = text.codePointAt(at)
                at += Character.charCount(cp)
                when {
                    cp == '\t'.code || (cp == '\n'.code && !lineBreaks) -> kept.append(' ')
                    cp == '\n'.code || shapes(cp) -> kept.appendCodePoint(cp)
                    AssetMetadataService.isDisplaySafe(cp) -> { kept.appendCodePoint(cp); if (!Character.isWhitespace(cp)) visible = true }
                }
            }
            return if (visible) cut(kept.toString().trim(), max).trim() else ""
        }

        /** Whether saving [text] stores a note; otherwise it removes the one there. The editor asks this too. */
        fun isNote(text: String): Boolean = cleanNote(text).isNotEmpty()

        /** Whether [text] can be a contact's name: something visible is left of it. */
        fun isName(text: String): Boolean = cleanName(text).isNotEmpty()

        /** Zero-width non-joiner and joiner, and the two selectors of an emoji's text or colour form. */
        private fun shapes(cp: Int): Boolean = cp == 0x200C || cp == 0x200D || cp == 0xFE0E || cp == 0xFE0F

        /**
         * [text] cut to the length a note may have, never inside what the user sees as one character. Only a single
         * such character longer than all of it is cut inside: an empty note would delete the one there.
         */
        fun cutToNote(text: String): String = cut(text, MAX_NOTE_LEN)

        /** [text] cut to the length a contact's name may have, by the same rule. */
        fun cutToName(text: String): String = cut(text, MAX_NAME_LEN)

        private fun cut(text: String, max: Int): String {
            if (text.codePointCount(0, text.length) <= max) return text
            val limit = text.offsetByCodePoints(0, max)
            // A few characters past the limit are enough to tell whether it falls between two.
            val clusters = CLUSTER.matcher(text.substring(0, minOf(text.length, limit + LOOK_AHEAD)))
            var cut = 0
            while (clusters.find() && clusters.end() <= limit) {
                // A conjunct goes on past a joiner or a virama, which older Unicode versions count as an end.
                if (text[clusters.end() - 1] !in CONJOINS) cut = clusters.end()
            }
            return text.substring(0, if (cut > 0) cut else limit)
        }

        private val CLUSTER = java.util.regex.Pattern.compile("\\X")
        private const val LOOK_AHEAD = 16

        /** U+200D, and the viramas that join two consonants (Unicode's Indic conjunct linkers). */
        private const val CONJOINS = "\u200D\u094D\u09CD\u0ACD\u0B4D\u0C4D\u0D4D"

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
