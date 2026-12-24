package app.aroundtheblock.wallet.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import app.aroundtheblock.wallet.MainActivity
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.send.HeldTx
import app.aroundtheblock.wallet.core.send.SendGate
import app.aroundtheblock.wallet.core.send.SendMarks
import app.aroundtheblock.wallet.core.send.SendNotices
import app.aroundtheblock.wallet.core.send.UnconfirmedSendState
import app.aroundtheblock.wallet.core.send.UnconfirmedSends
import app.aroundtheblock.wallet.core.send.WaitingSend
import app.aroundtheblock.wallet.core.send.WaitingSendStore
import app.aroundtheblock.wallet.core.send.WaitingSends
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.ui.components.readsFirst
import app.aroundtheblock.wallet.ui.locale.LocaleController
import java.util.concurrent.atomic.AtomicInteger

/**
 * TX-QUEUE PR 10 (design 5.4 (d), 6.2, 9.2 A): what the wallet says about a send while the app is not on screen. Three
 * notifications, each once for its cause, with no amount, payee, asset or address. They inform and nothing else: a tap
 * opens the app, which locks as always.
 *
 * Driven by the look the sync service's poll takes anyway ([UnconfirmedSendsWatch.look]): no work, timer or wake-up of its
 * own, so with no running process, or none that has a wallet open, nothing is said.
 *
 * "Once" is a mark written BEFORE the notification is shown, in the store the cause lives in (`dgb_waiting_send`,
 * `dgb_send_marks`): it survives a restart and is erased with that store. A mark that does not land shows nothing.
 */
object SendNotifications {

    const val CHANNEL_ID = "dgb_sends_channel"

    /** [id]: the notification's own; [SyncService.NOTIFICATION_ID] is 1. */
    enum class Kind(val id: Int, @StringRes val text: Int) {
        READY(2, R.string.notif_send_ready),
        LATE(3, R.string.notif_send_late),
        LOST(4, R.string.notif_send_lost),
    }

    /** What a look found for one kind. [due]: it is so now and was never told. [stands]: what was told is still so, or
     *  cannot be asked now. [tell]: writes that it is told. */
    internal class Word(val due: Boolean, val stands: Boolean, val tell: () -> Boolean)

    /** Android's side. [allowed]: neither the app's notifications nor this channel are switched off. */
    internal interface Shade {
        fun allowed(): Boolean
        fun shown(kind: Kind): Boolean
        fun show(kind: Kind)
        fun withdraw(kind: Kind)
    }

    /** Counted, not a flag: a rotation starts the new activity's stay before the old one's has ended. */
    private val onScreen = AtomicInteger(0)

    /** Runs [stay] while the app is on screen: what was shown goes, whatever it said, and nothing is shown. The app says it. */
    suspend fun whileOnScreen(context: Context, stay: suspend () -> Unit) = whileOnScreen(AndroidShade(context.applicationContext), stay)

    internal suspend fun whileOnScreen(shade: Shade, stay: suspend () -> Unit) {
        onScreen.incrementAndGet()
        try {
            runCatching { Kind.entries.forEach(shade::withdraw) }
            stay()
        } finally {
            onScreen.decrementAndGet()
        }
    }

    /** Nothing is shown over the app, nor of a wallet a wipe is erasing. */
    private fun quiet() = onScreen.get() > 0 || WipeGuard.wiping

    /** One look. Reads files and natives: never on Main. */
    fun look(context: Context) {
        val app = context.applicationContext
        val shade = AndroidShade(app)
        if (quiet() || !shade.allowed()) return   // told later, if it is still so then
        val scope = ActiveWallet.scope(app)

        val status = WaitingSendWatch.now(app)
        val waiting = WaitingSendWatch.store(app)
        settle(Kind.READY, ready(waiting.read(), status, readFirst = { readsFirst(app, it) }, tell = waiting::tellReady), shade)

        val marks = SendMarks(app, scope)
        val view = marks.read()
        settle(Kind.LATE, late(view, UnconfirmedSendsWatch.of(app).shown.value, HeldTx::read, marks::tellLate), shade)
        settle(Kind.LOST, lost(view, HeldTx::read, marks::tellLost), shade)
    }

    /** The mark, then the notification. The app may have come on screen, or a wipe begun, in between: then it goes again. */
    internal fun settle(kind: Kind, word: Word, shade: Shade) {
        if (word.due && !quiet() && word.tell()) {
            shade.show(kind)
            if (quiet()) shade.withdraw(kind)
        } else if (!word.stands && shade.shown(kind)) {
            shade.withdraw(kind)
        }
    }

