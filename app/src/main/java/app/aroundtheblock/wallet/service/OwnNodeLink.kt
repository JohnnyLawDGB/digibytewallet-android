package app.aroundtheblock.wallet.service

/**
 * The own node's address over time: what is pinned, whether peers are withheld for want of it, and
 * when its name is looked up again. SyncService owns one and hands in what touches Android or the
 * core, so the rules can be tested without either.
 */
internal class OwnNodeLink(
    lock: Any,
    private val read: () -> OwnNodeSettings,
    resolve: suspend (node: app.aroundtheblock.wallet.core.settings.CustomNode, underTor: Boolean) -> OwnNodeAddress.Result,
    commit: (OwnNodePlan, OwnNodeSettings, OwnNodeAddress.Result?) -> Unit,
    /** Add the peers and start the sync. */
    private val dial: suspend () -> Unit,
    /** Monotonic milliseconds. */
    private val now: () -> Long,
) {
    /** The (IPv4, port) pinned as the own node, or null. */
    @Volatile var pinned: Pair<String, Int>? = null
        private set

    private val retry = OwnNodeRetry()
    private var network: Any? = null

    private val apply = OwnNodeApply(lock, read, resolve) { plan, settings, found ->
        pinned = plan.pin
        if (plan.pin != null) retry.reset()   // the next outage is a new one: it does not start at the long wait
        commit(plan, settings, found)
    }

    /** Look the node up now and hand the decision over. False: see [OwnNodeApply.run]. */
    suspend fun inject(): Boolean = apply.run()

    /** 0 peers because the wallet dials nobody by the user's choice: no fault, see [WithheldPeers]. */
    fun withheld(): Boolean = OwnNodePlan.withheld(read(), pinned = pinned != null)

    /** Nobody is dialled for want of an address: look again when that is due, and dial once there is one. */
    suspend fun lookAgain() {
        if (!injectIfDue()) return
        if (!withheld()) dial()
    }

    /** Look again when that is due; true when it did. */
    suspend fun injectIfDue(): Boolean {
        if (!retry.due(now(), read().lookup)) return false
        inject()
        return true
    }

    /** A usable network. Said again for every change of signal: only another one, or one that was lost, is news. */
    @Synchronized
    fun networkUsable(which: Any) {
        if (which == network) return
        network = which
        retry.reset()
    }

    @Synchronized
    fun networkLost(which: Any) {
        if (which == network) network = null
    }
}
