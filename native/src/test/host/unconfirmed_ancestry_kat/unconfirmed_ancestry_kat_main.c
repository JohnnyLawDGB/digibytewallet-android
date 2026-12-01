// Host KAT: how deep a send may stand on the wallet's own unconfirmed coins, and what re-publishing
// an unconfirmed send must publish first (TX-QUEUE).
//
// WHAT IT PROVES.
//   depth_*     SELECT-DEPTH. A node refuses a transaction whose unconfirmed ancestors plus itself are
//               more than 25. A coin whose transaction has 23 unconfirmed ancestors is selectable (the
//               send has 24 and is the 25th transaction); one whose transaction has 24 is not, by every
//               answer selection gives: BRWalletSelectableUTXOs, BRWalletOutpointSelectable,
//               BRWalletMaxOutputAmount and BRWalletCreateTransaction. The balance still counts it,
//               and it is selectable again once the oldest send confirms.
//   ancestry_*  REPUBLISH-ANCESTRY. BRWalletUnconfirmedAncestry lists the unconfirmed wallet
//               transactions a send spends from, each after its own parents and once, then the send;
//               nothing for a send the wallet holds at a height, as invalid, or not at all; a buffer too
//               small holds the oldest part and says it is not complete; the walk is bounded, in
//               generations (100) and in input visits (10,000), and past either it lists nothing
//               for a send that is still held, valid and unconfirmed.
//
// Every send is built by hand (inputs named, signed with the wallet's keys, registered), so the chains
// are the same in every arm whatever selection would have taken. The limits are spelled as literals
// here (24, 25, 100), not as the core's macros: a changed macro fails this suite.
//
// Built three times by run.sh:
//   (default)                 the shipped core; every case passes
//   -DSELECT_DEPTH_UNFIXED    the selection walk one generation too deep (25); every DEPTH_RED case fails
//   -DANCESTRY_WALK_UNFIXED   the re-publish before the rule, the send alone; every ANCESTRY_RED case fails
//
// BRWallet.c is #included, so it is NOT on the clang line. Exit 0 = all passed.
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <stdint.h>

#include "BRWallet.c"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"
#include "BRAddress.h"

static int g_failed = 0;

static void result(const char *name, int pass)
{
    if (! pass) g_failed = 1;
    printf("RESULT %s %s\n", name, pass ? "pass" : "fail");
}

static int g_setupFailed = 0;
static void need(int c, const char *what) { if (! c) { printf("SETUP FAILED: %s\n", what); g_setupFailed = 1; g_failed = 1; } }

static const char *kMn = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
static const char *kOtherMn = "legal winner thank year wave sausage worth useful legal winner thank yellow";
static const uint8_t kSig[2] = {0x01, 0x51};
static uint8_t g_seed[64];
static BRMasterPubKey g_mpk;
static char g_foreign[75];          // an address of another wallet
static uint8_t g_foreignSpk[64];
static size_t g_foreignSpkLen;
static uint32_t g_ts = 1784980000;

#define DGB 100000000ULL
#define FEE 1000000ULL              // 0.01 DGB per hand-built send

static void fin(BRTransaction *tx)
{
    uint8_t d[BRTransactionSerialize(tx, NULL, 0)];
    size_t n = BRTransactionSerialize(tx, d, sizeof(d));
    BRTransaction *t = BRTransactionParse(d, n);
    if (t) { tx->txHash = t->txHash; tx->wtxHash = t->wtxHash; BRTransactionFree(t); }
}

// A receive from someone else: spends an outpoint the wallet knows nothing of, pays the wallet's next
// receive address. Registered; the wallet owns it. NULL when the wallet refused it.
static BRTransaction *receive(BRWallet *w, uint8_t tag, uint64_t amt, uint32_t height)
{
    BRAddress a; BRWalletUnusedAddrs(w, &a, 1, 0, 1);
    uint8_t spk[64]; size_t l = BRAddressScriptPubKey(spk, sizeof(spk), a.s);
    BRTransaction *tx = BRTransactionNew();
    uint8_t in[25] = {0x76,0xa9,0x14}; in[23] = 0x88; in[24] = 0xac;
    UInt256 h; memset(h.u8, tag, 32);

    BRTransactionAddInput(tx, h, 0, 0, in, sizeof(in), kSig, sizeof(kSig), kSig, 0, 0xffffffff);
    BRTransactionAddOutput(tx, amt, spk, l);
    fin(tx);
    tx->blockHeight = height; tx->timestamp = (height == TX_UNCONFIRMED) ? 0 : g_ts++;
    if (! BRWalletRegisterTransaction(w, tx)) { BRTransactionFree(tx); need(0, "a receive was not registered"); return NULL; }
    return tx;
}

