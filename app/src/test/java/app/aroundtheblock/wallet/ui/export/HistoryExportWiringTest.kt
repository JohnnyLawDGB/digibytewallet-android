package app.aroundtheblock.wallet.ui.export

import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletState
import app.aroundtheblock.wallet.ui.export.HistoryExport.Left
import app.aroundtheblock.wallet.ui.export.HistoryExport.Phase
import app.aroundtheblock.wallet.ui.navigation.routeToResumeAfterUnlock
import app.aroundtheblock.wallet.ui.navigation.shouldRouteToUnlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
