package app.aroundtheblock.wallet.core.security

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.signal.argon2.Argon2
import org.signal.argon2.Type
import org.signal.argon2.Version
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Result of a [PinManager.verifyPin] call. Replaces the old `Boolean` return so
 * every caller enforces the persisted rate-limit uniformly.
 *
 * [Success] is the ONLY valid-credential outcome, so it could later split into
 * variants without any change to the rate-limit logic — the limiter distinguishes
 * valid from invalid and nothing else. (The duress/decoy PIN that shape was
 * originally kept open for was cancelled 2026-08-16; the shape costs nothing and
 * is left as-is.)
 */
sealed interface PinVerifyResult {
    /** Correct PIN. Counters were reset. */
    data object Success : PinVerifyResult

    /** Wrong PIN. [failCount] is the new consecutive-failure count, wrong phrases included; [lockedUntil]
     *  is when the cooldown this failure started ends, as a wall-clock epoch-ms for the
     *  screens to count down to (the cooldown itself runs on [PinClock.sinceBootMs]), or
     *  null if this failure did not start a cooldown (still within the free attempts). */
    data class Wrong(val failCount: Int, val lockedUntil: Long?) : PinVerifyResult

    /** Already locked out — the PIN was NOT checked (compare never ran). [until]
     *  is when the cooldown ends, as a wall-clock epoch-ms for the screens to count down
     *  to: the wall clock now plus the time left on [PinClock.sinceBootMs]. */
    data class LockedOut(val until: Long) : PinVerifyResult

    /**
     * PIN-LAYER: the PIN is right, but the step that opens (or makes) the wallets' data key could not run
     * now: no memory for the KDF, or the store or Keystore did not answer. Nothing was unlocked, changed or
     * lost; the same PIN may be entered again. Never read as [Success], and never as a lost key.
     */
    data object KeyNotReady : PinVerifyResult

    /**
     * PIN-LAYER: the PIN is right, and it is proven that no stored key opens the wallets sealed under the
     * layer: the wrapped key is not there, is malformed, or does not open with this PIN (twice). Those
     * wallets need their own recovery phrase; one that is not layered still opens. Nothing was changed.
     */
    data object KeyLost : PinVerifyResult

    /** Wipe-after-N is enabled AND the failure count reached the wipe threshold.
     *  [PinManager] cannot wipe the wallet itself (it only owns `dgb_pin_store`);
     *  the CALLER performs the destructive wallet wipe + routes to onboarding.
     *  A `pin_wipe_pending` flag is set so a kill mid-wipe completes on next launch. */
    data object ShouldWipe : PinVerifyResult

    /** The PIN could not be checked at all: the hashing library failed before any comparison was
     *  made, so nothing is known about the entry. It is neither a right nor a wrong PIN and NOTHING
     *  was counted — the failure counter, the cooldown and wipe-after-N are exactly as they were.
     *  The caller says so and lets the owner enter the PIN again. */
    data object Unavailable : PinVerifyResult
}

/**
 * Minimal key/value abstraction over the PIN store: the sealed file [FilePinStore] (PIN-STORE), or the
 * old `dgb_pin_store` EncryptedSharedPreferences for a session whose migration could not be done.
 *
 * Extracting this seam keeps the rate-limit state machine PURE-JVM unit-testable
 * (no Robolectric / AndroidX Security in the test path — the core module has
 * neither): tests drive [PinManager] over an in-memory fake, and constructing a
 * fresh [PinManager] over the SAME store instance simulates a force-stop (the
 * persisted lockout survives).
 */
interface PinStore {
    fun getInt(key: String, def: Int): Int
    fun getLong(key: String, def: Long): Long
    fun getString(key: String): String?
    fun getBoolean(key: String, def: Boolean): Boolean
    fun contains(key: String): Boolean

    /** [getString] from where the value is kept, not from what this process remembers of it. A store that
     *  holds its entries in memory overrides this; it throws when the store cannot be read back. */
    fun readBack(key: String): String? = getString(key)
    fun putInt(key: String, value: Int)
    fun putLong(key: String, value: Long)
    fun putString(key: String, value: String)
    fun putBoolean(key: String, value: Boolean)
    fun remove(key: String)
    fun clear()

    /** Stores every change in [edit] together: a process stopped there leaves all of them stored or none.
     *  A store that persists overrides this with one commit. This default applies them one at a time,
     *  which is only right for a store that keeps nothing across a process stop. */
    fun commit(edit: PinStoreEdit) {
        edit.removals.forEach { remove(it) }
        edit.ints.forEach { (key, value) -> putInt(key, value) }
        edit.longs.forEach { (key, value) -> putLong(key, value) }
        edit.booleans.forEach { (key, value) -> putBoolean(key, value) }
        edit.strings.forEach { (key, value) -> putString(key, value) }
    }
}

/** Changes to the PIN store that [PinStore.commit] stores together, or not at all. */
class PinStoreEdit {
    internal val ints = LinkedHashMap<String, Int>()
    internal val longs = LinkedHashMap<String, Long>()
    internal val booleans = LinkedHashMap<String, Boolean>()
    internal val strings = LinkedHashMap<String, String>()
    internal val removals = LinkedHashSet<String>()

    fun putInt(key: String, value: Int): PinStoreEdit = apply { ints[key] = value }
    fun putLong(key: String, value: Long): PinStoreEdit = apply { longs[key] = value }
    fun putBoolean(key: String, value: Boolean): PinStoreEdit = apply { booleans[key] = value }
    fun putString(key: String, value: String): PinStoreEdit = apply { strings[key] = value }
    fun remove(key: String): PinStoreEdit = apply { removals += key }
}

/**
 * The Argon2id hash [PinManager] stores and checks PINs with: the PIN's bytes and the salt in, the
 * 32-byte hash out. It THROWS when the hash cannot be computed (the native library did not load, or
 * the memory it asks for was not there); [PinManager] reads a throw as "not checked", never as a
 * wrong PIN. Replacing the hashing library means replacing [SignalArgon2id], and nothing else.
 */
internal fun interface Argon2idHash {
    fun hash(pin: ByteArray, salt: ByteArray): ByteArray
}

/**
 * Argon2id through the Signal library, with the parameters per OWASP recommendations for
 * interactive login (t=3, m=64MiB, p=4):
 * - iterations: 3
 * - memory: 65536 KiB (64 MiB)
 * - parallelism: 4
 * - hashLength: 32 bytes
 */
internal object SignalArgon2id : Argon2idHash {
    /** One run at a time in the whole process: two at once would ask for 128 MiB. */
    @Synchronized
    override fun hash(pin: ByteArray, salt: ByteArray): ByteArray = try {
        Argon2.Builder(Version.V13)
            .type(Type.Argon2id)
            .iterations(3)
            .memoryCostKiB(65536)
            .parallelism(4)
            .hashLength(32)
            .build()
            .hash(pin, salt)
            .hash
    } catch (e: OutOfMemoryError) {
        throw KdfUnavailableException(e)
    }
}

/**
 * The clocks the PIN cooldown reads. A cooldown RUNS on [sinceBootMs] alone, a clock nothing in
 * Settings can move. [wallMs] is read only to say when a cooldown ends as the wall-clock time the
 * screens count down to — never to decide whether it has ended.
 */
internal interface PinClock {
    /** Milliseconds since this boot, deep sleep included (`SystemClock.elapsedRealtime()`). The
     *  owner cannot set it, and it starts again from zero at every boot. */
    fun sinceBootMs(): Long

    /** Which boot this is (`Settings.Global.BOOT_COUNT`), or [UNKNOWN_BOOT] where it cannot be read. */
    fun bootCount(): Int

    /** The wall clock (`System.currentTimeMillis()`), which the owner can set to anything. */
    fun wallMs(): Long

    companion object {
        const val UNKNOWN_BOOT = -1
    }
}

