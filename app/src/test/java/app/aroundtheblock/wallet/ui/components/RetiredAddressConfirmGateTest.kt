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

    /** The exact lines, so the gate cannot be weakened (tick ignored, tick starting true, a `||`, another variable). */
    private val enabledLines = mapOf(
        "SendConfirmationDialog" to "enabled = retiredSendAllowed(address, retiredConfirmed),",
        "DigiDollarConfirmationDialog" to "enabled = retiredSendAllowed(address, retiredConfirmed),",
        "AssetSendConfirmDialog" to "enabled = !sending && retiredSendAllowed(recipientAddress, retiredConfirmed),",
    )

    @Test fun `every send confirmation keeps Send disabled until the warning is confirmed`() {
        for ((file, fn, address) in dialogs) {
            val code = body(file, fn)
            assertTrue("$fn: the tick must start unticked and follow its address",
                code.contains("var retiredConfirmed by remember($address) { mutableStateOf(false) }"))
            assertTrue("$fn lets the warning set the confirmation", code.contains("onConfirmedChange = { retiredConfirmed = it }"))
            assertEquals("$fn: Send's enabled line", 1, code.lines().count { it.trim() == enabledLines.getValue(fn) })
            assertEquals("$fn: one gate, on Send", 1, Regex("""retiredSendAllowed\(""").findAll(code).count())
        }
    }

    /** The warning adds height: each dialog scrolls, so the box and Send stay reachable on a small screen or a large font. */
    @Test fun `every send confirmation scrolls`() {
        for ((file, fn, _) in dialogs) {
            assertTrue("$fn does not scroll", body(file, fn).contains("modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),"))
        }
    }

    /** Recover funds can sweep to an address the user types: it carries the same warning and tick. */
    @Test fun `a sweep to a typed address is gated the same way`() {
        val code = File(main, "ui/recovery/RecoverFundsScreen.kt").readText()
        assertTrue(code.contains("var retiredConfirmed by remember(trimmedAddr) { mutableStateOf(false) }"))
        assertTrue(code.contains("RetiredAddressConfirm(\n                        address = trimmedAddr,"))
        assertTrue(code.contains("addressValid == true && retiredSendAllowed(trimmedAddr, retiredConfirmed))"))
    }

    /** Every screen that calls the warning is held by a test above; a new one must be added here. */
    @Test fun `no other screen shows the warning without being held here`() {
        val held = setOf("ui/wallet/SendScreen.kt", "ui/asset/AssetSendScreen.kt", "ui/recovery/RecoverFundsScreen.kt", "ui/components/RetiredAddressConfirm.kt")
        val callers = main.walk().filter { it.isFile && it.extension == "kt" && it.readText().contains("RetiredAddressConfirm(") }
            .map { it.relativeTo(main).path }.toSet()
        assertEquals(held, callers)
    }

    @Test fun `Send is allowed for an ordinary address, and for a retired one only once confirmed`() {
        assertTrue(retiredSendAllowed("dgb1qf4qa0ee7q04zfqgfadf579zha22va4cwgp6rrn", confirmed = false))
        val retired = "dgb1qvn9cn3vfky0zsdvnex294ks4vncfhyq0l6rfqg"
        assertTrue(!retiredSendAllowed(retired, confirmed = false))
        assertTrue(retiredSendAllowed(retired, confirmed = true))
    }
}
