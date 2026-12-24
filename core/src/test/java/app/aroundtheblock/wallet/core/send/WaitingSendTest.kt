package app.aroundtheblock.wallet.core.send

import android.content.Context
import app.aroundtheblock.wallet.core.FilePrefs
import app.aroundtheblock.wallet.core.filePrefsContext
import app.aroundtheblock.wallet.core.send.WaitingSends.Phase
import app.aroundtheblock.wallet.core.send.WaitingSends.Signed
import app.aroundtheblock.wallet.core.wallets.WalletScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** TX-QUEUE PR 6 (design 5.3, 5.4, 5.7, 7.1): the waiting send, its store, the restart table and its notices. */
class WaitingSendTest {

    @org.junit.After fun releaseTheWipeGuard() = app.aroundtheblock.wallet.core.WipeGuard.resetForTest()

    @get:Rule val tmp = TemporaryFolder()
    private val scope = WalletScope.legacy(false)
    private val root by lazy { tmp.newFolder() }
    private val pair by lazy { filePrefsContext(root) }
    private val ctx: Context get() = pair.first
    private fun prefs(name: String): FilePrefs = pair.second.prefsFor(name)
    private fun identity(v: String?) = prefs("dgb_wallet_seed").seed("seed_fingerprint_v2", v)
    private fun store(openedFor: String? = null) = WaitingSendStore(ctx, scope, openedFor)
    private fun onDisk() = File(root, "shared_prefs/dgb_waiting_send.xml")

    private val a = tx('a'); private val b = tx('b'); private val c = tx('c')
    private val request = WaitingSend(WaitingSend.Kind.DGB, "dgb1qpayee", 5_000_000_000L, 1_700_000_000_000L, a, note = "rent|june")

    // ── the store ──

    @Test fun `a request round trips, and is on disk when the store answers`() {
        identity("me")
        assertEquals(WaitingSendStore.Stored.STORED, store().store(request))
        assertTrue(onDisk().isFile)
        assertEquals(request, WaitingSendStore(ctx, scope).read().request)
    }

    @Test fun `a second request is refused while one is held, waiting or ready (D4)`() {
        identity("me")
        store().store(request)
        assertEquals(WaitingSendStore.Stored.ONE_IS_WAITING, store().store(request.copy(payee = "dgb1qother")))
        assertEquals("dgb1qpayee", store().read().request?.payee)
    }

    @Test fun `a request that does not land answers so, and leaves nothing in the view`() {
        identity("me")
        prefs("dgb_waiting_send").refuseWrites = true
        assertEquals(WaitingSendStore.Stored.NOT_WRITTEN, store().store(request))
        assertNull(store().read().request)
    }

    @Test fun `load never throws - torn, unknown version, wrong type, random bytes - and says it once`() {
        val rnd = java.util.Random(6)
        // Each is the good request below with one field broken, so each of the request's own checks is pinned.
        // Fields: version|kind|sats|askedAt|flags|behind|signed|signedSats|signedFee|assetId|payee|signedPayee|note
        val fields = listOf("2", "DGB", "5", "7", "", a, "", "", "", "", "dgb1qx", "", "")
        fun with(vararg change: Pair<Int, String>) = fields.toMutableList().apply { change.forEach { (i, v) -> this[i] = v } }.joinToString("|")
        val good = with()
        assertNotNull("the control decodes", WaitingSendStore.decode(good))
        assertNotNull("a signed control decodes", WaitingSendStore.decode(with(6 to b, 7 to "5", 8 to "1", 11 to "dgb1qy")))
        val bad: List<Any?> = listOf(
            "2|DGB|5|", with(0 to "1"), with(0 to "3"), 42L, true, with(1 to "DOGE"), with(2 to "0"), with(3 to "0"), with(4 to "x"),
            with(5 to "abc"), with(6 to "zz"), with(10 to ""), with(10 to "dgb1 qx"), with(1 to "ASSET"),
            // a signed txid without what was approved under it, or that with no txid
            with(6 to b), with(6 to b, 7 to "5", 8 to "1"), with(6 to b, 7 to "0", 8 to "1", 11 to "dgb1qy"),
            with(6 to b, 7 to "5", 8 to "-1", 11 to "dgb1qy"), with(7 to "5"), with(11 to "dgb1qy"),
        ) + List(50) { String(ByteArray(rnd.nextInt(80)).also(rnd::nextBytes), Charsets.ISO_8859_1) }
        for (value in bad) {
            identity("me")
            prefs("dgb_waiting_send").edit().clear().commit()
            prefs("dgb_waiting_send").seed("owner", "me")
            prefs("dgb_waiting_send").seed("request", value)
            val view = store().read()
            assertNull("$value", view.request)
            assertTrue("$value", view.readable)
            assertTrue("told once: $value", view.unreadableRemoved)
            assertFalse("deleted: $value", prefs("dgb_waiting_send").contains("request"))
            assertTrue(store().acknowledge())
            assertFalse(store().read().unreadableRemoved)
        }
    }

    @Test fun `another wallet's request is never shown and is deleted`() {
        identity("me")
        store().store(request)
        identity("someone else")
        assertNull(store().read().request)
        assertTrue(prefs("dgb_waiting_send").all.isEmpty())
    }

