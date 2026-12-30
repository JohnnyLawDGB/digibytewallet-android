package app.aroundtheblock.wallet.core.security

import android.util.Log
import app.aroundtheblock.wallet.core.SealedIdentity
import app.aroundtheblock.wallet.core.SeedFingerprint
import app.aroundtheblock.wallet.core.wallets.FingerprintVerdict
import app.aroundtheblock.wallet.core.wallets.WalletEntry
import app.aroundtheblock.wallet.core.wallets.WalletManagerFactory
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.core.wallets.fingerprintVerdict

/**
 * LOST-PIN-PHRASE-FIRST, the process-only mark (design §3, "Onboarding interrupted").
 *
 * Set only from inside `core`, by [LostPinRecovery.accept] after a phrase matched and the wallet
 * opened. It names one record and its identity and is honoured only while that record still holds that
 * identity. Cleared when a PIN lands ([OnboardingPin.setFirstPin]) and by any wipe. Memory only: a cold
 * start always asks for the phrase. A first-run restore used to set it too, so the PIN that followed
 * its record could be set; since RESTORE-PIN-FIRST the restore stores its PIN first and sets none,
 * which closes the window the owner accepted under Q5.
 */
internal object LostPinMark {
    data class Held(val scope: WalletScope, val identity: String)

    @Volatile private var held: Held? = null

    fun set(scope: WalletScope, identity: String) {
        held = Held(scope, identity)
    }

    fun clear() {
        held = null
    }

    fun current(): Held? = held

    /**
     * True while the marked record still holds the marked identity. [identityOf] answers a scope's
     * record identity, or null when that scope holds no sealed seed.
     */
    fun honoured(identityOf: (WalletScope) -> String?): Boolean {
        val h = held ?: return false
        return try {
            identityOf(h.scope) == h.identity
        } catch (t: Throwable) {
            false
        }
    }
}

/** [scope]'s record identity, or null when it holds no sealed seed: what the process mark is checked against. */
internal fun recordIdentityOf(factory: WalletManagerFactory, scope: WalletScope): String? {
    val record = factory.forScope(scope)
    return if (record.hasSavedWallet()) record.recordIdentity() else null
}

/** A setup flow tried to set the first PIN beside a stored wallet record without that wallet's phrase. */
class PhraseOwedException : IllegalStateException("a wallet record is stored and no PIN: its recovery phrase comes first")

/** What [LostPinRecovery.check] found. */
sealed class LostPinCheck {
    /**
     * The typed phrase is the wallet of [entry] ([scope] is the network it was found on), confirmed
     * against its sealed seed. Built only here: the app cannot make one to set the mark with.
     */
    class Matched internal constructor(
        val entry: WalletEntry,
        val scope: WalletScope,
        internal val identity: String,
        /**
         * PIN-LAYER: the record is sealed under the PIN layer, whose key went with the lost PIN, so it
         * was matched on its stored fingerprint and comes back from the typed phrase.
         */
        internal val rebuild: Boolean = false,
    ) : LostPinCheck()

    /** Not a wallet on this phone (or not under the passphrase typed). Nothing changed. */
    object Mismatch : LostPinCheck()

    /** The typed phrase's identity could not be derived: no answer, nothing changed. Never "wrong". */
    object Unknown : LostPinCheck()

    /** The record whose fingerprint matched holds a sealed seed that cannot be read. */
    class RecordUnreadable internal constructor(val entry: WalletEntry) : LostPinCheck()

    /** Not the lost-PIN state (a PIN is stored, no record exists, a wipe is owed, the store cannot be read). */
    object NotNeeded : LostPinCheck()
}

