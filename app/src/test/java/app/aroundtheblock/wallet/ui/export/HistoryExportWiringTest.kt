package app.aroundtheblock.wallet.ui.export

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.ui.export.HistoryExport.Left
import app.aroundtheblock.wallet.ui.export.HistoryExport.Phase
import app.aroundtheblock.wallet.ui.navigation.routeToResumeAfterUnlock
import app.aroundtheblock.wallet.ui.navigation.shouldRouteToUnlock
import app.aroundtheblock.wallet.core.asset.AssetManager
import app.aroundtheblock.wallet.core.asset.AssetTxAmount
import app.aroundtheblock.wallet.core.db.entity.TransactionEntity
import app.aroundtheblock.wallet.ui.wallet.RowDetails
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What the export's screen says, and how it is joined to the app: the parts this JVM cannot run are read as source. */
class HistoryExportWiringTest {

    private val main = File("src/main/java/app/aroundtheblock/wallet")
    private fun code(file: File) = file.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }.joinToString("\n") { it.substringBefore("//") }
    private val files = File(main, "ui/export").listFiles()!!.associate { it.name to code(it) }
    private val screen = files.getValue("HistoryExportScreen.kt")
    private val wiring = files.getValue("HistoryExportWiring.kt")

    @Test fun `only a saved file is called saved`() {
        val left = Left("a.csv")
        val ended = listOf(Phase.Cancelled(), Phase.Cancelled(left), Phase.Failed(), Phase.Failed(left), Phase.Failed(Left(null)), Phase.NoPicker)
        for (e in ended) assertFalse("$e", endedLines(e).any { it.text == R.string.export_saved })
        for (e in listOf(Phase.Cancelled(left), Phase.Failed(left))) {
            assertEquals("a.csv", endedLines(e).single { it.text == R.string.export_left }.arg)
            assertFalse(endedLines(e).any { it.text == R.string.export_nothing_saved })
        }
        assertEquals(listOf(R.string.export_saved), endedLines(Phase.Saved(3, false, false)).map { it.text })
        assertEquals(
            listOf(R.string.export_saved, R.string.export_saved_incomplete, R.string.export_records_unread),
            endedLines(Phase.Saved(3, true, true)).map { it.text },
        )
    }

    @Test fun `what the file is not is said before anything else on the screen`() {
        val shown = Regex("""R\.string\.(\w+)""").findAll(screen.substring(screen.indexOf("fun HistoryExportScreen("))).map { it.groupValues[1] }.toList()
        assertEquals(listOf("common_back", "export_title", "export_warning"), shown.take(3))
        assertTrue("export_incomplete_now" in shown && shown.indexOf("export_incomplete_now") < shown.indexOf("export_choose"))
    }

    @Test fun `any doubt about the history is told`() {
        val all = HistoryFacts(true, true, true, true, true, true)
        assertTrue(all.complete)
        for (one in listOf(all.copy(atTip = false), all.copy(saidComplete = false), all.copy(accountsSearched = false),
            all.copy(nothingToRecheck = false), all.copy(noRebuildOwed = false), all.copy(ownDatabase = false))) assertFalse("$one", one.complete)
    }

    @Test fun `a fact that cannot be read is no complete history`() {
        assertTrue(complete { HistoryFacts(true, true, true, true, true, true) })
        assertFalse(complete { throw IllegalStateException() })
        val facts = wiring.replace(Regex("\\s+"), " ")
        assertTrue("override fun historyComplete(): Boolean = complete { HistoryFacts( atTip = SyncService.atSendTip(context, scope), saidComplete = NativeBridge.isSendHistoryComplete()," in facts)
    }

    @Test fun `records that could not be read are told, and leave no name`() {
        assertTrue("as? UserRecordsStore.Read.Known)?.records" in wiring)
        assertTrue("HistoryRows(list, held, recordsUnread = records == null)" in wiring)
    }

    @Test fun `an asset row says how sure its amount is`() = runBlocking {
        val txid = "ab".repeat(32)
        val tx = TransactionEntity(txid = txid, amount = 600, fee = 1, blockHeight = 1, timestamp = 1, toAddress = "", fromAddress = "", confirmations = 1)
        suspend fun read(shown: Int, proven: Int?, several: Boolean = false, id: String? = "La1", owned: Set<String> = setOf("00")): RowDetails {
            val assets = mockk<AssetManager> {
                coEvery { assetAmountForTx(txid, false, owned) } returns AssetTxAmount(5_000, shown, null, null, id)
                coEvery { provenDecimals("La1") } returns proven
                coEvery { movesSeveralAssets(txid) } returns several
                every { buildOwnedScriptHexes() } returns owned
            }
            return AssetReads(assets, setOf(txid)).detailsOf(tx)
        }
        assertTrue(read(shown = 2, proven = 2).assetScaleKnown)
        assertFalse(read(shown = 0, proven = null).assetScaleKnown)
        assertFalse(read(shown = 0, proven = 2).assetScaleKnown)
        assertFalse(read(shown = 2, proven = 2, id = null).assetScaleKnown)
        assertTrue(read(shown = 2, proven = 2, several = true).severalAssets)
        assertFalse(read(shown = 2, proven = 2).severalAssets)
        assertNull("a send's change would count as sent", read(shown = 2, proven = 2, owned = emptySet()).assetAmount)
    }

    @Test fun `a restart and a wipe end it first`() {
        val restart = code(File(main, "AppRestart.kt"))
        val end = restart.indexOf("HistoryExport.current?.endNow()")
        assertTrue(end in 0 until restart.indexOf("startFreshWithoutHandOver("))
        assertTrue("walletManager.addSessionStop(it::endForWipe)" in wiring && "HistoryExport.current = it" in wiring)
        assertTrue("putExtra(FreshStartAfterWipe.EXTRA_EXPORT_LEFT, HistoryExport.leftAtWipe)" in code(File(main, "FreshStartAfterWipe.kt")))
        val activity = code(File(main, "MainActivity.kt")).replace(Regex("\\s+"), " ")
        assertTrue("if (walletState is app.aroundtheblock.wallet.core.WalletState.Unlocked) { app.aroundtheblock.wallet.ui.export.LeftBeforeNotice(historyExport) }" in activity)
        assertTrue("if (FreshStartAfterWipe.exportLeft(intent, recreated = savedInstanceState != null)) {" in activity)
    }

    @Test fun `only the two wipes a user confirms are told as theirs`() {
        val sets = main.walkTopDown().filter { it.extension == "kt" }.associate { it.name to Regex("HistoryExport\\.userWipes = true").findAll(code(it)).count() }.filterValues { it > 0 }
        assertEquals(mapOf("SecuritySettingsScreen.kt" to 1, "AppModule.kt" to 1), sets)
        fun flat(path: String) = code(File(main, path)).replace(Regex("\\s+"), " ")
        assertTrue("onClick = { activeDialog = SecurityDialog.None app.aroundtheblock.wallet.ui.export.HistoryExport.userWipes = true viewModel.wipeWallet() }" in flat("ui/settings/SecuritySettingsScreen.kt"))
        assertTrue("wipeAll = { app.aroundtheblock.wallet.ui.export.HistoryExport.userWipes = true walletManager.wipeThenReleasePin(pinManager) }" in flat("di/AppModule.kt"))
    }

    @Test fun `a later start claims no more than it knows`() {
        // The provider may have answered after the last process stopped waiting for it.
        assertEquals(R.string.export_may_be_left, mayBeLeftLine(Left("a.csv")).text)
        assertEquals("a.csv", mayBeLeftLine(Left("a.csv")).arg)
        assertEquals(R.string.export_may_be_left_unnamed, mayBeLeftLine(Left(null)).text)
        assertTrue("val line = mayBeLeftLine(left ?: return)" in screen)
        assertTrue("showAfterWipeNotice(this, R.string.export_may_be_left_unnamed)" in code(File(main, "MainActivity.kt")))
    }

    @Test fun `the dialog is the activity's, asks for no permission, and the screen is reopened after its lock`() {
        val activity = code(File(main, "MainActivity.kt")).replace(Regex("\\s+"), " ")
        assertTrue("CreateDocument(app.aroundtheblock.wallet.ui.export.HistoryCsv.MIME), ) { uri -> historyExport.picked(uri?.toString()) }" in activity)
        assertTrue("if (!historyExport.asked()) return" in activity)
        assertFalse("rememberLauncherForActivityResult" in screen)
        assertEquals("settings_export", routeToResumeAfterUnlock("settings_export"))
        assertTrue(shouldRouteToUnlock(WalletState.Locked, hasPin = true, currentRoute = "settings_export", walletStored = true))
        for (manifest in File("src").walkTopDown().filter { it.name == "AndroidManifest.xml" }) {
            assertFalse(manifest.path, Regex("EXTERNAL_STORAGE|READ_MEDIA").containsMatchIn(manifest.readText()))
        }
    }

    @Test fun `it takes the list's rows, all of them, and one wallet's`() {
        assertTrue("NativeBridge.getTransactionRows(System.currentTimeMillis() / 1000L, Int.MAX_VALUE)" in wiring)
        assertTrue("TransactionRows.entity(row, confTip, sent.lookup(row.txid)?.toAddress)" in wiring)
        assertTrue("HistoryCsv.line(tx, TransactionRows.walletChange(row)," in wiring)
        assertTrue("{ !wiped() && now == scope to fingerprint() }" in wiring)
        for ((name, text) in files) for (banned in listOf(".sorted", "sortBy", "getTransactionDetails", "OkHttp", "DgbNodeClient", "Http"))
            assertFalse("$name: $banned", banned in text)
    }

    @Test fun `no copy stays in the app and nothing of it is logged`() {
        for ((name, text) in files) {
            for (banned in listOf("filesDir", "cacheDir", " File(", "java.io.File\n", "createTempFile", "rememberSaveable", "SavedStateHandle", "println", "printStackTrace", ".edit()"))
                assertFalse("$name: $banned", banned in text)
        }
        val logs = files.values.flatMap { text -> text.lines().filter { "Log." in it && "import" !in it }.map { it.trim() } }
        assertEquals(listOf("runCatching { Log.w(TAG, \"not written (\${t.javaClass.simpleName})\") }"), logs)
    }
}
