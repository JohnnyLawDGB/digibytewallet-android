package app.aroundtheblock.wallet.core.bridge

import app.aroundtheblock.wallet.core.InMemoryPrefs
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The bridge's `accounts` argument (NATIVE-FOREIGN-FAMILIES): the record's names become the core's
 * `BR_WALLET_ACCOUNT_*` bits 1 and 2 and nothing else, none is 0, and a value that cannot be read is
 * 0 with the "could not be read" answer still there for whoever asks.
 */
class AccountBitsTest {

    @Test fun `the names map to bits 1 and 2 and nothing else`() {
        assertEquals(1, WatchedAccount.COINOMI_BIP44.bit)
        assertEquals(2, WatchedAccount.COINOMI_BIP49.bit)
        assertEquals(0, WatchedAccount.bits(emptySet()))
        assertEquals(1, WatchedAccount.bits(setOf(WatchedAccount.COINOMI_BIP44)))
        assertEquals(2, WatchedAccount.bits(setOf(WatchedAccount.COINOMI_BIP49)))
        assertEquals(3, WatchedAccount.bits(WatchedAccount.entries.toSet()))
        assertEquals("every bit is one of the two", 3L, WatchedAccount.entries.fold(0) { a, b -> a or b.bit }.toLong())
    }

    @Test fun `the bits are the core's own constants`() {
        val header = File("../native/src/main/jni/digibytewallet-core/BRWallet.h")
        assertTrue("scanner is blind: the core header is not checked out", header.exists())
        val text = header.readText()
        fun define(name: String): Int =
            Regex("""#define\s+$name\s+0x([0-9a-fA-F]+)u""").find(text)?.groupValues?.get(1)?.toInt(16)
                ?: error("scanner is blind: no $name in BRWallet.h")
        assertEquals(define("BR_WALLET_ACCOUNT_COINOMI_44"), WatchedAccount.COINOMI_BIP44.bit)
        assertEquals(define("BR_WALLET_ACCOUNT_COINOMI_49"), WatchedAccount.COINOMI_BIP49.bit)
    }

    @Test fun `a record's value becomes the argument`() {
        val record = InMemoryPrefs()
        assertEquals(0, WatchedAccounts.bits(WatchedAccounts.read(record)))
        record.seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44"))
        assertEquals(1, WatchedAccounts.bits(WatchedAccounts.read(record)))
        record.seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "coinomi_bip49"))
        assertEquals(3, WatchedAccounts.bits(WatchedAccounts.read(record)))
    }

    @Test fun `an unreadable value is 0, and still says it could not be read`() {
        val record = InMemoryPrefs().apply { seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44", "something_else")) }
        val read = WatchedAccounts.read(record)
        assertEquals(0, WatchedAccounts.bits(read))
        assertEquals(WatchedAccounts.Read.Unreadable, read)
    }
}