/** What the phrase screen shows after [LostPinRecovery.prove]. */
sealed class LostPinOutcome {
    /** The phrase matched and the wallet opened (or, [pinOnly], the selected network holds none): set the PIN. */
    data class Opened(val pinOnly: Boolean) : LostPinOutcome()
    object Mismatch : LostPinOutcome()
    /** Could not be checked (derivation failed, or a device prompt was declined): nothing changed. */
    object Unchecked : LostPinOutcome()
    /** The wallet key is gone with the device lock: only a restore from the phrase recovers it. */
    object KeyLost : LostPinOutcome()
    /** The only wallet on this phone could not be read: erase and restore. Never with another wallet stored. */
    object Unreadable : LostPinOutcome()
    /** The active wallet could not be read; [id], whose phrase matched, is on this network: restart into it. */
    data class SwitchTo(val id: String) : LostPinOutcome()
    /**
     * The phrase is right, but the active wallet could not be read and no switch is offered (it is the
     * matched one beside other wallets, or the match is another network's). Nothing changed.
     */
    object ActiveUnreadable : LostPinOutcome()
    object NotNeeded : LostPinOutcome()
}

/**
 * LOST-PIN-PHRASE-FIRST. Invariant: with a wallet record and no PIN, a new PIN can be set only after
 * a wallet's recovery phrase (design `docs/superpowers/specs/2026-11-19-lost-pin-phrase-first-design.md`).
 *
 * Any one READY wallet's phrase is accepted, mainnet first: a testnet wallet's only when the phone
 * holds no mainnet wallet (Q1). No attempt limit and nothing counted toward wipe-after-N: there is no
 * PIN record to count against, and the phrase is 128 bits or more. The check runs only in the
 * lost-PIN state, so it never stands in for a PIN that is set (no "Forgot PIN?", Q4).
 *
 * Nothing typed is kept: the caller owns and zeroes the phrase and passphrase bytes; every seed
 * derived here is zeroed before returning.
 */
