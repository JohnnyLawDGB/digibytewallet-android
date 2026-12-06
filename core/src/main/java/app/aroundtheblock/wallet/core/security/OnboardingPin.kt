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
 * visible inside `core` only, so no screen or ViewModel can write the PIN around it.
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
    fun mustKeepPin(): Boolean = anyWalletRecordExists() && pinManager.hasPin()

    /**
     * Stores the PIN a setup flow chose. Refused with [PinKeptException], nothing written, while
     * [mustKeepPin]. With no wallet record it is the first PIN (or replaces a stale one).
     *
     * LOST-PIN-PHRASE-FIRST: with a wallet record and no PIN it is refused with [PhraseOwedException],
     * nothing written, unless this process holds the mark ([LostPinMark]) for a record that still has
     * the identity it was set for: set by a first-run restore that has just written its record from
     * the phrase typed here, or after the lost-PIN screen matched a wallet's phrase and the wallet
     * opened. The mark goes once the PIN has landed.
     */
    fun setFirstPin(pin: String) {
        if (mustKeepPin()) throw PinKeptException()
        if (anyWalletRecordExists() && !LostPinMark.honoured { recordIdentityOf(managerFactory, it) }) throw PhraseOwedException()
        pinManager.setPin(pin)
        LostPinMark.clear()
    }

    /**
     * Clears a PIN left by an earlier install, so a restore is followed by PIN setup. Only with no
     * wallet record on the device: a PIN that guards another wallet is not stale (F31). Returns
     * whether the PIN store was cleared.
     */
    fun clearStalePin(): Boolean {
        if (anyWalletRecordExists()) return false
        pinManager.clearPin()
        return true
    }
}

/** A setup flow tried to set a PIN over the one that guards a wallet already on the device. */
class PinKeptException : IllegalStateException("the stored PIN guards a wallet on this device; setup keeps it")
