package app.aroundtheblock.wallet.core.records

import app.aroundtheblock.wallet.core.bridge.NativeBridge

/** The address of a contact: which kind it is, and the one spelling it is kept and compared in. */
object ContactAddress {
    /** Longer than any Base58 address of 21 bytes, shorter than any bech32 address the core pays. */
    private const val BECH32_MIN = 40
    private val BECH32 = Regex("(dgb|dgbt)1[a-z0-9]+")

    /**
     * Bech32 may be written in capitals (QR codes do) and is the same address: kept in small letters. In mixed case it
     * is no address, and in Base58 the case is part of the address: both are left as they are.
     */
    fun canonical(address: String): String {
        val trimmed = address.trim()
        val small = trimmed.lowercase()
        val oneCase = trimmed == small || trimmed == trimmed.uppercase()
        return if (oneCase && small.length >= BECH32_MIN && BECH32.matches(small)) small else trimmed
    }

    /** The start of a bech32 address with enough after it to be read as one. A whole one is longer than a name may be. */
    private val BECH32_START = Regex("dgbt?1[02-9ac-hj-np-z]{10,}")

    /** An unbroken run of letters and digits as long as a Base58 address, or most of one: no word has digits and is this long. */
    private const val RUN = 26

    /**
     * Whether [name] could be read as an address: one of its words, or all of it without its spaces and joiners, is an
     * address by [kindOf], the start of a bech32 one, or as long and mixed as a Base58 one.
     */
    internal fun readsAsAddress(name: String, kindOf: (String) -> Contact.Kind?): Boolean {
        // Full-width and other compatibility letters read as the plain ones.
        val plain = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC)
            .filterNot { Character.getType(it) == Character.FORMAT.toInt() }   // joiners are not seen
        val words = plain.split(Regex("[^\\p{Alnum}]+")).filter { it.isNotEmpty() }
        val whole = plain.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
        return words.any { it.length >= RUN && it.any(Char::isDigit) && it.any(Char::isLetter) } ||
            BECH32_START.containsMatchIn(whole.lowercase()) || (words + whole).any { kindOf(it) != null }
    }

    /**
     * The kind of [address] by the checks the Send screen makes, on the network the wallet runs on, in its order: a
     * DigiDollar address first. Null when it is neither, or when the check cannot be made.
     */
    fun kindOf(address: String): Contact.Kind? = kindOf(address, NativeBridge::isValidDigiDollarAddress, NativeBridge::isValidAddress)

    internal fun kindOf(address: String, digiDollar: (String) -> Boolean, dgb: (String) -> Boolean): Contact.Kind? = try {
        val trimmed = address.trim()
        when {
            trimmed.isEmpty() -> null
            digiDollar(trimmed) -> Contact.Kind.DIGIDOLLAR
            dgb(trimmed) -> Contact.Kind.DGB
            else -> null
        }
    } catch (t: Throwable) {
        null
    }
}
