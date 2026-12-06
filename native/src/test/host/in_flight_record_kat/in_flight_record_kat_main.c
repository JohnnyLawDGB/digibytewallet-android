/*
 * Host KAT: TX-QUEUE D7, the in-flight record of a wallet above the 100,000-record checkpoint limit
 * (design 5.6, "How the in-flight record is loaded", option A as corrected).
 *
 * Such a wallet saves its one send in flight in a record of its own (Kotlin InFlightSend). At the next start:
 *   appended_held      the send, appended LAST to the checkpoint blob (the format of BRSavedTransactions.h, as
 *                      InFlightSend.appendLast writes it), read by the bridge's reader and built by the
 *                      production constructor (BRWalletOpenWithKeys), is one of the wallet's own transactions
 *                      although the wallet knows neither its coin nor its change address; the gate stays
 *                      closed (history complete is off in a new wallet object, TX-CORE-4).
 *   placed_later       with no checkpoint record to put before it, the wallet is built without it; the plain
 *                      (trusted) registration placeInFlightSend makes keeps it "not mine" while its coin is
 *                      unknown, and takes it in as the wallet's own once the scan has brought the coin in.
 *
 *   placed_answer      what NativeBridge_placeInFlightSend ANSWERS, through the bridge's own test (wallet_holds_own.h)
 *                      in the bridge's order (already own? register trusted, answer): offered before its coin is
 *                      known, the send is kept only as a non-wallet record and the answer is 1 (not placed, so
 *                      InFlightSend offers it again); offered again once the coin is known, it is taken in as the
 *                      wallet's own and the answer is 0; at the tip the gate then waits on it (review 9).
 *
 *   register_not_taken NativeBridge_registerSend's answer past the registration, through the bridge's own tests (the
 *                      gate's refusal, wallet_holds_own, wallet_spend_not_taken) in the bridge's order. The gate is
 *                      open. A send of the wallet's coin that the wallet did NOT take (the own-send copy's allocation
 *                      failed) must answer -1 (refused, nothing published), never 2 ("not own": published with nothing
 *                      of it saved); a send of a coin the wallet does not know answers 2; the same send once taken
 *                      answers 0 (PR 343 final review).
 *
 * Comparison arm -DWALLET_SPEND_NOT_TAKEN_UNFIXED=1 (the bridge before that review: no not-taken test): it MUST fail
 * register_not_taken (the not-taken send answers 2) and pass the other three.
 *
 * Comparison arm -DWALLET_HOLDS_OWN_UNFIXED=1 (the bridge's test before review 9, "any record of the hash"): it MUST
 * fail placed_answer -- the first offer answers "placed", the second returns early without registering, the send is
 * never the wallet's own and the gate opens while it is unconfirmed -- and pass the other two.
 *
 * Comparison arm -DIN_FLIGHT_KAT_RED_REGISTER_AFTER (the order the fifth revision of the design proposed): the
 * checkpoint is loaded alone and the send registered after the build. It MUST fail appended_held: the send is
 * kept as "not mine", the gate does not see it, and its coin reads as unspent.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#include "BRWallet.h"
#include "BRWalletOpen.h"
#include "BRTransaction.h"
#include "BRBIP39Mnemonic.h"
#include "BRAddress.h"
#include "BRSendGate.h"
#include "saved_transactions_deserialize.h"
#include "wallet_holds_own.h"

static int g_fail = 0;
static void check(int cond, const char *what)
{
    printf("   %s: %s\n", cond ? "PASS" : "FAIL", what);
    if (! cond) g_fail++;
}

static const char *kMnemonic =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
static const uint8_t kJunk[2] = { 0x01, 0x51 };
static uint8_t g_seed[64];
static BRWalletMasterKeys g_keys;
static uint32_t g_ts = 1784980000;
static BRWallet *g_signer;   /* the same keys; registers nothing; signs the fixture and lists far addresses */

#define H0 700000u

static BRTransaction *mkPay(const char *addr, uint8_t tag, uint32_t height)
{
    uint8_t spk[64];
    size_t len = BRAddressScriptPubKey(spk, sizeof(spk), addr);
    BRTransaction *tx = BRTransactionNew();
    UInt256 prev;

    memset(prev.u8, tag, sizeof(prev.u8));
    BRTransactionAddInput(tx, prev, 0, 0, NULL, 0, kJunk, sizeof(kJunk), kJunk, 0, TXIN_SEQUENCE);
    BRTransactionAddOutput(tx, 100000000ULL, spk, len);
    {
        uint8_t d[BRTransactionSerialize(tx, NULL, 0)];
        size_t n = BRTransactionSerialize(tx, d, sizeof(d));
        BRTransaction *t = BRTransactionParseSigned(d, n);
        if (t) { tx->txHash = t->txHash; tx->wtxHash = t->wtxHash; BRTransactionFree(t); }
    }
    tx->blockHeight = height;
    tx->timestamp = g_ts++;
    return tx;
}

