// Host KAT: an unconfirmed transaction that spends a wallet coin is registered only when it validly
// signs that coin; the wallet's own sends, other holders of the phrase and blocks are unaffected.
//
// WHAT IT PROVES.
//   [1] BRTransactionVerifyInput accepts a real signature and refuses a tampered one, for each type
//       the wallet signs: P2PKH, P2SH-P2WPKH (BIP49), P2WPKH, P2TR key path.
//   [2] A relayed unconfirmed tx with a junk scriptSig that spends the wallet's confirmed coin C is
//       refused and not kept: C stays unspent, the balance is unchanged, and a send spends C and signs.
//   [3] The wallet's own signed sends register at once through the checked path: P2WPKH, legacy
//       P2PKH, P2TR, and a DigiDollar transfer (P2TR token input + P2WPKH fee input).
//   [4] A validly signed spend from another wallet holding the same phrase registers unconfirmed.
//   [5] A tampered copy of a valid spend (an output changed) is refused.
//   [6] A P2TR spend beside an input whose prevout the wallet does not hold cannot be checked (BIP341
//       commits every prevout) and is refused while unconfirmed; the same tx registers once confirmed,
//       and through BRWalletRegisterTransactionTrusted (a block's tx list proven against its header).
//   [7] A junk-signature spend in a block (confirmed, or delivered through the trusted path) registers
//       as before: confirmed transactions are not second-guessed.
//   [8] One selection's own-unconfirmed walk is bounded in total, not per coin: 900 coins of a forged
//       chain (put in through the trusted path) cost at most SELECT_WALK_BUDGET input visits.
//   [9] A server's height proves nothing: a junk-signature spend registered with a server-reported
//       height (BRWalletRegisterTransactionUnproven) is refused, as is one that arrived before its coin
//       and is then promoted by a server (BRWalletUpdateTransactionsUnproven); a validly signed spend
//       with a server-reported height registers and spends the coin.
//  [10] Trust does not outlive its reason. A junk-signature spend of C delivered in a block (the trusted
//       path) spends C while confirmed; once a reorg takes it back to unconfirmed (BRWalletSetTxUnconfirmedAfter
//       or BRWalletUpdateTransactions to TX_UNCONFIRMED) it no longer spends C. A validly signed one still
//       does. A trusted junk spend registered before its coin is known does not spend the coin once it arrives.
//  [11] ACCOUNT TREES: a spend of an account coin made by ANOTHER wallet app on the same phrase (it signs
//       with the same m/44' or m/49' key and sends its change to its own change chain). Relayed
//       unconfirmed, it is checked like any spend of a wallet coin and registers; delivered in a block
//       it registers; a junk-signature one is refused. Then THE RELOAD: a second wallet opened from the
//       first one's transactions, as the bridge does at every unlock, judges none of those spends
//       unsigned and counts no coin twice: the same balance, the same account balance, the same spent
//       outpoints. At open the saved records are loaded BEFORE the account chains exist
//       (BRWalletOpenWithKeys, then BRWalletSetAccountKeys re-runs the balance), which is the order
//       this case exists for. A held case: no defect was found, so there is no comparison arm.
// Recorded red against core b2ba065 (trust was a standing exemption): the [10] reorg and late-coin checks fail.
// Recorded red against core 887cc82: [2] registers the junk-signature spend, C is spent and the send
// fails or spends the forged change; [5] registers the tampered copy; [8] visits ~900x more.
//
// BRWallet.c is #included (WALLET_KAT_COUNT_WALK and wallet internals), so it is NOT on the clang line.
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <stdint.h>

#include "BRWallet.c"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"
#include "BRAddress.h"
#include "BRDigiDollar.h"
#include "BRWalletOpen.h"

static int g_fail = 0;
static void ck(int c, const char *what) { printf(c ? "  ok   %s\n" : "  FAIL %s\n", what); if (!c) g_fail++; }

static const char *kMn = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
static const uint8_t kSig[2] = {0x01, 0x51};   // junk scriptSig
static uint8_t g_seed[64];
static BRMasterPubKey g_mpk84, g_mpk86;
static uint32_t g_ts = 1784980000;

