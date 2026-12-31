package app.aroundtheblock.wallet.service

import android.content.Context
import app.aroundtheblock.wallet.core.settings.CustomNode
import app.aroundtheblock.wallet.core.settings.CustomNodePrefs

/**
 * What the wallet does about the user's own node, decided in one place from the settings, the
 * session's "Use public peers" and what is known of the node's address
 * (OWN-NODE-EXCLUSIVE-UNRESOLVED).
 *
 * "Only my node" ([only]) does not depend on the address: while it holds and there is no address to
 * dial, the wallet dials nobody. It used to be stated only together with a pinned address, so a
 * name that did not resolve, or a name while Tor is on, switched it off.
 */
data class OwnNodePlan(
    /** The own node is the only peer allowed. Stated to the core whether or not there is a [pin]. */
    val only: Boolean,
    /** The (IPv4, port) to pin, or null when there is none to dial. */
    val pin: Pair<String, Int>?,
    /** Why nothing is dialled at all: [only] with no [pin]. Null otherwise. */
    val notDialled: NotDialled?,
) {
    enum class NotDialled {
        /** The node is given by name and Tor is on: the lookup would leave Tor. */
        NAME_UNDER_TOR,
        /** The name did not resolve to an IPv4 address (yet). */
        NAME_NOT_FOUND,
        /** No address is saved, or it cannot be read. */
        NO_ADDRESS,
    }

    /** The own node has the peer manager's pin slot, or would have it: no watchdog may pin over it. */
    val holdsPinSlot: Boolean get() = pin != null || only

    companion object {
        /** Whether the own node is the only peer allowed, before anything is known of its address. */
        fun only(enabled: Boolean, exclusive: Boolean, publicPeersThisSession: Boolean): Boolean =
            enabled && exclusive && !publicPeersThisSession

        /** [only] from the saved settings. */
        fun only(context: Context, publicPeersThisSession: Boolean): Boolean =
            only(CustomNodePrefs.isEnabled(context), CustomNodePrefs.isExclusive(context), publicPeersThisSession)

        /**
         * @param node the saved address, or null when there is none or it does not parse.
         * @param found what [OwnNodeAddress.resolve] answered for it; null when it was not asked.
         */
        fun of(
            enabled: Boolean,
            exclusive: Boolean,
            publicPeersThisSession: Boolean,
            node: CustomNode?,
            found: OwnNodeAddress.Result?,
        ): OwnNodePlan {
            val only = only(enabled, exclusive, publicPeersThisSession)
            val address = (found as? OwnNodeAddress.Result.Address)?.ipv4
            if (enabled && node != null && address != null) return OwnNodePlan(only, address to node.port, null)
            val why = when {
                !only -> null
                node == null -> NotDialled.NO_ADDRESS
                found == OwnNodeAddress.Result.RefusedUnderTor -> NotDialled.NAME_UNDER_TOR
                else -> NotDialled.NAME_NOT_FOUND
            }
            return OwnNodePlan(only, null, why)
        }
    }
}
