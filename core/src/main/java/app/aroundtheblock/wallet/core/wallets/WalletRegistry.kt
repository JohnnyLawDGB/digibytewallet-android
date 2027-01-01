package app.aroundtheblock.wallet.core.wallets

import android.content.SharedPreferences
import app.aroundtheblock.wallet.core.WipeGuard
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

enum class WalletOrigin { CREATED, RESTORED }

enum class EntryState { READY, PENDING, REMOVING }

data class WalletEntry(
    val id: String,
    /** null = the localised default "Wallet <number>". */
    val name: String?,
    val number: Int,
    /** null only for legacy, whose one seed serves both networks. */
    val testnet: Boolean?,
    /** Unix seconds; 0 for legacy. */
    val createdAt: Long,
    val origin: WalletOrigin,
    val order: Int,
    val state: EntryState,
)

/**
 * The list of wallets and the active one per network. The whole registry is one JSON string under
 * one key, so every change is a single atomic `commit()`. Keeps no state between calls: every call
 * reads and parses [prefs] afresh, and reading never writes.
 *
 * Every change (read, modify, commit) holds one process-wide lock, so instances over the same
 * prefs (ActiveWallet.registry builds one per call) cannot lose each other's updates.
 */
class WalletRegistry(
    private val prefs: SharedPreferences,
    private val recordExists: (WalletScope) -> Boolean,
    private val recordsOnDisk: () -> List<Pair<String, Boolean?>>,
    private val random: SecureRandom = SecureRandom(),
) {
    /** How the wallet was to be made, and the reservation it had, if it got that far. */
    private class InterruptedAdd(val origin: WalletOrigin, val id: String?)

    /** The parsed registry. Legacy is held as fields because it has no array entry. */
    private class Doc(
        val entries: MutableList<WalletEntry> = mutableListOf(),
        var legacyName: String? = null,
        var legacyOrder: Int = 0,
        var legacyState: EntryState = EntryState.READY,
        var activeMainnet: String? = null,
        var activeTestnet: String? = null,
        /** An add that was cut short, until the user was told ([interruptedAdd]). */
        var interruptedAdd: InterruptedAdd? = null,
    ) {
        fun active(testnet: Boolean) = if (testnet) activeTestnet else activeMainnet
        fun setActive(testnet: Boolean, id: String?) {
            if (testnet) activeTestnet = id else activeMainnet = id
        }
    }

    fun list(testnet: Boolean): List<WalletEntry> = readyOn(testnet, load())

    /** Every entry's id, in any state, whether or not its record exists: what a wipe must look for. */
    fun allEntryIds(): List<String> = load().entries.map { it.id }

    fun incomplete(): List<WalletEntry> {
        val doc = load()
        val all = doc.entries.filter { it.state != EntryState.READY } +
            listOfNotNull(legacyEntry(doc).takeIf { it.state == EntryState.REMOVING })
        return all
    }

    /**
     * READY entries on either network whose seed record is gone: what a wipe that erased the records
     * but did not clear the registry leaves behind. [list] hides each one, yet each holds its slot
     * toward the cap ([occupied]) until it is dropped. Never legacy, whose record going is what
     * unlists it.
     */
    fun readyWithoutRecord(): List<WalletEntry> =
        load().entries.filter { it.id != WalletIds.LEGACY && it.state == EntryState.READY && !holdsRecord(it.id) }

    fun find(id: String): WalletEntry? {
        val doc = load()
        if (id == WalletIds.LEGACY) {
            return legacyEntry(doc).takeIf { it.state == EntryState.REMOVING || legacyRecordExists() }
        }
        return doc.entries.firstOrNull { it.id == id }
    }

    fun activeId(testnet: Boolean): String = activeId(testnet, load())

    fun setActive(testnet: Boolean, id: String): Boolean = synchronized(MUTATION_LOCK) {
        val doc = load()
        if (readyOn(testnet, doc).none { it.id == id }) return false
        doc.setActive(testnet, id)
        return save(doc)
    }

    fun canReserve(testnet: Boolean): Boolean = canReserve(testnet, load())

    fun reserve(testnet: Boolean, origin: WalletOrigin, nowSecs: Long): WalletEntry? = synchronized(MUTATION_LOCK) {
        val doc = load()
        if (!canReserve(testnet, doc)) return null
        var id = WalletIds.newId(random)
        while (id == WalletIds.LEGACY || doc.entries.any { it.id == id }) id = WalletIds.newId(random)
        val used = usedNumbers(testnet, doc)
        val number = generateSequence(1) { it + 1 }.first { it !in used }
        val order = (occupied(testnet, doc).maxOfOrNull { it.order } ?: -1) + 1
        val entry = WalletEntry(id, null, number, testnet, nowSecs, origin, order, EntryState.PENDING)
        doc.entries += entry
        return entry.takeIf { save(doc) }
    }

    fun complete(id: String, makeActive: Boolean): Boolean = synchronized(MUTATION_LOCK) {
        val doc = load()
        val i = doc.entries.indexOfFirst { it.id == id }
        if (i < 0 || doc.entries[i].state != EntryState.PENDING) return false
        val entry = doc.entries[i].copy(state = EntryState.READY)
        doc.entries[i] = entry
        // A wallet was added since: "the wallet was not added" would be read as being about this one.
        doc.interruptedAdd = null
        if (makeActive) doc.setActive(entry.testnet == true, id)
        return save(doc)
    }

    fun markRemoving(id: String): Boolean = synchronized(MUTATION_LOCK) {
        val doc = load()
        // Which networks name this wallet as active is read before the state changes.
        val activeOn = listOf(false, true).filter { activeId(it, doc) == id }
        if (id == WalletIds.LEGACY) {
            if (find(id) == null) return false
            doc.legacyState = EntryState.REMOVING
        } else {
            val i = doc.entries.indexOfFirst { it.id == id }
            if (i < 0) return false
            doc.entries[i] = doc.entries[i].copy(state = EntryState.REMOVING)
        }
        for (net in activeOn) doc.setActive(net, readyOn(net, doc).firstOrNull { it.id != id }?.id)
        return save(doc)
    }

    fun anyRecordExists(): Boolean = legacyRecordExists() || recordsOnDisk().any { (id, _) -> holdsRecord(id) }

    /** Any non-legacy wallet: an entry in any state, or a sealed seed record on disk. */
    fun hasNonLegacyWallet(): Boolean =
        load().entries.isNotEmpty() || recordsOnDisk().any { (id, _) -> holdsRecord(id) }

    /**
     * The add that was cut short by a lock or the end of the process, which the user has not been told of yet,
     * or null. Kept here because only a later unlock can say it, often in another process.
     */
    fun interruptedAdd(): WalletOrigin? {
        val doc = load()
        // Never about a wallet that is there after all.
        return doc.interruptedAdd?.takeIf { note -> note.id == null || doc.entries.none { it.id == note.id && it.state == EntryState.READY } }?.origin
    }

    /**
     * Writes down that an add was cut short; [reserved] is its reservation, if it had one, also when that was
     * dropped by now. Nothing is written once no wallet is left on the phone, for a reservation that became a
     * wallet, or for one older than a wallet added since.
     */
    fun noteInterruptedAdd(origin: WalletOrigin, reserved: WalletEntry? = null): Boolean = synchronized(MUTATION_LOCK) {
        if (WipeGuard.wiping || !anyRecordExists()) return false
        val doc = load()
        if (reserved != null && addedSince(reserved, doc)) return false
        doc.interruptedAdd = InterruptedAdd(origin, reserved?.id)
        return save(doc)
    }

    /**
     * [reserved] itself, or a wallet reserved after it, is READY. Entries are kept in the order they were
     * reserved; one that was dropped has only its time left, and the same second counts as since.
     */
    private fun addedSince(reserved: WalletEntry, doc: Doc): Boolean {
        val at = doc.entries.indexOfFirst { it.id == reserved.id }
        return doc.entries.withIndex().any { (i, e) -> e.state == EntryState.READY && if (at >= 0) i >= at else e.createdAt >= reserved.createdAt }
    }

    /** The user was told. Writes nothing when nothing was owed. */
    fun interruptedAddTold(): Boolean = synchronized(MUTATION_LOCK) {
        val doc = load()
        if (doc.interruptedAdd == null) return true
        doc.interruptedAdd = null
        return save(doc)
    }

    /** [interruptedAdd]: the entry is an add the process did not live to finish, noted in the same commit. */
    fun drop(id: String, interruptedAdd: Boolean = false): Boolean = synchronized(MUTATION_LOCK) {
        val doc = load()
        if (interruptedAdd) {
            doc.entries.firstOrNull { it.id == id }?.takeUnless { addedSince(it, doc) }?.let { doc.interruptedAdd = InterruptedAdd(it.origin, it.id) }
        }
        if (id == WalletIds.LEGACY) {
            // Legacy has no array entry; its record going away is what unlists it.
            doc.legacyState = EntryState.READY
            doc.legacyName = null
        } else if (!doc.entries.removeAll { it.id == id }) {
            return false
        }
        for (net in listOf(false, true)) if (doc.active(net) == id) doc.setActive(net, null)
        return save(doc)
    }

    /**
     * [defaultName] is the localised "Wallet <number>" an unnamed wallet is shown by: a new name may
     * not equal any other wallet's SHOWN name, its default included, or two rows would read the same.
     */
    fun rename(id: String, name: String, defaultName: (Int) -> String): Boolean = synchronized(MUTATION_LOCK) {
        val doc = load()
        val target = if (id == WalletIds.LEGACY) legacyEntry(doc) else doc.entries.firstOrNull { it.id == id }
        if (target == null) return false
        val others = (listOf(legacyEntry(doc)) + doc.entries)
            .filter { it.id != id && (target.testnet == null || it.testnet == null || it.testnet == target.testnet) }
            .map { it.name ?: defaultName(it.number) }
        if (!validName(name, others)) return false
        val trimmed = name.trim()
        if (id == WalletIds.LEGACY) {
            doc.legacyName = trimmed
        } else {
            doc.entries[doc.entries.indexOf(target)] = target.copy(name = trimmed)
        }
        return save(doc)
    }

    fun reorder(testnet: Boolean, ids: List<String>): Boolean = synchronized(MUTATION_LOCK) {
        val doc = load()
        val current = readyOn(testnet, doc).map { it.id }
        if (ids.size != current.size || ids.toSet() != current.toSet()) return false
        ids.forEachIndexed { pos, id ->
            if (id == WalletIds.LEGACY) {
                doc.legacyOrder = pos
            } else {
                val i = doc.entries.indexOfFirst { it.id == id }
                doc.entries[i] = doc.entries[i].copy(order = pos)
            }
        }
        return save(doc)
    }

    // -- helpers ------------------------------------------------------------------------------

    private fun legacyRecordExists(): Boolean = recordExists(WalletScope.legacy(false))

    /** A non-legacy [id]'s seed record holds a sealed seed (the record is one file for both networks). */
    private fun holdsRecord(id: String): Boolean =
        WalletIds.isValid(id) && id != WalletIds.LEGACY && recordExists(WalletScope(id, false))

    private fun legacyEntry(doc: Doc) = WalletEntry(
        WalletIds.LEGACY, doc.legacyName, 1, null, 0L, WalletOrigin.CREATED, doc.legacyOrder, doc.legacyState,
    )

    /**
     * READY wallets of [testnet] by order, each only while its record exists: the switcher lists
     * these, and must never offer a wallet there is nothing left of.
     */
    private fun readyOn(testnet: Boolean, doc: Doc): List<WalletEntry> {
        val legacy = legacyEntry(doc).takeIf { it.state == EntryState.READY && legacyRecordExists() }
        val others = doc.entries.filter { it.testnet == testnet && it.state == EntryState.READY && holdsRecord(it.id) }
        return (listOfNotNull(legacy) + others).sortedBy { it.order }
    }

    /**
     * Entries that hold a slot on [testnet]: every READY and PENDING entry (legacy while its record
     * exists). A READY entry whose record is gone still holds its slot until it is dropped
     * ([readyWithoutRecord]; [WalletHousekeeping] drops it once it is erased on both networks).
     */
    private fun occupied(testnet: Boolean, doc: Doc): List<WalletEntry> =
        listOfNotNull(legacyEntry(doc).takeIf { it.state == EntryState.READY && legacyRecordExists() }) +
            doc.entries.filter { it.testnet == testnet && (it.state == EntryState.READY || it.state == EntryState.PENDING) }

    private fun canReserve(testnet: Boolean, doc: Doc) = occupied(testnet, doc).size < MAX_PER_NETWORK

    private fun usedNumbers(testnet: Boolean, doc: Doc): Set<Int> {
        val legacy = legacyEntry(doc).takeIf { it.state == EntryState.REMOVING || legacyRecordExists() }
        return (listOfNotNull(legacy) + doc.entries.filter { it.testnet == testnet }).map { it.number }.toSet()
    }

    private fun activeId(testnet: Boolean, doc: Doc): String {
        val ready = readyOn(testnet, doc)
        val stored = doc.active(testnet)
        if (stored != null && ready.any { it.id == stored } && recordExists(WalletScope(stored, testnet))) return stored
        return ready.firstOrNull { recordExists(WalletScope(it.id, testnet)) }?.id ?: WalletIds.LEGACY
    }

    // -- storage ------------------------------------------------------------------------------

    private fun load(): Doc {
        val raw = prefs.getString(KEY, null) ?: return Doc()
        return try {
            parse(raw)
        } catch (_: Exception) {
            rebuild()
        }
    }

    /** A registry that cannot be read is rebuilt, in memory, from the seed records on disk. */
    private fun rebuild(): Doc {
        val doc = Doc()
        val legacyHolds = legacyRecordExists()
        var order = 1
        for ((id, testnet) in recordsOnDisk().distinctBy { it.first }) {
            if (!WalletIds.isValid(id) || id == WalletIds.LEGACY) continue
            // An emptied seed prefs file left on disk is not a wallet.
            if (!holdsRecord(id)) continue
            // A record that does not name its network goes on mainnet, the only network a user
            // can reach without the developer toggle.
            val net = testnet ?: false
            val used = doc.entries.filter { it.testnet == net }.map { it.number }.toSet() +
                (if (legacyHolds) setOf(1) else emptySet())
            val number = generateSequence(1) { it + 1 }.first { it !in used }
            doc.entries += WalletEntry(id, null, number, net, 0L, WalletOrigin.RESTORED, order++, EntryState.READY)
        }
        return doc
    }

    private fun parse(raw: String): Doc {
        val root = JSONObject(raw)
        require(root.getInt("v") == VERSION)
        val doc = Doc()
        val arr = root.getJSONArray("entries")
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.getString("id")
            require(WalletIds.isValid(id) && id != WalletIds.LEGACY)
            doc.entries += WalletEntry(
                id = id,
                name = if (o.isNull("name")) null else o.getString("name"),
                number = o.getInt("number"),
                testnet = o.getBoolean("testnet"),
                createdAt = o.getLong("createdAt"),
                origin = WalletOrigin.valueOf(o.getString("origin")),
                order = o.getInt("order"),
                state = EntryState.valueOf(o.getString("state")),
            )
        }
        val legacy = root.getJSONObject("legacy")
        doc.legacyName = if (legacy.isNull("name")) null else legacy.optString("name", "").ifEmpty { null }
        doc.legacyOrder = legacy.getInt("order")
        // Absent means READY, so an upgrade's reads stay write-free.
        doc.legacyState = if (legacy.has("state")) EntryState.valueOf(legacy.getString("state")) else EntryState.READY
        val active = root.optJSONObject("active")
        doc.activeMainnet = active?.optString("mainnet", "")?.ifEmpty { null }
        doc.activeTestnet = active?.optString("testnet", "")?.ifEmpty { null }
        // Display only: one that does not read is none, and never a reason to rebuild the registry.
        doc.interruptedAdd = root.optJSONObject(INTERRUPTED_ADD)?.let { o ->
            WalletOrigin.entries.firstOrNull { it.name == o.optString("origin") }?.let { InterruptedAdd(it, o.optString("id", "").ifEmpty { null }) }
        }
        return doc
    }

    private fun serialize(doc: Doc): String {
        val arr = JSONArray()
        for (e in doc.entries) {
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("name", e.name ?: JSONObject.NULL)
                    .put("number", e.number)
                    .put("testnet", e.testnet == true)
                    .put("createdAt", e.createdAt)
                    .put("origin", e.origin.name)
                    .put("order", e.order)
                    .put("state", e.state.name),
            )
        }
        val legacy = JSONObject()
            .put("name", doc.legacyName ?: JSONObject.NULL)
            .put("order", doc.legacyOrder)
        if (doc.legacyState != EntryState.READY) legacy.put("state", doc.legacyState.name)
        val active = JSONObject()
        doc.activeMainnet?.let { active.put("mainnet", it) }
        doc.activeTestnet?.let { active.put("testnet", it) }
        val root = JSONObject().put("v", VERSION).put("entries", arr).put("legacy", legacy).put("active", active)
        // Absent when nothing is owed; a release before 4.1.7 does not read it and drops it at its next change.
        doc.interruptedAdd?.let { note -> root.put(INTERRUPTED_ADD, JSONObject().put("origin", note.origin.name).also { o -> note.id?.let { o.put("id", it) } }) }
        return root.toString()
    }

    /** One `commit()`. A commit that does not land leaves the previous registry in place. */
    private fun save(doc: Doc): Boolean {
        val before = prefs.getString(KEY, null)
        if (prefs.edit().putString(KEY, serialize(doc)).commit()) return true
        // The platform's in-memory view already shows the edit; put the old value back so a
        // reader is not told about a change a restart would undo.
        val undo = prefs.edit()
        (if (before == null) undo.remove(KEY) else undo.putString(KEY, before)).commit()
        return false
    }

    companion object {
        const val PREFS = "dgb_wallets"

        /** Serialises every read-modify-write of the registry in this process, across instances. */
        private val MUTATION_LOCK = Any()
        const val MAX_PER_NETWORK = 8
        const val MAX_NAME_CHARS = 32
        private const val KEY = "registry"
        private const val VERSION = 1
        private const val INTERRUPTED_ADD = "interruptedAdd"

        /** Trimmed 1..32 chars and unique ignoring case among [others]. */
        fun validName(name: String, others: List<String>): Boolean {
            val trimmed = name.trim()
            return trimmed.length in 1..MAX_NAME_CHARS && others.none { it.trim().equals(trimmed, ignoreCase = true) }
        }
    }
}
