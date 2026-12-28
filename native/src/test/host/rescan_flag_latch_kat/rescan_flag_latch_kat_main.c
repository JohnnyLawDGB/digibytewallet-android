/* rescan_flag_latch_kat -- the bridge's "rescanning" flag is on only while a rescan is fetching.
 *
 * INVARIANT: g_isRescanning is never left on with no sync in progress to end it, and is on while the bridge's own
 * rescan fetches. While it is on, setSendHistoryComplete is refused (and SyncTip.atTip() is false), so no send starts; left
 * on with no sync to end, it refused every send of a new wallet until a restart (measured 2026-12-24).
 *
 * After a wallet's first sync the bridge rescans. BRPeerManagerRescan goes back to the birth checkpoint only if the
 * manager still holds that block. Pruned, as it is once a wallet has scanned to the tip, nothing is fetched, the core
 * starts no sync, and no syncStopped follows. The user's rescan (NativeBridge.rescan) never sets the flag, but it
 * makes the core forget a sync in progress, so it can take away the end the flag waits for.
 *
 * #includes the REAL BRPeer.c, BRPeerManager.c and jni_peer.c, over the <jni.h> stand-in of
 * callback_handler_swap_kat; nothing is mirrored. The bridge's own callbacks are registered with the manager, and the
 * end of a sync is the core's own _postSyncDone. One peer with no socket; nothing is dialled.
 *
 * One scenario per run (argv[1]); run.sh says which arm must be red on which. */
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup
#include "BRPeerManager.c"
/* What another thread does between the bridge's look at the manager and the core's rescan. */
static void (*g_beforeRescan)(void);
static void hookedRescan(BRPeerManager *m) { if (g_beforeRescan) g_beforeRescan(); (BRPeerManagerRescan)(m); }
#define BRPeerManagerRescan(m) hookedRescan(m)
#include "jni_peer.c"

#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"

int __android_log_print(int prio, const char *tag, const char *fmt, ...) { (void)prio; (void)tag; (void)fmt; return 0; }
int dgb_register_natives(JNIEnv *e) { (void)e; return 0; }   /* jni_registry.c is not compiled here */

static int g_failures;
static void check(int ok, const char *what)
{
    printf("   %s: %s\n", ok ? "PASS" : "FAIL", what);
    if (! ok) g_failures++;
}

/* ---- the env: one handler, upcalls counted by method ---------------------------------------------- */

#define M_COMPLETE ((jmethodID)1)
#define M_PROGRESS ((jmethodID)2)
static int g_completes;
static jobject h_NewLocalRef(JNIEnv *e, jobject o) { (void)e; return o; }
static void h_DeleteLocalRef(JNIEnv *e, jobject o) { (void)e; (void)o; }
static void h_CallVoidMethod(JNIEnv *e, jobject o, jmethodID m, ...) { (void)e; (void)o; if (m == M_COMPLETE) g_completes++; }
static const struct JNINativeInterface g_table = {
    .NewLocalRef = h_NewLocalRef, .DeleteLocalRef = h_DeleteLocalRef, .CallVoidMethod = h_CallVoidMethod,
};
static JNIEnv g_envValue = &g_table;
static jint h_GetEnv(JavaVM *vm, void **out, jint version) { (void)vm; (void)version; *out = &g_envValue; return JNI_OK; }
static const struct JNIInvokeInterface g_invoke = { .GetEnv = h_GetEnv };
static JavaVM g_vmValue = &g_invoke;

/* ---- the fixture ---------------------------------------------------------------------------------- */

static BRPeer *g_peer;
static uint32_t g_top;

enum { PRUNED = 0, HELD = 1 };

