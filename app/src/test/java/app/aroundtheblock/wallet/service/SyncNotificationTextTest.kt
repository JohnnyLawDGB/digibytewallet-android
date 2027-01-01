package app.aroundtheblock.wallet.service

import app.aroundtheblock.wallet.service.SyncService.Companion.OwnNodeHealth
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncNotificationTextTest {

    private fun fmt(app: String, wallet: String) = "$app · $wallet"

    private val en = object : NotificationStrings {
        override fun synced(peers: Int) = "Synced — $peers peers connected"
        override fun connecting() = "Connecting to peers…"
        override fun syncing(pct: Int, peers: Int) = "Syncing $pct% — $peers peers"
        override fun viaTor() = " · via Tor"
        override fun offline(why: OwnNodeOffline) = "Offline: $why"
    }

    @Test fun `one wallet shows the app name only`() {
        assertEquals("HoldFast", notificationTitle("HoldFast", "Wallet 1", 1, ::fmt))
    }

    @Test fun `several wallets name the active one`() {
        assertEquals("HoldFast · Savings", notificationTitle("HoldFast", "Savings", 2, ::fmt))
    }

    @Test fun `the text follows the sync state`() {
        assertEquals(en.synced(3), notificationText(100, 3, false, null, en))
        assertEquals(en.connecting(), notificationText(0, 0, false, null, en))
        assertEquals(en.syncing(42, 2) + en.viaTor(), notificationText(42, 2, true, null, en))
    }

    private val noAddress = OwnNodePlan(only = true, pin = null, notDialled = OwnNodePlan.NotDialled.NAME_NOT_FOUND)
    private val dialled = OwnNodePlan(only = true, pin = "10.0.0.5" to 12024, notDialled = null)

    private fun offline(plan: OwnNodePlan?, health: OwnNodeHealth = OwnNodeHealth.DARK, peers: Int = 0, torStarting: Boolean = false) =
        OwnNodeOffline.of(plan, health, peers, torStarting)

    @Test fun `a wallet that only its own node may serve says why it is offline`() {
        assertEquals(OwnNodeOffline.NO_ADDRESS, offline(noAddress))
        assertEquals("the lookup under Tor does not wait for Tor", OwnNodeOffline.NO_ADDRESS, offline(noAddress, torStarting = true))
        assertEquals(OwnNodeOffline.NO_ANSWER, offline(dialled))
        for (pct in listOf(0, 42, 100)) {
            assertEquals("not connecting, and not via Tor", "Offline: NO_ADDRESS",
                notificationText(pct, 0, true, OwnNodeOffline.NO_ADDRESS, en))
        }
    }

    @Test fun `it says connecting while it is`() {
        assertNull("the lookup has not ended", offline(null))
        assertNull("still dialling", offline(dialled, OwnNodeHealth.CONNECTING))
        assertNull("Tor is starting", offline(dialled, torStarting = true))
        assertNull("a peer is connected", offline(dialled, peers = 1))
        assertNull("other peers are allowed", offline(dialled.copy(only = false)))
        assertNull("after Use public peers", offline(noAddress.copy(only = false)))
        assertEquals(en.connecting(), notificationText(0, 0, false, null, en))
    }

    @Test fun `the service hands the reason to the notification, and shows no running bar with it`() {
        val src = File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(src.contains("OwnNodeOffline.of( _ownNodePlan.value, _ownNodeHealth.value, peerCount, torStarting = torManager.isEnabled && !torProxyActive && !_torFailureActive.value, )"))
        assertTrue(src.contains("notificationText(pct, peerCount, torProxyActive, offline, object"))
        assertTrue(src.contains("val indeterminate = pct == 0 && peerCount == 0 && offline == null"))
    }

    @Test fun `the Tor suffix keeps its leading space in every locale`() {
        val files = File("src/main/res").listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!
            .map { File(it, "strings_wallet.xml") }.filter { it.isFile }
        assertEquals("13 locales expected", 13, files.size)
        val re = Regex("""<string name="sync_notif_via_tor">(.*?)</string>""")
        for (f in files) {
            val raw = re.find(f.readText())?.groupValues?.get(1)
            assertTrue("${f.parentFile!!.name}: sync_notif_via_tor missing", raw != null)
            assertTrue("${f.parentFile!!.name}: raw value must start with a quote and a space: $raw", raw!!.startsWith("\" "))
        }
    }

    @Test fun `no notification literal is left`() {
        val src = File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText()
        assertTrue("scan is blind", src.contains("notificationText"))
        for (lit in listOf("\"Synced — ", "\"Connecting to peers…", "\" · via Tor\"")) {
            assertFalse("literal left in SyncService.kt: $lit", src.contains(lit))
        }
    }

    @Test fun `the lock screen version carries the app name only`() {
        assertEquals("HoldFast", publicNotificationTitle("HoldFast"))
        for (count in 1..3) {
            assertFalse(publicNotificationTitle("HoldFast").contains("Savings"))
            assertTrue(notificationTitle("HoldFast", "Savings", count, ::fmt).startsWith(publicNotificationTitle("HoldFast")))
        }
    }

    @Test fun `the notification is private with a public version`() {
        val src = File("src/main/java/app/aroundtheblock/wallet/service/SyncService.kt").readText()
        assertTrue(src.contains("VISIBILITY_PRIVATE"))
        assertTrue(src.contains(".setPublicVersion(publicVersion)"))
        assertTrue(src.contains("publicNotificationTitle("))
    }
}
