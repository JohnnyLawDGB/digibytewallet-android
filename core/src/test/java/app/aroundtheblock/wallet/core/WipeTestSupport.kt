package app.aroundtheblock.wallet.core

import android.content.Context
import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.security.PinStore
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

/**
 * In-memory stand-ins for the wipe tests. Ported from the app module's stale-data test harness
 * (`InMemoryPrefsFactory` + a context over a scratch directory) — a port, not an import, because
 * `core` cannot see `app` test sources — and extended with the one thing a wipe test needs that
 * the original did not: a store whose `commit()` reports that the write did not land. A store also
 * tells its change listeners of each commit, for a reader that listens (`AutoLockPrefs.timeoutFlow`).
 */
internal class InMemoryPrefsFactory(
    /** When set, every landed `commit()` that clears a store appends `clear:<name>` here. */
    private val events: MutableList<String>? = null,
) {
    private val stores = LinkedHashMap<String, InMemoryPrefs>()

    fun prefsFor(name: String): InMemoryPrefs = stores.getOrPut(name) {
        InMemoryPrefs().also { p -> if (events != null) p.onClear = { events += "clear:$name" } }
    }

    /** Every store name that was ever opened or seeded. */
    fun names(): Set<String> = stores.keys

    /** A new process: every store reads what its file holds. */
    fun reloadAll() = stores.values.forEach { it.reload() }

    /** From now on `commit()` on [name] reports failure. */
    fun refuseWritesTo(name: String) { prefsFor(name).refuseWrites = true }
}

/**
 * A `SharedPreferences` over a map. With [refuseWrites] set it behaves as the platform does when
 * the file write does not land: the in-memory view already shows the edit, the durable copy
 * ([durable]) does not, and `commit()` returns false. A reader that trusts the in-memory view
 * alone is therefore told "cleared" about data a restart would bring back.
 */
internal class InMemoryPrefs : SharedPreferences {
    private val memory = LinkedHashMap<String, Any?>()
    val durable = LinkedHashMap<String, Any?>()
    var refuseWrites = false
    fun reload() { memory.clear(); memory.putAll(durable) }

    /** The file is there and could not be read: the platform hands out an empty map for the life of the process. */
    fun readAsEmpty() = memory.clear()
    /** Called when a `commit()` that clears this store lands. */
    var onClear: (() -> Unit)? = null

    /**
     * The registered change listeners. A commit tells them what the platform does, once the write is
     * over, landed or not (the in-memory view has the edit either way): `null` for a clear, as API
     * 30+ reports one, then the key of each value the edit changed. Held strongly, where the platform
     * holds them weakly: a test cannot make the garbage collector run, so this fake never drops one.
     */
    private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

    /** How many listeners are registered now. */
    val listenerCount: Int get() = listeners.size

    /**
     * Runs once, as the next listener registers and before it is added: a write made here lands just
     * before a reader starts listening, so that reader is never told of it.
     */
    var beforeNextRegistration: (() -> Unit)? = null

    fun seed(key: String, value: Any?) { memory[key] = value; durable[key] = value }

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(memory)
    override fun getString(key: String?, defValue: String?) = memory[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?) =
        memory[key] as? MutableSet<String> ?: defValues
    override fun getInt(key: String?, defValue: Int) = memory[key] as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long) = memory[key] as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float) = memory[key] as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean) = memory[key] as? Boolean ?: defValue
    override fun contains(key: String?) = memory.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {
        if (l == null) return
        beforeNextRegistration?.let { beforeNextRegistration = null; it() }
        listeners += l
    }
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {
        listeners.remove(l)
    }

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val puts = LinkedHashMap<String, Any?>()
        private val removes = LinkedHashSet<String>()
        private var clearAll = false
        override fun putString(key: String, value: String?) = apply { puts[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?) = apply { puts[key] = values }
        override fun putInt(key: String, value: Int) = apply { puts[key] = value }
        override fun putLong(key: String, value: Long) = apply { puts[key] = value }
        override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
        override fun remove(key: String) = apply { removes += key }
        override fun clear() = apply { clearAll = true }
        override fun commit(): Boolean {
            val before = LinkedHashMap(memory)
            write(memory)
            val landed = !refuseWrites && Fault.op("prefs") { write(durable) }
            if (landed && clearAll) onClear?.invoke()
            tellListeners(before)
            return landed
        }
        override fun apply() { commit() }
        private fun write(target: MutableMap<String, Any?>) {
            if (clearAll) target.clear()
            removes.forEach(target::remove)
            target.putAll(puts)
        }

        /**
         * As the platform counts a change: a clear is told as `null`; a key this edit put or removed
         * is told when its value is not what it was, counted from the cleared map after a clear.
         */
        private fun tellListeners(before: Map<String, Any?>) {
            if (listeners.isEmpty()) return
            val base = if (clearAll) emptyMap() else before
            val changed = (removes + puts.keys).filter { k -> base.containsKey(k) != memory.containsKey(k) || base[k] != memory[k] }
            val told = listeners.toList()
            if (clearAll) told.forEach { it.onSharedPreferenceChanged(this@InMemoryPrefs, null) }
            for (key in changed) told.forEach { it.onSharedPreferenceChanged(this@InMemoryPrefs, key) }
        }
    }
}

/**
 * A context whose preferences come from [prefs] and whose files and databases live under
 * [root] — real file I/O against a scratch directory, no device.
 */
