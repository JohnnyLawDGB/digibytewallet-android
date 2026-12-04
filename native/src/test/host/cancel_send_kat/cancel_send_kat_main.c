/*
 * Host KAT: "Cancel this send" (TX-QUEUE, core part 3).
 *
 * A cancel is a payment from the wallet to itself that spends coins an unconfirmed send X of this wallet
 * spends. The core makes it through ONE entry, BRPeerManagerCancelSend (BRPeerManager.c), which takes the
 * txid of X and builds the cancel itself: check and build under the wallet lock, sign outside both locks,
 * claim the signed cancel's inputs, then check again and swap inside one hold of the manager lock and one
 * of the wallet lock, purge the publish list, and tell the platform by txid only. BRCancelSend.h has the
 * rules; the plan for the dialog is BRWalletCancelPlan (BRWallet.c).
 *
 * One scenario per run (argv[1]); run.sh runs every scenario on every arm. The shipped arm passes all of
 * them under AddressSanitizer, UndefinedBehaviorSanitizer and LeakSanitizer. Each comparison arm must fail
 * exactly the scenarios run.sh lists for it and pass the rest.
 *
 * Every wallet here is opened with all five key trees (BIP84, the m/0' tree, BIP86 and the two account
 * trees m/44'/20'/0' and m/49'/20'/0'), and every send is really signed with the wallet's keys.
 *
 * BRPeer.c and BRPeerManager.c are #included (the handlers are file-static), as in send_gate_kat; run.sh
 * keeps both off the link line.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <time.h>
#include <pthread.h>
#include <unistd.h>

#include "BRWallet.h"
#include "BRWalletOpen.h"
#include "BRTransaction.h"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"
#include "BRAddress.h"
#include "BRSendGate.h"
#include "BRSpendGate.h"
#include "BRWalletSend.h"
#include "BRCoinReservation.h"
#include "BRCancelSend.h"
#include "BRDigiAsset.h"
#include "BRDigiDollar.h"

int __asan_address_is_poisoned(void const volatile *addr);

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup
#include "BRPeerManager.c"
#include "BRServerTxImport.h"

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
static const uint8_t kOtherTr[34] = { 0x51, 0x20, 0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,
                                      0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77,0x77 };
/* a DigiAsset transfer naming output 0 (asset_implicit_change_kat), and a DigiDollar "DD" 2 [5000] (one_family_kat) */
static const uint8_t kDACarrier[8] = { 0x6a, 0x06, 0x44, 0x41, 0x01, 0x15, 0x00, 0x0a };
static const uint8_t kDDOpReturn[9] = { 0x6a, 0x02, 0x44, 0x44, 0x01, 0x02, 0x02, 0x88, 0x13 };
#define DD_VERSION (((uint32_t)DD_TYPE_TRANSFER << 24) | DD_VERSION_MARKER)

static uint8_t g_seed[64];
static uint32_t g_ts = 1784980000;
static uint8_t g_tag = 0x10;

#define DGB 100000000ULL
/* script types of BRWalletUnusedAddrs */
#define T_P2PKH 0
#define T_WPKH  1
#define T_TR    2
#define T_ACC44 3
#define T_ACC49 4
#define T_LEG0  5   /* the m/0' tree ("DigiByte seed"), P2PKH: not a BRWalletUnusedAddrs type, derived here */

/* ---- the wallet ------------------------------------------------------------------------------- */

static BRWallet *openWallet(BRTransaction *txs[], size_t n)
{
    BRMasterPubKey b44, b49;

    if (! BRWalletAccountKeysFromSeed(g_seed, sizeof(g_seed), BR_WALLET_ACCOUNTS_ALL, &b44, &b49)) return NULL;
    return BRWalletOpenWithAccounts(txs, n, BRWalletMasterKeysFromSeed(g_seed, sizeof(g_seed)), BR_WALLET_ACCOUNTS_ALL,
                                    &b44, &b49);
}

static void finalize(BRTransaction *tx)
{
    uint8_t d[BRTransactionSerialize(tx, NULL, 0)];
    size_t n = BRTransactionSerialize(tx, d, sizeof(d));
    BRTransaction *t = BRTransactionParseSigned(d, n);

    if (t) { tx->txHash = t->txHash; tx->wtxHash = t->wtxHash; BRTransactionFree(t); }
}

/* Registers a caller-owned object with `mode`; releases it when the wallet did not take it. */
static BRWalletRegisterOutcome reg(BRWallet *w, BRTransaction *tx, BRWalletRegisterCheck mode)
{
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;

    BRWalletRegisterTransactionOutcome(w, tx, mode, &held);
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(tx);
    return held;
}

typedef struct { const uint8_t *spk; size_t len; uint64_t amt; } Out;

/* A transaction from a coin nobody here holds, with the given outputs, confirmed at `height` (or not). The
 * funding of every fixture: not signed by anything, as a block's transaction needs no check. */
static BRTransaction *mkFunding(BRWallet *w, const Out outs[], size_t nOut, uint32_t version, uint32_t height)
{
    BRTransaction *tx = BRTransactionNew();
    UInt256 prev;

    memset(prev.u8, g_tag++, sizeof(prev.u8));
    if (version) tx->version = version;
    BRTransactionAddInput(tx, prev, 0, 0, NULL, 0, kJunk, sizeof(kJunk), kJunk, 0, TXIN_SEQUENCE);
    for (size_t i = 0; i < nOut; i++) BRTransactionAddOutput(tx, outs[i].amt, outs[i].spk, outs[i].len);
    finalize(tx);
    tx->blockHeight = height;
    tx->timestamp = (height == TX_UNCONFIRMED) ? 0 : g_ts++;
    if (reg(w, tx, BR_WALLET_REGISTER_CHECKED) != BR_WALLET_REGISTER_KEPT) { check(0, "setup: the funding registers"); return NULL; }
    return tx;
}

static uint32_t g_leg0Next = 0;
static size_t walletSpk(BRWallet *w, int type, int internal, uint8_t spk[64], BRAddress *addrOut)
{
    BRAddress a = BR_ADDRESS_NONE;

    if (type == T_LEG0) {   /* m/0'/chain/i, the next one this process has not used */
        uint8_t pk[33];
        BRKey key;

        BRBIP32PubKey(pk, sizeof(pk), BRBIP32MasterPubKeyLegacy(g_seed, sizeof(g_seed)), (uint32_t)internal, g_leg0Next++);
        BRKeySetPubKey(&key, pk, sizeof(pk));
        BRKeyAddress(&key, a.s, sizeof(a.s));
        if (! BRWalletContainsAddress(w, a.s)) check(0, "setup: the m/0' address is one of the wallet's");
    }
    else BRWalletUnusedAddrs(w, &a, 1, internal, type);
    if (addrOut) *addrOut = a;
    return BRAddressScriptPubKey(spk, 64, a.s);
}

/* A confirmed receive of `amt` to the wallet's next unused receive address of script type `type`. */
static BRTransaction *addCoin(BRWallet *w, int type, uint64_t amt, uint32_t height)
{
    uint8_t spk[64];
    Out o = { spk, walletSpk(w, type, 0, spk, NULL), amt };

    return mkFunding(w, &o, 1, 0, height);
}