// An unconfirmed receive with `inCount` inputs, none of them the wallet's (so nothing is signed): a
// transaction the wallet holds, valid and unconfirmed, whose walk reads that many inputs.
static BRTransaction *wideReceive(BRWallet *w, uint8_t tag, size_t inCount)
{
    BRAddress a; BRWalletUnusedAddrs(w, &a, 1, 0, 1);
    uint8_t spk[64]; size_t l = BRAddressScriptPubKey(spk, sizeof(spk), a.s);
    BRTransaction *tx = BRTransactionNew(), *t;
    uint8_t in[25] = {0x76,0xa9,0x14}; in[23] = 0x88; in[24] = 0xac;
    UInt256 h; memset(h.u8, tag, 32);
    size_t len;
    uint8_t *d;

    for (size_t i = 0; i < inCount; i++) {
        BRTransactionAddInput(tx, h, (uint32_t)i, 0, in, sizeof(in), kSig, sizeof(kSig), kSig, 0, 0xffffffff);
    }
    BRTransactionAddOutput(tx, 100 * 100000000ULL, spk, l);
    len = BRTransactionSerialize(tx, NULL, 0);
    d = malloc(len);
    len = BRTransactionSerialize(tx, d, len);
    t = BRTransactionParse(d, len);
    free(d);
    if (t) { tx->txHash = t->txHash; tx->wtxHash = t->wtxHash; BRTransactionFree(t); }
    tx->blockHeight = TX_UNCONFIRMED; tx->timestamp = 0;
    if (! BRWalletRegisterTransaction(w, tx)) { BRTransactionFree(tx); need(0, "a wide receive was not registered"); return NULL; }
    return tx;
}

typedef struct { const BRTransaction *tx; uint32_t n; } In;

// One of the wallet's own sends, built by hand: spends the named wallet outputs, pays `walletOuts`
// of the wallet's own change addresses (outputs 0..walletOuts-1, equal shares) and 1 DGB to another
// wallet (the last output), and FEE. Signed with the wallet's keys. With `register` it is registered
// unconfirmed and the wallet owns it; without, the caller does.
static BRTransaction *spend(BRWallet *w, const In *ins, size_t inCount, size_t walletOuts, int doRegister)
{
    BRAddress chg[4];
    BRTransaction *tx = BRTransactionNew();
    uint64_t total = 0;

    if (walletOuts > 4) walletOuts = 4;
    BRWalletUnusedAddrs(w, chg, (uint32_t)walletOuts, 1, 1);
    for (size_t i = 0; i < inCount; i++) {
        const BRTxOutput *o = &ins[i].tx->outputs[ins[i].n];
        BRTransactionAddInput(tx, ins[i].tx->txHash, ins[i].n, o->amount, o->script, o->scriptLen, NULL, 0, NULL, 0,
                              TXIN_SEQUENCE);
        total += o->amount;
    }
    for (size_t i = 0; i < walletOuts; i++) {
        uint8_t spk[64]; size_t l = BRAddressScriptPubKey(spk, sizeof(spk), chg[i].s);
        BRTransactionAddOutput(tx, (total - DGB - FEE) / walletOuts, spk, l);
    }
    BRTransactionAddOutput(tx, DGB, g_foreignSpk, g_foreignSpkLen);
    tx->blockHeight = TX_UNCONFIRMED; tx->timestamp = 0;
    if (BRWalletSignTransaction(w, tx, 0, g_seed, sizeof(g_seed)) != 1) {
        BRTransactionFree(tx); need(0, "a hand-built send did not sign"); return NULL;
    }
    if (doRegister && ! BRWalletRegisterTransaction(w, tx)) {
        BRTransactionFree(tx); need(0, "a hand-built send was not registered"); return NULL;
    }
    return tx;
}

