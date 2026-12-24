package app.aroundtheblock.wallet.core.digiid

import android.content.SharedPreferences
import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.InMemoryPrefs
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.RecordingPrefs
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.asKeystoreAliases
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.Change
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.HubEnd
import app.aroundtheblock.wallet.core.digiid.CoinomiSignInChange.Result
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity
import app.aroundtheblock.wallet.core.digiscope.HubTokenStore
import app.aroundtheblock.wallet.core.digiscope.ScriptedServer
import app.aroundtheblock.wallet.core.digiscope.ScriptedServer.Answer
import app.aroundtheblock.wallet.core.keyStoreManagerOver
import app.aroundtheblock.wallet.core.keyTestContext
import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.wallets.WalletIdentityStore
import app.aroundtheblock.wallet.core.wallets.WatchedAccount
import app.aroundtheblock.wallet.core.wallets.WatchedAccounts
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * COINOMI-DIGIID-APP U2, the Settings switch "Coinomi-compatible sign-in", run for real: a
 * [WalletManager] over its seed record, the Hub client over this wallet's token stores, a scripted
 * DigiScope server. Only the Market's web session is a stand-in (it is the WebView's; its own
 * routine is the app module's `MarketSessionEndTest`).
 *
 * What it holds: each transition of the toggle table lands as one commit of the pair and the saved
 * root; `watched_accounts` and every other field of the record are byte-identical before and after;
 * this wallet's Hub token is gone and a logout was sent, BEFORE the commit; the Market session is
 * ended exactly when the site-key root changes, BEFORE the commit; another wallet's record and token
 * stores are byte-identical; and a step that fails stops everything after it.
 */
class CoinomiSignInChangeTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun silenceLog() = ScriptedServer.silenceLog()

    @After fun restoreLog() = unmockkStatic(Log::class)

    /** A restore marks its record for PIN setup, in a process-wide holder: not left for the next test class. */
    @After fun forgetRestoreMark() = app.aroundtheblock.wallet.core.security.LostPinMark.clear()

    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val both = WatchedAccount.entries.toSet()
    private val otherId = "0123456789abcdef"
    private val otherStores = listOf("dgb_wallet_seed_$otherId", "dgb_hub_session_$otherId", "dgb_digiscope_$otherId")

    private fun row(root: SiteKeyRoot, scope: DigiScopeIdentityKind, watched: Set<WatchedAccount> = emptySet(), previous: SiteKeyRoot? = null) =
        WalletIdentityProperties(root, scope, watched, previous)

    /** One phone: this wallet (`legacy`) restored with [start], signed in to the Hub, beside another wallet. */
    private inner class Phone(start: WalletIdentityProperties, signedIn: Boolean = true) {
        val events = mutableListOf<String>()
        val prefs = InMemoryPrefsFactory()
        val record = RecordingPrefs(prefs.prefsFor("dgb_wallet_seed"), events)
        var server401 = false
        val server = ScriptedServer { if (server401) Answer(401, "{}") else Answer(200, "{}") }
        var marketAnswer: () -> Boolean = { true }
        var cacheKept = false
        var hubStore: SharedPreferences = prefs.prefsFor(HubTokenStore.SECURE_PREFS_NAME)

        val wm = WalletManager(
            context = keyTestContext(prefs, tmp.newFolder(), record),
            keyStoreManager = keyStoreManagerOver(FakeVault()),
            utxoManager = mockk(relaxed = true),
            dataEraser = mockk(relaxed = true),
            quiesceNative = { },
            createNative = { _, _ -> true },
            recoverNative = { _, _, _, _ -> true },
            seedNative = { m, p -> MessageDigest.getInstance("SHA-512").apply { update(m); p?.let { update(it) } }.digest() },
            rescanNative = { },
            birthHeightNative = { 21_500_000L },
            checkpointTimeNative = { 1_400_000_000L + it },
            releaseDatabaseKey = { true },
            restoreNative = { _, _, _, _ -> true },
            stopSyncNative = { },
            peerCountNative = { 0 },
            loadTxNative = { 0 },
            sleep = { },
            storesLeft = { false },
        )

        val hub by lazy {
            DigiScopeClient(
                server.client(), mockk(relaxed = true), signAsDigiScope = { null },
                tokenStore = HubTokenStore(prefs.prefsFor(HubTokenStore.LEGACY_PREFS_NAME), { hubStore }),
            )
        }

        init {
            assertTrue(wm.recoverWallet(phrase, 1_600_000_000L, null, start))
            // A second wallet on the phone, signed in to the Hub as its own account.
            prefs.prefsFor("dgb_wallet_seed_$otherId").apply {
                seed("seed_record_version", 1)
                seed("digiid_site_key_root", "standard")
                seed("digiid_digiscope_identity", "site")
                seed(WatchedAccounts.KEY, mutableSetOf("coinomi_bip44"))
            }
            prefs.prefsFor("dgb_hub_session_$otherId").seed(HubTokenStore.KEY_JWT, "the-other-wallets-token")
            prefs.prefsFor("dgb_digiscope_$otherId").seed(HubTokenStore.KEY_JWT, "the-other-wallets-old-token")
            if (signedIn) hub.persistToken("this-wallets-token")
            events.clear()
            record.writes.clear()
        }

        /** As the app builds it, with the Market's session a stand-in and [beforeCommit] run just before the write. */
        fun change(beforeCommit: () -> Unit = { }) = CoinomiSignInChange(
            read = wm::identityProperties,
            endHubSession = {
                events += "hub"
                when {
                    !hub.logoutConfirmed(holdLogins = true) -> HubEnd.NOT_ENDED
                    cacheKept -> HubEnd.ENDED_CACHE_KEPT
                    else -> HubEnd.ENDED
                }
            },
            releaseHub = { events += "release"; hub.releaseLogins() },
            endMarketSession = { events += "market"; marketAnswer() },
            commit = { c -> events += "commit"; beforeCommit(); CoinomiSignInChange.committer(wm)(c) },
        )

        fun toggle(on: Boolean): Result = runBlocking { change().run(Change.CoinomiSignIn(on)) }
        fun siteKeys(root: SiteKeyRoot): Result = runBlocking { change().run(Change.SiteKeys(root)) }

        fun properties() = (wm.identityProperties() as WalletIdentityStore.Read.Known).properties
        fun durableRecord(): Map<String, Any?> = HashMap(record.inner.durable)
        fun others(): Map<String, Map<String, Any?>> = otherStores.associateWith { HashMap(prefs.prefsFor(it).durable) }

        /** What this wallet's two Hub stores hold on disk. */
        fun hubTokens(): List<Any?> = listOf(HubTokenStore.SECURE_PREFS_NAME, HubTokenStore.LEGACY_PREFS_NAME)
            .mapNotNull { prefs.prefsFor(it).durable[HubTokenStore.KEY_JWT] }

        /** The tokens sent to the server's logout, once the queued requests were answered. */
        fun logoutsSent(expected: Int): List<String?> {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            fun sent() = server.seen.toList().filter { it.url.encodedPath == "/api/auth/logout" }.map { it.authorization }
            while (sent().size < expected && System.nanoTime() < end) Thread.sleep(5)
            return sent()
        }

        /** The steps in the order they ran: the sign-outs, and the commit as the record's own write. */
        fun order(): List<String> = events.filter { it == "hub" || it == "market" || it == "release" || it.startsWith("write:") }
            .map { if (it.startsWith("write:")) "record written" else it }
    }

    // ── the toggle table, value for value (plan task A1) ───────────────────

    @Test fun `each transition of the table lands, as one commit of the pair and the saved root`() {
        data class Case(val what: String, val from: WalletIdentityProperties, val on: Boolean, val to: WalletIdentityProperties, val rootMoves: Boolean)
        val cases = listOf(
            Case(
                "DIGIBYTE+SHARED, On", row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED), true,
                row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE), true,
            ),
            Case(
                "that, Off", row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE), false,
                row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED), true,
            ),
            Case(
                "restored as Coinomi (none saved), Off", row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, both), false,
                row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED, both), false,
            ),
            Case(
                "STANDARD+SHARED (another wallet), On", row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED, both), true,
                row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, both, previous = SiteKeyRoot.STANDARD), false,
            ),
            Case(
                "that, Off", row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, both, previous = SiteKeyRoot.STANDARD), false,
                row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED, both), false,
            ),
        )
        for (c in cases) {
            val phone = Phone(c.from)
            assertEquals("${c.what}: precondition", c.from, phone.properties())

            assertEquals(c.what, Result.CHANGED, phone.toggle(c.on))

            assertEquals(c.what, c.to, phone.properties())
            assertEquals("${c.what}: what the next process reads", c.to.siteKeyRoot.storedName, phone.durableRecord()["digiid_site_key_root"])
            assertEquals(c.what, c.to.digiScopeIdentity.storedName, phone.durableRecord()["digiid_digiscope_identity"])
            assertEquals(c.what, c.to.previousSiteKeyRoot?.storedName, phone.durableRecord()["digiid_previous_site_key_root"])
            assertEquals("${c.what}: the record was written more than once", 1, phone.record.writes.size)
            val write = phone.record.writes.single()
            assertTrue("${c.what}: the write was unchecked", write.checked && write.landed)
            assertEquals("${c.what}: the write touched a key that is not the toggle's", WalletIdentityStore.KEYS.toSet(), write.keys)
            assertEquals(
                "${c.what}: the Market session is ended exactly when the site-key root moves",
                if (c.rootMoves) listOf("hub", "market", "record written", "hub", "release") else listOf("hub", "record written", "hub", "release"),
                phone.order(),
            )
        }
    }

    @Test fun `a wallet from before the properties existed reads as off and can be turned on`() {
        val phone = Phone(row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED))
        // A 4.1.4 / 4.1.5 record: none of the keys.
        (WalletIdentityStore.KEYS + WatchedAccounts.KEY).forEach { phone.record.inner.edit().remove(it).commit() }
        phone.record.writes.clear(); phone.events.clear()
        assertFalse(phone.properties().coinomiSignIn)

        assertEquals(Result.CHANGED, phone.toggle(true))

        assertEquals(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE), phone.properties())
    }

    // ── what the toggle must not touch ─────────────────────────────────────

    /**
     * Red arm (plan task A1, last row of the table): a toggle that clears `watched_accounts`. Seen
     * red with `WalletIdentityStore.stage` also removing `WatchedAccounts.KEY`.
     */
    @Test fun `watched_accounts and every other field of the record are byte-identical before and after`() {
        for (start in listOf(WalletIdentityProperties.forRestored(PhraseSource.COINOMI), WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET))) {
            val phone = Phone(start)
            val before = phone.durableRecord().filterKeys { it !in WalletIdentityStore.KEYS }
            assertEquals("precondition: the account trees are stored", mutableSetOf("coinomi_bip44", "coinomi_bip49"), before[WatchedAccounts.KEY])

            for (on in listOf(!start.coinomiSignIn, start.coinomiSignIn, !start.coinomiSignIn)) {
                assertEquals(Result.CHANGED, phone.toggle(on))
                assertEquals("on=$on", before, phone.durableRecord().filterKeys { it !in WalletIdentityStore.KEYS })
                assertEquals("on=$on", both, phone.properties().watchedAccounts)
            }
        }
    }

    @Test fun `another wallet's record and token stores are byte-identical`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val before = phone.others()
        assertTrue("precondition: the other wallet holds something in each store", before.values.none { it.isEmpty() })

        assertEquals(Result.CHANGED, phone.toggle(true))
        assertEquals(Result.CHANGED, phone.toggle(false))

        assertEquals(before, phone.others())
        assertEquals(listOf("this-wallets-token"), phone.logoutsSent(1).map { it?.removePrefix("Bearer ") })
    }

    // ── the Hub session ────────────────────────────────────────────────────

    @Test fun `this wallet's token is gone, read back, and a logout was sent, before the commit`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        assertEquals("precondition", listOf("this-wallets-token"), phone.hubTokens())

        assertEquals(Result.CHANGED, phone.toggle(true))

        assertTrue("a token is still on the phone: ${phone.hubTokens()}", phone.hubTokens().isEmpty())
        assertFalse(phone.hub.isLoggedIn())
        assertNull(phone.hub.getToken())
        assertEquals(listOf("Bearer this-wallets-token"), phone.logoutsSent(1))
        assertEquals("hub", phone.order().first())
        assertTrue("the record was written before the Hub session was ended", phone.order().indexOf("record written") > phone.order().indexOf("hub"))
    }

    @Test fun `a stored token the running client does not hold is erased and revoked too`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST), signedIn = false)
        // The client was built before the token appeared, so it holds none in memory.
        assertFalse(phone.hub.isLoggedIn())
        phone.prefs.prefsFor(HubTokenStore.SECURE_PREFS_NAME).seed(HubTokenStore.KEY_JWT, "a-token-this-client-never-loaded")

        assertEquals(Result.CHANGED, phone.toggle(true))

        assertTrue(phone.hubTokens().isEmpty())
        assertEquals(listOf("Bearer a-token-this-client-never-loaded"), phone.logoutsSent(1))
    }

    @Test fun `a token erase that does not land changes no setting and ends nothing else`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val before = phone.durableRecord()
        phone.prefs.refuseWritesTo(HubTokenStore.SECURE_PREFS_NAME)

        assertEquals(Result.HUB_NOT_ENDED, phone.toggle(true))

        assertEquals("the setting moved while the old account's token is still on the phone", before, phone.durableRecord())
        assertEquals(WalletIdentityProperties.UPGRADE_ROW, phone.properties())
        assertEquals("a step ran after the Hub session could not be ended", listOf("hub", "release"), phone.order())
        assertEquals("the token the erase could not remove", listOf("this-wallets-token"), phone.hubTokens())
        // The server was still told: the session is ended there whatever the phone's store did.
        assertEquals(listOf("Bearer this-wallets-token"), phone.logoutsSent(1))
        assertFalse("the running client still holds the token", phone.hub.isLoggedIn())
    }

    /**
     * Review round 1, reproduced: the failed erase left the removal in the store's in-memory view, so
     * the retry saw no token, wrote nothing, reported "ended", and the commit landed beside the old
     * account's token still in the file, with no second logout sent. Both variants: the store still
     * refusing writes at the retry, and taking them again.
     */
    @Test fun `try again after a failed token erase never changes the setting beside the old token`() {
        for (writesBackAtRetry in listOf(false, true)) {
            val what = "writes ${if (writesBackAtRetry) "taken again" else "still refused"} at the retry"
            val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
            val before = phone.durableRecord()
            val sealed = phone.prefs.prefsFor(HubTokenStore.SECURE_PREFS_NAME)
            sealed.refuseWrites = true
            assertEquals(what, Result.HUB_NOT_ENDED, phone.toggle(true))
            assertEquals("$what: the process reads the token as gone while the file holds it", "this-wallets-token", sealed.getString(HubTokenStore.KEY_JWT, null))

            sealed.refuseWrites = !writesBackAtRetry
            val second = phone.toggle(true)

            if (writesBackAtRetry) {
                assertEquals(what, Result.CHANGED, second)
                assertTrue("$what: the old account's token is still in the file: ${phone.hubTokens()}", phone.hubTokens().isEmpty())
                assertEquals("$what: the retry sent no logout", List(2) { "Bearer this-wallets-token" }, phone.logoutsSent(2))
            } else {
                assertEquals(what, Result.HUB_NOT_ENDED, second)
                assertEquals("$what: the setting moved beside the old account's token", before, phone.durableRecord())
                assertEquals(what, WalletIdentityProperties.UPGRADE_ROW, phone.properties())
                assertEquals(what, listOf("this-wallets-token"), phone.hubTokens())
                assertEquals("$what: the retry sent no logout", List(2) { "Bearer this-wallets-token" }, phone.logoutsSent(2))
            }
        }
    }

    @Test fun `a failed erase stays owed even when the store then reads as empty`() {
        // Belt and braces: the put-back of the in-memory view is itself broken here (the store shows
        // no token after the failed erase), and the erase is still not taken for done.
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val sealed = phone.prefs.prefsFor(HubTokenStore.SECURE_PREFS_NAME)
        sealed.refuseWrites = true
        assertEquals(Result.HUB_NOT_ENDED, phone.toggle(true))
        // The view loses the token whatever was put back.
        sealed.edit().remove(HubTokenStore.KEY_JWT).commit()
        assertFalse(sealed.contains(HubTokenStore.KEY_JWT))

        assertEquals("an erase that never landed was taken for done", Result.HUB_NOT_ENDED, phone.toggle(true))
        assertEquals(listOf("this-wallets-token"), phone.hubTokens())
        assertEquals("the token for the server logout was lost with the view", List(2) { "Bearer this-wallets-token" }, phone.logoutsSent(2))
    }

    /**
     * Review round 2, reproduced: the removal can be left in the store's in-memory view, with the token
     * still in the file, by paths that record nothing: the ordinary logout, a 401, another instance of
     * the store (the wipe builds its own). The erase before a change must not take that view's word.
     */
    @Test fun `a token another path left in the file is erased, or the change stops, whatever the view shows`() {
        val leftBy = mapOf<String, (Phone) -> Unit>(
            "H1 the ordinary logout" to { p -> p.hub.logout() },
            "H2 a failed erase by a second instance of the store" to { p ->
                assertFalse(HubTokenStore(p.prefs.prefsFor(HubTokenStore.LEGACY_PREFS_NAME), { p.hubStore }).clearConfirmed())
            },
            "a 401 from the server" to { p -> p.server401 = true; runBlocking { p.hub.getProfile() }; p.server401 = false },
        )
        for ((what, leave) in leftBy) for (writesBack in listOf(true, false)) {
            val case = "$what, writes ${if (writesBack) "taken again" else "still refused (H1b)"} at the toggle"
            val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
            val before = phone.durableRecord()
            val sealed = phone.prefs.prefsFor(HubTokenStore.SECURE_PREFS_NAME)
            sealed.refuseWrites = true
            leave(phone)
            assertFalse("$case: precondition, the view shows no token", sealed.contains(HubTokenStore.KEY_JWT))
            assertEquals("$case: precondition, the file holds it", listOf<Any?>("this-wallets-token"), phone.hubTokens())
            sealed.refuseWrites = !writesBack
            // The ordinary logout told the server once already; the other two paths did not.
            val toldBefore = phone.logoutsSent(if (what.startsWith("H1")) 1 else 0).size

            val result = phone.toggle(true)

            if (writesBack) {
                assertEquals(case, Result.CHANGED, result)
                assertTrue("$case: the old account's token is still in the file: ${phone.hubTokens()}", phone.hubTokens().isEmpty())
                assertTrue("$case: something of the erase was left in the store: ${sealed.durable.keys}", sealed.durable.isEmpty())
            } else {
                assertEquals(case, Result.HUB_NOT_ENDED, result)
                assertEquals("$case: the setting moved beside the old account's token", before, phone.durableRecord())
            }
            assertEquals(
                "$case: the server was not told at the toggle, of a token only the file still held",
                List(toldBefore + 1) { "Bearer this-wallets-token" }, phone.logoutsSent(toldBefore + 1),
            )
        }
    }

    @Test fun `a token store that throws is not taken for erased`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val change = CoinomiSignInChange(
            read = phone.wm::identityProperties,
            endHubSession = { throw IllegalStateException("store gone") },
            releaseHub = { phone.events += "release" },
            endMarketSession = { phone.events += "market"; true },
            commit = { c -> phone.events += "commit"; CoinomiSignInChange.committer(phone.wm)(c) },
        )
        assertEquals(Result.HUB_NOT_ENDED, runBlocking { change.run(Change.CoinomiSignIn(true)) })
        assertEquals(listOf("release"), phone.events)
        assertEquals(WalletIdentityProperties.UPGRADE_ROW, phone.properties())
    }

    @Test fun `a login that was under way when the wallet was signed out does not put a session back`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        lateinit var hub: DigiScopeClient
        val tokens = HubTokenStore(phone.prefs.prefsFor("late_plain"), { phone.prefs.prefsFor("late_sealed") })
        val server = ScriptedServer { request ->
            when (request.url.encodedPath) {
                ScriptedServer.CHALLENGE_PATH -> Answer(200, """{"uri":"${ScriptedServer.DIGISCOPE_CHALLENGE}"}""")
                // The toggle's sign-out lands while the old identity's login is at the server.
                ScriptedServer.CALLBACK_PATH -> { assertTrue(hub.logoutConfirmed()); Answer(200, """{"sessionToken":"the-old-accounts-session"}""") }
                else -> Answer(200, "{}")
            }
        }
        hub = DigiScopeClient(server.client(), mockk(relaxed = true), signAsDigiScope = { "Dold|c2ln" }, tokenStore = tokens)

        assertFalse("the login reported a session", runBlocking { hub.quickLogin() })

        assertFalse(hub.isLoggedIn())
        assertNull("the old account's session was stored after the sign-out", tokens.stored())
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        fun revoked() = server.seen.toList().filter { it.url.encodedPath == "/api/auth/logout" }.map { it.authorization }
        while (revoked().isEmpty() && System.nanoTime() < end) Thread.sleep(5)
        assertEquals("the session the server made is ended there", listOf("Bearer the-old-accounts-session"), revoked())
    }

    /**
     * Review round 1, item 3. A login signed with the old key that finishes after the first sign-out
     * and before the commit: its token must never reach the store, not even until a later sign-out
     * removes it (a process that died in between would keep it beside the new setting).
     */
    @Test fun `a login that finishes between the sign-out and the commit stores nothing and is revoked`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val server = ScriptedServer { request ->
            when (request.url.encodedPath) {
                ScriptedServer.CHALLENGE_PATH -> Answer(200, """{"uri":"${ScriptedServer.DIGISCOPE_CHALLENGE}"}""")
                ScriptedServer.CALLBACK_PATH -> Answer(200, """{"sessionToken":"the-old-accounts-session"}""")
                else -> Answer(200, "{}")
            }
        }
        val prefs = phone.prefs
        val hub = DigiScopeClient(
            server.client(), mockk(relaxed = true), signAsDigiScope = { "Dold|c2ln" },
            tokenStore = HubTokenStore(prefs.prefsFor("window_plain"), { prefs.prefsFor("window_sealed") }),
        )
        hub.persistToken("this-wallets-token")
        fun onPhone() = listOf("window_plain", "window_sealed").mapNotNull { prefs.prefsFor(it).durable[HubTokenStore.KEY_JWT] }
        val atCommit = mutableListOf<Any?>()
        val loggedIn = mutableListOf<Boolean>()
        val change = CoinomiSignInChange(
            read = phone.wm::identityProperties,
            endHubSession = { if (hub.logoutConfirmed(holdLogins = true)) HubEnd.ENDED else HubEnd.NOT_ENDED },
            releaseHub = { hub.releaseLogins() },
            endMarketSession = { true },
            commit = { c ->
                // The whole login runs here: started after the sign-out, signed with the old key.
                loggedIn += runBlocking { hub.quickLogin() }
                atCommit.addAll(onPhone())
                loggedIn += hub.isLoggedIn()
                CoinomiSignInChange.committer(phone.wm)(c)
            },
        )

        assertEquals(Result.CHANGED, runBlocking { change.run(Change.CoinomiSignIn(true)) })

        assertEquals("the old account's session was on the phone when the setting was written", emptyList<Any?>(), atCommit)
        assertEquals("the login reported a session", listOf(false, false), loggedIn)
        assertTrue(onPhone().isEmpty())
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        fun revoked() = server.seen.toList().filter { it.url.encodedPath == "/api/auth/logout" }.map { it.authorization }
        while (revoked().size < 2 && System.nanoTime() < end) Thread.sleep(5)
        // Both sessions are revoked. The two logouts go out on their own threads, so their order is not fixed.
        assertEquals(listOf("Bearer the-old-accounts-session", "Bearer this-wallets-token"), revoked().sortedBy { it })

        // The hold is lifted afterwards: the next login, signed with the new key, is kept.
        assertTrue(runBlocking { hub.quickLogin() })
        assertEquals(listOf<Any?>("the-old-accounts-session"), onPhone())
    }

    @Test fun `the hold on logins is lifted when the change stops, too`() {
        for (stopAt in listOf("hub", "market", "commit")) {
            val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
            when (stopAt) {
                "hub" -> phone.prefs.refuseWritesTo(HubTokenStore.SECURE_PREFS_NAME)
                "market" -> phone.marketAnswer = { false }
                else -> phone.record.inner.refuseWrites = true
            }
            assertNotEquals(stopAt, Result.CHANGED, phone.toggle(true))
            assertEquals("$stopAt: the hold was not lifted exactly once, last", listOf("release"), phone.order().filter { it == "release" })
            assertEquals(stopAt, "release", phone.order().last())
        }
    }

    /** The ordinary sign-out: a login that was under way does not undo it either (the plain `logout()` counts too). */
    @Test fun `a login under way at an ordinary logout does not put the session back`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        lateinit var hub: DigiScopeClient
        val tokens = HubTokenStore(phone.prefs.prefsFor("plain_plain"), { phone.prefs.prefsFor("plain_sealed") })
        val server = ScriptedServer { request ->
            when (request.url.encodedPath) {
                ScriptedServer.CHALLENGE_PATH -> Answer(200, """{"uri":"${ScriptedServer.DIGISCOPE_CHALLENGE}"}""")
                ScriptedServer.CALLBACK_PATH -> { hub.logout(); Answer(200, """{"sessionToken":"a-session-after-logout"}""") }
                else -> Answer(200, "{}")
            }
        }
        hub = DigiScopeClient(server.client(), mockk(relaxed = true), signAsDigiScope = { "Dme|c2ln" }, tokenStore = tokens)

        assertFalse(runBlocking { hub.quickLogin() })
        assertFalse(hub.isLoggedIn())
        assertNull(tokens.stored())
    }

    // ── the Market session ─────────────────────────────────────────────────

    @Test fun `a Market session that cannot be cleared or checked stops the change, nothing committed`() {
        for (failure in listOf<() -> Boolean>({ false }, { throw IllegalStateException("no WebView") })) {
            val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
            val before = phone.durableRecord()
            phone.marketAnswer = failure

            assertEquals(Result.MARKET_NOT_ENDED, phone.toggle(true))

            assertEquals(before, phone.durableRecord())
            assertEquals(listOf("hub", "market", "release"), phone.order())
            assertTrue("the Hub session is ended all the same", phone.hubTokens().isEmpty())
        }
    }

    @Test fun `a change that keeps the root does not touch the Market session`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET))
        phone.marketAnswer = { throw AssertionError("the Market session was ended for a change that keeps the site keys") }
        assertEquals(Result.CHANGED, phone.toggle(true))
        assertEquals(Result.CHANGED, phone.toggle(false))
    }

    // ── the commit ─────────────────────────────────────────────────────────

    @Test fun `a commit that does not land leaves the setting as it was, in the file and in the process`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val before = phone.durableRecord()
        phone.record.inner.refuseWrites = true

        assertEquals("the Market was signed out too, and the result says so", Result.NOT_COMMITTED_MARKET_ENDED, phone.toggle(true))

        assertEquals("a sign-out ran after a commit that did not land", listOf("hub", "market", "release"), phone.order().filter { it != "record written" })
        assertEquals(before, phone.durableRecord())
        assertEquals("the process reads a setting the file never took", WalletIdentityProperties.UPGRADE_ROW, phone.properties())
        assertTrue("the user is signed out of the Hub", phone.hubTokens().isEmpty())

        // A change that keeps the root never touched the Market, and its result says that instead.
        val other = Phone(WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET))
        other.record.inner.refuseWrites = true
        assertEquals(Result.NOT_COMMITTED, other.toggle(true))
        assertFalse("market" in other.order())
    }

    // ── refused before anything is touched ─────────────────────────────────

    @Test fun `a property that cannot be read is not overwritten, and nothing is signed out`() {
        for ((key, value) in listOf<Pair<String, Any>>(
            "digiid_site_key_root" to "a_later_root",
            "digiid_digiscope_identity" to 7,
            "digiid_previous_site_key_root" to "a_later_root",
            WatchedAccounts.KEY to mutableSetOf("a_later_account"),
        )) {
            val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.COINOMI))
            phone.record.inner.seed(key, value)
            val before = phone.durableRecord()

            for (on in listOf(true, false)) assertEquals("$key on=$on", Result.UNREADABLE, phone.toggle(on))
            for (root in SiteKeyRoot.entries) assertEquals("$key $root", Result.UNREADABLE, phone.siteKeys(root))

            assertEquals(key, before, phone.durableRecord())
            assertEquals(key, emptyList<String>(), phone.events)
            assertEquals(key, listOf("this-wallets-token"), phone.hubTokens())
        }
    }

    @Test fun `asking for what is already set signs nobody out and writes nothing`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.COINOMI))
        assertEquals(Result.ALREADY, phone.toggle(true))
        val off = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        assertEquals(Result.ALREADY, off.toggle(false))
        for (p in listOf(phone, off)) {
            assertEquals(emptyList<String>(), p.events)
            assertEquals(listOf("this-wallets-token"), p.hubTokens())
        }
    }

    // ── no restart ─────────────────────────────────────────────────────────

    @Test fun `the next address and signature use the new properties, with no restart`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val natives = FakeDigiIdNatives()
        // As the app builds it: the signer reads the wallet's record on every call.
        val signer = DigiIdSigner({ WalletIdentityStore.readSignIn(phone.record) }, natives)
        val site = DigiIdRequest.parse("digiid://example.com/callback?x=0011223344556677")!!
        val scope = DigiIdRequest.parse(ScriptedServer.DIGISCOPE_CHALLENGE)!!
        val identity = DigiScopeIdentity(signer)

        val before = listOf(signer.addressFor(site), signer.addressFor(scope), identity.address())
        assertEquals(FakeDigiIdNatives.SHARED_ADDRESS, before[1])
        assertEquals(Result.CHANGED, phone.toggle(true))
        val after = listOf(signer.addressFor(site), signer.addressFor(scope), identity.address())

        for (i in before.indices) assertNotEquals("address $i did not move", before[i], after[i])
        assertEquals("a QR login to DigiScope and the Hub are one account", after[1], after[2])
        val signed = signer.signRequest(site) as DigiIdSigner.Signed.Answer
        assertEquals("the signature is the address the screen showed", after[0], signed.address)
        assertEquals(
            "the bridge was not given the new root",
            DigiIdWire.SCOPE_SITE to DigiIdWire.ROOT_STANDARD,
            natives.signCalls.last().let { it.scope to it.root },
        )

        assertEquals(Result.CHANGED, phone.toggle(false))
        assertEquals(before, listOf(signer.addressFor(site), signer.addressFor(scope), identity.address()))
    }

    @Test fun `whether the root moves is the table's answer`() {
        val on = Change.CoinomiSignIn(true)
        val off = Change.CoinomiSignIn(false)
        assertTrue(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED), on))
        assertTrue(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE), off))
        assertFalse(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE), off))
        assertFalse(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED), on))
        assertFalse(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.STANDARD), off))
        assertTrue(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED), Change.SiteKeys(SiteKeyRoot.DIGIBYTE)))
        assertFalse(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED), Change.SiteKeys(SiteKeyRoot.STANDARD)))
        assertFalse("a refused change moves nothing", CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE), Change.SiteKeys(SiteKeyRoot.DIGIBYTE)))
    }

    // ── the row "Site sign-in keys" (the plan's question 5) ────────────────

    @Test fun `the row moves the site keys alone, as one commit, after the Market sign-out and with the Hub untouched`() {
        data class Case(val what: String, val from: WalletIdentityProperties, val to: SiteKeyRoot, val after: WalletIdentityProperties)
        val cases = listOf(
            Case(
                "restored as Another wallet, back to the app's keys", WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET),
                SiteKeyRoot.DIGIBYTE, row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED, both),
            ),
            Case(
                "created here, to the standard keys", WalletIdentityProperties.forCreated(),
                SiteKeyRoot.STANDARD, row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED),
            ),
            Case(
                "a stray saved root is dropped", row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED, previous = SiteKeyRoot.DIGIBYTE),
                SiteKeyRoot.DIGIBYTE, row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED),
            ),
        )
        for (c in cases) {
            val phone = Phone(c.from)
            val others = phone.durableRecord().filterKeys { it !in WalletIdentityStore.KEYS }

            assertEquals(c.what, Result.CHANGED, phone.siteKeys(c.to))

            assertEquals(c.what, c.after, phone.properties())
            assertEquals("${c.what}: DigiScope's identity moved", "shared", phone.durableRecord()["digiid_digiscope_identity"])
            assertFalse("${c.what}: a previous root was saved", phone.durableRecord().containsKey("digiid_previous_site_key_root"))
            assertEquals("${c.what}: another field of the record changed", others, phone.durableRecord().filterKeys { it !in WalletIdentityStore.KEYS })
            assertEquals("${c.what}: the record was written more than once", 1, phone.record.writes.size)
            assertEquals(c.what, WalletIdentityStore.KEYS.toSet(), phone.record.writes.single().keys)
            assertEquals("${c.what}: the Market session ends before the write, and the Hub is not touched", listOf("market", "record written"), phone.order())
            assertEquals("${c.what}: the Hub session was ended for a change that keeps the DigiScope account", listOf("this-wallets-token"), phone.hubTokens())
            assertTrue(c.what, phone.hub.isLoggedIn())
            assertEquals("${c.what}: a logout was sent", emptyList<String?>(), phone.server.seen.toList().filter { it.url.encodedPath == "/api/auth/logout" }.map { it.authorization })
        }
    }

    @Test fun `the row is refused while Coinomi-compatible sign-in is on, and nothing is touched`() {
        for (start in listOf(
            WalletIdentityProperties.forRestored(PhraseSource.COINOMI),
            row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE),
            row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, both, previous = SiteKeyRoot.STANDARD),
            // No path makes this pair; if a record holds it, the row still does not make a second odd one.
            row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SITE),
        )) {
            val phone = Phone(start)
            val before = phone.durableRecord()
            for (root in SiteKeyRoot.entries) assertEquals("$start to $root", Result.NOT_ALLOWED, phone.siteKeys(root))
            assertEquals(before, phone.durableRecord())
            assertEquals(emptyList<String>(), phone.events)
            assertEquals(listOf("this-wallets-token"), phone.hubTokens())
            assertFalse("the writer itself took it", phone.wm.setSiteKeyRoot(SiteKeyRoot.DIGIBYTE))
            assertEquals(before, phone.durableRecord())
        }
    }

    @Test fun `the row asked for the keys already in use does nothing`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET))
        assertEquals(Result.ALREADY, phone.siteKeys(SiteKeyRoot.STANDARD))
        assertEquals(emptyList<String>(), phone.events)
    }

    @Test fun `the row fails closed at its two steps, and a Hub store that cannot be written does not stop it`() {
        val start = WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET)
        Phone(start).let { p ->
            // The row has nothing to do with the Hub: its store's trouble is not the row's.
            p.prefs.refuseWritesTo(HubTokenStore.SECURE_PREFS_NAME)
            assertEquals(Result.CHANGED, p.siteKeys(SiteKeyRoot.DIGIBYTE))
            assertEquals(listOf("market", "record written"), p.order())
        }
        Phone(start).let { p ->
            p.marketAnswer = { false }
            assertEquals(Result.MARKET_NOT_ENDED_HUB_UNTOUCHED, p.siteKeys(SiteKeyRoot.DIGIBYTE)); assertEquals(start, p.properties())
            assertEquals(listOf("market"), p.order())
        }
        Phone(start).let { p ->
            p.record.inner.refuseWrites = true
            val before = p.durableRecord()
            assertEquals(Result.NOT_COMMITTED_ONLY_MARKET_ENDED, p.siteKeys(SiteKeyRoot.DIGIBYTE)); assertEquals(before, p.durableRecord())
            assertEquals(listOf("this-wallets-token"), p.hubTokens())
        }
    }

    /** Nothing makes this pair. If a record holds it, DigiScope's per-site key moves with the root, so the Hub session ends too. */
    @Test fun `a per-site DigiScope identity under the app's keys ends the Hub session when the switch moves the root`() {
        val phone = Phone(row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SITE))
        assertEquals(Result.CHANGED, phone.toggle(true))
        assertEquals(listOf("hub", "market", "record written", "hub", "release"), phone.order())
        assertTrue(phone.hubTokens().isEmpty())
    }

    @Test fun `cached chat messages that cannot be deleted stop the change, signed out of the Hub`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val before = phone.durableRecord()
        phone.cacheKept = true
        assertEquals(Result.HUB_CACHE_NOT_CLEARED, phone.toggle(true))
        assertEquals(before, phone.durableRecord())
        assertEquals(listOf("hub", "release"), phone.order())
        assertTrue("the result says signed out, and the token is still there", phone.hubTokens().isEmpty())
    }

    /** Review round 2, item 5: the release ends logins that started under the hold, signed with the old key. */
    @Test fun `a login that starts during the hold and finishes after the release stores nothing and is revoked`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        lateinit var hub: DigiScopeClient
        val tokens = HubTokenStore(phone.prefs.prefsFor("release_plain"), { phone.prefs.prefsFor("release_sealed") })
        val server = ScriptedServer { request ->
            when (request.url.encodedPath) {
                ScriptedServer.CHALLENGE_PATH -> Answer(200, """{"uri":"${ScriptedServer.DIGISCOPE_CHALLENGE}"}""")
                // The change finishes, and lifts the hold, while this login is at the server.
                ScriptedServer.CALLBACK_PATH -> { hub.releaseLogins(); Answer(200, """{"sessionToken":"a-session-signed-under-the-hold"}""") }
                else -> Answer(200, "{}")
            }
        }
        hub = DigiScopeClient(server.client(), mockk(relaxed = true), signAsDigiScope = { "Dold|c2ln" }, tokenStore = tokens)
        assertTrue(hub.logoutConfirmed(holdLogins = true))

        assertFalse("the login reported a session", runBlocking { hub.quickLogin() })

        assertNull("a session signed under the hold was stored after the release", tokens.stored())
        assertFalse(hub.isLoggedIn())
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        fun revoked() = server.seen.toList().filter { it.url.encodedPath == "/api/auth/logout" }.map { it.authorization }
        while (revoked().isEmpty() && System.nanoTime() < end) Thread.sleep(5)
        assertEquals(listOf("Bearer a-session-signed-under-the-hold"), revoked())
    }

    // ── the erase over a store that behaves as the platform's does ─────────

    /**
     * A store as the platform's is documented to work, which the suite's usual fake is not: a commit
     * that changes nothing in the in-memory map writes NOTHING and answers true, and a commit that
     * changes something writes the WHOLE map. Not the real `SharedPreferences` (the repo has no
     * Robolectric and no instrumented harness): a model of the one property the erase must not
     * depend on.
     */
    private class WholeFilePrefs : SharedPreferences {
        val memory = LinkedHashMap<String, Any?>()
        var file: Map<String, Any?> = emptyMap()
        var refuseWrites = false
        /** Refuses the write of a map this says yes to (given the map as it would be written). */
        var refuseIf: (Map<String, Any?>) -> Boolean = { false }
        var writes = 0
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(memory)
        override fun getString(key: String?, defValue: String?) = memory[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = defValue
        override fun getLong(key: String?, defValue: Long) = defValue
        override fun getFloat(key: String?, defValue: Float) = defValue
        override fun getBoolean(key: String?, defValue: Boolean) = defValue
        override fun contains(key: String?) = memory.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val ops = mutableListOf<(MutableMap<String, Any?>) -> Unit>()
            override fun putString(key: String, value: String?) = apply { ops += { it[key] = value } }
            override fun remove(key: String) = apply { ops += { it.remove(key) } }
            override fun clear() = apply { ops += { it.clear() } }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { ops += { it[key] = values } }
            override fun putInt(key: String, value: Int) = apply { ops += { it[key] = value } }
            override fun putLong(key: String, value: Long) = apply { ops += { it[key] = value } }
            override fun putFloat(key: String, value: Float) = apply { ops += { it[key] = value } }
            override fun putBoolean(key: String, value: Boolean) = apply { ops += { it[key] = value } }
            override fun commit(): Boolean {
                val before = HashMap(memory)
                ops.forEach { it(memory) }
                if (memory == before) return true      // nothing changed: nothing is written
                if (refuseWrites || refuseIf(memory)) return false
                file = HashMap(memory); writes++
                return true
            }
            override fun apply() { commit() }
        }
    }

    @Test fun `the erase rewrites a file that kept a token the view had lost, and leaves nothing behind`() {
        for (store in listOf("sealed", "plain")) {
            val sealed = WholeFilePrefs(); val plain = WholeFilePrefs()
            val holder = if (store == "sealed") sealed else plain
            // A removal whose write did not land: gone from the view, still in the file.
            holder.file = mapOf(HubTokenStore.KEY_JWT to "the-old-accounts-token")
            val tokens = HubTokenStore(plain, { sealed })
            assertNull("precondition: the view shows no token", tokens.stored())
            // What a bare removal does on such a store: answers true and writes nothing.
            assertTrue(holder.edit().remove(HubTokenStore.KEY_JWT).commit())
            assertEquals("precondition", 0, holder.writes)

            assertTrue(store, tokens.eraseLanded())

            assertEquals("$store: the file still holds the token", emptyMap<String, Any?>(), holder.file)
            assertTrue("$store: the file was not written", holder.writes > 0)
            assertTrue(store, holder.memory.isEmpty())

            holder.file = mapOf(HubTokenStore.KEY_JWT to "the-old-accounts-token")
            holder.refuseWrites = true
            assertFalse("$store: an erase whose writes are refused was taken for done", tokens.eraseLanded())
            assertTrue("$store: a refused erase left its mark in the view", holder.memory.isEmpty())
        }
    }

    /**
     * Review round 3, 3a. A store that refuses every write fails the removal too, so it cannot show
     * that the MARK's own result counts. Here only the mark's write is refused.
     */
    @Test fun `an erase whose mark did not land is not taken for done, and leaves no mark in the view`() {
        for (store in listOf("sealed", "plain")) {
            val sealed = WholeFilePrefs(); val plain = WholeFilePrefs()
            val holder = if (store == "sealed") sealed else plain
            holder.file = mapOf(HubTokenStore.KEY_JWT to "the-old-accounts-token")
            holder.refuseIf = { HubTokenStore.KEY_ERASE_MARK in it }

            assertFalse("$store: the mark was never written, and the erase answered done", HubTokenStore(plain, { sealed }).eraseLanded())

            assertFalse("$store: the mark was left in the view", holder.memory.containsKey(HubTokenStore.KEY_ERASE_MARK))
        }
    }

    /**
     * Review round 3, item 1. The mark's write lands and the removal does not: the file holds the
     * token AND the mark. A wipe then erases through `clearConfirmed()`, which knew only the token:
     * it answered true and left a file holding one random value after a wipe that reports clean.
     */
    @Test fun `a mark a failed erase left in the files is gone after the wipe's erase, and so is the plain file`() {
        // The state itself, made by the erase: the mark's write lands, and no write after it does
        // (not the removal, and not the put-back of the token into the view).
        var writesLeft = 1
        val made = WholeFilePrefs().apply {
            memory[HubTokenStore.KEY_JWT] = "this-wallets-token"; file = HashMap(memory)
            refuseIf = { writesLeft-- <= 0 }
        }
        assertFalse(HubTokenStore(WholeFilePrefs(), { made }).eraseLanded())
        assertEquals("precondition: a failed erase leaves the token and the mark in the file", setOf(HubTokenStore.KEY_JWT, HubTokenStore.KEY_ERASE_MARK), made.file.keys)

        // That state on a real directory, and the wipe's own Hub step over it.
        val (ctx, files) = app.aroundtheblock.wallet.core.filePrefsContext(tmp.newFolder())
        val names = listOf(HubTokenStore.LEGACY_PREFS_NAME, HubTokenStore.SECURE_PREFS_NAME)
        for (name in names) files.prefsFor(name).apply {
            seed(HubTokenStore.KEY_JWT, "this-wallets-token"); seed(HubTokenStore.KEY_ERASE_MARK, "a-random-value")
        }
        val eraser = app.aroundtheblock.wallet.core.AndroidWalletDataEraser(ctx, FakeVault().asKeystoreAliases()) {
            HubTokenStore(ctx, app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)) { name -> ctx.getSharedPreferences(name, 0) }
        }

        assertTrue("the wipe's Hub step did not verify", eraser.eraseHubSession())

        for (name in names) assertTrue("$name still holds ${files.prefsFor(name).all.keys}", files.prefsFor(name).all.isEmpty())
        assertFalse("the plain store's file is still on the device: ${files.files()}", "${HubTokenStore.LEGACY_PREFS_NAME}.xml" in files.files())

        // Only the mark (an erase whose removal of the token had landed earlier): it goes as well.
        files.prefsFor(HubTokenStore.LEGACY_PREFS_NAME).seed(HubTokenStore.KEY_ERASE_MARK, "another-random-value")
        HubTokenStore(ctx, app.aroundtheblock.wallet.core.wallets.WalletScope.legacy(false)) { name -> ctx.getSharedPreferences(name, 0) }.clear()
        assertTrue(files.prefsFor(HubTokenStore.LEGACY_PREFS_NAME).all.isEmpty())
    }

    // ── a token an unchecked sign-out forgot is not kept longer than it is needed (round 3, item 2) ──

    @Test fun `an ordinary logout whose erase landed keeps no token in memory, and a later sign-out sends nothing`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        phone.hub.logout()
        assertEquals(listOf("Bearer this-wallets-token"), phone.logoutsSent(1))
        assertFalse("the token is still held after its erase landed and its logout was sent", phone.hub.forgottenTokenHeld())

        assertTrue(phone.hub.logoutConfirmed())
        Thread.sleep(150)
        assertEquals("a second logout was sent for a session already ended", 1, phone.logoutsSent(1).size)
    }

    @Test fun `a 401 whose erase landed keeps no token in memory either`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        phone.server401 = true
        runBlocking { phone.hub.getProfile() }
        assertFalse(phone.hub.isLoggedIn())
        assertFalse(phone.hub.forgottenTokenHeld())
    }

    @Test fun `a logout or a 401 whose erase did not land keeps the token until a confirmed erase lands`() {
        for (path in listOf("logout", "401")) {
            val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
            val sealed = phone.prefs.prefsFor(HubTokenStore.SECURE_PREFS_NAME)
            sealed.refuseWrites = true
            if (path == "logout") phone.hub.logout() else { phone.server401 = true; runBlocking { phone.hub.getProfile() }; phone.server401 = false }
            assertTrue("$path: the token the file still holds cannot be named to the server any more", phone.hub.forgottenTokenHeld())

            assertFalse("$path: writes still refused", phone.hub.logoutConfirmed())
            assertTrue("$path: dropped though the erase has not landed", phone.hub.forgottenTokenHeld())

            sealed.refuseWrites = false
            assertTrue(path, phone.hub.logoutConfirmed())
            assertFalse("$path: kept after the confirmed erase landed", phone.hub.forgottenTokenHeld())
        }
    }

    @Test fun `the erase makes no file for a store that has none and holds nothing`() {
        val sealed = WholeFilePrefs(); val plain = WholeFilePrefs()
        var sealedOpened = 0
        val tokens = HubTokenStore(plain, { sealedOpened++; sealed }, secureOnDisk = { false }, legacyOnDisk = { false })
        assertTrue(tokens.eraseLanded())
        assertEquals("the encrypted store was opened, which makes its file", 0, sealedOpened)
        assertEquals(0, plain.writes + sealed.writes)
        // A token in the view with no file yet (a write still pending) is erased all the same.
        plain.memory[HubTokenStore.KEY_JWT] = "pending"
        assertTrue(tokens.eraseLanded())
        assertTrue(plain.memory.isEmpty())
    }

    /**
     * The switch and the row together: every pair the design names is reachable from every restore
     * answer, the pair it does not name (`DIGIBYTE` + `SITE`) from none, and the saved previous root
     * is what each move is stated to leave.
     */
    @Test fun `every move of the switch and the row, from each restore answer`() {
        val dShared = row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED)
        val sShared = row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED)
        val onFromD = row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE)
        val onFromS = row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.STANDARD)
        val onFromRestore = row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE)
        fun WalletIdentityProperties.signInOnly() = copy(watchedAccounts = emptySet())

        // A HoldFast phrase restored as "Coinomi": the way back to the app's own keys, and on again from there.
        val wrongCoinomi = Phone(WalletIdentityProperties.forRestored(PhraseSource.COINOMI))
        assertEquals(onFromRestore, wrongCoinomi.properties().signInOnly())
        assertEquals(Result.NOT_ALLOWED, wrongCoinomi.siteKeys(SiteKeyRoot.DIGIBYTE))
        assertEquals(Result.CHANGED, wrongCoinomi.toggle(false)); assertEquals(sShared, wrongCoinomi.properties().signInOnly())
        assertEquals(Result.CHANGED, wrongCoinomi.siteKeys(SiteKeyRoot.DIGIBYTE)); assertEquals(dShared, wrongCoinomi.properties().signInOnly())
        assertEquals(Result.CHANGED, wrongCoinomi.toggle(true)); assertEquals(onFromD, wrongCoinomi.properties().signInOnly())
        assertEquals(Result.NOT_ALLOWED, wrongCoinomi.siteKeys(SiteKeyRoot.DIGIBYTE))
        assertEquals(Result.CHANGED, wrongCoinomi.toggle(false)); assertEquals(dShared, wrongCoinomi.properties().signInOnly())
        assertEquals("the account trees were touched on the way", both, wrongCoinomi.properties().watchedAccounts)

        // "Another wallet": to the app's keys and back, and on from the standard keys.
        val other = Phone(WalletIdentityProperties.forRestored(PhraseSource.OTHER_WALLET))
        assertEquals(Result.CHANGED, other.siteKeys(SiteKeyRoot.DIGIBYTE)); assertEquals(dShared, other.properties().signInOnly())
        assertEquals(Result.CHANGED, other.siteKeys(SiteKeyRoot.STANDARD)); assertEquals(sShared, other.properties().signInOnly())
        assertEquals(Result.CHANGED, other.toggle(true)); assertEquals(onFromS, other.properties().signInOnly())
        assertEquals(Result.CHANGED, other.toggle(false)); assertEquals(sShared, other.properties().signInOnly())

        // Created here (or "HoldFast", "Not sure", an upgrade): the row reaches the standard keys with the shared identity.
        val created = Phone(WalletIdentityProperties.forCreated())
        assertEquals(Result.CHANGED, created.siteKeys(SiteKeyRoot.STANDARD)); assertEquals(sShared, created.properties())
        assertEquals(Result.CHANGED, created.toggle(true)); assertEquals(onFromS, created.properties())
        assertEquals(Result.CHANGED, created.toggle(false)); assertEquals(sShared, created.properties())
        assertEquals(Result.CHANGED, created.siteKeys(SiteKeyRoot.DIGIBYTE)); assertEquals(dShared, created.properties())
        assertEquals(Result.CHANGED, created.toggle(true)); assertEquals(onFromD, created.properties())
    }
}