/* A transaction of this wallet: the given outpoints, the given outputs, signed with the wallet's keys. */
static BRTransaction *mkTx(BRWallet *w, BRTransaction *const from[], const uint32_t vout[], size_t nIn,
                           const Out outs[], size_t nOut, uint32_t version)
{
    BRTransaction *tx = BRTransactionNew();

    if (version) tx->version = version;
    for (size_t i = 0; i < nIn; i++) {
        const BRTxOutput *o = &from[i]->outputs[vout[i]];

        BRTransactionAddInput(tx, from[i]->txHash, vout[i], o->amount, o->script, o->scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
    }
    for (size_t i = 0; i < nOut; i++) BRTransactionAddOutput(tx, outs[i].amt, outs[i].spk, outs[i].len);
    if (BRWalletSignTransaction(w, tx, 0, g_seed, sizeof(g_seed)) != 1 || ! BRTransactionIsSigned(tx)) {
        BRTransactionFree(tx);
        check(0, "setup: the send is signed");
        return NULL;
    }
    tx->blockHeight = TX_UNCONFIRMED;
    tx->timestamp = g_ts++;
    return tx;
}

/* A plain send of this wallet: coin:0 (and more), `pay` to a script that is not the wallet's, `change` back
 * to the wallet's BIP84 change chain when non-zero. */
static BRTransaction *mkSendN(BRWallet *w, BRTransaction *const coins[], size_t n, uint64_t pay, uint64_t change)
{
    uint32_t vout[16] = { 0 };
    uint8_t spk[64];
    Out outs[2] = { { kOther, sizeof(kOther), pay }, { spk, 0, change } };

    if (change) outs[1].len = walletSpk(w, T_WPKH, 1, spk, NULL);
    return mkTx(w, coins, vout, n, outs, change ? 2 : 1, 0);
}

static BRTransaction *mkSend(BRWallet *w, BRTransaction *coin, uint64_t pay, uint64_t change)
{
    return mkSendN(w, &coin, 1, pay, change);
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

static int isValid(BRWallet *w, UInt256 h)
{
    BRTransaction *t = BRWalletCopyTransactionForHash(w, h);
    int r = t && isWalletTx(w, h) && BRWalletTransactionIsValid(w, t);

    if (t) BRTransactionFree(t);
    return r;
}

static int gateWaitsFor(BRWallet *w, UInt256 h, uint32_t confirmations)
{
    BRSendGateAnswer a = BRWalletSendGate(w);

    return a.state == BR_SEND_GATE_WAITING && UInt256Eq(a.txHash, h) && a.confirmations == confirmations;
}

/* ---- the peer manager (as in send_gate_kat) ---------------------------------------------------- */

static int g_cbCount = 0, g_lastError = -1;
static void countingResult(void *info, int error) { g_cbCount++; g_lastError = error; free(info); }
static void *newCtx(void) { return calloc(1, 65); }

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
    BRCoinReservationClear();
}

static int listedCount(BRPeerManager *m, UInt256 h)
{
    int n = 0;

    for (size_t i = 0; i < array_count(m->publishedTx); i++) if (UInt256Eq(m->publishedTxHashes[i], h)) n++;
    return n;
}

static BRTransaction *listedObject(BRPeerManager *m, UInt256 h)
{
    for (size_t i = 0; i < array_count(m->publishedTx); i++) if (UInt256Eq(m->publishedTxHashes[i], h)) return m->publishedTx[i].tx;
    return NULL;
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

/* A peer relays `tx` (the handler owns the object it is handed). */
static void relay(BRPeerManager *m, BRPeer *p, BRTransaction *tx)
{
    BRPeerCallbackInfo info;

    memset(&info, 0, sizeof(info)); info.peer = p; info.manager = m;
    _peerRelayedTx(&info, tx);
}

/* A new peer is sent the publish list. */
static void sendList(BRPeerManager *m, BRPeer *p)
{
    MGR_LOCK(m);
    _BRPeerManagerPublishPendingTx(m, p);
    MGR_UNLOCK(m);
}

static uint32_t g_tip = 0;

/* A manager over a wallet with all key trees whose platform said its history is complete (`armed`). */
static BRPeerManager *mkManager(BRWallet **wOut, int armed)
{
    BRWallet *w = openWallet(NULL, 0);
    BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, w, (uint32_t)time(NULL), NULL, 0, NULL, 0);

    g_tip = BRPeerManagerLastBlockHeight(m);
    if (g_tip < 2000) { check(0, "setup: the manager starts at a recent checkpoint"); g_tip = 2000; }
    m->isConnected = 1;
    m->connectFailureCount = MAX_CONNECT_FAILURES;   /* no reconnect attempts from the fixture */
    if (armed) BRWalletSetHistoryComplete(w);
    *wOut = w;
    return m;
}

#define COIN_H (g_tip - 1000)   /* where the fixtures' coins confirm: well below the tip */

/* ---- what the platform passes, and what it is told -------------------------------------------- */

static int g_claims = 0, g_releases = 0;
static UInt256 g_claimOwner;
static int katClaim(UInt256 owner, const BRTxInput *inputs, size_t inCount, double now)
{
    __sync_fetch_and_add(&g_claims, 1);
    g_claimOwner = owner;
    return BRCoinReservationClaim(owner, inputs, inCount, now);
}
static void katRelease(UInt256 owner) { __sync_fetch_and_add(&g_releases, 1); BRCoinReservationRelease(owner); }

/* The messages, in order: 'D' a removed txid, 'C' the cancel's txid, 'B' the balance, 'A' the wallet's
 * "transaction added" (which carries a pointer and must never be called for a cancel), 'U' an update. */
#define LOG_MAX 64
static struct { char kind; UInt256 h; uint64_t v; int notify, rescan; } g_log[LOG_MAX];
static size_t g_logCount = 0;
static void logAdd(char kind, UInt256 h, uint64_t v, int notify, int rescan)
{
    if (g_logCount < LOG_MAX) { g_log[g_logCount].kind = kind; g_log[g_logCount].h = h; g_log[g_logCount].v = v;
                                g_log[g_logCount].notify = notify; g_log[g_logCount].rescan = rescan; g_logCount++; }
}
static void cbBalance(void *info, uint64_t balance) { (void)info; logAdd('B', UINT256_ZERO, balance, 0, 0); }
static void cbAdded(void *info, BRTransaction *tx) { (void)info; logAdd('A', tx ? tx->txHash : UINT256_ZERO, 0, 0, 0); }
static void cbUpdated(void *info, const UInt256 h[], size_t n, uint32_t height, uint32_t ts)
{
    (void)info; (void)ts;
    for (size_t i = 0; i < n; i++) logAdd('U', h[i], height, 0, 0);
}
static void cbDeleted(void *info, UInt256 h, int notify, int rescan) { (void)info; logAdd('D', h, 0, notify, rescan); }
static void cbCancelAdded(void *info, UInt256 h) { (void)info; logAdd('C', h, 0, 0, 0); }
/* From here the wallet's callbacks are recorded (the fixture's own registrations are not). */
static void watch(BRWallet *w) { g_logCount = 0; BRWalletSetCallbacks(w, NULL, cbBalance, cbAdded, cbUpdated, cbDeleted); }
static size_t logCountOf(char kind) { size_t n = 0; for (size_t i = 0; i < g_logCount; i++) n += (g_log[i].kind == kind); return n; }

static double g_now = 1000.0;
static int g_assetsDetected = 1;

/* What the entry said left the wallet (the caller's list), from the last cancelWith. */
static UInt256 g_removed[16];
static size_t g_removedCount = 0;
/* The later sends "the user was shown": by default the ones the plan names now; a scenario may fix the list. */
static const UInt256 *g_shownLater = NULL;
static size_t g_shownLaterCount = 0;
static int g_shownLaterFixed = 0;

static BRCancelSendResult cancelWith(BRPeerManager *m, UInt256 x, uint64_t fee, uint64_t amount, BRTransaction **out)
{
    BRCancelSendPlatform p = { katClaim, katRelease, g_now, g_assetsDetected, NULL, cbCancelAdded };
    UInt256 later[16], *removed = NULL;
    size_t laterCount = 0, removedCount = 0;
    BRCancelSendResult r;

    if (g_shownLaterFixed) { laterCount = g_shownLaterCount; if (laterCount) memcpy(later, g_shownLater, sizeof(UInt256)*laterCount); }
    else if (m && ! UInt256IsZero(x)) {
        laterCount = BRWalletCancelPlan(m->wallet, x, g_assetsDetected, later, 16).laterCount;
        if (laterCount > 16) laterCount = 16;
    }
    r = BRPeerManagerCancelSend(m, x, fee, amount, later, laterCount, g_seed, sizeof(g_seed), &p, out, &removed, &removedCount);
    g_removedCount = 0;
    for (size_t i = 0; removed && i < removedCount && i < 16; i++) g_removed[g_removedCount++] = removed[i];
    if (r != BR_CANCEL_OK && removed) check(0, "a refused cancel handed out a list of removed transactions");
    free(removed);
    return r;
}

/* The entry, with the fee and the amount of the plan as the user would have approved them. */
static BRCancelSendResult cancelPlanned(BRPeerManager *m, UInt256 x, BRTransaction **out)
{
    BRCancelPlan plan = BRWalletCancelPlan(m->wallet, x, g_assetsDetected, NULL, 0);

    return cancelWith(m, x, plan.fee, plan.amount, out);
}

/* The hooks (run.sh builds every arm with -DCANCEL_SEND_KAT_HOOK -DSERVER_TX_IMPORT_KAT_HOOK). */
static const char *g_addrOverride = NULL;
void cancel_send_kat_address_hook(BRAddress *addr)
{
    if (! g_addrOverride) return;
    memset(addr, 0, sizeof(*addr));
    strncpy(addr->s, g_addrOverride, sizeof(addr->s) - 1);
}

static void (*g_beforeSwap)(BRPeerManager *m, UInt256 x) = NULL;
static int g_beforeSwapRan = 0;
void cancel_send_kat_before_swap_hook(BRPeerManager *m, UInt256 x)
{
    void (*fn)(BRPeerManager *, UInt256) = g_beforeSwap;

    if (! fn) return;
    g_beforeSwap = NULL;
    g_beforeSwapRan++;
    fn(m, x);
}

static void (*g_importHook)(BRWallet *w, BRPeerManager *m, UInt256 h) = NULL;
void server_tx_import_kat_hook(BRWallet *w, BRPeerManager *m, UInt256 h)
{
    void (*fn)(BRWallet *, BRPeerManager *, UInt256) = g_importHook;

    if (! fn) return;
    g_importHook = NULL;
    fn(w, m, h);
}

/* The wallet and the publish list, to compare before and after a refusal. */
typedef struct { size_t n; UInt256 h[48]; uint64_t balance; size_t listed; BRSendGateAnswer gate; } Snap;
static Snap snap(BRPeerManager *m)
{
    Snap s;

    memset(&s, 0, sizeof(s));
    s.n = BRWalletTransactionHashes(m->wallet, s.h, 48);
    s.balance = BRWalletBalance(m->wallet);
    s.listed = array_count(m->publishedTx);
    s.gate = BRWalletSendGate(m->wallet);
    return s;
}
static int sameSnap(const Snap *a, const Snap *b)
{
    if (a->n != b->n || a->balance != b->balance || a->listed != b->listed) return 0;
    if (a->gate.state != b->gate.state || ! UInt256Eq(a->gate.txHash, b->gate.txHash)) return 0;
    for (size_t i = 0; i < a->n; i++) if (! UInt256Eq(a->h[i], b->h[i])) return 0;
    return 1;
}

/* After a refusal: nothing handed out, the wallet and the list as they were, no coin left claimed. */
static void checkRefusedClean(BRPeerManager *m, const Snap *before, BRTransaction *out, const BRTransaction *x, const char *what)
{
    Snap after = snap(m);
    UInt256 other;
    char msg[200];
    int free1;

    memset(other.u8, 0xEE, sizeof(other.u8));
    snprintf(msg, sizeof(msg), "%s: no cancel is handed out", what);
    check(out == NULL, msg);
    snprintf(msg, sizeof(msg), "%s: the wallet, its balance, the gate and the publish list are as they were", what);
    check(sameSnap(before, &after), msg);
    snprintf(msg, sizeof(msg), "%s: the wallet's callbacks were not called", what);
    check(g_logCount == 0, msg);
    free1 = x ? BRCoinReservationClaim(other, x->inputs, x->inCount, g_now) : 1;
    BRCoinReservationRelease(other);
    snprintf(msg, sizeof(msg), "%s: no coin of the send is left claimed (%d claims, %d releases)", what, g_claims, g_releases);
    check(free1 && g_claims == g_releases, msg);
}

/* What a cancel's fee is for its inputs, worked out here from the rule: 100 sat per virtual byte, each input
 * at its signed size by script (P2WPKH 68, P2TR 58, P2SH-P2WPKH 91, P2PKH 148). */
static size_t expectVSize(size_t n84, size_t nTr, size_t n49, size_t nPkh)
{
    size_t n = n84 + nTr + n49 + nPkh;

    return 8 + 1 + 1 + n84*68 + nTr*58 + n49*91 + nPkh*148 + (8 + 1 + 22) + (2 + n + 3)/4;
}

/* The cancel `c` (the caller's copy) against the plan and the wallet: one output on the BIP84 change chain,
 * the fee the plan gave, and a signed size the fee still covers at the relay minimum. */
static void checkCancelShape(BRWallet *w, const BRTransaction *c, const BRCancelPlan *plan, size_t wantVSize, const char *what)
{
    char msg[200];
    uint64_t in = 0;
    size_t signedVSize = BRTransactionVSize(c);
    int onChange;

    for (size_t i = 0; i < c->inCount; i++) {
        BRTransaction *p = BRWalletCopyTransactionForHash(w, c->inputs[i].txHash);

        if (p) { in += p->outputs[c->inputs[i].index].amount; BRTransactionFree(p); }
    }
    snprintf(msg, sizeof(msg), "%s: the plan sizes it at %zu virtual bytes (plan says %zu)", what, wantVSize, plan->vsize);
    check(plan->vsize == wantVSize, msg);
    snprintf(msg, sizeof(msg), "%s: the fee is 100 sat per virtual byte of that size (%llu)", what, (unsigned long long)plan->fee);
    check(plan->fee == (uint64_t)wantVSize*100, msg);
    snprintf(msg, sizeof(msg), "%s: exactly one output", what);
    check(c->outCount == 1, msg);
    snprintf(msg, sizeof(msg), "%s: it pays inputs - fee, the approved amount", what);
    check(c->outCount == 1 && c->outputs[0].amount == plan->amount && in == plan->inputTotal && in - c->outputs[0].amount == plan->fee, msg);
    snprintf(msg, sizeof(msg), "%s: the signed size (%zu) is within the size the fee was worked out for", what, signedVSize);
    check(signedVSize <= plan->vsize && signedVSize + 4 >= plan->vsize - c->inCount*2, msg);
    snprintf(msg, sizeof(msg), "%s: the fee paid is at or above the relay minimum for the signed size", what);
    check(plan->fee >= (uint64_t)signedVSize*100, msg);
    onChange = (c->outCount == 1 && c->outputs[0].scriptLen == 22 && c->outputs[0].script[0] == 0x00 &&
                BRWalletContainsAddress(w, c->outputs[0].address) && BRWalletAddressIsUsed(w, c->outputs[0].address));
    snprintf(msg, sizeof(msg), "%s: the output is a P2WPKH address of this wallet, now used", what);
    check(onChange, msg);
}

/* ---- signer_refuses: the present signer refuses the cancel (why the entry exists) -------------- */
static void scenario_signer_refuses(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H);
    BRTransaction *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *handMade;
    uint8_t spk[64];
    Out o = { spk, 0, 99000000ULL };
    uint32_t vout = 0;

    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD, "setup: the send is held");
    o.len = walletSpk(w, T_WPKH, 1, spk, NULL);
    handMade = mkTx(w, &c0, &vout, 1, &o, 1, 0);   /* what a cancel is: the send's coin, paid to this wallet */
    check(BRWalletOutpointSpent(w, c0->txHash, 0), "the send's coin is held as spent");
    check(! BRSpendGuardInputsUnspent(w, handMade), "the spend guard refuses a transaction that spends it");
    check(! BRSignedSpendGate(w, handMade, g_now), "the signer gate lets no such signature out");
    check(! BRWalletOutpointSelectable(w, c0->txHash, 0), "the prepared-send check does not see the coin as selectable");
    {
        UInt256 other;
        int free1;

        memset(other.u8, 0xEE, sizeof(other.u8));
        free1 = BRCoinReservationClaim(other, handMade->inputs, handMade->inCount, g_now);
        BRCoinReservationRelease(other);
        check(free1, "and the refused signer left nothing claimed");
    }
    BRTransactionFree(handMade);
    BRTransactionFree(X);
    teardown(m, w);
}

