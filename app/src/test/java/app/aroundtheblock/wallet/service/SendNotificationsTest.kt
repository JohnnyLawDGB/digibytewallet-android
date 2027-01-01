package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.SendClocks
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.core.send.UnconfirmedSends
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.send.WaitingSendStore
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.core.send.WaitingSends.Phase
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.service.SendNotifications.Kind
import app.aroundtheblock.wallet.service.SendNotifications.Word
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TX-QUEUE PR 10 (design 5.4 (d), 6.2, 9.2 A): when each notification is shown, that it is shown once, and when it goes. */
class SendNotificationsTest {

    @After fun releaseTheWipeGuard() = WipeGuard.resetForTest()

    private val a = "a".repeat(64); private val b = "b".repeat(64); private val c = "c".repeat(64)

    private class FakeShade : SendNotifications.Shade {
        val up = mutableSetOf<Kind>()
        val shows = mutableListOf<Kind>()
        val texts = mutableListOf<Int>()
        var onShow: () -> Unit = {}
        var allowed = true
        override fun allowed(channel: String) = allowed
        override fun shown(kind: Kind) = kind in up
        override fun show(kind: Kind, text: Int) { up += kind; shows += kind; texts += text; onShow() }
        override fun withdraw(kind: Kind) { up -= kind }
    }
    private val shade = FakeShade()
    /** Each look comes a poll later. The object's back-off is by this clock too, so it starts past any earlier test's. */
    private var now = clock.addAndGet(1_000_000L)
    private companion object { val clock = java.util.concurrent.atomic.AtomicLong() }
    private fun settle(kind: Kind, word: Word, maySay: Boolean = true) { now += 10_000L; SendNotifications.settle(kind, word, shade, now, maySay) }

    // ── ready ──

    private val request = WaitingSend(WaitingSend.Kind.DGB, "dgb1qpayee", 5L, 7L, a)
    private var told = false
    private var untold = 0
    private fun view(r: WaitingSend? = request, readable: Boolean = true) = WaitingSendStore.View(r, readable, readyTold = told)
    private fun status(phase: Phase, gate: SendGate.State = SendGate.State.Open, scan: AccountScan.SendWait? = null) = WaitingSends.Status(request, phase, gate, scan)
    private fun lookReady(view: WaitingSendStore.View, status: WaitingSends.Status?, readFirst: Boolean = false, lands: Boolean = true) =
        settle(Kind.READY, SendNotifications.ready(view, status, { readFirst },
            tell = { id -> assertEquals(request.id, id); lands.also { told = told || it } },
            untell = { id -> assertEquals(request.id, id); untold++; told = false; true }))

    @Test fun `ready is said once, at the phase the screens call ready and no other`() {
        for (p in Phase.entries - Phase.READY) lookReady(view(), status(p))
        lookReady(view(), null)
        assertTrue(shade.shows.isEmpty())
        lookReady(view(), status(Phase.READY))
        assertEquals(setOf(Kind.READY), shade.up)
        shade.up.clear()   // swiped away; and the mark is on disk, so a new process reads the same
        repeat(3) { lookReady(view(), status(Phase.READY)) }
        assertEquals(listOf(Kind.READY), shade.shows)
    }

    @Test fun `with something to read first it says that a review is needed, once, with the same mark`() {
        lookReady(view(), status(Phase.READY), readFirst = true)
        assertEquals(listOf(R.string.notif_send_review), shade.texts)
        assertTrue(told)
        shade.up.clear()
        lookReady(view(), status(Phase.READY), readFirst = true)
        lookReady(view(), status(Phase.READY), readFirst = false)
        assertEquals("the notice was read, or its card cleared: the same request", 1, shade.shows.size)
        told = false
        for (p in Phase.entries - Phase.READY) lookReady(view(), status(p), readFirst = true)
        assertEquals(1, shade.shows.size)
        lookReady(view(), status(Phase.READY))
        assertEquals(R.string.notif_send_ready, shade.texts.last())
    }

