package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.reconcile.NodeAnswer
import app.aroundtheblock.wallet.core.reconcile.RawTxEntry
import app.aroundtheblock.wallet.core.reconcile.ReconcileResult
import app.aroundtheblock.wallet.core.reconcile.UtxoEntry
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * KOMODO-PHRASE: Recover funds looks at the two addresses of Komodo Wallet's one key, once, and sweeps what is on
 * them through the code every other profile goes through. The key itself, its addresses and the signatures are the
 * host KAT phrase_key_kat's: NativeBridge cannot load on a JVM.
 */
class KomodoRecoveryTest {

    private val komodo = DerivationProfile.KOMODO
    private val dAddress = "DB9AZUGG6MZHDncLfMjny9vWQHrZ7SMc75"
    private val segwitAddress = "dgb1qg82pca5jn52dyrmq23gz06lj4dcszk7l92se3m"
    private val dScript = "76a914${"41".repeat(20)}88ac"
    private val segwitScript = "0014${"41".repeat(20)}"

    /** Kotlin's profile is the core's BRPhraseKeyProfile. */
    @Test fun `the profile is the core's`() {
        val header = File("../native/src/main/jni/digibytewallet-core/BRPhraseKey.h").readText()
        assertTrue(header.contains("""#define BR_DERIVATION_HMAC_PHRASE "${DerivationProfile.HMAC_PHRASE}""""))
        val row = header.substringAfter("static const BRDerivationProfile profile = {").substringBefore("};")
            .replace("\\xE2\\x80\\x94", "—").replace("\\xE2\\x80\\xA6", "…")
        assertTrue(row.contains("\"${komodo.label}\""))
        assertTrue(row.contains("\"${komodo.description}\""))
        assertTrue(Regex("""BR_DERIVATION_HMAC_PHRASE,\s*\{ 0, 0, 0 \}, 0,""").containsMatchIn(row))
        assertTrue(Regex("""#else\s*\{ BR_DERIVATION_FORMAT_P2PKH, BR_DERIVATION_FORMAT_P2WPKH \}, 2,\s*#endif\s*0, 1, 0""").containsMatchIn(row))
        assertEquals(0, komodo.prefixPath.size)
        assertEquals(listOf(0, 1), listOf(komodo.addressFormat) + komodo.extraAddressFormats)
        assertEquals(1 to 0, komodo.gapExternal to komodo.gapInternal)
        assertFalse(komodo.isNative)
        assertTrue(komodo.label.contains("Komodo"))
    }

    @Test fun `it is one more profile, after the ones there were`() {
        assertEquals(DerivationProfile.BUILT_INS + komodo, DerivationProfile.RECOVERY)
        assertEquals(7, DerivationProfile.BUILT_INS.size)
        assertTrue(DerivationProfile.BUILT_INS.none { it.isPhraseKey })
    }

    /** A rule that would widen any window it is asked about, and remembers what it was asked. */
    private class Greedy : RecoveryGapRule {
        val asked = mutableListOf<Int>()
        var bound: Pair<Int, Int>? = null
        override fun next(chain: Int, count: Int, highestUsed: Int?): Int { asked += count; return count + 100 }
        override fun outcome(externalCount: Int, internalCount: Int, nextExternal: Int, nextInternal: Int,
            usedExternal: Int?, usedInternal: Int?, round: Int, bound: Int) = RecoveryGapRule.FINISHED
        override fun roundBound(startExternal: Int, startInternal: Int): Int { bound = startExternal to startInternal; return 9 }
    }

    private fun derive(ps: List<DerivationProfile>, phraseKey: Boolean = true) = ps.associateWith { p ->
        when {
            !p.isPhraseKey -> listOf(DerivedAddress("other-${p.label}", 0, 0))
            phraseKey -> listOf(DerivedAddress(dAddress, 0, 0), DerivedAddress(segwitAddress, 0, 0))
            else -> emptyList()
        }
    }

    private val coins = listOf(
        UtxoEntry("aa".repeat(32), 0, 700_000_000L, dAddress, 100L, dScript),
        UtxoEntry("bb".repeat(32), 1, 900_000_000L, segwitAddress, 100L, segwitScript),
    )
    private val book = TxBook().apply { honest(*coins.toTypedArray()) }
    private val answer = mapOf(
        dAddress to ReconcileResult(coins.take(1), book.rawTxs(coins.take(1)), 200L),
        segwitAddress to ReconcileResult(coins.drop(1), book.rawTxs(coins.drop(1)), 200L),
    )

    @Test fun `both addresses are asked about once, in one request, and its window never widens`() = runBlocking {
        val requests = mutableListOf<List<String>>()
        val fake = FakeUtxoSource(answer)
        val source = object : UtxoSource by fake {
            override suspend fun fetchUtxosAnswer(addresses: List<String>): NodeAnswer<ReconcileResult> {
                requests += addresses
                return NodeAnswer.Read(fake.fetchUtxos(addresses)!!)
            }
        }
        val rule = Greedy()
        val service = RecoveryScanService(source, gapRule = rule)
        val done = service.classifyWidening(::derive, outputScripts = { emptySet() }, scriptOf = { null })

        assertEquals("one request for the two addresses", 1, requests.count { dAddress in it })
        assertEquals(listOf(dAddress, segwitAddress), requests.single { dAddress in it })
        assertEquals("the phrase key was asked about as a window", 2 * 7, rule.asked.size)
        assertEquals("the phrase key's window counts in the bound", 200 to 100, rule.bound)
        val found = done.results.single { it.profile.isPhraseKey }
        assertEquals(1_600_000_000L, found.totalSat)
        assertFalse(found.capped)
        assertEquals(listOf(komodo.label), done.nonNativeWithFunds.map { it.profile.label })
        assertFalse(done.phraseKeySkipped)
    }

    @Test fun `with a passphrase it is not looked up, and the answer says so`() = runBlocking {
        val requests = mutableListOf<String>()
        val source = object : UtxoSource {
            override suspend fun fetchUtxos(addresses: List<String>): ReconcileResult { requests += addresses; return ReconcileResult(emptyList(), emptyMap(), 1L) }
        }
        val done = RecoveryScanService(source, gapRule = Greedy())
            .classifyWidening({ derive(it, phraseKey = false) }, outputScripts = { emptySet() }, scriptOf = { null })
        assertTrue(done.phraseKeySkipped)
        assertTrue(requests.none { it == dAddress || it == segwitAddress })
        assertFalse("not looked up is not a network failure", done.anyBackendUnreachable)
    }

    @Test fun `a refusal for size is told apart from a failure, and never read as empty`() = runBlocking {
        val source = object : UtxoSource {
            override suspend fun fetchUtxos(addresses: List<String>): ReconcileResult? = null
            override suspend fun fetchUtxosAnswer(addresses: List<String>) =
                if (dAddress in addresses) NodeAnswer.TooLarge else NodeAnswer.Read(ReconcileResult(emptyList(), emptyMap(), 1L))
        }
        val done = RecoveryScanService(source, gapRule = Greedy()).classifyWidening(::derive, { emptySet() }, { null })
        assertEquals(listOf(komodo.label), done.tooLargeProfileLabels)
        assertTrue(done.unreachableProfileLabels.isEmpty())
        assertTrue(done.anyBackendUnreachable)
        assertFalse(done.allBackendUnreachable)
    }

    /** The phrase scan hands the native the normalised string, and zeroes the 96 bytes it gets. */
    @Test fun `the phrase is normalised before it is hashed, and the secret is zeroed`() = runBlocking {
        var hashed = ""
        val secret = ByteArray(96) { 7 }
        RecoveryScanService(FakeUtxoSource(answer), gapRule = Greedy()).scanPhrase(
            "  Abandon abandon\n ABOUT ", null, digiDollar = false,
            seedOf = { phrase, _ -> hashed = String(phrase); secret },
            derive = { _, ps -> derive(ps) }, outputScripts = { emptySet() }, scriptOf = { null },
        )
        assertEquals("abandon abandon about", hashed)
        assertArrayEquals(ByteArray(96), secret)
    }

    @Test fun `it is swept by the sweep every profile uses, both address types in one transaction`() = runBlocking {
        val signed = mutableListOf<Pair<DerivationProfile, SweepInputs>>()
        val service = LegacySweepService(
            outgoingTxStore = mockk(relaxed = true), walletTxPersister = mockk(relaxed = true),
            assetClassifier = ForeignUtxoAssetClassifier({ error("a parent was fetched: $it") }, { false }, rawOutputScripts = { null },
                txidOf = { String(it) }),
            parents = book.binding,
            signSweep = { seed, profile, inputs, _, _ ->
                assertEquals(96, seed.size)
                signed += profile to inputs
                book.add("signed", listOf(RawTxBinding.Output(0, inputs.totalIn - 36_400L, "00")), inputs.txids.zip(inputs.vouts) { t, v -> "$t:$v" })
                book.hex("signed")
            },
            broadcast = { relay("sent") }, log = {},
            plan = { _, _ -> null }, gate = { app.aroundtheblock.wallet.core.send.SendGate.State.Open }, unsure = UnsureSends(),
        )
        val result = RecoveryScanService.ProfileResult(komodo, listOf(dAddress, segwitAddress),
            derive(listOf(komodo)).getValue(komodo), coins, book.rawTxs(coins))
        val out = service.sweepFromSeed(ByteArray(96), listOf(result), "dgb1qdest").outcomes.single()

        assertEquals("sent", out.txid)
        assertEquals(36_400L, out.feeSat)
        val (profile, inputs) = signed.single()
        assertEquals(DerivationProfile.HMAC_PHRASE, profile.hmacKey)
        assertEquals(listOf(dScript, segwitScript), inputs.scripts)
        assertEquals(listOf(0, 0), inputs.chains)
        assertEquals(listOf(0, 0), inputs.indices)
    }

    /** Neither the phrase nor the secret is logged or made a String where the secret is made and used. */
    @Test fun `the secret is made in one place, and no recovery source turns it into text`() {
        val root = File("src/main/java/app/aroundtheblock/wallet/core")
        val sources = File(root, "recovery").listFiles()!!.toList() + File(root, "WalletManager.kt")
        for (f in sources) {
            for (line in f.readLines()) {
                if (!Regex("""Log\.[a-z]\(|\blog\(""").containsMatchIn(line)) continue
                assertFalse("${f.name}: $line", Regex("""\$\{?(seed|secret|phrase|mnemonic)\b(?!\w*\.size)""").containsMatchIn(line))
            }
        }
        assertEquals(
            "only these derive a recovery secret",
            setOf("WalletManager.kt", "RecoveryScanService.kt", "LegacySweepService.kt"),
            sources.filter { it.readText().contains("NativeBridge.recoverySecretFromPhrase(") }.map { it.name }.toSet(),
        )
    }
}
