/* send_order_bridge_kat -- the answers of the bridge's send natives, through the natives themselves.
 *
 * INVARIANT: every answer Kotlin reads as "refused", "taken", "held already" or "not held" is the one the
 * bridge's own function gives for that state of a real wallet and a real peer manager. Nothing of the bridge is
 * mirrored here: this file #includes the bridge's OWN jni_transaction.c and jni_peer.c (their natives and their
 * file-static state are reachable), links its jni_wallet.c, and calls NativeBridge_* through a host JNIEnv.
 * BRPeer.c and BRPeerManager.c are #included too, as in send_gate_kat: a connected peer and the publish list
 * have no public setter or reader.
 *
 * One scenario per run (argv[1]):
 *
 *   register_answers     NativeBridge_registerSend: refused by the gate (history off) answers
 *                        REGISTER_SEND_GATE_REFUSED, records EPERM and leaves nothing held; with the history
 *                        complete the first call answers REGISTER_SEND_TAKEN and the wallet holds the send;
 *                        the same bytes again answer REGISTER_SEND_HELD_ALREADY (the caller must not take back
 *                        a send it did not put there); a send that spends no coin of the wallet and pays none
 *                        of its addresses answers REGISTER_SEND_NOT_OWN.
 *   register_not_taken   a send of the wallet's coin the wallet did not take (a kept non-wallet record of its
 *                        hash makes the own-send registration a no-op) answers REGISTER_SEND_NOT_DONE, never
 *                        REGISTER_SEND_NOT_OWN ("publish it unsaved").
 *   register_reservation with no peer manager, and with no wallet, the answer is REGISTER_SEND_NOT_DONE and
 *                        the coin reservation of the signed bytes is released (nothing will publish them).
 *   stale_refusal        a send refused at its registration (EPERM recorded) and registered later, once the
 *                        gate lets it pass, no longer reads EPERM.
 *   stale_refusal_flood  the same for a send the wallet never holds as its own (a sweep of a foreign key), through
 *   stale_refusal_stem   publishTransaction and publishTransactionStem: registerSend clears the refusal only of a
 *                        send it holds, so for a sweep the publish entry itself must. One scenario per entry.
 *   delivered_verdict    a verdict a peer delivered (0) stays the txid's recorded answer when the same send is
 *                        registered, flooded and stemmed again: only a gate refusal is forgotten.
 *   held_height          NativeBridge_heldTransactionHeight tells apart: held and valid (its height, 0 for
 *                        none), not one of the wallet's own (HELD_HEIGHT_NOT_HELD: an unknown txid, a kept
 *                        non-wallet record), held but invalid now (HELD_HEIGHT_INVALID), and cannot be asked
 *                        (HELD_HEIGHT_UNKNOWN: no wallet, a txid that is not one).
 *   publish_gate_refused a send the gate refuses is not published by either publish entry: NULL to Kotlin,
 *                        EPERM recorded, nothing listed, nothing held; the stem entry says so in stemmedOut
 *                        (STEM_GATE_REFUSED, which is neither of the stem's own results 0 and 1).
 *   publish_core_refused a send the wallet holds as INVALID passes the bridge's own-send test (it is held) and
 *                        is refused by the core's publish (G3). Both entries must report that refusal: NULL,
 *                        EPERM, nothing listed, and the stem entry STEM_GATE_REFUSED, never "stemmed".
 *   publish_sent         the positive case, so the refusals above are not a publisher that never publishes:
 *                        a registered send floods (txid, listed once) and another stems (txid, stemmedOut 1).
 *   publish_foreign_sweep a sweep of a foreign key goes out by both entries, to an external address (the wallet
 *                        never holds it) and into this wallet: txid, listed once by the core, no refusal recorded,
 *                        and stemmedOut 1 from the stem. Not being held as valid is no reason to refuse it.
 *   republish_history_off a send the wallet holds as valid goes out again by both entries with the history flag
 *                        off (it is counted already: a republish, not a new send).
 *   stranded_group       NativeBridge_strandedSendGroup (PR 7): a chain A <- B <- C asked for by C answers A, B, C in
 *                        that order, whatever their txids, with the one wait on C; what this pass published already
 *                        is not named again, and a send behind another's group answers ALREADY_THERE; a confirmed
 *                        ancestor is left out; a confirmed, an unknown and an invalid send answer EMPTY.
 *   stranded_long        a chain of 30: the 25 oldest, the send not among them. A chain of 110, which the core's walk
 *                        gives up on: UNLISTED, and nothing to publish (never the send alone). With 30 sends
 *                        published already in the pass, a group of 25 still fits.
 *   rescan_tip           NativeBridge_rescan on a connected manager: the verified mark and getLastBlockHeight both read
 *                        the block it went back to, at once and after a keepalive, until the manager has news; not
 *                        connected, neither moves. Headers that come back to exactly the height it started from
 *                        read right before the manager refreshes its cache.
 *   rescan_tip_swap      after a rescan, the tip is read while a wallet swap holds the wallet lock for writing and
 *                        g_wallet points at a freed wallet (a create or restore half way): no read of it, and the
 *                        tip the rescan went back to. The peer thread that does this holds no wallet guard.
 *   swap_download_peer   NativeBridge_swapDownloadPeer drops the download peer (the core's BRPeerManagerSwapDownloadPeer)
 *                        and moves no tip; with no download peer, or no manager, it answers false.
 *   recheck_answers      NativeBridge_recheckServerHeight answers with the core's own word: re-checking for a block the
 *                        wallet holds, refused above its tip or for a txid it does not hold pending, unprovable below
 *                        the headers it holds, and not asked with no peer manager.
 *   history_flag         NativeBridge_clearSendHistoryComplete turns the flag off (the gate reads
 *                        HISTORY_INCOMPLETE again); NativeBridge_setSendHistoryComplete is refused while the
 *                        bridge's own rescan runs with the flag off, and sets it otherwise.
 *
 * run.sh builds the shipped bridge (every scenario passes) and one mutated copy per answer (each MUST fail
 * the scenarios listed for it, and only those).
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <time.h>
#include <pthread.h>
#include <unistd.h>

#include "jni_transaction.c"
#include "jni_peer.c"

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup
#include "BRPeerManager.c"

#include "BRWalletOpen.h"
#include "BRSendGate.h"

/* ---- the host env: every object is a record on one list, freed at exit ---------------------------- */

typedef struct HObj { struct HObj *next; jsize len; void *data; } HObj;
static HObj *g_objs;

static HObj *hnew(jsize len, size_t elem)
{
    HObj *o = calloc(1, sizeof(*o));

    o->len = len;
    o->data = calloc((size_t)(len > 0 ? len : 1), elem);
    o->next = g_objs;
    g_objs = o;
    return o;
}
static void hfree_all(void) { while (g_objs) { HObj *n = g_objs->next; free(g_objs->data); free(g_objs); g_objs = n; } }