    @Test fun `without its mark on disk nothing is shown, and the store is left alone for a minute`() {
        var tries = 0
        fun look() = settle(Kind.READY, Word(say = { 1 }, stands = false, tell = { tries++; false }))
        repeat(6) { look() }          // a minute of polls
        assertEquals(1, tries)
        look()
        assertEquals(2, tries)
        assertTrue(shade.shows.isEmpty())
        // The mark's taking back is held off by the same clock, and the notification goes all the same.
        shade.up += Kind.LATE; var backs = 0
        repeat(6) { settle(Kind.LATE, Word(say = { null }, stands = false, tell = { true }, untell = { backs++; false })) }
        assertEquals(1, backs); assertTrue(shade.up.isEmpty())
    }

    @Test fun `ready is withdrawn when the request goes, is being sent, the gate closes or a scan is owed, and is then said again`() {
        val waiting = SendGate.State.Waiting(b, 1)
        val gone: List<() -> Unit> = listOf(
            { lookReady(view(r = null), null) },
            { lookReady(view(), status(Phase.SENDING)) },
            { lookReady(view(), status(Phase.CHECKING)) },
            { lookReady(view(), status(Phase.WAITING, waiting)) },
            { lookReady(view(), status(Phase.WAITING, scan = AccountScan.SendWait.SCAN_OWED)) },
            { lookReady(view(), status(Phase.WAITING, scan = AccountScan.SendWait.SEARCHING)) },
        )
        for ((i, go) in gone.withIndex()) {
            told = true; shade.up += Kind.READY
            go()
            assertTrue("case $i", shade.up.isEmpty())
            if (i > 0) assertFalse("case $i", told)   // with no request, its mark goes when another is stored
        }
        lookReady(view(), status(Phase.READY))
        repeat(3) { lookReady(view(), status(Phase.READY)) }
        assertEquals(setOf(Kind.READY), shade.up)
        assertEquals(1, shade.shows.size)
    }

    @Test fun `ready stays while the wallet only cannot check it now`() {
        told = true; shade.up += Kind.READY
        lookReady(view(), status(Phase.READY))
        lookReady(view(), status(Phase.WAITING))                              // behind the tip, the gate still open
        lookReady(view(), status(Phase.WAITING, scan = AccountScan.SendWait.UNREADABLE))
        lookReady(view(), null)
        told = false; lookReady(view(r = null, readable = false), null)
        assertEquals(setOf(Kind.READY), shade.up)
        assertTrue(shade.shows.isEmpty())
        assertEquals("and the mark stays", 0, untold)
    }

    @Test fun `a start says nothing again of a send that was ready all along`() {
        lookReady(view(), status(Phase.READY))
        val start = listOf(
            status(Phase.WAITING, SendGate.State.Unknown),
            status(Phase.WAITING, SendGate.State.HistoryIncomplete, AccountScan.SendWait.RESTART),
            status(Phase.WAITING, SendGate.State.HistoryIncomplete),
            status(Phase.WAITING, scan = AccountScan.SendWait.RESTART),
        )
        for ((i, s) in start.withIndex()) {
            shade.up += Kind.READY
            lookReady(view(), s)
            assertTrue("step $i: not said while it cannot be reviewed", shade.up.isEmpty())
        }
        lookReady(view(), status(Phase.WAITING))        // behind the tip
        repeat(3) { lookReady(view(), status(Phase.READY)) }
        assertEquals(listOf(Kind.READY), shade.shows)
        assertEquals(0, untold)
    }

    // ── not confirmed yet ──

