package app.aroundtheblock.wallet.ui.asset

import app.aroundtheblock.wallet.core.TxResult
import app.aroundtheblock.wallet.core.send.SendFailure
import app.aroundtheblock.wallet.ui.KotlinSourceGate
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PR 343 review 10 (design 5.6): an asset send that was taken back, but whose saved copy the wallet could not
 * confirm is gone, may still go out at the next start. The screen must not call it "Send failed" (the user then
 * sends the asset again), must say so in the user's language, and must not re-arm the form.
 */
class AssetSendUnsureTest {

    @Test fun `an unsure take-back is its own state, not a failure`() {
        val state = assetSendStateOf(TxResult.Error(SendFailure.UNSURE_REASON))
        assertEquals(AssetViewModel.SendState.Unsure(heldAlready = false), state)
        assertEquals("a send the wallet held already has its own words",
            AssetViewModel.SendState.Unsure(heldAlready = true), assetSendStateOf(TxResult.Error(SendFailure.HELD_ALREADY_REASON)))
    }

    @Test fun `a plain failure stays a failure`() {
        assertEquals(
            AssetViewModel.SendState.Failure("Broadcast failed — check peer connection"),
            assetSendStateOf(TxResult.Error("Broadcast failed — check peer connection")),
        )
    }

    @Test fun `the screen says it may still go out, in the user's language, and shows no form`() {
        val f = File("src/main/java/app/aroundtheblock/wallet/ui/asset/AssetSendScreen.kt")
        val code = KotlinSourceGate.of(f.readText()).code.replace(Regex("""\s+"""), " ")
        val branch = code.indexOf("is AssetViewModel.SendState.Unsure -> SendResultBanner(")
        assertTrue("the screen has no branch for an unsure send", branch >= 0)
        val end = code.indexOf("onDismiss", branch)
        val body = code.substring(branch, end)
        assertTrue(body, body.contains("title = stringResource(R.string.send_fail_unsure_title)"))
        assertTrue(body, body.contains("detail = stringResource(if (s.heldAlready) R.string.send_fail_held_already else R.string.send_fail_unsure)"))
        assertTrue(
            "an unsure send must end the screen like a sent one",
            code.contains("sendMayHaveGone = sendState is AssetViewModel.SendState.Unsure"),
        )
    }
}
