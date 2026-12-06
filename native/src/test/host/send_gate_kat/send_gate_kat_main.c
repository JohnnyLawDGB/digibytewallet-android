/*
 * Host KAT: the send gate (TX-QUEUE, core part).
 *
 * The rule: no new send from this wallet starts while a send from this wallet has fewer than 3
 * confirmations proven by the wallet's own sync, and none starts while the wallet's history is not
 * complete. It is one function in the core (BRSendGate.h, BRWallet.c) read in three places:
 *   G1  the signer         BRSignedSpendGate               (BRSpendGate.h)
 *   G2  the registration   BR_WALLET_REGISTER_OWN_SEND     (BRWallet.c, before the insert and the promote)
 *   G3  the publish        BRPeerManagerPublishTx / StemPublishTx, _peerRequestedTx, _peerHasTx
 *
 * One scenario per run (argv[1]); run.sh runs every scenario on every arm. The shipped arm passes
 * all of them, under AddressSanitizer, UndefinedBehaviorSanitizer and LeakSanitizer. Each comparison
 * arm (-DSEND_GATE_RED_...) must fail exactly the scenarios run.sh lists for it and pass the rest.
 *
 * The sends here are real: built on a coin the wallet holds and signed with the wallet's key, so the
 * checked registration (a peer's relay, another device's send) accepts them.
 *
 * BRPeer.c and BRPeerManager.c are #included (the handlers are file-static), as in
 * publish_list_ownership_kat; run.sh keeps both off the link line.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <time.h>
#include <pthread.h>
#include <unistd.h>

#include "BRWallet.h"
#include "BRTransaction.h"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"
#include "BRAddress.h"
#include "BRSendGate.h"
#include "BRSpendGate.h"
#include "BRWalletSend.h"
#include "BRCoinReservation.h"

int __asan_address_is_poisoned(void const volatile *addr);

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup
#include "BRPeerManager.c"

/* The refusal hook (run.sh builds every arm with -DSEND_GATE_KAT_REFUSAL_HOOK): called by the two publish
 * entries right after they release the manager lock on a refusal, where another thread could act. When armed
 * by a scenario it removes one transaction from the wallet, once. */
static BRWallet *g_hookWallet = NULL;
static UInt256 g_hookHash;
static int g_hookRan = 0;
void send_gate_kat_refusal_hook(BRPeerManager *manager)
{
    (void)manager;
    if (! g_hookWallet) return;
    BRWallet *w = g_hookWallet;
    g_hookWallet = NULL;
    g_hookRan++;
    BRWalletRemoveTransaction(w, g_hookHash);
}

static int g_fail = 0;
static void check(int cond, const char *what)
{
    printf("   %s: %s\n", cond ? "PASS" : "FAIL", what);
    if (! cond) g_fail++;
}

static const char *kMnemonic =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
static const uint8_t kJunk[2] = { 0x01, 0x51 };   /* not a signature */
/* a script no wallet key has */
static const uint8_t kOther[22] = { 0x00, 0x14, 0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,
                                    0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66 };
static uint8_t g_seed[64];
static BRMasterPubKey g_mpk;
static uint32_t g_ts = 1784980000;
/* The same keys as every wallet here; registers nothing. Signs the fixtures' spends and lists addresses
 * beyond a fresh wallet's window (its own window only ever grows). */
static BRWallet *g_signer = NULL;

#define H0 700000u   /* the wallet-only scenarios' base height */

static BRWallet *mkWallet(void) { return BRWalletNew(NULL, 0, g_mpk); }

/* A payment of 1 DGB to `addr` from a coin nobody here holds. */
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
    tx->timestamp = (height == TX_UNCONFIRMED) ? 0 : g_ts++;
    return tx;
}

/* Registers a caller-owned object with `mode`; releases it when the wallet did not take it. */
static BRWalletRegisterOutcome reg(BRWallet *w, BRTransaction *tx, BRWalletRegisterCheck mode)
{
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;

    BRWalletRegisterTransactionOutcome(w, tx, mode, &held);
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(tx);
    return held;
}

/* A confirmed receive of 1 DGB to the wallet's next unused segwit address. Returns the wallet's record. */
static BRTransaction *addCoin(BRWallet *w, uint8_t tag, uint32_t height)
{
    BRAddress a;
    BRTransaction *tx;

    BRWalletUnusedAddrs(w, &a, 1, 0, 1);
    tx = mkPay(a.s, tag, height);
    if (reg(w, tx, BR_WALLET_REGISTER_CHECKED) != BR_WALLET_REGISTER_KEPT) { check(0, "setup: the coin registers"); return NULL; }
    return tx;
}