    /** The marks file, as its view: what it round-trips is SendMarksTest's. */
    private var acks = setOf<String>()
    private var cancels = listOf<SendMarks.Cancel>()
    private var saidOf = mapOf<String, Int>()
    private fun marks(readable: Boolean = true) = SendMarks.View(acks = acks, cancels = cancels, told = saidOf, readable = readable)
    private fun tellLate(txids: Collection<String>, unconfirmed: (String) -> Boolean = { true }): Boolean {
        assertTrue("it is asked again", txids.all(unconfirmed))
        saidOf = saidOf + txids.map { "told.late.$it" to 1 }
        return true
    }
    private fun untellLate(notSo: Collection<String>, gone: Collection<String>) =
        true.also { saidOf = saidOf + notSo.map { "told.late.$it" to -1 } - gone.map { "told.late.$it" }.toSet() }
    private fun tellLost(txids: Collection<String>) = true.also { saidOf = saidOf + txids.map { "told.lost.$it" to 1 } }
    private fun untellLost(txids: Collection<String>) = true.also { saidOf = saidOf + txids.map { "told.lost.$it" to -1 } }
    private fun cancel(txid: String, by: String) { cancels = cancels + SendMarks.Cancel(SendMarks.Mark(SendMarks.Kind.NOTE, txid), cancelTxid = by, saved = true) }
    private val held = mutableMapOf<String, Long>()
    private val placing = mutableSetOf<String>()
    private fun heldOf(txid: String) = held[txid] ?: HeldTx.NOT_HELD
    private fun shown(vararg s: Pair<String, UnconfirmedSendState>) = s.associate { (t, st) -> t to UnconfirmedSends.Shown(st, emptyList()) }
    private fun lookLate(shown: Map<String, UnconfirmedSends.Shown>) =
        settle(Kind.LATE, SendNotifications.late(marks(), shown, ::heldOf, ::tellLate, ::untellLate, placing = { it in placing }))

    @Test fun `not confirmed is said once per send, only in the state the screens call so`() {
        held[a] = 0L; held[b] = 0L
        for (s in UnconfirmedSendState.entries - UnconfirmedSendState.NOT_CONFIRMED) lookLate(shown(a to s))
        lookLate(emptyMap())
        assertTrue(shade.shows.isEmpty())
        repeat(3) { lookLate(shown(a to UnconfirmedSendState.NOT_CONFIRMED)) }
        assertEquals(listOf(Kind.LATE), shade.shows)
        lookLate(shown(a to UnconfirmedSendState.NOT_CONFIRMED, b to UnconfirmedSendState.NOT_CONFIRMED))
        assertEquals("another send is another cause", listOf(Kind.LATE, Kind.LATE), shade.shows)
        held[c] = 500L
        lookLate(shown(c to UnconfirmedSendState.NOT_CONFIRMED))
        assertEquals("a height since the look", 2, shade.shows.size)
    }

    @Test fun `not confirmed is not said of a cancel`() {
        cancel(a, by = c)
        held[c] = 0L
        lookLate(shown(c to UnconfirmedSendState.NOT_CONFIRMED))
        assertTrue(shade.shows.isEmpty())
    }

    @Test fun `not confirmed goes with a height, a conflict, a removal or a server's report, and stays through a pause`() {
        fun up() { held[a] = 0L; tellLate(listOf(a)); shade.up += Kind.LATE }
        for (answer in listOf(900L, HeldTx.INVALID, HeldTx.NOT_HELD)) {
            up(); held[a] = answer; lookLate(emptyMap())
            assertTrue("$answer", shade.up.isEmpty())
            assertEquals("$answer: nothing is kept of a send that is gone", answer != HeldTx.NOT_HELD, "told.late.$a" in saidOf)
            assertTrue(marks().lateTold.isEmpty())
        }
        up(); lookLate(shown(a to UnconfirmedSendState.REPORTED_CONFIRMED))
        assertTrue(shade.up.isEmpty())
        repeat(3) { lookLate(shown(a to UnconfirmedSendState.NOT_CONFIRMED)) }
        assertEquals("the server was wrong: said again, once", listOf(Kind.LATE), shade.shows)
        shade.shows.clear()
        up(); lookLate(emptyMap())                                            // the 20 blocks started again
        held[a] = HeldTx.UNKNOWN; lookLate(emptyMap())
        lookLate(shown(a to UnconfirmedSendState.CANNOT_CHECK))
        assertEquals(setOf(Kind.LATE), shade.up)
        assertTrue(shade.shows.isEmpty())
    }

