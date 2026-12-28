// Host KAT: where a DigiAsset send's DGB change goes (BRAssetSend.h, THE TRANSACTION and check 8a; owner decision
// 2026-12-04). The DGB change pays the wallet's first unused BIP84 internal address, the address a plain send's
// change pays; the asset change, the LAST output, still pays the source script at BR_ASSET_MARKER_SATS, so the units
// the instructions do not assign (DigiAsset's implicit change) stay where they came from. Until 2026-12-04 the DGB
// change paid the source script too (mainnet c0cd686a...caa282fe: 11.499357 DGB back to the source D address).
//
// Each send is planned by BRAssetSendChoose and signed by BRWalletBuildAssetTransfer over a wallet opened with both
// account trees (BRWalletOpenWithAccounts, m/44'/20'/0' P2PKH and m/49'/20'/0' P2SH-P2WPKH), and the signed
// transaction is read back output by output:
//   - output 0 pays the recipient BR_ASSET_MARKER_SATS, output 1 is the plan's carrier at 0 sats;
//   - the DGB change (output 2 of 4) pays 0014 HASH160(N(m/84'/20'/0'/1/0)), derived here from the seed and not
//     from the wallet: the BIP84 internal chain, never the source and never an account chain; at the plan's sats;
//   - the asset change is the LAST output, at the plan's sats, paying the source script, as in the plan;
//   - the carrier read by BRAssetAllocate over the signed transaction's output count: exactly the quantity on
//     output 0, the rest on the last output, nothing on the DGB change, nothing voided, every unit accounted for;
//   - every input's sats less every output's is the plan's fee.
//
// CASES (two_sends_in_a_row: see its comment)
//   change_on_bip84_{84,44,49}_{partial,full}   the asset coins on the wallet's own BIP84 chain, on the BIP44 account
//                                                chain (P2PKH) and on the BIP49 account chain (P2SH-P2WPKH); part of
//                                                the holding sent (asset change on the last output) and all of it.
//   no_dgb_change                                a fee coin of the fee and 100 sats: three outputs, nothing to the
//                                                change address, the last output the source. A guard in the red arm.
//   plain_wallet_same_bytes                      the same plan signed on a wallet opened without account trees, over
//                                                the same transactions: the same bytes, DGB change on the same
//                                                BIP84 internal address.
//
// Comparison arm: BR_ASSET_SEND_DGB_CHANGE_UNFIXED=1 (the layout before 2026-12-04, the DGB change to the source).
// run.sh requires it to fail exactly the cases with a DGB change and pass no_dgb_change.
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#include "BRAssetSend.h"
#include "BRAssetAllocate.h"
#include "BRAssetDecode.h"
#include "BRAssetEncode.h"
#include "BRBIP39Mnemonic.h"
#include "BRBIP32Sequence.h"
#include "BRAddress.h"
#include "BRCrypto.h"
#include "BRCoinReservation.h"
#include "BRWalletOpen.h"

static const char *kMnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
static const char *kOtherMnemonic = "legal winner thank year wave sausage worth useful legal winner thank yellow";
static const char *kAsset = "La4WAqZfExampleExampleExampleExampleEx";

static uint8_t g_seed[64];
static BRWallet *g_wallet;      // both account trees
static BRWallet *g_plain;       // none
static uint8_t g_change84[22];  // 0014 HASH160(N(m/84'/20'/0'/1/g_changeIndex)), derived from the seed here
static uint32_t g_changeIndex = 0;
static uint8_t g_foreignSpk[64];
static size_t g_foreignLen;
static BRAddress g_recipient;

#define OWN_N 8
// [0] BIP84 external (type 1), [1] BIP44 account external (type 3), [2] BIP49 account external (type 4)
static BRAddress g_own[3][OWN_N];
static uint8_t g_ownSpk[3][OWN_N][64];
static size_t g_ownLen[3][OWN_N];
static const int kTypes[3] = { 1, 3, 4 };