/**
 * The device's clocks. [resolver] reads the boot count. Without one, or where the setting cannot be
 * read, the boot count is [PinClock.UNKNOWN_BOOT], and a reboot is then recognised only by
 * [sinceBootMs] reading less than it did when the cooldown was last measured.
 */
internal class DeviceClock(private val resolver: ContentResolver?) : PinClock {
    override fun sinceBootMs(): Long = SystemClock.elapsedRealtime()

    override fun bootCount(): Int {
        val resolver = resolver ?: return PinClock.UNKNOWN_BOOT
        return try {
            Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, PinClock.UNKNOWN_BOOT)
        } catch (e: Exception) {
            PinClock.UNKNOWN_BOOT
        }
    }

    override fun wallMs(): Long = System.currentTimeMillis()
}

/**
 * The PIN store when it cannot be opened (4.1.2 row 23; PIN-STORE: also a sealed file that is there and
 * cannot be read): a Keystore or keyset fault made EncryptedSharedPreferences.create throw inside the Hilt-built [PinManager], so the activity died at
 * injection on every launch. Every operation refuses -- it is never read as "no PIN", which would let
 * anyone holding the phone set a new one -- and the store on disk is left exactly as it is (deleting
 * it would clear `pin_wipe_pending` and turn the fault into a PIN reset).
 */
internal object UnavailablePinStore : PinStore {
    private fun refuse(): Nothing = throw IllegalStateException("the PIN store could not be opened")
    override fun getInt(key: String, def: Int): Int = refuse()
    override fun getLong(key: String, def: Long): Long = refuse()
    override fun getString(key: String): String? = refuse()
    override fun getBoolean(key: String, def: Boolean): Boolean = refuse()
    override fun contains(key: String): Boolean = refuse()
    override fun putInt(key: String, value: Int) = refuse()
    override fun putLong(key: String, value: Long) = refuse()
    override fun putString(key: String, value: String) = refuse()
    override fun putBoolean(key: String, value: Boolean) = refuse()
    override fun remove(key: String) = refuse()
    override fun clear() = refuse()
    override fun commit(edit: PinStoreEdit) = refuse()
}

/**
 * The OLD PIN store, the `dgb_pin_store` EncryptedSharedPreferences (androidx.security-crypto, an alpha
 * library). PIN-STORE: it is no longer the store. [PinStoreMigration] reads it once, copies it into the
 * sealed file and deletes it; it serves a session only when that migration could not be done, and is
 * then tried again at the next launch. Writes use `commit()` (synchronous), as they always did.
 */
internal class LegacyEncryptedPrefsPinStore(private val context: Context) : LegacyPinStore {

    override fun exists(): Boolean {
        val dir = java.io.File(context.applicationInfo.dataDir, "shared_prefs")
        return java.io.File(dir, "$NAME.xml").exists() || java.io.File(dir, "$NAME.xml.bak").exists()
    }

    override fun open(): LegacyPinStore.Opened = Opened(context)

    override fun delete(): Boolean = context.deleteSharedPreferences(NAME) || !exists()

    private class Opened(context: Context) : LegacyPinStore.Opened {
        private val prefs: SharedPreferences