    @Test fun `a send its in-flight record still names is not gone`() {
        held[a] = 0L; lookLate(shown(a to UnconfirmedSendState.NOT_CONFIRMED))
        held[a] = HeldTx.NOT_HELD; placing += a; lookLate(emptyMap())           // a start, above the checkpoint limit
        assertEquals(setOf(a), marks().lateTold)
        held[a] = 0L; placing.clear(); lookLate(shown(a to UnconfirmedSendState.NOT_CONFIRMED))
        assertEquals(listOf(Kind.LATE), shade.shows)
        held[a] = HeldTx.NOT_HELD; lookLate(emptyMap())
        assertTrue(marks().lateNoted.isEmpty())
        assertTrue(flat("service/SendNotifications.kt").contains("placing = { txid -> InFlightSend.sweepWaits(inFlight, txid) { false } }"))
    }

    // ── a cancel that lost ──

    private fun lookLost() = settle(Kind.LOST, SendNotifications.lost(marks(), ::heldOf, ::tellLost, ::untellLost))

    @Test fun `a cancelled send is said to be paid once, when the wallet has it in a block`() {
        cancel(a, by = c)
        for (answer in listOf(HeldTx.NOT_HELD, 0L, HeldTx.INVALID, HeldTx.UNKNOWN)) { held[a] = answer; lookLost() }
        assertTrue(shade.shows.isEmpty())
        held[a] = 900L
        repeat(3) { lookLost() }
        assertEquals(listOf(Kind.LOST), shade.shows)
        assertEquals(setOf(Kind.LOST), shade.up)
    }

    @Test fun `it goes when the card is cleared or the block is gone, and stays when the wallet cannot be asked`() {
        cancel(a, by = c); held[a] = 900L; lookLost()
        held[a] = HeldTx.UNKNOWN; lookLost()
        settle(Kind.LOST, SendNotifications.lost(marks(readable = false), ::heldOf, ::tellLost, ::untellLost))
        assertEquals(setOf(Kind.LOST), shade.up)
        assertEquals(setOf(a), marks().lostTold)
        held[a] = 0L; lookLost()                                              // its block was reorganised away
        assertTrue(shade.up.isEmpty())
        held[a] = 901L; repeat(3) { lookLost() }
        assertEquals("so again, and said again once", setOf(Kind.LOST), shade.up)
        assertEquals(2, shade.shows.size)
        acks = acks + "ack.lost.$a"; repeat(2) { lookLost() }
        assertTrue(shade.up.isEmpty())
        cancel(b, by = c); held[b] = 901L; acks = acks + "ack.lost.$b"; lookLost()
        assertEquals("a card already cleared is not said", 2, shade.shows.size)
    }

    @Test fun `what stopped being so is noted with nothing on the shade, and with the app open`() = runBlocking {
        cancel(a, by = c); held[a] = 900L; lookLost(); shade.up.clear()        // swiped away
        held[a] = 0L; lookLost()
        held[a] = 901L; lookLost()
        assertEquals(2, shade.shows.size)
        SendNotifications.whileOnScreen(shade) {
            lookLost()
            assertEquals("the app took it away: that keeps the mark", setOf(a), marks().lostTold)
            held[a] = 0L; lookLost()
            assertTrue(marks().lostTold.isEmpty())
            held[a] = 902L; lookLost()
        }
        assertEquals(2, shade.shows.size)
        lookLost()
        assertEquals(3, shade.shows.size)
    }

    // ── the app on screen, a wipe ──

    private var wrote = 0
    private val due get() = Word(say = { 1 }, stands = false, tell = { wrote++; true })