/* ---- plain: a cancel of a plain send, end to end ---------------------------------------------- */
static void scenario_plain(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *c1 = addCoin(w, T_WPKH, 3*DGB, COIN_H + 1);
    BRTransaction *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL, *T;
    UInt256 x = X->txHash, c;
    BRCancelPlan plan;
    BRCancelSendResult r;
    UInt256 later[4];

    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD, "setup: the send is held");
    BRTransactionFree(X);
    check(gateWaitsFor(w, x, 0), "the gate is closed on the send");
    check(BRWalletBalance(w) == 3*DGB + 9000000ULL, "setup: the balance is the other coin and the send's change");

    plan = BRWalletCancelPlan(w, x, 1, later, 4);
    check(plan.result == BR_CANCEL_OK && plan.inputCount == 1 && plan.inputTotal == DGB && plan.laterCount == 0,
          "the plan: one input, the send's coin, and no later send");
    check(plan.amount == DGB - plan.fee, "the plan: what comes back is the coin less the fee");
    check(isValid(w, x) && BRWalletBalance(w) == 3*DGB + 9000000ULL, "the plan changed nothing");

    watch(w);
    r = cancelWith(m, x, plan.fee, plan.amount, &out);
    check(r == BR_CANCEL_OK && out != NULL, "the cancel is made while the gate is closed");
    if (! out) { teardown(m, w); return; }
    c = out->txHash;
    checkCancelShape(w, out, &plan, expectVSize(1, 0, 0, 0), "plain");
    check(out->inCount == 1 && UInt256Eq(out->inputs[0].txHash, c0->txHash) && out->inputs[0].index == 0,
          "the cancel spends the send's coin and nothing else");
    check(BRTransactionIsSigned(out), "it is signed");
    check(! isHeld(w, x), "the wallet no longer holds the send");
    check(isValid(w, c), "the wallet holds the cancel, valid and without a height");
    check(BRWalletTransactionForHash(w, c) != out, "what the caller was handed is its own copy, not the wallet's record");
    check(BRWalletBalance(w) == 3*DGB + plan.amount, "the balance is the other coin and what came back");
    check(gateWaitsFor(w, c, 0), "the gate is now closed on the cancel");
    check(g_claims == 1 && g_releases == 1 && UInt256Eq(g_claimOwner, c), "one claim, for the signed cancel's txid, released");

    /* the messages: by txid, in order, and never the wallet's "transaction added" */
    check(logCountOf('A') == 0, "the wallet's \"transaction added\" call, which carries a pointer, was not made");
    check(g_logCount == 3 && g_log[0].kind == 'D' && UInt256Eq(g_log[0].h, x) && g_log[1].kind == 'C' && UInt256Eq(g_log[1].h, c) &&
          g_log[2].kind == 'B' && g_log[2].v == 3*DGB + plan.amount, "the messages: removed (the send), added (the cancel), balance, in that order");
    check(g_log[0].notify == 0 && g_log[0].rescan == 0, "the removal is not reported as a lost send and asks for no rescan");
    check(g_removedCount == 1 && UInt256Eq(g_removed[0], x), "the caller is handed the txid that left the wallet");

    /* a second cancel finds nothing to cancel; the cancel itself is not the oldest-send kind of refusal */
    {
        BRTransaction *again = NULL;
        Snap before = snap(m);

        g_logCount = 0;
        check(cancelWith(m, x, plan.fee, plan.amount, &again) == BR_CANCEL_NOT_HELD, "cancelling the same send again: not held");
        checkRefusedClean(m, &before, again, NULL, "again");
    }

    /* publishable, and a new send still waits */
    T = mkSend(w, c1, 2*DGB, 0);
    check(BRWalletRegisterOwnSend(w, T) == BR_OWN_SEND_GATE_CLOSED, "a new send is refused: the gate waits for the cancel");
    BRTransactionFree(T);
    g_cbCount = 0; g_lastError = -1;
    BRPeerManagerPublishTx(m, out, newCtx(), countingResult);   /* the manager owns `out` from here */
    check(listedCount(m, c) == 1 && g_cbCount == 0, "the cancel is taken by the publish entry: listed, not refused by the gate");
    {
        BRTransaction *served = serve(m, p, c);

        check(served != NULL && UInt256Eq(served->txHash, c), "a getdata for the cancel serves it");
        if (served) BRTransactionFree(served);
    }
    BRWalletUpdateTransactions(w, &c, 1, g_tip, g_ts++);
    check(gateWaitsFor(w, c, 1), "the cancel confirms: 1 confirmation, still closed");
    BRWalletSetBlockHeight(w, g_tip + 2);
    check(BRWalletSendGate(w).state == BR_SEND_GATE_OPEN, "3 confirmations of the cancel: the gate opens");
    teardown(m, w);
}

/* ---- account_trees: sends whose inputs sit on the account trees, alone and mixed --------------- */
static void accountCase(const char *what, const int types[], size_t n, size_t n84, size_t nTr, size_t n49, size_t nPkh)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *coins[8], *X, *out = NULL;
    uint64_t total = 0, accBefore, accAfter;
    BRCancelPlan plan;
    UInt256 x;
    char msg[200];
    int scriptsOK = 1, usesAll = 1;

    for (size_t i = 0; i < n; i++) {
        coins[i] = addCoin(w, types[i], DGB + i*1000000ULL, COIN_H + (uint32_t)i);
        total += DGB + i*1000000ULL;
        size_t len = coins[i]->outputs[0].scriptLen;
        if (types[i] == T_ACC44 && len != 25) scriptsOK = 0;   /* P2PKH */
        if (types[i] == T_ACC49 && len != 23) scriptsOK = 0;   /* P2SH-P2WPKH */
        if ((types[i] == T_P2PKH || types[i] == T_LEG0) && len != 25) scriptsOK = 0;
        if (types[i] == T_WPKH && len != 22) scriptsOK = 0;
        if (types[i] == T_TR && len != 34) scriptsOK = 0;
    }
    snprintf(msg, sizeof(msg), "%s: setup: each coin has the script of its tree", what);
    check(scriptsOK, msg);
    accBefore = BRWalletAccountsBalance(w);
    X = mkSendN(w, coins, n, total - 20000000ULL, 19000000ULL);
    if (! X) { teardown(m, w); return; }
    x = X->txHash;
    snprintf(msg, sizeof(msg), "%s: setup: the send is held as the wallet's own", what);
    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD && isValid(w, x), msg);
    BRTransactionFree(X);

    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    snprintf(msg, sizeof(msg), "%s: every input qualifies (%zu of %zu)", what, plan.inputCount, n);
    check(plan.result == BR_CANCEL_OK && plan.inputCount == n && plan.inputTotal == total, msg);
    g_claims = g_releases = 0;
    snprintf(msg, sizeof(msg), "%s: the cancel is made", what);
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_OK && out, msg);
    if (out) {
        checkCancelShape(w, out, &plan, expectVSize(n84, nTr, n49, nPkh), what);
        for (size_t i = 0; i < n; i++) {
            if (out->inCount != n || ! UInt256Eq(out->inputs[i].txHash, coins[i]->txHash)) usesAll = 0;
        }
        snprintf(msg, sizeof(msg), "%s: it spends every coin of the send, in the send's order", what);
        check(usesAll, msg);
        snprintf(msg, sizeof(msg), "%s: the wallet holds it as valid, so every signature verified against its coin", what);
        check(isValid(w, out->txHash) && ! isHeld(w, x), msg);
        snprintf(msg, sizeof(msg), "%s: the claim was made for the signed txid", what);
        check(g_claims == 1 && g_releases == 1 && UInt256Eq(g_claimOwner, out->txHash), msg);
        accAfter = BRWalletAccountsBalance(w);
        snprintf(msg, sizeof(msg), "%s: nothing came back to an account address (account balance %llu -> %llu)", what,
                 (unsigned long long)accBefore, (unsigned long long)accAfter);
        check(accAfter == 0, msg);
        snprintf(msg, sizeof(msg), "%s: the balance is what came back", what);
        check(BRWalletBalance(w) == plan.amount, msg);
        {
            /* A wallet loaded from these records checks every signature again (nothing is trusted on load). */
            BRTransaction *txs[16];
            size_t cnt = BRWalletCopyTransactions(w, txs, 16);
            BRWallet *w2 = openWallet(txs, cnt);

            snprintf(msg, sizeof(msg), "%s: loaded again from its records, the cancel is still valid", what);
            check(w2 && isValid(w2, out->txHash) && BRWalletBalance(w2) == plan.amount, msg);
            if (w2) BRWalletFree(w2);
        }
        BRTransactionFree(out);
    }
    teardown(m, w);
}

static void scenario_account_p2pkh(void)
{
    const int t[] = { T_ACC44 };

    accountCase("m/44' P2PKH", t, 1, 0, 0, 0, 1);
}

static void scenario_account_p2sh(void)
{
    const int t[] = { T_ACC49 };

    accountCase("m/49' P2SH-P2WPKH", t, 1, 0, 0, 1, 0);
}

static void scenario_account_both(void)
{
    const int t[] = { T_ACC44, T_ACC49 };

    check(expectVSize(0, 0, 1, 1) == 8 + 2 + 148 + 91 + 31 + 1, "the size of a 148 and a 91 byte input and one output is 281");
    accountCase("m/44' + m/49'", t, 2, 0, 0, 1, 1);
}

static void scenario_account_mixed(void)
{
    const int t[] = { T_WPKH, T_ACC44, T_TR, T_ACC49, T_P2PKH };

    accountCase("BIP84 + m/44' + Taproot + m/49' + BIP84 P2PKH", t, 5, 1, 1, 1, 2);
}

/* ---- the m/0' tree ("DigiByte seed"): an input there, alone and mixed ------------------------- */
static void scenario_legacy_m0(void)
{
    const int t[] = { T_LEG0 };

    check(expectVSize(0, 0, 0, 1) == 190, "one 148 byte input and one output is 190");
    accountCase("m/0' P2PKH", t, 1, 0, 0, 0, 1);
}

static void scenario_legacy_m0_mixed(void)
{
    const int t[] = { T_LEG0, T_WPKH, T_ACC49, T_LEG0 };

    accountCase("m/0' + BIP84 + m/49' + m/0'", t, 4, 1, 0, 1, 2);
}

/* A confirmed DigiAsset transfer paying this wallet: [0] the output its instruction names, [1] the carrier,
 * [2] an output no instruction names, in the middle, [3] the LAST output, which no instruction names either
 * and where the protocol puts the unassigned remainder (implicit change). */
