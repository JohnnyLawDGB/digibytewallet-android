package app.aroundtheblock.wallet.core.security

/**
 * PIN-LAYER (docs/specs/pin-layer-seed-encryption.md): the data key, held in this process's memory
 * from the PIN unlock that opened it until the process ends, the PIN store is cleared, or a wipe.
 *
 * It is never written anywhere but wrapped under the PIN ([PinSeedLayer.wrapDataKey], in the PIN
 * store), so a fresh process cannot open a layered seed record until the PIN is typed again. That is
 * the owner's rule of 2026-12-28, "PIN once after a restart, then fingerprint": a fingerprint only lifts
 * the lock over a seed this process has already opened ([fingerprintMayUnlock]).
 *
 * Every read hands out a copy, which the caller zeroes. [PinLayerKey] is the process's one holder,
 * the one the seed records read; a test of [PinManager] alone gives it a holder of its own, so no
 * other test in the same JVM meets a key it did not hold.
 */
object PinLayerKey : DataKeyHolder()

/** Holds the data key in memory ([PinLayerKey] in the app). */
open class DataKeyHolder {
    private var key: ByteArray? = null

    /** True when a PIN typed in this process opened (or made) the data key. */
    @Synchronized
    fun held(): Boolean = key != null

    /** [idOf] the held key, or null when none is held. */
    @Synchronized
    fun heldId(): String? = key?.let(::idOf)

    /** A copy of the data key, or null when none is held. The caller zeroes it. */
    @Synchronized
    internal fun copy(): ByteArray? = key?.copyOf()

    /** Holds a copy of [dataKey]; zeroes the one held before. */
    @Synchronized
    internal fun hold(dataKey: ByteArray) {
        require(dataKey.size == PinSeedLayer.DK_BYTES) { "data key must be ${PinSeedLayer.DK_BYTES} bytes" }
        key?.fill(0)
        key = dataKey.copyOf()
    }

    /** Zeroes and drops the held key (PIN store cleared, wipe). */
    @Synchronized
    internal fun drop() {
        key?.fill(0)
        key = null
    }

    companion object {
        private val ID_LABEL = "holdfast/pin-layer/key-id/v1".toByteArray(Charsets.US_ASCII)

        /**
         * A name for [dataKey] that a seed record can carry in the open: a hash of 32 random bytes, which
         * gives nothing of them away. It tells which key a layered record needs without a Keystore call.
         */
        internal fun idOf(dataKey: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").run { update(ID_LABEL); digest(dataKey) }
                .copyOf(16).joinToString("") { "%02x".format(it) }
    }
}

/**
 * A seed record is sealed under the PIN layer and this process holds no data key that opens it: the
 * PIN has not been typed since the app started, or the PIN store that wrapped the key is gone. Only the
 * PIN (or, when the key is gone, the recovery phrase) opens it. Nothing was changed on disk.
 */
class PinLayerLockedException : IllegalStateException("the seed record needs the PIN")

/** How one wallet's record stands to the PIN layer in this process (`WalletManager.pinLayerState`). */
enum class PinLayerState {
    /** Sealed by the Keystore alone: it opens as before the layer, and is layered at a read with the key. */
    NOT_LAYERED,

    /** Sealed under the data key this process holds. */
    OPENS,

    /** Sealed under a data key, and none is held: the PIN has not been typed yet, or its key is gone. */
    LOCKED,

    /** Sealed under another data key than the one the PIN opened: only its own recovery phrase brings it back. */
    NEEDS_PHRASE,
}