static jclass h_FindClass(JNIEnv *e, const char *n) { (void)e; (void)n; return hnew(0, 1); }
static void h_DeleteLocalRef(JNIEnv *e, jobject o) { (void)e; (void)o; }
static jstring h_NewStringUTF(JNIEnv *e, const char *s)
{
    (void)e;
    if (!s) return NULL;
    HObj *o = hnew((jsize)strlen(s) + 1, 1);
    memcpy(o->data, s, strlen(s) + 1);
    return o;
}
static const char *h_GetStringUTFChars(JNIEnv *e, jstring s, jboolean *c) { (void)e; if (c) *c = JNI_FALSE; return ((HObj *)s)->data; }
static void h_ReleaseStringUTFChars(JNIEnv *e, jstring s, const char *c) { (void)e; (void)s; (void)c; }
static jsize h_GetArrayLength(JNIEnv *e, jarray a) { (void)e; return ((HObj *)a)->len; }
static jbyteArray h_NewByteArray(JNIEnv *e, jsize n) { (void)e; return hnew(n, 1); }
static jintArray h_NewIntArray(JNIEnv *e, jsize n) { (void)e; return hnew(n, sizeof(jint)); }
static jlongArray h_NewLongArray(JNIEnv *e, jsize n) { (void)e; return hnew(n, sizeof(jlong)); }
static jbyte *h_GetByteArrayElements(JNIEnv *e, jbyteArray a, jboolean *c) { (void)e; if (c) *c = JNI_FALSE; return ((HObj *)a)->data; }
static void h_ReleaseByteArrayElements(JNIEnv *e, jbyteArray a, jbyte *p, jint m) { (void)e; (void)a; (void)p; (void)m; }
static void h_GetByteArrayRegion(JNIEnv *e, jbyteArray a, jsize s, jsize n, jbyte *b) { (void)e; memcpy(b, (jbyte *)((HObj *)a)->data + s, (size_t)n); }
static void h_SetByteArrayRegion(JNIEnv *e, jbyteArray a, jsize s, jsize n, const jbyte *b) { (void)e; memcpy((jbyte *)((HObj *)a)->data + s, b, (size_t)n); }
static jobjectArray h_NewObjectArray(JNIEnv *e, jsize n, jclass c, jobject v) { (void)e; (void)c; (void)v; return hnew(n, sizeof(jobject)); }
static jobject h_GetObjectArrayElement(JNIEnv *e, jobjectArray a, jsize i) { (void)e; return ((jobject *)((HObj *)a)->data)[i]; }
static void h_SetObjectArrayElement(JNIEnv *e, jobjectArray a, jsize i, jobject o) { (void)e; ((jobject *)((HObj *)a)->data)[i] = o; }
static void h_SetIntArrayRegion(JNIEnv *e, jintArray a, jsize s, jsize n, const jint *b) { (void)e; memcpy((jint *)((HObj *)a)->data + s, b, (size_t)n * sizeof(jint)); }
static void h_SetLongArrayRegion(JNIEnv *e, jlongArray a, jsize s, jsize n, const jlong *b) { (void)e; memcpy((jlong *)((HObj *)a)->data + s, b, (size_t)n * sizeof(jlong)); }

static const struct JNINativeInterface g_table = {
    .FindClass = h_FindClass,
    .DeleteLocalRef = h_DeleteLocalRef,
    .NewStringUTF = h_NewStringUTF,
    .GetStringUTFChars = h_GetStringUTFChars,
    .ReleaseStringUTFChars = h_ReleaseStringUTFChars,
    .GetArrayLength = h_GetArrayLength,
    .NewObjectArray = h_NewObjectArray,
    .GetObjectArrayElement = h_GetObjectArrayElement,
    .SetObjectArrayElement = h_SetObjectArrayElement,
    .NewByteArray = h_NewByteArray,
    .NewIntArray = h_NewIntArray,
    .NewLongArray = h_NewLongArray,
    .GetByteArrayElements = h_GetByteArrayElements,
    .ReleaseByteArrayElements = h_ReleaseByteArrayElements,
    .GetByteArrayRegion = h_GetByteArrayRegion,
    .SetByteArrayRegion = h_SetByteArrayRegion,
    .SetIntArrayRegion = h_SetIntArrayRegion,
    .SetLongArrayRegion = h_SetLongArrayRegion,
};
static JNIEnv g_envValue = &g_table;
static JNIEnv *const ENV = &g_envValue;

static jint h_GetEnv(JavaVM *vm, void **out, jint version) { (void)vm; (void)version; *out = (void *)ENV; return JNI_OK; }
static const struct JNIInvokeInterface g_invoke = { .GetEnv = h_GetEnv };
static JavaVM g_vmValue = &g_invoke;

jint JNI_OnLoad(JavaVM *vm, void *reserved);   /* jni_wallet.c */
int dgb_register_natives(JNIEnv *e) { (void)e; return 0; }   /* jni_registry.c is not compiled here */
int __android_log_print(int prio, const char *tag, const char *fmt, ...) { (void)prio; (void)tag; (void)fmt; return 0; }

/* ---- the fixture ---------------------------------------------------------------------------------- */

static int g_fail = 0;
static void check(int cond, const char *what)
{
    printf("   %s: %s\n", cond ? "PASS" : "FAIL", what);
    if (! cond) g_fail++;
}

static const char *kMnemonic =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
static const char *kOtherMnemonic =
    "legal winner thank year wave sausage worth useful legal winner thank yellow";
static const uint8_t kJunk[2] = { 0x01, 0x51 };
static uint8_t g_kseed[64], g_otherSeed[64];
static BRWalletMasterKeys g_keys;
static BRWallet *g_signer;        /* the wallet's keys; registers nothing; signs the sends and lists its addresses */
static BRWallet *g_otherSigner;   /* another phrase: coins and addresses this wallet never knows */
static BRAddress g_addr[400], g_otherAddr[8];
static uint32_t g_ts = 1784980000;
static uint32_t g_tip;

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
    tx->timestamp = g_ts++;
    return tx;
}