#define F_NAMED  0
#define F_MIDDLE 2
#define F_LAST   3
static BRTransaction *addAssetTx(BRWallet *w, uint32_t height)
{
    uint8_t a[64], b[64], c[64];
    Out outs[4] = { { a, 0, 10000 }, { kDACarrier, sizeof(kDACarrier), 0 }, { b, 0, 3000000ULL }, { c, 0, 5000000ULL } };
    BRTransaction *f;

    outs[0].len = walletSpk(w, T_WPKH, 0, a, NULL);
    outs[2].len = walletSpk(w, T_P2PKH, 0, b, NULL);
    outs[3].len = walletSpk(w, T_WPKH, 1, c, NULL);
    f = mkFunding(w, outs, 4, 0, height);
    if (f) {
        check(BRTxAssetCarrier(f, NULL) == DA_TX_CARRIER && BRTxOutputIsAsset(f, &f->outputs[F_NAMED]) &&
              ! BRTxOutputIsAsset(f, &f->outputs[F_MIDDLE]) && ! BRTxOutputIsAsset(f, &f->outputs[F_LAST]),
              "setup: the asset transfer's instruction names output 0 and neither of the two after the carrier");
    }
    return f;
}

/* ---- asset_send: a cancel of an asset send spends its plain fee coin only ---------------------- */
static void scenario_asset_send(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *F = addAssetTx(w, COIN_H), *fee = addCoin(w, T_WPKH, DGB, COIN_H + 1), *X, *out = NULL;
    BRTransaction *from[2] = { F, fee };
    uint32_t vout[2] = { F_NAMED, 0 };
    uint8_t spk[64];
    Out outs[3] = { { kOther, sizeof(kOther), 10000 }, { kDACarrier, sizeof(kDACarrier), 0 }, { spk, 0, 99000000ULL } };
    BRCancelPlan plan;
    UInt256 x;

    outs[2].len = walletSpk(w, T_WPKH, 1, spk, NULL);
    X = mkTx(w, from, vout, 2, outs, 3, 0);
    x = X->txHash;
    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD && isValid(w, x), "setup: the asset send is held");
    BRTransactionFree(X);
    check(BRWalletAssetUTXOs(w, NULL, 0) >= 1, "setup: the wallet's asset list names the asset output (it is not pruned of spends)");

    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_OK && plan.inputCount == 1 && plan.inputTotal == DGB, "the plan holds the plain fee coin only");
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_OK && out, "the cancel is made");
    if (out) {
        check(out->inCount == 1 && UInt256Eq(out->inputs[0].txHash, fee->txHash), "it spends the fee coin and not the asset output");
        check(! BRWalletOutpointSpent(w, F->txHash, F_NAMED), "the asset output is unspent in the wallet again");
        check(isValid(w, out->txHash) && ! isHeld(w, x), "the cancel replaced the asset send");
        BRTransactionFree(out);
    }
    teardown(m, w);
}

/* ---- dd_send: a cancel of a DigiDollar send spends its plain fee coin only --------------------- */
static void scenario_dd_send(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    uint8_t tr[64], chg[64], chg2[64];
    Out dOuts[3] = { { tr, 0, 0 }, { kDDOpReturn, sizeof(kDDOpReturn), 0 }, { chg, 0, 2*DGB } };
    Out xOuts[3] = { { kOtherTr, sizeof(kOtherTr), 0 }, { kDDOpReturn, sizeof(kDDOpReturn), 0 }, { chg2, 0, 290000000ULL } };
    BRTransaction *D, *fee, *X, *out = NULL, *from[3];
    uint32_t vout[3] = { 0, 0, 2 };
    BRCancelPlan plan;
    UInt256 x;

    dOuts[0].len = walletSpk(w, T_TR, 0, tr, NULL);
    dOuts[2].len = walletSpk(w, T_WPKH, 1, chg, NULL);
    D = mkFunding(w, dOuts, 3, DD_VERSION, COIN_H);          /* an earlier DigiDollar transfer: token + DGB change */
    fee = addCoin(w, T_WPKH, DGB, COIN_H + 1);
    check(D && BRDigiDollarTxMarked(D) && BRDigiDollarOutputAmount(D, 0) == 5000, "setup: a DigiDollar token output paid to the wallet");
    from[0] = D; from[1] = fee; from[2] = D;
    xOuts[2].len = walletSpk(w, T_WPKH, 1, chg2, NULL);
    X = mkTx(w, from, vout, 3, xOuts, 3, DD_VERSION);
    x = X->txHash;
    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD && isValid(w, x), "setup: the DigiDollar send is held");
    BRTransactionFree(X);

    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_OK, "the DigiDollar send can be cancelled");
    check(plan.inputCount == 1 && plan.inputTotal == DGB,
          "the plan holds the plain fee coin only: not the token, and not the DGB change of the earlier DigiDollar transfer");
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_OK && out, "the cancel is made");
    if (out) {
        check(out->inCount == 1 && UInt256Eq(out->inputs[0].txHash, fee->txHash), "it spends the fee coin only");
        check(! BRWalletOutpointSpent(w, D->txHash, 0), "the token output is unspent in the wallet again");
        check(isValid(w, out->txHash) && ! isHeld(w, x), "the cancel replaced the DigiDollar send");
        BRTransactionFree(out);
    }
    teardown(m, w);
}

/* ---- asset_input_refused: an asset-held input is never a cancel input -------------------------- */
static void scenario_asset_input_refused(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *F = addAssetTx(w, COIN_H), *reg1 = addCoin(w, T_WPKH, DGB, COIN_H + 1), *X, *Y, *out = NULL;
    BRCancelPlan plan;
    UInt256 x, y;
    Snap before;

    /* a plain-looking send (no asset data of its own) whose only coin is an asset output */
    X = mkSend(w, F, 9000, 0);
    x = X->txHash;
    reg(w, X, BR_WALLET_REGISTER_TRUSTED);
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_NO_QUALIFYING_INPUT && plan.inputCount == 0, "a send whose only coin is an asset output: no qualifying input");
    before = snap(m); watch(w); g_claims = g_releases = 0;
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_NO_QUALIFYING_INPUT, "and the entry refuses it");
    checkRefusedClean(m, &before, out, NULL, "asset output");
    if (out) BRTransactionFree(out);
    out = NULL;
    BRPeerManagerRemoveTransaction(m, x);

    /* a coin the asset layer registered as holding units no instruction names */
    check(BRWalletRegisterAssetOutpoint(w, reg1->txHash, 0) == 1, "setup: the asset layer registers a plain-looking coin");
    Y = mkSend(w, reg1, 90000000ULL, 0);
    y = Y->txHash;
    reg(w, Y, BR_WALLET_REGISTER_TRUSTED);
    plan = BRWalletCancelPlan(w, y, 1, NULL, 0);
    check(plan.result == BR_CANCEL_NO_QUALIFYING_INPUT && plan.inputCount == 0, "a send whose only coin the asset layer registered: no qualifying input");
    before = snap(m); watch(w); g_claims = g_releases = 0;
    check(cancelWith(m, y, plan.fee, plan.amount, &out) == BR_CANCEL_NO_QUALIFYING_INPUT, "and the entry refuses it");
    checkRefusedClean(m, &before, out, NULL, "registered coin");
    if (out) BRTransactionFree(out);
    teardown(m, w);
}

/* ---- unclassified_refused: an input whose funding cannot be classified does not qualify -------- */
static void scenario_unclassified_refused(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    uint8_t a[64];
    Out outs[3] = { { a, 0, DGB }, { kDACarrier, sizeof(kDACarrier), 0 }, { kDACarrier, sizeof(kDACarrier), 0 } };
    BRTransaction *U, *X, *out = NULL;
    BRCancelPlan plan;
    UInt256 x;
    Snap before;

    outs[0].len = walletSpk(w, T_WPKH, 0, a, NULL);
    U = mkFunding(w, outs, 3, 0, COIN_H);
    check(U && BRTxAssetCarrier(U, NULL) == DA_TX_UNDECIDED, "setup: a funding transaction with two tagged outputs is undecided");
    X = mkSend(w, U, 90000000ULL, 0);
    x = X->txHash;
    reg(w, X, BR_WALLET_REGISTER_TRUSTED);
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_NO_QUALIFYING_INPUT, "its output is not a cancel input: no qualifying input");
    before = snap(m); watch(w); g_claims = g_releases = 0;
    check(cancelWith(m, x, 0, 0, &out) == BR_CANCEL_NO_QUALIFYING_INPUT, "and the entry refuses it");
    checkRefusedClean(m, &before, out, NULL, "unclassified");
    if (out) BRTransactionFree(out);
    teardown(m, w);
}

/* ---- implicit_change: the asset list empty as after a restart; the funding's own bytes decide --- */
static void scenario_implicit_change(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *F = addAssetTx(w, COIN_H), *fee = addCoin(w, T_WPKH, DGB, COIN_H + 1), *X, *out = NULL;
    BRTransaction *from[3] = { F, F, fee };
    uint32_t vout[3] = { F_LAST, F_MIDDLE, 0 };
    uint8_t spk[64];
    Out outs[3] = { { kOther, sizeof(kOther), 10000 }, { kDACarrier, sizeof(kDACarrier), 0 }, { spk, 0, 107000000ULL } };
    BRUTXO implicit, middle;
    BRCancelPlan plan;
    UInt256 x;

    implicit.hash = F->txHash; implicit.n = F_LAST;
    middle.hash = F->txHash; middle.n = F_MIDDLE;
    check(! BRWalletUtxoIsAsset(w, &implicit) && ! BRWalletUtxoIsAsset(w, &middle),
          "setup: after a restart nothing in the core's lists names the implicit-change output or the one before it");
    outs[2].len = walletSpk(w, T_WPKH, 1, spk, NULL);
    X = mkTx(w, from, vout, 3, outs, 3, 0);   /* an asset send that moves the remainder */
    x = X->txHash;
    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD && isValid(w, x), "setup: the asset send is held");
    BRTransactionFree(X);

    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_OK && plan.inputCount == 1 && plan.inputTotal == DGB,
          "no output of the asset transfer is in the plan of a cancelled asset send: only the plain fee coin is");
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_OK && out, "the cancel is made");
    if (out) {
        check(out->inCount == 1 && UInt256Eq(out->inputs[0].txHash, fee->txHash), "it spends the fee coin only: the asset units are not burned");
        BRTransactionFree(out);
    }
    teardown(m, w);
}