class LostPinRecovery(
    private val pinManager: PinManager,
    private val registry: WalletRegistry,
    private val managerFactory: WalletManagerFactory,
    /** BIP39 mnemonic + passphrase to the 64-byte seed (NativeBridge.mnemonicToSeed); null when it cannot. */
    private val deriveSeed: (ByteArray, ByteArray?) -> ByteArray?,
) {
    /** The scope's record identity, or null when it holds no sealed seed (the mark's question). */
    fun identityOf(scope: WalletScope): String? = recordIdentityOf(managerFactory, scope)

    /** Any wallet's seed record on this device, of either network. */
    fun anyRecordExists(): Boolean = registry.anyRecordExists()

    /** A wallet record is stored, the PIN store reads and holds no PIN, and no wipe is owed. */
    fun inLostPinState(): Boolean = try {
        pinManager.storeAvailable && registry.anyRecordExists() && !pinManager.hasPin() && !pinManager.isWipePending()
    } catch (t: Throwable) {
        false
    }

    /** The process mark lets PIN setup go on without the phrase (design §3; Q5). */
    fun markHonoured(): Boolean = LostPinMark.honoured(::identityOf)

    /**
     * The phrase screen is owed: the lost-PIN state, with no honoured mark. The routing question, so
     * it fails closed: a read that throws answers "owed" (the screen then refuses on its own check),
     * never "a wallet route may stay". A PIN store that cannot be read is not this state: the caller
     * routes that one to the store-unavailable screen before asking.
     */
    fun phraseOwed(): Boolean = try {
        pinManager.storeAvailable && registry.anyRecordExists() && !pinManager.hasPin() &&
            !pinManager.isWipePending() && !markHonoured()
    } catch (t: Throwable) {
        true
    }

    /**
     * Steps 3 and 4a: which wallet, if any, [mnemonic] + [passphrase] is. The caller owns both arrays.
     * With a stored fingerprint a wrong phrase touches no Keystore key. A record that holds none is
     * compared with its sealed seed (a decrypt per attempt, zeroed).
     *
     * @throws KeystoreUserAuthRequiredException / KeystoreKeyInvalidatedException from a sealed read.
     */
    fun check(mnemonic: ByteArray, passphrase: ByteArray?): LostPinCheck {
        if (!inLostPinState()) return LostPinCheck.NotNeeded
        // BIP39 treats an empty passphrase as none, and so does the record.
        val pass = passphrase?.takeIf { it.isNotEmpty() }
        var seed: ByteArray? = null
        try {
            seed = try {
                deriveSeed(mnemonic, pass)?.takeIf { it.isNotEmpty() }
            } catch (t: Throwable) {
                null
            } ?: return LostPinCheck.Unknown
            val v2 = SeedFingerprint.v2(seed)
            val v1 = if (pass == null) SeedFingerprint.v1(mnemonic) else null
            val unfingerprinted = mutableListOf<Pair<WalletEntry, WalletScope>>()
            for ((entry, scope) in candidates()) {
                val record = managerFactory.forScope(scope)
                when (fingerprintVerdict(record.recordIdentity(), record.recordFingerprintV1(), v2, v1)) {
                    FingerprintVerdict.SAME -> return confirm(entry, scope, v2)
                    FingerprintVerdict.NONE_STORED -> unfingerprinted += entry to scope
                    FingerprintVerdict.DIFFERENT -> Unit
                }
            }
            var unread = false
            for ((entry, scope) in unfingerprinted) {
                when (managerFactory.forScope(scope).sealedIdentityIs(v2)) {
                    SealedIdentity.SAME -> return LostPinCheck.Matched(entry, scope, v2)
                    SealedIdentity.DIFFERENT -> Unit
                    // A layered record always stores its fingerprint; one that does not cannot be compared.
                    SealedIdentity.UNREADABLE, SealedIdentity.LAYERED -> unread = true
                }
            }
            // A record that could not be compared may be this phrase's: "could not be checked", never "wrong".
            return if (unread) LostPinCheck.Unknown else LostPinCheck.Mismatch
        } finally {
            seed?.fill(0)
        }
    }

    /** Step 4a: the sealed seed of the record whose fingerprint matched is the authority. */
    private fun confirm(entry: WalletEntry, scope: WalletScope, v2: String): LostPinCheck =
        when (managerFactory.forScope(scope).sealedIdentityIs(v2)) {
            SealedIdentity.SAME -> LostPinCheck.Matched(entry, scope, v2)
            // An edited fingerprint: the sealed wallet is another one.
            SealedIdentity.DIFFERENT -> LostPinCheck.Mismatch
            SealedIdentity.UNREADABLE -> LostPinCheck.RecordUnreadable(entry)
            // PIN-LAYER: the sealed seed cannot be opened without the lost PIN's key. The stored
            // fingerprint matched; the rebuild checks that identity again before it writes anything.
            SealedIdentity.LAYERED -> LostPinCheck.Matched(entry, scope, v2, rebuild = true)
        }

    /** READY wallets on mainnet; testnet's only when the phone holds no mainnet wallet (Q1). */
    private fun candidates(): List<Pair<WalletEntry, WalletScope>> {
        val mainnet = registry.list(false)
        return if (mainnet.isNotEmpty()) {
            mainnet.map { it to WalletScope(it.id, false) }
        } else {
            registry.list(true).map { it to WalletScope(it.id, true) }
        }
    }

    /**
     * After step 4b opened the wallet (or the selected network holds none): mark the matched record so
     * PIN setup may store a PIN. Refused while a PIN is stored. True when the mark was set.
     */
    fun accept(match: LostPinCheck.Matched): Boolean {
        if (!inLostPinState()) return false
        LostPinMark.set(match.scope, match.identity)
        return true
    }

    /**
     * The whole of steps 3 and 4: [check], then the active wallet's own open ([openActive], the
     * unchanged unlock path), then [accept]. A device-credential prompt ([deviceCredential], true when
     * the user confirmed) is raised once per Keystore read that asks for it, with one retry. No PIN is
     * stored here; the mark is set only after the wallet opened. The caller owns and zeroes the arrays.
     *
     * @param activeHasWallet whether the selected network holds a wallet (step 4c when not).
     * @param openActive the active wallet's restore from its record; throws as `restoreFromDisk`.
     * @param rebuildActive PIN-LAYER: writes the active wallet's layered record again from the typed
     *   phrase and passphrase (`WalletManager.rebuildLayeredRecordFromPhrase`); true when it did.
     */
    suspend fun prove(
        mnemonic: ByteArray,
        passphrase: ByteArray?,
        activeHasWallet: Boolean,
        activeId: String,
        activeTestnet: Boolean,
        openActive: () -> Boolean,
        deviceCredential: suspend () -> Boolean,
        rebuildActive: (ByteArray, ByteArray?) -> Boolean = { _, _ -> false },
    ): LostPinOutcome {
        val checked = authed(deviceCredential) { check(mnemonic, passphrase) }
        val match = when (checked) {
            Authed.Declined -> return LostPinOutcome.Unchecked
            Authed.KeyLost -> return LostPinOutcome.KeyLost
            is Authed.Ok -> when (val c = checked.value) {
                is LostPinCheck.Matched -> c
                LostPinCheck.Mismatch -> return LostPinOutcome.Mismatch
                LostPinCheck.Unknown -> return LostPinOutcome.Unchecked
                LostPinCheck.NotNeeded -> return LostPinOutcome.NotNeeded
                // "Clear storage" erases every wallet on the phone: advised only when there is one.
                is LostPinCheck.RecordUnreadable ->
                    return if (onlyOneWallet()) LostPinOutcome.Unreadable else LostPinOutcome.Unchecked
            }
        }
        if (!activeHasWallet) {
            return if (accept(match)) LostPinOutcome.Opened(pinOnly = true) else LostPinOutcome.NotNeeded
        }
        // PIN-LAYER, owner decision 2026-12-28: a layered record comes back only from its phrase.
        val matchIsActive = match.entry.id == activeId && match.scope.testnet == activeTestnet
        if (match.rebuild && matchIsActive) {
            val rebuilt = when (val r = authed(deviceCredential) { rebuildActive(mnemonic, passphrase) }) {
                Authed.Declined -> return LostPinOutcome.Unchecked
                Authed.KeyLost -> return LostPinOutcome.KeyLost
                is Authed.Ok -> r.value
            }
            if (!rebuilt) return if (onlyOneWallet()) LostPinOutcome.Unreadable else LostPinOutcome.ActiveUnreadable
        }
        val opened = when (val o = authed(deviceCredential) { openActiveOrLayered(openActive) }) {
            Authed.Declined -> return LostPinOutcome.Unchecked
            Authed.KeyLost -> return LostPinOutcome.KeyLost
            is Authed.Ok -> o.value
        }
        if (opened) return if (accept(match)) LostPinOutcome.Opened(pinOnly = false) else LostPinOutcome.NotNeeded
        // The active wallet did not open. "Clear this app's storage" erases EVERY wallet on the phone,
        // so it is advised only when the phone holds one wallet, never on the proof of one phrase
        // beside others, even the active wallet's own.
        return when {
            onlyOneWallet() -> LostPinOutcome.Unreadable
            match.entry.id != activeId && match.scope.testnet == activeTestnet -> LostPinOutcome.SwitchTo(match.entry.id)
            else -> LostPinOutcome.ActiveUnreadable
        }
    }

    /** [openActive], with a record still closed by the PIN layer read as "did not open". */
    private fun openActiveOrLayered(openActive: () -> Boolean): Boolean = try {
        openActive()
    } catch (e: PinLayerLockedException) {
        false
    }

    /** One wallet on the phone, either network. A registry that cannot be read is not "one". */
    private fun onlyOneWallet(): Boolean =
        runCatching { (registry.list(false) + registry.list(true)).distinctBy { it.id }.size <= 1 }.getOrDefault(false)

    private sealed class Authed<out T> {
        class Ok<T>(val value: T) : Authed<T>()
        object Declined : Authed<Nothing>()
        object KeyLost : Authed<Nothing>()
    }

    private suspend fun <T> authed(prompt: suspend () -> Boolean, block: () -> T): Authed<T> = try {
        Authed.Ok(block())
    } catch (e: KeystoreUserAuthRequiredException) {
        if (!prompt()) {
            Authed.Declined
        } else {
            try {
                Authed.Ok(block())
            } catch (e2: KeystoreUserAuthRequiredException) {
                Authed.Declined
            } catch (e2: KeystoreKeyInvalidatedException) {
                Authed.KeyLost
            }
        }
    } catch (e: KeystoreKeyInvalidatedException) {
        runCatching { Log.w(TAG, "wallet key invalidated") }
        Authed.KeyLost
    }

    private companion object {
        const val TAG = "LostPinRecovery"
    }
}
