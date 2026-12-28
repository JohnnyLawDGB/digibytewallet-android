package app.aroundtheblock.wallet.core.digiid

import app.aroundtheblock.wallet.core.network.KotlinText
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GUARD (COINOMI-DIGIID-APP A3): one DigiScope list, the core's (BRDigiIdIsDigiScopeHost, through
 * `DigiIdSigner.isDigiScopeHost`). Until A3 Android kept a second copy in IdentityKeyPolicy.kt, and digiid_core_kat's
 * source gate held the two equal; A3 deleted the copy and that gate with it. This gate keeps a copy from coming back:
 * no shipped Kotlin compares a host with a DigiScope host literal ("digiscope.me", "api.digiscope.me"), by `==`/`!=`,
 * a `when` branch, a string comparison call, or a collection literal holding one. A label or a URL that names the
 * host is not a comparison. DigiScopePins.HOST is not watched: it names the host the network pins are for, and is
 * compared with network hosts (LookupServer), never with a Digi-ID request's.
 *
 * It first finds its own planted violations, in a temp copy of DigiIdManager.kt, so a clean answer is not blindness.
 */
class OneDigiScopeListGateTest {

    @get:org.junit.Rule val tmp = org.junit.rules.TemporaryFolder()

    private val repo = File("..").canonicalFile
    private val roots = listOf("app/src/main/java", "app/src/sideload/java", "app/src/play/java", "core/src/main/java", "game/src/main/java")

    private val sources: Map<String, File> by lazy {
        roots.map { File(repo, it) }.filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .associateBy { it.relativeTo(repo).invariantSeparatorsPath }
            .also { assertTrue("only ${it.size} Kotlin files found — the gate is blind, not clean", it.size > 200) }
    }

    private val host = """"(?:api\.)?digiscope\.me""""
    private val comparisons = listOf(
        Regex("""(?:==|!=)\s*$host"""),
        Regex("""$host\s*(?:==|!=|->)"""),
        Regex("""$host\s*\.\s*(?:equals|equalsIgnoreCase|compareTo)\s*\("""),
        Regex("""\.\s*(?:equals|equalsIgnoreCase|endsWith|startsWith|contains|matches|compareTo)\s*\(\s*$host"""),
        Regex("""(?<!\w)(?:setOf|listOf|arrayOf|hashSetOf|mutableSetOf|mutableListOf|linkedSetOf|sortedSetOf)\s*\([^)]*$host"""),
    )

    /** The comparisons with a DigiScope host in [source], one line of text each. */
    private fun comparisonsIn(source: String): List<String> {
        val code = KotlinText.withoutComments(source, keepStrings = true)
        return comparisons.flatMap { re -> re.findAll(code).map { it.value } }
    }

    @Test fun `the gate sees a DigiScope host compared, in a planted copy`() {
        val original = File(repo, "core/src/main/java/app/aroundtheblock/wallet/core/digiid/DigiIdManager.kt").readText()
        val anchor = "signer.isDigiScopeHost(request.domain)"
        assertTrue("the plant found no anchor in DigiIdManager.kt — the gate's red arm is blind", anchor in original)
        val plants = mapOf(
            "a set literal" to """request.domain in setOf("digiscope.me", "api.digiscope.me")""",
            "an equality" to """request.domain == "api.digiscope.me"""",
            "a reversed equality" to """"digiscope.me" == request.domain""",
            "a string compare call" to """request.domain.equals("digiscope.me")""",
            "a suffix match" to """request.domain.endsWith("digiscope.me")""",
        )
        for ((what, plant) in plants) {
            val planted = tmp.newFile().apply { writeText(original.replace(anchor, plant)) }.readText()
            assertTrue("$what was not seen: $plant", comparisonsIn(planted).isNotEmpty())
        }
        assertEquals("the unplanted file is clean", emptyList<String>(), comparisonsIn(original))
        assertEquals("a comment naming the list is no comparison", emptyList<String>(),
            comparisonsIn("""// if (host == "digiscope.me") ... setOf("api.digiscope.me")""" + "\nval x = 1\n"))
    }

    @Test fun `no shipped Kotlin compares a host with a DigiScope host literal`() {
        val found = sources.flatMap { (path, file) -> comparisonsIn(file.readText()).map { "$path: $it" } }
        assertTrue(
            "DigiScope's list is the core's (DigiIdSigner.isDigiScopeHost). These compare a host with a copy of it:\n" +
                found.joinToString("\n"),
            found.isEmpty(),
        )
    }

    /** G61: the signer and the store read no process-wide active wallet; their provider gives them the session's. */
    @Test fun `the signer, the DigiScope identity and the identity store read no active wallet`() {
        val files = listOf(
            "core/src/main/java/app/aroundtheblock/wallet/core/digiid/DigiIdSigner.kt",
            "core/src/main/java/app/aroundtheblock/wallet/core/digiscope/DigiScopeIdentity.kt",
            "core/src/main/java/app/aroundtheblock/wallet/core/wallets/WalletIdentityStore.kt",
        )
        val activeWallet = Regex("""(?<!\w)ActiveWallet(?!\w)""")
        fun reads(source: String) = activeWallet.containsMatchIn(KotlinText.withoutComments(source, keepStrings = false))
        assertTrue("the red arm is blind", reads("val s = app.aroundtheblock.wallet.core.wallets.ActiveWallet.scope(context)"))
        for (path in files) {
            assertTrue("$path is missing", path in sources)
            assertTrue("$path reads ActiveWallet: its wallet must be handed to it (G61)", !reads(sources.getValue(path).readText()))
        }
    }
}
