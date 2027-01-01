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

    /** One set for every phone of a sweep, one phone at a time. */
    private val mocks = PhoneMocks()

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

    @After fun tearDown() { clean(); mocks.clear(); unmockkStatic(Log::class) }

    private fun clean() { Fault.reset(); PinLayerKey.drop(); LostPinMark.clear(); WipeGuard.resetForTest() }

    private val passB = "correct horse"
    private fun words(at: Int) = listOf(PHRASE_A to null, PHRASE_B to passB, PHRASE_T to null)[at]

    private fun sweep(setup: (PinLayerPhone) -> Unit, act: (PinLayerPhone) -> Unit, check: (PinLayerPhone) -> String?) {
        for (realFile in listOf(false, true)) {
            val phone = { clean(); PinLayerPhone(tmp.newFolder(), realFile, mocks).also(setup) }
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
                io.mockk.clearStaticMockk(Log::class, answers = false) // its recorded calls: one sweep makes very many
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
        p.asLeftBy416()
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
            else -> when {
                !p.opens(p.scopes[1], PHRASE_B, passB) -> "the proven wallet is closed"
                // The old key is aside from the very write that replaced it, for each wallet that needs it.
                !p.keptKeyOpens(p.scopes[0], PIN, PHRASE_A) || !p.keptKeyOpens(p.scopes[2], PIN, PHRASE_T) -> "the old key is gone: ${p.kept().keys}"
                p.keptKeyOpens(p.scopes[0], NEW_PIN, PHRASE_A) -> "the new PIN opens the old key"
                else -> {
                    p.repair(PHRASE_A); p.repair(PHRASE_T)
                    everyWalletOpens(p) ?: if (p.kept().isEmpty()) null else "a key no record names is kept"
                }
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

    /** 4.1.6 changed the PIN and left the wrapped key under the old one. */
    @Test fun `a PIN 4_1_6 changed, and the repairs`() = sweep({ p ->
        layered(p)
        p.pinManager.verifyPin(PIN)
        val old = listOf("pin_layer_dk", "pin_layer_dk_id").associateWith { p.pinStore.getString(it)!! }
        p.pinManager.changePin(NEW_PIN)
        old.forEach { (k, v) -> p.pinStore.putString(k, v) }
        p.restart()
    }, { p ->
        p.pinManager.verifyPin(NEW_PIN); p.repair(PHRASE_B, passB); p.pinManager.verifyPin(NEW_PIN); p.wallets().layerEvery()
    }, { p ->
        when (val r = p.pinManager.verifyPin(NEW_PIN)) {
            PinVerifyResult.KeyLost -> if (p.pinStore.getString("pin_layer_dk") == null) "the old key is gone" else null
            PinVerifyResult.Success -> {
                val first = if (p.keptKeyOpens(p.scopes[0], PIN, PHRASE_A)) null else "the old key was not kept"
                first ?: run { p.repair(PHRASE_A); p.repair(PHRASE_T); p.repair(PHRASE_B, passB); everyWalletOpens(p) }
                    ?: if (p.kept().isEmpty()) null else "a key no record names is kept"
            }
            else -> "the PIN answered $r"
        }
    })

    /** The update, for someone who uses the fingerprint: opened by it first, then the PIN once. */
    private fun fingerprintThenPin(bound: Boolean) = sweep({ from416(it, bound) }, { p ->
        check(p.fingerprintOpens(p.scopes[1], PHRASE_B, passB))
        firstUnlock(p)
    }, { p ->
        val opensByFinger = p.scopes.indices.map { p.fingerprintOpens(p.scopes[it], words(it).first, words(it).second) }
        when {
            p.pinManager.awaitingFirstPin() && opensByFinger.any { !it } -> "locked out before the PIN was ever entered: $opensByFinger"
            !p.pinManager.awaitingFirstPin() && opensByFinger.any { it } -> "a fingerprint opens a wallet after the PIN: $opensByFinger"
            else -> { p.restart(); everyWalletOpens(p) ?: if (p.pinManager.awaitingFirstPin()) "the PIN did not end it" else null }
        }
    })

    @Test fun `a fingerprint before the first PIN`() = fingerprintThenPin(bound = true)
    @Test fun `a fingerprint before the first PIN, records not bound to the device lock`() = fingerprintThenPin(bound = false)
}