    @Test fun `an identity that cannot be read now shows nothing, deletes nothing, and lets no send start`() {
        identity("me")
        store().store(request)
        identity(null)
        val view = store().read()
        assertNull(view.request)
        assertFalse(view.readable)
        assertTrue(prefs("dgb_waiting_send").contains("request"))
        assertFalse(store().allows(b))
        assertEquals(WaitingSendStore.Stored.NOT_WRITTEN, store().store(request))
        assertFalse(store().remove(request.id))
        identity("me")
        assertEquals(request, store().read().request)
    }

    @Test fun `D4 - nothing starts while a request is held but that request's own review`() {
        identity("me")
        assertTrue("none held", store().allows(b))
        store().store(request)
        assertFalse(store().allows(b))
        assertTrue(store().setSigned(request.id, b, "dgb1qpaid", 4L, 1L))
        assertTrue("its own signed txid passes", store().allows(b))
        assertFalse(store().allows(c))
    }

    @Test fun `the signed txid is written once, cleared only for its own txid, and keeps the request from Remove`() {
        identity("me")
        store().store(request)
        assertTrue(store().setSigned(request.id, b, "dgb1qpaid", 4L, 1L))
        assertFalse("a second txid is not written over the first", store().setSigned(request.id, c, "dgb1qpaid", 4L, 1L))
        assertFalse("a signed request is not removed by the user", store().remove(request.id))
        assertFalse(store().clearSigned(c))
        assertTrue(store().clearSigned(b, notFound = true))
        assertEquals(request.copy(notFound = true), store().read().request)
        assertTrue(store().acknowledge())
        assertEquals(request, store().read().request)
        assertTrue(store().remove(request.id))
        assertNull(store().read().request)
    }

    // ── F1: a screen acts only on the request it reviews ──

    @Test fun `R1 removed and R2 stored - R1's approval writes nothing into R2, and R1's screen cannot remove R2`() {
        identity("me")
        store().store(request)
        val r1 = store().read().request!!
        assertTrue(store().remove(r1.id))
        val r2 = request.copy(payee = "dgb1qsecond", askedAtMs = request.askedAtMs + 1)
        store().store(r2)
        assertFalse("R1's approval is not written into R2", store().setSigned(r1.id, b, r1.payee, r1.amount, 1L))
        assertEquals(r2, store().read().request)
        assertFalse("the order then lets R1's send through nothing: R2 has no signed txid", store().allows(b))
        assertFalse("R1's screen cannot remove R2", store().remove(r1.id))
        assertEquals(r2, store().read().request)
    }

    @Test fun `two requests asked in the same millisecond behind the same send are told apart`() {
        val other = request.copy(payee = "dgb1qother")
        assertFalse(request.id == other.id)
        assertFalse(request.id == request.copy(amount = 1L).id)
        assertFalse(WaitingSends.ownReview(request.id, other))
    }

    @Test fun `the own review is the request held now, by its identity`() {
        assertTrue(WaitingSends.ownReview(request.id, request))
        assertFalse(WaitingSends.ownReview(request.id, request.copy(askedAtMs = 2L)))
        assertFalse(WaitingSends.ownReview(request.id, request.copy(behindTxid = b)))
        assertFalse(WaitingSends.ownReview(null, request))
        assertFalse(WaitingSends.ownReview(request.id, null))
    }

    @Test fun `store strips a signed txid and what was approved under it (R7)`() {
        identity("me")
        store().store(request.copy(signedTxid = b, signedPayee = "dgb1qy", signedAmount = 3L, signedFee = 1L))
        assertEquals(request, store().read().request)
        assertTrue("so nothing passes D4 on it", !store().allows(b))
    }

    @Test fun `the restart record is what was signed, not the request the user changed at review`() {
        identity("me")
        store().store(request)
        assertTrue(store().setSigned(request.id, b, "dgb1qchanged", 4_000L, 321L))
        assertNull(WaitingSends.now(ctx, scope, SendGate.State.Open, atTip = true, scan = null, held = { HeldTx.State.VALID }, checked = { false }))
        val record = app.aroundtheblock.wallet.core.OutgoingTxStore(ctx, scope).lookup(b)!!
        assertEquals("dgb1qchanged", record.toAddress)
        assertEquals(4_000L, record.sentSats)
        assertEquals(321L, record.feeSats)
    }

    @Test fun `step 7 deletes the request only for its own txid`() {
        identity("me")
        store().store(request); store().setSigned(request.id, b, "dgb1qpaid", 4L, 1L)
        assertTrue(store().sent(c))
        assertNotNull("another txid's send is not this request's", store().read().request)
        assertTrue(store().sent(b))
        assertNull(store().read().request)
    }

    @Test fun `the history cleared - a held request carries the notice, none held writes no file`() {
        identity("me")
        assertTrue(store().noteHistoryCleared())
        assertFalse(onDisk().exists())
        store().store(request)
        assertTrue(store().noteHistoryCleared())
        assertTrue(store().read().request!!.historyRebuilt)
    }

    @Test fun `a note of the history that does not land says so`() {
        identity("me")
        store().store(request)
        prefs("dgb_waiting_send").refuseWrites = true
        assertFalse(store().noteHistoryCleared())
    }

    @Test fun `the screen's wallet must still be the one running - storing, approving and removing`() {
        identity("me")
        assertEquals(WaitingSendStore.Stored.NOT_WRITTEN, store(openedFor = "another").store(request))
        store().store(request)
        assertFalse(store(openedFor = "another").setSigned(request.id, b, "dgb1qpaid", 4L, 1L))
        assertFalse(store(openedFor = "another").remove(request.id))
        assertTrue(store(openedFor = "me").remove(request.id))
    }