/* A manager with headers 50 above its birth checkpoint and one connected peer at the same height. */
static void fixture(int checkpoint, int connected)
{
    uint8_t seed[64];
    BRBIP39DeriveKey(seed, "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", NULL);
    g_jvm = &g_vmValue;
    g_cb.handler = (jobject)&g_vmValue;
    g_cb.onSyncComplete = M_COMPLETE;
    g_cb.onSyncProgress = M_PROGRESS;

    g_wallet = BRWalletNew(NULL, 0, BRBIP32MasterPubKeyBIP84(seed, sizeof(seed)));
    BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, g_wallet, (uint32_t)time(NULL), NULL, 0, NULL, 0);
    BRMerkleBlock *birth = m->lastBlock, *top = BRMerkleBlockNew();
    top->height = birth->height + 50; top->blockHash.u8[0] = 0x77; top->prevBlock = birth->blockHash;
    top->timestamp = (uint32_t)time(NULL) - 60;
    BRSetAdd(m->blocks, top);
    if (checkpoint == PRUNED) BRSetRemove(m->blocks, birth);   /* still in m->checkpoints, which owns it */
    m->lastBlock = top;
    m->estimatedHeight = g_top = top->height;
    m->maxConnectCount = 0;                                    /* the fixture dials nobody */
    m->isConnected = connected;

    g_peer = BRPeerNew(BRMainNetParams.magicNumber);
    g_peer->address.u16[5] = 0xffff; g_peer->address.u8[15] = 9; g_peer->port = 12024;
    ((BRPeerContext *)g_peer)->status = BRPeerStatusConnected;
    ((BRPeerContext *)g_peer)->gotVerack = ((BRPeerContext *)g_peer)->sentVerack = 1;
    ((BRPeerContext *)g_peer)->lastblock = g_top;
    array_add(m->connectedPeers, g_peer);
    array_add(m->peers, *g_peer);
    if (connected) m->downloadPeer = g_peer;

    BRPeerManagerSetCallbacks(m, NULL, bridge_syncStarted, bridge_syncStopped, NULL, NULL, NULL, NULL, NULL);
    g_peerManager = m;
}

static int inProgress(void) { return g_peerManager->syncStartHeight > 0; }

/* The sync in progress reaches the tip and the peer answers the core's last probe. */
static void coreFinishesSync(void)
{
    BRMerkleBlock *b, *all[256];
    size_t n = BRSetAll(g_peerManager->blocks, (void **)all, 256);
    for (size_t i = 0; i < n; i++) { b = all[i]; if (b->height == g_top) g_peerManager->lastBlock = b; }
    BRPeerCallbackInfo *info = calloc(1, sizeof(*info));
    info->peer = g_peer; info->manager = g_peerManager;
    _postSyncDone(info, 1);
}

/* Each verdict is the invariant, so an arm that clears too much fails it as surely as one that clears too little. */
static void checkFlag(const char *what)
{
    check(g_isRescanning == inProgress(), what);
}
static int sendsAccepted(void) { return NativeBridge_setSendHistoryComplete(&g_envValue, NULL) == JNI_TRUE; }

/* ---- the bridge's rescan after the first sync ----------------------------------------------------- */

static void firstSyncEnds(void) { bridge_syncStopped(NULL, 0); }

static void first_nothing_to_fetch(void)
{
    fixture(PRUNED, 1);
    firstSyncEnds();
    if (inProgress() || g_peerManager->lastBlock->height != g_top) { printf("FIXTURE: the rescan fetched\n"); exit(2); }
    checkFlag("the flag is off: no sync is in progress");
    check(sendsAccepted(), "history complete is accepted");
}

static void first_not_connected(void)
{
    fixture(PRUNED, 0);
    firstSyncEnds();
    if (inProgress()) { printf("FIXTURE: a sync started with no download peer\n"); exit(2); }
    checkFlag("the flag is off: no sync is in progress");
    check(sendsAccepted(), "history complete is accepted");
}

static void first_fetches(void)
{
    fixture(HELD, 1);
    firstSyncEnds();
    if (! inProgress() || g_peerManager->lastBlock->height >= g_top) { printf("FIXTURE: the rescan fetched nothing\n"); exit(2); }
    checkFlag("the flag is on while the rescan fetches");
    check(! sendsAccepted(), "history complete is REFUSED while the rescan fetches");
    check(g_completes == 0, "Kotlin is not told the sync is complete yet");
    coreFinishesSync();
    checkFlag("the flag goes off when the rescan ends");
    check(g_completes == 1, "Kotlin is told once");
    check(sendsAccepted(), "history complete is accepted after it");
}

