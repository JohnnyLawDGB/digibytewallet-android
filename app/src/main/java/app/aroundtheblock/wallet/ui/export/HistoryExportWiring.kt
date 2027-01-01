package app.aroundtheblock.wallet.ui.export

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import app.aroundtheblock.wallet.core.OutgoingTxStore
import app.aroundtheblock.wallet.core.TransactionRows
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.asset.AssetManager
import app.aroundtheblock.wallet.core.asset.AssetTxAmount
import app.aroundtheblock.wallet.core.bridge.NativeBridge
import app.aroundtheblock.wallet.core.db.WalletDatabase
import app.aroundtheblock.wallet.core.db.entity.TransactionEntity
import app.aroundtheblock.wallet.core.records.UserRecords
import app.aroundtheblock.wallet.core.records.UserRecordsStore
import app.aroundtheblock.wallet.core.settings.UnfinishedExport
import app.aroundtheblock.wallet.core.sync.AccountScan
import app.aroundtheblock.wallet.core.sync.CfAbandonmentStore
import app.aroundtheblock.wallet.core.sync.HistoryRebuildOnUpgrade
import app.aroundtheblock.wallet.core.wallets.ActiveWallet
import app.aroundtheblock.wallet.core.wallets.WalletStores
import app.aroundtheblock.wallet.service.SyncService
import app.aroundtheblock.wallet.ui.components.TxKind
import app.aroundtheblock.wallet.ui.wallet.ActivityRowReads
import app.aroundtheblock.wallet.ui.wallet.RowDetails
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.IOException
import java.io.OutputStream
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object HistoryExportModule {
    @Provides @Singleton
    fun provideHistoryExport(
        @ApplicationContext context: Context,
        walletManager: WalletManager,
        assets: AssetManager,
        sent: OutgoingTxStore,
        database: WalletDatabase,
    ): HistoryExport = HistoryExport(
        ActiveExportWallet(context, walletManager, assets, sent, database),
        SystemDocuments(context),
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        StoredMark(context),
    ).also {
        HistoryExport.current = it
        walletManager.addSessionStop(it::endForWipe)
    }
}

/** What says that the history the wallet shows is all of it. One that is false, and the user is told. */
internal data class HistoryFacts(
    /** Headers and filter scan are at the tip the peers report, no rescan runs, and no gap is left. */
    val atTip: Boolean,
    /** "History complete", as the send gate has it: off through a first sync and a rebuild. */
    val saidComplete: Boolean,
    /** No search for another wallet app's coins is owed or running. */
    val accountsSearched: Boolean,
    /** No earlier gap is waiting to be checked again. */
    val nothingToRecheck: Boolean,
    /** The one-time rebuild is not being put off. */
    val noRebuildOwed: Boolean,
    /** Not the session's temporary database, which knows of no asset. */
    val ownDatabase: Boolean,
) {
    val complete: Boolean get() = this == ALL

    private companion object { val ALL = HistoryFacts(true, true, true, true, true, true) }
}

/** A fact that cannot be read is one that does not hold. */
internal fun complete(facts: () -> HistoryFacts): Boolean = runCatching { facts().complete }.getOrDefault(false)

