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

    @Test fun `the other spelling of each listed Taproot key is recognised too`() {
        assertTrue(RetiredDepositAddresses.isRetired("dgb1pks47zn3446hu65pulgnqud9kr2tgghm30xygd8zsfcs7quv2qnmqrq09d0"))
        assertTrue(RetiredDepositAddresses.isRetired("DD2K3JczqGxKLiDT1aigMREvQUVRtYLPtkhaSRBFSM86tc4T1EKL"))
    }

    /** The aliases are derived again here, independently of the list, from the two listed keys. */
    @Test fun `each alias is the other spelling of a listed key`() {
        val dd = Base58.check("DD2cEw7wghU8DfBEWPv5WKYqnakEqFJ3EinvLYyJwcmPiz8xcVBh")
        assertEquals("5285", dd.copyOfRange(0, 2).joinToString("") { "%02x".format(it) })
        assertEquals("dgb1pks47zn3446hu65pulgnqud9kr2tgghm30xygd8zsfcs7quv2qnmqrq09d0", Bech32m.encode("dgb", 1, dd.copyOfRange(2, 34)))
        val key = Bech32m.decode("dgb", "dgb1p35we2r4zyey9dqg4ehsjw8e7n00nspdfwf74dss8vfxeguyarq5qa7j8jk")
        assertEquals("DD2K3JczqGxKLiDT1aigMREvQUVRtYLPtkhaSRBFSM86tc4T1EKL", Base58.encodeCheck(dd.copyOfRange(0, 2) + key))
    }

    @Test fun `other addresses are not`() {
        assertFalse(RetiredDepositAddresses.isRetired("dgb1qf4qa0ee7q04zfqgfadf579zha22va4cwgp6rrn"))
        assertFalse(RetiredDepositAddresses.isRetired("dgb1qvn9cn3vfky0zsdvnex294ks4vncfhyq0l6rfq"))
        assertFalse(RetiredDepositAddresses.isRetired(""))
    }

    private object Base58 {
        private const val A = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        private fun sha2(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").let { it.digest(it.digest(b)) }
        fun check(s: String): ByteArray {
            var n = java.math.BigInteger.ZERO
            for (c in s) n = n.multiply(java.math.BigInteger.valueOf(58)).add(java.math.BigInteger.valueOf(A.indexOf(c).toLong()))
            val raw = n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
            val b = ByteArray(s.takeWhile { it == '1' }.length) + raw
            val d = b.copyOfRange(0, b.size - 4)
            check(sha2(d).copyOfRange(0, 4).contentEquals(b.copyOfRange(b.size - 4, b.size))) { "checksum" }
            return d
        }
        fun encodeCheck(d: ByteArray): String {
            val b = d + sha2(d).copyOfRange(0, 4)
            var n = java.math.BigInteger(1, b)
            val sb = StringBuilder()
            while (n.signum() > 0) { val qr = n.divideAndRemainder(java.math.BigInteger.valueOf(58)); sb.append(A[qr[1].toInt()]); n = qr[0] }
            repeat(b.takeWhile { it == 0.toByte() }.size) { sb.append('1') }
            return sb.reverse().toString()
        }
    }

    private object Bech32m {
        private const val CH = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
        private const val M = 0x2bc830a3
        private fun polymod(v: List<Int>): Int {
            val g = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
            var c = 1
            for (x in v) { val b = c ushr 25; c = ((c and 0x1ffffff) shl 5) xor x; for (i in 0 until 5) if ((b shr i) and 1 == 1) c = c xor g[i] }
            return c
        }
        private fun hrp(h: String) = h.map { it.code shr 5 } + 0 + h.map { it.code and 31 }
        private fun bits(d: List<Int>, from: Int, to: Int, pad: Boolean): List<Int> {
            var acc = 0; var n = 0; val out = mutableListOf<Int>()
            for (x in d) { acc = (acc shl from) or x; n += from; while (n >= to) { n -= to; out += (acc shr n) and ((1 shl to) - 1) } }
            if (pad && n > 0) out += (acc shl (to - n)) and ((1 shl to) - 1)
            return out
        }
        fun encode(h: String, ver: Int, prog: ByteArray): String {
            val d = listOf(ver) + bits(prog.map { it.toInt() and 0xff }, 8, 5, true)
            val p = polymod(hrp(h) + d + List(6) { 0 }) xor M
            return h + "1" + (d + List(6) { (p shr (5 * (5 - it))) and 31 }).joinToString("") { CH[it].toString() }
        }
        fun decode(h: String, a: String): ByteArray {
            val d = a.substring(h.length + 1).map { CH.indexOf(it) }
            check(polymod(hrp(h) + d) == M) { "checksum" }
            return bits(d.subList(1, d.size - 6), 5, 8, false).map { it.toByte() }.toByteArray()
        }
    }
}
