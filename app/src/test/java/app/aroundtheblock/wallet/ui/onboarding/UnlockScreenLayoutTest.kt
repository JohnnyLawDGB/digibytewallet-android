package app.aroundtheblock.wallet.ui.onboarding

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.security.BiometricAuth
import app.aroundtheblock.wallet.core.security.BiometricResult
import app.aroundtheblock.wallet.core.security.KeystoreKeyInvalidatedException
import app.aroundtheblock.wallet.core.security.PinLayerLockedException
import app.aroundtheblock.wallet.core.security.PinLayerState
import app.aroundtheblock.wallet.core.security.PinLayerWallets
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.security.PinVerifyResult
import app.aroundtheblock.wallet.core.wallets.EntryState
import app.aroundtheblock.wallet.core.wallets.WalletEntry
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletScope
import app.aroundtheblock.wallet.media.settleMain
import app.aroundtheblock.wallet.ui.asset.button
import app.aroundtheblock.wallet.ui.asset.nodes
import app.aroundtheblock.wallet.ui.asset.press
import app.aroundtheblock.wallet.ui.asset.roots
import app.aroundtheblock.wallet.ui.asset.words
import app.aroundtheblock.wallet.ui.components.WalletNotAddedNotice
import app.aroundtheblock.wallet.ui.theme.DigiByteTheme
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * The unlock screen as it is laid out, on real phone sizes with the system bars taken off: what a user must
 * see is there in full, without scrolling. The whole screen is driven, by its own keys.
 *
 * `UNLOCK_SHOTS=<dir>` also writes a picture of every state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnlockScreenLayoutTest {

    private enum class Phone(val qualifiers: String) {
        W1080_440("w393dp-h807dp-440dpi"), W1080_480("w360dp-h740dp-480dpi"), W720_280("w411dp-h914dp-280dpi")
    }

    private val languages = listOf("en", "hi", "zh", "ja", "b+pt+BR", "es", "id", "vi", "tr", "ru", "de", "fr", "b+fil")

    private val pins = mockk<PinManager>(relaxed = true)
    private val wm = mockk<WalletManager>(relaxed = true)
    private val wallets = mockk<PinLayerWallets>(relaxed = true)
    private val switcher = mockk<app.aroundtheblock.wallet.WalletSwitcher>(relaxed = true)
    private val finger = mockk<BiometricAuth>(relaxed = true)
    private var hasFinger = true
    private var allowed = true
    private var beforeFirstPin = false
    private var restore: () -> Boolean = { error("no wallet is opened here") }
    private var others = (2..3).map { n -> PinLayerWallets.Other(WalletEntry("a$n", null, n, false, 0L, WalletOrigin.CREATED, n, EntryState.READY), WalletScope("a1b2c3d4a1b2c3d$n", false), needsPhrase = n == 3) }
    private lateinit var controller: ActivityController<FragmentActivity>
    private lateinit var nav: NavHostController
    private val activity get() = controller.get()
    private val window get() = activity.window.decorView

    @Before fun frames() { ShadowChoreographer.setPaused(true); ShadowChoreographer.setFrameDelay(Duration.ofMillis(16)) }
    @After fun close() { if (::controller.isInitialized) controller.close(); settleMain() }

    /** Robolectric draws nothing by itself, and Compose lays a changed part out when it is drawn: so it is asked to. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun idle(times: Int = 10) = repeat(times) {
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        roots(window).forEach { it.measureAndLayoutForTest() }
    }
    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) { idle(1); Thread.sleep(2); assertTrue("never: $what; it says ${said()}", System.nanoTime() < end) }
        idle()
    }

    private fun open(phone: String, language: String = "en", fontScale: Float = 1f) {
        close()
        RuntimeEnvironment.setQualifiers((if (language == "en") "en" else language) + "-" + phone)
        RuntimeEnvironment.setFontScale(fontScale)
        every { pins.fingerprintAllowed() } answers { allowed }
        every { pins.isWipePending() } returns false
        every { pins.awaitingFirstPin() } answers { beforeFirstPin }
        every { wm.hasSavedWallet() } returns true
        every { wm.pinLayerState() } answers { if (beforeFirstPin) PinLayerState.NOT_LAYERED else PinLayerState.LOCKED }
        every { finger.canAuthenticate(any()) } answers { hasFinger }
        coEvery { finger.authenticate(any(), any(), any(), any()) } returns BiometricResult.Error(13, "Use PIN")
        every { wallets.othersThan(any()) } answers { others }
        // The process holds the wallet until a PIN is checked, so that the fingerprint may act.
        var checked = false
        every { wm.isWalletReady() } answers { !checked && !beforeFirstPin }
        every { pins.verifyPin(any()) } answers { checked = true; answer }
        val vm = UnlockWalletsViewModel(pins, wm, wallets, switcher, mockk(relaxed = true), { restore() }, { WalletScope.legacy(false) }, { "Wallet $it" }, Dispatchers.Unconfined)
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        activity.setContent {
            DigiByteTheme {
                // What the system bars leave: 24 dp above, three buttons below.
                Box(Modifier.fillMaxSize().padding(top = 24.dp, bottom = 48.dp)) {
                    nav = rememberNavController()
                    NavHost(nav, "unlock") {
                        composable("unlock") { UnlockScreen(nav, pins, finger, wm, vm) }
                        composable("wallet") { }
                        composable("wallet_phrase?forgotten={forgotten}") { }
                    }
                }
            }
        }
        until("the keypad") { key("0") != null }
    }

    private var answer: PinVerifyResult = PinVerifyResult.Success

    private fun said() = nodes(window).flatMap { it.words() }
    private fun key(k: String) = nodes(window).lastOrNull { n -> SemanticsActions.OnClick in n.config && n.words() == listOf(k) }
    private fun typePin() = repeat(6) { key("1")!!.press(); idle(2) }
    private fun text(id: Int, vararg args: Any) = activity.getString(id, *args)
    private fun node(words: String): SemanticsNode? = nodes(window).lastOrNull { words in it.words() }

    /** Drawn in full: nothing it is inside of cuts a part of it off. */
    private fun SemanticsNode.whole(): Boolean = boundsInWindow.let { it.height >= size.height - 1f && it.width >= size.width - 1f && it.height > 0f }

    private fun dots() = nodes(window).lastOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == UNLOCK_PIN_DOTS }

    private fun shot(name: String) {
        val dir = System.getenv("UNLOCK_SHOTS")?.let(::File) ?: return
        dir.mkdirs()
        val picture = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
        window.draw(Canvas(picture))
        File(dir, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    /** One state of the screen: how to get there, and what must then be seen without scrolling, its message first. */
    private inner class State(val name: String, val reach: () -> Unit, val seen: () -> List<String>, val gone: () -> List<String> = { emptyList() }, val before: () -> Unit = {})

    private fun afterPin(result: PinVerifyResult, opens: () -> Boolean = { true }) { answer = result; restore = opens; typePin() }
    private fun countdown(): String? = text(R.string.unlock_locked, "#").split("#").let { (before, after) -> said().firstOrNull { it.startsWith(before) && it.endsWith(after) && ":" in it } }
    private fun icon() = text(R.string.unlock_biometrics_cd)
    private fun forgot() = text(R.string.unlock_forgot_pin)

    private val states = listOf(
        State("plain", {}, { listOf(text(R.string.unlock_title), forgot(), icon()) }),
        // The wallet is on disk only, and the prompt was left with "Use PIN": the way back to it stays in view.
        State("before-the-first-pin", {}, { listOf(text(R.string.unlock_title), forgot(), icon()) }, before = { beforeFirstPin = true }),
        State("wrong-pin", { afterPin(PinVerifyResult.Wrong(1, null)) }, { listOf(text(R.string.unlock_attempts_left, 3), forgot()) }),
        State("cooldown", { afterPin(PinVerifyResult.Wrong(4, System.currentTimeMillis() + 60_000)) }, { listOf(countdown() ?: "the countdown") }),
        State("key-not-ready", { afterPin(PinVerifyResult.KeyNotReady) }, { listOf(text(R.string.pin_key_not_ready)) }),
        State("needs-its-phrase", { afterPin(PinVerifyResult.KeyLost) { throw PinLayerLockedException() } },
            { listOf(text(R.string.unlock_pin_layer_locked), text(R.string.unlock_enter_its_phrase), text(R.string.unlock_other_wallets)) }, { listOf(forgot()) }),
        State("not-read", { afterPin(PinVerifyResult.Success) { false } }, { listOf(text(R.string.unlock_err_failed), text(R.string.unlock_other_wallets)) }),
        State("screen-lock-removed", { afterPin(PinVerifyResult.Success) { throw KeystoreKeyInvalidatedException(RuntimeException()) } },
            { listOf(text(R.string.unlock_key_gone_others), text(R.string.unlock_other_wallets)) }, { listOf(forgot()) }),
        State("key-not-found", { afterPin(PinVerifyResult.Success) { throw KeystoreKeyInvalidatedException(RuntimeException(), proven = false) } },
            { listOf(text(R.string.unlock_key_not_found), text(R.string.unlock_other_wallets)) }, { listOf(forgot()) }),
        State("screen-lock-removed-one-wallet", { afterPin(PinVerifyResult.Success) { throw KeystoreKeyInvalidatedException(RuntimeException()) } },
            { listOf(text(R.string.unlock_key_gone)) }, { listOf(forgot(), text(R.string.unlock_other_wallets)) }, before = { others = emptyList() }),
    )

    private val several = others

    private fun reach(phone: String, state: State, language: String = "en", font: Float = 1f) {
        beforeFirstPin = false; others = several
        state.before()
        open(phone, language, font)
        state.reach()
        until("the answer of ${state.name}") { node(state.seen().first()) != null }
    }
    private fun state(name: String) = states.single { it.name == name }

    private fun faults(phone: String, state: State, language: String = "en", font: Float = 1f): List<String> {
        reach(phone, state, language, font)
        shot("${state.name}-$phone-$language-$font")
        val at = "${state.name} at $phone in $language:"
        return state.seen().filter { node(it)?.whole() != true }.map { "$at not seen: $it" } +
            state.gone().filter { node(it) != null }.map { "$at offered: $it" } +
            listOfNotNull("$at the PIN dots are not seen".takeIf { dots()?.whole() != true }) +
            listOfNotNull("$at it scrolls".takeIf { moreBelow() }) +
            (0..9).filter { key("$it")?.whole() != true }.map { "$at key $it is not seen" }
    }

    @Test fun `every state shows its message and its way out without scrolling, on each phone`() {
        val faults = Phone.entries.flatMap { phone -> states.flatMap { faults(phone.qualifiers, it) } }
        assertEquals(faults.joinToString("\n"), 0, faults.size)
    }

    @Test fun `and in every language on the phone with the least room`() {
        val faults = languages.flatMap { language -> states.flatMap { faults(Phone.W1080_480.qualifiers, it, language) } }
        assertEquals(faults.joinToString("\n"), 0, faults.size)
    }

    /** 320 dp wide, with the system's largest text. */
    private val small = "w320dp-h569dp-240dpi"

    private fun moreBelow() = nodes(window).any { it.config.getOrNull(SemanticsProperties.TestTag) == UNLOCK_MORE_BELOW }

    @Test fun `on a small screen with the largest text a new message comes into view, and the rest is shown to be below`() {
        for (state in states) {
            reach(small, state, font = 2f)
            idle(60) // the scroll to it
            shot("${state.name}-$small-en-2.0")
            // What it says is a text; a message taller than the room shows its beginning.
            val message = node(state.seen().first())!!
            val seen = message.boundsInWindow
            assertTrue("${state.name}: its message is out of view", message.whole() || seen.height > 24 * activity.resources.displayMetrics.density)
            if (state.name !in listOf("plain", "before-the-first-pin")) {
                assertEquals("${state.name}: its message does not show from its first line", message.positionInWindow.y, seen.top, 1f)
            }
            if (state.name == "plain") assertFalse("there is nothing below, and an arrow says so", moreBelow())
            val cut = state.seen().filter { node(it)?.whole() != true }
            if (cut.isNotEmpty()) assertTrue("${state.name}: nothing says that $cut is below", moreBelow())
            for (k in 0..9) assertTrue("${state.name}: key $k", key("$k")!!.whole())
        }
    }

    @Test fun `the ways out of a closed wallet stay while a PIN is typed, and a wrong one takes them away`() {
        reach(Phone.W1080_440.qualifiers, state("needs-its-phrase"))
        key("1")!!.press(); idle()
        assertTrue(text(R.string.unlock_pin_layer_locked) in said() && text(R.string.unlock_enter_its_phrase) in said())
        answer = PinVerifyResult.Wrong(1, null)
        repeat(5) { key("1")!!.press(); idle(2) }
        until("the wrong PIN") { text(R.string.unlock_attempts_left, 3) in said() }
        assertNull("someone with a wrong PIN is offered the other wallets", node(text(R.string.unlock_other_wallets)))
        assertNull(node(text(R.string.unlock_enter_its_phrase)))
        assertNotNull(node(forgot()))
    }

    @Test fun `the ways out lead where they say`() {
        reach(Phone.W1080_440.qualifiers, state("needs-its-phrase"))
        button(text(R.string.unlock_other_wallets), window)!!.press(); idle()
        val list = ShadowDialog.getLatestDialog().window!!.decorView
        assertTrue(nodes(list).flatMap { it.words() }.containsAll(listOf("Wallet 2", "Wallet 3", text(R.string.wallet_needs_phrase))))
        nodes(list).single { "Wallet 2" in it.words() && SemanticsActions.OnClick in it.config }.press(); idle()
        verify(exactly = 1) { switcher.open("a2", false) }
        button(text(R.string.unlock_enter_its_phrase), window)!!.press(); idle()
        assertEquals("wallet_phrase?forgotten={forgotten}", nav.currentDestination?.route)
        assertEquals("false", nav.currentBackStackEntry?.arguments?.getString("forgotten"))

        reach(Phone.W1080_440.qualifiers, state("plain"))
        button(forgot(), window)!!.press(); idle()
        assertEquals("true", nav.currentBackStackEntry?.arguments?.getString("forgotten"))
    }

    @Test fun `in a cooldown neither the fingerprint nor Forgot PIN is open`() {
        reach(Phone.W1080_440.qualifiers, state("cooldown"))
        assertNull(node(icon()))
        assertTrue(SemanticsProperties.Disabled in node(forgot())!!.config)
    }

    @Test fun `the page that says the key is gone has a way back where there is one`() {
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        var back = 0
        var gone by mutableStateOf(KeyGone.ONLY_WALLET)
        var onBack by mutableStateOf<(() -> Unit)?>({ back++ })
        activity.setContent { DigiByteTheme { KeyGonePage(gone, onBack) } }
        idle()
        for (each in KeyGone.entries) {
            gone = each; idle()
            assertTrue("$each", text(each.text) in said())
        }
        button(text(R.string.common_back), window)!!.press()
        assertEquals(1, back)
        onBack = null; idle()
        assertNull(button(text(R.string.common_back), window))
    }

    @Test fun `the notice of an add cut short speaks of a phrase written down only where there is one`() {
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        var created by mutableStateOf(true)
        var read = 0
        activity.setContent { DigiByteTheme { WalletNotAddedNotice(created) { read++ } } }
        idle()
        val shown = { nodes(ShadowDialog.getLatestDialog().window!!.decorView) }
        assertTrue(shown().flatMap { it.words() }.containsAll(listOf(text(R.string.wallet_not_added_title), text(R.string.wallet_not_added_created))))
        created = false; idle()
        assertTrue(text(R.string.wallet_not_added_restored) in shown().flatMap { it.words() })
        shown().single { text(R.string.waiting_ok) in it.words() && SemanticsActions.OnClick in it.config }.press()
        assertEquals(1, read)
    }
}
