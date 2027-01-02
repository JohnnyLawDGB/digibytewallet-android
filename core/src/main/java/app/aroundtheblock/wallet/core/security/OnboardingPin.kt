package app.aroundtheblock.wallet.core.security

import app.aroundtheblock.wallet.core.wallets.WalletRegistry

/**
 * The app PIN as onboarding may touch it: the ONLY PIN writes the setup screens can reach.
 *
 * INT-2026-11-19-B. Invariant: no onboarding path replaces or clears the app PIN while any wallet
 * record exists. One PIN guards every wallet on the device, on either network, so a setup flow
 * that starts while a wallet and its PIN are stored keeps that PIN and sets none
 * ([mustKeepPin]); the flow asks for the PIN instead, through the app's one PIN check.
 *
 * The rule lives here and not at the callers: [PinManager.setPin] and [PinManager.clearPin] are
 * visible inside `core` only, so no screen or ViewModel can write the PIN around it. Setup clears no
 * PIN at all (RESTORE-PIN-FIRST removed the one clear it had, `clearStalePin`).
 *
 * A PIN store that cannot be read while a wallet record exists throws from every call here; it is
 * never read as "no PIN".
 *
 * It takes the registry itself, not a question about it: "any wallet record" cannot be narrowed
 * (to one network, or to nothing) by whoever builds this.
 */
class OnboardingPin(
    private val pinManager: PinManager,
    private val registry: WalletRegistry,
    /**
     * LOST-PIN-PHRASE-FIRST: reads the record the process mark ([LostPinMark]) names, to check it
     * still holds the identity the mark was set for. Like the registry, the factory itself, not a
     * question about it.
     */
    private val managerFactory: app.aroundtheblock.wallet.core.wallets.WalletManagerFactory,
) {
    /** Any wallet's seed record on this device, of either network and in any registry state. */
    private fun anyWalletRecordExists(): Boolean = registry.anyRecordExists()

    /**
     * True while a wallet record exists and a PIN is stored: that PIN guards the wallet, and
     * onboarding must ask for it and keep it. False on a device with no wallet record (a PIN
     * stored there is stale, and the PIN store is not asked), and false with no PIN stored.
     */
    fun mustKeepPin(): Boolean = anyWalletRecordExists() && pinManager.hasPin() && !forgottenPinProved()

    /**
     * "Forgot PIN?" (owner, 2026-12-31): a stored wallet's phrase was proven in this process in place of
     * the PIN ([LostPinRecovery.prove]), so the stored PIN may be replaced, once.
     */
    fun forgottenPinProved(): Boolean = LostPinMark.replacesPin { recordIdentityOf(managerFactory, it) }

    /** The PIN setup's fingerprint answer: on only after a successful prompt. False when it did not land. */
    fun setFingerprint(on: Boolean): Boolean = runCatching { pinManager.setFingerprint(on) }.isSuccess

    /**
     * Stores the PIN a setup flow chose. Refused with [PinKeptException], nothing written, while
     * [mustKeepPin]. With no wallet record it is the first PIN (or replaces a stale one).
     *
     * With no wallet record a PIN an earlier install left is replaced here, with its owed wipe and its
     * wipe-after-N setting: a restore stores its PIN before its record (RESTORE-PIN-FIRST), as a create
     * does, so no setup clears a PIN first. Over a stored record (the lost-PIN mark) the PIN is stored
     * as Settings stores one, and the wipe-after-N setting stays.
     *
     * LOST-PIN-PHRASE-FIRST: with a wallet record and no PIN it is refused with [PhraseOwedException],
     * nothing written, unless this process holds the mark ([LostPinMark]) for a record that still has
     * the identity it was set for: set after the lost-PIN screen matched a wallet's phrase and the
     * wallet opened. The mark goes once the PIN has landed.
     */
    fun setFirstPin(pin: String) {
        if (mustKeepPin()) throw PinKeptException()
        val recordStored = anyWalletRecordExists()
        if (recordStored && pinManager.hasPin()) {
            // mustKeepPin answered no with a PIN stored: only a proven phrase does that.
            pinManager.replaceForgottenPin(pin)
            LostPinMark.clear()
            PinLayerWallets(registry, managerFactory).layerEvery()
            return
        }
        if (recordStored && !LostPinMark.honoured { recordIdentityOf(managerFactory, it) }) throw PhraseOwedException()
        if (recordStored) {
            // The lost-PIN mark's branch: a wallet is stored, and what the PIN store still holds of it
            // (the wipe-after-N choice) stays. A wipe that is owed never gets here (LostPinRecovery).
            pinManager.setPin(pin)
            PinLayerWallets(registry, managerFactory).layerEvery()
        } else {
            // No record to guard: nothing of an earlier install's PIN store carries over to the wallet
            // about to be written, no owed wipe and no wipe-after-N (PinManager.setFirstPin, one write).
            pinManager.setFirstPin(pin)
        }
        LostPinMark.clear()
    }
}

/** A setup flow tried to set a PIN over the one that guards a wallet already on the device. */
class PinKeptException : IllegalStateException("the stored PIN guards a wallet on this device; setup keeps it")
