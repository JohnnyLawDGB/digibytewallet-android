package app.aroundtheblock.wallet.core.security

import android.util.Log
import app.aroundtheblock.wallet.core.Fault
import app.aroundtheblock.wallet.core.WipeGuard
import app.aroundtheblock.wallet.core.digiid.WalletIdentityProperties
import app.aroundtheblock.wallet.core.wallets.WalletOrigin
import app.aroundtheblock.wallet.core.wallets.WalletScope
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * PIN-LAYER: every flow that moves a key or a seed, stopped or failed at every one of its steps (each PIN
 * store write, record write, Keystore call and KDF run). Invariant: after a restart one of the two PINs is
 * right, and it opens every wallet, or its owner's phrase does where the flow says so. Wallet B has a passphrase.
 *
 * Each flow runs over the PIN store held in memory and over the real sealed file, where a key lookup can
 * also answer "not there" and a write can stop after its rename.
 */
class PinLayerFaultSweepTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        clean()
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
    }

    @After fun tearDown() { clean(); unmockkStatic(Log::class) }

    private fun clean() { Fault.reset(); PinLayerKey.drop(); LostPinMark.clear(); WipeGuard.resetForTest() }

    private val passB = "correct horse"
    private fun words(at: Int) = listOf(PHRASE_A to null, PHRASE_B to passB, PHRASE_T to null)[at]

    private fun sweep(setup: (PinLayerPhone) -> Unit, act: (PinLayerPhone) -> Unit, check: (PinLayerPhone) -> String?) {
        for (realFile in listOf(false, true)) {
            val phone = { clean(); PinLayerPhone(tmp.newFolder(), realFile).also(setup) }
            val whole = phone()
            Fault.arm(); act(whole); val steps = Fault.trace; Fault.reset()
            whole.restart()
            assertEquals("with no fault", null, check(whole))
            assertTrue("the sweep sees no step", steps.size > 1)
            val bad = mutableListOf<String>()
            for (mode in Fault.Mode.entries) for (at in steps.indices) {
                val p = phone()
                Fault.arm(mode, at)
                try { act(p) } catch (t: Throwable) { /* the flow was stopped or refused */ }
                Fault.reset()
                val wrong = try { p.restart(); check(p) } catch (t: Throwable) { "threw $t" }
                if (wrong != null) bad += "realFile=$realFile $mode at $at (${steps[at]}): $wrong"
            }
            assertEquals("${bad.size} of ${steps.size * Fault.Mode.entries.size}", "", bad.take(10).joinToString("\n"))
        }
    }

    private fun rightPin(p: PinLayerPhone): String? = listOf(PIN, NEW_PIN).firstOrNull {
        p.pinManager.verifyPin(it).let { r -> r == PinVerifyResult.Success || r == PinVerifyResult.KeyLost }
    }

    private fun everyWalletOpens(p: PinLayerPhone): String? {
        val pin = rightPin(p) ?: return "no PIN is right"
        if (!PinLayerKey.held()) return "$pin is right and no key is held"
        val closed = p.scopes.indices.filterNot { p.opens(p.scopes[it], words(it).first, words(it).second) }
        return if (closed.isEmpty()) null else "closed: $closed"
    }

    private fun PinLayerPhone.addThree() {
        add(PHRASE_A); add(PHRASE_B, pass = passB); add(PHRASE_T, testnet = true)
    }

    private fun layered(p: PinLayerPhone) { p.pinManager.setPin(PIN); p.addThree(); p.restart() }

    /** What 4.1.6 leaves: a PIN, no wrapped key, plain records; [bound] or not to the device lock. */
    private fun from416(p: PinLayerPhone, bound: Boolean) {
        p.bound = bound
        p.pinManager.setPin(PIN)
        p.pinStore.remove("pin_layer_dk"); p.pinStore.remove("pin_fingerprint")
        PinLayerKey.drop()
        p.addThree()
        p.bound = true
        p.restart()
    }

    private val firstUnlock: (PinLayerPhone) -> Unit = { p ->
        p.pinManager.verifyPin(PIN); p.wm(p.scopes[0]).decryptStoredMnemonic(); p.wallets().layerEvery()
    }

    @Test fun `the first unlock after the update`() = sweep({ from416(it, bound = true) }, firstUnlock, ::everyWalletOpens)

    @Test fun `the first unlock after the update, records not bound to the device lock`() =
        sweep({ from416(it, bound = false) }, firstUnlock, ::everyWalletOpens)

    @Test fun `a PIN change`() =
        sweep(::layered, { p -> p.pinManager.verifyPin(PIN); p.pinManager.changePin(NEW_PIN) }, ::everyWalletOpens)

    @Test fun `a forgotten PIN, then the other wallets by their phrases`() = sweep(::layered, { p ->
        p.prove(PHRASE_B, p.scopes[1], forgotten = true, pass = passB)
        p.onboarding().setFirstPin(NEW_PIN)
    }, { p ->
        when (rightPin(p)) {
            null -> "no PIN is right"
            PIN -> { p.restart(); everyWalletOpens(p) }
            else -> if (!p.opens(p.scopes[1], PHRASE_B, passB)) "the proven wallet is closed" else {
                p.repair(PHRASE_A); p.repair(PHRASE_T); everyWalletOpens(p)
            }
        }
    })

    @Test fun `a lost key, and the repairs`() = sweep({ p ->
        layered(p); p.pinStore.remove("pin_layer_dk"); p.restart()
    }, { p ->
        p.pinManager.verifyPin(PIN); p.repair(PHRASE_B, passB); p.pinManager.verifyPin(PIN); p.wallets().layerEvery(); p.repair(PHRASE_A)
    }, { p ->
        p.pinManager.verifyPin(PIN); p.repair(PHRASE_B, passB); p.pinManager.verifyPin(PIN)
        p.repair(PHRASE_A); p.repair(PHRASE_T); p.restart(); everyWalletOpens(p)
    })

    @Test fun `a wallet added while the key is held`() = sweep({ p -> p.pinManager.setPin(PIN); p.add(PHRASE_A) }, { p ->
        val scope = WalletScope(p.registry.reserve(false, WalletOrigin.CREATED, 1L)!!.id, false)
        p.scopes += scope
        p.wm(scope).storeRecordOnly(PHRASE_B, passB.toByteArray(), 1_700_000_000L, WalletOrigin.CREATED, WalletIdentityProperties.forCreated())
    }, { p ->
        p.pinManager.verifyPin(PIN)
        val added = p.scopes.getOrNull(1)?.takeIf { p.wm(it).hasSavedWallet() }
        when {
            !p.opens(p.scopes[0], PHRASE_A) -> "the first wallet is closed"
            added != null && !p.opens(added, PHRASE_B, passB) -> "the added wallet is stored and closed"
            else -> null
        }
    })
}
