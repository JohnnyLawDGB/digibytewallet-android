package app.aroundtheblock.wallet.ui.locale

import app.aroundtheblock.wallet.ui.KotlinSourceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 4.1.7: texts that promised what the code does not do. They must not come back, in any language. */
class ScreensSayWhatIsTrueTest {

    private val files = File("src/main/res").listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!
        .map { File(it, "strings_wallet.xml") }.filter { it.isFile }

    private fun texts(file: File): Map<String, String> =
        Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""").findAll(file.readText())
            .associate { it.groupValues[1] to it.groupValues[2].replace("\\'", "'") }

    private val english = texts(files.single { it.parentFile.name == "values" })

    private fun screen(path: String) = KotlinSourceGate.of(File("src/main/java/app/aroundtheblock/wallet/$path").readText()).code
        .replace(Regex("\\s+"), " ")

    @Test fun `no English text makes a promise the code does not keep`() {
        assertEquals(13, files.size)
        val gone = listOf("nothing to a server", "nothing to any server", "never leave your phone", "until you restart the app",
            "PIN + biometric", "Sync only through")
        for ((key, text) in english) for (g in gone) assertFalse("$key: $text", text.contains(g, ignoreCase = true))
    }

    /** OLD-ACCOUNT-SCAN-WORDS: each text about the older-account search names where a DigiAsset it finds is looked up:
     *  every host of `AppModule.provideAssetNetworkClient`, DigiStamp first. */
    @Test fun `every language says that a DigiAsset the older-account search finds is looked up at DigiStamp and DigiScope`() {
        val old = listOf("nichts an einen Server", "nada a un servidor", "nada a ningún servidor", "rien à un serveur", "rien à aucun serveur",
            "nada a um servidor", "nada a nenhum servidor", "ничего не отправляет", "hiçbir şey göndermez", "bir şey göndermez",
            "tidak mengirim apa pun", "không gửi gì", "walang ipinapadala", "wala itong ipinapadala", "कुछ नहीं भेजत", "何も送信しません",
            "不向任何服务器", "不会向服务器")
        for (f in files) {
            val all = texts(f)
            for (key in listOf("restore_nudge_body", "restore_source_watch_note", "watch_accounts_cost")) {
                val text = all.getValue(key)
                assertTrue("${f.parentFile.name} $key: $text", text.contains("DigiAsset") && text.contains("DigiStamp") && text.contains("DigiScope"))
                for (o in old) assertFalse("${f.parentFile.name} $key: $text", text.contains(o, ignoreCase = true))
            }
        }
    }

    /** The two names above are the client's whole list: a third indexer must be named in the texts too. */
    @Test fun `the asset lookup asks the two indexers the texts name and no other`() {
        val body = screen("di/AppModule.kt").substringAfter("fun provideAssetNetworkClient(").substringBefore("@Provides")
        val asked = Regex("network\\.(\\w+)\\(baseClient").findAll(body).map { it.groupValues[1] }.toList()
        assertEquals(listOf("DigistampAssetClient", "DigiScopeAssetClient"), asked)
    }

    /** TOR-FALLBACK-DISCLOSE: before Tor is on, when it is offered, and when it has failed. */
    @Test fun `the Tor setting, its prompt and its banner say that the app goes direct and who sees the address`() {
        for (key in listOf("ni_tor_fallback", "tor_body", "wallet_tor_timeout", "notif_tor_direct")) {
            val text = english.getValue(key)
            assertTrue("$key: $text", text.contains("connects directly") && text.contains("peers and servers can see your IP address"))
        }
        assertTrue(screen("ui/settings/NetworkInfoScreen.kt").contains("stringResource(R.string.ni_tor_fallback)"))
        assertTrue(screen("MainActivity.kt").contains("stringResource(R.string.tor_body)"))
        assertTrue(screen("ui/wallet/WalletScreen.kt").contains("stringResource(R.string.wallet_tor_timeout, stringResource(R.string.common_retry_now))"))
    }

    /** A text that names a button or a setting takes its name from that button's own string. */
    @Test fun `each name in a text is the control's own, in every language`() {
        for (f in files) for (key in listOf("wallet_tor_timeout", "ni_use_own_node_sub", "ab_sync_desc", "reconcile_fail_too_large")) {
            assertEquals("${f.parentFile.name} $key", 1, Regex("%1\\\$s").findAll(texts(f).getValue(key)).count())
        }
        assertTrue(screen("ui/settings/NetworkInfoScreen.kt").contains("stringResource(R.string.ni_use_own_node_sub, stringResource(R.string.ni_exclusive))"))
        assertTrue(screen("ui/settings/AboutScreen.kt").contains("stringResource(R.string.ab_sync_desc, stringResource(R.string.set_scan_funds))"))
    }
}