/* ---- implicit_change_plain: a PLAIN send that took an implicit-change output as a coin ---------- */
static void scenario_implicit_change_plain(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *F = addAssetTx(w, COIN_H), *fee = addCoin(w, T_WPKH, DGB, COIN_H + 1), *X, *Y, *out = NULL;
    BRTransaction *from[2] = { F, fee };
    uint32_t vout[2] = { F_LAST, 0 }, vLast = F_LAST;
    Out outs[1] = { { kOther, sizeof(kOther), 104000000ULL } }, lone[1] = { { kOther, sizeof(kOther), 4900000ULL } };
    BRUTXO implicit;
    BRCancelPlan plan;
    UInt256 x, y;
    Snap before;

    /* Built before asset detection reached the transfer: nothing named its last output, so selection took it.
     * The send carries no asset data of its own and none of its inputs is in any list. */
    implicit.hash = F->txHash; implicit.n = F_LAST;
    check(! BRWalletUtxoIsAsset(w, &implicit) && BRWalletOutpointSelectable(w, F->txHash, F_LAST),
          "setup: no list names the implicit-change output, and selection would take it as a coin");
    X = mkTx(w, from, vout, 2, outs, 1, 0);
    x = X->txHash;
    check(BRTxAssetCarrier(X, NULL) == DA_TX_NONE, "setup: the stranded send is a plain one");
    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD && isValid(w, x), "setup: and is held");
    BRTransactionFree(X);

    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_OK && plan.inputCount == 1 && plan.inputTotal == DGB,
          "the last output of the asset transfer is not in the plan, whatever the lists say: only the plain coin is");
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_OK && out, "the cancel is made");
    if (out) {
        check(out->inCount == 1 && UInt256Eq(out->inputs[0].txHash, fee->txHash),
              "it does not re-spend the implicit-change output in a new broadcast: the asset units are not burned");
        check(! BRWalletOutpointSpent(w, F->txHash, F_LAST), "that output is unspent in the wallet again");
        BRPeerManagerRemoveTransaction(m, out->txHash);
        BRTransactionFree(out);
        out = NULL;
    }

    /* the same output as a plain send's ONLY coin: that send cannot be cancelled */
    Y = mkTx(w, &F, &vLast, 1, lone, 1, 0);
    y = Y->txHash;
    reg(w, Y, BR_WALLET_REGISTER_TRUSTED);
    plan = BRWalletCancelPlan(w, y, 1, NULL, 0);
    check(plan.result == BR_CANCEL_NO_QUALIFYING_INPUT && plan.inputCount == 0, "a plain send whose only coin is that output: no qualifying input");
    before = snap(m); watch(w); g_claims = g_releases = 0;
    check(cancelWith(m, y, plan.fee, plan.amount, &out) == BR_CANCEL_NO_QUALIFYING_INPUT, "and the entry refuses it");
    checkRefusedClean(m, &before, out, NULL, "implicit change only");
    teardown(m, w);
}

/* ---- foreign_output: an entry made to pay any address but the change chain signs nothing ------- */
static void scenario_foreign_output(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H);
    BRTransaction *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash;
    BRAddress recv, acct;
    uint8_t spk[64];
    Snap before;

    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD, "setup: the send is held");
    before = snap(m);

    watch(w); g_claims = g_releases = 0;
    g_addrOverride = "dgb1qynux5qngw4hstuzpp3lgxw8ym5rst8xdyesndt";   /* nobody's here */
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OUTPUT_NOT_OWN, "made to pay an address that is not this wallet's: refused");
    check(g_claims == 0, "nothing was signed: no claim was ever made");
    checkRefusedClean(m, &before, out, X, "foreign address");
    if (out) BRTransactionFree(out);
    out = NULL;

    walletSpk(w, T_WPKH, 0, spk, &recv);
    watch(w); g_claims = g_releases = 0;
    g_addrOverride = recv.s;
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OUTPUT_NOT_OWN, "made to pay one of this wallet's RECEIVE addresses: refused");
    checkRefusedClean(m, &before, out, X, "receive address");
    if (out) BRTransactionFree(out);
    out = NULL;

    walletSpk(w, T_ACC49, 1, spk, &acct);
    watch(w); g_claims = g_releases = 0;
    g_addrOverride = acct.s;
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OUTPUT_NOT_OWN, "made to pay an account-tree change address: refused");
    checkRefusedClean(m, &before, out, X, "account address");
    if (out) BRTransactionFree(out);
    out = NULL;

    g_addrOverride = NULL;
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OK && out, "left to choose its own address, the cancel is made");
    if (out) BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

/* ---- not_approved: the fee or the amount is not the one the user approved; and dust ------------ */
static void scenario_not_approved(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *tiny = addCoin(w, T_WPKH, 60000, COIN_H + 1);
    BRTransaction *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *Y, *out = NULL;
    UInt256 x = X->txHash, y;
    BRCancelPlan plan;
    Snap before;

    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD, "setup: the send is held");
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    before = snap(m);

    watch(w); g_claims = g_releases = 0;
    check(cancelWith(m, x, plan.fee + 100, plan.amount - 100, &out) == BR_CANCEL_NOT_APPROVED, "a different fee was approved: refused");
    checkRefusedClean(m, &before, out, X, "fee");
    watch(w);
    check(cancelWith(m, x, plan.fee, plan.amount + 1, &out) == BR_CANCEL_NOT_APPROVED, "a different amount was approved: refused");
    checkRefusedClean(m, &before, out, X, "amount");
    watch(w);
    check(cancelWith(m, x, 0, 0, &out) == BR_CANCEL_NOT_APPROVED, "nothing was approved: refused");
    checkRefusedClean(m, &before, out, X, "zero");
    check(g_claims == 0, "none of the three signed anything");

    /* the wallet's rate changes between the dialog and the PIN: the approved figures no longer hold */
    BRWalletSetFeePerKb(w, 3*DEFAULT_FEE_PER_KB);   /* what two peers' feefilters do (_peerSetFeePerKb) */
    {
        BRCancelPlan raised = BRWalletCancelPlan(w, x, 1, NULL, 0);

        check(raised.result == BR_CANCEL_OK && raised.vsize == plan.vsize && raised.fee == 3*plan.fee && raised.amount == DGB - 3*plan.fee,
              "THE FEE RULE: the cancel is priced at the wallet's rate, which follows the peers' feefilters, not at the fixed default");
    }
    watch(w);
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_NOT_APPROVED, "the wallet's rate changed since the dialog: refused");
    checkRefusedClean(m, &before, out, X, "rate");
    BRWalletSetFeePerKb(w, DEFAULT_FEE_PER_KB/2);
    check(BRWalletCancelPlan(w, x, 1, NULL, 0).fee == plan.fee, "THE FEE RULE: and never below the relay minimum, whatever the wallet's rate");
    BRWalletSetFeePerKb(w, DEFAULT_FEE_PER_KB);
    BRPeerManagerRemoveTransaction(m, x);

    /* dust: what would come back is not above the dust line */
    Y = mkSend(w, tiny, 40000, 0);
    y = Y->txHash;
    reg(w, Y, BR_WALLET_REGISTER_TRUSTED);
    plan = BRWalletCancelPlan(w, y, 1, NULL, 0);
    check(plan.result == BR_CANCEL_DUST && plan.inputCount == 1 && plan.fee == 11000, "a send of one 60,000 sat coin: the plan says dust");
    before = snap(m); watch(w); g_claims = g_releases = 0;
    check(cancelWith(m, y, plan.fee, plan.amount, &out) == BR_CANCEL_DUST, "and the entry refuses it");
    checkRefusedClean(m, &before, out, NULL, "dust");
    check(g_claims == 0, "nothing signed");
    BRTransactionFree(X);
    teardown(m, w);
}

/* ---- refusals: every other first-check refusal, each with nothing changed ---------------------- */
static void scenario_refusals(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 0);   /* the platform has not stated the history yet */
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *c1 = addCoin(w, T_WPKH, DGB, COIN_H + 1);
    BRTransaction *c2 = addCoin(w, T_WPKH, DGB, COIN_H + 2), *c3;
    BRTransaction *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *R, *Z, *K, *out = NULL;
    UInt256 x = X->txHash, zero = UINT256_ZERO, missing, r, z, k;
    BRCancelPlan plan;
    BRCancelSendPlatform bad = { NULL, katRelease, g_now, 1, NULL, NULL };
    Snap before;

    memset(missing.u8, 0x5A, sizeof(missing.u8));
    reg(w, BRTransactionCopy(X), BR_WALLET_REGISTER_TRUSTED);
    before = snap(m); watch(w);

    check(BRWalletCancelPlan(w, x, 1, NULL, 0).result == BR_CANCEL_HISTORY_INCOMPLETE, "a wallet whose platform never stated its history: the plan refuses");
    check(cancelWith(m, x, 0, 0, &out) == BR_CANCEL_HISTORY_INCOMPLETE, "and the entry refuses");
    checkRefusedClean(m, &before, out, X, "history never stated");
    BRWalletClearHistoryComplete(w);
    before = snap(m);
    check(cancelWith(m, x, 0, 0, &out) == BR_CANCEL_HISTORY_INCOMPLETE, "history stated as not complete: refused");
    checkRefusedClean(m, &before, out, X, "history not complete");
    BRWalletSetHistoryComplete(w);
    before = snap(m);

    g_assetsDetected = 0;
    check(BRWalletCancelPlan(w, x, 0, NULL, 0).result == BR_CANCEL_ASSETS_NOT_DETECTED, "asset detection has not completed: the plan refuses");
    check(cancelWith(m, x, 0, 0, &out) == BR_CANCEL_ASSETS_NOT_DETECTED, "and the entry refuses");
    checkRefusedClean(m, &before, out, X, "assets not detected");
    g_assetsDetected = 1;

    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_OK, "with both stated, the plan is there");
    check(BRPeerManagerCancelSend(NULL, x, plan.fee, plan.amount, NULL, 0, g_seed, sizeof(g_seed), &bad, &out, NULL, NULL) == BR_CANCEL_NO_MANAGER,
          "no peer manager paired with the wallet: refused");
    checkRefusedClean(m, &before, out, X, "no manager");
    check(BRPeerManagerCancelSend(m, x, plan.fee, plan.amount, NULL, 0, g_seed, sizeof(g_seed), &bad, &out, NULL, NULL) == BR_CANCEL_ARGUMENTS,
          "no coin reservation passed: refused");
    check(BRPeerManagerCancelSend(m, x, plan.fee, plan.amount, NULL, 0, g_seed, sizeof(g_seed), NULL, &out, NULL, NULL) == BR_CANCEL_ARGUMENTS, "no platform: refused");
    check(cancelWith(m, zero, plan.fee, plan.amount, &out) == BR_CANCEL_ARGUMENTS, "no txid: refused");
    checkRefusedClean(m, &before, out, X, "arguments");
    {
        BRCancelSendPlatform p = { katClaim, katRelease, g_now, 1, NULL, cbCancelAdded };

        check(BRPeerManagerCancelSend(m, x, plan.fee, plan.amount, NULL, 0, NULL, 0, &p, &out, NULL, NULL) == BR_CANCEL_SIGN_FAILED, "no seed (the session locked): refused");
        checkRefusedClean(m, &before, out, X, "no seed");
    }
    check(cancelWith(m, missing, plan.fee, plan.amount, &out) == BR_CANCEL_NOT_HELD, "a txid the wallet does not hold: refused");
    checkRefusedClean(m, &before, out, X, "not held");
    check(cancelWith(m, c1->txHash, plan.fee, plan.amount, &out) == BR_CANCEL_CONFIRMED, "a confirmed transaction: refused");
    checkRefusedClean(m, &before, out, X, "confirmed");

    /* another signed send holds the coin in the reservation */
    {
        UInt256 other;

        memset(other.u8, 0xAB, sizeof(other.u8));
        check(BRCoinReservationClaim(other, X->inputs, X->inCount, g_now), "setup: another signed send claims the coin");
        g_claims = g_releases = 0;
        check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_RESERVED, "the coin is claimed by another signed send: refused");
        check(out == NULL && isValid(w, x) && g_claims == 1, "the signed cancel was freed inside the call and the send is untouched");
        check(! BRCoinReservationClaim(x, X->inputs, X->inCount, g_now), "the other send's claim still stands");
        BRCoinReservationRelease(other);
        g_claims = g_releases = 0;
    }

    /* a receive is not a send of this wallet */
    {
        uint8_t spk[64];
        Out o = { spk, 0, DGB };

        o.len = walletSpk(w, T_WPKH, 0, spk, NULL);
        R = mkFunding(w, &o, 1, 0, TX_UNCONFIRMED);
        r = R->txHash;
        check(BRWalletCancelPlan(w, r, 1, NULL, 0).result == BR_CANCEL_NOT_OWN_SEND, "an unconfirmed receive: not a send of this wallet");
        BRPeerManagerRemoveTransaction(m, r);
    }

    /* a send beaten by another: invalid; and the send that beat it has a conflicting transaction behind it */
    Z = mkSend(w, c0, 80000000ULL, 0);   /* spends the same coin as X, registered after it */
    z = Z->txHash;
    reg(w, Z, BR_WALLET_REGISTER_TRUSTED);
    check(! isValid(w, z) && isValid(w, x), "setup: a second send of the same coin is held as invalid");
    before = snap(m); watch(w);
    check(cancelWith(m, z, plan.fee, plan.amount, &out) == BR_CANCEL_INVALID, "the invalid one: refused");
    checkRefusedClean(m, &before, out, NULL, "invalid");
    check(BRWalletCancelPlan(w, x, 1, NULL, 0).result == BR_CANCEL_CONFLICT, "the valid one, while another held transaction spends its coin: refused");
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_CONFLICT, "by the entry too: taking it out would make the other valid again");
    checkRefusedClean(m, &before, out, NULL, "conflict");
    BRPeerManagerRemoveTransaction(m, z);
    check(BRWalletCancelPlan(w, x, 1, NULL, 0).result == BR_CANCEL_OK, "once the invalid one is gone the plan is there again");

    /* a coin whose height a server reported, not the wallet */
    c3 = addCoin(w, T_WPKH, DGB, TX_UNCONFIRMED);
    BRWalletUpdateTransactionsUnproven(w, &c3->txHash, 1, COIN_H + 3, g_ts++);
    K = mkSend(w, c3, 90000000ULL, 0);
    k = K->txHash;
    reg(w, K, BR_WALLET_REGISTER_TRUSTED);
    check(BRWalletCancelPlan(w, k, 1, NULL, 0).result == BR_CANCEL_NO_QUALIFYING_INPUT, "a coin at a height only a server reported does not qualify");
    (void)c2;
    BRTransactionFree(X);
    teardown(m, w);
}

