package app.aroundtheblock.wallet.core.send

/**
 * TX-QUEUE PR 7 (design 6.1): what a republish of one send publishes, as the core plans it (`BRStrandedSend.h`,
 * "ancestors first", through [app.aroundtheblock.wallet.core.bridge.NativeBridge.strandedSendGroup]): the send's
 * unconfirmed wallet ancestors, parents first, then the send. The order, the bounds and "not twice in one pass" are
 * the core's; nothing here plans anything.
 */
data class StrandedGroup(val result: Int, val steps: List<Step>) {

    /** One transaction to publish. [waitAfter]: the group's one wait comes after it. */
    data class Step(val txid: String, val waitAfter: Boolean)

    companion object {
        /** The first element's values (bridge `send_answers.h`; `BridgeAnswerParityTest` ties the numbers). */
        const val ADDED = 0
        const val ALREADY_THERE = 1
        const val DID_NOT_FIT = 2
        const val EMPTY = 3

        /** The bridge's own: the wallet holds the send, and the core could not list what it stands on. */
        const val UNLISTED = 4

        /** The native answer, or null for one that is missing or not understood: then nothing is published. */
        fun parse(raw: Array<String>?): StrandedGroup? {
            val result = raw?.firstOrNull()?.toIntOrNull()?.takeIf { it in ADDED..UNLISTED } ?: return null
            val steps = raw.drop(1).map { line ->
                val txid = line.substringBefore('|')
                if (txid.length != 64 || txid.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
                Step(txid, when (line.substring(64)) { "|1" -> true; "|0" -> false; else -> return null })
            }
            return StrandedGroup(result, steps).takeIf { (result == ADDED) == steps.isNotEmpty() }
        }
    }
}