static BRWallet *newWallet(void) { return BRWalletNew(NULL, 0, g_mpk); }

// Extends a train: chain[0] spends the confirmed coin `coin`, each later one the one before it. On
// return chain[0..count-1] are registered. Returns 0 when a send could not be built.
static int train(BRWallet *w, const BRTransaction *coin, BRTransaction **chain, size_t from, size_t count)
{
    for (size_t i = from; i < count; i++) {
        In in = { (i == 0) ? coin : chain[i - 1], 0 };
        chain[i] = spend(w, &in, 1, 1, 1);
        if (! chain[i]) return 0;
    }
    return 1;
}

// The four answers selection gives about the wallet's one coin, `coin`:0, as a bit set.
#define SEL_LIST     1   // BRWalletSelectableUTXOs lists it
#define SEL_OUTPOINT 2   // BRWalletOutpointSelectable
#define SEL_MAX      4   // BRWalletMaxOutputAmount is above 0
#define SEL_CREATE   8   // BRWalletCreateTransaction builds a send that spends it
static int selection(BRWallet *w, const BRTransaction *coin)
{
    int r = 0;
    BRUTXO u[4];
    size_t n = BRWalletSelectableUTXOs(w, u, 4);
    BRTransaction *s;

    if (n == 1 && BRWalletSelectableUTXOs(w, NULL, 0) == 1 && UInt256Eq(u[0].hash, coin->txHash) && u[0].n == 0) r |= SEL_LIST;
    if (BRWalletOutpointSelectable(w, coin->txHash, 0)) r |= SEL_OUTPOINT;
    if (BRWalletMaxOutputAmount(w) > 0) r |= SEL_MAX;
    s = BRWalletCreateTransaction(w, DGB, g_foreign);
    if (s && s->inCount == 1 && UInt256Eq(s->inputs[0].txHash, coin->txHash)) r |= SEL_CREATE;
    if (s) BRTransactionFree(s);
    return r;
}

static int isAt(const UInt256 *list, size_t i, const BRTransaction *tx) { return tx && UInt256Eq(list[i], tx->txHash); }

#define TRAIN_MAX 120

