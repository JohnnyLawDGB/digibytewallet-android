package app.aroundtheblock.wallet.ui.components

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A send to one of DigiScope's retired deposit addresses shows a warning, and its Send button stays disabled until
 * the user ticks the confirmation. Each confirmation dialog that can send to an address is held to that here.
 */
class RetiredAddressConfirmGateTest {
    private val main = File("src/main/java/app/aroundtheblock/wallet")

    private fun body(file: String, function: String): String {
        val src = File(main, file).readText()
        val from = src.indexOf("private fun $function(")
        assertTrue("$function not found in $file", from >= 0)
        val next = src.indexOf("\n@Composable", from + 1).let { if (it < 0) src.length else it }
        return src.substring(from, next)
    }

    private val dialogs = listOf(
        Triple("ui/wallet/SendScreen.kt", "SendConfirmationDialog", "address"),
        Triple("ui/wallet/SendScreen.kt", "DigiDollarConfirmationDialog", "address"),
        Triple("ui/asset/AssetSendScreen.kt", "AssetSendConfirmDialog", "recipientAddress"),
    )

    @Test fun `every send confirmation shows the warning for its own address`() {
        for ((file, fn, address) in dialogs) {
            val code = body(file, fn)
            assertEquals("$fn shows the warning once", 1, Regex("""RetiredAddressConfirm\(""").findAll(code).count())
            assertTrue("$fn checks its own address", code.contains("RetiredAddressConfirm(\n                    address = $address,"))
        }
    }

    @Test fun `every send confirmation keeps Send disabled until the warning is confirmed`() {
        for ((file, fn, _) in dialogs) {
            val code = body(file, fn)
            assertTrue("$fn keeps no confirmation state", code.contains("var retiredConfirmed by remember"))
            assertTrue("$fn lets the warning set the confirmation", code.contains("onConfirmedChange = { retiredConfirmed = it }"))
            assertTrue("$fn does not gate its Send button on the confirmation", code.contains("retiredSendAllowed("))
        }
    }

    @Test fun `Send is allowed for an ordinary address, and for a retired one only once confirmed`() {
        assertTrue(retiredSendAllowed("dgb1qf4qa0ee7q04zfqgfadf579zha22va4cwgp6rrn", confirmed = false))
        val retired = "dgb1qvn9cn3vfky0zsdvnex294ks4vncfhyq0l6rfqg"
        assertTrue(!retiredSendAllowed(retired, confirmed = false))
        assertTrue(retiredSendAllowed(retired, confirmed = true))
    }
}