    @Test fun `nothing is written once a wipe has begun`() {
        identity("me")
        app.aroundtheblock.wallet.core.WipeGuard.begin()
        assertEquals(WaitingSendStore.Stored.NOT_WRITTEN, store().store(request))
        assertFalse(onDisk().exists())
    }

    @Test fun `the light check - a valid address and an amount above zero`() {
        assertNotNull(WaitingSend.of(WaitingSend.Ask(WaitingSend.Kind.DGB, "dgb1qx", 1L), a, 1L) { _, _ -> true })
        assertNull(WaitingSend.of(WaitingSend.Ask(WaitingSend.Kind.DGB, "dgb1qx", 0L), a, 1L) { _, _ -> true })
        assertNull(WaitingSend.of(WaitingSend.Ask(WaitingSend.Kind.DGB, "dgb1qx", 1L), a, 1L) { _, _ -> false })
        assertNull(WaitingSend.of(WaitingSend.Ask(WaitingSend.Kind.DGB, "", 1L), a, 1L) { _, _ -> true })
        assertNull("it must name the send it waits behind", WaitingSend.of(WaitingSend.Ask(WaitingSend.Kind.DGB, "dgb1qx", 1L), "x", 1L) { _, _ -> true })
    }

    // ── PR 9: DigiDollar and DigiAsset requests in the same slot ──

    private val dollars = WaitingSend(WaitingSend.Kind.DIGIDOLLAR, "DDpayee", 1_250L, 1_700_000_000_000L, a, note = "rent|june")
    private val asset = WaitingSend(
        WaitingSend.Kind.ASSET, "dgb1qpayee", 150L, 1_700_000_000_000L, a, note = "x|y", assetId = "La5x", decimals = 2, assetName = "CHANG",
    )

    /** What a build before PR 9 (develop at 7785f252d) makes of a stored value: its decode, up to the version check. */
    private fun readByPr6(value: String) = value.split('|', limit = 13).takeIf { it.size == 13 && it[0] == "2" }

    @Test fun `a token request round trips with its own unit, plain and signed`() {
        for (r in listOf(dollars, asset)) {
            identity("me")
            prefs("dgb_waiting_send").edit().clear().commit()
            assertEquals(WaitingSendStore.Stored.STORED, store().store(r))
            assertEquals(r, store().read().request)
            assertTrue(store().setSigned(r.id, b, "paid", 7L, 9L))
            assertTrue(store().noteHistoryCleared())
            assertEquals(r.copy(signedTxid = b, signedPayee = "paid", signedAmount = 7L, signedFee = 9L, historyRebuilt = true), store().read().request)
        }
    }

    @Test fun `a DGB request is stored byte for byte as PR 6 stored it, and PR 6's reads back`() {
        val pr6 = "2|DGB|5000000000|1700000000000||$a|||||dgb1qpayee||rent|june"
        assertEquals(pr6, WaitingSendStore.encode(request))
        assertEquals(request, WaitingSendStore.decode(pr6))
        assertEquals(
            request.copy(signedTxid = b, signedPayee = "dgb1qy", signedAmount = 4L, signedFee = 1L, historyRebuilt = true),
            WaitingSendStore.decode("2|DGB|5000000000|1700000000000|r|$a|$b|4|1||dgb1qpayee|dgb1qy|rent|june"),
        )
        assertNotNull(readByPr6(pr6))
    }

    @Test fun `a build before PR 9 reads a token request as unreadable, never as DGB`() {
        for (r in listOf(dollars, asset)) assertNull(readByPr6(WaitingSendStore.encode(r)))
    }

    @Test fun `each kind has its one version, and a token request with one field broken is no request`() {
        // version|kind|amount|askedAt|flags|behind|signed|signedAmount|signedFee|assetId|decimals|assetName|payee|signedPayee|note
        val fields = listOf("3", "ASSET", "150", "7", "", a, "", "", "", "La5x", "2", "CHANG", "dgb1qx", "", "")
        fun with(vararg change: Pair<Int, String>) = fields.toMutableList().apply { change.forEach { (i, v) -> this[i] = v } }.joinToString("|")
        assertNotNull("the control decodes", WaitingSendStore.decode(with()))
        val dd = arrayOf(1 to "DIGIDOLLAR", 9 to "", 10 to "", 11 to "")
        assertNotNull("the DigiDollar control decodes", WaitingSendStore.decode(with(*dd)))
        val bad = listOf(
            with(1 to "DGB"), with(1 to "DGB", 9 to "", 10 to "", 11 to ""), with(0 to "4"), with(2 to "0"), with(2 to "-1"),
            with(9 to ""), with(9 to "unresolved:u1"), with(9 to "a/b"), with(10 to ""), with(10 to "9"), with(10 to "-1"), with(12 to ""),
            with(*dd, 9 to "La5x"), with(*dd, 10 to "2"), with(*dd, 11 to "x"), with(6 to b), with(7 to "5"),
            // A token kind in the DGB layout is no request either.
            "2|ASSET|150|7||$a||||La5x|dgb1qx||", "2|DIGIDOLLAR|150|7||$a|||||DDx||",
        )
        for (value in bad) assertNull(value, WaitingSendStore.decode(value))
    }