/* coin:0 paid to `addr`, less `fee`, signed by `signer`. Unconfirmed. */
static BRTransaction *mkSpend(const BRTransaction *coin, const char *addr, uint64_t fee, BRWallet *signer, const uint8_t *seed)
{
    uint8_t spk[64];
    size_t len = BRAddressScriptPubKey(spk, sizeof(spk), addr);
    BRTransaction *tx = BRTransactionNew();

    BRTransactionAddInput(tx, coin->txHash, 0, coin->outputs[0].amount, coin->outputs[0].script,
                          coin->outputs[0].scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
    BRTransactionAddOutput(tx, coin->outputs[0].amount - fee, spk, len);
    if (BRWalletSignTransaction(signer, tx, 0, seed, 64) != 1 || ! BRTransactionIsSigned(tx)) check(0, "setup: the send is signed");
    tx->blockHeight = TX_UNCONFIRMED;
    tx->timestamp = g_ts++;
    return tx;
}

/* Registers a caller-owned object; releases it when the wallet did not take it. */
static BRWalletRegisterOutcome reg(BRTransaction *tx, BRWalletRegisterCheck mode)
{
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;

    BRWalletRegisterTransactionOutcome(g_wallet, tx, mode, &held);
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(tx);
    return held;
}

/* A confirmed coin of the wallet at address index `idx`. The returned object is the caller's own copy. */
static BRTransaction *addCoin(int idx, uint8_t tag)
{
    BRTransaction *coin = mkPay(g_addr[idx].s, tag, g_tip - 1000 + tag), *mine = BRTransactionCopy(coin);

    check(reg(coin, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "setup: the wallet holds the coin");
    return mine;
}

static BRPeer *addPeer(uint8_t addrByte)
{
    BRPeer *p = BRPeerNew(BRMainNetParams.magicNumber);

    p->address.u8[15] = addrByte;
    p->port = 12024;
    ((BRPeerContext *)p)->status = BRPeerStatusConnected;
    ((BRPeerContext *)p)->gotVerack = 1;
    array_add(g_peerManager->connectedPeers, p);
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

static int listedCount(UInt256 h)
{
    int n = 0;

    for (size_t i = 0; i < array_count(g_peerManager->publishedTx); i++) if (UInt256Eq(g_peerManager->publishedTxHashes[i], h)) n++;
    return n;
}

/* The bridge as the app boots it, then a wallet (its address window grown, as a scan grows it) and a peer
 * manager that reads as connected and never dials. `history`: the platform said the history is complete. */
static void boot(int history)
{
    if (JNI_OnLoad(&g_vmValue, NULL) != JNI_VERSION_1_6) { printf("FATAL: JNI_OnLoad\n"); exit(2); }
    g_wallet = BRWalletOpenWithKeys(NULL, 0, g_keys);
    if (! g_wallet) { printf("FATAL: wallet\n"); exit(2); }
    BRWalletUnusedAddrs(g_wallet, NULL, 400, 0, 1);
    g_peerManager = BRPeerManagerNew(&BRMainNetParams, g_wallet, (uint32_t)time(NULL), NULL, 0, NULL, 0);
    if (! g_peerManager) { printf("FATAL: manager\n"); exit(2); }
    g_tip = BRPeerManagerLastBlockHeight(g_peerManager);
    if (g_tip < 2000) { check(0, "setup: the manager starts at a recent checkpoint"); g_tip = 2000; }
    g_peerManager->isConnected = 1;
    g_peerManager->connectFailureCount = MAX_CONNECT_FAILURES;   /* no reconnect attempts from the fixture */
    if (history) BRWalletSetHistoryComplete(g_wallet);
}

static void shutdown_all(void)
{
    drainAllPongs(g_peerManager);
    BRPeerManagerFree(g_peerManager);
    BRWalletFree(g_wallet);
    g_peerManager = NULL;
    g_wallet = NULL;
}

/* ---- the natives, as Kotlin calls them ------------------------------------------------------------ */

static jbyteArray bytesOf(const BRTransaction *tx)
{
    size_t n = BRTransactionSerialize(tx, NULL, 0);
    HObj *o = hnew((jsize)n, 1);

    BRTransactionSerialize(tx, o->data, n);
    return o;
}

static jstring txidOf(UInt256 h)
{
    char hex[65];

    for (int i = 0; i < 32; i++) sprintf(hex + i * 2, "%02x", h.u8[31 - i]);
    hex[64] = '\0';
    return h_NewStringUTF(ENV, hex);
}

static int registerSend(const BRTransaction *tx) { return (int)NativeBridge_registerSend(ENV, NULL, bytesOf(tx)); }
static int publishResult(UInt256 h) { return (int)NativeBridge_getPublishResult(ENV, NULL, txidOf(h)); }
static long heldHeight(UInt256 h) { return (long)NativeBridge_heldTransactionHeight(ENV, NULL, txidOf(h)); }
static int flood(const BRTransaction *tx) { return NativeBridge_publishTransaction(ENV, NULL, bytesOf(tx)) != NULL; }
/* 1 when the stem entry returned a txid; *flag is stemmedOut[0] after the call (set to 0 before it, as Kotlin does). */
static int stem(const BRTransaction *tx, int *flag)
{
    HObj *out = hnew(1, sizeof(jint));
    int r = NativeBridge_publishTransactionStem(ENV, NULL, bytesOf(tx), out) != NULL;

    *flag = (int)((jint *)out->data)[0];
    return r;
}
static int heldOwn(const BRTransaction *tx) { return BRWalletSendGateForTx(g_wallet, tx).held != 0; }

/* A capable stem peer is connected: publishTransactionStem goes past its "no stem peer" return. */
static void connectStemPeer(void)
{
    BRPeer *p = addPeer(9);

    BRPeerManagerSetDandelionEnabled(g_peerManager, 1);
    BRPeerManagerAddDandelionPeer(g_peerManager, p->address);
    check(NativeBridge_hasDandelionPeer(ENV, NULL) == JNI_TRUE, "setup: a Dandelion-capable peer is connected");
}

/* ---- scenarios ------------------------------------------------------------------------------------ */

static void scenario_register_answers(void)
{
    BRTransaction *coin, *send, *otherCoin, *foreign;

    boot(0);
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);

    check(registerSend(send) == REGISTER_SEND_GATE_REFUSED, "history off: the gate refuses the send (REGISTER_SEND_GATE_REFUSED)");
    check(publishResult(send->txHash) == EPERM, "...and the refusal is recorded for its txid (EPERM)");
    check(BRWalletTransactionForHash(g_wallet, send->txHash) == NULL, "...and the wallet holds nothing of it");

    BRWalletSetHistoryComplete(g_wallet);
    check(registerSend(send) == REGISTER_SEND_TAKEN, "history complete: the first registration takes the send (REGISTER_SEND_TAKEN)");
    check(heldOwn(send), "...and the wallet holds it as one of its own");
    check(registerSend(send) == REGISTER_SEND_HELD_ALREADY,
          "the same bytes again: held ALREADY (REGISTER_SEND_HELD_ALREADY), not taken by this call");
    check(heldOwn(send), "...and it is still held");

    otherCoin = mkPay(g_otherAddr[0].s, 0x31, g_tip - 500);   /* never registered: this wallet does not know it */
    foreign = mkSpend(otherCoin, g_otherAddr[1].s, 1000000, g_otherSigner, g_otherSeed);
    check(! BRWalletSendGateForTx(g_wallet, foreign).spendsWalletCoin, "setup: the foreign send spends no coin of the wallet");
    check(registerSend(foreign) == REGISTER_SEND_NOT_OWN, "a send of coins the wallet does not know, to an address it does not know: REGISTER_SEND_NOT_OWN");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send); BRTransactionFree(otherCoin); BRTransactionFree(foreign);
}

static void scenario_register_not_taken(void)
{
    BRTransaction *coin, *send;

    boot(1);
    /* The send is offered before its coin is known (as a load of a saved send is): kept as a non-wallet record. */
    coin = mkPay(g_addr[350].s, 0x21, g_tip - 900);
    send = mkSpend(coin, g_otherAddr[2].s, 1000000, g_signer, g_kseed);   /* pays an address the wallet does not know */
    check(reg(BRTransactionCopy(send), BR_WALLET_REGISTER_TRUSTED) == BR_WALLET_REGISTER_KEPT_FOREIGN,
          "setup: the wallet keeps a non-wallet record of the send's hash");
    check(reg(BRTransactionCopy(coin), BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "setup: the scan then brings the coin in");
    { BRSendGateTxAnswer a = BRWalletSendGateForTx(g_wallet, send);
      check(a.spendsWalletCoin && ! a.held && a.verdict == BR_SEND_GATE_TX_MAY_START,
            "setup: the send spends the wallet's coin, is not held as its own, and the gate lets it pass"); }

    check(registerSend(send) == REGISTER_SEND_NOT_DONE,
          "a send of the wallet's coin the wallet did not take: REGISTER_SEND_NOT_DONE (nothing published), not NOT_OWN (published unsaved)");
    check(! heldOwn(send), "...and it is still not one of the wallet's own");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send);
}

static void scenario_register_reservation(void)
{
    BRTransaction *coin, *send;
    BRPeerManager *m;
    BRWallet *w;
    UInt256 other = UINT256_ZERO;

    boot(1);
    other.u8[0] = 0x77;
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);

    /* the signer reserved the send's coins for it (60 s): no other signature may spend them meanwhile */
    check(coin_reservation_claim(send->txHash, send->inputs, send->inCount, coin_reservation_now()) == 1, "setup: the send holds its coins' reservation");
    check(coin_reservation_claim(other, send->inputs, send->inCount, coin_reservation_now()) == 0, "setup: another signature cannot claim them");
    m = g_peerManager; g_peerManager = NULL;
    check(registerSend(send) == REGISTER_SEND_NOT_DONE, "no peer manager: REGISTER_SEND_NOT_DONE");
    g_peerManager = m;
    check(coin_reservation_claim(other, send->inputs, send->inCount, coin_reservation_now()) == 1,
          "...and the reservation is released: nothing will publish those bytes");
    coin_reservation_release(other);

    check(coin_reservation_claim(send->txHash, send->inputs, send->inCount, coin_reservation_now()) == 1, "setup: reserved again");
    w = g_wallet; g_wallet = NULL;
    check(registerSend(send) == REGISTER_SEND_NOT_DONE, "no wallet: REGISTER_SEND_NOT_DONE");
    g_wallet = w;
    check(coin_reservation_claim(other, send->inputs, send->inCount, coin_reservation_now()) == 1, "...and the reservation is released");
    coin_reservation_release(other);
    check(BRWalletTransactionForHash(g_wallet, send->txHash) == NULL, "nothing of the send was registered by either call");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send);
}