internal fun wipeTestContext(prefs: InMemoryPrefsFactory, root: File): Context {
    makeDeviceDirs(root)
    return wipeTestContext({ prefs }, { root })
}

/** The directories a device always has, under [root]. */
internal fun makeDeviceDirs(root: File) = listOf("files", "databases").forEach { File(root, it).mkdirs() }

/** One context that shows whatever device [prefs] and [root] name at the time of the call ([makeDeviceDirs] first). */
internal fun wipeTestContext(prefs: () -> InMemoryPrefsFactory, root: () -> File): Context {
    val ctx = mockk<Context>(relaxed = true)
    every { ctx.getSharedPreferences(any(), any()) } answers { prefs().prefsFor(firstArg()) }
    every { ctx.filesDir } answers { File(root(), "files") }
    // A device always has a data directory. These preferences are in memory, so none has a file in it.
    every { ctx.dataDir } answers { root() }
    every { ctx.cacheDir } answers { File(root(), "cache") }
    every { ctx.getDatabasePath(any()) } answers { File(File(root(), "databases"), firstArg<String>()) }
    every { ctx.applicationContext } returns ctx
    return ctx
}

/**
 * Whatever a test device still holds under wallet [id]'s name: prefs files with something in them,
 * files under [root], seed key aliases and its key in `dgb_settings`. Read from the device itself and
 * not through an eraser's read-back, so it also shows what an erase never looked for. Not for
 * `legacy`: its names carry no id.
 */
internal fun leftNamedFor(id: String, prefs: InMemoryPrefsFactory, root: File, vault: FakeVault): List<String> =
    prefs.names().toList().filter { id in it && prefs.prefsFor(it).all.isNotEmpty() }.map { "prefs:$it" } +
        root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).path }.filter { id in it }.map { "file:$it" } +
        vault.keys.keys.filter { id in it }.map { "alias:$it" } +
        prefs.prefsFor("dgb_settings").all.keys.filter { id in it }.map { "setting:$it" }

/** A [PinStore] over a map that remembers the order of its writes. */
internal class RecordingPinStore : PinStore {
    val map = LinkedHashMap<String, Any>()
    val writes = mutableListOf<String>()

    /** One write, numbered by [Fault]: it lands whole or throws, as the sealed file's do. */
    private fun write(what: String, land: () -> Unit) {
        if (!Fault.op("pin:$what", land)) throw app.aroundtheblock.wallet.core.security.PinStoreWriteException("refused")
    }
    override fun getInt(key: String, def: Int) = map[key] as? Int ?: def
    override fun getLong(key: String, def: Long) = map[key] as? Long ?: def
    override fun getString(key: String) = map[key] as? String
    override fun getBoolean(key: String, def: Boolean) = map[key] as? Boolean ?: def
    override fun contains(key: String) = map.containsKey(key)
    private fun put(key: String, value: Any) { map[key] = value; writes += "put:$key" }
    private fun drop(key: String) { map.remove(key); writes += "remove:$key" }
    override fun putInt(key: String, value: Int) = write(key) { put(key, value) }
    override fun putLong(key: String, value: Long) = write(key) { put(key, value) }
    override fun putString(key: String, value: String) = write(key) { put(key, value) }
    override fun putBoolean(key: String, value: Boolean) = write(key) { put(key, value) }
    override fun remove(key: String) = write("-$key") { drop(key) }
    override fun commit(edit: app.aroundtheblock.wallet.core.security.PinStoreEdit) = write("commit${edit.strings.keys}") {
        edit.removals.forEach(::drop)
        for (values in listOf(edit.ints, edit.longs, edit.booleans, edit.strings)) values.forEach { (k, v) -> put(k, v) }
    }
    override fun clear() { map.clear(); writes += "clear" }
}

/**
 * One fault over the numbered steps of a flow: every write, Keystore call and KDF run that goes through
 * [op]. It does nothing, and records nothing, until a test arms it. From a [Kill] on every later step throws
 * too, so what a flow catches and carries on with still reaches no disk.
 */
internal object Fault {
    class Kill : Error("killed")
    enum class Mode { KILL_BEFORE, KILL_AFTER, FAIL_ONCE, FAIL_FROM, FAIL_THEN_KILL }

    private var armed = false
    private var mode: Mode? = null
    private var at = -1
    private var dead = false
    private val seen = mutableListOf<String>()

    /** The steps taken since [arm]. */
    val trace: List<String> get() = seen.toList()

    /** Numbers the steps from here on; with a [mode], step [at] goes wrong. */
    fun arm(mode: Mode? = null, at: Int = -1) { reset(); armed = true; this.mode = mode; this.at = at }
    fun reset() { armed = false; mode = null; at = -1; dead = false; seen.clear() }

    /** Runs [land] and answers true, or false for a step that fails without landing. */
    fun op(what: String, land: () -> Unit = {}): Boolean {
        if (!armed) { land(); return true }
        if (dead) throw Kill()
        val me = seen.size
        seen += what
        when (mode) {
            Mode.KILL_BEFORE -> if (me == at) { dead = true; throw Kill() }
            Mode.KILL_AFTER -> if (me == at) { land(); dead = true; throw Kill() }
            Mode.FAIL_ONCE -> if (me == at) return false
            Mode.FAIL_FROM -> if (me >= at) return false
            Mode.FAIL_THEN_KILL -> if (me == at) return false else if (me > at) { dead = true; throw Kill() }
            null -> Unit
        }
        land()
        return true
    }
}
