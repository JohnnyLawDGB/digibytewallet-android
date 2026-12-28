package app.aroundtheblock.wallet.core.digiid

import app.aroundtheblock.wallet.core.model.DigiIdRequest
import app.aroundtheblock.wallet.core.model.DigiIdResult

/**
 * A login as the approval screen makes it (U3): the address is asked for, shown, and the approval carries
 * it. For the tests whose subject is something else than that address. When no address can be shown the
 * screen has no approval to make; here the login is still attempted, with an address no wallet has, so a
 * test of a refusal sees the manager's own answer.
 */
suspend fun DigiIdManager.authenticateAsShown(request: DigiIdRequest): DigiIdResult =
    authenticate(request, (shownIdentity(request) as? DigiIdSigner.Shown.Address)?.address ?: "")
