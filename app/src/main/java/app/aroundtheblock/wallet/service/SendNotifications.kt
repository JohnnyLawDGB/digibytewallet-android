package app.aroundtheblock.wallet.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import app.aroundtheblock.wallet.MainActivity
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.InFlightSend
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.SendNotices
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.core.send.UnconfirmedSends
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.send.WaitingSendStore
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.ui.components.readsFirst
import app.aroundtheblock.wallet.ui.locale.LocaleController
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * TX-QUEUE PR 10 (design 5.4 (d), 6.2, 9.2 A): what the wallet says about a send while the app is not on screen. Three
 * notifications, each once for its cause, with no amount, payee, asset or address. They inform and nothing else: a tap
 * opens the app, which locks as always.
 *
 * Driven by the look the sync service's poll takes anyway ([UnconfirmedSendsWatch.look]), and by one at the end of a
 * [SyncWorker] run: no work, timer or wake-up of its own, so with no running process, or none that has a wallet open,
 * nothing is said.
 *
 * "Once" is a mark written BEFORE the notification is shown, in the store the cause lives in (`dgb_waiting_send`,
 * `dgb_send_marks`): it survives a restart and is erased with that store. A mark that does not land shows nothing. It goes
 * when what was said is known to be so no more, so it is said again if it becomes so again, three times in all
 * (`Told`); not when the app took the notification away, nor on an answer that cannot be read.
 *
 * A fourth, [torDirect], is not about a send: the sync service calls it, and its mark is in memory.
 */
object SendNotifications {

    const val CHANNEL_ID = "dgb_sends_channel"
    const val TOR_CHANNEL_ID = "dgb_tor_channel"

    /** [id]: the notification's own; [SyncService.NOTIFICATION_ID] is 1. */
    enum class Kind(val id: Int, val channel: String = CHANNEL_ID) { READY(2), LATE(3), LOST(4), TOR_DIRECT(5, TOR_CHANNEL_ID) }

    /** What a look found for one kind. [say]: the text of what is so now and was not told, or null. [stands]: what was told
     *  is still so, or cannot be asked now. [tell]: writes that it is told. [untell]: takes that back for what is known to
     *  be so no more; null for nothing. */
    internal class Word(val say: () -> Int?, val stands: Boolean, val tell: () -> Boolean, val untell: (() -> Boolean)? = null)

    /** Android's side. [allowed]: neither the app's notifications nor that channel are switched off. */
    internal interface Shade {
        fun allowed(channel: String = CHANNEL_ID): Boolean
        fun shown(kind: Kind): Boolean
        fun show(kind: Kind, @StringRes text: Int)
        fun withdraw(kind: Kind)
    }

    /** Counted, not a flag: a rotation starts the new activity's stay before the old one's has ended. */
    private val onScreen = AtomicInteger(0)

    /** Runs [stay] while the app is on screen: what was shown of a send goes, whatever it said, and nothing is shown. The app
     *  says it. Not the word about Tor: only the wallet screen's banner says that ([torBannerShown]). */
    suspend fun whileOnScreen(context: Context, stay: suspend () -> Unit) = whileOnScreen(AndroidShade(context.applicationContext), stay)

    internal suspend fun whileOnScreen(shade: Shade, stay: suspend () -> Unit) {
        onScreen.incrementAndGet()
        try {
            runCatching { (Kind.entries - Kind.TOR_DIRECT).forEach(shade::withdraw) }
            stay()
        } finally {
            onScreen.decrementAndGet()
        }
    }

    /** Nothing is shown over the app, nor of a wallet a wipe is erasing. */
    private fun quiet() = onScreen.get() > 0 || WipeGuard.wiping

    /** A store that refused a write is left alone until then: a look comes every few seconds. */
    private val writeAgainAt = ConcurrentHashMap<Kind, Long>()
    private const val WRITE_AGAIN_MS = 60_000L

    private fun written(kind: Kind, nowMs: Long, write: () -> Boolean): Boolean {
        if (writeAgainAt[kind]?.let { nowMs < it } == true) return false
        return write().also { landed -> if (landed) writeAgainAt.remove(kind) else writeAgainAt[kind] = nowMs + WRITE_AGAIN_MS }
    }