    @Test fun `with the app on screen nothing is shown and nothing is used up, and what was up goes`() = runBlocking {
        shade.up += Kind.entries - Kind.TOR_DIRECT
        SendNotifications.whileOnScreen(shade) {
            assertTrue("withdrawn on opening", shade.up.isEmpty())
            settle(Kind.LATE, due)
            // A rotation: the new activity's stay begins before the old one's ends.
            SendNotifications.whileOnScreen(shade) {}
            settle(Kind.LATE, due)
            assertEquals(0, wrote)
        }
        assertTrue(shade.shows.isEmpty())
        settle(Kind.LATE, due)
        assertEquals(listOf(Kind.LATE), shade.shows)
    }

    @Test fun `once a wipe has begun nothing is shown, and one shown as it began goes`() {
        shade.onShow = { WipeGuard.begin() }
        settle(Kind.READY, due)
        assertTrue(shade.up.isEmpty())
        settle(Kind.LATE, due)
        assertEquals(1, shade.shows.size)
    }

    // ── Tor failed and the app connects directly ──

    private fun tor(direct: Boolean) = SendNotifications.torDirect(shade, direct)
    private fun banner() = SendNotifications.BannerSight({ SendNotifications.torBannerShown(shade) }, SendNotifications::torBannerGone)
    private val saidOnce = listOf(Kind.TOR_DIRECT)

    @After fun torIsBack() = tor(direct = false)

    @Test fun `a Tor fallback is said once for each, with the app not on screen`() {
        tor(direct = false)   // the flag as it starts
        assertTrue(shade.shows.isEmpty())
        repeat(3) { tor(direct = true) }
        assertEquals(saidOnce, shade.shows)
        assertEquals(listOf(R.string.notif_tor_direct), shade.texts)
        tor(direct = false)
        assertTrue("Tor is back, or was turned off", shade.up.isEmpty())
        tor(direct = true)
        assertEquals("another fallback", 2, shade.shows.size)
    }

    /** Settings, Send, an asset, the PIN screen: the app is open and the banner is on none of them. */
    @Test fun `on another screen, or with the app locked, the notification says it and stays until the banner is seen`() = runBlocking {
        SendNotifications.whileOnScreen(shade) {
            tor(direct = true)
            assertEquals(saidOnce, shade.shows)
        }
        SendNotifications.whileOnScreen(shade) { assertEquals("opening the app is not seeing it", setOf(Kind.TOR_DIRECT), shade.up) }
        val b = banner().apply { started = true }
        assertEquals("not scrolled into view yet", setOf(Kind.TOR_DIRECT), shade.up)
        b.placed = true
        assertTrue("the banner says it now", shade.up.isEmpty())
        b.started = false
        tor(direct = true)
        assertEquals(saidOnce, shade.shows)
    }

    @Test fun `with the banner in view nothing is shown, and leaving the wallet screen does not say it again`() {
        val b = banner().apply { started = true; placed = true }   // drawn from the same flag, maybe before the service's look
        tor(direct = true)
        b.started = false
        tor(direct = true)
        assertTrue(shade.shows.isEmpty())
        // In the background the old banner is still composed, but not seen: a new fallback is said.
        tor(direct = false); tor(direct = true)
        assertEquals(saidOnce, shade.shows)
        b.started = true
        assertTrue(shade.up.isEmpty())
        b.started = false
    }

    @Test fun `a banner seen for a moment after its fallback is over tells of no later one`() {
        tor(direct = true); tor(direct = false)
        banner().apply { started = true; placed = true; started = false }
        tor(direct = true)
        assertEquals(2, shade.shows.size)
    }

    @Test fun `the banner is in view only while its screen is started and it is in the window, each once`() {
        val seen = mutableListOf<String>()
        val b = SendNotifications.BannerSight({ seen += "shown" }, { seen += "gone" })
        b.placed = true; assertTrue(seen.isEmpty())
        repeat(2) { b.started = true }
        b.placed = false; b.placed = true
        repeat(2) { b.started = false }
        assertEquals(listOf("shown", "gone", "shown", "gone"), seen)
    }

