package app.aroundtheblock.wallet.core.security

import app.aroundtheblock.wallet.core.wallets.WalletEntry
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.WalletStores

/**
 * PIN-LAYER over every wallet on the phone: one data key serves them all, so what an unlock does for the
 * wallet it opens is owed to the others too.
 */
class PinLayerWallets(private val registry: WalletRegistry, private val managerFactory: WalletManagerFactory) {

    /** One wallet other than the one in use, as the unlock screen offers it. */
    data class Other(val entry: WalletEntry, val scope: WalletScope, val needsPhrase: Boolean)

    /** Every READY wallet's seed record, each once (the legacy wallet's one record serves both networks). */
    internal fun everyRecord(): List<Pair<WalletEntry, WalletScope>> =
        (registry.list(false).map { it to WalletScope(it.id, false) } + registry.list(true).map { it to WalletScope(it.id, true) })
            .distinctBy { (_, scope) -> WalletStores.seedRecordPrefs(scope) }

    /** True when [scope]'s wallet opens only with its own recovery phrase, as far as this process can tell. */
    fun needsPhrase(scope: WalletScope): Boolean =
        runCatching { managerFactory.forScope(scope).pinLayerState() == PinLayerState.NEEDS_PHRASE }.getOrDefault(false)

    /** The wallets to leave [current] for, those that open first. A wallet that cannot be read is still listed. */
    fun othersThan(current: WalletScope): List<Other> = everyRecord()
        .filter { (_, scope) -> WalletStores.seedRecordPrefs(scope) != WalletStores.seedRecordPrefs(current) }
        .map { (entry, scope) ->
            val state = runCatching { managerFactory.forScope(scope).pinLayerState() }.getOrNull()
            Other(entry, scope, needsPhrase = state == PinLayerState.NEEDS_PHRASE || state == PinLayerState.LOCKED)
        }
        .sortedBy { it.needsPhrase }

    /**
     * After a PIN opened or made the data key: every record still sealed by the Keystore alone is layered
     * now, not at that wallet's next opening. Each is verified before it is replaced
     * (`WalletManager.layerIfPlain`); one whose key asks for the device lock stays as it is until a later
     * unlock. Never throws and never prompts. Call it off the main thread.
     */
    fun layerEvery() {
        if (!PinLayerKey.held()) return
        for ((_, scope) in runCatching { everyRecord() }.getOrDefault(emptyList())) {
            runCatching { managerFactory.forScope(scope).layerIfPlain() }
        }
    }
}
