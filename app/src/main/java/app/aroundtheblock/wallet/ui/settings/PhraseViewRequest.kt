package app.aroundtheblock.wallet.ui.settings

import java.util.concurrent.atomic.AtomicBoolean

/**
 * "View phrase" on [app.aroundtheblock.wallet.ui.components.PinLayerNotice]: Security settings opens on its own
 * "View recovery phrase" step. It grants nothing: the phrase still takes that step's warning, the PIN and the
 * fingerprint ([SeedViewGate]).
 */
object PhraseViewRequest {
    private val asked = AtomicBoolean(false)
    fun ask() = asked.set(true)
    fun take(): Boolean = asked.getAndSet(false)
}