/** The wallet this process runs. */
internal class ActiveExportWallet(
    private val context: Context,
    walletManager: WalletManager,
    private val assets: AssetManager,
    private val sent: OutgoingTxStore,
    private val database: WalletDatabase,
) : ExportWallet {
    private val scope get() = ActiveWallet.scope(context)

    override val state = walletManager.walletState

    override fun hold(): () -> Boolean {
        val wiped = WipeGuard.stopSince()
        val now = scope to fingerprint()
        return { !wiped() && now == scope to fingerprint() }
    }

    private fun fingerprint(): String? =
        context.getSharedPreferences(WalletStores.seedRecordPrefs(scope), Context.MODE_PRIVATE).getString("seed_fingerprint_v2", null)

    override fun historyComplete(): Boolean = complete {
        HistoryFacts(
            atTip = SyncService.atSendTip(context, scope),
            saidComplete = NativeBridge.isSendHistoryComplete(),
            accountsSearched = AccountScan.sendWait(context, scope) == null,
            nothingToRecheck = CfAbandonmentStore.recheckBand(context) == null,
            noRebuildOwed = HistoryRebuildOnUpgrade.lastOutcome.value?.kind != HistoryRebuildOnUpgrade.OutcomeKind.DEFERRED,
            ownDatabase = database.openHelper.databaseName != null,
        )
    }

    override suspend fun rows(): HistoryRows? {
        if (!NativeBridge.isWalletLoaded()) return null
        val held = NativeBridge.getTransactionCount()
        val list = NativeBridge.getTransactionRows(System.currentTimeMillis() / 1000L, Int.MAX_VALUE)
        if (list.isEmpty() && held > 0) return null
        val newest = list.lineSequence().take(TransactionRows.LIMIT).mapNotNull(TransactionRows::parseLine).toList()
        val confTip = ActivityRowReads.confirmationTip(context, NativeBridge.getLastBlockHeight(), newest)
        val records = (UserRecordsStore(context, scope).read() as? UserRecordsStore.Read.Known)?.records
        val assetReads = AssetReads(assets, assets.assetTxids())
        return HistoryRows(list, held, recordsUnread = records == null) { row ->
            val tx = TransactionRows.entity(row, confTip, sent.lookup(row.txid)?.toAddress)
            HistoryCsv.line(tx, TransactionRows.walletChange(row), assetReads.detailsOf(tx), name = nameOf(records, tx.toAddress), note = records?.notes?.get(tx.txid).orEmpty())
        }
    }

    private fun nameOf(records: UserRecords?, address: String): String = records?.contactOf(address)?.name.orEmpty()
}

/** What [ActivityRowReads] tells of a row, with what the reads of one export have in common kept between them. */
internal class AssetReads(private val assets: AssetManager, private val assetTxids: Set<String>) {
    private val proven = HashMap<String, Int?>()
    private var ownedScripts: Set<String>? = null

    suspend fun detailsOf(tx: TransactionEntity): RowDetails {
        val kind = ActivityRowReads.kind(tx.txid, assetTxids)
        val amount = if (kind == TxKind.DIGIASSET) amountOf(tx) else null
        return RowDetails(
            kind, ActivityRowReads.ddEvent(tx.txid, kind), amount,
            assetScaleKnown = amount != null && scaleKnown(amount),
            severalAssets = kind == TxKind.DIGIASSET && assets.movesSeveralAssets(tx.txid),
        )
    }

    private suspend fun amountOf(tx: TransactionEntity): AssetTxAmount? {
        val owned = ownedScripts ?: assets.buildOwnedScriptHexes().also { ownedScripts = it }
        // With no script known as the wallet's own, a send's change would count as sent.
        return if (owned.isEmpty()) null else ActivityRowReads.assetAmount(assets, tx, owned)
    }

    private suspend fun scaleKnown(amount: AssetTxAmount): Boolean {
        val id = amount.assetId ?: return false
        if (id !in proven) proven[id] = assets.provenDecimals(id)
        return ActivityRowReads.scaleKnown(amount.decimals, proven[id])
    }
}

/** [UnfinishedExport], for the export under way. */
private class StoredMark(private val context: Context) : ExportMark {
    override fun name(): String? = UnfinishedExport.name(context)
    override fun set(name: String): Boolean = UnfinishedExport.set(context, name)
    override fun clear(): Boolean = UnfinishedExport.clear(context)
}

/** Documents through Android's document providers. No permission is needed for one the user has just chosen. */
internal class SystemDocuments(private val context: Context) : ExportDocuments {
    private val resolver get() = context.contentResolver

    override fun open(uri: String): OutputStream =
        resolver.openOutputStream(Uri.parse(uri), "wt") ?: throw IOException("the provider gave no stream")

    override fun isEmpty(uri: String): Boolean = resolver.openInputStream(Uri.parse(uri))?.use { it.read() == -1 } ?: false

    override fun delete(uri: String): Boolean = DocumentsContract.deleteDocument(resolver, Uri.parse(uri))

    override fun nameOf(uri: String): String? =
        resolver.query(Uri.parse(uri), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
}
