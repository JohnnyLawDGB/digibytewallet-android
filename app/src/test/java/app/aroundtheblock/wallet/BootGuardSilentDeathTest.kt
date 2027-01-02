package app.aroundtheblock.wallet

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import app.aroundtheblock.wallet.core.db.DatabaseOpenMark
import app.aroundtheblock.wallet.core.records.UserRecordsStore
import app.aroundtheblock.wallet.core.sync.SavedBlockStore
import app.aroundtheblock.wallet.core.wallets.WalletScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.util.ReflectionHelpers
import java.io.File

/**
 * BOOTGUARD-NO-EXIT-REASON: below Android 11 the platform does not say how a process ended, so a swipe from recents,
 * a low-memory kill and a flat battery look like a native crash. None of them may put the wallet database out of
 * use, however many there are in a row; the notes and contacts, in a file of their own, are touched on no path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class BootGuardSilentDeathTest {
    private val context = RuntimeEnvironment.getApplication()
    private val database: File = context.getDatabasePath("wallet.db").apply { parentFile!!.mkdirs(); writeText("rows") }
    private val records = UserRecordsStore.file(context, WalletScope.legacy(false)).apply { writeText("notes and contacts") }
    private val blocks = SavedBlockStore.file(context)

    /** Only the API 34 runtime is provisioned here (app/build.gradle.kts); the guard is told it runs on [api]. */
    private fun onAndroid(api: Int) = ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", api)

    @Before fun android9() = onAndroid(28)

    @After fun runtimesOwn() = onAndroid(34)

    private fun start(): BootGuard.RestoreRecovery {
        BootGuard.beginBoot(context)
        return BootGuard.recoverFromCrashedRestoreIfNeeded(context)
    }

    /** A start that reaches the unlock, and whose process ends while the wallet is being restored. */
    private fun startAndDieInRestore() {
        start()
        BootGuard.markBootHealthy(context, sync = true)
        BootGuard.beginRestore(context)
    }

    private fun asides() = database.parentFile!!.list()!!.filter { ".aside-" in it }

    private fun assertKept(whenIs: String) {
        assertEquals("$whenIs: notes and contacts", "notes and contacts", records.readText())
        assertTrue("$whenIs: the database was put out of use: ${asides()}", database.exists() && asides().isEmpty())
        assertEquals(whenIs, "rows", database.readText())
    }

    @Test fun `two silent deaths in the restore window leave the database in use`() {
        repeat(2) { startAndDieInRestore() }
        start()
        assertKept("2 silent deaths")
    }

    @Test fun `five silent deaths in the restore window leave the database in use`() {
        repeat(5) { startAndDieInRestore() }
        start()
        assertKept("5 silent deaths")
    }

    @Test fun `silent deaths before the boot is healthy leave the database in use`() {
        repeat(8) { start() }
        assertKept("8 silent deaths at start")
    }

    /** A native crash cannot be told from a swipe here, so the cheap recovery still runs after any of them. */
    @Test fun `a corrupt blob that kills the restore is cleared by the next start, and nothing else goes`() {
        blocks.writeText("corrupt")
        startAndDieInRestore()
        assertTrue("test setup: the blob went before it crashed anything", blocks.exists())
        start()
        assertTrue("the crash loop goes on", !blocks.exists())
        assertKept("corrupt blob at the restore")
    }

    @Test fun `a corrupt blob that kills the boot is cleared, and nothing else goes`() {
        blocks.writeText("corrupt")
        repeat(BootGuard.THRESHOLD_BLOBS + 1) { start() }
        assertTrue("the crash loop goes on", !blocks.exists())
        assertKept("corrupt blob at the boot")
    }

    private fun exitedWith(reason: Int) {
        val info = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(context.packageName).setReason(reason).build()
        shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(info)
    }

    @Test fun `from Android 11, harmless exits clear nothing at all`() {
        onAndroid(34)
        for (reason in listOf(ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_USER_REQUESTED)) {
            blocks.writeText("fine")
            repeat(5) { startAndDieInRestore(); exitedWith(reason) }
            repeat(8) { start(); exitedWith(reason) }
            start()
            assertTrue("reason $reason cleared the saved blocks", blocks.exists())
            assertKept("exit reason $reason")
            BootGuard.markBootHealthy(context, sync = true)
        }
    }

    @Test fun `from Android 11, a second recorded crash in the restore sets the database aside`() {
        onAndroid(34)
        startAndDieInRestore(); exitedWith(ApplicationExitInfo.REASON_CRASH_NATIVE)
        startAndDieInRestore(); exitedWith(ApplicationExitInfo.REASON_CRASH_NATIVE)
        assertKept("one recorded crash")
        assertEquals(BootGuard.RestoreRecovery.SyncAndDb, start())
        assertEquals("the database was not set aside, or not kept", listOf("rows"), asides().map { File(database.parentFile, it).readText() })
        assertEquals("notes and contacts", records.readText())
    }

    @Test fun `from Android 11, four recorded crashes at start set the database aside`() {
        onAndroid(34)
        repeat(BootGuard.THRESHOLD_DB) { start(); exitedWith(ApplicationExitInfo.REASON_CRASH) }
        assertKept("before the threshold")
        start()
        assertEquals(1, asides().size)
        assertEquals("notes and contacts", records.readText())
    }

    /** What an uncaught exception does to the process, short of ending it: the handler a start installs runs. */
    private fun uncaughtException() {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        var reached = 0
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> reached++ }
            BootGuard.noteUncaughtExceptions(context)
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        assertEquals("the handler that ends the process was not called", 1, reached)
    }

    @Test fun `below Android 11, a second exception in the restore sets the database aside, and keeps it`() {
        startAndDieInRestore(); uncaughtException()
        startAndDieInRestore(); uncaughtException()
        assertKept("one known crash")
        assertEquals(BootGuard.RestoreRecovery.SyncAndDb, start())
        assertEquals(listOf("rows"), asides().map { File(database.parentFile, it).readText() })
        assertEquals("notes and contacts", records.readText())
    }

    @Test fun `below Android 11, four exceptions at start set the database aside`() {
        repeat(BootGuard.THRESHOLD_DB) { start(); uncaughtException() }
        assertKept("before the threshold")
        start()
        assertEquals(1, asides().size)
    }

    @Test fun `one exception after silent deaths, or silent deaths after one, leave the database in use`() {
        repeat(3) { startAndDieInRestore() }
        uncaughtException()
        repeat(4) { startAndDieInRestore() }
        repeat(6) { start() }
        uncaughtException()
        repeat(3) { start() }
        assertKept("one exception among silent deaths")
    }

    /** The process ends inside the open: what the mark wrote before it is what stays on disk. */
    private fun dieOpeningTheDatabase() {
        val prefs = context.getSharedPreferences(DatabaseOpenMark.PREFS, Context.MODE_PRIVATE)
        var onDisk = 0
        DatabaseOpenMark(context).around { onDisk = prefs.getInt("database_open_deaths", 0) }
        prefs.edit().putInt("database_open_deaths", onDisk).commit()
    }

    @Test fun `a database that kills the process as it opens is set aside, not destroyed, and the loop ends`() {
        var starts = 0
        while (asides().isEmpty() && starts < 10) {
            start(); starts++
            if (asides().isEmpty()) dieOpeningTheDatabase()
        }
        assertEquals(DatabaseOpenMark.DEATHS_THAT_POINT_HERE + 1, starts)
        assertEquals(listOf("rows"), asides().map { File(database.parentFile, it).readText() })
        assertEquals("notes and contacts", records.readText())
        assertEquals("the new database starts with the old one's deaths", 0, DatabaseOpenMark(context).deaths())
    }

    @Test fun `an open that answers in between starts the count over`() {
        repeat(3) {
            repeat(2) { start(); dieOpeningTheDatabase() }
            start()
            DatabaseOpenMark(context).around { }
        }
        start()
        assertKept("no three deaths in a row while opening")
    }

    @Test fun `from Android 11, harmless exits while the database opens do not count`() {
        onAndroid(34)
        repeat(6) { start(); dieOpeningTheDatabase(); exitedWith(ApplicationExitInfo.REASON_LOW_MEMORY) }
        start()
        assertKept("low memory while opening")
    }

    @Test fun `a silent death after known crashes does not set the next database aside`() {
        repeat(2) { startAndDieInRestore(); uncaughtException() }
        startAndDieInRestore()
        assertEquals("test setup: two known crashes", 1, asides().size)
        database.writeText("new rows")
        assertEquals(BootGuard.RestoreRecovery.Sync, start())
        assertEquals(1, asides().size)
        assertEquals("new rows", database.readText())
    }

    /** Up to 4.1.6 `restore_crash_count` counted silent deaths too. */
    @Test fun `a swipe counted by an earlier version is no known crash after the update`() {
        context.getSharedPreferences("dgb_boot_guard", Context.MODE_PRIVATE).edit().putInt("restore_crash_count", 1).commit()
        startAndDieInRestore(); uncaughtException()
        start()
        assertKept("one known crash after the update")
    }

    @Test fun `the app notes exceptions from its start, once the previous start's mark is read`() {
        val app = File("src/main/java/app/aroundtheblock/wallet/DigiByteApp.kt").readLines()
            .filterNot { it.trim().startsWith("//") }.joinToString("\n")
        val onCreate = app.substring(app.indexOf("override fun onCreate()"))
        val recovered = onCreate.indexOf("BootGuard.recoverFromCrashedRestoreIfNeeded(this)")
        val noted = onCreate.indexOf("BootGuard.noteUncaughtExceptions(this)")
        val created = onCreate.indexOf("super.onCreate()")
        assertTrue("scanner is blind", recovered >= 0 && created >= 0)
        assertTrue("the handler is not installed", noted >= 0)
        assertTrue("the handler must go in after the recovery and before super.onCreate()", noted in recovered..created)
    }
}