/* ---- later_sends: a train. Cancel is for the oldest, and cancels everything built on it -------- */
static void scenario_later_sends(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X, *T1, *T2, *out = NULL, *rec;
    uint32_t v1 = 1;
    uint8_t spk[64], spk2[64];
    Out o1[2] = { { kOther, sizeof(kOther), 4000000ULL }, { spk, 0, 4900000ULL } };
    Out o2[1] = { { kOther, sizeof(kOther), 4800000ULL } };
    UInt256 x, t1, t2, later[4];
    BRCancelPlan plan;
    Snap before;

    (void)spk2;
    X = mkSend(w, c0, 90000000ULL, 9000000ULL);
    x = X->txHash;
    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD, "setup: the oldest send is held");
    BRTransactionFree(X);
    /* a train made by an older version: each built on the change of the one before */
    rec = BRWalletCopyTransactionForHash(w, x);
    o1[1].len = walletSpk(w, T_WPKH, 1, spk, NULL);
    T1 = mkTx(w, &rec, &v1, 1, o1, 2, 0);
    t1 = T1->txHash;
    reg(w, T1, BR_WALLET_REGISTER_TRUSTED);
    BRTransactionFree(rec);
    rec = BRWalletCopyTransactionForHash(w, t1);
    T2 = mkTx(w, &rec, &v1, 1, o2, 1, 0);
    t2 = T2->txHash;
    reg(w, T2, BR_WALLET_REGISTER_TRUSTED);
    BRTransactionFree(rec);
    check(isValid(w, x) && isValid(w, t1) && isValid(w, t2), "setup: a train of three unconfirmed sends");

    before = snap(m); watch(w);
    check(BRWalletCancelPlan(w, t1, 1, NULL, 0).result == BR_CANCEL_NOT_OLDEST, "the second of the train is not the oldest: the plan refuses");
    check(cancelWith(m, t2, 0, 0, &out) == BR_CANCEL_NOT_OLDEST, "the third: the entry refuses");
    checkRefusedClean(m, &before, out, NULL, "not the oldest");

    memset(later, 0, sizeof(later));
    plan = BRWalletCancelPlan(w, x, 1, later, 4);
    check(plan.result == BR_CANCEL_OK && plan.laterCount == 2, "the plan for the oldest names two later sends");
    check((UInt256Eq(later[0], t1) && UInt256Eq(later[1], t2)) || (UInt256Eq(later[0], t2) && UInt256Eq(later[1], t1)), "by their txids");
    watch(w); g_claims = g_releases = 0;
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_OK && out, "the cancel of the oldest is made");
    if (out) {
        check(! isHeld(w, x) && ! isHeld(w, t1) && ! isHeld(w, t2), "the send and both later sends left the wallet");
        check(isValid(w, out->txHash) && BRWalletBalance(w) == plan.amount, "the wallet holds the cancel and its balance is what came back");
        check(g_logCount == 5 && g_log[0].kind == 'D' && UInt256Eq(g_log[0].h, t2) && g_log[1].kind == 'D' && UInt256Eq(g_log[1].h, t1) &&
              g_log[2].kind == 'D' && UInt256Eq(g_log[2].h, x) && g_log[3].kind == 'C' && g_log[4].kind == 'B',
              "the messages: the later sends newest first, then the send, then the cancel, then the balance");
        check(logCountOf('A') == 0, "no \"transaction added\" call");
        check(g_removedCount == 3 && UInt256Eq(g_removed[0], t2) && UInt256Eq(g_removed[1], t1) && UInt256Eq(g_removed[2], x),
              "the caller is handed the three txids that left the wallet, the send itself last");
        BRTransactionFree(out);
    }
    teardown(m, w);
}

/* ---- later_not_approved: the later sends must be exactly the ones the user was shown ------------ */
static void scenario_later_not_approved(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X, *T1, *out = NULL;
    uint32_t v1 = 1;
    Out o1[1] = { { kOther, sizeof(kOther), 8900000ULL } };
    UInt256 x, t1, wrong, two[2];
    BRCancelPlan plan;
    Snap before;

    X = mkSend(w, c0, 90000000ULL, 9000000ULL);
    x = X->txHash;
    BRWalletRegisterOwnSend(w, X);
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_OK && plan.laterCount == 0, "the dialog is drawn: no later send to list");
    /* a send built on X's change arrives (another device, a peer) between the dialog and the PIN */
    T1 = mkTx(w, &X, &v1, 1, o1, 1, 0);
    t1 = T1->txHash;
    reg(w, T1, BR_WALLET_REGISTER_TRUSTED);
    BRTransactionFree(X);
    memset(wrong.u8, 0x3C, sizeof(wrong.u8));
    before = snap(m); watch(w); g_claims = g_releases = 0;

    g_shownLaterFixed = 1; g_shownLater = NULL; g_shownLaterCount = 0;
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_NOT_APPROVED,
          "the user approved cancelling one send; a second one is now built on it: refused, not approved");
    checkRefusedClean(m, &before, out, NULL, "later send not shown");
    check(isValid(w, x) && isValid(w, t1) && g_claims == 0, "both sends are held and nothing was signed");

    g_shownLater = &wrong; g_shownLaterCount = 1;
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_NOT_APPROVED, "shown one later send, but a different one: refused");
    checkRefusedClean(m, &before, out, NULL, "wrong later send");
    two[0] = t1; two[1] = wrong; g_shownLater = two; g_shownLaterCount = 2;
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_NOT_APPROVED, "shown two, one of which is not there: refused");
    checkRefusedClean(m, &before, out, NULL, "extra later send");

    g_shownLater = &t1; g_shownLaterCount = 1;
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_OK && out, "shown exactly the later send that is there: the cancel is made");
    check(g_removedCount == 2 && UInt256Eq(g_removed[0], t1) && UInt256Eq(g_removed[1], x), "and the caller is handed both txids that left the wallet");
    check(! isHeld(w, x) && ! isHeld(w, t1), "both left the wallet");
    g_shownLaterFixed = 0;
    if (out) BRTransactionFree(out);
    teardown(m, w);
}

/* ---- later_confirmed: a later send in a block means this one is in a block too ----------------- */
static void scenario_later_confirmed(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X, *T1, *out = NULL, *rec;
    uint32_t v1 = 1;
    Out o1[1] = { { kOther, sizeof(kOther), 8900000ULL } };
    UInt256 x, t1;
    Snap before;

    X = mkSend(w, c0, 90000000ULL, 9000000ULL);
    x = X->txHash;
    BRWalletRegisterOwnSend(w, X);
    BRTransactionFree(X);
    rec = BRWalletCopyTransactionForHash(w, x);
    T1 = mkTx(w, &rec, &v1, 1, o1, 1, 0);
    t1 = T1->txHash;
    reg(w, T1, BR_WALLET_REGISTER_TRUSTED);
    BRTransactionFree(rec);
    BRWalletUpdateTransactions(w, &t1, 1, g_tip, g_ts++);   /* the wallet missed the first one's block */
    before = snap(m); watch(w);
    check(BRWalletCancelPlan(w, x, 1, NULL, 0).result == BR_CANCEL_LATER_SEND_CONFIRMED, "a send built on it has a height: the plan refuses");
    check(cancelWith(m, x, 0, 0, &out) == BR_CANCEL_LATER_SEND_CONFIRMED, "and the entry refuses");
    checkRefusedClean(m, &before, out, NULL, "later send confirmed");
    teardown(m, w);
}

/* ---- changed before the swap: the second check, at the point another thread could act ---------- */
static BRWallet *g_hw = NULL;
static BRTransaction *g_hookTx = NULL;
static uint32_t g_hookHeight = 0;

static void hookConfirm(BRPeerManager *m, UInt256 x) { (void)m; BRWalletUpdateTransactions(g_hw, &x, 1, g_hookHeight, g_ts++); }
static void hookUnconfirmParents(BRPeerManager *m, UInt256 x) { (void)m; (void)x; BRWalletSetTxUnconfirmedAfter(g_hw, g_hookHeight); }
static void hookChild(BRPeerManager *m, UInt256 x) { (void)m; (void)x; reg(g_hw, g_hookTx, BR_WALLET_REGISTER_TRUSTED); g_hookTx = NULL; }
static void hookRemove(BRPeerManager *m, UInt256 x) { BRPeerManagerRemoveTransaction(m, x); }

