package app.aroundtheblock.wallet.service

import android.content.Context
import app.aroundtheblock.wallet.core.settings.CustomNode
import app.aroundtheblock.wallet.core.settings.CustomNodePrefs
import app.aroundtheblock.wallet.service.SyncService.Companion.OwnNodeHealth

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
    /** "Only my node" is saved and there is no [pin]: why the node is not tried. Set after "Use public
     *  peers" too, when [only] is off and other peers are dialled. Null otherwise. */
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

    /** Nobody is dialled, by the user's choice. */
    val nobodyDialled: Boolean get() = only && pin == null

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
         * Whether the wallet has 0 peers because it dials nobody, by the user's choice, and not because
         * anything failed. Asked before a lookup has ended too (the app is starting, Tor is coming up): a
         * node given by IPv4 address is dialled as soon as it can be, so for it this is false.
         */
        fun withheld(settings: OwnNodeSettings, pinned: Boolean): Boolean =
            only(settings.enabled, settings.exclusive, settings.publicPeersThisSession) && !pinned &&
                settings.node?.let { OwnNodeAddress.ipv4Literal(it.host) } == null

        /** The plan for [settings], with what the lookup of their node answered. */
        fun of(settings: OwnNodeSettings, found: OwnNodeAddress.Result?): OwnNodePlan = of(
            settings.enabled, settings.exclusive, settings.publicPeersThisSession, settings.node, found)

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
                !enabled || !exclusive -> null
                node == null -> NotDialled.NO_ADDRESS
                found == OwnNodeAddress.Result.RefusedUnderTor -> NotDialled.NAME_UNDER_TOR
                else -> NotDialled.NAME_NOT_FOUND
            }
            return OwnNodePlan(only, null, why)
        }
    }
}

/** Why the wallet is offline when the user allows no peer but their own node: not "Connecting", which it is not. */
internal enum class OwnNodeOffline {
    /** There is no address to dial ([OwnNodePlan.NotDialled] has the reason; the wallet screen's banner words it). */
    NO_ADDRESS,
    /** Dialled, and it does not answer. */
    NO_ANSWER,
    ;

    companion object {
        /**
         * Null while a peer is connected, while other peers are allowed, before the node's lookup or its first
         * dials have ended, and while Tor is still starting ([torStarting]), when nobody is dialled yet.
         */
        fun of(plan: OwnNodePlan?, health: OwnNodeHealth, peerCount: Int, torStarting: Boolean): OwnNodeOffline? = when {
            peerCount > 0 || plan == null || !plan.only -> null
            plan.nobodyDialled -> NO_ADDRESS
            health == OwnNodeHealth.DARK && !torStarting -> NO_ANSWER
            else -> null
        }
    }
}
