package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.core.settings.CustomNode

/** Everything the own-node decision reads, in one snapshot. */
data class OwnNodeSettings(
    val enabled: Boolean,
    val exclusive: Boolean,
    val publicPeersThisSession: Boolean,
    /** As saved ("host" or "host:port"), or null. */
    val hostPort: String?,
    /** The port when none is given: the network's. */
    val defaultPort: Int,
    val underTor: Boolean,
) {
    /** The node to dial, or null when the setting is off, or no address is saved or it does not parse. */
    val node: CustomNode? get() = if (enabled) hostPort?.let { CustomNode.parse(it, defaultPort) } else null

    /** What a lookup's answer is good for: the same node, looked up under the same Tor setting. */
    val lookup: Pair<CustomNode?, Boolean> get() = node to underTor
}

/**
 * Looks the own node up and hands the decision over, so that an answer is used only for the settings
 * it was asked for. The lookup can take seconds and calls overlap (the keepalive, a saved change, the
 * network coming back), so an older, slower one can end last: with the node the user has since
 * replaced, or with an address resolved before Tor was turned on. Under [lock] the settings are read
 * again; if they ask for another lookup, nothing is pinned and it goes again with the new ones.
 */
internal class OwnNodeApply(
    private val lock: Any,
    private val read: () -> OwnNodeSettings,
    private val resolve: suspend (node: CustomNode, underTor: Boolean) -> OwnNodeAddress.Result,
    private val commit: (OwnNodePlan, OwnNodeSettings, OwnNodeAddress.Result?) -> Unit,
) {
    /** False when the settings changed during every one of [MAX_LOOKUPS] lookups: each change has a call of its own. */
    suspend fun run(): Boolean {
        repeat(MAX_LOOKUPS) {
            val asked = read()
            val found = asked.node?.let { resolve(it, asked.underTor) }
            synchronized(lock) {
                val now = read()
                if (now.lookup == asked.lookup) {
                    commit(OwnNodePlan.of(now, found), now, found)
                    return true
                }
            }
        }
        return false
    }

    companion object {
        const val MAX_LOOKUPS = 3
    }
}
