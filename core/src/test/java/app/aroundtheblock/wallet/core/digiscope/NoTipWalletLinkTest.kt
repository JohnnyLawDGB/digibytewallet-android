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

    /** Core's and the app's main sources (Gradle runs core tests from `core/`). */
    private val roots = listOf(File("src/main/java"), File("../app/src/main/java"))

    @Test fun `no core or app source names the tip wallet link`() {
        for (root in roots) assertTrue("source tree not found: ${root.absolutePath}", root.isDirectory)
        val hits = roots.asSequence().flatMap { it.walkTopDown() }
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> f.readLines().mapIndexedNotNull { i, line ->
                if (line.contains("tip/link") || line.contains("linkTipWallet")) "${f.name}:${i + 1}: $line" else null
            } }
            .toList()
        assertTrue("the tip wallet link is back:\n" + hits.joinToString("\n"), hits.isEmpty())
    }
}