static void scenario_stale_refusal(void)
{
    BRTransaction *coin, *send;

    boot(0);
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);
    check(registerSend(send) == REGISTER_SEND_GATE_REFUSED && publishResult(send->txHash) == EPERM, "setup: refused at its registration, EPERM recorded");
    BRWalletSetHistoryComplete(g_wallet);
    check(registerSend(send) == REGISTER_SEND_TAKEN, "the same bytes once the gate lets them pass: taken");
    check(publishResult(send->txHash) != EPERM, "...and the earlier refusal is no longer the txid's recorded answer");
    check(publishResult(send->txHash) == PUBLISH_RESULT_PENDING, "...which reads \"no verdict yet\"");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send);
}

/* A sweep: a coin of a key this wallet does not have (never registered), signed by that key, paid to `addr`.
 * The caller frees it. */
static BRTransaction *mkForeignSweep(uint8_t tag, const char *addr)
{
    BRTransaction *coin = mkPay(g_otherAddr[0].s, tag, g_tip - 500);
    BRTransaction *sweep = mkSpend(coin, addr, 1000000, g_otherSigner, g_otherSeed);

    BRTransactionFree(coin);
    check(! BRWalletSendGateForTx(g_wallet, sweep).spendsWalletCoin, "setup: the sweep spends no coin of the wallet");
    return sweep;
}

/* A sweep refused by one publish entry while the history is off, then published by the same entry. Only what the
 * registry reads is checked of the refusal: its NULL and its stemmedOut are publish_gate_refused's. */
static void staleRefusalOfSweep(int byStem)
{
    BRTransaction *sweep;
    int flag = 0, sent;

    boot(0);
    if (byStem) connectStemPeer();
    sweep = mkForeignSweep(0x31, g_otherAddr[1].s);
    if (byStem) stem(sweep, &flag); else flood(sweep);
    check(publishResult(sweep->txHash) == EPERM && listedCount(sweep->txHash) == 0, "setup: history off: refused, EPERM recorded, not listed");

    BRWalletSetHistoryComplete(g_wallet);
    sent = byStem ? stem(sweep, &flag) : flood(sweep);
    check(sent && listedCount(sweep->txHash) == 1, "history complete: the same bytes are published and listed once");
    check(! heldOwn(sweep), "...and the wallet does not hold them as its own (registerSend would not clear the refusal)");
    check(publishResult(sweep->txHash) == PUBLISH_RESULT_PENDING, "...and the earlier refusal is forgotten: \"no verdict yet\"");

    shutdown_all();
    BRTransactionFree(sweep);
}

static void scenario_stale_refusal_flood(void) { staleRefusalOfSweep(0); }
static void scenario_stale_refusal_stem(void) { staleRefusalOfSweep(1); }

static void scenario_delivered_verdict(void)
{
    BRTransaction *coin, *send;
    BRPeerCallbackInfo info;
    int flag = 0;

    boot(1);
    connectStemPeer();
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);
    registerSend(send);
    check(heldOwn(send) && flood(send), "setup: the send is held and published");
    check(publishResult(send->txHash) == PUBLISH_RESULT_PENDING, "setup: no verdict yet");
    memset(&info, 0, sizeof(info));
    info.peer = g_peerManager->connectedPeers[0];
    info.manager = g_peerManager;
    _peerHasTx(&info, send->txHash);
    check(publishResult(send->txHash) == 0, "setup: a peer has it: the verdict 0 is delivered");

    registerSend(send);
    check(publishResult(send->txHash) == 0, "registered again: the delivered verdict stands");
    check(flood(send) && publishResult(send->txHash) == 0, "flooded again: the delivered verdict stands, not \"no verdict yet\"");
    check(stem(send, &flag) && publishResult(send->txHash) == 0, "stemmed again: the delivered verdict stands");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send);
}

