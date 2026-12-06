package app.aroundtheblock.wallet.ui.hub

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GUARD — a census, not a behaviour test: where an identity signature can be made. Each place it
 * can be made is a place the spend gate has to stand before (SpendGateWiringTest), so a new place
 * must be noticed rather than compile quietly.
 *
 *  - The Digi-ID natives (digiIdSign, digiIdAddress, digiIdIdentityKind, isDigiScopeHost) are called
 *    in exactly one file, DigiIdSigner.kt (COINOMI-DIGIID-APP A3). Every signature goes through it:
 *    an approved login (DigiIdManager; the Market's sign-in is one), Hub quick login and Hub posts
 *    (DigiScopeIdentity). The core chooses which key signs; no Kotlin file picks a key.
 *  - The natives of 4.1.5 that signed with a key Kotlin picked (signMessage, signIdentityMessage,
 *    identityAddress) are named in no shipped Kotlin code: they were removed in A3, and a caller
 *    written against them would not be one this census sees.
 *  - Hub posts are signed in exactly one posting action, which a gated screen calls only under the
 *    gate's answer: ChatViewModel.sendMessage. (The forum, and its two posting actions, were
 *    removed from the app; a new posting action must be added here deliberately.)
 *
 * It reads code: a comment or a string naming the calls is no call.
 */
class IdentitySigningSitesGateTest {

    private val repo = File("..").canonicalFile
    private val roots = listOf("app/src/main/java", "app/src/sideload/java", "app/src/play/java", "core/src/main/java")

    /** Every shipped Kotlin file as code, by its path from the repository root. */
    private val sources: Map<String, KotlinSourceGate> by lazy {
        roots.map { File(repo, it) }.filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .associate { it.relativeTo(repo).invariantSeparatorsPath to KotlinSourceGate.of(it.readText()) }
            .also { assertTrue("only ${it.size} Kotlin files found — the gate is blind, not clean", it.size > 200) }
    }

    private val natives = Regex("""(?<!\w)NativeBridge\s*\.\s*(digiIdSign|digiIdAddress|digiIdIdentityKind|isDigiScopeHost)\s*\(""")

    /**
     * Any reference to a Digi-ID native, however it is reached: a call or a callable reference on NativeBridge
     * (`NativeBridge.digiIdSign(`, `NativeBridge::digiIdSign`), an import of one (`import ….NativeBridge.digiIdSign`,
     * aliased or not), or a bare call in a file that imports one.
     */
    private val nativeNames = "digiIdSign|digiIdAddress|digiIdIdentityKind|isDigiScopeHost"
    private val anyReference = listOf(
        Regex("""(?<!\w)NativeBridge\s*(?:\.|::)\s*($nativeNames)(?!\w)"""),
        Regex("""import\s+[\w.]*NativeBridge\s*\.\s*($nativeNames)(?!\w)"""),
        Regex("""import\s+[\w.]*NativeBridge\s*\.\s*\*"""),
    )
    private fun referencesANative(code: String) = anyReference.any { it.containsMatchIn(code) }

    @Test fun `the reference census sees every spelling`() {
        for (planted in listOf(
            "val f = NativeBridge::digiIdSign",
            "val f = NativeBridge :: digiIdAddress",
            "import app.aroundtheblock.wallet.core.bridge.NativeBridge.digiIdSign",
            "import app.aroundtheblock.wallet.core.bridge.NativeBridge.isDigiScopeHost as onList",
            "import app.aroundtheblock.wallet.core.bridge.NativeBridge.*",
            "val a = NativeBridge.digiIdIdentityKind(h, null, 1, 1)",
        )) assertTrue("not seen: $planted", referencesANative(KotlinSourceGate.of(planted).code))
        assertTrue("a comment is no reference", !referencesANative(KotlinSourceGate.of("// NativeBridge::digiIdSign\nval x = 1").code))
    }

