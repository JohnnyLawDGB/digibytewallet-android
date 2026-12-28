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
 *
 * wallet_spend_not_taken (PR 343 final review): 1 when tx spends a coin of this wallet (an output of a transaction the
 * wallet holds, to its address) and the wallet does NOT hold tx as one of its own. registerSend asks it once the gate
 * has let tx pass and wallet_holds_own said no: such a send is one the wallet should have taken (the own-send
 * registration takes every send of its coins the gate lets pass) and did not -- the copy's allocation failed, or a
 * kept non-wallet record of the hash made the registration a no-op. Published, it would spend the wallet's coin with
 * nothing of it in the saved set, so registerSend refuses it (-1) instead of answering "not own, publish" (2).
 * WALLET_SPEND_NOT_TAKEN_UNFIXED=1 (by VALUE) is send_order_bridge_kat's comparison arm: the answer before that review
 * (never "not taken", so any such send answered "not own"). That suite drives NativeBridge_registerSend itself.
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

#ifndef WALLET_SPEND_NOT_TAKEN_UNFIXED
#define WALLET_SPEND_NOT_TAKEN_UNFIXED 0
#endif

static inline int wallet_spend_not_taken(BRWallet *wallet, const BRTransaction *tx)
{
#if WALLET_SPEND_NOT_TAKEN_UNFIXED
    (void)wallet; (void)tx;
    return 0;
#else
    BRSendGateTxAnswer a = BRWalletSendGateForTx(wallet, tx);   /* one hold of the wallet lock */
    return a.spendsWalletCoin && ! a.held;
#endif
}

#endif /* WALLET_HOLDS_OWN_H */