static void scenario_confirmed_before_swap(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash;
    BRCancelPlan plan;
    BRCancelSendResult r;

    BRWalletRegisterOwnSend(w, X);
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    g_hw = w; g_hookHeight = g_tip; g_beforeSwap = hookConfirm; g_beforeSwapRan = 0;
    g_claims = g_releases = 0;
    r = cancelWith(m, x, plan.fee, plan.amount, &out);
    check(g_beforeSwapRan == 1 && g_claims == 1, "the block that confirms the send arrived after the signature and the claim");
    check(r == BR_CANCEL_CONFIRMED, "the swap is refused: the send confirmed");
    check(out == NULL, "no cancel is handed out");
    {
        BRTransaction *rec = BRWalletCopyTransactionForHash(w, x);

        check(rec && rec->blockHeight == g_tip && isValid(w, x), "the wallet holds the send, at its height");
        if (rec) BRTransactionFree(rec);
    }
    check(BRWalletTransactions(w, NULL, 0) == 2, "and nothing else new: the signed cancel was freed inside the call");
    check(g_releases == 1 && BRCoinReservationClaim(x, X->inputs, X->inCount, g_now), "the claim is released");
    if (out) BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

static void scenario_not_oldest_before_swap(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash;
    BRCancelPlan plan;
    BRCancelSendResult r;

    BRWalletRegisterOwnSend(w, X);
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    g_hw = w; g_hookHeight = COIN_H - 1; g_beforeSwap = hookUnconfirmParents; g_beforeSwapRan = 0;   /* a reorg below its coin */
    g_claims = g_releases = 0;
    r = cancelWith(m, x, plan.fee, plan.amount, &out);
    check(g_beforeSwapRan == 1, "a reorg took the height of the send's coin away after the signature");
    check(r == BR_CANCEL_NOT_OLDEST, "the swap is refused: the send is no longer the oldest of its chain");
    check(out == NULL && isHeld(w, x) && BRWalletTransactions(w, NULL, 0) == 2, "nothing changed: the send is held, the cancel is not");
    check(g_releases == 1 && BRCoinReservationClaim(x, X->inputs, X->inCount, g_now), "the claim is released");
    if (out) BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

static void scenario_child_before_swap(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    uint32_t v1 = 1;
    Out o1[1] = { { kOther, sizeof(kOther), 8900000ULL } };
    UInt256 x = X->txHash, t;
    BRCancelPlan plan;
    BRCancelSendResult r;

    BRWalletRegisterOwnSend(w, X);
    g_hookTx = mkTx(w, &X, &v1, 1, o1, 1, 0);   /* a send built on X's change, from another device */
    t = g_hookTx->txHash;
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(plan.result == BR_CANCEL_OK && plan.laterCount == 0, "setup: the dialog listed no later send");
    g_hw = w; g_beforeSwap = hookChild; g_beforeSwapRan = 0;
    g_claims = g_releases = 0;
    r = cancelWith(m, x, plan.fee, plan.amount, &out);
    check(g_beforeSwapRan == 1 && isHeld(w, t), "a send built on it arrived between the two checks");
    check(r == BR_CANCEL_CHANGED, "the swap is refused: the user approved cancelling one send, not two");
    check(out == NULL && isValid(w, x) && isValid(w, t) && BRWalletTransactions(w, NULL, 0) == 3, "nothing changed: both sends are held, the cancel is not");
    check(g_releases == 1 && BRCoinReservationClaim(x, X->inputs, X->inCount, g_now), "the claim is released");
    if (out) BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

static void scenario_removed_before_swap(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash;
    BRCancelPlan plan;
    BRCancelSendResult r;

    BRWalletRegisterOwnSend(w, X);
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    g_beforeSwap = hookRemove; g_beforeSwapRan = 0;
    g_claims = g_releases = 0;
    r = cancelWith(m, x, plan.fee, plan.amount, &out);
    check(g_beforeSwapRan == 1 && r == BR_CANCEL_NOT_HELD, "the send was removed between the two checks: the swap is refused");
    check(out == NULL && BRWalletTransactions(w, NULL, 0) == 1 && BRWalletBalance(w) == DGB, "the wallet holds its coin and no cancel");
    check(g_releases == 1 && BRCoinReservationClaim(x, X->inputs, X->inCount, g_now), "the claim is released");
    if (out) BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

/* ---- two_cancels: two cancels of one send at once: exactly one swaps --------------------------- */
static BRCancelSendResult g_innerResult;
static BRTransaction *g_innerOut = NULL;
static uint64_t g_innerFee, g_innerAmount;
static void hookSecondCancel(BRPeerManager *m, UInt256 x) { g_innerResult = cancelWith(m, x, g_innerFee, g_innerAmount, &g_innerOut); }

typedef struct { BRPeerManager *m; UInt256 x; uint64_t fee, amount; pthread_barrier_t *go; BRCancelSendResult r; BRTransaction *out; } CancelArg;
static void *cancelThread(void *p)
{
    CancelArg *a = p;
    BRCancelSendPlatform pf = { katClaim, katRelease, 1000.0, 1, NULL, NULL };

    pthread_barrier_wait(a->go);
    a->r = BRPeerManagerCancelSend(a->m, a->x, a->fee, a->amount, NULL, 0, g_seed, sizeof(g_seed), &pf, &a->out, NULL, NULL);
    return NULL;
}

static void scenario_two_cancels(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_ACC44, DGB, COIN_H), *c1 = addCoin(w, T_WPKH, DGB, COIN_H + 1);
    BRTransaction *coins[2] = { c0, c1 }, *X = mkSendN(w, coins, 2, 190000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash;
    BRCancelPlan plan;
    BRCancelSendResult r;
    int oneEach = 1, loserClean = 1, held = 1;

    BRWalletRegisterOwnSend(w, X);
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    g_innerFee = plan.fee; g_innerAmount = plan.amount; g_innerOut = NULL; g_innerResult = BR_CANCEL_ARGUMENTS;
    g_beforeSwap = hookSecondCancel; g_beforeSwapRan = 0;
    g_claims = g_releases = 0;
    watch(w);
    r = cancelWith(m, x, plan.fee, plan.amount, &out);   /* the second cancel runs whole between the first one's claim and swap */
    check(g_beforeSwapRan == 1 && g_innerResult == BR_CANCEL_OK && g_innerOut, "the cancel that reached the swap first swapped");
    check(r != BR_CANCEL_OK && out == NULL, "the other stops: it finds the send gone, and hands out nothing");
    check(r == BR_CANCEL_NOT_HELD, "its answer says the send is not held");
    check(BRWalletTransactions(w, NULL, 0) == 3 && g_innerOut && isValid(w, g_innerOut->txHash), "the wallet holds its two coins and exactly one cancel");
    check(logCountOf('D') == 1 && logCountOf('C') == 1 && logCountOf('A') == 0, "one removal and one cancel were reported, not two");
    check(g_claims == 2 && g_releases == 2, "both claims were released");
    {
        UInt256 other;
        int free1;

        memset(other.u8, 0xEE, sizeof(other.u8));
        free1 = BRCoinReservationClaim(other, X->inputs, X->inCount, g_now);
        BRCoinReservationRelease(other);
        check(free1, "no coin is left claimed");
    }
    if (out) BRTransactionFree(out);
    if (g_innerOut) BRTransactionFree(g_innerOut);
    BRTransactionFree(X);
    teardown(m, w);

    /* and on two threads, six rounds */
    for (int round = 0; round < 6; round++) {
        pthread_barrier_t go;
        pthread_t th[2];
        CancelArg a[2];
        int ok;

        m = mkManager(&w, 1);
        c0 = addCoin(w, T_WPKH, DGB, COIN_H);
        X = mkSend(w, c0, 90000000ULL, 9000000ULL);
        x = X->txHash;
        BRWalletRegisterOwnSend(w, X);
        BRTransactionFree(X);
        plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
        pthread_barrier_init(&go, NULL, 2);
        for (int i = 0; i < 2; i++) { a[i].m = m; a[i].x = x; a[i].fee = plan.fee; a[i].amount = plan.amount; a[i].go = &go; a[i].r = BR_CANCEL_ARGUMENTS; a[i].out = NULL; }
        for (int i = 0; i < 2; i++) pthread_create(&th[i], NULL, cancelThread, &a[i]);
        for (int i = 0; i < 2; i++) pthread_join(th[i], NULL);
        pthread_barrier_destroy(&go);
        ok = (a[0].r == BR_CANCEL_OK) + (a[1].r == BR_CANCEL_OK);
        if (ok != 1) oneEach = 0;
        for (int i = 0; i < 2; i++) {
            if (a[i].r != BR_CANCEL_OK && a[i].out != NULL) loserClean = 0;
            if (a[i].r == BR_CANCEL_OK && ! (a[i].out && isValid(w, a[i].out->txHash))) held = 0;
            if (a[i].out) BRTransactionFree(a[i].out);
        }
        if (BRWalletTransactions(w, NULL, 0) != 2 || isHeld(w, x)) held = 0;
        teardown(m, w);
    }
    check(oneEach, "6 rounds, two threads: exactly one of the two cancels swaps each time");
    check(loserClean, "the other hands out nothing");
    check(held, "and the wallet holds its coin and the one cancel, not the send");
}

/* ---- original_confirms: the original arriving in a block makes the cancel invalid --------------- */
static void scenario_original_confirms(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash, c;

    BRWalletRegisterOwnSend(w, X);
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OK && out, "setup: the send is cancelled");
    if (! out) { BRTransactionFree(X); teardown(m, w); return; }
    c = out->txHash;
    /* The send had in fact reached the network (or had confirmed already): its block is delivered. */
    reg(w, BRTransactionCopy(X), BR_WALLET_REGISTER_TRUSTED);
    BRWalletUpdateTransactions(w, &x, 1, g_tip, g_ts++);
    {
        BRTransaction *rec = BRWalletCopyTransactionForHash(w, x);

        check(rec && rec->blockHeight == g_tip && isValid(w, x), "the wallet holds the original at its height, valid");
        if (rec) BRTransactionFree(rec);
    }
    check(isHeld(w, c) && ! isValid(w, c), "and holds the cancel as invalid");
    check(gateWaitsFor(w, x, 1), "the gate follows the original: 1 confirmation");
    check(BRWalletBalance(w) == 9000000ULL, "the balance is the original's change: no money moved");
    BRWalletSetBlockHeight(w, g_tip + 2);
    check(BRWalletSendGate(w).state == BR_SEND_GATE_OPEN, "at 3 confirmations of the original the gate opens (the dead cancel does not hold it)");
    BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

/* ---- cancel_confirms: the cancel confirming keeps the original out ----------------------------- */
static void scenario_cancel_confirms(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash, c;
    BRCancelPlan plan;

    BRWalletRegisterOwnSend(w, X);
    plan = BRWalletCancelPlan(w, x, 1, NULL, 0);
    check(cancelWith(m, x, plan.fee, plan.amount, &out) == BR_CANCEL_OK && out, "setup: the send is cancelled");
    if (! out) { BRTransactionFree(X); teardown(m, w); return; }
    c = out->txHash;
    BRWalletUpdateTransactions(w, &c, 1, g_tip, g_ts++);
    relay(m, p, BRTransactionCopy(X));   /* a peer still has the original and relays it */
    check(isValid(w, c), "the confirmed cancel stays valid");
    check(! isValid(w, x), "the original, relayed afterwards, is not a valid transaction of this wallet");
    check(listedCount(m, x) == 0, "and is not put on the publish list");
    check(gateWaitsFor(w, c, 1), "the gate counts the cancel's confirmations");
    check(BRWalletBalance(w) == plan.amount, "the balance is what came back");
    BRWalletSetBlockHeight(w, g_tip + 2);
    check(BRWalletSendGate(w).state == BR_SEND_GATE_OPEN, "at 3 confirmations of the cancel the gate opens");
    BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

/* ---- relayed: the original relayed back without a height, in both forms, and after a reload ---- */
static void relayedCase(const char *what, int payLegacy)
{
    BRWallet *w, *w2;
    BRPeerManager *m = mkManager(&w, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X, *out = NULL, *txs[16];
    uint32_t v0 = 0;
    uint8_t pay[64], chg[64];
    Out outs[2] = { { kOther, sizeof(kOther), 90000000ULL }, { chg, 0, 9000000ULL } };
    UInt256 x, c;
    char msg[200];
    size_t n;

    if (payLegacy) { outs[0].spk = pay; outs[0].len = walletSpk(w, T_P2PKH, 0, pay, NULL); }   /* a legacy-chain address of this wallet */
    outs[1].len = walletSpk(w, (payLegacy == 2) ? T_P2PKH : T_WPKH, 1, chg, NULL);   /* 2: its change on the legacy change chain too */
    X = mkTx(w, &c0, &v0, 1, outs, 2, 0);
    x = X->txHash;
    BRWalletRegisterOwnSend(w, X);
    snprintf(msg, sizeof(msg), "%s: setup: the send is cancelled", what);
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OK && out, msg);
    if (! out) { BRTransactionFree(X); teardown(m, w); return; }
    c = out->txHash;
    relay(m, p, BRTransactionCopy(X));
    snprintf(msg, sizeof(msg), "%s: the wallet holds both, and exactly one of them as valid", what);
    check(isHeld(w, x) && isHeld(w, c) && isValid(w, x) + isValid(w, c) == 1, msg);
    snprintf(msg, sizeof(msg), "%s: the cancel stays valid and the relayed original is the invalid one", what);
    check(isValid(w, c) && ! isValid(w, x), msg);
    snprintf(msg, sizeof(msg), "%s: the gate is closed on the valid one", what);
    check(gateWaitsFor(w, isValid(w, c) ? c : x, 0), msg);
    snprintf(msg, sizeof(msg), "%s: the invalid original is not on the publish list", what);
    check(listedCount(m, x) == 0, msg);

    n = BRWalletCopyTransactions(w, txs, 16);
    w2 = openWallet(txs, n);
    snprintf(msg, sizeof(msg), "%s: saved and loaded again, the same one is valid", what);
    check(w2 && isValid(w2, c) == isValid(w, c) && isValid(w2, x) == isValid(w, x) && BRWalletBalance(w2) == BRWalletBalance(w), msg);
    if (w2) BRWalletFree(w2);
    BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

static void scenario_relayed_segwit(void) { relayedCase("paying a segwit address", 0); }
/* The order of two transactions without a height is decided by their positions on the wallet's legacy chains
 * only when BOTH have an output there (_BRWalletTxCompare). A cancel pays the BIP84 change chain and never has
 * one, so the original, arriving later, sorts after it whatever it pays: the cancel stays the valid one. */
static void scenario_relayed_legacy(void)
{
    relayedCase("paying a legacy-chain address of this wallet", 1);
    relayedCase("paying a legacy-chain address, with legacy-chain change", 2);
}

/* ---- memory safety: the publish list never keeps a pointer to a record the swap freed ---------- */

/* After a swap: X is not served, not registered by an inv, not announced to a new peer. */
static void checkGone(BRPeerManager *m, BRPeer *p, UInt256 h, const char *what)
{
    BRTransaction *served = serve(m, p, h);
    BRPeer *p2;
    char msg[200];

    snprintf(msg, sizeof(msg), "%s: a getdata for it serves nothing", what);
    check(served == NULL, msg);
    if (served) BRTransactionFree(served);
    announce(m, p, h);
    snprintf(msg, sizeof(msg), "%s: an inv for it registers nothing", what);
    check(! isHeld(m->wallet, h), msg);
    p2 = addPeer(m, 0x09);
    sendList(m, p2);
    snprintf(msg, sizeof(msg), "%s: a new peer that is sent the list is not told of it", what);
    check(listedCount(m, h) == 0, msg);
    snprintf(msg, sizeof(msg), "%s: no relay record of it is left", what);
    check(BRPeerManagerRelayCount(m, h) == 0 && ! _BRTxPeerListHasRecord(m->txRelays, h) && ! _BRTxPeerListHasRecord(m->txRequests, h), msg);
}

static void scenario_mem_wallet_record(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash;

    relay(m, p, X);   /* the send reached the network and a peer relayed it: the wallet takes the object */
    check(isValid(w, x), "setup: the wallet holds the relayed send");
    check(listedCount(m, x) == 1 && listedObject(m, x) == BRWalletTransactionForHash(w, x),
          "setup: the publish list points at the wallet's own record of it");
    check(BRPeerManagerRelayCount(m, x) == 1, "setup: one peer is on record as relaying it");
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OK && out, "the send is cancelled");
    check(listedCount(m, x) == 0, "no entry of the publish list names the send");
    checkGone(m, p, x, "the send");
    if (out) { check(isValid(w, out->txHash), "the cancel is held"); BRTransactionFree(out); }
    teardown(m, w);   /* the manager torn down: no read of freed memory, no double free, no leak */
}

static void scenario_mem_train(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *T, *Tpub, *out = NULL;
    uint32_t v1 = 1;
    Out o1[1] = { { kOther, sizeof(kOther), 8900000ULL } };
    UInt256 x = X->txHash, t;

    BRWalletRegisterOwnSend(w, X);
    T = mkTx(w, &X, &v1, 1, o1, 1, 0);   /* a later send built on X's change (an older version's train) */
    t = T->txHash;
    Tpub = BRTransactionCopy(T);
    reg(w, T, BR_WALLET_REGISTER_TRUSTED);
    g_cbCount = 0; g_lastError = -1;
    BRPeerManagerPublishTx(m, Tpub, newCtx(), countingResult);   /* lists the child, and X as its parent */
    check(listedCount(m, t) == 1 && listedObject(m, t) == Tpub, "setup: the list holds its own copy of the later send, publish pending");
    check(listedCount(m, x) == 1 && listedObject(m, x) == BRWalletTransactionForHash(w, x),
          "setup: and the wallet's own record of the send, as the parent of a published child");
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OK && out, "the send is cancelled, with the send built on it");
    check(! isHeld(w, x) && ! isHeld(w, t), "both left the wallet");
    check(listedCount(m, x) == 0 && listedCount(m, t) == 0, "no entry of the publish list names either");
    check(g_cbCount == 1 && g_lastError == ECANCELED, "the pending publish of the later send was answered \"cancelled\", once");
    check(__asan_address_is_poisoned(Tpub) != 0, "the list released its own copy of the later send");
    checkGone(m, p, x, "the send");
    checkGone(m, p, t, "the later send");
    check(g_cbCount == 1, "still answered exactly once");
    if (out) BRTransactionFree(out);
    BRTransactionFree(X);
    teardown(m, w);
}

static void scenario_mem_own_copy(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *X = mkSend(w, c0, 90000000ULL, 9000000ULL), *out = NULL;
    UInt256 x = X->txHash;

    check(BRWalletRegisterOwnSend(w, X) == BR_OWN_SEND_HELD, "setup: the wallet holds its own copy of the send");
    g_cbCount = 0; g_lastError = -1;
    BRPeerManagerPublishTx(m, X, newCtx(), countingResult);   /* as the bridge does: the list owns the original */
    check(listedCount(m, x) == 1 && listedObject(m, x) == X && listedObject(m, x) != BRWalletTransactionForHash(w, x),
          "setup: the publish list holds its own copy, with the publish still waiting for its answer");
    check(cancelPlanned(m, x, &out) == BR_CANCEL_OK && out, "the send is cancelled");
    check(g_cbCount == 1 && g_lastError == ECANCELED, "the waiting publish was answered \"cancelled\", exactly once");
    check(listedCount(m, x) == 0, "the list's own copy left the list");
    check(__asan_address_is_poisoned(X) != 0, "and was released: it would otherwise be announced beside the cancel");
    checkGone(m, p, x, "the send");
    check(g_cbCount == 1, "still answered exactly once");
    if (out) BRTransactionFree(out);
    teardown(m, w);
}

/* ---- server_import: an unprovable import is removed through the manager ------------------------ */
static uint8_t *g_importBytes = NULL;
static size_t g_importLen = 0;
static BRPeer *g_importPeer = NULL;
static int g_importListed = 0;
static void hookRelayImported(BRWallet *w, BRPeerManager *m, UInt256 h)
{
    relay(m, g_importPeer, BRTransactionParseSigned(g_importBytes, g_importLen));
    g_importListed = (listedCount(m, h) == 1 && listedObject(m, h) == BRWalletTransactionForHash(w, h));
}

static void scenario_server_import(void)
{
    BRWallet *w;
    BRPeerManager *m = mkManager(&w, 1);
    BRPeer *p = addPeer(m, 0x01);
    BRTransaction *c0 = addCoin(w, T_WPKH, DGB, COIN_H), *S = mkSend(w, c0, 90000000ULL, 9000000ULL), *served;
    UInt256 s = S->txHash;
    BRServerTxUnprovableNote note = { 0 };
    BRServerTxImportResult r;

    g_importLen = BRTransactionSerialize(S, NULL, 0);
    g_importBytes = malloc(g_importLen);
    BRTransactionSerialize(S, g_importBytes, g_importLen);
    BRTransactionFree(S);
    g_importPeer = p; g_importListed = 0; g_importHook = hookRelayImported;
    /* a send of this wallet from another device, reported by a server at a height nothing here can check */
    r = BRServerTxImport(w, m, g_importBytes, g_importLen, (int64_t)g_tip - 1000, 1700000000, &note, NULL);
    check(g_importListed, "between the import's registration and its removal a peer relayed the transaction: the list named the wallet's record");
    check(r == BR_SERVER_TX_NOT_KEPT_UNPROVABLE, "the import is not kept: its height cannot be proven");
    check(! isHeld(w, s), "the wallet no longer holds it");
    check(listedCount(m, s) == 0, "no entry of the publish list names it afterwards");
    served = serve(m, p, s);
    check(served == NULL, "a getdata for it serves nothing and reads nothing freed");
    if (served) BRTransactionFree(served);
    free(g_importBytes);
    g_importBytes = NULL;
    teardown(m, w);
}

static const struct { const char *name; void (*fn)(void); } kScenarios[] = {
    { "signer_refuses", scenario_signer_refuses },
    { "plain", scenario_plain },
    { "account_p2pkh", scenario_account_p2pkh },
    { "account_p2sh", scenario_account_p2sh },
    { "account_both", scenario_account_both },
    { "account_mixed", scenario_account_mixed },
    { "legacy_m0", scenario_legacy_m0 },
    { "legacy_m0_mixed", scenario_legacy_m0_mixed },
    { "asset_send", scenario_asset_send },
    { "dd_send", scenario_dd_send },
    { "asset_input_refused", scenario_asset_input_refused },
    { "unclassified_refused", scenario_unclassified_refused },
    { "implicit_change", scenario_implicit_change },
    { "implicit_change_plain", scenario_implicit_change_plain },
    { "foreign_output", scenario_foreign_output },
    { "not_approved", scenario_not_approved },
    { "refusals", scenario_refusals },
    { "later_sends", scenario_later_sends },
    { "later_not_approved", scenario_later_not_approved },
    { "later_confirmed", scenario_later_confirmed },
    { "confirmed_before_swap", scenario_confirmed_before_swap },
    { "not_oldest_before_swap", scenario_not_oldest_before_swap },
    { "child_before_swap", scenario_child_before_swap },
    { "removed_before_swap", scenario_removed_before_swap },
    { "two_cancels", scenario_two_cancels },
    { "original_confirms", scenario_original_confirms },
    { "cancel_confirms", scenario_cancel_confirms },
    { "relayed_segwit", scenario_relayed_segwit },
    { "relayed_legacy", scenario_relayed_legacy },
    { "mem_wallet_record", scenario_mem_wallet_record },
    { "mem_train", scenario_mem_train },
    { "mem_own_copy", scenario_mem_own_copy },
    { "server_import", scenario_server_import },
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

    for (size_t i = 0; i < sizeof(kScenarios)/sizeof(*kScenarios); i++) {
        if (strcmp(argv[1], kScenarios[i].name) != 0) continue;
        printf("-- %s --\n", kScenarios[i].name);
        kScenarios[i].fn();
        if (g_fail) { printf("cancel_send_kat[%s]: %d FAILED\n", argv[1], g_fail); return 1; }
        printf("cancel_send_kat[%s]: ALL PASS\n", argv[1]);
        return 0;
    }
    fprintf(stderr, "unknown scenario: %s\n", argv[1]);
    return 2;
}