    @Test fun `with its channel switched off the fallback is not counted as told, and nothing is shown during a wipe`() {
        shade.allowed = false
        tor(direct = true)
        shade.allowed = true
        tor(direct = true)
        assertEquals(saidOnce, shade.shows)
        tor(direct = false)
        shade.onShow = { WipeGuard.begin() }
        tor(direct = true)
        assertTrue("a wipe began as it was shown", shade.up.isEmpty())
        tor(direct = false); tor(direct = true)
        assertEquals(2, shade.shows.size)
    }

    @Test fun `the Tor word follows the banner's flag, in one place, on its own channel`() {
        val sync = flat("service/SyncService.kt")
        assertTrue(sync.contains("_torFailureActive.collect { direct -> runCatching { SendNotifications.torDirect(this@SyncService, direct) }"))
        assertEquals(1, Regex("SendNotifications\\.torDirect\\(").findAll(sync).count())
        val screen = flat("ui/wallet/WalletScreen.kt").substringAfter("private fun TorFailureBanner(")
        assertTrue(screen.contains("sight.started = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)"))
        assertTrue(screen.contains("onDispose { lifecycle.removeObserver(observer); sight.started = false }"))
        assertTrue(screen.contains(".onGloballyPositioned { sight.placed = !it.boundsInWindow().isEmpty }"))
        assertEquals(SendNotifications.TOR_CHANNEL_ID, Kind.TOR_DIRECT.channel)
        assertTrue((Kind.entries - Kind.TOR_DIRECT).all { it.channel == SendNotifications.CHANNEL_ID })
        assertTrue(flat("service/SendNotifications.kt").contains("NotificationCompat.Builder(app, kind.channel)"))
    }

    // ── how it is wired, and what it says ──

    private val root = "src/main/java/app/aroundtheblock/wallet"
    private fun flat(path: String) = KotlinSourceGate.of(File("$root/$path").readText()).code.replace(Regex("\\s+"), " ")

    @Test fun `it is driven by the poll's look alone, and only the open activity holds it back`() {
        val callers = File(root).walkTopDown().filter { it.extension == "kt" }
            .filter { KotlinSourceGate.of(it.readText()).calls("SendNotifications.look").isNotEmpty() }.map { it.name }.toList()
        assertEquals(listOf("UnconfirmedSendsWatch.kt"), callers)
        val watch = flat("service/UnconfirmedSendsWatch.kt")
        assertTrue(watch.contains("suspend fun whileOpen(context: Context) = SendNotifications.whileOnScreen(context) {"))
        val code = flat("service/SendNotifications.kt")
        for (own in listOf("delay(", "launch", "AlarmManager", "WorkManager", "startForeground", "WakeLock", "setTimeoutAfter", "setFullScreenIntent")) {
            assertFalse(own, code.contains(own))
        }
        assertTrue(code.contains("val maySay = !quiet() && shade.allowed()"))
        assertEquals("each kind is held to it", 3, Regex("shade, nowMs, maySay\\)").findAll(code).count())
        assertTrue("the banner's rule", code.contains("{ readsFirst(app, it) }"))
        assertTrue(flat("service/SyncService.kt").contains("createNotificationChannel() SendNotifications.createChannel(this)"))
    }

    @Test fun `with notifications switched off nothing is said and nothing is used up`() {
        settle(Kind.LATE, due, maySay = false)
        assertEquals(0, wrote); assertTrue(shade.shows.isEmpty())
    }

    @Test fun `the background worker looks once, after its save and before its peers go, and waits a moment at most`() {
        val worker = flat("service/SyncWorker.kt")
        val save = worker.indexOf("persistCheckpoint()"); val look = worker.indexOf("UnconfirmedSendsWatch.lookOnce(applicationContext)")
        assertTrue(save in 1 until look && look < worker.indexOf("NativeBridge.stopSync()"))
        val watch = flat("service/UnconfirmedSendsWatch.kt")
        assertTrue(watch.contains("suspend fun lookOnce(context: Context) { val look = scope.launch { look(context) } withTimeoutOrNull(LOOK_ONCE_MS) { look.join() } }"))
        assertTrue(watch.contains("LOOK_ONCE_MS = 2_000L"))
    }

