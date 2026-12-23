package app.aroundtheblock.wallet.core.digiscope

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The wallet never sends an address to DigiScope as a "tip wallet". In-chat tipping is closed
 * (`POST /hub/tip` answers 501), and the client's old `linkTipWallet` call, which posted an
 * address of this wallet to `/user/tip/link`, had no caller. It was removed in 4.1.6 so that no
 * later change can wire it back in by accident.
 */
class NoTipWalletLinkTest {

    private val coreMain = File("src/main/java/app/aroundtheblock/wallet/core")

    @Test fun `no core source names the tip wallet link`() {
        assertTrue("source tree not found from ${File(".").absolutePath}", coreMain.isDirectory)
        val hits = coreMain.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> f.readLines().mapIndexedNotNull { i, line ->
                if (line.contains("tip/link") || line.contains("linkTipWallet")) "${f.name}:${i + 1}: $line" else null
            } }
            .toList()
        assertTrue("the tip wallet link is back:\n" + hits.joinToString("\n"), hits.isEmpty())
    }
}
