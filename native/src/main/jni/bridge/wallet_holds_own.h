#ifndef WALLET_HOLDS_OWN_H
#define WALLET_HOLDS_OWN_H

/*
 * wallet_holds_own: 1 when the wallet holds a record of tx's hash as ONE OF ITS OWN transactions (TX-QUEUE PR 4,
 * review 9).
 *
 * BRWalletTransactionForHash cannot answer this: it looks in every record the wallet keeps, and that includes the
 * unconfirmed non-wallet transactions it keeps for its validity checks (a TRUSTED registration of a send whose coin
 * the wallet does not know yet is kept that way). Read as "held", such a record made placeInFlightSend answer
 * "placed" for a send the wallet did not take as its own: the in-flight record was then deleted at the next poll
 * (heldTransactionHeight, which asks the gate, read -1), the send was never offered again, and the gate opened at
 * the tip while the send was unconfirmed on the network. The answer here is the send gate's (BRSendGateTxAnswer.held,
 * read under the wallet lock), the one heldTransactionHeight and the gate itself use.
 *
 * tx is never kept: it may be the caller's own parsed copy. Caller holds PEER_GUARD (g_wallet stays loaded).
 *
 * MACRO CONVENTION: WALLET_HOLDS_OWN_UNFIXED is tested by VALUE (#if); =1 is in_flight_record_kat's comparison arm
 * (the answer review 9 found: any record of the hash).
 */

#include <stddef.h>
#include "BRWallet.h"
#include "BRTransaction.h"
#include "BRSendGate.h"

#ifndef WALLET_HOLDS_OWN_UNFIXED
#define WALLET_HOLDS_OWN_UNFIXED 0
#endif

static inline int wallet_holds_own(BRWallet *wallet, const BRTransaction *tx)
{
#if WALLET_HOLDS_OWN_UNFIXED
    return BRWalletTransactionForHash(wallet, tx->txHash) != NULL;
#else
    return BRWalletSendGateForTx(wallet, tx).held != 0;
#endif
}

#endif /* WALLET_HOLDS_OWN_H */
