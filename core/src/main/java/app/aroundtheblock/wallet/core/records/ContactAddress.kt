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