static BRTransaction *wire(const BRTransaction *tx) {   // what a peer would hand over
    uint8_t d[BRTransactionSerialize(tx, NULL, 0)];
    size_t n = BRTransactionSerialize(tx, d, sizeof(d));
    return BRTransactionParse(d, n);
}
static void fin(BRTransaction *tx) {
    BRTransaction *t = wire(tx);
    if (t) { tx->txHash = t->txHash; tx->wtxHash = t->wtxHash; BRTransactionFree(t); }
}
static BRWallet *mkWallet(void) {
    BRWallet *w = BRWalletNew(NULL, 0, g_mpk84);
    BRWalletSetTaprootKey(w, g_mpk86);
    return w;
}
// A confirmed (or not) receive of `amt` to the wallet address of `type` (0 legacy, 1 P2WPKH, 2 P2TR),
// funded by a foreign input. Deterministic in (tag, type), so two wallets on one phrase build the same tx.
static BRTransaction *receive(BRWallet *w, int type, uint64_t amt, uint8_t tag, uint32_t height) {
    BRAddress a; BRWalletUnusedAddrs(w, &a, 1, 0, type);
    uint8_t spk[64]; size_t l = BRAddressScriptPubKey(spk, sizeof(spk), a.s);
    UInt256 prev; memset(prev.u8, tag, 32);
    BRTransaction *tx = BRTransactionNew();
    uint8_t in[25] = {0x76,0xa9,0x14}; in[23] = 0x88; in[24] = 0xac;
    BRTransactionAddInput(tx, prev, 0, 0, in, sizeof(in), kSig, sizeof(kSig), kSig, 0, 0xffffffff);
    BRTransactionAddOutput(tx, amt, spk, l);
    fin(tx);
    tx->blockHeight = height; tx->timestamp = (height == TX_UNCONFIRMED) ? 0 : 1784980000;
    return tx;
}
// A tx spending (h, n) with a junk scriptSig, paying `amt` back to the wallet.
static BRTransaction *junkSpend(BRWallet *w, UInt256 h, uint32_t n, uint64_t amt, uint32_t height) {
    BRAddress a; BRWalletUnusedAddrs(w, &a, 1, 1, 1);
    uint8_t spk[64]; size_t l = BRAddressScriptPubKey(spk, sizeof(spk), a.s);
    BRTransaction *tx = BRTransactionNew();
    uint8_t in[25] = {0x76,0xa9,0x14}; in[23] = 0x88; in[24] = 0xac;
    BRTransactionAddInput(tx, h, n, 0, in, sizeof(in), kSig, sizeof(kSig), kSig, 0, 0xffffffff);
    BRTransactionAddOutput(tx, amt, spk, l);
    fin(tx);
    tx->blockHeight = height; tx->timestamp = (height == TX_UNCONFIRMED) ? 0 : g_ts++;
    return tx;
}
// Build + sign a send of amt in w, and return it as a peer would deliver it (unconfirmed).
static BRTransaction *signedSend(BRWallet *w, uint64_t amt) {
    BRAddress d; BRWalletUnusedAddrs(w, &d, 1, 1, 1);
    BRTransaction *s = BRWalletCreateTransaction(w, amt, d.s);
    if (!s) return NULL;
    int ok = BRWalletSignTransaction(w, s, 0, g_seed, sizeof(g_seed));
    BRTransaction *t = ok ? wire(s) : NULL;
    BRTransactionFree(s);
    return t;
}
// Register through the checked path; free when not taken. Returns 1 when the wallet holds it.
static int regChecked(BRWallet *w, BRTransaction *tx) {
    UInt256 h = tx->txHash;
    BRWalletRegisterTransaction(w, tx);
    int held = BRWalletTransactionForHash(w, h) == tx;
    if (!held) BRTransactionFree(tx);
    return held;
}
// Attach each input's prevout (script, amount) from `prevs`, as BRTransactionVerifyInput expects.
static void attach(BRTransaction *tx, BRTransaction *const prevs[], size_t n) {
    for (size_t i = 0; i < tx->inCount; i++)
        for (size_t k = 0; k < n; k++)
            if (UInt256Eq(prevs[k]->txHash, tx->inputs[i].txHash)) {
                BRTxOutput *o = &prevs[k]->outputs[tx->inputs[i].index];
                BRTxInputSetScript(&tx->inputs[i], o->script, o->scriptLen);
                tx->inputs[i].amount = o->amount;
            }
}

