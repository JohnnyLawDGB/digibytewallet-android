package app.aroundtheblock.wallet.core.send

import app.aroundtheblock.wallet.core.ipfs.CidVerifier

/**
 * TX-QUEUE PR 9: the output script a payee is paid with, for the same-address notice (design 5.7). A DigiDollar address
 * is not one of the core's script addresses: it is Base58Check over a 2-byte network version and the taproot output key
 * its payment pays (`BRDigiDollar.h`, `BRDigiDollarAddressDecode`), so its script is that key's P2TR script.
 */
object PayeeScript {
    private const val DD_PAYLOAD = 34
    private const val CHECKSUM = 4

    /** Null when [address] is neither. [plain]: the core's script of an address. [isDigiDollar]: the core's check of a
     *  DigiDollar address, checksum and network included; nothing is decoded here before it says yes. */
    fun of(address: String, plain: (String) -> ByteArray?, isDigiDollar: (String) -> Boolean): ByteArray? {
        plain(address)?.let { return it }
        if (!isDigiDollar(address)) return null
        val payload = CidVerifier().decodeBase58(address)?.takeIf { it.size == DD_PAYLOAD + CHECKSUM } ?: return null
        return byteArrayOf(0x51, 0x20) + payload.copyOfRange(2, DD_PAYLOAD)
    }
}