    /** The worker's look comes minutes after the last one: whatever the clock had counted, no send is late on it. */
    @Test fun `a look after a pause calls no send late`() {
        for (atTip in listOf(true, false)) {
            val clocks = SendClocks()
            var t = 0L
            for (h in 0L..25L) { clocks.look(t, atTip = true, verified = 1000L + h, sends = setOf(a)); t += 15_000L }
            assertTrue(clocks.overdue(a))
            clocks.look(t + 15 * 60_000L, atTip, verified = 1100L, sends = setOf(a))
            assertFalse(clocks.overdue(a))
        }
        val fresh = SendClocks()
        fresh.look(0L, atTip = true, verified = 1000L, sends = setOf(a))
        assertFalse(fresh.overdue(a))
    }

    @Test fun `it is quiet and private, and its tap carries nothing`() {
        val code = flat("service/SendNotifications.kt")
        assertTrue(code.contains("NotificationManager.IMPORTANCE_LOW"))
        for (call in listOf(".setSilent(true)", ".setVisibility(NotificationCompat.VISIBILITY_PRIVATE)", ".setPublicVersion(builder().build())", ".setAutoCancel(true)")) {
            assertTrue(call, code.contains(call))
        }
        assertFalse("the public version says nothing", code.substringAfter("fun builder()").substringBefore("manager.notify(").contains("setContentText"))
        assertTrue(code.contains("Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE"))
        for (carried in listOf("putExtra", "setData", "Uri", ".addAction(")) assertFalse(carried, code.contains(carried))
    }

    @Test fun `no text in any language has a place for an amount, a payee or a name`() {
        val files = File("src/main/res").listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!.map { File(it, "strings_wallet.xml") }.filter { it.isFile }
        assertEquals(13, files.size)
        for (f in files) for (key in listOf("notif_sends_channel", "notif_sends_channel_desc", "notif_send_ready", "notif_send_review", "notif_send_late", "notif_send_lost",
            "notif_tor_channel", "notif_tor_channel_desc", "notif_tor_direct")) {
            val text = Regex("""<string name="$key">(.*?)</string>""").find(f.readText())?.groupValues?.get(1).orEmpty()
            assertTrue("${f.parentFile!!.name} $key", text.isNotBlank() && '%' !in text && text.none(Char::isDigit))
        }
    }

    /** #372 review: the second of two looks found the first one's mark, had nothing to tell, and took its notification away. */
    @Test fun `a look that meets another under way is left out, and the next one runs`() {
        val ran = java.util.Collections.synchronizedList(mutableListOf<String>())
        val inFirst = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val first = Thread { SendNotifications.oneAtATime { ran += "first"; inFirst.countDown(); go.await(10, java.util.concurrent.TimeUnit.SECONDS) } }
        first.start()
        assertTrue(inFirst.await(10, java.util.concurrent.TimeUnit.SECONDS))
        SendNotifications.oneAtATime { ran += "second" }
        go.countDown(); first.join(10_000)
        assertEquals(listOf("first"), ran.toList())
        runCatching { SendNotifications.oneAtATime { ran += "third"; throw IllegalStateException() } }
        SendNotifications.oneAtATime { ran += "fourth" }
        assertEquals("one that threw does not shut the rest out", listOf("first", "third", "fourth"), ran.toList())
        assertTrue(flat("service/SendNotifications.kt").contains("fun look(context: Context) = oneAtATime { lookNow(context) }"))
    }

    @Test fun `the ids are not the sync notification's`() {
        val ids = Kind.entries.map { it.id } + SyncService.NOTIFICATION_ID
        assertEquals(ids.size, ids.toSet().size)
    }
}