    /** One look. Reads files and natives: never on Main. With the app on screen, or notifications switched off, nothing is
     *  said; what is known to be so no more is noted all the same. */
    fun look(context: Context) = oneAtATime { lookNow(context) }

    private val looking = java.util.concurrent.atomic.AtomicBoolean()

    /**
     * The sync service, the open app and the catch-up worker each look. Of two looks at once, the second would find the
     * mark the first had just written, have nothing to tell, and take the first one's notification away for good. So a
     * look that finds another under way is left out: that one does the same work, and the next one corrects it. Never waits.
     */
    internal fun oneAtATime(look: () -> Unit) {
        if (!looking.compareAndSet(false, true)) return
        try { look() } finally { looking.set(false) }
    }

    private fun lookNow(context: Context) {
        val app = context.applicationContext
        val shade = AndroidShade(app)
        val scope = ActiveWallet.scope(app)
        val nowMs = SystemClock.elapsedRealtime()
        val maySay = !quiet() && shade.allowed()

        val status = WaitingSendWatch.now(app)
        val waiting = WaitingSendWatch.store(app)
        settle(Kind.READY, ready(waiting.read(), status, { readsFirst(app, it) }, waiting::tellReady, waiting::untellReady), shade, nowMs, maySay)

        val marks = SendMarks(app, scope)
        val view = marks.read()
        val inFlight by lazy { runCatching { InFlightSend.load(app, scope) } }
        settle(Kind.LATE, late(view, UnconfirmedSendsWatch.of(app).shown.value, HeldTx::read, marks::tellLate, marks::untellLate,
            placing = { txid -> InFlightSend.sweepWaits(inFlight, txid) { false } }), shade, nowMs, maySay)
        settle(Kind.LOST, lost(view, HeldTx::read, marks::tellLost, marks::untellLost), shade, nowMs, maySay)
    }

    /** The mark, then the notification. The app may have come on screen, or a wipe begun, in between: then it goes again. */
    internal fun settle(kind: Kind, word: Word, shade: Shade, nowMs: Long, maySay: Boolean = true) {
        word.untell?.let { written(kind, nowMs, it) }
        val text = if (maySay && !quiet()) word.say() else null
        if (text != null && written(kind, nowMs, word.tell)) {
            shade.show(kind, text)
            if (quiet()) shade.withdraw(kind)
        } else if (!word.stands && onScreen.get() == 0 && shade.shown(kind)) {
            shade.withdraw(kind)
        }
    }

    /**
     * The request is [WaitingSends.Phase.READY], the phase in which its review opens: "A send is ready for your approval"
     * where the banner says so, "A waiting send needs your review" when there is something to read first. It is known to be
     * so no more when the request is being sent, a send of the wallet is confirming again, or an account scan is owed or
     * running. A history not complete, a gate that gives no answer and a wallet opened without its trees are also what a
     * start looks like before it is done: the notification goes, and the mark stays, or each start would say it again.
     * A phone that wakes up behind the tip for a moment changes neither.
     */
    internal fun ready(
        view: WaitingSendStore.View,
        status: WaitingSends.Status?,
        readFirst: (WaitingSends.Status) -> Boolean,
        tell: (WaitingSend.Id) -> Boolean,
        untell: (WaitingSend.Id) -> Boolean,
    ): Word {
        val held = view.request?.id
        val now = status?.takeIf { it.request.id == held }
        val notSo = now != null && (now.phase == WaitingSends.Phase.SENDING || now.phase == WaitingSends.Phase.CHECKING ||
            now.gate is SendGate.State.Waiting || now.scan == AccountScan.SendWait.SCAN_OWED || now.scan == AccountScan.SendWait.SEARCHING)
        val notNow = notSo || (now != null && (now.gate !is SendGate.State.Open || now.scan == AccountScan.SendWait.RESTART))
        return Word(
            say = {
                if (now?.phase != WaitingSends.Phase.READY || view.readyTold) null
                else if (readFirst(now)) R.string.notif_send_review else R.string.notif_send_ready
            },
            stands = !view.readable || (held != null && view.readyTold && !notNow),
            tell = { held != null && tell(held) },
            untell = if (held != null && view.readyTold && notSo) ({ untell(held) }) else null,
        )
    }