    @Test fun `an issuer's name cannot shift a field`() {
        val named = WaitingSend.of(WaitingSend.Ask(WaitingSend.Kind.ASSET, "dgb1qx", 5L, "La5x", 0, "a|b\n|" + "n".repeat(99)), a, 1L) { _, _ -> true }!!
        assertEquals("ab" + "n".repeat(10) + "…" + "n".repeat(11), named.assetName)
        assertEquals("no text-direction or line separator character", "CHANG", WaitingSend.storedName(" \u202ECH\u2028ANG\u200F "))
        val stored = WaitingSendStore.decode(WaitingSendStore.encode(asset.copy(assetName = "a|b|dgb1qevil")))!!
        assertEquals("dgb1qpayee", stored.payee)
        assertEquals("abdgb1qevil", stored.assetName)
    }

    @Test fun `a name is cut in its middle, with a mark, so names that differ at the end stay different`() {
        val names = listOf("DigiByte Genesis Collection #12", "DigiByte Genesis Collection #13")
        assertEquals(listOf("DigiByte Gen…lection #12", "DigiByte Gen…lection #13"), names.map { WaitingSend.storedName(it) })
        for (max in listOf(24, 48)) {
            val exact = "n".repeat(max)
            assertEquals("not cut, not marked", exact, WaitingSend.storedName(exact, max))
            val cut = listOf("1", "2").map { WaitingSend.storedName(exact + it, max) }
            assertTrue("$cut", cut[0] != cut[1] && cut.all { it.length == max && it.count { c -> c == '…' } == 1 })
            assertEquals("stored and shown again it is the same", cut, cut.map { WaitingSend.storedName(it, max) })
            // Never half of a character.
            for (pad in 0..1) WaitingSend.storedName("x".repeat(pad) + "\uD83E\uDE99".repeat(60), max).let { s ->
                assertEquals(s, String(s.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
            }
        }
    }

    @Test fun `one slot for all three kinds`() {
        for (held in listOf(request, dollars, asset)) for (next in listOf(request, dollars, asset)) {
            identity("me")
            prefs("dgb_waiting_send").edit().clear().commit()
            store().store(held)
            assertEquals(WaitingSendStore.Stored.ONE_IS_WAITING, store().store(next.copy(payee = "other")))
            assertEquals(held, store().read().request)
            assertEquals(SendAdmission.Answer.OneWaiting(held), SendAdmission.answer(true, SendGate.State.Open, waiting = store().read().request))
        }
    }

    @Test fun `the light check is by kind - its own address check, and an asset needs an id and a scale`() {
        val asked = mutableListOf<WaitingSend.Kind>()
        fun of(ask: WaitingSend.Ask) = WaitingSend.of(ask, a, 1L) { kind, _ -> asked += kind; true }
        assertEquals(1_250L, of(WaitingSend.Ask(WaitingSend.Kind.DIGIDOLLAR, " DDx ", 1_250L))?.amount)
        assertNotNull(of(WaitingSend.Ask(WaitingSend.Kind.ASSET, "dgb1qx", 1L, "La5x", 8)))
        assertEquals(listOf(WaitingSend.Kind.DIGIDOLLAR, WaitingSend.Kind.ASSET), asked)
        assertNull(of(WaitingSend.Ask(WaitingSend.Kind.ASSET, "dgb1qx", 1L, "", 0)))
        assertNull("a holding not named yet", of(WaitingSend.Ask(WaitingSend.Kind.ASSET, "dgb1qx", 1L, "unresolved:u1", 0)))
        assertNull(of(WaitingSend.Ask(WaitingSend.Kind.ASSET, "dgb1qx", 1L, "La5x", 9)))
        assertNull(of(WaitingSend.Ask(WaitingSend.Kind.DIGIDOLLAR, "DDx", 0L)))
    }

    @Test fun `a review is only of a request of its kind and asset`() {
        assertTrue(asset.isOf(WaitingSend.Ask(WaitingSend.Kind.ASSET, "elsewhere", 1L, "La5x")))
        assertFalse(asset.isOf(WaitingSend.Ask(WaitingSend.Kind.ASSET, "dgb1qpayee", 150L, "Ua9")))
        assertFalse(asset.isOf(WaitingSend.Ask(WaitingSend.Kind.DGB, "dgb1qpayee", 150L)))
        assertFalse(dollars.isOf(WaitingSend.Ask(WaitingSend.Kind.DGB, "DDpayee", 1_250L)))
        assertFalse("nor are two kinds one request", dollars.id == dollars.copy(kind = WaitingSend.Kind.DGB).id)
        assertFalse(asset.id == asset.copy(assetId = "Ua9").id)
    }

    @Test fun `the restart record names the kind, and no cents or units are recorded as DGB sent`() {
        val records = app.aroundtheblock.wallet.core.OutgoingTxStore(ctx, scope)
        for ((r, txid) in listOf(dollars to b, asset to c)) {
            identity("me")
            store().store(r)
            assertTrue(store().setSigned(r.id, txid, "paid", 777L, 321L))
            assertNull(WaitingSends.now(ctx, scope, SendGate.State.Open, atTip = true, scan = null, held = { HeldTx.State.VALID }, checked = { false }))
        }
        val dd = records.lookup(b)!!
        assertEquals(listOf(0L, 321L, "paid", true, false), listOf(dd.sentSats, dd.feeSats, dd.toAddress, dd.isDigiDollar, dd.isAsset))
        val moved = records.lookup(c)!!
        assertEquals(
            listOf(app.aroundtheblock.wallet.core.asset.send.DA_MARKER_SATS, 321L, "paid", false, true),
            listOf(moved.sentSats, moved.feeSats, moved.toAddress, moved.isDigiDollar, moved.isAsset),
        )
    }

    // ── D4 in the order, through the real store: every path (DGB, DigiDollar, asset, sweep, recovery) ──

    @Test fun `every send through the order is refused while a request is held, even when no screen asked`() {
        identity("me")
        val registered = mutableListOf<String>()
        val native = object : SendOrder.Native {
            override fun txidOf(signedTx: ByteArray) = String(signedTx)
            override fun registerSend(signedTx: ByteArray): Int { registered += String(signedTx); return SendOrder.HELD }
            override fun removeTransaction(txid: String) = true
            override fun mayHold(txid: String) = txid in registered
            override fun holdsValid(txid: String) = txid in registered
            override fun strandedGroup(txid: String, planned: Collection<String>): StrandedGroup? = null
        }
        val source = object : app.aroundtheblock.wallet.core.WalletTxPersister.Source {
            override fun transactionCount() = 1L
            override fun serialized() = byteArrayOf(1, 0, 0, 0, 1, 0, 0, 0, 5, 0, 0, 0, 6, 0, 0, 0, 0x42)
        }
        val persister = app.aroundtheblock.wallet.core.WalletTxPersister(ctx, source, scope = scope)
        assertEquals(WaitingSendStore.Stored.STORED, store().store(request))
        // sendSaved: the asset send, the sweep and the recovery moves; the DGB and DigiDollar sends use the same Saver.Of.
        assertEquals(SendOrder.Outcome.GateRefused, SendOrder.sendSaved(b.toByteArray(), persister, { "x" }, native))
        assertTrue("nothing was registered", registered.isEmpty())
        // The request's own review: its signed txid is written first (step 2), and that one send passes.
        assertTrue(store().setSigned(request.id, b, "dgb1qpaid", 4L, 1L))
        assertTrue(SendOrder.sendSaved(b.toByteArray(), persister, { "x" }, native) is SendOrder.Outcome.Sent)
        assertEquals(listOf(b), registered)
    }

    // ── the restart table of 5.3, by txid ──

    private fun signed(
        r: WaitingSend = request.copy(signedTxid = b),
        rolledBack: Set<String>? = emptySet(),
        held: Map<String, HeldTx.State> = emptyMap(),
        inOrder: Boolean = false,
        checked: Boolean = false,
    ) = WaitingSends.signedState(r, rolledBack, { held[it] ?: HeldTx.State.NOT_HELD }, { inOrder }, { checked })

    @Test fun `no txid - a plain request`() = assertEquals(Signed.Plain, signed(request))

    @Test fun `a txid the wallet holds - the request goes, valid or invalid`() {
        assertEquals(Signed.Held(b), signed(held = mapOf(b to HeldTx.State.VALID)))
        assertEquals(Signed.Held(b), signed(held = mapOf(b to HeldTx.State.INVALID)))
    }

    @Test fun `a txid the wallet does not hold - checking, then not found after the count`() {
        assertEquals(Signed.Checking(b), signed())
        assertEquals(Signed.NotFound(b), signed(checked = true))
        assertEquals("a wallet that cannot be asked frees nothing", Signed.Checking(b), signed(held = mapOf(b to HeldTx.State.UNKNOWN), checked = true))
    }

    @Test fun `a rolled back mark is read first, even when the wallet holds the txid`() {
        assertEquals(Signed.RolledBack(b), signed(rolledBack = setOf(b), held = mapOf(b to HeldTx.State.VALID)))
        assertEquals("marks that cannot be read adopt nothing", Signed.Checking(b), signed(rolledBack = null, held = mapOf(b to HeldTx.State.VALID)))
    }

    @Test fun `a send in its order is left to the order`() =
        assertEquals(Signed.InOrder, signed(inOrder = true, held = mapOf(b to HeldTx.State.VALID)))

    @Test fun `a second send to the same payee for the same amount does not satisfy a request with another txid`() {
        // The wallet holds c, which pays the same address the same amount; the request's own txid b is not held.
        assertEquals(Signed.Checking(b), signed(held = mapOf(c to HeldTx.State.VALID)))
    }

    @Test fun `settling - each row does what the table says, and a held send gets its record first`() {
        val log = mutableListOf<String>()
        val slot = object : WaitingSends.Slot {
            override fun clearSigned(txid: String, notFound: Boolean) = true.also { log += "clear $notFound" }
            override fun sent(txid: String) = true.also { log += "sent" }
        }
        WaitingSends.settle(Signed.RolledBack(b), slot) { log += "record" }
        WaitingSends.settle(Signed.NotFound(b), slot) { log += "record" }
        WaitingSends.settle(Signed.Held(b), slot) { log += "record" }
        assertFalse(WaitingSends.settle(Signed.Checking(b), slot) { log += "record" })
        assertEquals(listOf("clear false", "clear true", "record", "sent"), log)
    }

    @Test fun `the whole table over the store`() {
        identity("me")
        store().store(request); store().setSigned(request.id, b, "dgb1qpaid", 4L, 1L)
        val gate = SendGate.State.Open
        fun now(held: HeldTx.State, checked: Boolean = false) =
            WaitingSends.now(ctx, scope, gate, atTip = true, scan = null, held = { held }, checked = { checked })
        assertEquals(Phase.CHECKING, now(HeldTx.State.NOT_HELD)?.phase)
        assertEquals(Phase.READY, now(HeldTx.State.NOT_HELD, checked = true)?.phase)
        assertTrue(store().read().request!!.notFound)
        store().setSigned(request.id, c, "dgb1qpaid", 4L, 1L)
        assertNull("held: the request goes", now(HeldTx.State.VALID))
        assertNotNull("and the record was written", app.aroundtheblock.wallet.core.OutgoingTxStore(ctx, scope).lookup(c))
    }

    // ── ready, never stored ──

    @Test fun `ready only with the gate open and the wallet at the tip`() {
        assertEquals(Phase.READY, WaitingSends.phase(Signed.Plain, SendGate.State.Open, atTip = true, scan = null))
        assertEquals(Phase.WAITING, WaitingSends.phase(Signed.Plain, SendGate.State.Open, atTip = false, scan = null))
        assertEquals(Phase.WAITING, WaitingSends.phase(Signed.Plain, SendGate.State.Waiting(a, 2), atTip = true, scan = null))
        assertEquals(Phase.WAITING, WaitingSends.phase(Signed.Plain, SendGate.State.HistoryIncomplete, atTip = true, scan = null))
        assertEquals(Phase.WAITING, WaitingSends.phase(Signed.Plain, SendGate.State.Unknown, atTip = true, scan = null))
        for (scan in app.aroundtheblock.wallet.core.sync.AccountScan.SendWait.entries) {
            assertEquals("every review is refused: $scan", Phase.WAITING, WaitingSends.phase(Signed.Plain, SendGate.State.Open, atTip = true, scan = scan))
        }
        assertEquals(Phase.CHECKING, WaitingSends.phase(Signed.Checking(b), SendGate.State.Open, atTip = true, scan = null))
    }

    // ── admission (D4, D5) ──

    @Test fun `a new send is refused while a request is held, even when it is ready (D4)`() {
        val held = SendAdmission.answer(true, SendGate.State.Open, waiting = request)
        assertEquals(SendAdmission.Answer.OneWaiting(request), held)
        assertEquals(SendAdmission.Answer.OneWaiting(request), SendAdmission.answer(true, SendGate.State.Waiting(a, 1), waiting = request))
        assertEquals("a sweep too", SendAdmission.Answer.OneWaiting(request), SendAdmission.answer(true, SendGate.State.Open, spendsWalletCoins = false, waiting = request))
    }

    @Test fun `the request's own review passes when the gate is open, and waits when it is not`() {
        assertEquals(SendAdmission.Answer.Start, SendAdmission.answer(true, SendGate.State.Open, waiting = request, ownRequest = true))
        assertEquals(SendAdmission.Answer.Wait(a, 2), SendAdmission.answer(true, SendGate.State.Waiting(a, 2), waiting = request, ownRequest = true))
        assertEquals(SendAdmission.Answer.HistoryIncomplete, SendAdmission.answer(true, SendGate.State.HistoryIncomplete, waiting = request, ownRequest = true))
    }

    @Test fun `with no request, the answers are those of PR 4`() {
        assertEquals(SendAdmission.Answer.Start, SendAdmission.answer(true, SendGate.State.Open))
        assertEquals(SendAdmission.Answer.Wait(a, 1), SendAdmission.answer(true, SendGate.State.Waiting(a, 1)))
        assertEquals(SendAdmission.Answer.AccountScan, SendAdmission.answer(false, SendGate.State.Open, waiting = request))
    }

    // ── the offer's first line ──

    @Test fun `the offer never shows a count it cannot stand behind`() {
        val one = SendAdmission.Answer.Wait(a, 1)
        val zero = SendAdmission.Answer.Wait(a, 0)
        assertEquals(WaitingSends.OfferLine.CONFIRMING, WaitingSends.offerLine(one, 24_000_000L, atTip = true, rescanning = false))
        assertEquals(WaitingSends.OfferLine.RESCANNING, WaitingSends.offerLine(one, 24_000_000L, atTip = false, rescanning = true))
        assertEquals(WaitingSends.OfferLine.MARK_LOWERED, WaitingSends.offerLine(zero, 24_000_000L, atTip = true, rescanning = true))
        assertEquals(WaitingSends.OfferLine.BEHIND_NO_HEIGHT, WaitingSends.offerLine(zero, 0L, atTip = false, rescanning = false))
        assertEquals(WaitingSends.OfferLine.CONFIRMING, WaitingSends.offerLine(zero, 0L, atTip = true, rescanning = false))
    }

    // ── the notices that need a request (5.7) ──

    private val payeeScript = byteArrayOf(0x00, 0x14, 0x11)
    private val payeeHex = "001411"

    /** The wallet's list (`txid|amount|fee|height|time|sent|received`) and each send's outputs. */
    private class ListedWallet(private val details: String?, private val outs: Map<String, List<String>> = emptyMap()) : WalletSends {
        override fun details(): String? = details
        override fun inputs(txid: String): List<String>? = null
        override fun outputs(txid: String): List<String>? = outs[txid]
        override fun valid(txid: String) = true
        override fun heldHeight(txid: String) = 24_000_000L
        override fun digiDollar(txid: String) = false
        override fun asset(txid: String) = false
        override fun remove(txid: String) = false
    }

    private fun walletWith(vararg rows: Triple<String, Long, String>): WalletSends = ListedWallet(
        rows.joinToString("\n") { (txid, timeS, _) -> "$txid|-1|100|24000000|$timeS|1000|0" },
        rows.associate { (txid, _, script) -> txid to listOf("0|700|$script", "1|300|ffff") },
    )

    @Test fun `the send it waited behind paid the same address - the notice`() {
        val w = walletWith(Triple(a, 1_600_000_000L, payeeHex))
        val n = WaitingSends.notices(request, "dgb1qpayee", w) { payeeScript }
        assertEquals(listOf<WaitingSends.Notice>(WaitingSends.Notice.SameAddress(a, 700L, 1_600_000_000_000L)), n)
    }

    @Test fun `a send registered after the request that paid the address gets the notice, an earlier one or another address none`() {
        val w = walletWith(
            Triple(b, 1_700_000_100L, payeeHex),   // after the request
            Triple(c, 1_600_000_000L, payeeHex),   // before it, and not the one it waited behind
            Triple(tx('d'), 1_700_000_200L, "ffffff"),   // after, another address
        )
        assertEquals(listOf(b), WaitingSends.notices(request, "dgb1qpayee", w) { payeeScript }.map { (it as WaitingSends.Notice.SameAddress).txid })
    }

    /** #365 merge review: Cancel (PR 8) and the waiting send in one build. */
    private fun cancelled(txid: String, by: String) = SendMarks.View(cancels = listOf(SendMarks.Cancel(SendMarks.Mark(SendMarks.Kind.CANCELLED, txid), cancelTxid = by, saved = true)))

    @Test fun `a request behind a cancel - the cancelled send that confirmed after all gets the notice, whatever its block's time`() {
        val behindCancel = request.copy(behindTxid = c)
        val w = walletWith(Triple(a, 1_600_000_000L, payeeHex))
        assertEquals(listOf(a), WaitingSends.notices(behindCancel, "dgb1qpayee", w, cancelled(a, by = c)) { payeeScript }.map { (it as WaitingSends.Notice.SameAddress).txid })
        assertEquals("another send's cancel says nothing", emptyList<WaitingSends.Notice>(), WaitingSends.notices(behindCancel, "dgb1qpayee", w, cancelled(a, by = b)) { payeeScript })
    }

    @Test fun `a send stopped for good paid nobody, an undecided or a confirmed one is still said`() {
        val relayedBack = ListedWallet("$a|-1|100|${Int.MAX_VALUE}|1600000000|1000|0", mapOf(a to listOf("0|700|$payeeHex")))
        val stopped = SendMarks.View(marks = listOf(SendMarks.Mark(SendMarks.Kind.CANCELLED, a)))
        fun said(w: WalletSends, v: SendMarks.View?) = WaitingSends.notices(request, "dgb1qpayee", w, v) { payeeScript }.size
        assertEquals(0, said(relayedBack, stopped))
        assertEquals("its cancel is undecided", 1, said(relayedBack, cancelled(a, by = c)))
        assertEquals("marks not read", 1, said(relayedBack, null))
        assertEquals("the chain has it", 1, said(walletWith(Triple(a, 1_600_000_000L, payeeHex)), stopped))
    }

    /** A wallet whose one listed send, [a], is a token transfer paying [script] with [sats]. */
    private inner class TokenWallet(val dd: Boolean, val cents: Long?, val sats: Long, val broken: Boolean = false) : WalletSends by walletWith(Triple(a, 1_600_000_000L, payeeHex)) {
        override fun outputs(txid: String) = listOf("0|$sats|$payeeHex", "1|0|ffff")
        override fun digiDollar(txid: String) = if (broken) throw IllegalStateException() else dd
        override fun asset(txid: String) = !dd
        override fun digiDollarCents(txid: String) = cents
    }

    @Test fun `an earlier DigiDollar payment to the address is said, though its output holds no satoshis (PR 9)`() {
        fun said(w: WalletSends) = WaitingSends.notices(dollars, "DDpayee", w) { payeeScript }
        val at = 1_600_000_000_000L
        assertEquals(listOf<WaitingSends.Notice>(WaitingSends.Notice.SameAddress(a, 1_250L, at, SendMarks.What.DIGIDOLLAR)), said(TokenWallet(dd = true, cents = 1_250L, sats = 0L)))
        assertEquals("cents not told", listOf<WaitingSends.Notice>(WaitingSends.Notice.SameAddress(a, 0L, at, SendMarks.What.DIGIDOLLAR)), said(TokenWallet(dd = true, cents = null, sats = 0L)))
        assertEquals("an asset's marker is not an amount", listOf<WaitingSends.Notice>(WaitingSends.Notice.SameAddress(a, 0L, at, SendMarks.What.ASSET)), said(TokenWallet(dd = false, cents = null, sats = 600L)))
        assertEquals(listOf<WaitingSends.Notice>(WaitingSends.Notice.CouldNotCheck), said(TokenWallet(dd = true, cents = 1L, sats = 0L, broken = true)))
    }

    /**
     * Fixed vectors, made by the core's own encoder. The first two are in this repository: `base58_strict_alphabet_kat`
     * (both networks, one key) and `digidollar_addr_encode_kat`. The last two, a key that begins with zero bytes, were
     * written by BRDigiDollarAddressEncode at core 498c988, built on the host as that KAT is, and read back by its decoder.
     */
    @Test fun `a DigiDollar address is paid at its taproot key's script`() {
        val key = "dcea6096993f4781402e763c9d360979c3cf66a43818c95b9087f088cf62631b"
        val zeros = "0000000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d"
        for ((address, output) in listOf(
            "DD2vBgrmGBn24DJwiPdB49Wjuz9x2hpLDeVC7fCoJqwPY3aRPZkP" to key,
            "TD2z1nkvxPfrny6TNBnukvzrK1kGGens8Ds4NNLWUrFPc6H8ZXoC" to key,
            "DD1EthPTuJt5WGyEh65Dax1bNLWCPLnJFEaSpfQm5zE8fqXhUQSm" to zeros,
            "TD1JioHdbWmvF2kkLtExHjVhmN6WdHkq9oxK5NYUFzY8jtEFG1v5" to zeros,
        )) {
            assertEquals("5120$output", PayeeScript.of(address, { null }, { true })?.joinToString("") { "%02x".format(it) })
            assertNull("not an address of either kind", PayeeScript.of(address, { null }, { false }))
        }
        org.junit.Assert.assertArrayEquals("the core's script first", payeeScript, PayeeScript.of("dgb1qpayee", { payeeScript }, { throw AssertionError("asked") }))
    }

    @Test fun `a check that cannot be made says so - no address script, no list, an unreadable row, unreadable outputs`() {
        val w = walletWith(Triple(a, 1_600_000_000L, payeeHex))
        val unchecked = WaitingSends.Notice.CouldNotCheck
        assertEquals(listOf<WaitingSends.Notice>(unchecked), WaitingSends.notices(request, "dgb1qpayee", w) { null })
        assertEquals(listOf<WaitingSends.Notice>(unchecked), WaitingSends.notices(request, "dgb1qpayee", w) { throw IllegalStateException() })
        assertEquals(listOf<WaitingSends.Notice>(unchecked), WaitingSends.notices(request, "dgb1qpayee", ListedWallet(details = null)) { payeeScript })
        assertEquals(listOf<WaitingSends.Notice>(unchecked), WaitingSends.notices(request, "dgb1qpayee", ListedWallet("$a|-1|100|1|1600000000|x|0", emptyMap())) { payeeScript })
        assertEquals(listOf<WaitingSends.Notice>(unchecked), WaitingSends.notices(request, "dgb1qpayee", ListedWallet("$a|-1|100|1|1600000000|1000|0", emptyMap())) { payeeScript })
    }

    // ── F3: the shortfall counts the fee ──

    @Test fun `the shortfall includes the network fee`() {
        val coins = "$a|0|1000000|00\n$b|1|1000000|00"
        val short = WaitingSends.shortfall(2_000_000L, coins)!!
        assertTrue("the fee is counted: $short", short > 0L)
        assertEquals((11L + 2 * 148L + 2 * 34L) * 100_000L / 1000L, short)
        assertTrue(WaitingSends.shortfall(1_000_000L, coins)!! < 0L)
        assertNull(WaitingSends.shortfall(1L, null))
        assertNull(WaitingSends.shortfall(1L, "$a|0|x|00"))
    }

    @Test fun `a review opens only on a ready request`() {
        assertTrue(WaitingSends.reviewOpens(Phase.READY))
        for (p in listOf(Phase.WAITING, Phase.CHECKING, Phase.SENDING)) assertFalse("$p", WaitingSends.reviewOpens(p))
    }

    @Test fun `the history rebuilt while it waited - the notice`() {
        val w = walletWith()
        assertEquals(listOf<WaitingSends.Notice>(WaitingSends.Notice.HistoryRebuilt), WaitingSends.notices(request.copy(historyRebuilt = true), "dgb1qpayee", w) { payeeScript })
        assertEquals(emptyList<WaitingSends.Notice>(), WaitingSends.notices(request, "dgb1qpayee", w) { payeeScript })
    }

    // ── what a notification said (PR 10) ──

    @Test fun `ready is noted as said for the request it was said of, and for no other`() {
        identity("me")
        assertFalse("nothing is held", store().tellReady(request.id))
        assertFalse(onDisk().exists())
        store().store(request)
        assertFalse(store().tellReady(request.copy(askedAtMs = 5L).id))
        assertFalse(store().read().readyTold)
        assertTrue(store().tellReady(request.id))
        assertFalse("a second look at once", store().tellReady(request.id))
        val v = WaitingSendStore(ctx, scope).read()
        assertTrue(v.readyTold)
        assertEquals("the request itself is unchanged", request, v.request)
        store().noteHistoryCleared()
        assertTrue("the same request still", store().read().readyTold)
        assertTrue("another request's", store().untellReady(request.copy(askedAtMs = 5L).id))
        assertTrue(store().read().readyTold)
        for (time in 1..3) {
            assertTrue(store().untellReady(request.id))
            assertEquals("time $time", time == 3, store().read().readyTold)   // three times in all
            if (time < 3) assertTrue(store().tellReady(request.id))
        }
        assertTrue(store().remove(request.id))
        store().store(request.copy(askedAtMs = 9L))
        assertFalse("a new request is told of again", store().read().readyTold)
        app.aroundtheblock.wallet.core.WipeGuard.begin()
        assertFalse(store().tellReady(request.copy(askedAtMs = 9L).id))
    }
}