static void scenario_held_height(void)
{
    BRTransaction *coin, *coin2, *send, *conflict, *early, *earlyCoin;
    BRWallet *w;
    UInt256 unknown = UINT256_ZERO;
    HObj *shortTxid;

    boot(1);
    unknown.u8[3] = 0x42;
    coin = addCoin(350, 0x21);
    coin2 = addCoin(351, 0x22);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);

    check(heldHeight(coin->txHash) == (long)coin->blockHeight, "a transaction the wallet holds at a height: that height");
    check(heldHeight(unknown) == HELD_HEIGHT_NOT_HELD, "a txid the wallet has no record of: HELD_HEIGHT_NOT_HELD");

    check(registerSend(send) == REGISTER_SEND_TAKEN, "setup: the send is taken");
    check(heldHeight(send->txHash) == 0, "a send the wallet holds, valid, with no height: 0");

    /* a spend of the same coin confirms: the wallet now holds the send as invalid */
    conflict = mkSpend(coin, g_addr[381].s, 2000000, g_signer, g_kseed);
    conflict->blockHeight = g_tip - 5;
    check(reg(BRTransactionCopy(conflict), BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "setup: a conflicting spend of its coin is confirmed");
    { BRSendGateTxAnswer a = BRWalletSendGateForTx(g_wallet, send);
      check(a.held && ! a.heldValid, "setup: the wallet holds the send as its own, and as invalid"); }
    check(heldHeight(send->txHash) == HELD_HEIGHT_INVALID,
          "a send held but invalid now: HELD_HEIGHT_INVALID (not \"not held\": the wallet and its saved set still have it)");

    /* a kept non-wallet record: offered before its coin is known */
    earlyCoin = mkPay(g_addr[352].s, 0x23, g_tip - 800);
    early = mkSpend(earlyCoin, g_otherAddr[3].s, 1000000, g_signer, g_kseed);   /* neither its coin nor its payee is known */
    check(reg(BRTransactionCopy(early), BR_WALLET_REGISTER_TRUSTED) == BR_WALLET_REGISTER_KEPT_FOREIGN, "setup: a kept non-wallet record");
    check(heldHeight(early->txHash) == HELD_HEIGHT_NOT_HELD, "a kept non-wallet record is not one of the wallet's own: HELD_HEIGHT_NOT_HELD");

    shortTxid = h_NewStringUTF(ENV, "abcd");
    check((long)NativeBridge_heldTransactionHeight(ENV, NULL, shortTxid) == HELD_HEIGHT_UNKNOWN, "a txid that is not one: HELD_HEIGHT_UNKNOWN");
    shortTxid = h_NewStringUTF(ENV, "zz00000000000000000000000000000000000000000000000000000000000000");
    check((long)NativeBridge_heldTransactionHeight(ENV, NULL, shortTxid) == HELD_HEIGHT_UNKNOWN, "64 characters that are not hex: HELD_HEIGHT_UNKNOWN");
    w = g_wallet; g_wallet = NULL;
    check(heldHeight(send->txHash) == HELD_HEIGHT_UNKNOWN, "no wallet loaded: HELD_HEIGHT_UNKNOWN (nobody can say it is not held)");
    g_wallet = w;

    check(HELD_HEIGHT_NOT_HELD < 0 && HELD_HEIGHT_INVALID < 0 && HELD_HEIGHT_UNKNOWN < 0 &&
          HELD_HEIGHT_NOT_HELD != HELD_HEIGHT_INVALID && HELD_HEIGHT_NOT_HELD != HELD_HEIGHT_UNKNOWN &&
          HELD_HEIGHT_INVALID != HELD_HEIGHT_UNKNOWN, "the three answers are negative and distinct");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(coin2); BRTransactionFree(send); BRTransactionFree(conflict);
    BRTransactionFree(early); BRTransactionFree(earlyCoin);
}

static void scenario_publish_gate_refused(void)
{
    BRTransaction *coin, *send;
    int flag = 0;

    boot(0);   /* history off: the gate refuses every send the wallet does not hold */
    connectStemPeer();
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);

    check(! flood(send), "publishTransaction: a send the gate refuses answers NULL, never its txid");
    check(publishResult(send->txHash) == EPERM, "...the refusal is recorded (EPERM)");
    check(listedCount(send->txHash) == 0, "...nothing is on the publish list");
    check(BRWalletTransactionForHash(g_wallet, send->txHash) == NULL, "...and the wallet holds nothing of it");

    check(! stem(send, &flag), "publishTransactionStem: a send the gate refuses answers NULL");
    check(flag == STEM_GATE_REFUSED, "...and says so in stemmedOut (STEM_GATE_REFUSED): the caller must not flood it");
    check(STEM_GATE_REFUSED != 0 && STEM_GATE_REFUSED != 1, "STEM_GATE_REFUSED is neither of the stem's own results (0 flooded, 1 stemmed)");
    check(listedCount(send->txHash) == 0, "...nothing is on the publish list");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send);
}

static void scenario_publish_core_refused(void)
{
    BRTransaction *coin, *send, *conflict;
    int flag = 0;

    boot(1);
    connectStemPeer();
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);
    check(registerSend(send) == REGISTER_SEND_TAKEN, "setup: the send is taken");
    conflict = mkSpend(coin, g_addr[381].s, 2000000, g_signer, g_kseed);
    conflict->blockHeight = g_tip - 5;
    check(reg(BRTransactionCopy(conflict), BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "setup: a conflicting spend of its coin is confirmed");
    { BRSendGateTxAnswer a = BRWalletSendGateForTx(g_wallet, send);
      check(a.held && ! a.heldValid && a.spendsWalletCoin, "setup: held as the wallet's own, invalid: the bridge's own-send test passes it");
      check(! BRWalletSendGatePublishAllows(g_wallet, send, NULL), "setup: the core's publish refuses it (G3)"); }

    check(! flood(send), "publishTransaction: the core's refusal is reported (NULL), not a txid");
    check(publishResult(send->txHash) == EPERM, "...recorded as the gate's refusal (EPERM)");
    check(listedCount(send->txHash) == 0, "...and nothing is on the publish list");

    check(! stem(send, &flag), "publishTransactionStem: the core's refusal is reported (NULL), not \"stemmed\"");
    check(flag == STEM_GATE_REFUSED, "...as a refusal in stemmedOut: no embargo is armed for a transaction that is not listed");
    check(listedCount(send->txHash) == 0, "...and nothing is on the publish list");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send); BRTransactionFree(conflict);
}

static void scenario_publish_sent(void)
{
    BRTransaction *coin, *send;
    int flag = 0;

    boot(1);
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);
    check(registerSend(send) == REGISTER_SEND_TAKEN, "setup: the send is taken");
    check(flood(send), "publishTransaction: a send the wallet holds as valid is published (its txid)");
    check(listedCount(send->txHash) == 1, "...and is on the publish list once");
    check(publishResult(send->txHash) != EPERM, "...with no refusal recorded");

    connectStemPeer();
    check(stem(send, &flag) && flag == 1, "publishTransactionStem: with a capable peer the held send is taken by the stem (txid, stemmedOut 1)");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send);
}