    /**
     * "A send has not confirmed yet": the state the screens show ([UnconfirmedSendState.NOT_CONFIRMED]), of a send the
     * wallet still holds with no height. Not of a cancel: it pays this wallet, and the send it cancels was told of. It
     * stands while a send that was told of has no confirmation and no server reports one: the 20 blocks start again after
     * a pause, and that does not make it untrue. [placing]: the in-flight record names the send, or cannot be read: the
     * wallet does not hold it yet, and it is not gone.
     */
    internal fun late(
        view: SendMarks.View,
        shown: Map<String, UnconfirmedSends.Shown>,
        held: (String) -> Long,
        tell: (Collection<String>, (String) -> Boolean) -> Boolean,
        untell: (notSo: Collection<String>, gone: Collection<String>) -> Boolean,
        placing: (String) -> Boolean,
    ): Word {
        val unconfirmed = { txid: String -> held(txid) == 0L }
        val due by lazy {
            shown.filter { (txid, s) ->
                s.state == UnconfirmedSendState.NOT_CONFIRMED && view.cancelMadeBy(txid) == null && txid !in view.lateTold && unconfirmed(txid)
            }.keys
        }
        val answers = view.lateNoted.associateWith(held)
        val gone = answers.filter { (txid, h) -> HeldTx.provenAbsent(h) && !placing(txid) }.keys
        val notSo = view.lateTold.filterTo(HashSet()) { txid ->
            val h = answers.getValue(txid)
            txid in gone || h > 0L || HeldTx.stateOf(h) == HeldTx.State.INVALID || (h == 0L && shown[txid]?.state == UnconfirmedSendState.REPORTED_CONFIRMED)
        }
        return Word(
            say = { if (view.readable && due.isNotEmpty()) R.string.notif_send_late else null },
            stands = !view.readable || (view.lateTold - notSo).isNotEmpty(),
            tell = { tell(due, unconfirmed) },
            untell = if (notSo.isNotEmpty() || gone.isNotEmpty()) ({ untell(notSo - gone, gone) }) else null,
        )
    }

    /** "A send you cancelled was paid after all": the card's rule ([SendNotices.lost]). It stands until the card is
     *  cleared, or the payment is in no block again. */
    internal fun lost(
        view: SendMarks.View,
        held: (String) -> Long,
        tell: (Collection<String>) -> Boolean,
        untell: (Collection<String>) -> Boolean,
    ): Word {
        val due by lazy { SendNotices.lost(view) { held(it) > 0L }.map { it.txid } - view.lostTold }
        val still = if (view.lostTold.isEmpty()) emptySet() else
            SendNotices.lost(view) { txid -> held(txid).let { it > 0L || HeldTx.stateOf(it) == HeldTx.State.UNKNOWN } }.mapTo(HashSet()) { it.txid }
        val notSo = view.lostTold - still
        return Word(
            say = { if (view.readable && due.isNotEmpty()) R.string.notif_send_lost else null },
            stands = !view.readable || (view.lostTold - notSo).isNotEmpty(),
            tell = { tell(due) },
            untell = if (notSo.isNotEmpty()) ({ untell(notSo) }) else null,
        )
    }

    // TOR-FALLBACK-DISCLOSE. In memory, like the flag the banner is drawn from. Under [torLock]: the sync service and the
    // screen both come here.
    private val torLock = Any()
    private var torIsDirect = false
    /** This fallback was shown to the user, by the banner or by a notification. */
    private var torTold = false
    /** Counted, as [onScreen] is. */
    private var torBanners = 0

