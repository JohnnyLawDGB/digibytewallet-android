package app.aroundtheblock.wallet.ui.hub

import androidx.lifecycle.viewModelScope
import app.aroundtheblock.wallet.core.db.dao.CachedMessageDao
import app.aroundtheblock.wallet.core.digiscope.DigiScopeClient
import app.aroundtheblock.wallet.core.hub.ConnectionState
import app.aroundtheblock.wallet.core.hub.HubWebSocket
import app.aroundtheblock.wallet.core.hub.WebSocketEvent
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * AND-009 / BB-2026-10-10-superisme #2, through the real view models: what the Hub screens sign is exactly what
 * they send, and it names the destination it is sent to. The text signed is the fixed form
 * ChatSignPayloadTest specifies; here it is checked against what reaches the socket or the client.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HubPostSigningTest {

    private val header = "DigiScope Hub signed post v1"
    private val signature = "Didentity|c2lnbmF0dXJl"
    private val signed = mutableListOf<String>()
    private val identity = mockk<app.aroundtheblock.wallet.core.digiscope.DigiScopeIdentity>()
    private val client = mockk<DigiScopeClient>(relaxed = true)
    private val socket = mockk<HubWebSocket>(relaxed = true)
    private val opened = mutableListOf<androidx.lifecycle.ViewModel>()
    /** The threads the own address was derived on. */
    private val derivedOn = java.util.concurrent.CopyOnWriteArrayList<Thread>()

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (!test() && System.nanoTime() < end) Thread.sleep(5)
        org.junit.Assert.assertTrue(what, test())
    }

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { identity.address() } answers { derivedOn += Thread.currentThread(); "Didentity" }
        every { identity.sign(any()) } answers { signed += firstArg<String>(); signature }
        every { client.isLoggedIn() } returns false
        coEvery { client.getMessages(any(), any(), any()) } returns emptyList()
        every { socket.connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
        every { socket.messages } returns MutableSharedFlow<WebSocketEvent>()
        every { socket.reconnectDelayMs() } returns 5_000L
    }

    @After fun tearDown() {
        opened.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun chat(): ChatViewModel {
        val dao = mockk<CachedMessageDao>(relaxed = true)
        every { dao.getMessagesForChannel(any()) } returns flowOf(emptyList())
        return ChatViewModel(client, socket, dao, identity).also { opened += it }
    }

    /**
     * Question 16 (COINOMI-DIGIID-APP A3): the chat marks as its own the messages of the address its posts are
     * signed with, the DigiScope identity's. Before A3 it took a receive address (getReceiveAddress), which the
     * Hub knows nothing of. Aligned, not "fixed": the miss was found by reading and is not reproduced on a device.
     */
    @Test fun `the chat's own address is the identity its posts are signed with`() {
        val vm = chat()
        assertEquals("Didentity", vm.myAddress.value)
        vm.sendMessage("gm")
        assertEquals(vm.myAddress.value, signature.substringBefore('|'))
    }

    /** Locked at first: no own address, so no message is marked as the user's; after the unlock it is derived again. */
    @Test fun `the chat's own address comes back after an unlock`() {
        every { identity.address() } answers { derivedOn += Thread.currentThread(); null }
        val vm = chat()
        assertEquals("", vm.myAddress.value)
        val asked = derivedOn.size
        vm.refreshMyAddress()
        until("asked again") { derivedOn.size > asked }
        assertEquals("still locked", "", vm.myAddress.value)
        every { identity.address() } answers { derivedOn += Thread.currentThread(); "Didentity" }
        vm.refreshMyAddress()
        until("derived after the unlock") { vm.myAddress.value == "Didentity" }
    }

    /**
     * COINOMI-DIGIID-APP U2: the Settings switch changes the DigiScope identity with no restart, while a
     * chat view-model made before it may still be alive. On the next resume its own address is the new
     * identity's, so messages posted as the other account are no longer marked as the user's.
     */
    @Test fun `the chat's own address follows a change of the signing identity`() {
        val vm = chat()
        assertEquals("Didentity", vm.myAddress.value)
        every { identity.address() } answers { derivedOn += Thread.currentThread(); "Dcoinomi" }
        vm.refreshMyAddress()
        until("the new identity's address") { vm.myAddress.value == "Dcoinomi" }
        // A lock in between does not blank an address that was known.
        every { identity.address() } answers { derivedOn += Thread.currentThread(); null }
        val asked = derivedOn.size
        vm.refreshMyAddress()
        until("asked again") { derivedOn.size > asked }
        Thread.sleep(50)
        assertEquals("Dcoinomi", vm.myAddress.value)
    }

    /** Review round 1: the derivation reads the wallet's record and derives a key; a resume or a send must not do that on the main thread. */
    @Test fun `the own address is re-derived off the calling thread`() {
        val vm = chat()
        derivedOn.clear()
        val caller = Thread.currentThread()
        vm.refreshMyAddress()
        until("derived") { derivedOn.isNotEmpty() }
        org.junit.Assert.assertTrue("derived on the calling thread", derivedOn.none { it === caller })
        derivedOn.clear()
        vm.sendMessage("gm")
        until("derived after a send") { derivedOn.isNotEmpty() }
        org.junit.Assert.assertTrue("a send derived on the calling thread", derivedOn.none { it === caller })
    }

    /** A post the wallet cannot sign (locked, or its Digi-ID setting unreadable) is not sent, and the screen says so. */
    @Test fun `a post that cannot be signed is not sent`() {
        every { identity.sign(any()) } returns null
        val vm = chat()
        vm.sendMessage("gm")
        verify(exactly = 0) { socket.sendMessage(any(), any(), any()) }
        assertEquals(true, vm.signRefused.value)
        vm.clearSendError()
        assertEquals(false, vm.signRefused.value)
    }

    @Test fun `a chat message with spaces around it is signed exactly as it is sent`() {
        chat().sendMessage("  gm  ")

        verify { socket.sendMessage(1, "gm", signature) }
        assertEquals(listOf("$header\nkind: chat-message\nchannel: 1\n\ngm"), signed)
    }

    @Test fun `a chat message is signed for the one chat room it is sent to`() {
        chat().sendMessage("gm")

        verify { socket.sendMessage(HubWebSocket.CHAT_CHANNEL_ID, "gm", signature) }
        assertEquals(listOf("$header\nkind: chat-message\nchannel: ${HubWebSocket.CHAT_CHANNEL_ID}\n\ngm"), signed)
    }

    @Test fun `nothing is signed for a post with nothing to send`() {
        chat().sendMessage(" \n ")

        assertEquals(emptyList<String>(), signed)
        verify(exactly = 0) { socket.sendMessage(any(), any(), any()) }
    }
}