        init {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            prefs = EncryptedSharedPreferences.create(
                context,
                NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        // EncryptedSharedPreferences.getAll() leaves out its own keyset entries.
        override fun all(): Map<String, Any?> = prefs.all

        override fun getInt(key: String, def: Int): Int = prefs.getInt(key, def)
        override fun getLong(key: String, def: Long): Long = prefs.getLong(key, def)
        override fun getString(key: String): String? = prefs.getString(key, null)
        override fun getBoolean(key: String, def: Boolean): Boolean = prefs.getBoolean(key, def)
        override fun contains(key: String): Boolean = prefs.contains(key)
        // A commit() that returns false did not land: thrown, as the sealed file's writes are, so the
        // session's fail-closed paths see it (PIN-STORE review item 2).
        private fun landed(ok: Boolean) { if (!ok) throw PinStoreWriteException("the old PIN store write did not land") }
        override fun putInt(key: String, value: Int) = landed(prefs.edit().putInt(key, value).commit())
        override fun putLong(key: String, value: Long) = landed(prefs.edit().putLong(key, value).commit())
        override fun putString(key: String, value: String) = landed(prefs.edit().putString(key, value).commit())
        override fun putBoolean(key: String, value: Boolean) = landed(prefs.edit().putBoolean(key, value).commit())
        override fun remove(key: String) = landed(prefs.edit().remove(key).commit())
        override fun clear() = landed(prefs.edit().clear().commit())

        override fun commit(edit: PinStoreEdit) {
            val editor = prefs.edit()
            edit.removals.forEach { editor.remove(it) }
            edit.ints.forEach { (key, value) -> editor.putInt(key, value) }
            edit.longs.forEach { (key, value) -> editor.putLong(key, value) }
            edit.booleans.forEach { (key, value) -> editor.putBoolean(key, value) }
            edit.strings.forEach { (key, value) -> editor.putString(key, value) }
            landed(editor.commit())
        }
    }

    private companion object {
        const val NAME = "dgb_pin_store"
    }
}

/**
 * PIN storage + verification with a persisted, tamper-resistant rate-limit.
 *
 * The counter and lockout live in `dgb_pin_store` ONLY — never the Room DB, which
 * [app.aroundtheblock.wallet.StaleDataWiper] wipes on crash-loop recovery (that would reset an
 * attacker's count). They survive force-stop and are cleared atomically by
 * [clearPin].
 *
 * Rate-limit (confirmed defaults): 3 free attempts, then 1 / 5 / 30 / 60-minute
 * cooldowns; optional wipe-after-N (default OFF) once the failure count reaches
 * [WIPE_THRESHOLD]. See the design spec at
 * `docs/superpowers/specs/2026-07-16-pin-rate-limit-design.md`.
 *
 * A cooldown runs on the monotonic clock ([PinClock.sinceBootMs]). The wall clock never decides
 * whether one has ended, so setting the date neither ends, lengthens nor starts one. The time a
 * cooldown still has to run is stored with the monotonic reading, and the boot, it was measured at,
 * and is measured again each time it is read. That clock starts again from zero at every boot: in a
 * new boot its reading is the time the device has run since it started, and that counts. The time from
 * the last reading through the shutdown cannot be known without the wall clock and does not count, so
 * a reboot never takes more off a cooldown than the time since boot.
 */
class PinManager internal constructor(
    private val store: PinStore,
    /** The one Argon2id call. Production always uses [SignalArgon2id]; tests put a stand-in here. */
    private val argon2id: Argon2idHash = SignalArgon2id,
    /** The clocks the cooldown reads. Production passes [DeviceClock] with the content resolver; tests put a fake here. */
    private val clock: PinClock = DeviceClock(resolver = null),
    /**
     * PIN-LAYER: where a verified PIN's data key is held. Production passes [PinLayerKey], the holder
     * the seed records read; a test's own holder keeps the key out of every other test in the JVM.
     */
    private val layerKey: DataKeyHolder = DataKeyHolder(),
    /**
     * PIN-LAYER: the IDs of the data keys the seed records on this phone are sealed under, of either
     * network. Asked before a data key is made (with one there, a missing key is lost, never simply new)
     * and before an old one is dropped. Throws when the records cannot be listed.
     */
    private val recordKeyIds: () -> Set<String> = { emptySet() },
    /** The same for dropping a kept key, where null says it cannot be told: then every kept key stays. */
    private val recordKeyIdsForDrop: () -> Set<String>? = recordKeyIds,
    /** [FirstPinPolicy.FINGERPRINT_CLEARS_COUNT]; a test gives both answers. */
    private val fingerprintClearsCountBeforeFirstPin: Boolean = FirstPinPolicy.FINGERPRINT_CLEARS_COUNT,
) {

    /** Production constructor used by Hilt — the sealed PIN store file (PIN-STORE), migrated from the old
     *  EncryptedSharedPreferences on first open. A store that cannot be opened -- the file there and
     *  unreadable, or the old store failing to open -- becomes [UnavailablePinStore] rather than a crash
     *  at injection, and never "no PIN". */
    constructor(context: Context) : this(openStore { PinStoreMigration.open(context) }, clock = DeviceClock(context.contentResolver), layerKey = PinLayerKey,
        recordKeyIds = { app.aroundtheblock.wallet.core.wallets.ActiveWallet.layerKeyIds(context) },
        recordKeyIdsForDrop = { app.aroundtheblock.wallet.core.wallets.ActiveWallet.layerKeyIdsForDrop(context) })

    /** False when the PIN store could not be opened: nothing can be checked, so nothing is unlocked
     *  and no new PIN can be set. The app shows the PIN-store-unavailable screen instead. */
    val storeAvailable: Boolean get() = store !== UnavailablePinStore

    companion object {
        /** [open] the store, or [UnavailablePinStore] when it throws (a Keystore or keyset fault). */
        internal fun openStore(open: () -> PinStore): PinStore = try {
            open()
        } catch (t: Throwable) {
            android.util.Log.e("PinManager", "the PIN store could not be opened: ${t.javaClass.simpleName}")
            UnavailablePinStore
        }

        // Persisted state keys (all in dgb_pin_store).
        private const val KEY_HASH = "pin_hash"
        private const val KEY_SALT = "pin_salt"
        private const val KEY_METHOD = "pin_method"
        private const val METHOD_ARGON2ID = "argon2id"
        private const val KEY_FAIL_COUNT = "pin_fail_count"

        // Wrong phrases typed under "Forgot PIN?" since the last right PIN. Added to the wrong PINs for the
        // one cooldown both share; never part of what wipe-after-N counts (owner, 2027-01-01).
        private const val KEY_PHRASE_FAIL_COUNT = "pin_phrase_fail_count"
        // The running cooldown: the time it still had to run when last measured, and the monotonic
        // reading and the boot it was measured at. No time left (absent or 0) = no cooldown.
        private const val KEY_COOLDOWN_LEFT_MS = "pin_cooldown_left_ms"
        private const val KEY_COOLDOWN_MEASURED_AT = "pin_cooldown_measured_at"
        private const val KEY_COOLDOWN_BOOT = "pin_cooldown_boot"
        // Written by 4.0.89 and earlier, which kept the cooldown on the wall clock: read once, to
        // carry a cooldown still running over (see carryOverWallClockCooldown), then removed.
        private const val KEY_WALL_LOCKOUT_UNTIL = "pin_lockout_until"
        private const val KEY_WALL_LAST_FAIL_AT = "pin_last_fail_at"
        private const val KEY_WIPE_AFTER_N = "pin_wipe_after_n"
        private const val KEY_WIPE_PENDING = "pin_wipe_pending"
        // PIN-LAYER: the seed records' data key, wrapped under the PIN (PinSeedLayer.wrapDataKey), hex.
        // Beside the verifier, so a PIN change rewrites both in one commit and clearing the store
        // (a wipe) leaves every layered seed record unreadable, as a wipe should.
        private const val KEY_DATA_KEY = "pin_layer_dk"

        // Which key that is (DataKeyHolder.idOf), written with it.
        private const val KEY_DATA_KEY_ID = "pin_layer_dk_id"

        // Wrapped keys another one has replaced, each still under the PIN it had then: "id:blob;id:blob",
        // oldest first. Kept only while a seed record names them (owner, 2027-01-01).
        private const val KEY_DATA_KEYS_KEPT = "pin_layer_dk_kept"
        private const val UNKNOWN_KEY_ID = "?"

        /** As many as there are wallet slots on both networks: each kept key has a record that needs it. */
        internal const val KEPT_KEYS_MAX = 2 * app.aroundtheblock.wallet.core.wallets.WalletRegistry.MAX_PER_NETWORK

        // The right PIN was entered at least once since the layer came: a fingerprint opens no wallet from
        // disk any more, also on a phone where no data key can be made.
        private const val KEY_PIN_TYPED = "pin_layer_pin_typed"

        // A new wrapped key, stored to be read back and opened before it takes KEY_DATA_KEY's place. One
        // left by a stop in between is never read, and goes with the next PIN or key write.
        private const val KEY_DATA_KEY_STAGED = "pin_layer_dk_next"

        // The key was lost (PinVerifyResult.KeyLost) and a wallet's phrase was proven since: the next PIN
        // may make a new key although other wallets are still sealed under the lost one.
        private const val KEY_NEW_KEY_ALLOWED = "pin_layer_new_key_allowed"

        // The one-time notice that the PIN now locks the keys too: true = owed, false = answered. Written
        // with the first key an unlock makes; a PIN setup never owes it (its screen says the same).
        private const val KEY_LAYER_NOTICE = "pin_layer_notice"

        // #217: whether the user turned the fingerprint on. Absent: a PIN from 4.1.6 or before, where it
        // was on for every phone that could.
        private const val KEY_FINGERPRINT = "pin_fingerprint"

        /** Consecutive wrong attempts allowed with NO cooldown. The first cooldown
         *  starts at failCount == FREE_ATTEMPTS + 1. */
        const val FREE_ATTEMPTS = 3

        /** Total consecutive failures that trigger a wipe when wipe-after-N is on. */
        const val WIPE_THRESHOLD = 10

        /** Longest cooldown — also the most a cooldown carried over from the wall clock keeps. */
        const val MAX_COOLDOWN_MS = 3_600_000L // 60 min

        /**
         * Backoff schedule (pure, unit-testable in isolation):
         *   failCount 1..3 -> 0 (free)
         *   4 -> 60_000 (1 min), 5 -> 300_000 (5 min),
         *   6 -> 1_800_000 (30 min), >=7 -> 3_600_000 (60 min)
         */
        fun cooldownMsForFailCount(n: Int): Long = when {
            n <= FREE_ATTEMPTS -> 0L
            n == 4 -> 60_000L
            n == 5 -> 300_000L
            n == 6 -> 1_800_000L
            else -> MAX_COOLDOWN_MS
        }
    }

    // ── PIN storage ───────────────────────────────────────────────────────────

    /**
     * Stores [pin] over whatever is stored, keeping the wipe-after-N setting. Visible inside `core`
     * only (INT-2026-11-19-B): the app reaches it through [changePin] (Security settings) or
     * [OnboardingPin.setFirstPin] over a proved record (the lost-PIN mark), never directly.
     */
    @Synchronized
    internal fun setPin(pin: String) {
        val edit = pinRecord(pin)
        // Set through the lost-PIN phrase: PIN setup offers the fingerprint again, off until it is taken.
        if (!store.contains(KEY_HASH)) edit.putBoolean(KEY_FINGERPRINT, false)
        storeWithDataKey(edit, pin)
    }

    /**
     * "Forgot PIN?" ([OnboardingPin.setFirstPin], after a wallet's phrase was proven): replaces the stored
     * PIN and makes a NEW data key, so the phrase of one wallet opens no other. The proven wallet's record
     * is plain by now ([LostPinRecovery.prove]); every other layered one needs its own phrase.
     */
    @Synchronized
    internal fun replaceForgottenPin(pin: String) =
        storeWithDataKey(pinRecord(pin).putBoolean(KEY_FINGERPRINT, false), pin, newKey = true)

    /**
     * Stores the FIRST PIN of a setup with NO wallet record on the device ([OnboardingPin.setFirstPin]
     * only, and only on that branch; over a stored record it uses [setPin]). As
     * [setPin], and in the same one write it drops an owed wipe and the wipe-after-N setting an earlier
     * install or wallet left in the store: the wallet about to be written starts with neither
     * (RESTORE-PIN-FIRST review). [setPin] keeps them, so a change in Settings keeps the owner's choice.
     * The in-process owed wipe goes only once the write has landed.
     */
    @Synchronized
    internal fun setFirstPin(pin: String) {
        storeWithDataKey(
            pinRecord(pin).remove(KEY_WIPE_PENDING).remove(KEY_WIPE_AFTER_N).putBoolean(KEY_FINGERPRINT, false),
            pin, firstPin = true,
        )
        wipeOwedInProcess = false
    }

    /**
     * PIN-LAYER: stores [edit] (a new PIN's record) with the data key wrapped under [pin], in one commit.
     *
     * - The key held in this process (a PIN change, which has just verified the old PIN) is kept and
     *   re-wrapped: the seed records are never touched by a PIN change.
     * - With none held, a new key is made only where it orphans nothing that still opened: a first PIN
     *   ([firstPin]), no PIN stored (the lost-PIN path after the phrase), a forgotten PIN after the phrase
     *   ([newKey]), or no key and no layered record anywhere. Otherwise refused, nothing written.
     * - The new wrapped key is proven BEFORE the swap ([stagedAndProven]): until this one commit lands,
     *   the old PIN and the old wrapped key are what the store holds. Any failure throws with both in place.
     * - A PIN under [PinSeedLayer.PIN_MIN_DIGITS] digits wraps nothing (the records stay as today;
     *   every PIN screen takes 6), and is refused over a stored key, which it would orphan.
     * - On a phone where Argon2id did not run for the PIN's own hash either (a PBKDF2 record), a first key
     *   is not made and the PIN is set without the layer, as before it; the next unlock tries again.
     */
    private fun storeWithDataKey(edit: PinStoreEdit, pin: String, firstPin: Boolean = false, newKey: Boolean = false) {
        edit.remove(KEY_DATA_KEY_STAGED).remove(KEY_NEW_KEY_ALLOWED)
        val stored = store.contains(KEY_DATA_KEY)
        val pinBytes = pin.toByteArray(Charsets.US_ASCII)
        var dataKey: ByteArray? = null
        try {
            if (!PinSeedLayer.pinMeetsRule(pinBytes)) {
                check(!stored) { "a PIN under ${PinSeedLayer.PIN_MIN_DIGITS} digits cannot replace the PIN layer's key" }
                store.commit(edit)
                return
            }
            val held = if (newKey) null else layerKey.copy()
            check(held != null || newKey || firstPin || !store.contains(KEY_HASH) || (!stored && recordKeyIds().isEmpty())) {
                "the PIN layer's key is not open; the PIN was not changed"
            }
            val key = (held ?: PinSeedLayer.newDataKey()).also { dataKey = it }
            val blob = try {
                stagedAndProven(key, pinBytes)
            } catch (e: KdfUnavailableException) {
                val kdfWorksHere = edit.strings[KEY_METHOD] == METHOD_ARGON2ID
                check(!kdfWorksHere && (firstPin || !stored)) { "the PIN layer's key could not be wrapped under the new PIN" }
                runCatching { android.util.Log.w("PinManager", "PIN-LAYER: the KDF does not run here; the PIN is set without the layer") }
                store.commit(edit.remove(KEY_DATA_KEY).remove(KEY_DATA_KEY_ID))
                return
            }
            commitWithKey(edit, blob, key)
            layerKey.hold(key)
            layerKeyLost = false
        } finally {
            dataKey?.fill(0)
            pinBytes.fill(0)
        }
    }

    /**
     * [dataKey] wrapped under [pin], as hex, once it is PROVEN: stored under [KEY_DATA_KEY_STAGED], read
     * back from the store, and opened with the PIN to the same key. Nothing relies on it yet: the caller
     * commits it in [KEY_DATA_KEY]'s place. Throws [KdfUnavailableException] when the KDF did not run and
     * [IllegalStateException] when it did not open; the stored key, if any, is then as it was.
     */
    private fun stagedAndProven(dataKey: ByteArray, pin: ByteArray): String {
        val blob = PinSeedLayer.wrapDataKey(dataKey, pin, argon2id).toHex()
        store.putString(KEY_DATA_KEY_STAGED, blob)
        var proven = false
        try {
            val back = store.readBack(KEY_DATA_KEY_STAGED)
            check(back == blob) { "the new wrapped key did not read back" }
            when (val opened = PinSeedLayer.unwrapDataKey(back.hexToBytes(), pin, argon2id)) {
                is PinSeedLayer.Unwrap.Opened -> {
                    proven = opened.dataKey.contentEquals(dataKey)
                    opened.dataKey.fill(0)
                }
                PinSeedLayer.Unwrap.KdfUnavailable -> throw KdfUnavailableException(IllegalStateException("the proof did not run"))
                PinSeedLayer.Unwrap.WrongPin, PinSeedLayer.Unwrap.Malformed -> Unit
            }
            check(proven) { "the new wrapped key does not open with its PIN" }
            return blob
        } finally {
            if (!proven) runCatching { store.remove(KEY_DATA_KEY_STAGED) }
        }
    }

    /** PIN-LAYER: a wrapped data key is stored, so seed records are, or are about to be, layered. */
    fun hasDataKey(): Boolean = store.contains(KEY_DATA_KEY)

    /** PIN-LAYER: this process holds the wallets' data key. */
    fun holdsDataKey(): Boolean = layerKey.held()

    /** PIN-LAYER: the right PIN was entered in this process and answered [PinVerifyResult.KeyLost]. */
    @Volatile var layerKeyLost = false
        private set

    /**
     * PIN-LAYER: after [PinVerifyResult.KeyLost] and a wallet's proven phrase ([LostPinRecovery.repair]
     * only): the next right PIN makes a new key. Never set by the unlock itself, so a key that is gone is
     * never replaced without the user knowing. Throws when it did not land.
     */
    internal fun allowNewDataKey() = store.putBoolean(KEY_NEW_KEY_ALLOWED, true)

    /** "Forgot PIN?" only, after a phrase was proven: the key goes from memory; the store keeps its own. */
    internal fun dropDataKeyFromMemory() = layerKey.drop()

    private enum class KeyStep { READY, NO_LAYER, NOT_READY, LOST }

    /**
     * PIN-LAYER, after [pin] verified: open the data key into [layerKey], or make one where none was ever
     * needed (spec, "The key step at an unlock"). Never throws, and never says READY with no key held.
     *
     * A key that does not open is LOST only when that is proven: the KDF ran, twice, and the PIN just
     * verified does not open the stored key, or it is malformed, or none is stored while a record is
     * sealed under one. Everything else that fails is NOT_READY. A lost key is left exactly as it is while
     * a record needs it, unless a phrase was proven since ([allowNewDataKey]).
     */
    private fun openDataKey(pin: String): KeyStep {
        if (layerKey.held()) return KeyStep.READY
        val pinBytes = pin.toByteArray(Charsets.US_ASCII)
        try {
            val stored = store.getString(KEY_DATA_KEY)
            if (stored != null) {
                val blob = stored.hexToBytesOrNull() ?: ByteArray(0)
                var opened = PinSeedLayer.unwrapDataKey(blob, pinBytes, argon2id)
                if (opened == PinSeedLayer.Unwrap.WrongPin) opened = PinSeedLayer.unwrapDataKey(blob, pinBytes, argon2id)
                when (opened) {
                    is PinSeedLayer.Unwrap.Opened -> {
                        try { layerKey.hold(opened.dataKey) } finally { opened.dataKey.fill(0) }
                        if (store.contains(KEY_NEW_KEY_ALLOWED)) runCatching { store.remove(KEY_NEW_KEY_ALLOWED) }
                        dropUnneededKeys()
                        return KeyStep.READY
                    }
                    PinSeedLayer.Unwrap.KdfUnavailable -> return KeyStep.NOT_READY
                    PinSeedLayer.Unwrap.WrongPin, PinSeedLayer.Unwrap.Malformed ->
                        runCatching { android.util.Log.e("PinManager", "PIN-LAYER: the verified PIN does not open the stored data key") }
                }
            }
            if (recordKeyIds().isNotEmpty() && !store.getBoolean(KEY_NEW_KEY_ALLOWED, false)) {
                runCatching { android.util.Log.e("PinManager", "PIN-LAYER: wallets are sealed under a key this PIN store does not open") }
                return KeyStep.LOST
            }
            return makeDataKey(pinBytes)
        } catch (t: Throwable) {
            runCatching { android.util.Log.e("PinManager", "PIN-LAYER: the data key was not opened: ${t.javaClass.simpleName}") }
            return KeyStep.NOT_READY
        } finally {
            pinBytes.fill(0)
        }
    }

    /**
     * A first (or, after a proven phrase, a new) data key under the verified PIN: proven, then stored in
     * place, then held. NO_LAYER for a PIN under the rule (ASK_FOR_LONGER_PIN in the spec), and on a phone
     * where the KDF did not run for the PIN's own record either: those wallets open as before the layer.
     */
    private fun makeDataKey(pin: ByteArray): KeyStep {
        if (!PinSeedLayer.pinMeetsRule(pin)) return withoutLayer()
        val dataKey = PinSeedLayer.newDataKey()
        try {
            val blob = try {
                stagedAndProven(dataKey, pin)
            } catch (e: KdfUnavailableException) {
                return if (store.getString(KEY_METHOD) == METHOD_ARGON2ID) KeyStep.NOT_READY else withoutLayer()
            }
            val edit = PinStoreEdit()
            // Owner, 2026-12-31: an existing user is told once. In the key's own commit, so neither is there alone.
            if (!store.contains(KEY_LAYER_NOTICE)) edit.putBoolean(KEY_LAYER_NOTICE, true)
            commitWithKey(edit, blob, dataKey)
            layerKey.hold(dataKey)
            return KeyStep.READY
        } finally {
            dataKey.fill(0)
        }
    }

    /** No key can be made for this PIN. That is a success only while no wallet is sealed under one that is gone. */
    private fun withoutLayer(): KeyStep = if (recordKeyIds().isNotEmpty()) KeyStep.LOST else KeyStep.NO_LAYER

    /**
     * The ONE place a wrapped key takes the stored one's place: with [edit], in one commit, after its proof.
     *
     * When [blob] holds ANOTHER key than the stored one (a forgotten PIN, a lost key after a repair), the
     * stored one is kept aside in the same commit, as it is: still wrapped under the PIN it had, so only
     * that PIN opens it, and it opens only the records that already needed it. It goes once no record
     * names it. Nothing in the app opens a kept key yet. A re-wrap of the same key (a PIN change) keeps
     * nothing and leaves the kept ones alone. When it cannot be told what the records need, all are kept.
     */
    private fun commitWithKey(edit: PinStoreEdit, blob: String, key: ByteArray) {
        val id = DataKeyHolder.idOf(key)
        val stored = store.getString(KEY_DATA_KEY)
        val storedId = store.getString(KEY_DATA_KEY_ID) ?: UNKNOWN_KEY_ID
        if (stored != null && storedId != id) {
            keepNeeded(edit, keptKeys().filterNot { it.first == storedId } + (storedId to stored), needed = neededKeys(id))
        }
        edit.putString(KEY_DATA_KEY, blob).putString(KEY_DATA_KEY_ID, id).putBoolean(KEY_PIN_TYPED, true)
        store.commit(edit.remove(KEY_DATA_KEY_STAGED).remove(KEY_NEW_KEY_ALLOWED))
    }

    private fun keptKeys(): List<Pair<String, String>> = store.getString(KEY_DATA_KEYS_KEPT).orEmpty().split(';')
        .mapNotNull { e -> e.split(':').takeIf { it.size == 2 }?.let { it[0] to it[1] } }

    /**
     * Puts those of [keys] some record still needs into [edit]. One whose ID was never written stays while a
     * record names a key that none of the others is. [needed] null: it cannot be told now, and all stay.
     */
    private fun keepNeeded(edit: PinStoreEdit, keys: List<Pair<String, String>>, needed: Set<String>?) {
        val unexplained = needed != null && (needed - keys.map { it.first }.toSet()).isNotEmpty()
        val keep = withinBound(keys.filter { (id, _) -> needed == null || id in needed || (id == UNKNOWN_KEY_ID && unexplained) })
        if (keep.isEmpty()) edit.remove(KEY_DATA_KEYS_KEPT) else edit.putString(KEY_DATA_KEYS_KEPT, keep.joinToString(";") { "${it.first}:${it.second}" })
    }

    /**
     * At most [KEPT_KEYS_MAX] of [keys]. More can only pile up while it cannot be told what is needed: then
     * the oldest go first among those no readable record names, and one that is named only after all of them.
     */
    private fun withinBound(keys: List<Pair<String, String>>): List<Pair<String, String>> {
        val over = keys.size - KEPT_KEYS_MAX
        if (over <= 0) return keys
        val named = runCatching { recordKeyIds() }.getOrDefault(emptySet())
        val dropped = keys.sortedBy { it.first in named }.take(over).toSet()
        return keys.filterNot { it in dropped }
    }

    /** The keys records need beside the one in use, or null when that cannot be told. */
    private fun neededKeys(inUse: String?): Set<String>? = runCatching { recordKeyIdsForDrop() }.getOrNull()?.minus(setOfNotNull(inUse))

    /** Drops the kept keys no record names any more (its wallet was repaired, or removed). Never throws; when in doubt they stay. */
    internal fun dropUnneededKeys() {
        runCatching {
            if (!store.contains(KEY_DATA_KEYS_KEPT)) return
            val edit = PinStoreEdit()
            keepNeeded(edit, keptKeys(), needed = neededKeys(store.getString(KEY_DATA_KEY_ID)))
            if (edit.strings[KEY_DATA_KEYS_KEPT] != store.getString(KEY_DATA_KEYS_KEPT)) store.commit(edit)
        }.onFailure { runCatching { android.util.Log.w("PinManager", "PIN-LAYER: kept keys not looked through (${it.javaClass.simpleName})") } }
    }

    /** The one-time "your PIN now locks your keys" notice is owed: a key was made at an unlock, and it was not answered. */
    fun layerNoticeOwed(): Boolean = storeAvailable && readOr(false, "layer notice") { store.getBoolean(KEY_LAYER_NOTICE, false) }

    /** The user answered the notice. A write that does not land only means it is shown again. */
    fun layerNoticeAnswered() {
        runCatching { store.putBoolean(KEY_LAYER_NOTICE, false) }
            .onFailure { android.util.Log.w("PinManager", "PIN-LAYER: the notice's answer did not persist; shown again") }
    }

    // ── The fingerprint (#217) ────────────────────────────────────────────────

    /**
     * Whether the user has the fingerprint on. Kept with the PIN and cleared with it. A PIN setup stores
     * "off", and only a successful prompt turns it on; a PIN from 4.1.6 or before holds no answer and reads
     * "on", as those versions behaved on every phone with a strong biometric. Unreadable: off.
     */
    fun fingerprintOn(): Boolean = storeAvailable && readOr(false, "fingerprint") { store.getBoolean(KEY_FINGERPRINT, true) }

    /**
     * The update from 4.1.6, until the right PIN is first entered (owner, 2027-01-01): a fingerprint that
     * was on then still opens the wallet from disk as it did, since its owner may never have needed the
     * PIN and may not know it any more. Ends for good with the first right PIN whose key step finished.
     * False once the user chose anything in this version, a wrapped key is or was stored, or any record
     * on the phone is layered: a PIN has been used then. Unreadable: false.
     */
    fun awaitingFirstPin(): Boolean = storeAvailable && readOr(false, "first PIN") {
        store.contains(KEY_HASH) && !store.contains(KEY_FINGERPRINT) && !store.contains(KEY_DATA_KEY) &&
            !store.contains(KEY_PIN_TYPED) && recordKeyIds().isEmpty()
    }

    /**
     * A fingerprint has just opened the wallet. Before the first PIN it clears the wrong-entry counts, as it
     * did in 4.1.6 (owner, 2027-01-01): someone asked at each unlock for a PIN they may not know must not
     * reach the wipe one guess a day. At any other time it clears nothing. A running cooldown is never cut
     * short by it: no fingerprint is taken during one ([fingerprintAllowed]).
     */
    fun fingerprintOpenedWallet() {
        if (!fingerprintClearsCountBeforeFirstPin || !awaitingFirstPin()) return
        try { resetRateLimit() } catch (e: PinStoreWriteException) {
            android.util.Log.e("PinManager", "the reset after a fingerprint did not persist") // counts left higher: safe
        }
    }

    /** Stores the choice. The caller turns it on only after a successful prompt. Throws when it did not land. */
    fun setFingerprint(on: Boolean) = store.putBoolean(KEY_FINGERPRINT, on)

    /**
     * Whether a fingerprint may unlock or approve anything now: turned on, no wrong-PIN cooldown running
     * and no wipe owed (owner, 2026-12-31), and where a wrapped key is stored, a PIN opened it in this
     * process. It resets no wrong-entry count, but for [fingerprintOpenedWallet] before the first PIN.
     * Asked before the prompt AND after its success. Unreadable: no.
     */
    fun fingerprintAllowed(): Boolean =
        fingerprintOn() && readOr(false, "cooldown") {
            cooldownLeftMs() <= 0L && !isWipePending() && (layerKey.held() || !hasDataKey())
        }

    /** The PIN's record and a clean rate-limit slate, as one edit. */
    private fun pinRecord(pin: String): PinStoreEdit {
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val (hashHex, method) = tryArgon2Hash(pin, salt) ?: run {
            Pair(hashWithPbkdf2(pin, salt).toHex(), "pbkdf2")
        }
        // The record and a clean rate-limit slate are one write: a process stopped there leaves the old PIN
        // working with its counters, or the new one with none -- never a record that neither PIN opens.
        return rateLimitReset().putString(KEY_HASH, hashHex).putString(KEY_SALT, salt.toHex()).putString(KEY_METHOD, method)
    }

    /**
     * Replaces the PIN from Security settings, which has just taken the current one through
     * [verifyPin]. Not for setup flows: those hold an [OnboardingPin] and nothing else.
     */
    @Synchronized
    fun changePin(newPin: String) {
        // LOST-PIN-PHRASE-FIRST: a change replaces a PIN; with none stored it would set the first one
        // around the phrase check. Refused, nothing written.
        check(hasPin()) { "no PIN is stored to change" }
        setPin(newPin)
    }

    /**
     * Whether a PIN is stored. LOST-PIN-PHRASE-FIRST: a stored PIN, once seen, drops the process mark
     * ([LostPinMark]). The mark stands in for a phrase typed in this process only while there is no PIN
     * to set; one set while a PIN was stored (a first-run restore beside a kept PIN) must not outlive
     * that PIN if the store is later lost in the same process.
     */
    fun hasPin(): Boolean = store.contains(KEY_HASH).also { if (it) LostPinMark.pinSeen() }

    /** Clears the ENTIRE pin store — hash AND every rate-limit counter/flag —
     *  atomically. Used on wallet wipe / PIN reset. THROWS [PinStoreWriteException] when the store is
     *  still on disk afterwards (the sealed file deletes itself and the old store, and checks both are
     *  gone): the caller must not treat the PIN as cleared ([app.aroundtheblock.wallet.core.WalletManager.wipeThenReleasePin]
     *  reports the wipe as not verified, and it is finished at the next launch).
     *  Visible inside `core` only (INT-2026-11-19-B): the app clears the PIN through a verified wipe
     *  only, never directly (RESTORE-PIN-FIRST removed onboarding's stale-PIN clear). */
    internal fun clearPin() {
        store.clear() // throws when it did not land: the latch stays
        layerKey.drop()
        layerKeyLost = false
        wipeOwedInProcess = false
    }

    // ── Verification + rate-limit ─────────────────────────────────────────────

    /**
     * Verify [pin] against the stored hash, enforcing the persisted rate-limit.
     *
     * Algorithm (spec §3, with the cooldown on the monotonic clock):
     *  1. Cooldown check: time left on the running cooldown ⇒ [PinVerifyResult.LockedOut]
     *     WITHOUT running the (expensive, constant-time) compare — the check
     *     precedes the compare and never branches on PIN correctness.
     *  2. Compare (constant-time Argon2id/PBKDF2). A hasher that could not run has
     *     checked nothing ⇒ [PinVerifyResult.Unavailable], with every counter untouched.
     *  3. Success ⇒ reset counters ⇒ [PinVerifyResult.Success].
     *  4. Fail ⇒ [PinVerifyResult.ShouldWipe] (+ set wipe-pending) if wipe-after-N && count ≥
     *     threshold; else [PinVerifyResult.Wrong] with the cooldown that count starts.
     *
     * PIN-STORE review item 2 — no PIN is compared before its failure is on disk. The count this entry
     * would reach, and the cooldown it would start, are written BEFORE the compare (one write); a match
     * then resets them. If that write does not land, nothing is compared and the result is
     * [PinVerifyResult.Unavailable]: a store that cannot take a write gives no free guesses, in this
     * process or across restarts, and no match/mismatch signal either. A process stopped during the
     * compare leaves the entry counted as a failure (fail closed). A hasher that cannot run puts every
     * key it touched back exactly as it was (best effort; left counted if that write fails).
     *
     * The entry that reaches wipe-after-N is no exception: its count is written before the compare
     * too, WITHOUT the owed-wipe flag, so a right PIN stopped mid-compare is never wiped, and a store
     * that cannot take that write gets no compare (Unavailable). The owed wipe is written after a
     * mismatch; if that write fails, [isWipePending] still answers true in this process (an in-process
     * latch) until [clearWipePending] lands, so the unlock screen keeps holding for the wipe rather
     * than taking another PIN.
     *
     * Synchronized: the count read, its write and the compare are one step, so two entries racing
     * (the unlock screen and a spend dialog, say) cannot both be compared against one count.
     *
     * The wall clock decides nothing here: setting it neither ends, lengthens nor starts a cooldown.
     */
    @Synchronized
    fun verifyPin(pin: String): PinVerifyResult = counted(compare = { checkPin(pin) }) { _ ->
        // Any valid PIN resets the limiter. A reset that does not land leaves the count higher
        // on disk than it is: the safe direction, and the PIN was right.
        try { resetRateLimit() } catch (e: PinStoreWriteException) {
            android.util.Log.e("PinManager", "the reset after a right PIN did not persist")
        }
        LostPinMark.clear() // the PIN is known after all: a proven phrase replaces it no longer
        when (openDataKey(pin)) {
            KeyStep.READY -> { layerKeyLost = false; PinVerifyResult.Success }
            KeyStep.NO_LAYER -> {
                layerKeyLost = false
                // With no key to show for it, the PIN's first use is written down by itself.
                if (!store.contains(KEY_PIN_TYPED)) runCatching { store.putBoolean(KEY_PIN_TYPED, true) }
                PinVerifyResult.Success
            }
            KeyStep.NOT_READY -> PinVerifyResult.KeyNotReady
            KeyStep.LOST -> { layerKeyLost = true; PinVerifyResult.KeyLost }
        }
    }

    /**
     * "Forgot PIN?" (owner, 2026-12-31): a recovery phrase checked in place of the PIN is one entry like
     * any other for the cooldown, which both share: it is refused while one runs, counted on disk before it
     * is compared, and a wrong one is added to the wrong PINs. So phrases buy no extra PIN tries. It never
     * counts toward the wipe: only wrong PINs do (owner, 2027-01-01). [matches] answers null when nothing could be
     * compared (then nothing is counted), and what it throws is passed on uncounted. A right phrase leaves
     * the count exactly as it was: only a right PIN, or the new PIN once stored, clears it.
     */
    @Synchronized
    internal fun verifyPhraseInstead(matches: () -> Boolean?): PinVerifyResult = counted(
        compare = {
            when (matches()) {
                true -> PinCheck.MATCH
                false -> PinCheck.MISMATCH
                null -> PinCheck.UNAVAILABLE
            }
        },
        byPhrase = true,
    ) { undo ->
        try { store.commit(undo) } catch (e: PinStoreWriteException) {
            android.util.Log.e("PinManager", "the count of an accepted entry could not be put back; it stays counted")
        }
        PinVerifyResult.Success
    }

    /** The limiter around one [compare]; [onMatch] is given the edit that puts the counters back as they were. */
    private inline fun counted(compare: () -> PinCheck, byPhrase: Boolean = false, onMatch: (PinStoreEdit) -> PinVerifyResult): PinVerifyResult {
        // 1. Cooldown check — runs BEFORE the compare; leaks nothing about the PIN.
        val left = cooldownLeftMs()
        if (left > 0L) {
            return PinVerifyResult.LockedOut(clock.wallMs() + left)
        }

        // 2. The failure this entry would be, on disk before the compare.
        val (count, wipes, cooldown, undo) = synchronized(counterLock) { countFailure(byPhrase) } ?: return PinVerifyResult.Unavailable

        // 3. Constant-time compare.
        val checked = try {
            compare()
        } catch (t: Throwable) {
            runCatching { store.commit(undo) }
            throw t
        }
        when (checked) {
            PinCheck.MATCH -> return onMatch(undo)
            PinCheck.UNAVAILABLE -> {
                // Nothing was checked, so nothing is counted: what step 2 wrote goes back as it was.
                try { store.commit(undo) } catch (e: PinStoreWriteException) {
                    android.util.Log.e("PinManager", "the count of an unchecked PIN could not be put back; it stays counted")
                }
                return PinVerifyResult.Unavailable
            }
            PinCheck.MISMATCH -> Unit
        }

        // 4. Failure — already counted, with its cooldown.
        if (wipes) {
            // The owed wipe: a backstop so a kill between here and the caller's wipe still completes the
            // wipe on next launch. The latch holds it in this process whether or not the write lands.
            wipeOwedInProcess = true
            try {
                store.putBoolean(KEY_WIPE_PENDING, true)
            } catch (e: PinStoreWriteException) {
                android.util.Log.e("PinManager", "the owed wipe did not persist; held in this process, the wipe goes ahead")
            }
            return PinVerifyResult.ShouldWipe
        }
        return PinVerifyResult.Wrong(count, if (cooldown > 0L) clock.wallMs() + cooldown else null)
    }

    /** When the running cooldown ends, as a wall-clock epoch-ms for the screens to count down
     *  to — the wall clock now plus the time left on the monotonic clock — or 0 if none is
     *  running. Lets the UnlockScreen resume a countdown that spans a process restart or a reboot. */
    fun currentLockout(): Long {
        val left = cooldownLeftMs()
        return if (left > 0L) clock.wallMs() + left else 0L
    }

    /** The failure an entry was written down as before its compare; [undo] puts the counters back as they were. */
    private data class CountedFailure(val count: Int, val wipes: Boolean, val cooldown: Long, val undo: PinStoreEdit)

    /**
     * Held while the counters are read AND written on what was read, never during a compare: the check
     * runs off the main thread, and a screen asking for the cooldown beside it must not write an older
     * measurement over the cooldown the check has just started.
     */
    private val counterLock = Any()

    /** Writes the failure this entry would be; null when that did not land, and then nothing may be compared. */
    private fun countFailure(byPhrase: Boolean): CountedFailure? {
        val own = if (byPhrase) KEY_PHRASE_FAIL_COUNT else KEY_FAIL_COUNT
        val ownCount = store.getInt(own, 0) + 1
        // The cooldown goes by every wrong entry, the wipe by wrong PINs alone.
        val count = ownCount + store.getInt(if (byPhrase) KEY_FAIL_COUNT else KEY_PHRASE_FAIL_COUNT, 0)
        val wipes = !byPhrase && isWipeAfterNEnabled() && ownCount >= WIPE_THRESHOLD
        // Past the wipe threshold too: a wipe that cannot erase the seed is no brake, so the rate limit
        // is never weaker than with wipe-after-N off.
        val cooldown = cooldownMsForFailCount(count)
        val undo = undoOf(own, KEY_COOLDOWN_LEFT_MS, KEY_COOLDOWN_MEASURED_AT, KEY_COOLDOWN_BOOT)
        run {
            val failure = PinStoreEdit().putInt(own, ownCount)
            if (cooldown > 0L) failure.withCooldown(cooldown, clock.sinceBootMs(), clock.bootCount())
            try {
                store.commit(failure)
            } catch (e: PinStoreWriteException) {
                android.util.Log.e("PinManager", "the failure count did not persist; the PIN was not checked")
                return null
            }
        }
        return CountedFailure(count, wipes, cooldown, undo)
    }

    /** An edit that puts [keys] back exactly as they are now (present with this value, or absent). */
    private fun undoOf(vararg keys: String): PinStoreEdit {
        val edit = PinStoreEdit()
        for (key in keys) {
            if (!store.contains(key)) { edit.remove(key); continue }
            when (key) {
                KEY_FAIL_COUNT, KEY_PHRASE_FAIL_COUNT, KEY_COOLDOWN_BOOT -> edit.putInt(key, store.getInt(key, 0))
                else -> edit.putLong(key, store.getLong(key, 0L))
            }
        }
        return edit
    }

    private fun resetRateLimit() {
        store.commit(rateLimitReset())
    }

    /** Clears the failure count, the running cooldown, and a wall-clock cooldown 4.0.89 left behind. */
    private fun rateLimitReset(): PinStoreEdit =
        PinStoreEdit().putInt(KEY_FAIL_COUNT, 0).remove(KEY_PHRASE_FAIL_COUNT)
            .remove(KEY_COOLDOWN_LEFT_MS).remove(KEY_WALL_LOCKOUT_UNTIL).remove(KEY_WALL_LAST_FAIL_AT)

    // ── The cooldown on the monotonic clock ───────────────────────────────────

    /**
     * The time the running cooldown still has to run, or 0 if none is running. It is measured on
     * the monotonic clock and recorded, so the next reading — after a process restart or a reboot —
     * starts from this one; a cooldown found to have run out is cleared, so no reboot brings it back.
     * Where the boot count cannot be read, a new boot whose clock already reads past the last reading
     * is taken for the same boot: then only the time past that reading counts, less than the time
     * since boot.
     */
    private fun cooldownLeftMs(): Long = synchronized(counterLock) { measuredCooldownLeftMs() }

    private fun measuredCooldownLeftMs(): Long {
        val unsaved = carryOverWallClockCooldown()
        if (unsaved > 0L) return unsaved // not persisted, still enforced
        val left = store.getLong(KEY_COOLDOWN_LEFT_MS, 0L)
        if (left <= 0L) return 0L
        val now = clock.sinceBootMs()
        val boot = clock.bootCount()
        val measuredAt = store.getLong(KEY_COOLDOWN_MEASURED_AT, 0L)
        val sameBoot = boot == store.getInt(KEY_COOLDOWN_BOOT, PinClock.UNKNOWN_BOOT) && now >= measuredAt
        // In the boot it was measured in, the time that passed is the difference of two readings of
        // the monotonic clock. In a new boot that clock reads the time since the device started: real
        // time no one can move, so it counts. The time from the last reading through the shutdown cannot
        // be known without the wall clock and does not count: a reboot never takes more off a cooldown
        // than the time since boot.
        val stillLeft = if (sameBoot) left - (now - measuredAt) else left - now
        if (stillLeft <= 0L) {
            clearCooldown()
            return 0L
        }
        recordCooldown(stillLeft, now, boot)
        return stillLeft
    }

    /** Records [leftMs] as the time the cooldown still has to run, measured at [sinceBootMs] in boot
     *  [boot], in one write: a process stopped there leaves this measurement or the one before it. */
    private fun recordCooldown(leftMs: Long, sinceBootMs: Long, boot: Int) {
        // A measurement that does not land leaves the one before it, which reads as at least as much
        // time left: never less cooldown. So a failure here is not a reason to refuse.
        try { store.commit(PinStoreEdit().withCooldown(leftMs, sinceBootMs, boot)) } catch (e: PinStoreWriteException) {
            android.util.Log.w("PinManager", "a cooldown measurement did not persist; the earlier one stands")
        }
    }

    private fun PinStoreEdit.withCooldown(leftMs: Long, sinceBootMs: Long, boot: Int): PinStoreEdit =
        putLong(KEY_COOLDOWN_LEFT_MS, leftMs).putLong(KEY_COOLDOWN_MEASURED_AT, sinceBootMs).putInt(KEY_COOLDOWN_BOOT, boot)

    private fun clearCooldown() {
        // Not landed: the ended cooldown is found ended again at the next reading.
        if (store.contains(KEY_COOLDOWN_LEFT_MS)) {
            try { store.remove(KEY_COOLDOWN_LEFT_MS) } catch (e: PinStoreWriteException) { }
        }
    }

    /**
     * 4.0.89 and earlier kept a cooldown as a wall-clock deadline. One still running is carried over
     * once, with the time the wall clock now says it has left (at most [MAX_COOLDOWN_MS]); from then
     * on it runs on the monotonic clock like any other. The wall-clock keys are removed in the same write.
     */
    /** Returns the time left of a carried-over cooldown whose write did not land (it is still enforced), else 0. */
    private fun carryOverWallClockCooldown(): Long {
        val until = store.getLong(KEY_WALL_LOCKOUT_UNTIL, 0L)
        if (until <= 0L) return 0L
        val left = (until - clock.wallMs()).coerceIn(0L, MAX_COOLDOWN_MS)
        val edit = PinStoreEdit().remove(KEY_WALL_LOCKOUT_UNTIL).remove(KEY_WALL_LAST_FAIL_AT)
        if (left > 0L && store.getLong(KEY_COOLDOWN_LEFT_MS, 0L) <= 0L) {
            edit.withCooldown(left, clock.sinceBootMs(), clock.bootCount())
        }
        // Not landed: the wall-clock keys stay and are carried over again at the next reading; until
        // then the cooldown they hold is still enforced.
        return try {
            store.commit(edit)
            0L
        } catch (e: PinStoreWriteException) {
            left
        }
    }

    // ── Wipe-after-N toggle + backstop ────────────────────────────────────────

    fun isWipeAfterNEnabled(): Boolean = store.getBoolean(KEY_WIPE_AFTER_N, false)

    fun setWipeAfterN(enabled: Boolean) {
        store.putBoolean(KEY_WIPE_AFTER_N, enabled)
    }

    /** True if [verifyPin] returned [PinVerifyResult.ShouldWipe] but the caller's
     *  wipe has not yet completed (set atomically, honored at startup). */
    fun isWipePending(): Boolean = wipeOwedInProcess || store.getBoolean(KEY_WIPE_PENDING, false)

    /** Set by a [PinVerifyResult.ShouldWipe]; cleared only by a [clearWipePending] or [clearPin] that
     *  landed. Keeps a wipe owed in this process when its flag could not be written. */
    @Volatile private var wipeOwedInProcess = false

    /**
     * Whether a wipe is owed, as launch asks it before any screen exists (4.1.2 row 23). A store
     * that cannot be read owes none: nothing is erased on a guess, and the start route then shows
     * the store-unavailable screen. [isWipePending] threw there, before that screen could show.
     */
    fun wipeOwedAtLaunch(): Boolean = storeAvailable && readOr(false, "wipe-owed") { isWipePending() }

    /**
     * Whether a PIN is known to exist, for prompts that wait for one (the notification and battery
     * prompts). Never throws; false when the store cannot be read, so they keep waiting. Not for a
     * lock decision -- that is [pinAssumedForLock].
     */
    fun pinKnownToExist(): Boolean = storeAvailable && readOr(false, "has-pin") { hasPin() }

    /**
     * Whether the lock must treat the wallet as PIN-protected. A store that cannot be read counts
     * as "a PIN is set": the wallet is routed to the PIN screen rather than left open (review R10).
     */
    fun pinAssumedForLock(): Boolean = !storeAvailable || readOr(true, "lock has-pin") { hasPin() }

    private inline fun readOr(fallback: Boolean, what: String, read: () -> Boolean): Boolean = try {
        read()
    } catch (e: Exception) {
        android.util.Log.e("PinManager", "$what: the PIN store could not be read (${e.javaClass.simpleName}); taking $fallback")
        fallback
    }

    /** Clear the wipe-pending backstop after a successful wallet wipe. (A full
     *  [clearPin] also clears it — this is for the startup path that wipes the
     *  wallet but recreates a fresh pin store.) */
    fun clearWipePending() {
        store.remove(KEY_WIPE_PENDING) // throws when it did not land: the latch stays
        wipeOwedInProcess = false
    }

    // ── Hashing (unchanged crypto) ────────────────────────────────────────────

    /** What checking an entry against the stored record established. */
    private enum class PinCheck {
        /** The entry hashes to the stored record. */
        MATCH,
        /** The entry was checked and does not match. */
        MISMATCH,
        /** The hasher could not run, so the entry was not checked at all. */
        UNAVAILABLE,
    }

    private fun checkPin(pin: String): PinCheck {
        val storedHash = store.getString(KEY_HASH) ?: return PinCheck.MISMATCH
        val salt = store.getString(KEY_SALT)?.hexToBytes() ?: return PinCheck.MISMATCH
        val method = store.getString(KEY_METHOD) ?: "pbkdf2"
        val matches = when (method) {
            METHOD_ARGON2ID -> {
                val result = tryArgon2Hash(pin, salt) ?: return PinCheck.UNAVAILABLE
                constantTimeEquals(result.first.hexToBytes(), storedHash.hexToBytes())
            }
            else -> {
                val computedHash = hashWithPbkdf2(pin, salt)
                constantTimeEquals(computedHash, storedHash.hexToBytes())
            }
        }
        return if (matches) PinCheck.MATCH else PinCheck.MISMATCH
    }

    /**
     * Attempts to hash with Argon2id ([argon2id]). Returns (hashHex, "argon2id") on success,
     * null if the hash throws (e.g., unsupported ABI, or the 64 MiB it asks for is not
     * available). This is the one Argon2id call: [setPin] reads null as "write a PBKDF2 record
     * instead", and [verifyPin] reads it as [PinVerifyResult.Unavailable] — never as a wrong PIN.
     */
    private fun tryArgon2Hash(pin: String, salt: ByteArray): Pair<String, String>? {
        return try {
            Pair(argon2id.hash(pin.toByteArray(Charsets.UTF_8), salt).toHex(), METHOD_ARGON2ID)
        } catch (t: Throwable) {
            // Throwable, not Exception: an unsupported ABI (the documented fallback
            // case) surfaces as an UnsatisfiedLinkError / ExceptionInInitializerError
            // — both Errors, not Exceptions — when the Signal native lib can't load.
            // Falling back to PBKDF2 there (instead of crashing) is the intent.
            null
        }
    }

    /**
     * PBKDF2-HMAC-SHA256 fallback with 600,000 iterations (OWASP 2023 recommendation).
     */
    private fun hashWithPbkdf2(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 600_000, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return factory.generateSecret(spec).encoded
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var result = 0
        for (i in a.indices) result = result or (a[i].toInt() xor b[i].toInt())
        return result == 0
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    private fun String.hexToBytesOrNull(): ByteArray? = runCatching { hexToBytes() }.getOrNull()
    private fun String.hexToBytes(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