static void scenario_publish_foreign_sweep(void)
{
    static const char *const kTo[2] = { "to an external address", "into this wallet" };
    BRTransaction *sweep[2][2];   /* [payee][0 flood, 1 stem]: four different coins */
    int flag;

    boot(1);
    connectStemPeer();
    for (int own = 0; own < 2; own++) {
        for (int byStem = 0; byStem < 2; byStem++) {
            BRTransaction *tx = mkForeignSweep((uint8_t)(0x31 + own * 2 + byStem), own ? g_addr[380 + byStem].s : g_otherAddr[1 + byStem].s);

            sweep[own][byStem] = tx;
            printf("   -- a sweep of a foreign key %s, by %s\n", kTo[own], byStem ? "stem" : "flood");
            flag = 0;
            if (byStem) check(stem(tx, &flag) && flag == 1, "publishTransactionStem: taken by the stem (txid, stemmedOut 1)");
            else check(flood(tx), "publishTransaction: published (its txid)");
            check(listedCount(tx->txHash) == 1, "...and the core lists it once");
            check(publishResult(tx->txHash) == PUBLISH_RESULT_PENDING, "...with no refusal recorded");
            check(heldOwn(tx) == own, own ? "...and the wallet holds it (it pays the wallet)" : "...and the wallet does not hold it as its own");
        }
    }

    shutdown_all();
    for (int i = 0; i < 4; i++) BRTransactionFree(sweep[i / 2][i % 2]);
}

static void scenario_republish_history_off(void)
{
    BRTransaction *coin, *send;
    int flag = 0;

    boot(1);
    connectStemPeer();
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);
    registerSend(send);
    BRWalletClearHistoryComplete(g_wallet);
    { BRSendGateTxAnswer a = BRWalletSendGateForTx(g_wallet, send);
      check(a.heldValid && a.gate.state == BR_SEND_GATE_HISTORY_INCOMPLETE, "setup: held as valid, and the history flag is off"); }
    check(listedCount(send->txHash) == 0, "setup: not on the publish list yet");

    check(flood(send), "publishTransaction: a held, valid send is published with the history off (its txid)");
    check(listedCount(send->txHash) == 1, "...and the core lists it once");
    check(stem(send, &flag) && flag == 1, "publishTransactionStem: the same send is taken by the stem (txid, stemmedOut 1)");
    check(listedCount(send->txHash) == 1, "...and it is still listed once");
    check(publishResult(send->txHash) == PUBLISH_RESULT_PENDING, "...with no refusal recorded");

    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send);
}

static HObj *gateState(void) { return NativeBridge_sendGateState(ENV, NULL); }

/* strandedSendGroup for `h`, `planned` published already: "result" and each step as tags, e.g. "0 A B C*" (* = wait).
 * The tags are the caller's names for the hashes; a hash it does not name reads "?". */
static HObj *groupOf(UInt256 h, const UInt256 planned[], size_t plannedCount)
{
    HObj *p = hnew((jsize)plannedCount, sizeof(jobject));

    for (size_t i = 0; i < plannedCount; i++) ((jobject *)p->data)[i] = txidOf(planned[i]);
    return NativeBridge_strandedSendGroup(ENV, NULL, txidOf(h), p);
}
static const char *group(UInt256 h, const UInt256 planned[], size_t plannedCount, const UInt256 named[], const char *names)
{
    static char out[512];
    HObj *a = groupOf(h, planned, plannedCount);
    size_t at = 0;

    if (! a) return "null";
    at += (size_t)snprintf(out + at, sizeof(out) - at, "%s", (const char *)((HObj *)((jobject *)a->data)[0])->data);
    for (jsize i = 1; i < a->len; i++) {
        const char *step = ((HObj *)((jobject *)a->data)[i])->data;
        char tag = '?';

        for (size_t k = 0; names[k]; k++) if (strncmp(step, ((HObj *)txidOf(named[k]))->data, 64) == 0) tag = names[k];
        at += (size_t)snprintf(out + at, sizeof(out) - at, " %c%s", tag, strcmp(step + 64, "|1") == 0 ? "*" : "");
    }
    return out;
}
static void expect(const char *got, const char *want, const char *what)
{
    check(strcmp(got, want) == 0, what);
    if (strcmp(got, want) != 0) printf("      got \"%s\", wanted \"%s\"\n", got, want);
}