int main(void)
{
    BRWallet *w, *other;
    BRTransaction *coin, *chain[TRAIN_MAX] = { 0 };
    UInt256 out[200];
    size_t n;
    int complete, sel;

    setvbuf(stdout, NULL, _IONBF, 0);
    BRBIP39DeriveKey(g_seed, kMn, NULL);
    g_mpk = BRBIP32MasterPubKeyBIP84(g_seed, sizeof(g_seed));
    {
        uint8_t seed2[64]; BRAddress a;
        BRBIP39DeriveKey(seed2, kOtherMn, NULL);
        other = BRWalletNew(NULL, 0, BRBIP32MasterPubKeyBIP84(seed2, sizeof(seed2)));
        BRWalletUnusedAddrs(other, &a, 1, 0, 1);
        snprintf(g_foreign, sizeof(g_foreign), "%s", a.s);
        g_foreignSpkLen = BRAddressScriptPubKey(g_foreignSpk, sizeof(g_foreignSpk), a.s);
        BRWalletFree(other);
    }

    // ---- SELECT-DEPTH: one confirmed coin, then a train of the wallet's own sends, each spending the
    // change of the one before. After k sends the wallet's one coin is the change of send k, whose
    // transaction has k-1 unconfirmed ancestors.
    w = newWallet();
    coin = receive(w, 0x11, 10000 * DGB, 700000);
    need(coin != NULL && train(w, coin, chain, 0, 24), "the first 24 sends");
    if (g_setupFailed) return 1;

    // 24 sends: the coin's transaction has 23 unconfirmed ancestors. A send that spends it has 24 and
    // is the 25th transaction of the chain: the most a node takes.
    sel = selection(w, chain[23]);
    result("depth_23_ancestors_selectable", sel == (SEL_LIST | SEL_OUTPOINT | SEL_MAX | SEL_CREATE));

    // 25 sends: the coin's transaction has 24. A send that spends it would have 25 and be the 26th.
    need(train(w, coin, chain, 24, 25), "send 25");
    sel = selection(w, chain[24]);
    result("depth_24_ancestors_not_listed", ! (sel & SEL_LIST) && BRWalletSelectableUTXOs(w, NULL, 0) == 0);
    result("depth_24_ancestors_outpoint_not_selectable", ! (sel & SEL_OUTPOINT));
    result("depth_24_ancestors_no_spendable_maximum", ! (sel & SEL_MAX));
    result("depth_24_ancestors_send_refused", ! (sel & SEL_CREATE));
    // the display is not changed: the balance still counts the coin, and the wallet still holds it
    {
        BRUTXO u[2];
        result("depth_24_ancestors_balance_still_counts_it",
               BRWalletBalance(w) == chain[24]->outputs[0].amount && BRWalletUTXOs(w, u, 2) == 1 &&
               UInt256Eq(u[0].hash, chain[24]->txHash));
    }

    // 26 sends: 25 ancestors. Refused before the fix too, so the comparison arm is exactly one deeper.
    need(train(w, coin, chain, 25, 26), "send 26");
    result("depth_25_ancestors_not_selected", selection(w, chain[25]) == 0);

    // The oldest send confirms: every count drops by one. Sends 2..26 are 25 unconfirmed, the coin's
    // transaction has 24 above it: still not selectable. A second confirmation: 23, selectable again.
    {
        UInt256 h = chain[0]->txHash;
        int before, after;
        BRWalletUpdateTransactions(w, &h, 1, 700001, g_ts++);
        before = selection(w, chain[25]);
        h = chain[1]->txHash;
        BRWalletUpdateTransactions(w, &h, 1, 700002, g_ts++);
        after = selection(w, chain[25]);
        result("depth_confirmations_bring_the_coin_back",
               before == 0 && after == (SEL_LIST | SEL_OUTPOINT | SEL_MAX | SEL_CREATE));
    }
    result("depth_constant_is_24", BR_WALLET_MAX_UNCONFIRMED_ANCESTORS == 24);
    BRWalletFree(w);

    // ---- REPUBLISH-ANCESTRY
    memset(chain, 0, sizeof(chain));
    w = newWallet();
    coin = receive(w, 0x21, 10000 * DGB, 700000);
    need(coin != NULL && train(w, coin, chain, 0, 3), "a train of three");
    if (g_setupFailed) return 1;

    // a send whose parent is confirmed is published alone
    complete = -1;
    n = BRWalletUnconfirmedAncestry(w, chain[0]->txHash, out, 25, &complete);
    result("ancestry_confirmed_parent_send_alone", n == 1 && isAt(out, 0, chain[0]) && complete == 1);

    // a train: oldest first, the send last
    complete = -1;
    n = BRWalletUnconfirmedAncestry(w, chain[2]->txHash, out, 25, &complete);
    result("ancestry_train_parents_first", n == 3 && isAt(out, 0, chain[0]) && isAt(out, 1, chain[1]) &&
                                           isAt(out, 2, chain[2]) && complete == 1);

    // a buffer too small: the oldest part, parents first, and the answer says it is not the whole
    complete = -1;
    n = BRWalletUnconfirmedAncestry(w, chain[2]->txHash, out, 2, &complete);
    result("ancestry_small_buffer_oldest_part", n == 2 && isAt(out, 0, chain[0]) && isAt(out, 1, chain[1]) && complete == 0);

    // no buffer at all writes nothing; a NULL `complete` is allowed
    complete = -1;
    n = BRWalletUnconfirmedAncestry(w, chain[2]->txHash, NULL, 0, &complete);
    result("ancestry_no_buffer_nothing", n == 0 && complete == 0 &&
                                         BRWalletUnconfirmedAncestry(w, chain[2]->txHash, out, 0, NULL) == 0 &&
                                         BRWalletUnconfirmedAncestry(w, chain[0]->txHash, out, 25, NULL) == 1);

    // a hash the wallet does not hold
    {
        UInt256 h; memset(h.u8, 0xee, 32);
        complete = -1;
        n = BRWalletUnconfirmedAncestry(w, h, out, 25, &complete);
        result("ancestry_unknown_hash_nothing", n == 0 && complete == 0);
    }

    // the oldest confirms: it leaves the list, and it is never listed for itself
    {
        UInt256 h = chain[0]->txHash;
        int c2 = -1;
        size_t n2;
        BRWalletUpdateTransactions(w, &h, 1, 700001, g_ts++);
        complete = -1;
        n = BRWalletUnconfirmedAncestry(w, chain[2]->txHash, out, 25, &complete);
        result("ancestry_confirmed_ancestor_left_out", n == 2 && isAt(out, 0, chain[1]) && isAt(out, 1, chain[2]) && complete == 1);
        n2 = BRWalletUnconfirmedAncestry(w, chain[0]->txHash, out, 25, &c2);
        result("ancestry_confirmed_send_nothing", n2 == 0 && c2 == 0);
    }
    BRWalletFree(w);

    // a send that merges two unconfirmed coins with a common parent: each named once, the common
    // parent before both, the send last
    {
        BRTransaction *r, *a, *b, *m;
        In in;
        w = newWallet();
        coin = receive(w, 0x31, 10000 * DGB, 700000);
        in.tx = coin; in.n = 0; r = spend(w, &in, 1, 2, 1);          // two wallet outputs
        need(r != NULL, "the common parent"); if (g_setupFailed) return 1;
        in.tx = r; in.n = 0; a = spend(w, &in, 1, 1, 1);
        in.tx = r; in.n = 1; b = spend(w, &in, 1, 1, 1);
        need(a && b, "the two middle sends"); if (g_setupFailed) return 1;
        { In two[2] = { { a, 0 }, { b, 0 } }; m = spend(w, two, 2, 1, 1); }
        need(m != NULL, "the merging send"); if (g_setupFailed) return 1;
        complete = -1;
        n = BRWalletUnconfirmedAncestry(w, m->txHash, out, 25, &complete);
        result("ancestry_merge_each_once_parents_first",
               n == 4 && complete == 1 && isAt(out, 0, r) && isAt(out, 3, m) &&
               ((isAt(out, 1, a) && isAt(out, 2, b)) || (isAt(out, 1, b) && isAt(out, 2, a))));
        BRWalletFree(w);
    }

    // an unconfirmed receive the wallet holds is one of its transactions: a send that spends it goes
    // out behind it
    {
        BRTransaction *recv, *child;
        In in;
        w = newWallet();
        recv = receive(w, 0x41, 100 * DGB, TX_UNCONFIRMED);
        need(recv != NULL, "the unconfirmed receive"); if (g_setupFailed) return 1;
        in.tx = recv; in.n = 0; child = spend(w, &in, 1, 1, 1);
        need(child != NULL, "the send that spends it"); if (g_setupFailed) return 1;
        complete = -1;
        n = BRWalletUnconfirmedAncestry(w, child->txHash, out, 25, &complete);
        result("ancestry_unconfirmed_receive_goes_first", n == 2 && isAt(out, 0, recv) && isAt(out, 1, child) && complete == 1);
        BRWalletFree(w);
    }

    // a send that lost its coin to a confirmed transaction is invalid and cannot confirm: nothing is
    // listed for it, nor for a send built on it
    {
        BRTransaction *x, *child, *winner;
        In in;
        UInt256 xh, ch;
        w = newWallet();
        coin = receive(w, 0x51, 10000 * DGB, 700000);
        in.tx = coin; in.n = 0;
        winner = spend(w, &in, 1, 2, 0);                              // signed now, registered below, at a height
        x = spend(w, &in, 1, 1, 1);
        need(winner && x, "the two sends of one coin"); if (g_setupFailed) return 1;
        in.tx = x; in.n = 0; child = spend(w, &in, 1, 1, 1);
        need(child != NULL, "the send on the loser"); if (g_setupFailed) return 1;
        xh = x->txHash; ch = child->txHash;
        // before the conflict both are valid and each is listed (itself last, in every arm)
        need(BRWalletUnconfirmedAncestry(w, xh, out, 25, NULL) == 1 && isAt(out, 0, x) &&
             BRWalletUnconfirmedAncestry(w, ch, out, 25, &complete) >= 1 && complete == 1,
             "before the conflict both sends are listed");
        winner->blockHeight = 700001; winner->timestamp = g_ts++;
        if (! BRWalletRegisterTransaction(w, winner)) { BRTransactionFree(winner); need(0, "the confirmed winner was not registered"); return 1; }
        need(BRWalletTransactionForHash(w, xh) != NULL && ! BRWalletTransactionIsValid(w, BRWalletTransactionForHash(w, xh)),
             "the loser is held, as invalid");
        {
            int c1 = -1, c2 = -1;
            size_t n1 = BRWalletUnconfirmedAncestry(w, xh, out, 25, &c1);
            size_t n2 = BRWalletUnconfirmedAncestry(w, ch, out, 25, &c2);
            result("ancestry_invalid_send_nothing", n1 == 0 && c1 == 0 && n2 == 0 && c2 == 0);
        }
        BRWalletFree(w);
    }

    // a train left by an older version: 26 sends. Asked with the sweep's buffer of 25, send 25 comes
    // back whole, and send 26 as its 25 ancestors, oldest first, not complete (they are published;
    // send 26 waits for the oldest to confirm).
    memset(chain, 0, sizeof(chain));
    w = newWallet();
    coin = receive(w, 0x61, 10000 * DGB, 700000);
    need(coin != NULL && train(w, coin, chain, 0, 26), "a train of 26");
    if (g_setupFailed) return 1;
    {
        int ok = 1;
        complete = -1;
        n = BRWalletUnconfirmedAncestry(w, chain[24]->txHash, out, 25, &complete);
        for (size_t i = 0; i < 25 && i < n; i++) ok = ok && isAt(out, i, chain[i]);
        result("ancestry_train_of_25_whole", n == 25 && ok && complete == 1);
        ok = 1; complete = -1;
        n = BRWalletUnconfirmedAncestry(w, chain[25]->txHash, out, 25, &complete);
        for (size_t i = 0; i < 25 && i < n; i++) ok = ok && isAt(out, i, chain[i]);
        result("ancestry_train_of_26_oldest_25", n == 25 && ok && complete == 0);
    }

    // the walk is bounded at 100 generations: send 100 is listed whole; send 101 is not walked to its
    // root, so nothing is written for it (no hash is ever named without its ancestors)
    need(train(w, coin, chain, 26, 101), "a train of 101");
    if (g_setupFailed) return 1;
    {
        int ok = 1, c2 = -1;
        size_t n2;
        complete = -1;
        n = BRWalletUnconfirmedAncestry(w, chain[99]->txHash, out, 200, &complete);
        for (size_t i = 0; i < 100 && i < n; i++) ok = ok && isAt(out, i, chain[i]);
        n2 = BRWalletUnconfirmedAncestry(w, chain[100]->txHash, out, 200, &c2);
        result("ancestry_walk_bounded_at_100_generations", n == 100 && ok && complete == 1 && n2 == 0 && c2 == 0);
    }
    BRWalletFree(w);

    // The other bound: 10,000 input visits, and every input read is one, whoever owns the coin it
    // spends. A transaction with 10,000 inputs is listed; one with 10,001 uses the visits up before
    // anything is written, so the answer is nothing, not complete -- for a transaction the wallet
    // holds, valid and unconfirmed. The contract (BRWallet.h) names that answer and what the platform
    // does with it: it publishes the transaction alone.
    {
        BRTransaction *fits, *over;
        int c1 = -1, c2 = -1;
        size_t n1, n2;
        w = newWallet();
        fits = wideReceive(w, 0x71, 10000);
        over = wideReceive(w, 0x72, 10001);
        need(fits && over, "the two wide receives"); if (g_setupFailed) return 1;
        n1 = BRWalletUnconfirmedAncestry(w, fits->txHash, out, 25, &c1);
        n2 = BRWalletUnconfirmedAncestry(w, over->txHash, out, 25, &c2);
        result("ancestry_visit_budget_spent_lists_nothing",
               n1 == 1 && isAt(out, 0, fits) && c1 == 1 && n2 == 0 && c2 == 0 &&
               BRWalletTransactionForHash(w, over->txHash) == over && over->blockHeight == TX_UNCONFIRMED &&
               BRWalletTransactionIsValid(w, over));
        BRWalletFree(w);
    }

    printf(g_failed == 0 ? "ALL PASS\n" : "SOME FAILED\n");
    return g_failed ? 1 : 0;
}