int main(void) {
    setvbuf(stdout, NULL, _IONBF, 0);
    BRBIP39DeriveKey(g_seed, kMn, NULL);
    g_mpk84 = BRBIP32MasterPubKeyBIP84(g_seed, sizeof(g_seed));
    g_mpk86 = BRBIP32MasterPubKeyBIP86(g_seed, sizeof(g_seed));

    printf("[1] BRTransactionVerifyInput, per script type\n");
    {
        BRKey key; BRBIP32PrivKey(&key, g_seed, sizeof(g_seed), SEQUENCE_EXTERNAL_CHAIN, 7);
        uint8_t pk[33]; BRKeyPubKey(&key, pk, sizeof(pk));
        UInt160 h = BRKeyHash160(&key);
        uint8_t p2pkh[25] = {OP_DUP, OP_HASH160, 20}; memcpy(&p2pkh[3], h.u8, 20); p2pkh[23] = OP_EQUALVERIFY; p2pkh[24] = OP_CHECKSIG;
        uint8_t p2wpkh[22] = {OP_0, 20}; memcpy(&p2wpkh[2], h.u8, 20);
        uint8_t redeem[22] = {OP_0, 20}; memcpy(&redeem[2], h.u8, 20);
        UInt160 rh; BRHash160(&rh, redeem, sizeof(redeem));
        uint8_t p2sh[23] = {OP_HASH160, 20}; memcpy(&p2sh[2], rh.u8, 20); p2sh[22] = OP_EQUAL;
        uint8_t p2tr[34] = {OP_1, 32}; BRKeyTaprootOutputKey(&key, &p2tr[2]);
        struct { const char *name; const uint8_t *s; size_t l; } types[] = {
            { "P2PKH", p2pkh, sizeof(p2pkh) }, { "P2SH-P2WPKH", p2sh, sizeof(p2sh) },
            { "P2WPKH", p2wpkh, sizeof(p2wpkh) }, { "P2TR", p2tr, sizeof(p2tr) } };
        for (size_t t = 0; t < 4; t++) {
            UInt256 prev; memset(prev.u8, (uint8_t)(0x90 + t), 32);
            BRTransaction *tx = BRTransactionNew();
            BRTransactionAddInput(tx, prev, 1, 50000000ULL, types[t].s, types[t].l, NULL, 0, NULL, 0, TXIN_SEQUENCE);
            BRTransactionAddOutput(tx, 40000000ULL, p2wpkh, sizeof(p2wpkh));
            int signedOk = BRTransactionSign(tx, 0, &key, 1);
            BRTransaction *w1 = wire(tx);
            char m[128];
            if (w1) { w1->inputs[0].amount = 50000000ULL; BRTxInputSetScript(&w1->inputs[0], types[t].s, types[t].l); }
            snprintf(m, sizeof(m), "%s: a real signature verifies", types[t].name);
            ck(signedOk && w1 && BRTransactionVerifyInput(w1, 0) == 1, m);
            if (w1) {
                w1->outputs[0].amount -= 1000;                      // tamper: an output changes
                snprintf(m, sizeof(m), "%s: the signature does not cover a changed output", types[t].name);
                ck(BRTransactionVerifyInput(w1, 0) == 0, m);
                w1->outputs[0].amount += 1000;
                w1->inputs[0].amount = 50000001ULL;                 // tamper: the prevout amount (segwit commits it)
                if (t > 0) {
                    snprintf(m, sizeof(m), "%s: the signature does not cover another amount", types[t].name);
                    ck(BRTransactionVerifyInput(w1, 0) == 0, m);
                }
                BRTransactionFree(w1);
            }
            BRTransactionFree(tx);
        }
        BRKeyClean(&key);
    }

    printf("[2] a junk-signature spend of a wallet coin is refused while unconfirmed\n");
    BRWallet *w = mkWallet();
    BRTransaction *C = receive(w, 1, 100000000ULL, 0x11, 700000);
    BRWalletRegisterTransaction(w, C);
    BRTransaction *T = junkSpend(w, C->txHash, 0, 99000000ULL, TX_UNCONFIRMED);
    ck(regChecked(w, T) == 0, "the junk-signature spend is refused and not kept");
    ck(BRWalletOutpointSpent(w, C->txHash, 0) == 0 && BRWalletBalance(w) == 100000000ULL, "C stays unspent; balance unchanged");
    {
        BRTransaction *s = signedSend(w, 50000000ULL);
        ck(s && s->inCount == 1 && UInt256Eq(s->inputs[0].txHash, C->txHash), "a send spends C and signs");
        printf("[3] the wallet's own sends register through the checked path\n");
        ck(s && regChecked(w, s) == 1, "own P2WPKH send registers unconfirmed");
    }
    BRWalletFree(w);
    {
        BRWallet *w2 = mkWallet();
        BRWalletRegisterTransaction(w2, receive(w2, 0, 100000000ULL, 0x21, 700000));
        BRTransaction *s = signedSend(w2, 50000000ULL);
        ck(s && regChecked(w2, s) == 1, "own legacy P2PKH send registers unconfirmed");
        BRWalletFree(w2);
        w2 = mkWallet();
        BRWalletRegisterTransaction(w2, receive(w2, 2, 100000000ULL, 0x22, 700000));
        BRWalletRegisterTransaction(w2, receive(w2, 1, 100000000ULL, 0x23, 700000));
        s = signedSend(w2, 150000000ULL);
        ck(s && s->inCount == 2 && regChecked(w2, s) == 1, "own P2TR + P2WPKH send registers unconfirmed");
        BRWalletFree(w2);
    }
    {
        BRWallet *wd = mkWallet();
        BRAddress ta = BRWalletReceiveAddress(wd, 2);
        uint8_t spk[64]; size_t spkLen = BRAddressScriptPubKey(spk, sizeof(spk), ta.s);
        BRTransaction *dd = BRTransactionNew();
        dd->version = 0x02000770;
        UInt256 ph; memset(ph.u8, 0x31, 32);
        BRTransactionAddInput(dd, ph, 0, 0, spk, spkLen, kSig, 0, kSig, 0, 0xffffffff);
        BRTransactionAddOutput(dd, 0, spk, spkLen);
        uint8_t orr[9] = {0x6a,0x02,0x44,0x44,0x01,0x02,0x02,0x10,0x27};
        BRTransactionAddOutput(dd, 0, orr, sizeof(orr));
        fin(dd); dd->blockHeight = 23700000; dd->timestamp = 1784980000;
        BRWalletRegisterTransaction(wd, dd);
        BRWalletRegisterTransaction(wd, receive(wd, 1, 100000000ULL, 0x32, 23700000));
        uint8_t rk[32]; memset(rk, 0x5a, 32); rk[0] = 0x02;
        BRTransaction *t = BRWalletCreateDigiDollarTransfer(wd, ta.s[0] ? (const uint8_t *)&spk[2] : rk, 4000);
        int ok = t && BRWalletSignTransaction(wd, t, 0, g_seed, sizeof(g_seed)) == 1;
        BRTransaction *wt = ok ? wire(t) : NULL;
        ck(wt && regChecked(wd, wt) == 1, "own DigiDollar transfer (P2TR token + P2WPKH fee) registers unconfirmed");
        if (t) BRTransactionFree(t);
        BRWalletFree(wd);
    }

    printf("[4] another wallet on the same phrase\n");
    {
        BRWallet *a = mkWallet(), *b = mkWallet();
        BRWalletRegisterTransaction(a, receive(a, 1, 100000000ULL, 0x41, 700000));
        BRWalletRegisterTransaction(b, receive(b, 1, 100000000ULL, 0x41, 700000));
        BRTransaction *s = signedSend(b, 30000000ULL);
        BRTransaction *s2 = s ? wire(s) : NULL;
        ck(s && regChecked(a, s) == 1, "its validly signed spend registers unconfirmed");
        printf("[5] a tampered copy of a valid spend\n");
        BRWallet *c = mkWallet();
        BRWalletRegisterTransaction(c, receive(c, 1, 100000000ULL, 0x41, 700000));
        if (s2) { s2->outputs[0].amount += 1000000; fin(s2); }
        ck(s2 && regChecked(c, s2) == 0, "the tampered copy is refused");
        BRWalletFree(a); BRWalletFree(b); BRWalletFree(c);
    }

    printf("[6] a P2TR spend beside an unknown prevout\n");
    {
        BRWallet *wt = mkWallet();
        BRTransaction *R = receive(wt, 2, 100000000ULL, 0x51, 700000);
        BRWalletRegisterTransaction(wt, R);
        UInt256 foreign; memset(foreign.u8, 0x52, 32);
        uint8_t fspk[22] = {OP_0, 20}; memset(&fspk[2], 0x77, 20);
        BRAddress d; BRWalletUnusedAddrs(wt, &d, 1, 1, 1);
        uint8_t dspk[64]; size_t dl = BRAddressScriptPubKey(dspk, sizeof(dspk), d.s);
        BRTransaction *u = BRTransactionNew();
        BRTransactionAddInput(u, R->txHash, 0, 100000000ULL, R->outputs[0].script, R->outputs[0].scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
        BRTransactionAddInput(u, foreign, 0, 5000000ULL, fspk, sizeof(fspk), NULL, 0, NULL, 0, TXIN_SEQUENCE);
        BRTransactionAddOutput(u, 104000000ULL, dspk, dl);
        BRWalletSignTransaction(wt, u, 0, g_seed, sizeof(g_seed));          // signs the P2TR input only
        BRTxInputSetSignature(&u->inputs[1], kSig, 0);                       // the other party's part, here empty
        BRTxInputSetWitness(&u->inputs[1], kSig, 0);
        BRTransaction *x = wire(u), *y = wire(u), *z = wire(u);
        ck(x && regChecked(wt, x) == 0, "refused while unconfirmed (the P2TR signature cannot be checked)");
        if (y) { y->blockHeight = 700001; y->timestamp = g_ts++; }
        ck(y && regChecked(wt, y) == 1, "registered once confirmed");
        BRWalletFree(wt);
        wt = mkWallet();
        BRWalletRegisterTransaction(wt, receive(wt, 2, 100000000ULL, 0x51, 700000));
        ck(z && BRWalletRegisterTransactionTrusted(wt, z) == 1, "registered through the trusted (block) path");
        BRWalletFree(wt);
        BRTransactionFree(u);
    }

    printf("[7] junk signatures in a block are not second-guessed\n");
    {
        BRWallet *wb = mkWallet();
        BRTransaction *C2 = receive(wb, 1, 100000000ULL, 0x61, 700000);
        BRWalletRegisterTransaction(wb, C2);
        ck(regChecked(wb, junkSpend(wb, C2->txHash, 0, 99000000ULL, 700002)) == 1, "a confirmed junk-signature spend registers");
        BRWalletFree(wb);
        wb = mkWallet();
        C2 = receive(wb, 1, 100000000ULL, 0x61, 700000);
        BRWalletRegisterTransaction(wb, C2);
        ck(BRWalletRegisterTransactionTrusted(wb, junkSpend(wb, C2->txHash, 0, 99000000ULL, TX_UNCONFIRMED)) == 1,
           "and so does one delivered through the trusted path");
        BRWalletFree(wb);
    }

    printf("[8] one selection's own-unconfirmed walk is bounded in total\n");
    {
        BRWallet *wf = mkWallet();
        BRTransaction *R = receive(wf, 1, 10000000000ULL, 0x71, 700000);
        BRWalletRegisterTransaction(wf, R);
        // T1 spends R into 900 outputs; T2 spends 899 of them into 900 outputs: a fan-out chain
        BRTransaction *T1 = BRTransactionNew();
        uint8_t in[25] = {0x76,0xa9,0x14}; in[23] = 0x88; in[24] = 0xac;
        BRTransactionAddInput(T1, R->txHash, 0, 0, in, sizeof(in), kSig, sizeof(kSig), kSig, 0, 0xffffffff);
        for (int i = 0; i < 900; i++) {
            BRAddress a; BRWalletUnusedAddrs(wf, &a, 1, 0, 1);
            uint8_t spk[64]; size_t l = BRAddressScriptPubKey(spk, sizeof(spk), a.s);
            BRTransactionAddOutput(T1, 10000000ULL, spk, l);
            BRWalletUnusedAddrs(wf, NULL, SEQUENCE_GAP_LIMIT_EXTERNAL + i + 1, 0, 1);
        }
        fin(T1); T1->blockHeight = TX_UNCONFIRMED;
        ck(BRWalletRegisterTransactionTrusted(wf, T1) == 1, "setup: T1 registered (trusted path)");
        BRTransaction *T2 = BRTransactionNew();
        for (uint32_t i = 0; i < 899; i++)
            BRTransactionAddInput(T2, T1->txHash, i, 0, in, sizeof(in), kSig, sizeof(kSig), kSig, 0, 0xffffffff);
        for (int i = 0; i < 900; i++) {
            BRAddress a; BRWalletUnusedAddrs(wf, &a, 1, 0, 1);
            uint8_t spk[64]; size_t l = BRAddressScriptPubKey(spk, sizeof(spk), a.s);
            BRTransactionAddOutput(T2, 9000000ULL, spk, l);
        }
        fin(T2); T2->blockHeight = TX_UNCONFIRMED;
        ck(BRWalletRegisterTransactionTrusted(wf, T2) == 1, "setup: T2 registered (trusted path)");
        _walletKatWalkVisits = 0;
        (void)BRWalletMaxOutputAmount(wf);
        char m[160];
        snprintf(m, sizeof(m), "BRWalletMaxOutputAmount visited %lu inputs (bound %d)", _walletKatWalkVisits, SELECT_WALK_BUDGET);
        ck(_walletKatWalkVisits <= SELECT_WALK_BUDGET, m);
        BRWalletFree(wf);
    }

    printf("[9] server-reported heights\n");
    {
        BRWallet *ws = mkWallet();
        BRTransaction *C3 = receive(ws, 1, 100000000ULL, 0x81, 700000);
        BRWalletRegisterTransaction(ws, C3);
        BRTransaction *J = junkSpend(ws, C3->txHash, 0, 99000000ULL, 700005);
        UInt256 jh = J->txHash;
        BRWalletRegisterTransactionUnproven(ws, J);
        int held = BRWalletTransactionForHash(ws, jh) == J;
        if (! held) BRTransactionFree(J);
        ck(! held && BRWalletOutpointSpent(ws, C3->txHash, 0) == 0, "a junk spend with a server height is refused");
        BRTransaction *s = signedSend(ws, 50000000ULL);
        if (s) { s->blockHeight = 700006; s->timestamp = g_ts++; }
        ck(s && BRWalletRegisterTransactionUnproven(ws, s) == 1 && BRWalletOutpointSpent(ws, C3->txHash, 0) == 1,
           "a validly signed spend with a server height registers and spends the coin");
        BRWalletFree(ws);

        ws = mkWallet();
        BRTransaction *C4 = receive(ws, 1, 100000000ULL, 0x82, 700000);
        BRTransaction *J2 = junkSpend(ws, C4->txHash, 0, 99000000ULL, TX_UNCONFIRMED);
        UInt256 j2 = J2->txHash;
        BRWalletRegisterTransaction(ws, J2);                     // before its coin: passes the first check
        BRWalletRegisterTransaction(ws, C4);
        BRWalletUpdateTransactionsUnproven(ws, &j2, 1, 700007, g_ts++);
        ck(BRWalletOutpointSpent(ws, C4->txHash, 0) == 0 && BRWalletBalance(ws) == 100000000ULL,
           "a junk spend promoted by a server does not spend the coin");
        BRWalletFree(ws);
    }

    printf("[10] trust from a block does not outlive the block\n");
    for (int how = 0; how < 2; how++) {
        BRWallet *wr = mkWallet();
        BRTransaction *C5 = receive(wr, 1, 100000000ULL, 0x91, 700000);
        BRWalletRegisterTransaction(wr, C5);
        BRTransaction *J = junkSpend(wr, C5->txHash, 0, 99000000ULL, TX_UNCONFIRMED);
        UInt256 jh = J->txHash;
        ck(BRWalletRegisterTransactionTrusted(wr, J) == 1, "setup: a junk spend delivered in a block registers");
        BRWalletUpdateTransactions(wr, &jh, 1, 700010, g_ts++);
        ck(BRWalletOutpointSpent(wr, C5->txHash, 0) == 1, "  ... and, confirmed, spends the coin");
        if (how == 0) BRWalletSetTxUnconfirmedAfter(wr, 700005);
        else BRWalletUpdateTransactions(wr, &jh, 1, TX_UNCONFIRMED, 0);
        ck(BRWalletOutpointSpent(wr, C5->txHash, 0) == 0 && BRWalletBalance(wr) == 100000000ULL,
           how == 0 ? "after a reorg (SetTxUnconfirmedAfter) it no longer spends the coin"
                    : "after a reorg (UpdateTransactions to unconfirmed) it no longer spends the coin");
        BRWalletFree(wr);
    }
    {
        BRWallet *wr = mkWallet();
        BRTransaction *C6 = receive(wr, 1, 100000000ULL, 0x92, 700000);
        BRWalletRegisterTransaction(wr, C6);
        BRTransaction *s = signedSend(wr, 50000000ULL);
        UInt256 sh = s ? s->txHash : UINT256_ZERO;
        ck(s && BRWalletRegisterTransactionTrusted(wr, s) == 1, "setup: a validly signed spend delivered in a block");
        BRWalletUpdateTransactions(wr, &sh, 1, 700010, g_ts++);
        BRWalletSetTxUnconfirmedAfter(wr, 700005);
        ck(BRWalletOutpointSpent(wr, C6->txHash, 0) == 1, "after a reorg a validly signed spend still spends the coin");
        BRWalletFree(wr);
    }
    {
        BRWallet *wr = mkWallet();
        BRTransaction *C7 = receive(wr, 1, 100000000ULL, 0x93, 700000);
        BRTransaction *J = junkSpend(wr, C7->txHash, 0, 99000000ULL, TX_UNCONFIRMED);
        ck(BRWalletRegisterTransactionTrusted(wr, J) == 1, "setup: a trusted junk spend registered before its coin");
        BRWalletRegisterTransaction(wr, C7);
        ck(BRWalletOutpointSpent(wr, C7->txHash, 0) == 0 && BRWalletBalance(wr) == 100000000ULL,
           "once the coin arrives the trusted junk spend does not spend it");
        BRWalletFree(wr);
    }

    printf("[11] account coins spent by another wallet app, and the reload\n");
    {
        BRWalletMasterKeys trees = BRWalletMasterKeysFromSeed(g_seed, sizeof(g_seed));
        BRMasterPubKey k44, k49;
        BRWalletAccountKeysFromSeed(g_seed, sizeof(g_seed), BR_WALLET_ACCOUNTS_ALL, &k44, &k49);
        BRWallet *w = BRWalletOpenWithAccounts(NULL, 0, trees, BR_WALLET_ACCOUNTS_ALL, &k44, &k49);
        BRWallet *o = BRWalletOpenWithAccounts(NULL, 0, trees, BR_WALLET_ACCOUNTS_ALL, &k44, &k49);   // the other app
        const uint64_t D = 100000000ULL;
        uint8_t other[22] = { OP_0, 20 }; memset(&other[2], 0x66, 20);

        // the same three coins in both wallets: BIP44 receive, BIP49 receive, BIP84
        BRTransaction *c44 = receive(w, 3, 5*D, 0xA1, 700000), *c49 = receive(w, 4, 7*D, 0xA2, 700001),
                      *c84 = receive(w, 1, 3*D, 0xA3, 700002), *cj = receive(w, 3, 2*D, 0xA4, 700003);
        ck(regChecked(w, c44) && regChecked(w, c49) && regChecked(w, c84), "setup: the wallet holds a BIP44, a BIP49 and a BIP84 coin");
        ck(regChecked(o, receive(o, 3, 5*D, 0xA1, 700000)) && regChecked(o, receive(o, 4, 7*D, 0xA2, 700001)),
           "setup: the other app holds the same two account coins");
        ck(c44->outputs[0].scriptLen == 25 && c49->outputs[0].scriptLen == 23, "setup: they are P2PKH and P2SH-P2WPKH");
        ck(BRWalletBalance(w) == 15*D && BRWalletAccountsBalance(w) == 12*D, "setup: 15 DGB, 12 of it on account chains");

        // the other app spends the BIP44 coin: 2 DGB away, 2.9 DGB change to ITS change chain (m/44'/20'/0'/1/0)
        BRAddress chg; BRWalletUnusedAddrs(o, &chg, 1, 1, 3);
        uint8_t cspk[64]; size_t cl = BRAddressScriptPubKey(cspk, sizeof(cspk), chg.s);
        BRTransaction *s = BRTransactionNew();
        BRTransactionAddInput(s, c44->txHash, 0, 5*D, c44->outputs[0].script, c44->outputs[0].scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
        BRTransactionAddOutput(s, 2*D, other, sizeof(other));
        BRTransactionAddOutput(s, 29*D/10, cspk, cl);
        ck(BRWalletSignTransaction(o, s, 0, g_seed, sizeof(g_seed)) == 1, "setup: the other app signs its spend of the BIP44 coin");
        BRTransaction *s44 = wire(s); BRTransactionFree(s);
        UInt256 h44 = s44->txHash;
        ck(regChecked(w, s44), "relayed unconfirmed, the other app's spend of the BIP44 coin registers (its signature verifies)");
        ck(BRWalletOutpointSpent(w, c44->txHash, 0) == 1, "the BIP44 coin is spent");
        ck(BRWalletBalance(w) == 129*D/10 && BRWalletAccountsBalance(w) == 99*D/10,
           "the balance is 12.9 DGB: the coin gone, the other app's change on the BIP44 change chain credited");

        // the other app spends the BIP49 coin; this wallet sees it in a block
        s = BRTransactionNew();
        BRTransactionAddInput(s, c49->txHash, 0, 7*D, c49->outputs[0].script, c49->outputs[0].scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
        BRTransactionAddOutput(s, 69*D/10, other, sizeof(other));
        ck(BRWalletSignTransaction(o, s, 0, g_seed, sizeof(g_seed)) == 1, "setup: the other app signs its spend of the BIP49 coin");
        BRTransaction *s49 = wire(s); BRTransactionFree(s);
        UInt256 h49 = s49->txHash;
        s49->blockHeight = 700010; s49->timestamp = g_ts++;
        ck(BRWalletRegisterTransactionTrusted(w, s49) == 1, "delivered in a block, the other app's spend of the BIP49 coin registers");
        ck(BRWalletOutpointSpent(w, c49->txHash, 0) == 1 && BRWalletBalance(w) == 59*D/10, "the BIP49 coin is spent: 5.9 DGB");

        // a junk-signature spend of an account coin, unconfirmed: refused like any other
        ck(regChecked(w, cj), "setup: a second BIP44 coin");
        ck(! regChecked(w, junkSpend(w, cj->txHash, 0, 19*D/10, TX_UNCONFIRMED)), "a junk-signature spend of an account coin is refused");
        ck(BRWalletOutpointSpent(w, cj->txHash, 0) == 0 && BRWalletBalance(w) == 79*D/10, "that coin is unspent: 7.9 DGB");

        // THE RELOAD: a second wallet from this one's transactions, account chains installed after the load
        size_t n = BRWalletTransactions(w, NULL, 0);
        BRTransaction **live = calloc(n, sizeof(*live)), **saved = calloc(n, sizeof(*saved));
        n = BRWalletTransactions(w, live, n);
        for (size_t i = 0; i < n; i++) {
            saved[i] = wire(live[i]);
            saved[i]->blockHeight = live[i]->blockHeight; saved[i]->timestamp = live[i]->timestamp;
        }
        ck(n == 6, "setup: six transactions to save (four coins, two spends)");
        BRWallet *r = BRWalletOpenWithAccounts(saved, n, trees, BR_WALLET_ACCOUNTS_ALL, &k44, &k49);
        ck(r != NULL, "the wallet reopens from its saved transactions");
        if (r) {
            BRTransaction *r44 = BRWalletTransactionForHash(r, h44), *r49 = BRWalletTransactionForHash(r, h49);
            ck(r44 && r49 && BRWalletTransactionIsValid(r, r44) && BRWalletTransactionIsValid(r, r49),
               "CRUX: after the reload neither of the other app's spends is judged unsigned (both valid)");
            ck(r44 && r44->blockHeight == TX_UNCONFIRMED, "the relayed one is still unconfirmed after the reload");
            ck(BRWalletOutpointSpent(r, c44->txHash, 0) == 1 && BRWalletOutpointSpent(r, c49->txHash, 0) == 1,
               "CRUX: after the reload both account coins are still spent");
            ck(BRWalletBalance(r) == BRWalletBalance(w) && BRWalletBalance(r) == 79*D/10,
               "CRUX: after the reload the balance is the same 7.9 DGB: nothing counted twice");
            ck(BRWalletAccountsBalance(r) == BRWalletAccountsBalance(w) && BRWalletAccountsBalance(r) == 49*D/10,
               "after the reload the account chains hold the same 4.9 DGB (the change and the second coin)");
            ck(BRWalletUTXOs(r, NULL, 0) == 3 && BRWalletUTXOs(w, NULL, 0) == 3, "three coins before and after");
            for (size_t i = 0; i < n; i++) if (BRWalletTransactionForHash(r, saved[i]->txHash) != saved[i]) BRTransactionFree(saved[i]);
            BRWalletFree(r);
        }
        else for (size_t i = 0; i < n; i++) BRTransactionFree(saved[i]);

        // the same saved set opened with NO account tree: the account coins and their spends are not this wallet's
        for (size_t i = 0; i < n; i++) {
            saved[i] = wire(live[i]);
            saved[i]->blockHeight = live[i]->blockHeight; saved[i]->timestamp = live[i]->timestamp;
        }
        r = BRWalletOpenWithKeys(saved, n, trees);
        ck(r && BRWalletBalance(r) == 3*D && BRWalletAccountsBalance(r) == 0,
           "opened with no account tree, the same records give the BIP84 coin alone");
        if (r) {
            for (size_t i = 0; i < n; i++) if (BRWalletTransactionForHash(r, saved[i]->txHash) != saved[i]) BRTransactionFree(saved[i]);
            BRWalletFree(r);
        }
        free(live); free(saved);
        BRWalletFree(o);
        BRWalletFree(w);
    }

    printf(g_fail == 0 ? "\nALL PASS\n" : "\n%d FAIL\n", g_fail);
    return g_fail ? 1 : 0;
}