static void scenario_stranded_group(void)
{
    BRTransaction *coin, *t[3], *conflict, *loser, *coin2;
    UInt256 h[3], unknown = UINT256_ZERO, junk = UINT256_ZERO;

    boot(1);
    unknown.u8[3] = 0x42;
    coin = addCoin(350, 0x21);
    for (int i = 0; i < 3; i++) {
        t[i] = mkSpend(i ? t[i - 1] : coin, g_addr[380 + i].s, 1000000, g_signer, g_kseed);
        h[i] = t[i]->txHash;
        check(reg(BRTransactionCopy(t[i]), BR_WALLET_REGISTER_TRUSTED) == BR_WALLET_REGISTER_KEPT, "setup: the wallet holds a send of the chain");
    }

    expect(group(h[2], NULL, 0, h, "ABC"), "0 A B C*", "the last send of a chain: its parents first, then it, one wait");
    expect(group(h[1], NULL, 0, h, "ABC"), "0 A B*", "a send in the middle: not the one built on it");
    expect(group(h[0], NULL, 0, h, "ABC"), "0 A*", "the first: itself");
    expect(group(h[2], h, 1, h, "ABC"), "0 B C*", "the first went out already in this pass: not again");
    expect(group(h[0], h, 3, h, "ABC"), "1", "a send that went out behind another's group: ALREADY_THERE, nothing to publish");
    expect(group(unknown, NULL, 0, h, "ABC"), "3", "a txid the wallet does not hold: EMPTY");
    check(NativeBridge_strandedSendGroup(ENV, NULL, h_NewStringUTF(ENV, "abcd"), hnew(0, sizeof(jobject))) == NULL, "a txid that is not one: null");
    { BRWallet *w = g_wallet; g_wallet = NULL;
      check(strcmp(group(h[2], NULL, 0, h, "ABC"), "null") == 0, "no wallet loaded: null");
      g_wallet = w; }
    check(strcmp(group(h[2], &junk, 1, h, "ABC"), "null") == 0, "an unreadable entry in what was published: null, not a plan");

    BRWalletUpdateTransactions(g_wallet, &h[0], 1, g_tip - 3, (uint32_t)time(NULL));
    check(heldHeight(h[0]) == (long)(g_tip - 3), "setup: the first confirms");
    expect(group(h[2], NULL, 0, h, "ABC"), "0 B C*", "a confirmed ancestor is not published again");
    expect(group(h[0], NULL, 0, h, "ABC"), "3", "nor is a confirmed send");

    coin2 = addCoin(351, 0x22);
    loser = mkSpend(coin2, g_addr[390].s, 1000000, g_signer, g_kseed);
    check(reg(BRTransactionCopy(loser), BR_WALLET_REGISTER_TRUSTED) == BR_WALLET_REGISTER_KEPT, "setup: another send");
    conflict = mkSpend(coin2, g_addr[391].s, 2000000, g_signer, g_kseed);
    conflict->blockHeight = g_tip - 5;
    check(reg(BRTransactionCopy(conflict), BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "setup: a conflicting spend of its coin is confirmed");
    expect(group(loser->txHash, NULL, 0, h, "ABC"), "3", "a send held as invalid: EMPTY");

    shutdown_all();
    for (int i = 0; i < 3; i++) BRTransactionFree(t[i]);
    BRTransactionFree(coin); BRTransactionFree(coin2); BRTransactionFree(loser); BRTransactionFree(conflict);
}

#define LONG_CHAIN 110

static void scenario_stranded_long(void)
{
    BRTransaction *t[LONG_CHAIN], *coin;
    UInt256 last, planned[30];
    HObj *a;
    int inOrder = 1;

    boot(1);
    coin = addCoin(350, 0x21);
    for (int i = 0; i < LONG_CHAIN; i++) {
        t[i] = mkSpend(i ? t[i - 1] : coin, g_addr[i % 300].s, 100000, g_signer, g_kseed);
        if (reg(BRTransactionCopy(t[i]), BR_WALLET_REGISTER_TRUSTED) != BR_WALLET_REGISTER_KEPT) check(0, "setup: the chain is held");
    }

    a = NativeBridge_strandedSendGroup(ENV, NULL, txidOf(t[29]->txHash), hnew(0, sizeof(jobject)));
    check(a && a->len == 1 + (jsize)BR_STRANDED_GROUP_MAX, "a chain of 30: as many as a group may have");
    for (jsize i = 1; a && i < a->len; i++) {
        if (strncmp(((HObj *)((jobject *)a->data)[i])->data, ((HObj *)txidOf(t[i - 1]->txHash))->data, 64) != 0) inOrder = 0;
    }
    check(a && inOrder, "...its oldest, in order; the send asked for is not among them");

    last = t[LONG_CHAIN - 1]->txHash;
    expect(group(last, NULL, 0, &last, "Z"), "4", "a chain the core's walk gives up on: UNLISTED, not the send alone");

    for (int i = 0; i < 30; i++) planned[i] = t[60 + i]->txHash;   /* more than a group: the plan must hold both */
    a = groupOf(t[29]->txHash, planned, 30);
    check(a && a->len == 1 + (jsize)BR_STRANDED_GROUP_MAX, "30 published already: the group of 25 still fits");

    shutdown_all();
    for (int i = 0; i < LONG_CHAIN; i++) BRTransactionFree(t[i]);
    BRTransactionFree(coin);
}

static void scenario_rescan_tip(void)
{
    BRMerkleBlock *b;
    uint32_t floor;

    boot(1);
    floor = g_tip;
    MGR_LOCK(g_peerManager);
    g_peerManager->maxConnectCount = 0;                            /* the fixture dials nobody */
    b = BRMerkleBlockNew();
    b->height = floor + 50;
    b->blockHash.u8[0] = 0x77;
    b->prevBlock = g_peerManager->lastBlock->blockHash;
    b->timestamp = (uint32_t)time(NULL) - 60;
    BRSetAdd(g_peerManager->blocks, b);
    g_peerManager->lastBlock = b;
    _BRPeerManagerRefreshCachedStatus(g_peerManager);
    MGR_UNLOCK(g_peerManager);
    BRWalletSetBlockHeight(g_wallet, floor + 50);
    NativeBridge_keepAlivePeers(ENV, NULL);
#define MARK ((uint32_t)NativeBridge_getSendGateVerifiedMark(ENV, NULL))
#define TIP  ((uint32_t)NativeBridge_getLastBlockHeight(ENV, NULL))
    check(MARK == floor + 50 && TIP == floor + 50, "setup: 50 blocks above the start, by the mark and by the tip");

    g_peerManager->isConnected = 0;
    NativeBridge_rescan(ENV, NULL);
    check(MARK == floor + 50 && TIP == floor + 50, "not connected: the rescan does nothing, and neither says it did");

    g_peerManager->isConnected = 1;
    NativeBridge_rescan(ENV, NULL);
    check(MARK == floor, "connected: the mark is at the block the rescan went back to when the call returns");
    check(TIP == floor, "...and so is getLastBlockHeight");
    _refreshBridgeStatusMirror();
    check(TIP == floor, "...also after the next refresh, while the manager still has no news");

    BRWalletSetBlockHeight(g_wallet, floor + 20);                   /* headers taken; the cache not refreshed yet */
    _refreshBridgeStatusMirror();
    check(TIP == floor + 20, "headers coming back are read from the wallet's mark while the cache says nothing new");
    BRWalletSetBlockHeight(g_wallet, floor + 50);
    _refreshBridgeStatusMirror();
    check(TIP == floor + 50, "...also back at exactly the height the rescan started from");

    MGR_LOCK(g_peerManager);
    g_peerManager->lastBlock = b;                                  /* the headers came back */
    _BRPeerManagerRefreshCachedStatus(g_peerManager);
    atomic_store(&g_peerManager->cachedLastHeight, floor + 20);    /* half way first */
    MGR_UNLOCK(g_peerManager);
    _refreshBridgeStatusMirror();
    check(TIP == floor + 20, "the manager's news is read as it is");
    atomic_store(&g_peerManager->cachedLastHeight, floor + 50);
    _refreshBridgeStatusMirror();
    check(TIP == floor + 50, "...also when it reaches the height the rescan started from");
    { BRWallet *w = g_wallet; g_wallet = NULL;                    /* news, and then no mark to read */
      atomic_store(&g_peerManager->cachedLastHeight, floor + 50);
      _refreshBridgeStatusMirror();
      check(TIP == floor + 50, "once the cache has had news it is read as it is, even at the old height");
      g_wallet = w; }
    shutdown_all();
}

static void scenario_rescan_tip_swap(void)
{
    BRMerkleBlock *b;
    BRWallet *w, *gone;
    uint32_t floor;

    boot(1);
    floor = g_tip;
    MGR_LOCK(g_peerManager);
    g_peerManager->maxConnectCount = 0;
    b = BRMerkleBlockNew();
    b->height = floor + 50; b->blockHash.u8[0] = 0x78;
    b->prevBlock = g_peerManager->lastBlock->blockHash; b->timestamp = (uint32_t)time(NULL) - 60;
    BRSetAdd(g_peerManager->blocks, b);
    g_peerManager->lastBlock = b;
    _BRPeerManagerRefreshCachedStatus(g_peerManager);
    MGR_UNLOCK(g_peerManager);
    BRWalletSetBlockHeight(g_wallet, floor + 50);
    g_peerManager->isConnected = 1;
    NativeBridge_rescan(ENV, NULL);
    BRWalletSetBlockHeight(g_wallet, floor + 30);   /* headers coming back */

    gone = BRWalletNew(NULL, 0, g_keys.bip84);       /* the wallet a swap is freeing */
    BRWalletFree(gone);
    w = g_wallet;
    pthread_rwlock_wrlock(&g_walletRwLock);
    g_wallet = gone;
    _refreshBridgeStatusMirror();                    /* as a peer thread's callback does */
    check(TIP == floor, "during the swap: the tip the rescan went back to, and the freed wallet not read");
    g_wallet = w;
    pthread_rwlock_unlock(&g_walletRwLock);
    _refreshBridgeStatusMirror();
    check(TIP == floor + 30, "after it: the wallet's mark again");
    shutdown_all();
}

static void scenario_swap_download_peer(void)
{
    BRPeer *dl;
    BRPeerManager *m;
    uint32_t tip;

    boot(1);
    g_peerManager->maxConnectCount = 0;               /* the fixture dials nobody */
    tip = g_peerManager->lastBlock->height;
    check(NativeBridge_swapDownloadPeer(ENV, NULL) == JNI_FALSE, "no download peer: false");
    dl = addPeer(1);
    g_peerManager->downloadPeer = dl;
    check(NativeBridge_swapDownloadPeer(ENV, NULL) == JNI_TRUE, "a download peer: dropped");
    check(BRPeerCloseCauseOf(dl) == BR_CLOSE_LOCAL_EXPLICIT && BRPeerDisconnectTagOf(dl) == BR_DISC_TAG_DOWNLOAD_SWAP,
          "...by the wallet, as a download swap");
    check(g_peerManager->lastBlock->height == tip, "the tip did not move");
    m = g_peerManager; g_peerManager = NULL;
    check(NativeBridge_swapDownloadPeer(ENV, NULL) == JNI_FALSE, "no manager: false");
    g_peerManager = m;
    g_peerManager->downloadPeer = NULL;
    shutdown_all();
}

static void scenario_recheck_answers(void)
{
    BRTransaction *coin, *send;
    BRPeerManager *m;

    boot(1);
    coin = addCoin(350, 0x21);
    send = mkSpend(coin, g_addr[380].s, 1000000, g_signer, g_kseed);
    check(registerSend(send) == REGISTER_SEND_TAKEN, "setup: a send the wallet holds, pending");
#define RECHECK(h, height) ((int)NativeBridge_recheckServerHeight(ENV, NULL, txidOf(h), (jlong)(height)))
    check(RECHECK(send->txHash, g_tip) == SERVER_HEIGHT_RECHECKING, "a block the wallet holds: it is asked for again");
    check(RECHECK(send->txHash, g_tip + 10) == SERVER_HEIGHT_REFUSED, "above the wallet's tip: refused");
    check(RECHECK(coin->txHash, g_tip) == SERVER_HEIGHT_REFUSED, "a transaction that is not pending: refused");
    check(RECHECK(send->txHash, g_tip - 5000) == SERVER_HEIGHT_UNPROVABLE, "below every header held: unprovable");
    check(RECHECK(send->txHash, 0) == SERVER_HEIGHT_REFUSED, "no height: refused");
    check((int)NativeBridge_recheckServerHeight(ENV, NULL, h_NewStringUTF(ENV, "ab"), 5) == SERVER_HEIGHT_NOT_ASKED, "not a txid: not asked");
    m = g_peerManager; g_peerManager = NULL;
    check(RECHECK(send->txHash, g_tip) == SERVER_HEIGHT_NOT_ASKED, "no peer manager: not asked");
    g_peerManager = m;
    shutdown_all();
    BRTransactionFree(coin); BRTransactionFree(send);
}

static void scenario_history_flag(void)
{
    boot(0);
    check(NativeBridge_isSendHistoryComplete(ENV, NULL) == JNI_FALSE, "a new wallet object: history complete is off");

    g_isRescanning = 1;
    check(NativeBridge_setSendHistoryComplete(ENV, NULL) == JNI_FALSE, "during the bridge's rescan, with the flag off: setSendHistoryComplete is refused");
    check(NativeBridge_isSendHistoryComplete(ENV, NULL) == JNI_FALSE, "...and the flag stays off");
    g_isRescanning = 0;
    check(NativeBridge_setSendHistoryComplete(ENV, NULL) == JNI_TRUE, "with no rescan: set");
    check(NativeBridge_isSendHistoryComplete(ENV, NULL) == JNI_TRUE, "...and read back on");
    check(strncmp((const char *)gateState()->data, "0:", 2) == 0, "...the gate reads open");

    NativeBridge_clearSendHistoryComplete(ENV, NULL);
    check(NativeBridge_isSendHistoryComplete(ENV, NULL) == JNI_FALSE, "clearSendHistoryComplete turns the flag off");
    check(strncmp((const char *)gateState()->data, "2:", 2) == 0, "...and the gate reads HISTORY_INCOMPLETE again");

    shutdown_all();
}

static const struct { const char *name; void (*run)(void); } SCENARIOS[] = {
    { "register_answers", scenario_register_answers },
    { "register_not_taken", scenario_register_not_taken },
    { "register_reservation", scenario_register_reservation },
    { "stale_refusal", scenario_stale_refusal },
    { "stale_refusal_flood", scenario_stale_refusal_flood },
    { "stale_refusal_stem", scenario_stale_refusal_stem },
    { "delivered_verdict", scenario_delivered_verdict },
    { "held_height", scenario_held_height },
    { "publish_gate_refused", scenario_publish_gate_refused },
    { "publish_core_refused", scenario_publish_core_refused },
    { "publish_sent", scenario_publish_sent },
    { "publish_foreign_sweep", scenario_publish_foreign_sweep },
    { "republish_history_off", scenario_republish_history_off },
    { "stranded_group", scenario_stranded_group },
    { "stranded_long", scenario_stranded_long },
    { "rescan_tip", scenario_rescan_tip },
    { "rescan_tip_swap", scenario_rescan_tip_swap },
    { "swap_download_peer", scenario_swap_download_peer },
    { "recheck_answers", scenario_recheck_answers },
    { "history_flag", scenario_history_flag },
};

int main(int argc, char *argv[])
{
    const char *which = argc > 1 ? argv[1] : "";
    void (*run)(void) = NULL;

    setvbuf(stdout, NULL, _IONBF, 0);
    for (size_t i = 0; i < sizeof(SCENARIOS) / sizeof(SCENARIOS[0]); i++) if (strcmp(which, SCENARIOS[i].name) == 0) run = SCENARIOS[i].run;
    if (! run) { printf("unknown scenario '%s'\n", which); return 2; }

    BRBIP39DeriveKey(g_kseed, kMnemonic, NULL);
    BRBIP39DeriveKey(g_otherSeed, kOtherMnemonic, NULL);
    g_keys = BRWalletMasterKeysFromSeed(g_kseed, sizeof(g_kseed));
    g_signer = BRWalletNew(NULL, 0, g_keys.bip84);
    g_otherSigner = BRWalletNew(NULL, 0, BRWalletMasterKeysFromSeed(g_otherSeed, sizeof(g_otherSeed)).bip84);
    BRWalletUnusedAddrs(g_signer, g_addr, 400, 0, 1);
    BRWalletUnusedAddrs(g_otherSigner, g_otherAddr, 8, 0, 1);

    printf("== %s\n", which);
    run();
    BRWalletFree(g_signer);
    BRWalletFree(g_otherSigner);
    hfree_all();
    printf("RESULT %s %s\n", which, g_fail ? "fail" : "pass");
    return g_fail ? 1 : 0;
}