    /**
     * "A send is ready for your approval": the request is [WaitingSends.Phase.READY], which is only at the tip, and its
     * review has nothing to read first (the banner's rule). It stands until the request goes, is being sent, or the gate
     * closes again. A phone that wakes up behind the tip for a moment does not take it back: it would not be said again.
     */
    internal fun ready(
        view: WaitingSendStore.View,
        status: WaitingSends.Status?,
        readFirst: (WaitingSends.Status) -> Boolean,
        tell: (WaitingSend.Id) -> Boolean,
    ): Word {
        val held = view.request?.id
        val now = status?.takeIf { it.request.id == held }
        return Word(
            due = now?.phase == WaitingSends.Phase.READY && !view.readyTold && !readFirst(now),
            stands = !view.readable || (held != null && view.readyTold && (now == null ||
                (now.phase == WaitingSends.Phase.READY || now.phase == WaitingSends.Phase.WAITING) && !SendGate.holdsBack(now.gate))),
            tell = { held != null && tell(held) },
        )
    }

    /**
     * "A send has not confirmed yet": the state the screens show ([UnconfirmedSendState.NOT_CONFIRMED]), of a send the
     * wallet still holds with no height. Not of a cancel: it pays this wallet, and the send it cancels was told of. It
     * stands while a send that was told of has no confirmation and no server reports one: the 20 blocks start again after
     * a pause, and that does not make it untrue.
     */
    internal fun late(
        view: SendMarks.View,
        shown: Map<String, UnconfirmedSends.Shown>,
        held: (String) -> Long,
        tell: (Collection<String>) -> Boolean,
    ): Word {
        val due = shown.filter { (txid, s) ->
            s.state == UnconfirmedSendState.NOT_CONFIRMED && view.cancelMadeBy(txid) == null && txid !in view.lateTold && held(txid) == 0L
        }.keys
        return Word(
            due = view.readable && due.isNotEmpty(),
            stands = !view.readable || view.lateTold.any { txid ->
                held(txid).let { it == 0L || HeldTx.stateOf(it) == HeldTx.State.UNKNOWN } && shown[txid]?.state != UnconfirmedSendState.REPORTED_CONFIRMED
            },
            tell = { tell(due) },
        )
    }

    /** "A send you cancelled was paid after all": the card's rule ([SendNotices.lost]). It stands until the card is
     *  cleared, or the payment is in no block again. */
    internal fun lost(view: SendMarks.View, held: (String) -> Long, tell: (Collection<String>) -> Boolean): Word {
        val due = SendNotices.lost(view) { held(it) > 0L }.map { it.txid } - view.lostTold
        return Word(
            due = view.readable && due.isNotEmpty(),
            stands = !view.readable ||
                SendNotices.lost(view) { txid -> held(txid).let { it > 0L || HeldTx.stateOf(it) == HeldTx.State.UNKNOWN } }.any { it.txid in view.lostTold },
            tell = { tell(due) },
        )
    }

    /** Its own channel, so Android's settings switch these off without the sync notification. Low: no sound, no heads-up.
     *  Made again at every start: that only renews its name, in the app's language. */
    fun createChannel(context: Context) {
        val localised = LocaleController.wrap(context)
        val channel = NotificationChannel(CHANNEL_ID, localised.getString(R.string.notif_sends_channel), NotificationManager.IMPORTANCE_LOW).apply {
            description = localised.getString(R.string.notif_sends_channel_desc)
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** The launcher's own intent, with nothing in it: no screen is chosen and no send is named. */
    private fun openApp(app: Context): PendingIntent = PendingIntent.getActivity(
        app, 0,
        Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private class AndroidShade(private val app: Context) : Shade {
        private val manager = app.getSystemService(NotificationManager::class.java)

        override fun allowed(): Boolean {
            if (!manager.areNotificationsEnabled()) return false   // Android 13+: the permission; asked once, by MainActivity
            if (manager.getNotificationChannel(CHANNEL_ID) == null) createChannel(app)
            return manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        override fun shown(kind: Kind): Boolean = manager.activeNotifications.any { it.id == kind.id }

        override fun withdraw(kind: Kind) = manager.cancel(kind.id)

        override fun show(kind: Kind) {
            val name = app.getString(R.string.app_name_display)
            fun builder() = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(publicNotificationTitle(name))
            manager.notify(
                kind.id,
                builder()
                    .setContentText(LocaleController.wrap(app).getString(kind.text))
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
