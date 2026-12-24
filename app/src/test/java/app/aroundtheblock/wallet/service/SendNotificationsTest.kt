package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.core.send.UnconfirmedSends
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.send.WaitingSendStore
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.core.send.WaitingSends.Phase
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
        var onShow: () -> Unit = {}
        override fun allowed() = true
        override fun shown(kind: Kind) = kind in up
        override fun show(kind: Kind) { up += kind; shows += kind; onShow() }
        override fun withdraw(kind: Kind) { up -= kind }
    }
    private val shade = FakeShade()

    // ── ready ──

    private val request = WaitingSend(WaitingSend.Kind.DGB, "dgb1qpayee", 5L, 7L, a)
    private var told = false
    private fun view(r: WaitingSend? = request, readable: Boolean = true) = WaitingSendStore.View(r, readable, readyTold = told)
    private fun status(phase: Phase, gate: SendGate.State = SendGate.State.Open, r: WaitingSend = request) = WaitingSends.Status(r, phase, gate)
    private fun lookReady(view: WaitingSendStore.View, status: WaitingSends.Status?, readFirst: Boolean = false, lands: Boolean = true) =
        SendNotifications.settle(Kind.READY, SendNotifications.ready(view, status, { readFirst }) { id -> assertEquals(request.id, id); lands.also { told = told || it } }, shade)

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

    @Test fun `ready is not said while its review has something to read first, and not without its mark on disk`() {
        lookReady(view(), status(Phase.READY), readFirst = true)
        lookReady(view(), status(Phase.READY), lands = false)
        assertTrue(shade.shows.isEmpty() && !told)
        lookReady(view(), status(Phase.READY))
        assertEquals(listOf(Kind.READY), shade.shows)
    }

    @Test fun `ready is withdrawn when the request goes, is being sent, is another one, or the gate closes`() {
        val waiting = SendGate.State.Waiting(b, 1)
        val gone: List<() -> Unit> = listOf(
            { lookReady(view(r = null), null) },
            { lookReady(view(), status(Phase.SENDING)) },
            { lookReady(view(), status(Phase.CHECKING)) },
            { lookReady(view(), status(Phase.WAITING, waiting)) },
            { lookReady(view(), status(Phase.WAITING, SendGate.State.HistoryIncomplete)) },
            // Another request is stored without the mark; not ready, so nothing is up.
            { told = false; lookReady(view(request.copy(askedAtMs = 8L)), status(Phase.WAITING, waiting, request.copy(askedAtMs = 8L))) },
        )
        for ((i, go) in gone.withIndex()) {
            told = true; shade.up += Kind.READY
            go()
            assertTrue("case $i", shade.up.isEmpty())
        }
    }

    @Test fun `ready stays while the wallet only cannot check it now`() {
        told = true; shade.up += Kind.READY
        lookReady(view(), status(Phase.READY))
        lookReady(view(), status(Phase.WAITING))                              // behind the tip, the gate still open
        lookReady(view(), status(Phase.WAITING, SendGate.State.Unknown))
        lookReady(view(), null)
        told = false; lookReady(view(r = null, readable = false), null)
        assertEquals(setOf(Kind.READY), shade.up)
        assertTrue(shade.shows.isEmpty())
    }

    // ── not confirmed yet ──

    /** The marks file, as its view: what it round-trips is SendMarksTest's. */
    private var acks = setOf<String>()
    private var cancels = listOf<SendMarks.Cancel>()
    private fun marks() = SendMarks.View(acks = acks, cancels = cancels)
    private fun tellLate(txids: Collection<String>) = true.also { acks = acks + txids.map { "told.late.$it" } }
    private fun tellLost(txids: Collection<String>) = true.also { acks = acks + txids.map { "told.lost.$it" } }
    private fun cancel(txid: String, by: String) { cancels = cancels + SendMarks.Cancel(SendMarks.Mark(SendMarks.Kind.NOTE, txid), cancelTxid = by, saved = true) }
    private val held = mutableMapOf<String, Long>()
    private fun heldOf(txid: String) = held[txid] ?: HeldTx.NOT_HELD
    private fun shown(vararg s: Pair<String, UnconfirmedSendState>) = s.associate { (t, st) -> t to UnconfirmedSends.Shown(st, emptyList()) }
    private fun lookLate(shown: Map<String, UnconfirmedSends.Shown>) =
        SendNotifications.settle(Kind.LATE, SendNotifications.late(marks(), shown, ::heldOf, ::tellLate), shade)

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
        }
        up(); lookLate(shown(a to UnconfirmedSendState.REPORTED_CONFIRMED))
        assertTrue(shade.up.isEmpty())
        up(); lookLate(emptyMap())                                            // the 20 blocks started again
        held[a] = HeldTx.UNKNOWN; lookLate(emptyMap())
        lookLate(shown(a to UnconfirmedSendState.CANNOT_CHECK))
        assertEquals(setOf(Kind.LATE), shade.up)
        assertTrue(shade.shows.isEmpty())
    }

    // ── a cancel that lost ──

    private fun lookLost() = SendNotifications.settle(Kind.LOST, SendNotifications.lost(marks(), ::heldOf, ::tellLost), shade)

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
        assertEquals(setOf(Kind.LOST), shade.up)
        held[a] = 0L; lookLost()
        assertTrue(shade.up.isEmpty())
        held[a] = 900L; shade.up += Kind.LOST; acks = acks + "ack.lost.$a"; lookLost()
        assertTrue(shade.up.isEmpty())
        assertEquals(1, shade.shows.size)
        cancel(b, by = c); held[b] = 901L; acks = acks + "ack.lost.$b"; lookLost()
        assertEquals("a card already cleared is not said", 1, shade.shows.size)
    }

    // ── the app on screen, a wipe ──

    private var wrote = 0
    private val due get() = Word(due = true, stands = false) { wrote++; true }

    @Test fun `with the app on screen nothing is shown and nothing is used up, and what was up goes`() = runBlocking {
        shade.up += Kind.entries
        SendNotifications.whileOnScreen(shade) {
            assertTrue("withdrawn on opening", shade.up.isEmpty())
            SendNotifications.settle(Kind.LATE, due, shade)
            // A rotation: the new activity's stay begins before the old one's ends.
            SendNotifications.whileOnScreen(shade) {}
            SendNotifications.settle(Kind.LATE, due, shade)
            assertEquals(0, wrote)
        }
        assertTrue(shade.shows.isEmpty())
        SendNotifications.settle(Kind.LATE, due, shade)
        assertEquals(listOf(Kind.LATE), shade.shows)
    }

    @Test fun `once a wipe has begun nothing is shown, and one shown as it began goes`() {
        shade.onShow = { WipeGuard.begin() }
        SendNotifications.settle(Kind.READY, due, shade)
        assertTrue(shade.up.isEmpty())
        SendNotifications.settle(Kind.LATE, due, shade)
        assertEquals(1, shade.shows.size)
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
        assertTrue("before anything is read or marked", code.contains("if (quiet() || !shade.allowed()) return"))
        assertTrue("the banner's rule", code.contains("readFirst = { readsFirst(app, it) }"))
        assertTrue(flat("service/SyncService.kt").contains("createNotificationChannel() SendNotifications.createChannel(this)"))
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
        for (f in files) for (key in listOf("notif_sends_channel", "notif_sends_channel_desc", "notif_send_ready", "notif_send_late", "notif_send_lost")) {
            val text = Regex("""<string name="$key">(.*?)</string>""").find(f.readText())?.groupValues?.get(1).orEmpty()
            assertTrue("${f.parentFile!!.name} $key", text.isNotBlank() && '%' !in text && text.none(Char::isDigit))
        }
    }

    @Test fun `the ids are not the sync notification's`() {
        val ids = Kind.entries.map { it.id } + SyncService.NOTIFICATION_ID
        assertEquals(ids.size, ids.toSet().size)
    }
}