/* ---- the user's rescan ---------------------------------------------------------------------------- */

/* The bridge's rescan is in progress, its headers back at the top: only the last probe is unanswered. */
static void bridgeRescanInProgress(int checkpoint, int connected)
{
    fixture(checkpoint, connected);
    g_initialSyncDone = 1;
    g_isRescanning = 1;
    g_peerManager->syncStartHeight = g_top - 49;
}

static void user_cancels_the_rescan(void)
{
    bridgeRescanInProgress(PRUNED, 1);
    NativeBridge_rescan(&g_envValue, NULL);
    if (inProgress()) { printf("FIXTURE: the user's rescan fetched\n"); exit(2); }
    checkFlag("the flag is off: the user's rescan ended the sync it waited for");
    check(sendsAccepted(), "history complete is accepted");
}

static void user_fetches(void)
{
    bridgeRescanInProgress(HELD, 1);
    NativeBridge_rescan(&g_envValue, NULL);
    if (! inProgress() || g_peerManager->lastBlock->height >= g_top) { printf("FIXTURE: the user's rescan fetched nothing\n"); exit(2); }
    checkFlag("the flag stays on while the rescan fetches");
    check(! sendsAccepted(), "history complete is REFUSED while the rescan fetches");
    coreFinishesSync();
    checkFlag("the flag goes off when it ends");
}

static void user_not_connected(void)
{
    bridgeRescanInProgress(PRUNED, 0);
    NativeBridge_rescan(&g_envValue, NULL);
    if (! inProgress()) { printf("FIXTURE: the core's rescan touched a manager that is not connected\n"); exit(2); }
    checkFlag("the flag stays on: the sync in progress was not touched");
    check(! sendsAccepted(), "history complete is REFUSED until it ends");
    coreFinishesSync();
    checkFlag("the flag goes off when it ends");
}

static void managerConnects(void) { g_peerManager->isConnected = 1; g_peerManager->downloadPeer = g_peer; }

static void user_connects_meanwhile(void)
{
    bridgeRescanInProgress(PRUNED, 0);
    g_beforeRescan = managerConnects;
    NativeBridge_rescan(&g_envValue, NULL);
    if (inProgress()) { printf("FIXTURE: the rescan did not cancel the sync in progress\n"); exit(2); }
    checkFlag("the flag goes off: the manager had connected, and the rescan took the sync's end away");
    check(sendsAccepted(), "history complete is accepted");
}

static void user_alone(void)
{
    fixture(HELD, 1);
    g_initialSyncDone = 1;
    NativeBridge_rescan(&g_envValue, NULL);
    check(g_isRescanning == 0, "the user's rescan does not set the bridge's flag");
    check(g_peerManager->lastBlock->height < g_top, "...and its tip is below the peers', which SyncTip refuses");
}

static const struct { const char *name; void (*run)(void); } SCENARIOS[] = {
    { "first-nothing-to-fetch", first_nothing_to_fetch },
    { "first-not-connected", first_not_connected },
    { "first-fetches", first_fetches },
    { "user-cancels-the-rescan", user_cancels_the_rescan },
    { "user-fetches", user_fetches },
    { "user-not-connected", user_not_connected },
    { "user-connects-meanwhile", user_connects_meanwhile },
    { "user-alone", user_alone },
};

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    for (size_t i = 0; argc == 2 && i < sizeof(SCENARIOS)/sizeof(*SCENARIOS); i++) {
        if (strcmp(argv[1], SCENARIOS[i].name) != 0) continue;
        printf("SCENARIO %s\n", argv[1]);
        SCENARIOS[i].run();
        if (g_failures) printf("%d FAILED\n", g_failures);
        else printf("ALL PASS\n");
        return g_failures ? 1 : 0;
    }
    printf("usage: %s <scenario>\n", argv[0]);
    return 2;
}