/* Spends coin:0 to `spk`, signed with the wallet's key (`gap`: how far the signer's address window reaches). */
static BRTransaction *mkSpendEx(const BRTransaction *coin, const uint8_t *spk, size_t len, uint64_t amt, uint32_t gap,
                                uint8_t foreignTag)
{
    BRTransaction *tx = BRTransactionNew();
    int ok;

    if (gap) BRWalletUnusedAddrs(g_signer, NULL, gap, 0, 1);
    BRTransactionAddInput(tx, coin->txHash, 0, coin->outputs[0].amount, coin->outputs[0].script,
                          coin->outputs[0].scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
    if (foreignTag) {   /* a second input from a coin nobody here holds, carrying its own (junk) scriptSig */
        UInt256 prev;

        memset(prev.u8, foreignTag, sizeof(prev.u8));
        BRTransactionAddInput(tx, prev, 0, 0, NULL, 0, kJunk, sizeof(kJunk), kJunk, 0, TXIN_SEQUENCE);
    }
    BRTransactionAddOutput(tx, amt, spk, len);
    ok = BRWalletSignTransaction(g_signer, tx, 0, g_seed, sizeof(g_seed)) == 1 && BRTransactionIsSigned(tx);
    if (! ok) { BRTransactionFree(tx); check(0, "setup: the spend is signed"); return NULL; }
    tx->blockHeight = TX_UNCONFIRMED;
    tx->timestamp = g_ts++;
    return tx;
}

static BRTransaction *mkSpendGap(const BRTransaction *coin, const uint8_t *spk, size_t len, uint64_t amt, uint32_t gap)
{
    return mkSpendEx(coin, spk, len, amt, gap, 0);
}

/* A send of this wallet: coin:0 to a script that is not the wallet's. */
static BRTransaction *mkSend(const BRTransaction *coin, uint64_t amt)
{
    return mkSpendGap(coin, kOther, sizeof(kOther), amt, 0);
}

/* A sweep of another phrase's coin: no wallet input, paid to the wallet. */
static BRTransaction *mkForeignSweep(BRWallet *w, uint8_t tag)
{
    BRAddress a;

    BRWalletUnusedAddrs(w, &a, 1, 0, 1);
    return mkPay(a.s, tag, TX_UNCONFIRMED);
}

static void confirmAt(BRWallet *w, UInt256 h, uint32_t height)
{
    BRWalletUpdateTransactions(w, &h, 1, height, g_ts++);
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

static int isHeld(BRWallet *w, UInt256 h) { return BRWalletTransactionForHash(w, h) != NULL; }

static int gateIs(BRWallet *w, BRSendGateState state)
{
    return BRWalletSendGate(w).state == state;
}

static int gateWaitsFor(BRWallet *w, UInt256 h, uint32_t confirmations)
{
    BRSendGateAnswer a = BRWalletSendGate(w);

    return a.state == BR_SEND_GATE_WAITING && UInt256Eq(a.txHash, h) && a.confirmations == confirmations;
}

/* A wallet whose platform said its history is complete, with `n` confirmed coins well below the tip. */
static BRWallet *armedWallet(BRTransaction *coins[], size_t n)
{
    BRWallet *w = mkWallet();

    /* Stated before the coins arrive: the gate is enforced from creation (TX-CORE-4), so this is the order a
     * platform that loads a complete history follows, and the coins' registration meets an open gate. */
    BRWalletSetHistoryComplete(w);
    for (size_t i = 0; i < n; i++) coins[i] = addCoin(w, (uint8_t)(0x10 + i), H0 + (uint32_t)i);
    BRWalletSetBlockHeight(w, H0 + 50);
    return w;
}

/* ---- count_guard: the count, and the guard against a mark below the height ------------------- */
static void scenario_count_guard(void)
{
    check(BRSendGateConfirmations(TX_UNCONFIRMED, 900000) == 0, "no height: 0 confirmations");
    check(BRSendGateConfirmations(100, 100) == 1, "height == mark: 1");
    check(BRSendGateConfirmations(100, 102) == 3, "mark two above the height: 3");
    check(BRSendGateConfirmations(100, 98) == 0, "the mark below the height reads 0, not a wrapped count");
    check(BRSendGateConfirmations(100, 0) == 0, "a mark of 0 below a height reads 0");
    check(! BRSendGateSettled(100, 98), "a mark below the height is not settled");
    check(BRSendGateConfirmations(0, UINT32_MAX) == UINT32_MAX, "the + 1 does not wrap to 0 either");
    check(BRSendGateConfirmations(0xFFFFFFF0u, UINT32_MAX) == 0, "a value above the unconfirmed stamp is not a height: 0");
}

/* ---- count_three: 3 is the number ------------------------------------------------------------ */
static void scenario_count_three(void)
{
    check(BR_SEND_GATE_CONFIRMATIONS == 3, "the constant is 3");
    check(! BRSendGateSettled(TX_UNCONFIRMED, 500), "0 confirmations: not settled");
    check(! BRSendGateSettled(100, 100), "1 confirmation: not settled");
    check(! BRSendGateSettled(100, 101), "2 confirmations: not settled");
    check(BRSendGateSettled(100, 102), "3 confirmations: settled");
}

/* ---- closed_012_open_3: the wallet's gate against a send of its own --------------------------- */
static void scenario_closed_012_open_3(void)
{
    BRTransaction *c[2];
    BRWallet *w = armedWallet(c, 2);
    BRTransaction *S = mkSend(c[0], 99000000ULL);
    UInt256 s = S->txHash;

    check(gateIs(w, BR_SEND_GATE_OPEN), "confirmed coins only: the gate is open");
    check(BRWalletSendGate(w).enforced == 1, "the platform stated the history: the gate is enforced");
    check(reg(w, S, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "the first send is taken");
    check(gateWaitsFor(w, s, 0), "0 confirmations: closed, naming the send and its count");
    confirmAt(w, s, H0 + 100);
    check(gateWaitsFor(w, s, 1), "1 confirmation: closed");
    BRWalletSetBlockHeight(w, H0 + 101);
    check(gateWaitsFor(w, s, 2), "2 confirmations: closed");
    BRWalletSetBlockHeight(w, H0 + 102);
    check(gateIs(w, BR_SEND_GATE_OPEN), "3 confirmations: open");
    check(UInt256IsZero(BRWalletSendGate(w).txHash) && BRWalletSendGate(w).confirmations == 0, "an open gate names no send");
    BRWalletFree(w);
}

/* ---- g2_refuses: a refused registration leaves nothing in the wallet -------------------------- */
static void scenario_g2_refuses(void)
{
    BRTransaction *c[2];
    BRWallet *w = armedWallet(c, 2);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *T = mkSend(c[1], 98000000ULL), *T2;
    UInt256 s = S->txHash, t = T->txHash;
    BRSendGateTxAnswer a;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    confirmAt(w, s, H0 + 100);   /* 1 confirmation */
    a = BRWalletSendGateForTx(w, T);
    check(a.spendsWalletCoin && ! a.held && a.verdict == BR_SEND_GATE_TX_WAIT, "the second send: spends a wallet coin, not held, must wait");
    check(a.gate.state == BR_SEND_GATE_WAITING && UInt256Eq(a.gate.txHash, s), "its answer names the send it waits for");
    T2 = BRTransactionCopy(T);
    check(reg(w, T2, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED, "registered as an own send while closed: GATE_CLOSED");
    check(! isHeld(w, t), "the wallet holds no record of it, not even as a non-wallet tx");
    check(! BRWalletOutpointSpent(w, c[1]->txHash, 0), "its coin is not spent in the wallet");
    check(BRWalletRegisterOwnSend(w, T) == BR_OWN_SEND_GATE_CLOSED, "BRWalletRegisterOwnSend's verdict: gate closed");
    check(! isHeld(w, t), "and the wallet still holds nothing of it");
    BRWalletSetBlockHeight(w, H0 + 102);   /* 3 confirmations */
    check(BRWalletRegisterOwnSend(w, T) == BR_OWN_SEND_HELD, "once the first send has 3: the verdict is held");
    check(isWalletTx(w, t), "and the wallet holds it as its own");
    check(BRWalletRegisterOwnSend(w, T) == BR_OWN_SEND_ALREADY_HELD, "registered again: already held");
    check(gateWaitsFor(w, t, 0), "the gate now waits for the second send");
    BRTransactionFree(T);
    BRWalletFree(w);
}

/* ---- two_at_once: of two sends registered in the same instant exactly one is held -------------- */
typedef struct { BRWallet *w; BRTransaction *tx; pthread_barrier_t *go; BRWalletRegisterOutcome out; } RaceArg;
static void *raceThread(void *p)
{
    RaceArg *a = p;

    pthread_barrier_wait(a->go);
    a->out = reg(a->w, a->tx, BR_WALLET_REGISTER_OWN_SEND);
    return NULL;
}

static void scenario_two_at_once(void)
{
    int exactlyOne = 1, loserGone = 1, closedVerdict = 1;

    for (int round = 0; round < 6; round++) {
        BRTransaction *c[2];
        BRWallet *w = armedWallet(c, 2);
        pthread_barrier_t go;
        pthread_t th[2];
        RaceArg a[2];
        UInt256 h[2];

        pthread_barrier_init(&go, NULL, 2);
        for (int i = 0; i < 2; i++) {
            a[i].w = w; a[i].go = &go; a[i].out = BR_WALLET_REGISTER_REFUSED;
            a[i].tx = mkSend(c[i], 99000000ULL - (uint64_t)i);
            h[i] = a[i].tx->txHash;
        }
        for (int i = 0; i < 2; i++) pthread_create(&th[i], NULL, raceThread, &a[i]);
        for (int i = 0; i < 2; i++) pthread_join(th[i], NULL);
        pthread_barrier_destroy(&go);

        int kept = (a[0].out == BR_WALLET_REGISTER_KEPT) + (a[1].out == BR_WALLET_REGISTER_KEPT);
        int closed = (a[0].out == BR_WALLET_REGISTER_GATE_CLOSED) + (a[1].out == BR_WALLET_REGISTER_GATE_CLOSED);
        if (kept != 1) exactlyOne = 0;
        if (closed != 1) closedVerdict = 0;
        for (int i = 0; i < 2; i++) if (a[i].out != BR_WALLET_REGISTER_KEPT && isHeld(w, h[i])) loserGone = 0;
        BRWalletFree(w);
    }
    check(exactlyOne, "6 rounds, two threads: exactly one of the two sends is held each time");
    check(closedVerdict, "the other's verdict is GATE_CLOSED each time");
    check(loserGone, "and the wallet never holds the other");
}

/* ---- reorg: a reorg closes the gate again and lowers the mark ---------------------------------- */
static void scenario_reorg(void)
{
    BRTransaction *c[1];
    BRWallet *w = armedWallet(c, 1);
    BRTransaction *S = mkSend(c[0], 99000000ULL);
    UInt256 s = S->txHash;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    confirmAt(w, s, H0 + 100);
    BRWalletSetBlockHeight(w, H0 + 104);
    check(gateIs(w, BR_SEND_GATE_OPEN) && BRWalletVerifiedMark(w) == H0 + 104, "5 confirmations: open, mark at the tip");

    BRWalletSetTxUnconfirmedAfter(w, H0 + 101);   /* the reorg joins one block above the send */
    check(BRWalletVerifiedMark(w) == H0 + 101, "the reorg lowers the mark to the join height");
    check(gateWaitsFor(w, s, 2), "the send keeps its height and now has 2: the gate is closed again");
    BRWalletSetBlockHeight(w, H0 + 102);
    check(gateIs(w, BR_SEND_GATE_OPEN), "the new chain's next block: 3 again, open");

    BRWalletSetTxUnconfirmedAfter(w, H0 + 99);    /* a deeper reorg takes the send's height away */
    check(BRWalletVerifiedMark(w) == H0 + 99, "the mark follows to the deeper join height");
    check(gateWaitsFor(w, s, 0), "the send has no height: closed at 0");
    BRWalletFree(w);
}

/* What the peer manager does to the wallet when it moves its tip back (BRPeerManagerRescan, a manager
 * started on this wallet object): the tip, and the mark down with it. */
static void tipMovedBack(BRWallet *w, uint32_t height)
{
    BRWalletSetBlockHeight(w, height);
    BRWalletLowerVerifiedMark(w, height);
}

/* ---- rescan: after the tip moves back, a confirmation counts only once the headers are back -------- */
static void scenario_rescan(void)
{
    BRTransaction *c[2];
    BRWallet *w = armedWallet(c, 2);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *U;
    UInt256 s = S->txHash, u;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    confirmAt(w, s, H0 + 100);
    BRWalletSetBlockHeight(w, H0 + 110);
    check(gateIs(w, BR_SEND_GATE_OPEN), "11 confirmations: open");

    tipMovedBack(w, H0 - 5000);   /* a rescan: the tip goes back to a checkpoint, the send keeps its height */
    check(BRWalletVerifiedMark(w) == H0 - 5000, "the mark follows the tip down");
    check(BRWalletTransactionForHash(w, s)->blockHeight == H0 + 100, "the send keeps its height");
    check(gateWaitsFor(w, s, 0), "its height is above everything verified on the chain followed now: 0, closed");
    BRWalletSetBlockHeight(w, H0 + 99);
    check(gateWaitsFor(w, s, 0), "the headers one below it: still 0");
    BRWalletSetBlockHeight(w, H0 + 101);
    check(gateWaitsFor(w, s, 2), "the headers one past it: 2, closed");
    BRWalletSetBlockHeight(w, H0 + 102);
    check(gateIs(w, BR_SEND_GATE_OPEN), "the headers two past it: 3, open -- headers, not the filter scan");

    U = mkSend(c[1], 98000000ULL);
    u = U->txHash;
    tipMovedBack(w, H0 - 5000);
    check(reg(w, U, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED, "a second rescan: a new send is refused while the first reads 0");
    check(! isHeld(w, u), "and not held");
    BRWalletFree(w);
}

/* ---- stale_mark: a tip the wallet once stood on, on a branch it left, opens nothing ---------------- */
static void scenario_stale_mark(void)
{
    BRTransaction *c[1];
    BRWallet *w = armedWallet(c, 1);   /* its coin is at 700000 */
    BRTransaction *S = mkSend(c[0], 99000000ULL);
    UInt256 s = S->txHash;

    BRWalletSetBlockHeight(w, 700110);
    check(BRWalletVerifiedMark(w) == 700110, "the wallet stood on a tip at 700110");
    tipMovedBack(w, 700100);           /* that branch is given up; the chain is followed again from 700100 */
    check(BRWalletVerifiedMark(w) == 700100, "the mark is lowered to the height the manager stands on");
    BRWalletLowerVerifiedMark(w, 700105);
    check(BRWalletVerifiedMark(w) == 700100, "lowering never raises it");
    check(reg(w, S, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "a send starts (nothing else is in flight)");
    confirmAt(w, s, 700108);           /* confirmed in the followed chain's newest block; the tip is 700108 */
    check(BRWalletVerifiedMark(w) == 700108, "the mark is the followed tip, 700108");
    check(gateWaitsFor(w, s, 1), "the send reads 1 confirmation and the gate is closed");
    BRWalletSetBlockHeight(w, 700109);
    check(gateWaitsFor(w, s, 2), "2 at 700109: closed");
    BRWalletSetBlockHeight(w, 700110);
    check(gateIs(w, BR_SEND_GATE_OPEN), "3 at 700110, on the chain followed now: open");
    BRWalletFree(w);
}

/* ---- unproven_height: a height a server reported is no confirmation -------------------------------- */
static void scenario_unproven_height(void)
{
    BRTransaction *c[2];
    BRWallet *w = armedWallet(c, 2);   /* mark at H0 + 50 */
    BRTransaction *S = mkSend(c[0], 99000000ULL), *T = mkSend(c[1], 98000000ULL);
    UInt256 s = S->txHash, t = T->txHash;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    BRWalletUpdateTransactionsUnproven(w, &s, 1, H0 + 40, g_ts++);   /* 10 below the mark */
    check(BRWalletTransactionForHash(w, s)->blockHeight == H0 + 40, "the unproven update wrote a height");
    check(BRWalletVerifiedMark(w) == H0 + 50, "it did not move the mark");
    check(gateWaitsFor(w, s, 0), "the gate counts that height as no confirmation: closed at 0");
    check(reg(w, BRTransactionCopy(T), BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED && ! isHeld(w, t),
          "a second send is refused");
    BRWalletUpdateTransactions(w, &s, 1, H0 + 40, BRWalletTransactionForHash(w, s)->timestamp);   /* the same height and time, proven */
    check(gateIs(w, BR_SEND_GATE_OPEN), "once the wallet proves the same height itself, it counts: open");
    check(reg(w, T, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "and the second send starts");
    BRWalletUpdateTransactionsUnproven(w, &t, 1, H0 + 45, g_ts++);
    check(gateWaitsFor(w, t, 0), "the second send, given a server's height: closed at 0");
    BRWalletSetTxUnconfirmedAfter(w, H0 + 44);                        /* a reorg takes that height away */
    confirmAt(w, t, H0 + 45);
    BRWalletSetBlockHeight(w, H0 + 47);
    check(gateIs(w, BR_SEND_GATE_OPEN), "after a reorg and a proven height, it counts by that height");
    BRWalletFree(w);
}

/* ---- reload: saved and loaded again, with and without the saved mark --------------------------- */
static void scenario_reload(void)
{
    BRTransaction *c[1];
    BRWallet *w = armedWallet(c, 1), *w2;
    BRTransaction *S = mkSend(c[0], 99000000ULL);
    UInt256 s = S->txHash;
    uint32_t savedMark;
    BRTransaction *loaded[2];

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    confirmAt(w, s, H0 + 100);
    BRWalletSetBlockHeight(w, H0 + 102);
    check(gateIs(w, BR_SEND_GATE_OPEN), "before the save: 3 confirmations, open");
    savedMark = BRWalletVerifiedMark(w);
    loaded[0] = BRTransactionCopy(c[0]);   /* what a checkpoint keeps: bytes, height, timestamp */
    loaded[1] = BRTransactionCopy(BRWalletTransactionForHash(w, s));
    BRWalletFree(w);

    w2 = BRWalletNew(loaded, 2, g_mpk);
    BRWalletSetHistoryComplete(w2);
    check(BRWalletVerifiedMark(w2) == H0 + 100, "with no saved mark: the mark is the highest held height");
    check(gateWaitsFor(w2, s, 1), "so the newest send reads 1 confirmation and the gate is closed");
    BRWalletSeedVerifiedMark(w2, savedMark);
    check(BRWalletVerifiedMark(w2) == H0 + 102, "the saved mark is taken");
    check(gateIs(w2, BR_SEND_GATE_OPEN), "with the saved mark: the gate is open");
    BRWalletSeedVerifiedMark(w2, H0);
    check(BRWalletVerifiedMark(w2) == H0 + 102, "a lower saved mark never lowers it");
    BRWalletSeedVerifiedMark(w2, TX_UNCONFIRMED);
    check(BRWalletVerifiedMark(w2) == H0 + 102, "a value that is not a height is ignored");
    BRWalletFree(w2);
}

/* ---- mark: what raises the mark and what does not ---------------------------------------------- */
static void scenario_mark(void)
{
    BRTransaction *c[1];
    BRWallet *w = mkWallet();
    UInt256 h;

    check(BRWalletVerifiedMark(w) == 0, "a new wallet: mark 0");
    c[0] = addCoin(w, 0x10, TX_UNCONFIRMED);
    h = c[0]->txHash;
    BRWalletSetBlockHeight(w, H0);
    check(BRWalletVerifiedMark(w) == H0, "the verified tip raises it");
    BRWalletSetBlockHeight(w, H0 - 10);
    check(BRWalletVerifiedMark(w) == H0, "a lower tip does not lower it");
    BRWalletUpdateTransactionsUnproven(w, &h, 1, H0 + 500, g_ts++);
    check(BRWalletVerifiedMark(w) == H0, "a height a server reported does not raise it");
    BRWalletUpdateTransactions(w, &h, 1, H0 + 7, g_ts++);
    check(BRWalletVerifiedMark(w) == H0 + 7, "a height the wallet proved raises it");
    BRWalletUpdateTransactions(w, &h, 1, TX_UNCONFIRMED, 0);
    check(BRWalletVerifiedMark(w) == H0 + 7, "the unconfirmed stamp is not a height");
    BRWalletFree(w);
}

/* ---- mark_range: a value at or above the unconfirmed stamp never becomes the mark ------------------ */
static void scenario_mark_range(void)
{
    BRTransaction *c[1];
    BRWallet *w = armedWallet(c, 1);   /* mark at H0 + 50 */
    BRTransaction *S = mkSend(c[0], 99000000ULL);
    UInt256 s = S->txHash, h = c[0]->txHash;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    confirmAt(w, s, H0 + 60);
    check(gateWaitsFor(w, s, 1), "a send with 1 confirmation: closed");
    BRWalletSetBlockHeight(w, 0xFFFFFFF0u);
    check(BRWalletVerifiedMark(w) == H0 + 60, "a tip above the unconfirmed stamp does not become the mark");
    check(gateWaitsFor(w, s, 1), "and the gate stays closed");
    BRWalletSetBlockHeight(w, TX_UNCONFIRMED);
    check(BRWalletVerifiedMark(w) == H0 + 60, "nor does the stamp itself");
    BRWalletUpdateTransactions(w, &h, 1, 0xFFFFFFF0u, g_ts++);
    check(BRWalletVerifiedMark(w) == H0 + 60, "nor a proven update carrying such a value");
    check(gateWaitsFor(w, s, 1), "the gate is still closed at 1");
    BRWalletFree(w);
}

/* ---- receive_open: an incoming payment does not close the gate --------------------------------- */
static void scenario_receive_open(void)
{
    BRTransaction *c[1];
    BRWallet *w = armedWallet(c, 1);
    BRTransaction *R = mkForeignSweep(w, 0x70);   /* the same shape: a payment to us from coins that are not ours */
    UInt256 r = R->txHash;

    check(reg(w, R, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "an unconfirmed receive is taken");
    check(isWalletTx(w, r), "it is one of the wallet's transactions");
    check(gateIs(w, BR_SEND_GATE_OPEN), "an unconfirmed receive does not close the gate");
    BRWalletFree(w);
}

/* ---- invalid_open: a transaction the wallet holds as invalid does not close the gate ----------- */
static void scenario_invalid_open(void)
{
    BRTransaction *c[1];
    BRWallet *w = armedWallet(c, 1);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *X = mkSend(c[0], 97000000ULL);   /* X spends the same coin */
    UInt256 s = S->txHash, x = X->txHash;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    check(reg(w, X, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "a conflicting send from another device is taken");
    check(BRWalletTransactionIsValid(w, BRWalletTransactionForHash(w, s)), "the first is valid");
    check(! BRWalletTransactionIsValid(w, BRWalletTransactionForHash(w, x)), "the later conflict is invalid");
    check(gateWaitsFor(w, s, 0), "the gate waits for the valid one");
    confirmAt(w, s, H0 + 100);
    BRWalletSetBlockHeight(w, H0 + 102);
    check(! BRWalletTransactionIsValid(w, BRWalletTransactionForHash(w, x)), "the conflict is still held, invalid, with no height");
    check(gateIs(w, BR_SEND_GATE_OPEN), "the invalid transaction does not close the gate");
    BRWalletFree(w);
}

/* ---- legacy_order: of two unconfirmed conflicts, the wallet's order decides which closes -------- */
static void scenario_legacy_order(void)
{
    for (int order = 0; order < 2; order++) {
        BRTransaction *c[1];
        BRWallet *w = armedWallet(c, 1);
        BRAddress leg[6];
        uint8_t spkA[64], spkB[64];
        size_t lenA, lenB;
        BRTransaction *A, *B;
        UInt256 a, b;

        /* A pays the wallet's legacy external address 5, B pays legacy external address 2: B sorts first. */
        BRWalletUnusedAddrs(w, leg, 6, 0, 0);
        lenA = BRAddressScriptPubKey(spkA, sizeof(spkA), leg[5].s);
        lenB = BRAddressScriptPubKey(spkB, sizeof(spkB), leg[2].s);
        A = mkSpendGap(c[0], spkA, lenA, 99000000ULL, 0);
        B = mkSpendGap(c[0], spkB, lenB, 98000000ULL, 0);
        a = A->txHash; b = B->txHash;
        if (order == 0) { reg(w, A, BR_WALLET_REGISTER_CHECKED); reg(w, B, BR_WALLET_REGISTER_CHECKED); }
        else            { reg(w, B, BR_WALLET_REGISTER_CHECKED); reg(w, A, BR_WALLET_REGISTER_CHECKED); }
        check(isWalletTx(w, a) && isWalletTx(w, b), order ? "B then A: both are held" : "A then B: both are held");
        check(BRWalletTransactionIsValid(w, BRWalletTransactionForHash(w, b)) &&
              ! BRWalletTransactionIsValid(w, BRWalletTransactionForHash(w, a)),
              "the one that sorts first on the legacy chain is the valid one, whatever order they came in");
        check(gateWaitsFor(w, b, 0), "the gate names the valid one");
        BRWalletFree(w);
    }

    {   /* two conflicts that pay no legacy-chain address: arrival order decides */
        BRTransaction *c[1];
        BRWallet *w = armedWallet(c, 1);
        BRTransaction *A = mkSend(c[0], 99000000ULL), *B = mkSend(c[0], 98000000ULL);
        UInt256 a = A->txHash;

        reg(w, A, BR_WALLET_REGISTER_CHECKED);
        reg(w, B, BR_WALLET_REGISTER_CHECKED);
        check(gateWaitsFor(w, a, 0), "no legacy-chain output: the first to arrive is valid and the gate names it");
        BRWalletFree(w);
    }
}

/* ---- sweep_foreign: a sweep with no wallet input is not refused and does not close the gate ---- */
static void scenario_sweep_foreign(void)
{
    BRTransaction *c[1];
    BRWallet *w = armedWallet(c, 1);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *W0 = mkForeignSweep(w, 0x71);
    UInt256 s = S->txHash, w0 = W0->txHash;
    BRSendGateTxAnswer a;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    a = BRWalletSendGateForTx(w, W0);
    check(! a.spendsWalletCoin && a.verdict == BR_SEND_GATE_TX_MAY_START, "a sweep of another phrase's coins: no wallet coin, may start while closed");
    check(BRWalletSendGateSignerAllows(w, W0), "the signer's check lets it through");
    check(reg(w, W0, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "registered as an own send while closed: taken");
    check(gateWaitsFor(w, s, 0), "the gate still waits for the send only");
    confirmAt(w, s, H0 + 100);
    BRWalletSetBlockHeight(w, H0 + 102);
    check(isWalletTx(w, w0) && BRWalletTransactionForHash(w, w0)->blockHeight == TX_UNCONFIRMED, "the sweep is held, unconfirmed");
    check(gateIs(w, BR_SEND_GATE_OPEN), "the unconfirmed sweep does not close the gate");
    BRWalletFree(w);
}

/* ---- sweep_wallet_coin: a sweep that spends one wallet coin is a send -------------------------- */
static void scenario_sweep_wallet_coin(void)
{
    BRTransaction *c[2];
    BRWallet *w = armedWallet(c, 2);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *W1, *W1b;
    BRAddress a;
    uint8_t spk[64];
    size_t len;
    UInt256 s = S->txHash, w1;

    /* one input from another phrase, one of this wallet's coins, paid to this wallet */
    BRWalletUnusedAddrs(w, &a, 1, 0, 1);
    len = BRAddressScriptPubKey(spk, sizeof(spk), a.s);
    W1 = mkSpendEx(c[1], spk, len, 150000000ULL, 0, 0x72);
    w1 = W1->txHash;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    check(BRWalletSendGateForTx(w, W1).spendsWalletCoin, "the sweep spends one of this wallet's coins");
    check(BRWalletSendGateForTx(w, W1).verdict == BR_SEND_GATE_TX_WAIT, "so it must wait");
    W1b = BRTransactionCopy(W1);
    check(reg(w, W1b, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED, "registered while closed: GATE_CLOSED");
    check(! isHeld(w, w1), "and not held");
    confirmAt(w, s, H0 + 100);
    BRWalletSetBlockHeight(w, H0 + 102);
    check(reg(w, W1, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "once the gate is open it is taken");
    check(gateWaitsFor(w, w1, 0), "and it closes the gate");
    BRWalletFree(w);
}

/* ---- other_device: a send from another device closes the gate and is not refused --------------- */
static void scenario_other_device(void)
{
    BRTransaction *c[3];
    BRWallet *w = armedWallet(c, 3);
    BRTransaction *D1 = mkSend(c[0], 99000000ULL), *D2 = mkSend(c[1], 98000000ULL), *D3 = mkSend(c[2], 97000000ULL);
    UInt256 d1 = D1->txHash, d2 = D2->txHash, d3 = D3->txHash;

    check(reg(w, D1, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "relayed by a peer with the gate open: taken");
    check(gateWaitsFor(w, d1, 0), "it closes the gate");
    check(reg(w, D2, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "a second one relayed while closed: taken, not refused");
    check(isWalletTx(w, d2), "the wallet holds it");
    check(reg(w, D3, BR_WALLET_REGISTER_UNPROVEN) == BR_WALLET_REGISTER_KEPT, "one imported from a server while closed: taken, not refused");
    check(isWalletTx(w, d3), "the wallet holds it");
    check(reg(w, BRTransactionCopy(c[0]), BR_WALLET_REGISTER_TRUSTED) == BR_WALLET_REGISTER_DUPLICATE, "a block's own record registers as before");
    check(BRWalletSendGate(w).state == BR_SEND_GATE_WAITING && BRWalletSendGate(w).confirmations == 0, "the gate waits");
    BRWalletFree(w);
}

/* ---- server_then_p2p: imported from a server, then confirmed over P2P: counted by its height ---- */
static void scenario_server_then_p2p(void)
{
    BRTransaction *c[1];
    BRWallet *w = armedWallet(c, 1);
    BRTransaction *D = mkSend(c[0], 99000000ULL);
    UInt256 d = D->txHash;

    reg(w, D, BR_WALLET_REGISTER_UNPROVEN);
    check(gateWaitsFor(w, d, 0), "imported with no height: closed at 0");
    confirmAt(w, d, H0 + 100);   /* the wallet proves the height itself */
    check(gateWaitsFor(w, d, 1), "proven over P2P: 1 confirmation");
    BRWalletSetBlockHeight(w, H0 + 102);
    check(gateIs(w, BR_SEND_GATE_OPEN), "and open at 3, by its height");
    BRWalletFree(w);
}

/* ---- history: history not complete closes the gate; the platform's call opens it ---------------- */
static void scenario_history(void)
{
    BRWallet *w = mkWallet();
    BRTransaction *c0 = addCoin(w, 0x10, H0), *c1 = addCoin(w, 0x11, H0 + 1);
    BRTransaction *T = mkSend(c0, 99000000ULL), *W0 = mkForeignSweep(w, 0x73), *held = mkSend(c1, 98000000ULL), *cp;
    UInt256 t = T->txHash, w0 = W0->txHash, hh = held->txHash;

    BRWalletSetBlockHeight(w, H0 + 50);
    reg(w, held, BR_WALLET_REGISTER_TRUSTED);   /* a send the wallet already holds (loaded with its checkpoint) */
    confirmAt(w, hh, H0 + 10);
    check(BRWalletHistoryComplete(w) == 0, "a new wallet object: history complete is off");
    BRWalletClearHistoryComplete(w);            /* the platform: after a restore, a rebuild, the breaker */
    check(BRWalletSendGate(w).state == BR_SEND_GATE_HISTORY_INCOMPLETE && BRWalletSendGate(w).enforced, "the gate: history not complete, enforced");

    check(BRWalletSendGateForTx(w, T).verdict == BR_SEND_GATE_TX_HISTORY_INCOMPLETE, "a send: history not complete");
    check(BRWalletSendGateForTx(w, W0).verdict == BR_SEND_GATE_TX_HISTORY_INCOMPLETE, "a sweep with no wallet input: the same, whatever it spends");
    check(! BRWalletSendGateSignerAllows(w, T) && ! BRWalletSendGateSignerAllows(w, W0), "the signer's check refuses both");
    BRCoinReservationClear();
    check(! BRSignedSpendGate(w, W0, 100.0), "the signer gate refuses the sweep whatever it spends");
    check(! BRWalletSendGatePublishAllows(w, T, NULL) && ! BRWalletSendGatePublishAllows(w, W0, NULL), "the publish check refuses both");
    cp = BRTransactionCopy(T);
    check(reg(w, cp, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED, "the send registered as an own send: GATE_CLOSED");
    cp = BRTransactionCopy(W0);
    check(reg(w, cp, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED, "the sweep registered as an own send: GATE_CLOSED");
    check(! isHeld(w, t) && ! isHeld(w, w0), "the wallet holds neither");
    check(BRWalletSendGateForTx(w, BRWalletTransactionForHash(w, hh)).verdict == BR_SEND_GATE_TX_MAY_START &&
          BRWalletSendGatePublishAllows(w, BRWalletTransactionForHash(w, hh), NULL), "a send the wallet already holds may be published again");

    BRWalletSetHistoryComplete(w);              /* the platform: the scan reached the tip */
    check(BRWalletHistoryComplete(w) == 1 && gateIs(w, BR_SEND_GATE_OPEN), "the platform's call opens the gate");
    check(reg(w, T, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "the send is taken");
    BRWalletClearHistoryComplete(w);
    check(gateIs(w, BR_SEND_GATE_HISTORY_INCOMPLETE), "the platform's clear closes it again");
    BRTransactionFree(W0);
    BRWalletFree(w);
}

/* ---- signer: G1 in the core's signer gate ------------------------------------------------------ */
static void scenario_signer(void)
{
    BRTransaction *c[4];
    BRWallet *w = armedWallet(c, 4);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *T = mkSend(c[1], 98000000ULL);
    BRTransaction *DD = mkSend(c[2], 0), *AS = mkSend(c[3], 600), *W0 = mkForeignSweep(w, 0x74);
    UInt256 s = S->txHash, other;
    static const uint8_t ddMark[9] = { 0x6a, 0x02, 0x44, 0x44, 0x01, 0x02, 0x02, 0x88, 0x13 };   /* "DD" data output */
    static const uint8_t daMark[7] = { 0x6a, 0x05, 0x44, 0x41, 0x03, 0x15, 0x00 };               /* "DA" data output */

    /* the shapes of a DigiDollar and of a DigiAsset send: what makes them sends of this wallet is the coin they spend */
    DD->version = 0x02000770;
    BRTransactionAddOutput(DD, 0, ddMark, sizeof(ddMark));
    BRTransactionAddOutput(AS, 0, daMark, sizeof(daMark));
    memset(other.u8, 0xEE, sizeof(other.u8));
    BRCoinReservationClear();

    check(BRSignedSpendGate(w, S, 100.0), "gate open: the first send leaves the signer");
    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    BRCoinReservationRelease(s);

    check(! BRSignedSpendGate(w, T, 101.0), "gate closed: a DGB send is refused at the signer");
    check(BRCoinReservationClaim(other, T->inputs, T->inCount, 101.0), "and nothing was claimed for it");
    BRCoinReservationRelease(other);
    check(! BRSignedSpendGate(w, DD, 102.0), "gate closed: a DigiDollar build is refused at the signer");
    check(! BRSignedSpendGate(w, AS, 103.0), "gate closed: a DigiAsset build is refused at the signer");
    check(BRSignedSpendGate(w, W0, 104.0), "gate closed: a sweep with no wallet input leaves the signer");
    BRCoinReservationRelease(W0->txHash);
    check(BRWalletSendGateSignerAllows(w, BRWalletTransactionForHash(w, s)), "a send the wallet holds passes the signer's check (a republish)");

    confirmAt(w, s, H0 + 100);
    BRWalletSetBlockHeight(w, H0 + 102);
    check(BRSignedSpendGate(w, T, 105.0), "gate open again: the DGB send leaves the signer");
    check(! BRCoinReservationClaim(other, T->inputs, T->inCount, 105.0), "and its coins are claimed");
    BRCoinReservationClear();
    BRTransactionFree(T); BRTransactionFree(DD); BRTransactionFree(AS); BRTransactionFree(W0);
    BRWalletFree(w);
}

/* ---- unwired_closed: a wallet whose platform never states its history sends nothing (TX-CORE-4) -- */
static void scenario_unwired_closed(void)
{
    BRWallet *w = mkWallet();
    BRTransaction *c0 = addCoin(w, 0x10, H0), *c1 = addCoin(w, 0x11, H0 + 1), *c2 = addCoin(w, 0x12, H0 + 2);
    BRTransaction *S = mkSend(c0, 99000000ULL), *T = mkSend(c1, 98000000ULL), *U = mkSend(c2, 97000000ULL);
    UInt256 s = S->txHash, t = T->txHash, u = U->txHash;
    BRSendGateAnswer a;

    BRWalletSetBlockHeight(w, H0 + 50);
    a = BRWalletSendGate(w);
    check(a.enforced == 1 && BRWalletSendGateEnforced(w) == 1, "the gate is enforced from creation");
    check(a.state == BR_SEND_GATE_HISTORY_INCOMPLETE, "its answer: history not complete");
    BRCoinReservationClear();
    check(! BRSignedSpendGate(w, S, 100.0), "the signer gate refuses a send");
    check(BRCoinReservationClaim(u, S->inputs, S->inCount, 100.0), "and claims none of its coins");
    BRCoinReservationClear();
    check(BRWalletRegisterOwnSend(w, S) == BR_OWN_SEND_GATE_CLOSED && ! isWalletTx(w, s), "BRWalletRegisterOwnSend refuses it");
    check(reg(w, T, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED && ! isWalletTx(w, t),
          "the own-send mode refuses it");
    check(! BRWalletSendGatePublishAllows(w, U, NULL) && ! BRWalletSendGateSignerAllows(w, U),
          "the publish and signer checks refuse a send the wallet does not hold");
    BRWalletSetHistoryComplete(w);   /* the platform: the scan reached the tip */
    check(BRWalletSendGate(w).state == BR_SEND_GATE_OPEN, "once the platform states the history the gate opens");
    check(BRWalletRegisterOwnSend(w, U) == BR_OWN_SEND_HELD && isWalletTx(w, u), "and a send is taken");
    BRCoinReservationClear();
    BRTransactionFree(S); BRTransactionFree(U);
    BRWalletFree(w);
}

/* ---- twenty: the "Not confirmed yet" rule ------------------------------------------------------- */
static void scenario_twenty(void)
{
    check(BR_SEND_GATE_UNCONFIRMED_BLOCKS == 20, "the constant is 20");
    check(! BRSendGateNotConfirmedYet(1, 1, TX_UNCONFIRMED, 1019, 1000, 900), "19 blocks since the send was seen: not yet");
    check(BRSendGateNotConfirmedYet(1, 1, TX_UNCONFIRMED, 1020, 1000, 900), "20 blocks since the send was seen: not confirmed yet");
    check(! BRSendGateNotConfirmedYet(1, 1, TX_UNCONFIRMED, 1030, 1000, 1015), "seen 30 blocks ago, the tip reached 15 ago: the later one counts, not yet");
    check(BRSendGateNotConfirmedYet(1, 1, TX_UNCONFIRMED, 1035, 1000, 1015), "20 blocks since the tip was reached: not confirmed yet");
    check(! BRSendGateNotConfirmedYet(0, 1, TX_UNCONFIRMED, 2000, 1000, 900), "not at the tip: never");
    check(! BRSendGateNotConfirmedYet(1, 0, TX_UNCONFIRMED, 2000, 1000, 900), "not valid: never");
    check(! BRSendGateNotConfirmedYet(1, 1, 1001, 2000, 1000, 900), "it has a height: never");
    check(! BRSendGateNotConfirmedYet(1, 1, TX_UNCONFIRMED, 990, 1000, 900), "the tip moved back below where it was seen: no blocks counted");
}

/* ---- build_order: the array a wallet is built from (the in-flight record of a large wallet) ----- */
static void scenario_build_order(void)
{
    BRAddress far[400];
    BRWallet *w;
    uint8_t spkFar[64], spkChange[64];
    size_t lenFar, lenChange;
    BRTransaction *ckpt, *farCoin, *send, *arr[2], *alone[1];
    UInt256 sh;

    /* A coin paid to segwit index 350 and a send of it whose change goes to index 380: both far beyond a
     * fresh wallet's window, so the wallet knows neither the send's coin nor its change address. */
    BRWalletUnusedAddrs(g_signer, far, 400, 0, 1);
    lenFar = BRAddressScriptPubKey(spkFar, sizeof(spkFar), far[350].s);
    lenChange = BRAddressScriptPubKey(spkChange, sizeof(spkChange), far[380].s);
    ckpt = mkPay(far[0].s, 0x20, H0);
    farCoin = mkPay(far[350].s, 0x21, H0 + 1);
    send = mkSpendGap(farCoin, spkChange, lenChange, 99000000ULL, 400);
    sh = send->txHash;
    (void)spkFar; (void)lenFar;

    arr[0] = ckpt; arr[1] = BRTransactionCopy(send);
    w = BRWalletNew(arr, 2, g_mpk);
    check(w != NULL, "a checkpoint record first, the in-flight send appended last: the wallet is built");
    check(w && ! BRWalletContainsAddress(w, far[380].s), "the wallet does not know the send's change address");
    check(w && isWalletTx(w, sh), "the appended send is one of the wallet's transactions all the same");
    if (w) {
        BRTransaction *later = BRTransactionCopy(send);
        BRWallet *w3 = BRWalletNew(NULL, 0, g_mpk);

        check(reg(w3, later, BR_WALLET_REGISTER_TRUSTED) == BR_WALLET_REGISTER_KEPT_FOREIGN && ! isWalletTx(w3, sh),
              "registered after the build instead, it is kept as \"not mine\"");
        BRWalletFree(w3);
        BRWalletFree(w);
    }

    alone[0] = BRTransactionCopy(send);
    w = BRWalletNew(alone, 1, g_mpk);   /* refuses, and releases what it was given */
    check(w == NULL, "the send first in the array (no checkpoint record before it): the wallet is not built");
    if (w) BRWalletFree(w);
    BRTransactionFree(send);
    BRTransactionFree(farCoin);
}

/* ================= the peer manager ============================================================= */

static int g_cbCount = 0, g_lastError = -1;
static void countingResult(void *info, int error) { g_cbCount++; g_lastError = error; free(info); }
static void *newCtx(void) { return calloc(1, 65); }
static void resetCounter(void) { g_cbCount = 0; g_lastError = -1; }

static BRPeer *addPeer(BRPeerManager *m, uint8_t addrByte)
{
    BRPeer *p = BRPeerNew(BRMainNetParams.magicNumber);

    p->address.u8[15] = addrByte;
    p->port = 12024;
    ((BRPeerContext *)p)->status = BRPeerStatusConnected;
    ((BRPeerContext *)p)->gotVerack = 1;
    array_add(m->connectedPeers, p);
    return p;
}

static void drainAllPongs(BRPeerManager *m)
{
    for (size_t i = array_count(m->connectedPeers); i > 0; i--) {
        void (*cb)(void *, int) = NULL;
        void *info = NULL;

        while (_BRPeerPongPop((BRPeerContext *)m->connectedPeers[i - 1], &cb, &info)) { if (cb) cb(info, 0); cb = NULL; info = NULL; }
    }
}

static void teardown(BRPeerManager *m, BRWallet *w)
{
    drainAllPongs(m);
    BRPeerManagerFree(m);
    BRWalletFree(w);
}

static int listedCount(BRPeerManager *m, UInt256 h)
{
    int n = 0;

    for (size_t i = 0; i < array_count(m->publishedTx); i++) if (UInt256Eq(m->publishedTxHashes[i], h)) n++;
    return n;
}

static BRTransaction *serve(BRPeerManager *m, BRPeer *p, UInt256 h)
{
    BRPeerCallbackInfo info;

    memset(&info, 0, sizeof(info)); info.peer = p; info.manager = m;
    return _peerRequestedTx(&info, h);
}

static void announce(BRPeerManager *m, BRPeer *p, UInt256 h)
{
    BRPeerCallbackInfo info;

    memset(&info, 0, sizeof(info)); info.peer = p; info.manager = m;
    _peerHasTx(&info, h);
}

/* A manager over a wallet with `n` coins confirmed well below the manager's starting tip (a recent
 * checkpoint: the wallet's key is as new as now). `armed`: 1 the platform said the history is complete,
 * 0 it never stated it. */
static BRPeerManager *mkManager(BRWallet **wOut, BRTransaction *coins[], size_t n, int armed)
{
    BRWallet *w = mkWallet();
    BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, w, (uint32_t)time(NULL), NULL, 0, NULL, 0);
    uint32_t tip = BRPeerManagerLastBlockHeight(m);

    if (tip < 2000) { check(0, "setup: the manager starts at a recent checkpoint"); tip = 2000; }
    if (armed) BRWalletSetHistoryComplete(w);   /* before the coins: see armedWallet */
    for (size_t i = 0; i < n; i++) coins[i] = addCoin(w, (uint8_t)(0x10 + i), tip - 1000 + (uint32_t)i);
    m->isConnected = 1;
    m->connectFailureCount = MAX_CONNECT_FAILURES;   /* no reconnect attempts from the fixture */
    *wOut = w;
    return m;
}

/* ---- publish_refused: a refused registration is neither published nor registered later --------- */
static void scenario_publish_refused(void)
{
    BRTransaction *c[3];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 3, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *T = mkSend(c[1], 98000000ULL), *T2 = mkSend(c[2], 97000000ULL), *served;
    UInt256 s = S->txHash, t = T->txHash, t2 = T2->txHash;
    int stemmed;

    check(BRWalletRegisterOwnSend(w, S) == BR_OWN_SEND_HELD, "the first send is held");
    BRTransactionFree(S);
    check(BRWalletRegisterOwnSend(w, T) == BR_OWN_SEND_GATE_CLOSED, "the second send's registration is refused");

    resetCounter();
    BRPeerManagerPublishTx(m, T, newCtx(), countingResult);   /* a caller that ignores the verdict */
    check(g_cbCount == 1 && g_lastError == BR_SEND_GATE_EPUBLISH, "the publish is answered once, with the gate's code");
    check(listedCount(m, t) == 0, "it is not on the publish list");
    check(__asan_address_is_poisoned(T) != 0, "the refused object was released");
    served = serve(m, p, t);
    check(served == NULL, "a later getdata for it serves nothing");
    if (served) BRTransactionFree(served);
    announce(m, p, t);
    check(! isHeld(w, t), "neither the getdata nor a later inv registered it");
    check(gateWaitsFor(w, s, 0), "the gate still waits for the first send");

    resetCounter();
    stemmed = BRPeerManagerStemPublishTx(m, T2, newCtx(), countingResult);
    check(stemmed == 1, "a stem publish of a gated send is taken, so the caller does not flood it instead");
    check(g_cbCount == 1 && g_lastError == BR_SEND_GATE_EPUBLISH, "and answered once, with the gate's code");
    check(listedCount(m, t2) == 0 && ! isHeld(w, t2), "it is not listed and not held");
    if (! stemmed) BRTransactionFree(T2);   /* a comparison arm that handed it back */
    teardown(m, w);
}

/* ---- requested_refused: a listed send the gate refuses is not served and not registered -------- */
static void scenario_requested_refused(void)
{
    BRTransaction *c[2];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 2, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *T = mkSend(c[1], 98000000ULL), *served;
    UInt256 t = T->txHash;

    BRWalletRegisterOwnSend(w, S);
    BRTransactionFree(S);
    resetCounter();
    MGR_LOCK(m);
    _BRPeerManagerAddTxToPublishList(m, T, newCtx(), countingResult);   /* listed past the publish entries */
    MGR_UNLOCK(m);
    check(listedCount(m, t) == 1, "setup: a send the gate refuses is on the list");

    served = serve(m, p, t);
    check(served == NULL, "a getdata for it serves nothing");
    if (served) BRTransactionFree(served);
    check(! isHeld(w, t), "and registers nothing");
    check(listedCount(m, t) == 0, "the entry left the list");
    check(g_cbCount == 1 && g_lastError == BR_SEND_GATE_EPUBLISH, "its publish is answered once, with the gate's code");
    check(BRPeerManagerRelayCount(m, t) == 0, "the peer is not counted as a relay of it");
    teardown(m, w);
}

/* ---- hastx_listed_refused: an inv for a listed send the gate refuses registers nothing --------- */
static void scenario_hastx_listed_refused(void)
{
    BRTransaction *c[2];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 2, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *T = mkSend(c[1], 98000000ULL);
    UInt256 t = T->txHash;

    BRWalletRegisterOwnSend(w, S);
    BRTransactionFree(S);
    resetCounter();
    MGR_LOCK(m);
    _BRPeerManagerAddTxToPublishList(m, T, newCtx(), countingResult);
    MGR_UNLOCK(m);

    announce(m, p, t);
    check(! isHeld(w, t), "an inv for a listed send the gate refuses registers nothing");
    check(! BRWalletOutpointSpent(w, c[1]->txHash, 0), "its coin is not spent in the wallet");
    teardown(m, w);
}

/* A record the wallet keeps as "not mine" that spends a coin the wallet did not know was its own:
 * P pays segwit index 150 (beyond a fresh wallet's window), X spends P to index 160. Both arrive
 * from a peer, then the address window grows over them. Returns X's hash; *xOut a caller-owned copy. */
static UInt256 holdFarSpend(BRWallet *w, BRTransaction **xOut)
{
    BRAddress far[170];
    uint8_t spk[64];
    size_t len;
    BRTransaction *P, *X;
    UInt256 x;

    BRWalletUnusedAddrs(g_signer, far, 170, 0, 1);
    len = BRAddressScriptPubKey(spk, sizeof(spk), far[160].s);
    P = mkPay(far[150].s, 0x60, TX_UNCONFIRMED);
    X = mkSpendGap(P, spk, len, 99000000ULL, 170);
    x = X->txHash;
    if (xOut) *xOut = BRTransactionCopy(X);
    check(reg(w, P, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT_FOREIGN, "setup: the far payment is kept as \"not mine\"");
    check(reg(w, X, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT_FOREIGN, "setup: its spend is kept as \"not mine\"");
    BRWalletUnusedAddrs(w, NULL, 200, 0, 1);   /* the address set grows to cover both */
    check(BRWalletContainsAddress(w, far[150].s) && ! isWalletTx(w, x), "setup: the addresses are the wallet's now, the record not yet");
    return x;
}

/* ---- hastx_record_promoted: an inv for the wallet's own "not mine" record still promotes it ----- */
static void scenario_hastx_record_promoted(void)
{
    BRTransaction *c[1];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 1, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *S = mkSend(c[0], 99000000ULL);
    UInt256 x = holdFarSpend(w, NULL);

    BRWalletRegisterOwnSend(w, S);
    BRTransactionFree(S);
    check(BRWalletSendGate(w).state == BR_SEND_GATE_WAITING, "setup: the gate is closed");
    check(BRWalletSendGateForTx(w, BRWalletTransactionForHash(w, x)).spendsWalletCoin, "setup: the record spends a coin that is now the wallet's");

    announce(m, p, x);
    check(isWalletTx(w, x), "an inv for the wallet's own record promotes it while the gate is closed, as before");
    check(BRWalletSendGate(w).state == BR_SEND_GATE_WAITING, "and what it brought in closes the gate too");
    teardown(m, w);
}

/* ---- own_send_promote_refused: G2 sits before the promote branch too ---------------------------- */
static void scenario_own_send_promote_refused(void)
{
    BRTransaction *c[1], *xCopy = NULL;
    BRWallet *w = armedWallet(c, 1);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *rec;
    UInt256 x = holdFarSpend(w, &xCopy);
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;
    int r;

    reg(w, S, BR_WALLET_REGISTER_OWN_SEND);
    check(gateIs(w, BR_SEND_GATE_WAITING), "setup: the gate is closed");

    check(reg(w, xCopy, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED, "another object of its hash, as an own send: GATE_CLOSED");
    check(! isWalletTx(w, x) && isHeld(w, x), "the record is not promoted; it stays held as \"not mine\"");

    rec = BRWalletTransactionForHash(w, x);
    r = BRWalletRegisterTransactionOutcome(w, rec, BR_WALLET_REGISTER_OWN_SEND, &held);
    check(r == 0 && held == BR_WALLET_REGISTER_KEPT_FOREIGN, "the record itself passed back: refused, and the outcome still says the wallet owns it");
    check(! isWalletTx(w, x), "and it is not promoted");
    check(! BRWalletSendGatePublishAllows(w, rec, NULL), "the publish check refuses it: it spends a wallet coin and is not held as the wallet's");
    BRWalletFree(w);
}

/* ---- republish: a send the wallet holds passes all three checks -------------------------------- */
static void scenario_republish(void)
{
    BRTransaction *c[1];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 1, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *again, *served;
    UInt256 s = S->txHash;

    check(BRWalletRegisterOwnSend(w, S) == BR_OWN_SEND_HELD, "the send is held; the gate is closed on it");
    check(gateWaitsFor(w, s, 0), "the gate waits for it");
    check(BRWalletSendGateSignerAllows(w, S), "G1 passes for it");
    check(BRWalletRegisterOwnSend(w, S) == BR_OWN_SEND_ALREADY_HELD, "G2: registered again, already held");
    again = BRTransactionCopy(S);
    check(reg(w, again, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_DUPLICATE, "G2: the mode itself answers duplicate, not gate closed");

    resetCounter();
    BRPeerManagerPublishTx(m, S, newCtx(), countingResult);
    check(listedCount(m, s) == 1 && g_cbCount == 0, "G3: the publish lists it and does not refuse it");
    served = serve(m, p, s);
    check(served != NULL && UInt256Eq(served->txHash, s), "a getdata for it is served");
    if (served) BRTransactionFree(served);
    check(g_cbCount == 1 && g_lastError == 0, "and its publish is answered 0");
    announce(m, p, s);
    check(isWalletTx(w, s), "an inv for it leaves it held");
    teardown(m, w);
}

/* ---- unwired_closed_publish: on a wallet that never stated its history the manager publishes nothing new */
static void scenario_unwired_closed_publish(void)
{
    BRTransaction *c[3];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 3, 0);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *T = mkSend(c[1], 98000000ULL), *U = mkSend(c[2], 97000000ULL);
    UInt256 s = S->txHash, t = T->txHash, u = U->txHash;

    check(BRWalletRegisterOwnSend(w, S) == BR_OWN_SEND_GATE_CLOSED, "a send is refused at the registration");
    BRTransactionFree(S);
    check(! isWalletTx(w, s) && BRWalletSendGateEnforced(w) == 1, "the wallet holds nothing of it; the gate is enforced");

    resetCounter();
    BRPeerManagerPublishTx(m, T, newCtx(), countingResult);   /* never registered, spends a wallet coin */
    check(listedCount(m, t) == 0, "a publish of an unregistered send is not listed");
    check(g_cbCount == 1 && g_lastError == BR_SEND_GATE_EPUBLISH, "it is answered BR_SEND_GATE_EPUBLISH at once");
    check(BRPublishOutcomeOf(g_lastError).kind == BRPublishKindGateRefused && ! BRPublishOutcomeOf(g_lastError).shouldRetry,
          "which reads as a gate refusal, never retried");
    check(! isWalletTx(w, t), "and nothing registers it");

    MGR_LOCK(m);
    _BRPeerManagerAddTxToPublishList(m, U, NULL, NULL);
    MGR_UNLOCK(m);
    announce(m, p, u);
    check(! isWalletTx(w, u), "an inv for a listed send does not register it");
    teardown(m, w);
}

/* ---- manager_start_lowers: a manager rebuilt on the same wallet object starts the mark from its block */
static void scenario_manager_start_lowers(void)
{
    BRTransaction *c[1];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 1, 1), *m2;
    uint32_t T = BRPeerManagerLastBlockHeight(m);
    BRTransaction *S = mkSend(c[0], 99000000ULL);
    UInt256 s = S->txHash;

    BRWalletSetBlockHeight(w, T + 10);           /* the first manager followed a branch 10 blocks further */
    check(BRWalletVerifiedMark(w) == T + 10, "the wallet stood on a tip 10 above the manager's start");
    drainAllPongs(m);
    BRPeerManagerFree(m);                        /* a recovery path tears the manager down ... */
    m2 = BRPeerManagerNew(&BRMainNetParams, w, (uint32_t)time(NULL), NULL, 0, NULL, 0);   /* ... and rebuilds it */
    check(BRPeerManagerLastBlockHeight(m2) == T, "the rebuilt manager starts at the same block, below that tip");
    check(BRWalletVerifiedMark(w) == T, "the mark is lowered to the block the manager stands on");
    check(reg(w, S, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "a send starts");
    confirmAt(w, s, T + 8);                      /* confirmed in the followed chain's newest block */
    check(gateWaitsFor(w, s, 1), "it reads 1 confirmation and the gate is closed");
    BRWalletSetBlockHeight(w, T + 10);
    check(gateIs(w, BR_SEND_GATE_OPEN), "3 on the chain followed now: open");
    teardown(m2, w);
}

/* ---- manager_rescan_lowers: BRPeerManagerRescan moves the mark down with the tip ------------------- */
static void scenario_manager_rescan_lowers(void)
{
    BRTransaction *c[1];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 1, 1);
    uint32_t T = BRPeerManagerLastBlockHeight(m);
    BRTransaction *S = mkSend(c[0], 99000000ULL);
    UInt256 s = S->txHash;

    check(reg(w, S, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "a send starts");
    confirmAt(w, s, T + 5);
    BRWalletSetBlockHeight(w, T + 10);
    check(gateIs(w, BR_SEND_GATE_OPEN) && BRWalletVerifiedMark(w) == T + 10, "6 confirmations: open, the mark at the tip");

    MGR_LOCK(m);
    m->maxConnectCount = 0;                      /* the fixture dials nobody */
    MGR_UNLOCK(m);
    BRPeerManagerRescan(m);
    check(BRPeerManagerLastBlockHeight(m) == T, "the rescan moved the manager's tip back");
    check(BRWalletVerifiedMark(w) == T, "and the mark down with it");
    check(BRWalletTransactionForHash(w, s)->blockHeight == T + 5, "the send keeps its height");
    check(gateWaitsFor(w, s, 0), "the gate is closed until the headers pass the send again");
    BRWalletSetBlockHeight(w, T + 7);
    check(gateIs(w, BR_SEND_GATE_OPEN), "the headers two past it: open");
    teardown(m, w);
}

/* ---- publish_own_record_removed: a refused publish does not read the wallet's record after the unlock */
static void scenario_publish_own_record_removed(void)
{
    BRTransaction *c[1];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 1, 1);
    BRTransaction *S = mkSend(c[0], 99000000ULL), *X = mkSend(c[0], 97000000ULL), *Y = mkSend(c[0], 96000000ULL);
    UInt256 x = X->txHash, y = Y->txHash;
    int stemmed;

    BRWalletRegisterOwnSend(w, S);
    BRTransactionFree(S);
    reg(w, X, BR_WALLET_REGISTER_CHECKED);       /* two conflicts from another device: held, invalid */
    reg(w, Y, BR_WALLET_REGISTER_CHECKED);
    check(isWalletTx(w, x) && isWalletTx(w, y) && ! BRWalletTransactionIsValid(w, BRWalletTransactionForHash(w, x)),
          "setup: the wallet holds two records as invalid; each spends a wallet coin");

    /* A caller hands the flood entry the wallet's OWN record; another thread removes it right after the unlock. */
    resetCounter();
    g_hookRan = 0; g_hookHash = x; g_hookWallet = w;
    BRPeerManagerPublishTx(m, BRWalletTransactionForHash(w, x), newCtx(), countingResult);
    check(g_hookRan == 1, "the publish was refused and the record was removed in the window after the unlock");
    check(g_cbCount == 1 && g_lastError == BR_SEND_GATE_EPUBLISH, "answered once, with the gate's code");
    check(! isHeld(w, x) && listedCount(m, x) == 0, "the record is gone from the wallet and was never listed");

    /* The same through the stem entry. */
    resetCounter();
    g_hookRan = 0; g_hookHash = y; g_hookWallet = w;
    stemmed = BRPeerManagerStemPublishTx(m, BRWalletTransactionForHash(w, y), newCtx(), countingResult);
    check(stemmed == 1 && g_hookRan == 1, "the stem entry refused it and the record was removed in the same window");
    check(g_cbCount == 1 && g_lastError == BR_SEND_GATE_EPUBLISH, "answered once, with the gate's code");
    check(! isHeld(w, y) && listedCount(m, y) == 0, "the record is gone from the wallet and was never listed");
    g_hookWallet = NULL;
    teardown(m, w);
}

/* ---- core_never_sets_history: nothing in the core turns "history complete" on ------------------ */
static void scenario_core_never_sets_history(void)
{
    BRTransaction *c[1];
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, c, 1, 0);
    uint32_t tip = BRPeerManagerLastBlockHeight(m);

    check(BRWalletVerifiedMark(w) == tip, "the manager's starting tip is the wallet's verified mark");
    /* the headers are at the tip: the manager says so itself */
    MGR_LOCK(m);
    m->syncStartHeight = 0;
    MGR_UNLOCK(m);
    BRWalletSetBlockHeight(w, tip + 3);
    check(BRWalletHistoryComplete(w) == 0, "headers at the tip: history complete stays off");
    check(BRWalletSendGateEnforced(w) == 1, "the gate is enforced from creation, with the history still off");
    check(BRWalletSendGate(w).state == BR_SEND_GATE_HISTORY_INCOMPLETE, "the gate's answer: history not complete");
    teardown(m, w);
    {
        BRWallet *w2 = mkWallet();
        BRWalletClearHistoryComplete(w2);
        BRPeerManager *m2 = BRPeerManagerNew(&BRMainNetParams, w2, (uint32_t)time(NULL), NULL, 0, NULL, 0);
        BRWalletSetBlockHeight(w2, BRPeerManagerLastBlockHeight(m2) + 3);
        check(BRWalletHistoryComplete(w2) == 0, "a wallet the platform marked not complete stays so under a manager");
        teardown(m2, w2);
    }
}

typedef struct { const char *name; void (*fn)(void); } Scenario;
static const Scenario kScenarios[] = {
    { "count_guard", scenario_count_guard },
    { "count_three", scenario_count_three },
    { "closed_012_open_3", scenario_closed_012_open_3 },
    { "g2_refuses", scenario_g2_refuses },
    { "two_at_once", scenario_two_at_once },
    { "reorg", scenario_reorg },
    { "rescan", scenario_rescan },
    { "reload", scenario_reload },
    { "mark", scenario_mark },
    { "mark_range", scenario_mark_range },
    { "stale_mark", scenario_stale_mark },
    { "unproven_height", scenario_unproven_height },
    { "receive_open", scenario_receive_open },
    { "invalid_open", scenario_invalid_open },
    { "legacy_order", scenario_legacy_order },
    { "sweep_foreign", scenario_sweep_foreign },
    { "sweep_wallet_coin", scenario_sweep_wallet_coin },
    { "other_device", scenario_other_device },
    { "server_then_p2p", scenario_server_then_p2p },
    { "history", scenario_history },
    { "signer", scenario_signer },
    { "unwired_closed", scenario_unwired_closed },
    { "twenty", scenario_twenty },
    { "build_order", scenario_build_order },
    { "publish_refused", scenario_publish_refused },
    { "requested_refused", scenario_requested_refused },
    { "hastx_listed_refused", scenario_hastx_listed_refused },
    { "hastx_record_promoted", scenario_hastx_record_promoted },
    { "own_send_promote_refused", scenario_own_send_promote_refused },
    { "republish", scenario_republish },
    { "unwired_closed_publish", scenario_unwired_closed_publish },
    { "manager_start_lowers", scenario_manager_start_lowers },
    { "manager_rescan_lowers", scenario_manager_rescan_lowers },
    { "publish_own_record_removed", scenario_publish_own_record_removed },
    { "core_never_sets_history", scenario_core_never_sets_history },
};

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    if (argc == 2 && strcmp(argv[1], "--list") == 0) {
        for (size_t i = 0; i < sizeof(kScenarios)/sizeof(*kScenarios); i++) printf("%s\n", kScenarios[i].name);
        return 0;
    }
    if (argc != 2) { fprintf(stderr, "usage: %s <scenario>|--list\n", argv[0]); return 2; }

    BRBIP39DeriveKey(g_seed, kMnemonic, NULL);
    g_mpk = BRBIP32MasterPubKeyBIP84(g_seed, sizeof(g_seed));
    g_signer = BRWalletNew(NULL, 0, g_mpk);

    for (size_t i = 0; i < sizeof(kScenarios)/sizeof(*kScenarios); i++) {
        if (strcmp(argv[1], kScenarios[i].name) != 0) continue;
        printf("-- %s --\n", kScenarios[i].name);
        kScenarios[i].fn();
        BRWalletFree(g_signer);
        if (g_fail) { printf("send_gate_kat[%s]: %d FAILED\n", argv[1], g_fail); return 1; }
        printf("send_gate_kat[%s]: ALL PASS\n", argv[1]);
        return 0;
    }
    fprintf(stderr, "unknown scenario: %s\n", argv[1]);
    return 2;
}
