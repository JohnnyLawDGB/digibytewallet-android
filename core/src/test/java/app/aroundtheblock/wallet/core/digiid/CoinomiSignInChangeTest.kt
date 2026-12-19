package app.aroundtheblock.wallet.core.digiid

import android.content.SharedPreferences
import android.util.Log
import app.aroundtheblock.wallet.core.FakeVault
import app.aroundtheblock.wallet.core.InMemoryPrefs
import app.aroundtheblock.wallet.core.InMemoryPrefsFactory
import app.aroundtheblock.wallet.core.RecordingPrefs
import app.aroundtheblock.wallet.core.WalletManager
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
        val server = ScriptedServer { Answer(200, "{}") }
        var marketAnswer: () -> Boolean = { true }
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

        fun change() = CoinomiSignInChange(
            read = wm::identityProperties,
            endHubSession = { events += "hub"; hub.logoutConfirmed() },
            endMarketSession = { events += "market"; marketAnswer() },
            commit = { on -> events += "commit"; wm.setCoinomiSignIn(on) },
        )

        fun toggle(on: Boolean): Result = runBlocking { change().run(on) }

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
        fun order(): List<String> = events.filter { it == "hub" || it == "market" || it.startsWith("write:") }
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
                if (c.rootMoves) listOf("hub", "market", "record written", "hub") else listOf("hub", "record written", "hub"),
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
        assertEquals("a step ran after the Hub session could not be ended", listOf("hub"), phone.order())
        assertEquals("the token the erase could not remove", listOf("this-wallets-token"), phone.hubTokens())
        // The server was still told: the session is ended there whatever the phone's store did.
        assertEquals(listOf("Bearer this-wallets-token"), phone.logoutsSent(1))
        assertFalse("the running client still holds the token", phone.hub.isLoggedIn())
    }

    @Test fun `a token store that throws is not taken for erased`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val change = CoinomiSignInChange(
            read = phone.wm::identityProperties,
            endHubSession = { throw IllegalStateException("store gone") },
            endMarketSession = { phone.events += "market"; true },
            commit = { on -> phone.events += "commit"; phone.wm.setCoinomiSignIn(on) },
        )
        assertEquals(Result.HUB_NOT_ENDED, runBlocking { change.run(true) })
        assertEquals(emptyList<String>(), phone.events)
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

    @Test fun `a session the old identity opened between the sign-out and the commit is ended too`() {
        val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
        val change = CoinomiSignInChange(
            read = phone.wm::identityProperties,
            endHubSession = { phone.hub.logoutConfirmed() },
            endMarketSession = { true },
            // A login signed with the old identity lands just before the write.
            commit = { on -> phone.hub.persistToken("a-session-opened-during-the-change"); phone.wm.setCoinomiSignIn(on) },
        )

        assertEquals(Result.CHANGED, runBlocking { change.run(true) })

        assertTrue("the old account's session is still on the phone: ${phone.hubTokens()}", phone.hubTokens().isEmpty())
        assertFalse(phone.hub.isLoggedIn())
        assertEquals(
            listOf("Bearer this-wallets-token", "Bearer a-session-opened-during-the-change"),
            phone.logoutsSent(2),
        )
    }

    // ── the Market session ─────────────────────────────────────────────────

    @Test fun `a Market session that cannot be cleared or checked stops the change, nothing committed`() {
        for (failure in listOf<() -> Boolean>({ false }, { throw IllegalStateException("no WebView") })) {
            val phone = Phone(WalletIdentityProperties.forRestored(PhraseSource.HOLDFAST))
            val before = phone.durableRecord()
            phone.marketAnswer = failure

            assertEquals(Result.MARKET_NOT_ENDED, phone.toggle(true))

            assertEquals(before, phone.durableRecord())
            assertEquals(listOf("hub", "market"), phone.order())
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

        assertEquals(Result.NOT_COMMITTED, phone.toggle(true))

        assertEquals("a sign-out ran after a commit that did not land", listOf("hub", "market"), phone.order().filter { it != "record written" })
        assertEquals(before, phone.durableRecord())
        assertEquals("the process reads a setting the file never took", WalletIdentityProperties.UPGRADE_ROW, phone.properties())
        assertTrue("the user is signed out of the Hub", phone.hubTokens().isEmpty())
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
        assertTrue(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.DIGIBYTE, DigiScopeIdentityKind.SHARED), on = true))
        assertTrue(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.DIGIBYTE), on = false))
        assertFalse(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE), on = false))
        assertFalse(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SHARED), on = true))
        assertFalse(CoinomiSignInChange.rootChanges(row(SiteKeyRoot.STANDARD, DigiScopeIdentityKind.SITE, previous = SiteKeyRoot.STANDARD), on = false))
    }
}