/* coin:0 to `spk`, signed with the wallet's key. */
static BRTransaction *mkSpend(const BRTransaction *coin, const uint8_t *spk, size_t len)
{
    BRTransaction *tx = BRTransactionNew();

    BRTransactionAddInput(tx, coin->txHash, 0, coin->outputs[0].amount, coin->outputs[0].script,
                          coin->outputs[0].scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
    BRTransactionAddOutput(tx, 99000000ULL, spk, len);
    if (BRWalletSignTransaction(g_signer, tx, 0, g_seed, sizeof(g_seed)) != 1 || ! BRTransactionIsSigned(tx)) {
        check(0, "setup: the send is signed");
    }
    tx->blockHeight = TX_UNCONFIRMED;
    tx->timestamp = g_ts++;
    return tx;
}

/* One record of the checkpoint format: [u32 size][u32 height][u32 timestamp][network bytes]. */
static size_t putRecord(uint8_t *out, const BRTransaction *tx, uint32_t height)
{
    size_t n = BRTransactionSerialize(tx, NULL, 0);
    UInt32SetLE(out, (uint32_t)n);
    UInt32SetLE(out + 4, height);
    UInt32SetLE(out + 8, tx->timestamp);
    BRTransactionSerialize(tx, out + 12, n);
    return 12 + n;
}

static int isWalletTx(BRWallet *w, UInt256 h)
{
    size_t n = BRWalletTransactions(w, NULL, 0), r = 0;
    BRTransaction **txs = calloc(n + 1, sizeof(*txs));

    n = BRWalletTransactions(w, txs, n);
    for (size_t i = 0; i < n; i++) if (UInt256Eq(txs[i]->txHash, h)) r = 1;
    free(txs);
    return (int)r;
}

/* Hands the records the bridge's reader parsed to the production constructor, as restoreWalletFromBytes does:
 * the wallet takes the records it keeps; the rest are released here. */
static BRWallet *openFrom(const uint8_t *blob, size_t len, size_t *loadedOut)
{
    BRTransaction **txs = NULL;
    size_t loaded = deserialize_saved_transactions_guarded(blob, len, &txs);
    BRWallet *w = BRWalletOpenWithKeys(txs, loaded, g_keys);

    *loadedOut = loaded;
    for (size_t i = 0; i < loaded; i++) {
        if (txs[i] && w && BRWalletTransactionForHash(w, txs[i]->txHash) != txs[i]) BRTransactionFree(txs[i]);
        else if (txs[i] && ! w) BRTransactionFree(txs[i]);
    }
    free(txs);
    return w;
}

/* The far coin (segwit index 350) and its send with change to index 380: beyond a fresh wallet's window. */
static void fixture(BRTransaction **ckpt, BRTransaction **farCoin, BRTransaction **send, char change[75])
{
    BRAddress far[400];
    uint8_t spk[64];
    size_t len;

    BRWalletUnusedAddrs(g_signer, far, 400, 0, 1);
    *ckpt = mkPay(far[0].s, 0x20, H0);
    *farCoin = mkPay(far[350].s, 0x21, H0 + 1);
    len = BRAddressScriptPubKey(spk, sizeof(spk), far[380].s);
    *send = mkSpend(*farCoin, spk, len);
    strncpy(change, far[380].s, 74); change[74] = '\0';
}

static void scenario_appended_held(void)
{
    BRTransaction *ckpt, *farCoin, *send;
    char change[75];
    uint8_t blob[4096];
    size_t len = 4, loaded = 0;
    UInt256 sh;
    BRWallet *w;

    fixture(&ckpt, &farCoin, &send, change);
    sh = send->txHash;
    len += putRecord(blob + len, ckpt, H0);
#ifndef IN_FLIGHT_KAT_RED_REGISTER_AFTER
    len += putRecord(blob + len, send, TX_UNCONFIRMED);   /* appended LAST, as InFlightSend.appendLast does */
    UInt32SetLE(blob, 2);
#else
    UInt32SetLE(blob, 1);
#endif
    w = openFrom(blob, len, &loaded);
    check(w != NULL, "the wallet is built");
    if (! w) goto out;
#ifdef IN_FLIGHT_KAT_RED_REGISTER_AFTER
    {
        BRTransaction *later = BRTransactionCopy(send);
        BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;
        BRWalletRegisterTransactionOutcome(w, later, BR_WALLET_REGISTER_TRUSTED, &held);
        if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(later);
    }
#endif
    check(! BRWalletContainsAddress(w, change), "the wallet does not know the send's change address");
    check(isWalletTx(w, sh), "the send is one of the wallet's own transactions");
    /* Its coin is not known until the scan brings it in, so it may not yet close the gate by its own content
     * (design 5.6 rule 5). It does not need to: "history complete" is off until the tip (place 3). */
    check(! BRWalletHistoryComplete(w), "history complete is off in the wallet just built (the gate is closed)");
    BRWalletFree(w);
out:
    BRTransactionFree(ckpt);
    BRTransactionFree(farCoin);
    BRTransactionFree(send);
}

static void scenario_placed_later(void)
{
    BRTransaction *ckpt, *farCoin, *send, *offer;
    char change[75];
    UInt256 sh;
    BRWallet *w = BRWalletOpenWithKeys(NULL, 0, g_keys);   /* no checkpoint record to put before the send */
    BRWalletRegisterOutcome held;

    fixture(&ckpt, &farCoin, &send, change);
    sh = send->txHash;
    BRTransactionFree(ckpt);

    /* placeInFlightSend: a plain trusted registration of the saved bytes, unconfirmed. */
    offer = BRTransactionCopy(send);
    held = BR_WALLET_REGISTER_REFUSED;
    BRWalletRegisterTransactionOutcome(w, offer, BR_WALLET_REGISTER_TRUSTED, &held);
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(offer);
    check(! isWalletTx(w, sh), "offered before its coin is known: not placed (kept as \"not mine\", or not kept)");

    /* The scan brings the coin in: the window grows past it and its block is delivered. */
    BRWalletUnusedAddrs(w, NULL, 400, 0, 1);
    held = BR_WALLET_REGISTER_REFUSED;
    BRWalletRegisterTransactionOutcome(w, farCoin, BR_WALLET_REGISTER_CHECKED, &held);
    check(held == BR_WALLET_REGISTER_KEPT, "setup: the scan registers the coin");
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(farCoin);

    offer = BRTransactionCopy(send);
    held = BR_WALLET_REGISTER_REFUSED;
    BRWalletRegisterTransactionOutcome(w, offer, BR_WALLET_REGISTER_TRUSTED, &held);
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(offer);
    check(isWalletTx(w, sh), "offered again once its coin is known: placed, one of the wallet's own transactions");
    BRWalletFree(w);
    BRTransactionFree(send);
}

/* NativeBridge_placeInFlightSend's body past the parse (jni_transaction.c), with the bridge's own test of "placed". */
static int bridgePlace(BRWallet *w, const BRTransaction *saved)
{
    BRTransaction *tx = BRTransactionCopy(saved), *probe;
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;
    int answer;

    if (wallet_holds_own(w, tx)) { BRTransactionFree(tx); return 0; }   /* placed already */
    tx->blockHeight = TX_UNCONFIRMED;
    probe = BRTransactionCopy(tx);
    if (! probe) { BRTransactionFree(tx); return 1; }
    BRWalletRegisterTransactionOutcome(w, tx, BR_WALLET_REGISTER_TRUSTED, &held);
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(tx);
    answer = wallet_holds_own(w, probe) ? 0 : 1;
    BRTransactionFree(probe);
    return answer;
}

static void scenario_placed_answer(void)
{
    BRTransaction *ckpt, *farCoin, *send;
    char change[75];
    UInt256 sh;
    BRWallet *w = BRWalletOpenWithKeys(NULL, 0, g_keys);   /* no checkpoint record to put before the send */
    BRWalletRegisterOutcome held;
    int answer;

    fixture(&ckpt, &farCoin, &send, change);
    sh = send->txHash;
    BRTransactionFree(ckpt);

    answer = bridgePlace(w, send);
    check(BRWalletTransactionForHash(w, sh) != NULL, "setup: the first offer leaves a kept non-wallet record of the send");
    check(answer == 1, "offered before its coin is known: the bridge answers 1 (not placed), so it is offered again");
    check(! BRWalletSendGateForTx(w, send).held, "...and the gate (heldTransactionHeight's reader) agrees: not held");

    BRWalletUnusedAddrs(w, NULL, 400, 0, 1);
    held = BR_WALLET_REGISTER_REFUSED;
    BRWalletRegisterTransactionOutcome(w, farCoin, BR_WALLET_REGISTER_CHECKED, &held);
    check(held == BR_WALLET_REGISTER_KEPT, "setup: the scan registers the coin");
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(farCoin);

    answer = bridgePlace(w, send);
    check(answer == 0, "offered again once its coin is known: the bridge answers 0 (placed)");
    check(isWalletTx(w, sh), "...and the send is one of the wallet's own transactions");
    { BRSendGateTxAnswer a = BRWalletSendGateForTx(w, send); check(a.held && a.heldValid, "...held and valid: the poll keeps it"); }

    BRWalletSetHistoryComplete(w);
    { BRSendGateAnswer g = BRWalletSendGate(w);
      check(g.state == BR_SEND_GATE_WAITING && UInt256Eq(g.txHash, sh), "at the tip the gate waits on the unconfirmed send"); }
    BRWalletFree(w);
    BRTransactionFree(send);
}

/* NativeBridge_registerSend's answer past the parse, the registration and the release of the reservation
 * (jni_transaction.c): 1 refused by the gate, 0 held, -1 a send of the wallet's coin not taken, 2 not own. */
static int bridgeRegisterAnswer(BRWallet *w, const BRTransaction *tx)
{
    BRSendGateTxAnswer a = BRWalletSendGateForTx(w, tx);   /* _ownSendGateRefused */

    if (! a.held && a.verdict != BR_SEND_GATE_TX_MAY_START) return 1;
    if (wallet_holds_own(w, tx)) return 0;
    if (wallet_spend_not_taken(w, tx)) return -1;
    return 2;
}

static void scenario_register_not_taken(void)
{
    BRTransaction *ckpt, *farCoin, *send, *unknownCoin, *foreign, *copy;
    char change[75];
    BRAddress far[400];
    uint8_t spk[64];
    size_t len;
    BRWallet *w = BRWalletOpenWithKeys(NULL, 0, g_keys);
    BRWalletRegisterOutcome held;

    fixture(&ckpt, &farCoin, &send, change);
    BRTransactionFree(ckpt);
    BRWalletUnusedAddrs(g_signer, far, 400, 0, 1);
    unknownCoin = mkPay(far[390].s, 0x22, H0 + 2);   /* the signer's key, never registered: the wallet does not know it */
    len = BRAddressScriptPubKey(spk, sizeof(spk), far[0].s);
    foreign = mkSpend(unknownCoin, spk, len);

    BRWalletUnusedAddrs(w, NULL, 400, 0, 1);
    held = BR_WALLET_REGISTER_REFUSED;
    BRWalletRegisterTransactionOutcome(w, farCoin, BR_WALLET_REGISTER_CHECKED, &held);
    check(held == BR_WALLET_REGISTER_KEPT, "setup: the scan registers the coin");
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(farCoin);
    BRWalletSetHistoryComplete(w);
    check(BRWalletSendGate(w).state == BR_SEND_GATE_OPEN, "setup: the gate is open");

    /* the own-send registration did not take the copy (its allocation failed): nothing registered */
    { BRSendGateTxAnswer a = BRWalletSendGateForTx(w, send);
      check(a.spendsWalletCoin && ! a.held && a.verdict == BR_SEND_GATE_TX_MAY_START,
            "setup: the send spends the wallet's coin, is not held, and the gate lets it pass (the reachable state)"); }
    check(bridgeRegisterAnswer(w, send) == -1,
          "a send of the wallet's coin the wallet did not take: -1 (refused, nothing published), not 2 (published unsaved)");

    check(! BRWalletSendGateForTx(w, foreign).spendsWalletCoin, "setup: the foreign send spends no coin of the wallet");
    check(bridgeRegisterAnswer(w, foreign) == 2, "a send of a coin the wallet does not know: 2 (not own, published as before)");

    copy = BRTransactionCopy(send);
    held = BR_WALLET_REGISTER_REFUSED;
    BRWalletRegisterTransactionOutcome(w, copy, BR_WALLET_REGISTER_OWN_SEND, &held);
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(copy);
    check(bridgeRegisterAnswer(w, send) == 0, "the same send once the wallet took it: 0 (held)");

    BRWalletFree(w);
    BRTransactionFree(send);
    BRTransactionFree(unknownCoin);
    BRTransactionFree(foreign);
}

int main(int argc, char *argv[])
{
    const char *which = argc > 1 ? argv[1] : "";

    BRBIP39DeriveKey(g_seed, kMnemonic, NULL);
    g_keys = BRWalletMasterKeysFromSeed(g_seed, sizeof(g_seed));
    g_signer = BRWalletNew(NULL, 0, g_keys.bip84);
    if (strcmp(which, "appended_held") == 0) { printf("== appended_held\n"); scenario_appended_held(); }
    else if (strcmp(which, "placed_later") == 0) { printf("== placed_later\n"); scenario_placed_later(); }
    else if (strcmp(which, "placed_answer") == 0) { printf("== placed_answer\n"); scenario_placed_answer(); }
    else if (strcmp(which, "register_not_taken") == 0) { printf("== register_not_taken\n"); scenario_register_not_taken(); }
    else { printf("unknown scenario '%s'\n", which); return 2; }
    BRWalletFree(g_signer);
    printf("RESULT %s %s\n", which, g_fail ? "fail" : "pass");
    return g_fail ? 1 : 0;
}
