package app.aroundtheblock.wallet.ui.onboarding

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import app.aroundtheblock.wallet.WalletSwitcher
import app.aroundtheblock.wallet.core.WalletManager
import app.aroundtheblock.wallet.core.recovery.RecoveryScanService
import app.aroundtheblock.wallet.core.security.OnboardingPin
import app.aroundtheblock.wallet.core.security.PinManager
import app.aroundtheblock.wallet.core.wallets.WalletProvisioner
import app.aroundtheblock.wallet.core.wallets.WalletRegistry
import io.mockk.every
import io.mockk.mockk

/**
 * The onboarding ViewModel as its first-run tests need it: the add-mode collaborators are relaxed
 * mocks, the registry reports no wallet record, and (unless [pinHeld] is false) the flow holds the
 * app PIN, as a restore's write needs since RESTORE-PIN-FIRST. The PIN reaches the ViewModel as production hands it over: the real
 * [OnboardingPin] over [pinManager] and [registry].
 */
/**
 * The question "Where is this phrase from?" answered as this app's own phrase (COINOMI-DIGIID-APP U1):
 * for a test whose subject is something else and that needs its restore to run. A restore with no
 * answer writes nothing; `OnboardingPhraseSourceTest` is where the answers themselves are tested.
 */
internal fun OnboardingViewModel.answeredOwnPhrase(): OnboardingViewModel =
    apply { setPhraseSource(app.aroundtheblock.wallet.core.digiid.PhraseSource.HOLDFAST) }

internal fun onboardingViewModel(
    walletManager: WalletManager,
    pinManager: PinManager,
    scanService: RecoveryScanService,
    mode: OnboardingMode = OnboardingMode.FIRST_RUN,
    registry: WalletRegistry = mockk(relaxed = true),
    provisioner: WalletProvisioner = mockk(relaxed = true),
    switcher: WalletSwitcher = mockk(relaxed = true),
    quickStartScans: QuickStartScans = mockk(relaxed = true),
    context: Context = mockk(relaxed = true),
    foregroundVisits: app.aroundtheblock.wallet.ForegroundVisits = app.aroundtheblock.wallet.ForegroundVisits(),
    /**
     * RESTORE-PIN-FIRST: a first-run flow that holds the app PIN, as PIN setup leaves it before the
     * restore's write (it stored the first PIN, or the current one was entered). A first-run restore
     * writes nothing without it. False for a test whose subject is the PIN itself.
     */
    pinHeld: Boolean = true,
    /** [app.aroundtheblock.wallet.core.security.FirstPinPolicy.ADD_WALLET_BY_FINGERPRINT]. */
    addByFingerprint: Boolean = true,
): OnboardingViewModel = OnboardingViewModel(
    walletManager, OnboardingPin(pinManager, registry, mockk(relaxed = true)), scanService,
    SavedStateHandle(mapOf("mode" to if (mode == OnboardingMode.ADD) "add" else "first_run")),
    provisioner, switcher, registry, context, quickStartScans, foregroundVisits,
).also {
    if (mode == OnboardingMode.ADD) {
        // The real gate. Adding runs behind the unlock, with the PIN entered for it unless the test says otherwise.
        every { provisioner.gate } returns app.aroundtheblock.wallet.core.wallets.AddWalletGate(pinManager, addByFingerprint)
        if (pinHeld) every { walletManager.walletState } returns kotlinx.coroutines.flow.MutableStateFlow(app.aroundtheblock.wallet.core.WalletState.Unlocked)
    }
    if (pinHeld) it.onCurrentPinVerified()
}
