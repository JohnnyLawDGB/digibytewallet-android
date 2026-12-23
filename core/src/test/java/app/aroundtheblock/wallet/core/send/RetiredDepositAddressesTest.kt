package app.aroundtheblock.wallet.core.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetiredDepositAddressesTest {

    @Test fun `the list holds the eighteen addresses DigiScope retired, each once`() {
        assertEquals(18, RetiredDepositAddresses.ALL.size)
        assertEquals(18, RetiredDepositAddresses.ALL.map { it.lowercase() }.toSet().size)
    }

    @Test fun `each listed address is recognised as written`() {
        RetiredDepositAddresses.ALL.forEach { assertTrue(it, RetiredDepositAddresses.isRetired(it)) }
    }

    @Test fun `the main deposit address is recognised`() {
        assertTrue(RetiredDepositAddresses.isRetired("dgb1qvn9cn3vfky0zsdvnex294ks4vncfhyq0l6rfqg"))
    }

    @Test fun `a bech32 address is recognised in capitals too, as a QR code may carry it`() {
        assertTrue(RetiredDepositAddresses.isRetired("DGB1QVN9CN3VFKY0ZSDVNEX294KS4VNCFHYQ0L6RFQG"))
        assertTrue(RetiredDepositAddresses.isRetired("  dgb1qvn9cn3vfky0zsdvnex294ks4vncfhyq0l6rfqg\n"))
    }

    @Test fun `a base58 address must match exactly, since its case is part of it`() {
        assertTrue(RetiredDepositAddresses.isRetired("D9DsDAyiLhkqgoXGk4dZrDbLVzrc8BrEQQ"))
        assertFalse(RetiredDepositAddresses.isRetired("d9dsdayilhkqgoxgk4dzrdblvzrc8breqq"))
    }

    @Test fun `other addresses are not`() {
        assertFalse(RetiredDepositAddresses.isRetired("dgb1qf4qa0ee7q04zfqgfadf579zha22va4cwgp6rrn"))
        assertFalse(RetiredDepositAddresses.isRetired("dgb1qvn9cn3vfky0zsdvnex294ks4vncfhyq0l6rfq"))
        assertFalse(RetiredDepositAddresses.isRetired(""))
    }
}