    /**
     * Tor is on, it failed, and the app connects directly ([direct], the flag the wallet screen's banner is drawn from).
     * While that banner is really on screen it says it; anywhere else, another screen of the app and the PIN screen
     * included, this does, once for each fallback. What could be shown by neither stays untold: the banner says it when the
     * wallet screen is next opened. It goes when the fallback is over, and when the banner is seen ([torBannerShown]).
     */
    fun torDirect(context: Context, direct: Boolean) = torDirect(AndroidShade(context.applicationContext), direct)

    internal fun torDirect(shade: Shade, direct: Boolean) = synchronized(torLock) {
        torIsDirect = direct
        if (!direct) {
            torTold = false
            shade.withdraw(Kind.TOR_DIRECT)
            return@synchronized
        }
        if (torBanners > 0) torTold = true
        if (torTold || WipeGuard.wiping || !shade.allowed(Kind.TOR_DIRECT.channel)) return@synchronized
        shade.show(Kind.TOR_DIRECT, R.string.notif_tor_direct)
        torTold = true
        if (WipeGuard.wiping) shade.withdraw(Kind.TOR_DIRECT)   // a wipe began in between, as in [settle]
    }

    /** The banner came into view; [torBannerGone] for each. A banner still drawn for a fallback that is over tells of none. */
    fun torBannerShown(context: Context) = torBannerShown(AndroidShade(context.applicationContext))

    internal fun torBannerShown(shade: Shade) = synchronized(torLock) {
        torBanners++
        if (torIsDirect) torTold = true
        shade.withdraw(Kind.TOR_DIRECT)
    }

    fun torBannerGone() = synchronized(torLock) { if (torBanners > 0) torBanners-- }

    /** Whether one banner is in view: its screen is started and some of it is inside the window. Main thread only. Told by
     *  the lifecycle itself, not by a recomposition, which an app in the background does not get. */
    internal class BannerSight(private val shown: () -> Unit, private val gone: () -> Unit) {
        private var inView = false
        var started = false
            set(value) { field = value; settle() }
        var placed = false
            set(value) { field = value; settle() }

        private fun settle() {
            val now = started && placed
            if (now == inView) return
            inView = now
            if (now) shown() else gone()
        }
    }

    /** Their own channels, so Android's settings switch these off without the sync notification, and the word about Tor
     *  apart from the sends. Low: no sound, no heads-up. Made again at every start: that only renews the names, in the
     *  app's language. */
    fun createChannel(context: Context) {
        val localised = LocaleController.wrap(context)
        fun create(id: String, @StringRes name: Int, @StringRes about: Int) {
            val channel = NotificationChannel(id, localised.getString(name), NotificationManager.IMPORTANCE_LOW).apply {
                description = localised.getString(about)
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        create(CHANNEL_ID, R.string.notif_sends_channel, R.string.notif_sends_channel_desc)
        create(TOR_CHANNEL_ID, R.string.notif_tor_channel, R.string.notif_tor_channel_desc)
    }

    /** The launcher's own intent, with nothing in it: no screen is chosen and no send is named. */
    private fun openApp(app: Context): PendingIntent = PendingIntent.getActivity(
        app, 0,
        Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private class AndroidShade(private val app: Context) : Shade {
        private val manager = app.getSystemService(NotificationManager::class.java)

        override fun allowed(channel: String): Boolean {
            if (!manager.areNotificationsEnabled()) return false   // Android 13+: the permission; asked once, by MainActivity
            if (manager.getNotificationChannel(channel) == null) createChannel(app)
            return manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        override fun shown(kind: Kind): Boolean = manager.activeNotifications.any { it.id == kind.id }

        override fun withdraw(kind: Kind) = manager.cancel(kind.id)

        override fun show(kind: Kind, @StringRes text: Int) {
            val name = app.getString(R.string.app_name_display)
            fun builder() = NotificationCompat.Builder(app, kind.channel)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(publicNotificationTitle(name))
            manager.notify(
                kind.id,
                builder()
                    .setContentText(LocaleController.wrap(app).getString(text))
                    // A lock screen that hides private content shows the app's name alone, as the sync notification does.
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(builder().build())
                    .setContentIntent(openApp(app))
                    .setAutoCancel(true)
                    .setSilent(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .build(),
            )
        }
    }
}