static int g_fail = 0;
static const char *g_case = "";
static void check(int ok, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
static void check(int ok, const char *fmt, ...)
{
    va_list ap;

    if (ok) return;
    va_start(ap, fmt);
    printf("   FAIL [%s]: ", g_case);
    vprintf(fmt, ap);
    printf("\n");
    va_end(ap);
    g_fail++;
}

// m/84'/20'/0'/1/index, from the seed: the BIP84 internal address the DGB change must pay.
static void setChangeIndex(uint32_t index)
{
    uint8_t pub[65];
    size_t pubLen = BRBIP32PubKey(pub, sizeof(pub), BRBIP32MasterPubKeyBIP84(g_seed, sizeof(g_seed)), 1, index);

    g_changeIndex = index;
    g_change84[0] = 0x00;
    g_change84[1] = 0x14;
    BRHash160(g_change84 + 2, pub, pubLen);
}

// ---- funding ---------------------------------------------------------------------------------------------------
static UInt256 g_funded[64];
static size_t g_fundedCount = 0;
static uint32_t g_tag = 1;

static void finalizeTxHash(BRTransaction *tx)
{
    size_t n = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *data = malloc(n);
    BRTransactionSerialize(tx, data, n);
    BRTransaction *t = BRTransactionParse(data, n);
    if (t) { tx->txHash = t->txHash; tx->wtxHash = t->wtxHash; BRTransactionFree(t); }
    free(data);
}

static void registerIn(BRWallet *w, BRTransaction *tx, int confirmed, uint32_t t)
{
    UInt256 h = tx->txHash;

    if (! BRWalletRegisterTransaction(w, tx)) { check(0, "a funding transaction did not register"); BRTransactionFree(tx); return; }
    if (confirmed) BRWalletUpdateTransactions(w, &h, 1, 1000000 + t, 1780000000u + t);
}

// A receive from another wallet: one output to spk of amt sats, and when qty is above 0 a transfer carrier last that
// names output 0 with qty units. Registered, confirmed, in the wallet with account trees, and in the plain wallet too
// when plainToo (a BIP84 receive: the plain wallet has no account chain, so a receive on one is not its own).
static UInt256 fund(const uint8_t *spk, size_t spkLen, uint64_t amt, int64_t qty, int plainToo)
{
    static const uint8_t kEmpty[1] = { 0 };
    BRTransaction *tx = BRTransactionNew();
    UInt256 prev;
    uint32_t t = g_tag++;

    memset(prev.u8, 0, 32);
    memcpy(prev.u8, &t, sizeof(t));
    prev.u8[31] = 0xd6;
    BRTransactionAddInput(tx, prev, 0, 0, g_foreignSpk, g_foreignLen, kEmpty, 0, kEmpty, 0, TXIN_SEQUENCE);
    BRTransactionAddOutput(tx, amt, spk, spkLen);
    if (qty > 0) {
        uint8_t s[BR_ASSET_ENCODE_MAX_SCRIPT];
        size_t n = 0;

        BRAssetEncodeSimpleTransfer(3, 0, qty, s, sizeof(s), &n, NULL);
        BRTransactionAddOutput(tx, 0, s, n);
    }
    finalizeTxHash(tx);
    UInt256 h = tx->txHash;
    if (plainToo) registerIn(g_plain, BRTransactionCopy(tx), 1, t);
    registerIn(g_wallet, tx, 1, t);
    if (g_fundedCount < sizeof(g_funded) / sizeof(*g_funded)) g_funded[g_fundedCount++] = h;
    return h;
}

// A receive with the outputs given (scripts, lengths, sats), registered and confirmed in the wallet with account
// trees only.
static UInt256 fundOuts(const uint8_t *const spk[], const size_t len[], const uint64_t amt[], size_t count)
{
    static const uint8_t kEmpty[1] = { 0 };
    BRTransaction *tx = BRTransactionNew();
    UInt256 prev;
    uint32_t t = g_tag++;

    memset(prev.u8, 0, 32);
    memcpy(prev.u8, &t, sizeof(t));
    prev.u8[31] = 0xd7;
    BRTransactionAddInput(tx, prev, 0, 0, g_foreignSpk, g_foreignLen, kEmpty, 0, kEmpty, 0, TXIN_SEQUENCE);
    for (size_t i = 0; i < count; i++) BRTransactionAddOutput(tx, amt[i], spk[i], len[i]);
    finalizeTxHash(tx);
    UInt256 h = tx->txHash;
    registerIn(g_wallet, tx, 1, t);
    if (g_fundedCount < sizeof(g_funded) / sizeof(*g_funded)) g_funded[g_fundedCount++] = h;
    return h;
}

static size_t unhex(const char *hex, size_t hexLen, uint8_t *out, size_t cap)
{
    size_t n = hexLen / 2;

    if (hexLen % 2 || n > cap) return SIZE_MAX;
    for (size_t i = 0; i < n; i++) {
        unsigned v;
        if (sscanf(hex + 2 * i, "%2x", &v) != 1) return SIZE_MAX;
        out[i] = (uint8_t)v;
    }
    return n;
}

static void cleanup(void)
{
    while (g_fundedCount) {
        UInt256 h = g_funded[--g_fundedCount];

        BRWalletRemoveTransaction(g_wallet, h);
        if (BRWalletTransactionForHash(g_plain, h)) BRWalletRemoveTransaction(g_plain, h);
    }
    BRCoinReservationClear();
}

typedef struct {
    char txid[80];
    uint8_t script[64];
    BRAssetRow row;
} Coin;

static void coinSetAt(Coin *c, UInt256 h, uint32_t n, const uint8_t *spk, size_t len, int64_t sats, const char *assetId,
                      int64_t qty)
{
    memset(c, 0, sizeof(*c));
    for (int k = 0; k < 32; k++) sprintf(c->txid + 2 * k, "%02x", h.u8[31 - k]);
    memcpy(c->script, spk, len);
    c->row.txid = c->txid;
    c->row.vout = (int32_t)n;
    c->row.script = c->script;
    c->row.scriptLen = len;
    c->row.satoshis = sats;
    c->row.blockHeight = 1;
    c->row.isAsset = assetId != NULL;
    c->row.assetId = assetId;
    c->row.assetQuantity = qty;
    c->row.source = BR_ASSET_SOURCE_NATIVE;
    c->row.credit = BR_ASSET_CREDIT_VERIFIED;
}

static void coinSet(Coin *c, UInt256 h, const uint8_t *spk, size_t len, int64_t sats, const char *assetId, int64_t qty)
{
    coinSetAt(c, h, 0, spk, len, sats, assetId, qty);
}

static void assetCoin(Coin *c, int tree, int addr, int64_t qty)
{
    UInt256 h = fund(g_ownSpk[tree][addr], g_ownLen[tree][addr], 6000, qty, tree == 0);
    coinSet(c, h, g_ownSpk[tree][addr], g_ownLen[tree][addr], 6000, kAsset, qty);
}

static void plainCoin(Coin *c, int tree, int addr, uint64_t sats)
{
    UInt256 h = fund(g_ownSpk[tree][addr], g_ownLen[tree][addr], sats, 0, tree == 0);
    coinSet(c, h, g_ownSpk[tree][addr], g_ownLen[tree][addr], (int64_t)sats, NULL, 0);
}

// ---- the plan (AssetManager.planAssetTransfer's choice, the indexer confirming every asset coin) ----------------
#define ROWS 8
typedef struct {
    BRAssetRow a[ROWS], d[ROWS];
    size_t na, nd;
    BRAssetSendLookup ans[ROWS];
    BRAssetUnits ent[ROWS];
    BRAssetFact parent[ROWS];
    size_t work[4 * ROWS];
    uint8_t marks[ROWS];
    BRAssetSendOutcome o;
} Plan;

static int choose(Plan *p, Coin *const assets[], size_t na, Coin *const fees[], size_t nf, int64_t qty)
{
    memset(p, 0, sizeof(*p));
    p->na = na;
    p->nd = nf;
    for (size_t i = 0; i < na; i++) {
        p->a[i] = assets[i]->row;
        p->ent[i].assetId = kAsset;
        p->ent[i].count = assets[i]->row.assetQuantity;
        p->ans[i].txid = assets[i]->row.txid;
        p->ans[i].vout = assets[i]->row.vout;
        p->ans[i].lookup = BR_ASSET_STACK_FOUND;
        p->ans[i].entries = &p->ent[i];
        p->ans[i].entryCount = 1;
    }
    for (size_t i = 0; i < nf; i++) {
        UInt256 h = UINT256_ZERO;
        BRTransaction *funding;

        p->d[i] = fees[i]->row;
        // What the caller asks of each fee coin's parent: BRAssetFeeCoinParentFact over the wallet's copy.
        for (int k = 0; k < 32; k++) {
            unsigned v;
            sscanf(fees[i]->txid + 2 * k, "%2x", &v);
            h.u8[31 - k] = (uint8_t)v;
        }
        funding = BRWalletCopyTransactionForHash(g_wallet, h);
        p->parent[i] = BRAssetFeeCoinParentFact(funding, (uint32_t)fees[i]->row.vout);
        if (funding) BRTransactionFree(funding);
    }
    p->o = BRAssetSendChoose(BR_SWEEP_RULE_NONE, 1, kAsset, p->a, na, p->d, p->parent, nf, qty, 100000, NULL, 0, NULL, 0,
                             p->ans, na, p->marks, ROWS, p->work, 4 * ROWS);
    return p->o.kind == BR_ASSET_SEND_PLANNED;
}

// Signs the plan on wallet w. The signed transaction (caller frees) or NULL.
static BRTransaction *sign(BRWallet *w, const Plan *p, int64_t qty)
{
    BRTransaction *tx = NULL;
    BRAssetTransferReport rep;

    BRCoinReservationClear();
    BRAssetTransferStatus s = BRWalletBuildAssetTransfer(&tx, w, BR_SWEEP_RULE_NONE, &p->o, p->a, p->na, p->d, p->nd,
                                                         kAsset, qty, g_recipient.s, INT64_MAX, NULL, 0, g_seed,
                                                         sizeof(g_seed), 1000.0, &rep);
    check(s == BR_ASSET_TRANSFER_SIGNED, "the core answered %d, want SIGNED (sign verdict %d)", (int)s, (int)rep.signVerdict);
    BRCoinReservationClear();
    return s == BR_ASSET_TRANSFER_SIGNED ? tx : NULL;
}

static int sameScript(const BRTxOutput *o, const uint8_t *s, size_t n)
{
    return o->script && o->scriptLen == n && memcmp(o->script, s, n) == 0;
}

// Where every output of the signed transaction goes and what it carries.
static void judge(const BRTransaction *tx, const Plan *p, int64_t qty, int64_t held, const uint8_t *source, size_t sourceLen)
{
    const BRAssetTransferPlan *pl = &p->o.plan;
    uint8_t recip[64];
    size_t recipLen = BRAddressScriptPubKey(recip, sizeof(recip), g_recipient.s), last = tx->outCount - 1, i;
    int64_t change = held - qty;
    int hasDgbChange = pl->outputCount == 4;

    check(tx->outCount == pl->outputCount, "%zu outputs, the plan %zu", tx->outCount, pl->outputCount);
    if (tx->outCount != pl->outputCount || tx->outCount < 3) return;

    // the recipient's marker and the carrier, as before
    check(sameScript(&tx->outputs[0], recip, recipLen) && tx->outputs[0].amount == BR_ASSET_MARKER_SATS,
          "output 0 is not the recipient's marker");
    check(sameScript(&tx->outputs[1], pl->opReturnScript, pl->opReturnLen) && tx->outputs[1].amount == 0,
          "output 1 is not the plan's carrier");

    // the DGB change: the BIP84 internal chain, at the plan's sats; nothing else pays it
    if (hasDgbChange) {
        check(pl->outputs[2].role == BR_ASSET_ROLE_DGB_CHANGE, "the plan's output 2 is not its DGB change");
        check(sameScript(&tx->outputs[2], g_change84, sizeof(g_change84)),
              "the DGB change does not pay the BIP84 internal address m/84'/20'/0'/1/%u", g_changeIndex);
        check(! sameScript(&tx->outputs[2], source, sourceLen), "the DGB change pays the source script");
        check(tx->outputs[2].amount == (uint64_t)pl->outputs[2].sats, "the DGB change is %llu sats, the plan %lld",
              (unsigned long long)tx->outputs[2].amount, (long long)pl->outputs[2].sats);
        check(BRWalletContainsAddress(g_wallet, BRWalletInternalChangeAddress(g_wallet).s),
              "the wallet does not know its own change address");
    } else {
        for (i = 0; i < tx->outCount; i++)
            check(! sameScript(&tx->outputs[i], g_change84, sizeof(g_change84)), "output %zu pays the change address", i);
    }

    // the asset change: the LAST output, the source script, the plan's sats (BR_ASSET_MARKER_SATS)
    check(pl->outputs[pl->outputCount - 1].role == BR_ASSET_ROLE_ASSET_CHANGE_MARKER, "the plan's last output is not the asset change");
    check(sameScript(&tx->outputs[last], source, sourceLen), "the last output does not pay the source script");
    check(tx->outputs[last].amount == BR_ASSET_MARKER_SATS &&
          tx->outputs[last].amount == (uint64_t)pl->outputs[pl->outputCount - 1].sats, "the last output is %llu sats",
          (unsigned long long)tx->outputs[last].amount);

    // the units, read from the signed transaction's carrier over its own output count
    {
        BRAssetHeader h;
        BRAssetTransferInstruction insts[BR_ASSET_MAX_INSTRUCTIONS];
        BRAssetInputStack stacks[ROWS * 2];
        BRAssetUnits units[ROWS];
        int64_t work[ROWS];
        BRAssetOutputUnits out[64];
        size_t nIn = pl->assetInputCount + pl->dgbInputCount;
        int64_t on0 = 0, onLast = 0, elsewhere = 0, inUnits = 0;

        check(BRAssetDecodeInstructions(tx->outputs[1].script, tx->outputs[1].scriptLen, &h, insts, BR_ASSET_MAX_INSTRUCTIONS) ==
              BR_ASSET_SCRIPT_ASSET, "the carrier does not decode");
        for (i = 0; i < h.instructionCount; i++)
            check(insts[i].outputIndex == 0 || insts[i].outputIndex == (int32_t)last,
                  "an instruction names output %d", (int)insts[i].outputIndex);
        memset(stacks, 0, sizeof(stacks));
        for (i = 0; i < nIn && i < ROWS * 2; i++) {
            stacks[i].known = 1;
            if (i < pl->assetInputCount) {
                units[i].assetId = kAsset;
                units[i].count = p->a[pl->assetInputs[i]].assetQuantity;
                units[i].ruleFree = 1;
                inUnits += units[i].count;
                stacks[i].units = &units[i];
                stacks[i].unitCount = 1;
            }
        }
        BRAssetAllocation a = BRAssetAllocate(&h, insts, h.instructionCount, 1, stacks, nIn, (int32_t)tx->outCount,
                                              work, ROWS, out, 64);
        check(a.status == BR_ASSET_ALLOCATION_ALLOCATED && ! a.instructionsVoided, "the units are not allocated (%d, voided %d)",
              (int)a.status, a.instructionsVoided);
        for (i = 0; i < a.count; i++) {
            if (out[i].vout == 0) on0 += out[i].count;
            else if ((size_t)out[i].vout == last) onLast += out[i].count;
            else elsewhere += out[i].count;
        }
        check(inUnits == held, "the asset inputs hold %lld, want %lld", (long long)inUnits, (long long)held);
        check(on0 == qty, "output 0 gets %lld units, want %lld", (long long)on0, (long long)qty);
        check(onLast == change, "the last output gets %lld units, want %lld", (long long)onLast, (long long)change);
        check(elsewhere == 0, "%lld units land on another output (the DGB change?)", (long long)elsewhere);
        check(on0 + onLast == inUnits, "units not conserved: %lld in, %lld out", (long long)inUnits, (long long)(on0 + onLast));
    }

    // the fee: every input's sats less every output's
    {
        uint64_t in = 0, outSats = 0;

        for (i = 0; i < tx->inCount; i++) in += tx->inputs[i].amount;
        for (i = 0; i < tx->outCount; i++) outSats += tx->outputs[i].amount;
        check(in - outSats == (uint64_t)pl->paidFeeSats, "the transaction pays %llu, the plan %lld",
              (unsigned long long)(in - outSats), (long long)pl->paidFeeSats);
    }
}

// ---- cases -----------------------------------------------------------------------------------------------------
static void sendFrom(int tree, int full)
{
    Coin a[2], f[1];
    Plan p;
    int64_t qty = full ? 1000 : 800;

    assetCoin(&a[0], tree, 0, 700);
    assetCoin(&a[1], tree, 0, 300);
    plainCoin(&f[0], 0, 5, 50000000);
    Coin *as[2] = { &a[0], &a[1] }, *fs[1] = { &f[0] };
    check(choose(&p, as, 2, fs, 1, qty), "not planned (why %d)", (int)p.o.plan.why);
    if (p.o.kind != BR_ASSET_SEND_PLANNED) return;
    check(p.o.plan.outputCount == 4, "no DGB change in the plan (%zu outputs)", p.o.plan.outputCount);
    BRTransaction *tx = sign(g_wallet, &p, qty);
    if (tx) {
        judge(tx, &p, qty, 1000, g_ownSpk[tree][0], g_ownLen[tree][0]);
        BRTransactionFree(tx);
    }
}

static void change_on_bip84_84_partial(void) { sendFrom(0, 0); }
static void change_on_bip84_84_full(void)    { sendFrom(0, 1); }
static void change_on_bip84_44_partial(void) { sendFrom(1, 0); }
static void change_on_bip84_44_full(void)    { sendFrom(1, 1); }
static void change_on_bip84_49_partial(void) { sendFrom(2, 0); }
static void change_on_bip84_49_full(void)    { sendFrom(2, 1); }

static void no_dgb_change(void)
{
    for (int tree = 0; tree < 3; tree++) {
        Coin a[2], f[1];
        Plan p;
        Coin *as[2] = { &a[0], &a[1] }, *fs[1] = { &f[0] };

        assetCoin(&a[0], tree, 1, 50);
        assetCoin(&a[1], tree, 1, 50);
        plainCoin(&f[0], 0, 6, 50000000);
        check(choose(&p, as, 2, fs, 1, 60), "tree %d: not planned (large fee coin)", tree);
        int64_t fee = p.o.plan.estimatedFeeSats;
        cleanup();
        assetCoin(&a[0], tree, 1, 50);
        assetCoin(&a[1], tree, 1, 50);
        plainCoin(&f[0], 0, 6, (uint64_t)fee + 100);
        check(choose(&p, as, 2, fs, 1, 60), "tree %d: not planned (a fee coin of the fee and 100)", tree);
        check(p.o.plan.outputCount == 3, "tree %d: a DGB change output (%zu outputs)", tree, p.o.plan.outputCount);
        BRTransaction *tx = sign(g_wallet, &p, 60);
        if (tx) {
            judge(tx, &p, 60, 100, g_ownSpk[tree][1], g_ownLen[tree][1]);
            BRTransactionFree(tx);
        }
        cleanup();
    }
}

static void plain_wallet_same_bytes(void)
{
    Coin a[1], f[1];
    Plan p;
    uint8_t s1[4096], s2[4096];
    size_t n1 = 0, n2 = 0;

    assetCoin(&a[0], 0, 2, 1000);
    plainCoin(&f[0], 0, 7, 30000000);
    Coin *as[1] = { &a[0] }, *fs[1] = { &f[0] };
    check(choose(&p, as, 1, fs, 1, 400), "not planned");
    if (p.o.kind != BR_ASSET_SEND_PLANNED) return;
    BRTransaction *t1 = sign(g_wallet, &p, 400), *t2 = sign(g_plain, &p, 400);
    if (t1) { judge(t1, &p, 400, 1000, g_ownSpk[0][2], g_ownLen[0][2]); n1 = BRTransactionSerialize(t1, s1, sizeof(s1)); }
    if (t2) { judge(t2, &p, 400, 1000, g_ownSpk[0][2], g_ownLen[0][2]); n2 = BRTransactionSerialize(t2, s2, sizeof(s2)); }
    check(n1 > 0 && n1 == n2 && memcmp(s1, s2, n1) == 0, "the wallet with account trees and the one without signed different bytes");
    if (t1) BRTransactionFree(t1);
    if (t2) BRTransactionFree(t2);
}

// Two asset sends in a row on a wallet whose only DGB, after the first, is the first send's DGB change on the
// BIP84 internal chain (an output of a transaction with a data output, at no source script): the second send
// takes it as its fee coin (BRAssetFeeCoinParentFact NO: the carrier directs nothing to output 2) and its asset
// change as its asset input, and signs. Then the asset change output 3 is asked: YES, it may carry units.
static void two_sends_in_a_row(void)
{
    for (int tree = 0; tree < 3; tree++) {
        Coin a[1], f[1], a2[1], f2[1];
        Plan p, p2;
        Coin *as[1] = { &a[0] }, *fs[1] = { &f[0] }, *as2[1] = { &a2[0] }, *fs2[1] = { &f2[0] };

        assetCoin(&a[0], tree, 3, 1000);
        plainCoin(&f[0], 0, 4, 2000000);
        check(choose(&p, as, 1, fs, 1, 300), "tree %d: the first send is not planned (why %d)", tree, (int)p.o.plan.why);
        if (p.o.kind != BR_ASSET_SEND_PLANNED || p.o.plan.outputCount != 4) { check(0, "tree %d: no DGB change", tree); cleanup(); continue; }
        BRTransaction *tx = sign(g_wallet, &p, 300);
        if (! tx) { cleanup(); continue; }
        judge(tx, &p, 300, 1000, g_ownSpk[tree][3], g_ownLen[tree][3]);

        // The first send is published and confirms; the fee coin it spent is gone, so its DGB change is the
        // wallet's only plain coin.
        UInt256 h = tx->txHash;
        uint64_t changeSats = tx->outputs[2].amount;
        uint32_t t = g_tag++;

        check(BRAssetFeeCoinParentFact(tx, 2) == BR_ASSET_FACT_NO, "the DGB change's parent fact is not NO");
        check(BRAssetFeeCoinParentFact(tx, 3) == BR_ASSET_FACT_YES, "the asset change's parent fact is not YES");
        check(BRAssetFeeCoinParentFact(tx, 0) == BR_ASSET_FACT_YES, "the recipient marker's parent fact is not YES");
        coinSetAt(&a2[0], h, 3, g_ownSpk[tree][3], g_ownLen[tree][3], BR_ASSET_MARKER_SATS, kAsset, 700);
        coinSetAt(&f2[0], h, 2, tx->outputs[2].script, tx->outputs[2].scriptLen, (int64_t)changeSats, NULL, 0);
        if (! BRWalletRegisterTransaction(g_wallet, tx)) { check(0, "tree %d: the first send did not register", tree); BRTransactionFree(tx); cleanup(); continue; }
        BRWalletUpdateTransactions(g_wallet, &h, 1, 1000000 + t, 1780000000u + t);
        if (g_fundedCount < sizeof(g_funded) / sizeof(*g_funded)) g_funded[g_fundedCount++] = h;

        BRUTXO plain[16];
        size_t np = BRWalletSelectableUTXOs(g_wallet, plain, 16);
        check(np == 1 && UInt256Eq(plain[0].hash, h) && plain[0].n == 2,
              "tree %d: the wallet's plain coins are not exactly the first send's DGB change (%zu)", tree, np);

        setChangeIndex(1);   // m/84'/20'/0'/1/0 is used now: the next change address
        check(choose(&p2, as2, 1, fs2, 1, 200), "tree %d: the second send is not planned (why %d): its only DGB is the change",
              tree, (int)p2.o.plan.why);
        if (p2.o.kind == BR_ASSET_SEND_PLANNED) {
            check(p2.o.plan.dgbInputCount == 1, "tree %d: the change is not the fee input", tree);
            BRTransaction *tx2 = sign(g_wallet, &p2, 200);
            if (tx2) {
                judge(tx2, &p2, 200, 700, g_ownSpk[tree][3], g_ownLen[tree][3]);
                BRTransactionFree(tx2);
            }
        }
        setChangeIndex(0);
        cleanup();
    }
}

// An issuance never vouches for a fee coin. A v3 opcode-4 issuance (with a rules block) whose instruction gives
// units to output 2: output 2 pays the wallet, and it is the wallet's only DGB besides the asset's own coin. The
// parent fact is YES for it, so no plan takes it, and the core refuses it as a fee input when a plan names it.
static void issuance_parent_never_pays_fee(void)
{
    static const char *kPayload = "44410304" "1111111111111111111111111111111111111111111111111111111111111111"
                                  "0a" "1000" "0f" "0205" "10";
    uint8_t carrier[80];
    size_t pl = unhex(kPayload, strlen(kPayload), carrier + 2, sizeof(carrier) - 2);
    Coin a[1], f[1];
    Plan p;
    Coin *as[1] = { &a[0] }, *fs[1] = { &f[0] };

    carrier[0] = 0x6a;
    carrier[1] = (uint8_t)pl;
    const uint8_t *spk[4] = { g_ownSpk[0][4], carrier, g_ownSpk[0][5], g_ownSpk[0][6] };
    size_t len[4] = { g_ownLen[0][4], pl + 2, g_ownLen[0][5], g_ownLen[0][6] };
    uint64_t amt[4] = { 600, 0, 30000000, 600 };
    UInt256 h = fundOuts(spk, len, amt, 4);
    BRTransaction *parent = BRWalletCopyTransactionForHash(g_wallet, h);

    check(parent && BRAssetFeeCoinParentFact(parent, 2) == BR_ASSET_FACT_YES, "the issuance's output 2 is not YES");
    check(parent && BRAssetFeeCoinParentFact(parent, 0) == BR_ASSET_FACT_YES, "the issuance's output 0 is not YES");
    if (parent) BRTransactionFree(parent);
    assetCoin(&a[0], 0, 7, 1000);
    coinSetAt(&f[0], h, 2, g_ownSpk[0][5], g_ownLen[0][5], 30000000, NULL, 0);
    check(! choose(&p, as, 1, fs, 1, 400), "a send was planned with the issuance's output 2 as its fee coin");

    // A plan that names it anyway (its caller's fact NO): the core reads the parent itself and refuses.
    choose(&p, as, 1, fs, 1, 400);
    p.parent[0] = BR_ASSET_FACT_NO;
    p.o = BRAssetSendChoose(BR_SWEEP_RULE_NONE, 1, kAsset, p.a, p.na, p.d, p.parent, p.nd, 400, 100000, NULL, 0, NULL, 0,
                            p.ans, p.na, p.marks, ROWS, p.work, 4 * ROWS);
    check(p.o.kind == BR_ASSET_SEND_PLANNED, "no plan with the fact NO (why %d)", (int)p.o.plan.why);
    if (p.o.kind == BR_ASSET_SEND_PLANNED) {
        BRTransaction *tx = NULL;
        BRAssetTransferReport rep;
        BRAssetTransferStatus st;

        BRCoinReservationClear();
        st = BRWalletBuildAssetTransfer(&tx, g_wallet, BR_SWEEP_RULE_NONE, &p.o, p.a, p.na, p.d, p.nd, kAsset, 400,
                                        g_recipient.s, INT64_MAX, NULL, 0, g_seed, sizeof(g_seed), 1000.0, &rep);
        check(st == BR_ASSET_TRANSFER_FEE_COIN_NOT_PLAIN, "the core answered %d, want FEE_COIN_NOT_PLAIN", (int)st);
        if (tx) BRTransactionFree(tx);
        BRCoinReservationClear();
    }
}

// fee_parent_vectors.txt (FEE_PARENT_VECTORS): every vector's answer, the one the Kotlin answers too.
static void fee_parent_vectors(void)
{
    const char *path = getenv("FEE_PARENT_VECTORS");
    FILE *fp = path ? fopen(path, "r") : NULL;
    char line[4096];
    int count = 0;

    check(fp != NULL, "no vectors file (FEE_PARENT_VECTORS=%s)", path ? path : "unset");
    if (! fp) return;
    while (fgets(line, sizeof(line), fp)) {
        char *name, *ver, *outs, *vout, *want, *save = NULL, *o;
        static const uint8_t kEmpty[1] = { 0 };
        UInt256 prev = UINT256_ZERO;

        if (line[0] == '#' || line[0] == '\n') continue;
        line[strcspn(line, "\r\n")] = '\0';
        name = strtok_r(line, "|", &save); ver = strtok_r(NULL, "|", &save); outs = strtok_r(NULL, "|", &save);
        vout = strtok_r(NULL, "|", &save); want = strtok_r(NULL, "|", &save);
        if (! name || ! ver || ! outs || ! vout || ! want) { check(0, "a vector line does not read"); continue; }
        BRTransaction *tx = BRTransactionNew();
        tx->version = (uint32_t)strtoul(ver, NULL, 16);
        prev.u8[0] = 0x5a;
        BRTransactionAddInput(tx, prev, 0, 0, g_foreignSpk, g_foreignLen, kEmpty, 0, kEmpty, 0, TXIN_SEQUENCE);
        char *save2 = NULL;
        for (o = strtok_r(outs, ",", &save2); o; o = strtok_r(NULL, ",", &save2)) {
            uint8_t script[256];
            size_t n = unhex(o, strlen(o), script, sizeof(script));

            if (n == SIZE_MAX) { check(0, "%s: a script does not read", name); break; }
            BRTransactionAddOutput(tx, (n > 0 && script[0] == 0x6a) ? 0 : 600, script, n);
        }
        BRAssetFact got = BRAssetFeeCoinParentFact(tx, (uint32_t)atoi(vout));
        BRAssetFact exp = strcmp(want, "YES") == 0 ? BR_ASSET_FACT_YES : BR_ASSET_FACT_NO;
        check(got == exp, "%s: answered %s, want %s", name, got == BR_ASSET_FACT_YES ? "YES" : got == BR_ASSET_FACT_NO ? "NO" : "UNKNOWN", want);
        BRTransactionFree(tx);
        count++;
    }
    fclose(fp);
    check(count >= 26, "only %d vectors read", count);
}

typedef struct { const char *name; void (*fn)(void); } Case;
static const Case kCases[] = {
    { "change_on_bip84_84_partial", change_on_bip84_84_partial },
    { "change_on_bip84_84_full", change_on_bip84_84_full },
    { "change_on_bip84_44_partial", change_on_bip84_44_partial },
    { "change_on_bip84_44_full", change_on_bip84_44_full },
    { "change_on_bip84_49_partial", change_on_bip84_49_partial },
    { "change_on_bip84_49_full", change_on_bip84_49_full },
    { "no_dgb_change", no_dgb_change },
    { "plain_wallet_same_bytes", plain_wallet_same_bytes },
    { "two_sends_in_a_row", two_sends_in_a_row },
    { "issuance_parent_never_pays_fee", issuance_parent_never_pays_fee },
    { "fee_parent_vectors", fee_parent_vectors },
};

int main(int argc, char **argv)
{
    size_t nc = sizeof(kCases) / sizeof(*kCases);

    if (argc > 1 && strcmp(argv[1], "list") == 0) {
        for (size_t i = 0; i < nc; i++) printf("%s\n", kCases[i].name);
        return 0;
    }
    setvbuf(stdout, NULL, _IOLBF, 0);
    BRBIP39DeriveKey(g_seed, kMnemonic, NULL);

    BRMasterPubKey k44, k49;
    if (! BRWalletAccountKeysFromSeed(g_seed, sizeof(g_seed), BR_WALLET_ACCOUNTS_ALL, &k44, &k49)) {
        printf("FATAL: no account keys\n");
        return 2;
    }
    g_wallet = BRWalletOpenWithAccounts(NULL, 0, BRWalletMasterKeysFromSeed(g_seed, sizeof(g_seed)), BR_WALLET_ACCOUNTS_ALL,
                                        &k44, &k49);
    g_plain = BRWalletOpenFromSeed(g_seed, sizeof(g_seed), NULL, 0);
    if (! g_wallet || ! g_plain || BRWalletAccounts(g_wallet) != BR_WALLET_ACCOUNTS_ALL || BRWalletAccounts(g_plain) != 0) {
        printf("FATAL: the wallets did not open as asked\n");
        return 2;
    }
    BRWalletSetBlockHeight(g_wallet, 2000000);
    BRWalletSetBlockHeight(g_plain, 2000000);
    // The send gate is closed in a new wallet object until the platform states its history (TX-CORE-4).
    BRWalletSetHistoryComplete(g_wallet);
    BRWalletSetHistoryComplete(g_plain);
    for (int t = 0; t < 3; t++) {
        size_t n = BRWalletUnusedAddrs(g_wallet, g_own[t], OWN_N, 0, kTypes[t]);
        if (n != OWN_N) { printf("FATAL: %zu addresses of type %d\n", n, kTypes[t]); return 2; }
        for (int i = 0; i < OWN_N; i++) g_ownLen[t][i] = BRAddressScriptPubKey(g_ownSpk[t][i], 64, g_own[t][i].s);
    }
    // The source scripts are what each tree says they are: P2WPKH, P2PKH, P2SH.
    if (g_ownLen[0][0] != 22 || g_ownSpk[0][0][0] != 0x00 || g_ownLen[1][0] != 25 || g_ownSpk[1][0][0] != 0x76 ||
        g_ownLen[2][0] != 23 || g_ownSpk[2][0][0] != 0xa9) {
        printf("FATAL: the source scripts are not P2WPKH / P2PKH / P2SH\n");
        return 2;
    }

    setChangeIndex(0);

    uint8_t otherSeed[64];
    BRAddress foreign[2];
    BRBIP39DeriveKey(otherSeed, kOtherMnemonic, NULL);
    BRWallet *other = BRWalletNew(NULL, 0, BRBIP32MasterPubKeyBIP84(otherSeed, sizeof(otherSeed)));
    BRWalletUnusedAddrs(other, foreign, 2, 0, 1);
    g_foreignLen = BRAddressScriptPubKey(g_foreignSpk, sizeof(g_foreignSpk), foreign[1].s);
    g_recipient = foreign[0];
    BRWalletFree(other);

    int failed = 0;
    for (size_t i = 0; i < nc; i++) {
        if (argc > 1 && strcmp(argv[1], kCases[i].name) != 0) continue;
        g_case = kCases[i].name;
        g_fail = 0;
        kCases[i].fn();
        cleanup();
        printf("%s: %s\n", g_fail ? "CASE-FAIL" : "CASE-PASS", kCases[i].name);
        if (g_fail) failed++;
    }
    BRWalletFree(g_wallet);
    BRWalletFree(g_plain);
    if (failed) { printf("FAIL: asset_send_dgb_change_kat (%d cases)\n", failed); return 1; }
    printf("PASS: asset_send_dgb_change_kat\n");
    return 0;
}