    @Test fun `the Digi-ID natives are called in exactly one file`() {
        val found = sources.filterValues { referencesANative(it.code) }.keys.map { it.substringAfterLast('/') }.toSet()
        assertEquals(setOf("DigiIdSigner.kt"), found)
        val signer = sources.entries.single { it.key.endsWith("/core/digiid/DigiIdSigner.kt") }.value
        assertEquals(
            "each of the four natives is called once, in the one implementation",
            listOf("digiIdAddress", "digiIdIdentityKind", "digiIdSign", "isDigiScopeHost"),
            natives.findAll(signer.code).map { it.groupValues[1] }.toList().sorted(),
        )
    }

    @Test fun `the natives Kotlin picked a key for are named in no shipped code`() {
        val old = Regex("""(?<!\w)(signMessage|signIdentityMessage|identityAddress)(?!\w)""")
        assertTrue("the census is blind", old.containsMatchIn(KotlinSourceGate.of("val a = NativeBridge.signMessage(t, 0)").code))
        val found = sources.flatMap { (path, file) -> old.findAll(file.code).map { "$path: ${it.value}" }.toList() }
        assertEquals(emptyList<String>(), found)
    }

    /**
     * Every call of `.sign(` on a value of type DigiScopeIdentity, whatever the variable is named (the names a file
     * declares with that type: a parameter, a property, a local), and the type's own `DigiScopeIdentity(…).sign(`;
     * as "<file>:<enclosing function>".
     */
    private fun postSites(files: Map<String, KotlinSourceGate>): List<String> {
        val declared = Regex("""(?<!\w)fun\s+(\w+)\s*\(""")
        val typed = Regex("""(?<!\w)(\w+)\s*:\s*(?:[\w.]*\.)?DigiScopeIdentity(?!\w)""")
        val sites = mutableListOf<String>()
        for ((path, file) in files) {
            if (path.endsWith("/DigiScopeIdentity.kt")) continue   // the type itself
            val names = typed.findAll(file.code).map { it.groupValues[1] }.toSet()
            val calls = names.flatMap { file.calls("$it.sign") } +
                Regex("""DigiScopeIdentity\s*\([^)]*\)\s*\.\s*sign\s*\(""").findAll(file.code)
                    .mapNotNull { m -> file.calls("sign").firstOrNull { it.range.first >= m.range.first } }.toList()
            for (call in calls) {
                val function = declared.findAll(file.code.substring(0, call.range.first)).lastOrNull()?.groupValues?.get(1)
                sites += "${path.substringAfterLast('/')}:$function"
            }
        }
        return sites.sorted()
    }

    @Test fun `the post census does not depend on the variable's name`() {
        val planted = mapOf(
            "x/Renamed.kt" to KotlinSourceGate.of("class R(private val who: DigiScopeIdentity) { fun post() { who.sign(\"x\") } }"),
            "x/Local.kt" to KotlinSourceGate.of("fun relay(s: DigiIdSigner) { val id: app.x.DigiScopeIdentity = make(); id.sign(\"x\") }"),
            "x/Direct.kt" to KotlinSourceGate.of("fun direct(s: DigiIdSigner) { DigiScopeIdentity(s).sign(\"x\") }"),
        )
        assertEquals(listOf("Direct.kt:direct", "Local.kt:relay", "Renamed.kt:post"), postSites(planted))
    }

    @Test fun `Hub posts are signed only in the chat posting action`() {
        assertEquals(listOf("ChatViewModel.kt:sendMessage"), postSites(sources))
    }

    /** Quick login signs through the DigiScope identity, handed to its client in one place (AppModule). */
    @Test fun `quick login's signer is the DigiScope identity`() {
        val wiring = sources.filterValues { Regex("""signAsDigiScope\s*=\s*\w+\s*::\s*sign""").containsMatchIn(it.code) }
            .keys.map { it.substringAfterLast('/') }
        assertEquals(listOf("AppModule.kt"), wiring)
    }
}
