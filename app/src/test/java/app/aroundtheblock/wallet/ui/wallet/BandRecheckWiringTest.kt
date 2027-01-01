package app.aroundtheblock.wallet.ui.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** BAND-RECHECK (4.1.6): the reminder is a banner only. */
class BandRecheckWiringTest {

    private val main = File("src/main/java/app/aroundtheblock/wallet")

    @Test fun `the home screen shows it, and the scan's own proof settles it`() {
        assertTrue(File(main, "ui/wallet/WalletScreen.kt").readText().contains("(syncProgressInfo.abandonedBand ?: recheckBand)?.let"))
        val vm = File(main, "ui/wallet/WalletViewModel.kt").readText()
        assertTrue(vm.contains("_recheckBand.value = CfAbandonmentStore.recheckBand(application)"))
        assertTrue(vm.contains("?: CfAbandonmentStore.recheckBand(application)?.takeIf { it.lowKnown }"))
    }

    /** Most of these wallets are fine: nothing that decides "Synced" or whether a send may start asks for it. */
    @Test fun `nothing else reads it`() {
        val readers = listOf(File("src/main/java"), File("../core/src/main/java")).flatMap { root ->
            assertTrue("$root", root.isDirectory)
            root.walkTopDown().filter { it.extension == "kt" && it.readText().contains("recheckBand(") }.map { it.name }.toList()
        }
        // The export only tells the user that the file may be incomplete, as the banner does.
        assertEquals(setOf("CfAbandonmentStore.kt", "WalletViewModel.kt", "HistoryExportWiring.kt"), readers.toSet())
    }
}
