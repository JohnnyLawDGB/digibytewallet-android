package app.aroundtheblock.wallet.core.recovery

import app.aroundtheblock.wallet.core.send.SendOrder

/** A recovery test's send: [txid] handed to the publisher, or (null) a send that was not held. */
internal fun relay(txid: String?): SendOrder.Outcome =
    txid?.let { SendOrder.Outcome.Sent(it, published = true) } ?: SendOrder.Outcome.NotSent
