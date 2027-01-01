/*
 * jni_peer.c
 *
 * JNI bridge for peer/sync operations: start/stop sync, progress,
 * peer count, block heights, and callback handler registration.
 *
 * All JNI function names match app.aroundtheblock.wallet.core.bridge.NativeBridge.
 */

#include <stdatomic.h>
#include <stddef.h>
#include "jni_bridge.h"
#include "BRCompactFilterChain.h"
#include "BRNetwork.h"
#include "saved_blocks_deserialize.h"
#include "saved_peers_deserialize.h"
#include "bridge_status_stale.h"
#include "BRPeerPenalty.h"
#include "dandelion_state.h"
#include "checkpoint_time.h"
#include "rescan_pin_policy.h"
#include "bridge_pin_state.h"

static void _applyDandelionState(void);   /* defined with the Dandelion JNI setters */

/* Forward decl — defined in the BIP 158 bridge section; called from startSync. */
static void _applyPendingBip158State(void);

/* ---------- Lock-free status mirrors (design: lockfree-status-reads) ----------
 *
 * BRPeerManager already exposes every status scalar via its OWN lock-free
 * atomic mirrors (BRPeerManagerPeerCount / LastBlockHeight / EstimatedBlock-
 * Height / CFChainTipHeight / GetSyncMode are pure atomic_loads — no
 * manager->lock). The JNI layer used to wrap each of those in PEER_GUARD
 * (g_peerManagerMutex — a DIFFERENT lock held across startSync/BRPeerManagerFree),
 * so a status poll serialized behind teardown/rebuild → Dispatchers.Default
 * starvation + PIN-screen ANR.
 *
 * These bridge-level _Atomic mirrors are refreshed from the manager's accessors
 * at every already-safe site (peer-thread callbacks + PEER_GUARD-holding mutator
 * tails), so a UI/watchdog status read becomes a pure atomic_load: NO PEER_GUARD,
 * NO g_peerManager deref. Not dereferencing the freeable pointer is exactly what
 * lets the guard drop — it simultaneously removes the UAF window the guard
 * existed to close. All relaxed: these are independent scalar samples, not a
 * lock-ordered snapshot; the staleness stamp (below) is the only cross-field
 * invariant a consumer relies on. */
static _Atomic int      g_mirrorPeerCount;            /* connecting or handshaken: recovery decisions */
static _Atomic int      g_mirrorHandshakedPeerCount;  /* handshaken only: the count a screen shows */
static _Atomic uint32_t g_mirrorLastHeight;
static _Atomic uint32_t g_mirrorEstimatedHeight;
static _Atomic uint32_t g_mirrorCFTip;
static _Atomic int      g_mirrorSyncMode;
/* --- pkg 5.2: filter-header corroboration, observe-only readouts --- */
static _Atomic uint32_t g_mirrorCFCorroboratedThrough;
static _Atomic uint32_t g_mirrorCFCheckptDisagreeCount;
static _Atomic int64_t  g_mirrorLastRefreshMonotonicMs;  /* CLOCK_MONOTONIC ms; 0 = never */

/* Monotonic milliseconds — immune to wall-clock jumps, the correct base for an
 * age/staleness comparison. */
static int64_t _nowMonotonicMs(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + (int64_t)ts.tv_nsec / 1000000;
}

/* Copy g_peerManager's OWN lock-free atomic accessors into the bridge mirrors
 * and stamp the monotonic ms.
 *
 * SAFE to call ONLY from: (a) a BRPeerManager callback (runs on a live manager's
 * peer thread — BRPeerManagerFree defers to the last such thread, so the manager
 * can't be freed underneath it), or (b) the tail of a PEER_GUARD-holding JNI call. NEVER
 * from an unguarded, non-callback context. Reads the global with a null-check
 * exactly as the existing callbacks already do (bridge_syncStarted/txStatusUpdate
 * read g_peerManager unguarded on peer threads) — never dereferences a freed
 * pointer, because in both callers the global does not point at a manager being
 * freed. The timestamp is stamped unconditionally (even at m==NULL) so the idle
 * heartbeat keepAlivePeers keeps the "fresh" signal alive whether or not a
 * manager currently exists. */
/* The manager's tip as its lock-free cache has it, corrected after a rescan. BRPeerManagerRescan moves the tip
 * back but leaves the cache at the old one until a peer next connects or relays a block; with no peer that is never.
 * Read as it is, the wallet looked synced to every reader of getLastBlockHeight (SyncTip, the sync screen, the
 * watchdogs) while its tip was far below. g_tipStale: the cached value a rescan left behind, 0 for none. While the
 * cache still reads that, the answer is the wallet's verified mark, which the rescan lowered and every header the
 * manager takes raises (no higher than g_tipStale), so the headers' return to exactly that height reads right too;
 * g_tipReal stands in with no wallet. Any other cached value is news, and ends it. */
static _Atomic uint32_t g_tipStale, g_tipReal;

static uint32_t _managerTip(BRPeerManager *m) {
    uint32_t h = BRPeerManagerLastBlockHeight(m), stale = atomic_load_explicit(&g_tipStale, memory_order_acquire);
    if (stale && h == stale) {
        /* A peer thread holds no wallet guard: the wallet is read only under a read lock tried without waiting,
         * which a create or restore holds for writing while it frees and swaps g_wallet. Not had: the tip the rescan
         * went back to, until the next refresh. */
        uint32_t mark = atomic_load_explicit(&g_tipReal, memory_order_relaxed);
        if (WALLET_TRY_READ()) {
            if (g_wallet) mark = BRWalletVerifiedMark(g_wallet);
            pthread_rwlock_unlock(&g_walletRwLock);
        }
        return mark < stale ? mark : stale;
    }
    if (stale) atomic_store_explicit(&g_tipStale, 0, memory_order_relaxed);
    return h;
}

static int _managerConnected(BRPeerManager *m) { return BRPeerManagerConnectStatus(m) == BRPeerStatusConnected; }

/* Counts the core's syncStarted callbacks (bridge_syncStarted). */
static _Atomic uint32_t g_syncStarts;

/* BRPeerManagerRescan, and the tip it moved to. Takes the manager lock (as the rescan does): never under it.
 * Returns 1 when the rescan started a sync, which the core reports inside BRPeerManagerRescan. After a 0 no stop of
 * this rescan is still to come. (A sync can start later, when the closed download peer is replaced, or be another
 * thread's: until its headers are near the peers' height SyncTip.atTip() is false whatever this flag says.) The usual
 * 0 is a wallet at the tip whose birth checkpoint was pruned: the tip stays where it is, nothing to fetch. */
static int _rescanAndNoteTip(BRPeerManager *m) {
    uint32_t startsBefore = atomic_load(&g_syncStarts);
    BRPeerManagerRescan(m);
    int started = atomic_load(&g_syncStarts) != startsBefore;
    uint32_t real = BRPeerManagerLastBlockInfo(m, NULL), cached = BRPeerManagerLastBlockHeight(m);
    if (real < cached) {
        atomic_store_explicit(&g_tipReal, real, memory_order_relaxed);
        atomic_store_explicit(&g_tipStale, cached, memory_order_release);
    }
    return started;
}

static void _refreshBridgeStatusMirror(void) {
    BRPeerManager *m = g_peerManager;
    if (m) {
        atomic_store_explicit(&g_mirrorPeerCount,       (int)BRPeerManagerPeerCount(m),           memory_order_relaxed);
        atomic_store_explicit(&g_mirrorHandshakedPeerCount, (int)BRPeerManagerHandshakedPeerCount(m), memory_order_relaxed);
        atomic_store_explicit(&g_mirrorLastHeight,      _managerTip(m),          memory_order_relaxed);
        atomic_store_explicit(&g_mirrorEstimatedHeight, BRPeerManagerEstimatedBlockHeight(m),     memory_order_relaxed);
        atomic_store_explicit(&g_mirrorCFTip,           BRPeerManagerCFChainTipHeight(m),         memory_order_relaxed);
        atomic_store_explicit(&g_mirrorSyncMode,        (int)BRPeerManagerGetSyncMode(m),         memory_order_relaxed);
        atomic_store_explicit(&g_mirrorCFCorroboratedThrough,  BRPeerManagerCFCorroboratedThrough(m),  memory_order_relaxed);
        atomic_store_explicit(&g_mirrorCFCheckptDisagreeCount, BRPeerManagerCFCheckptDisagreeCount(m), memory_order_relaxed);
    }
    atomic_store_explicit(&g_mirrorLastRefreshMonotonicMs, _nowMonotonicMs(), memory_order_relaxed);
}

/* ---------- setSocksProxy / clearSocksProxy ---------- */

void JNICALL
NativeBridge_setSocksProxy(
    JNIEnv *env, jobject thiz, jstring host, jint port)
{
    (void)thiz;
    const char *hostStr = (*env)->GetStringUTFChars(env, host, NULL);
    if (hostStr == NULL) return;

    BRPeerSetSocksProxy(hostStr, (int)port);

    (*env)->ReleaseStringUTFChars(env, host, hostStr);
    LOGI("setSocksProxy: proxy configured (port=%d)", (int)port);
}

void JNICALL
NativeBridge_clearSocksProxy(
    JNIEnv *env, jobject thiz)
{
    (void)env;
    (void)thiz;
    BRPeerClearSocksProxy();
    LOGI("clearSocksProxy: proxy cleared");
}

/* While required, peers are reached through the SOCKS proxy or not at all (BRPeerSetTorRequired). */
void JNICALL
NativeBridge_setTorRequired(
    JNIEnv *env, jobject thiz, jboolean required)
{
    (void)env;
    (void)thiz;
    BRPeerSetTorRequired(required ? 1 : 0);
    LOGI("setTorRequired: %d", required ? 1 : 0);
}

/* ---------- BRPeerManager callback bridges ---------- */

static int g_initialSyncDone = 0;
static int g_isRescanning = 0;


/* The pin, remembered at the bridge level so it survives peer-manager recreation (mirrors the
 * _applyPendingBip158State defer-and-apply pattern): the address and port (port 0 is "no pin"), whether it is
 * exclusive (startSync then suppresses the mainnet canon / testnet26 priority-peer prepend and injectPeerByIp drops
 * every other peer, so the wallet dials ONLY the own node), and who set it (ownNode: 1 for setOwnNodePinnedPeer, 0
 * for setPinnedPeer, the tip-stall and BIP158 watchdogs' pick from the seeder's pool). `only` is "Only my node",
 * said on its own (setOwnNodeOnly): it holds with no pin too, and then nobody is dialled. setPinnedPeer stores the pin
 * UNCONDITIONALLY, even when g_peerManager==NULL (cold start) or is about to be freed (immediate-apply
 * forceReconnect), and startSync re-applies it after every manager creation.
 *
 * Read and written only through bridge_pin_state.h, under g_pinMutex: the release before the first-sync rescan runs
 * in bridge_syncStopped without PEER_GUARD. g_pinMutex is a leaf: held, it takes only manager->lock (inside
 * _applyPinToManager), and no path takes it while holding manager->lock. The header has the whole lock order. */
static BridgePin g_pin = { .addr = { .u64 = {0, 0} }, .port = 0, .exclusive = 0, .ownNode = 0, .only = 0 };
static pthread_mutex_t g_pinMutex = PTHREAD_MUTEX_INITIALIZER;

/* BridgePinApply for the live manager (ctx), under g_pinMutex. */
static void _applyPinToManager(void *ctx, const BridgePin *pin) {
    BRPeerManager *manager = (BRPeerManager *)ctx;
    if (! manager) return;
    if (pin->port != 0) BRPeerManagerSetPinnedPeer(manager, pin->addr, pin->port, pin->exclusive);
    else BRPeerManagerClearPinnedPeer(manager);
    BRPeerManagerSetPinnedOnly(manager, pin->only);   /* after the pin: turning it on hangs up on every other peer */
}

/* Before a rescan: release the pin unless it is the own node's (rescan_pin_policy.h), deciding and clearing under
 * g_pinMutex, so a setOwnNodePinnedPeer cannot land between the two. Since core #118 a rescan keeps a pinned download
 * peer, and the core cannot tell the own node from a watchdog's stranger. bridge_syncStopped calls this from a core
 * callback without PEER_GUARD (it reads g_peerManager there as it already does); NativeBridge_rescan under it. Neither
 * holds manager->lock (BRPeerManagerRescan takes it next). */
static void _clearWatchdogPinBeforeRescan(void) {
    if (! g_peerManager) return;
    if (bridge_pin_release_for_rescan(&g_pinMutex, &g_pin, _applyPinToManager, g_peerManager))
        LOGI("rescan: released the watchdog's pinned peer (not the own node) so a new download peer is chosen");
}

/* ---------- The callback handler (JNI-CB-HANDLER) ----------
 *
 * INVARIANT: a native callback never calls into a handler reference that setCallbackHandler has
 * deleted, and never calls with no handler.
 *
 * The callbacks below run on peer threads, which outlive a stopSync (its wait is bounded) and so
 * can still be running when the next SyncService registers its handler. The registered handler is
 * therefore never read in place:
 *
 *   - g_cb (the handler's global reference and the NativeCallback method IDs resolved from that
 *     handler's class) is file-static and guarded by g_cbLock. Nothing outside cb_acquire and
 *     cb_install reads or writes it.
 *   - A callback takes, under g_cbLock, a LOCAL reference of its own to the handler and a copy of
 *     the method IDs (cb_acquire), makes every upcall through that local reference (CB_OBJ), and
 *     deletes it when done (cb_release). The local reference keeps the handler object alive for
 *     the callback whatever setCallbackHandler does meanwhile.
 *   - setCallbackHandler builds the new record first, swaps it in under g_cbLock, and deletes the
 *     old global reference only after the swap and outside the lock (cb_install): once it is
 *     deleted no thread can still find it.
 *   - g_cbLock is a leaf lock: held only across NewLocalRef or the pointer swap, never across an
 *     upcall into Kotlin, DeleteGlobalRef, PEER_GUARD or a core call. A callback that started on
 *     the old handler finishes on it; Kotlin's own stand-down covers a late call.
 *   - No handler (never registered, cleared, or no local reference to be had): the callback is
 *     dropped.
 *
 * All method IDs are resolved in setCallbackHandler, with the handler they belong to, so a
 * callback never looks a method up and never pairs one handler with another's IDs. A handler
 * whose class lacks any of them is refused whole (CB_METHODS, below): a registered record has
 * every method ID.
 *
 * CALLBACK_HANDLER_UNFIXED is a host-KAT comparison arm (callback_handler_swap_kat): the handler
 * record without the lock and the local reference. No app build defines it
 * (seam_macros_unbuilt_kat). */
typedef struct {
    jobject   handler;   /* in g_cb: the global reference; in a callback: that thread's local one */
    jmethodID onSyncProgress;
    jmethodID onSyncComplete;
    jmethodID onSyncFailed;
    jmethodID onBalanceChanged;
    jmethodID onSaveBlocks;
    jmethodID onSavePeers;
    jmethodID onSaveFilterHeaders;
    jmethodID onSaveCfLedger;
} BridgeCallback;

/* Every NativeCallback method a callback calls. setCallbackHandler resolves them all, in this
 * order, against the handler's class. */
static const struct { const char *name; const char *sig; size_t at; } CB_METHODS[] = {
    { "onSyncProgress",      "(FJ)V",                   offsetof(BridgeCallback, onSyncProgress) },
    { "onSyncComplete",      "()V",                     offsetof(BridgeCallback, onSyncComplete) },
    { "onSyncFailed",        "(ILjava/lang/String;)V",  offsetof(BridgeCallback, onSyncFailed) },
    { "onBalanceChanged",    "(J)V",                    offsetof(BridgeCallback, onBalanceChanged) },
    { "onSaveBlocks",        "([BI)V",                  offsetof(BridgeCallback, onSaveBlocks) },
    { "onSavePeers",         "([BI)V",                  offsetof(BridgeCallback, onSavePeers) },
    { "onSaveFilterHeaders", "([B)V",                   offsetof(BridgeCallback, onSaveFilterHeaders) },
    { "onSaveCfLedger",      "([B)V",                   offsetof(BridgeCallback, onSaveCfLedger) },
};

static pthread_mutex_t g_cbLock = PTHREAD_MUTEX_INITIALIZER;
static BridgeCallback  g_cb;   /* guarded by g_cbLock */

#ifdef CALLBACK_HANDLER_UNFIXED
#define CB_OBJ(cb) (g_cb.handler)
static int cb_acquire(JNIEnv *env, BridgeCallback *cb) {
    *cb = g_cb;
    return env && g_cb.handler;
}
static void cb_release(JNIEnv *env, BridgeCallback *cb) {
    (void)env;
    (void)cb;
}
static void cb_install(JNIEnv *env, const BridgeCallback *next) {
    if (g_cb.handler) {
        (*env)->DeleteGlobalRef(env, g_cb.handler);
        g_cb.handler = NULL;
    }
    g_cb = *next;
}
#else
/* The handler a callback makes its upcalls on: its own local reference. */
#define CB_OBJ(cb) ((cb).handler)

/* 1 with *cb holding a local reference to the registered handler and its method IDs; 0, with
 * nothing to release, when there is no env or no handler. Pair every 1 with cb_release. */
static int cb_acquire(JNIEnv *env, BridgeCallback *cb) {
    memset(cb, 0, sizeof(*cb));
    if (!env) return 0;
    pthread_mutex_lock(&g_cbLock);
    if (g_cb.handler) {
        *cb = g_cb;
        cb->handler = (*env)->NewLocalRef(env, g_cb.handler);
    }
    pthread_mutex_unlock(&g_cbLock);
    return cb->handler != NULL;
}

static void cb_release(JNIEnv *env, BridgeCallback *cb) {
    if (cb->handler) {
        (*env)->DeleteLocalRef(env, cb->handler);
        cb->handler = NULL;
    }
}

/* Make *next (its handler a global reference this call now owns, or NULL) the registered record.
 * The old global reference is deleted after the swap, outside the lock. */
static void cb_install(JNIEnv *env, const BridgeCallback *next) {
    pthread_mutex_lock(&g_cbLock);
    jobject old = g_cb.handler;
    g_cb = *next;
    pthread_mutex_unlock(&g_cbLock);
    if (old) (*env)->DeleteGlobalRef(env, old);
}
#endif

static void bridge_syncStarted(void *info) {
    (void)info;
    atomic_fetch_add(&g_syncStarts, 1);   /* before any early return: _rescanAndNoteTip reads it */
    LOGD("bridge_syncStarted (rescanning=%d)", g_isRescanning);

    JNIEnv *env = jni_get_env();
    BridgeCallback cb;
    if (!cb_acquire(env, &cb)) return;
    if (!cb.onSyncProgress) { cb_release(env, &cb); return; }

    jlong height = g_peerManager ? (jlong)_managerTip(g_peerManager) : 0;

    if (g_isRescanning) {
        /* Signal Kotlin that a rescan is in progress — use progress=-1 as marker */
        (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSyncProgress, (jfloat)-1.0f, height);
    } else {
        (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSyncProgress, (jfloat)0.0f, height);
    }
    cb_release(env, &cb);

    _refreshBridgeStatusMirror();
}

static void bridge_syncStopped(void *info, int error) {
    (void)info;
    JNIEnv *env = jni_get_env();
    BridgeCallback cb;
    if (!cb_acquire(env, &cb)) return;

    if (error) {
        LOGW("bridge_syncStopped: error=%d (%s)", error, strerror(error));
        /* A sync that stopped with an error is NOT rescanning. If g_isRescanning
         * was latched (a rescan was interrupted mid-flight by peers dropping),
         * leaving it set would deadlock recovery: startSync's manager-recreate is
         * gated on !g_isRescanning, so the keepalive's forceReconnect could never
         * dig the wallet out of a 0-peer wedge — only a force-stop would. Clear it
         * here so an interrupted rescan doesn't strand the flag. */
        g_isRescanning = 0;
        /* Report failure to UI — do NOT auto-reconnect here.
         * Immediate reconnect on "Network is unreachable" creates a tight
         * infinite loop that burns CPU and keeps resetting the UI to 0%.
         * The Kotlin SyncService handles reconnection via its peer-count
         * polling loop (every 30s) which will call startSync if needed. */
        if (cb.onSyncFailed) {
            jstring msg = (*env)->NewStringUTF(env, strerror(error));
            (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSyncFailed, (jint)error, msg);
            (*env)->DeleteLocalRef(env, msg);
        }
    } else {
        LOGD("bridge_syncStopped: sync complete");

        /* After FIRST successful sync, trigger a rescan to catch any
         * transactions that were in blocks downloaded during the initial
         * header-only fast sync. The bloom filter wasn't active during
         * that phase, so matching transactions were missed. */
        if (!g_initialSyncDone && g_peerManager) {
            g_initialSyncDone = 1;
            g_isRescanning = 1;
            LOGI("bridge_syncStopped: first sync done, triggering rescan for missed transactions");

            /* Rescan re-downloads blocks with the bloom filter active to find
             * transactions matching wallet addresses. The priority peers are
             * already in the peer list (startSync prepends them).
             * Don't use SetFixedPeer — it disconnects everything and clears
             * the peer array, causing reconnection failures. */
            _clearWatchdogPinBeforeRescan();   /* the rescan keeps only the own node's pin */
            if (!_rescanAndNoteTip(g_peerManager)) {
                /* No sync started, so no syncStopped will come to clear the flag. Left on, SyncTip.atTip() stays
                 * false and the send gate refuses every send until a restart or the loss of every peer. */
                g_isRescanning = 0;
                LOGI("bridge_syncStopped: the rescan had nothing to fetch");
            }
            /* Don't fire onSyncComplete yet — wait for rescan to finish (with nothing to fetch, SyncService's poll
             * loop marks the wallet synced at the tip) */
        } else {
            g_isRescanning = 0;
            if (cb.onSyncComplete) {
                (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSyncComplete);
            }
        }
    }
    cb_release(env, &cb);

    _refreshBridgeStatusMirror();
}

static void bridge_txStatusUpdate(void *info) {
    (void)info;
    LOGD("bridge_txStatusUpdate");
    JNIEnv *env = jni_get_env();
    BridgeCallback cb;
    if (!cb_acquire(env, &cb)) return;
    if (!g_wallet) { cb_release(env, &cb); return; }

    /* Report balance change */
    if (cb.onBalanceChanged) {
        jlong balance = (jlong)BRWalletBalance(g_wallet);
        (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onBalanceChanged, balance);
    }

    /* Report sync progress — suppress during rescan and at 1.0.
     * onSyncComplete (via bridge_syncStopped) is the proper "done" signal. */
    if (cb.onSyncProgress && g_peerManager && !g_isRescanning) {
        double progress = BRPeerManagerSyncProgress(g_peerManager, 0);
        if (progress < 1.0) {
            jlong height = (jlong)_managerTip(g_peerManager);
            (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSyncProgress,
                                   (jfloat)progress, height);
        }
    }
    cb_release(env, &cb);

    _refreshBridgeStatusMirror();
}

/* ── Block & Peer Persistence ────────────────────────────────────────────
 * Serialize blocks/peers to byte arrays and pass to Kotlin via JNI callback.
 * Kotlin side persists to SharedPreferences as hex-encoded blobs.
 * On restart, Kotlin passes the blobs back to startSync which deserializes
 * and feeds them to BRPeerManagerNew.
 */

// The core (BRPeerManager _serializeSavedBlocks) now serializes the blocks to
// `bytes` WHILE HOLDING manager->lock and hands us the immutable buffer — NOT
// live BRMerkleBlock pointers. That closes the lock-release-then-use UAF: this
// slow JNI upcall can no longer race a concurrent reorg freeing a block
// mid-serialize (it used to serialize the live pointers here, after the unlock).
// Wire format is unchanged (Kotlin onSaveBlocks parses it):
//   [u32 count][ per block: u32 serLen, u32 height, serLen bytes ].
static void bridge_saveBlocks(void *info, int replace, const uint8_t *bytes,
                               size_t len, uint64_t *memIntegrityCheck) {
    (void)info;
    (void)memIntegrityCheck;

    if (len == 0 || !bytes) return;

    JNIEnv *env = jni_get_env();
    BridgeCallback cb;
    if (!cb_acquire(env, &cb)) {
        LOGD("bridge_saveBlocks: %zu bytes (no JNI env or handler, skipping persist)", len);
        return;
    }
    if (!cb.onSaveBlocks) {
        LOGW("bridge_saveBlocks: onSaveBlocks method not found");
        cb_release(env, &cb);
        return;
    }

    /* Hand the already-serialized bytes to Kotlin. */
    jbyteArray jbuf = (*env)->NewByteArray(env, (jsize)len);
    (*env)->SetByteArrayRegion(env, jbuf, 0, (jsize)len, (jbyte *)bytes);
    (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSaveBlocks, jbuf, (jint)replace);
    (*env)->DeleteLocalRef(env, jbuf);
    cb_release(env, &cb);

    LOGD("bridge_saveBlocks: %zu bytes, replace=%d", len, replace);

    _refreshBridgeStatusMirror();
}

static void bridge_savePeers(void *info, int replace, const BRPeer peers[], size_t peersCount) {
    (void)info;

    if (peersCount == 0 || !peers) return;

    JNIEnv *env = jni_get_env();
    BridgeCallback cb;
    if (!cb_acquire(env, &cb)) {
        LOGD("bridge_savePeers: %zu peers (no JNI env or handler, skipping persist)", peersCount);
        return;
    }
    if (!cb.onSavePeers) {
        LOGW("bridge_savePeers: onSavePeers method not found");
        cb_release(env, &cb);
        return;
    }

    /* Serialize peers: [4 bytes count] + [per peer: 16 bytes addr + 2 bytes port + 8 bytes timestamp + 8 bytes services] */
    size_t peerSize = 16 + 2 + 8 + 8; /* 34 bytes per peer */
    size_t totalSize = 4 + peersCount * peerSize;
    uint8_t *buf = malloc(totalSize);
    if (!buf) { cb_release(env, &cb); return; }

    size_t pos = 0;
    UInt32SetLE(&buf[pos], (uint32_t)peersCount); pos += 4;

    for (size_t i = 0; i < peersCount; i++) {
        memcpy(&buf[pos], &peers[i].address, 16); pos += 16;
        UInt16SetLE(&buf[pos], peers[i].port); pos += 2;
        UInt64SetLE(&buf[pos], peers[i].timestamp); pos += 8;
        UInt64SetLE(&buf[pos], peers[i].services); pos += 8;
    }

    jbyteArray jbuf = (*env)->NewByteArray(env, (jsize)pos);
    (*env)->SetByteArrayRegion(env, jbuf, 0, (jsize)pos, (jbyte *)buf);
    (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSavePeers, jbuf, (jint)replace);
    (*env)->DeleteLocalRef(env, jbuf);
    cb_release(env, &cb);
    free(buf);

    LOGD("bridge_savePeers: serialized %zu peers (%zu bytes, replace=%d)", peersCount, pos, replace);
}

static int bridge_networkIsReachable(void *info) {
    (void)info;
    /* For now, always return reachable. Task 11 (SPV service) will
       integrate with Android ConnectivityManager. */
    return 1;
}

static void bridge_threadCleanup(void *info) {
    (void)info;
    if (g_jvm) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

/* ── Saved blocks/peers globals (populated by loadSavedBlocks/loadSavedPeers) ── */

/* Blocks deserialized from persistent storage, owned by the BRIDGE only until startSync hands
 * them to BRPeerManagerNewEx — which adopts them and frees them as it prunes. After that handover
 * this pointer is NULLed (see startSync) so nothing here can dereference core-owned memory. */
static BRMerkleBlock **g_savedBlocks = NULL;
static size_t g_savedBlocksCount = 0;

/* Highest height among the loaded blocks, captured while the bridge still owns them. A VALUE, so
 * it stays readable after ownership transfers — unlike the pointer walk it replaced. */
static uint32_t g_savedBlocksTipHeight = 0;
/* Gate for the peer-manager creation in startSync. Multiple callers race
 * startSync on app open (onResume, the active-screen wake, the keepalive); the
 * first to win used to create the manager BEFORE SyncService finished
 * loadSavedBlocks, so it built with zero saved blocks and floored the chain at
 * the birth checkpoint — a ~480k-block re-sync every launch. SyncService sets
 * this via markSavedBlocksLoadComplete() once the load step is done (even for
 * fresh wallets with no saved blocks), after which creation anchors at the
 * saved tip. */
static int g_savedBlocksLoadComplete = 0;
/* Penalty set restored from the previous session (see serializePeerPenalties). Kept at
 * bridge level, like the own-node pin and the BIP158 state, so EVERY (re)created manager
 * inherits it — a forceReconnect builds a fresh manager with an empty table otherwise. */
/* Mirrors PEER_PENALTY_MAX in BRPeerManager.c — the ring buffer's capacity. */
#define PEER_PENALTY_RESTORE_MAX 32

static uint8_t *g_savedPenalties = NULL;
static size_t   g_savedPenaltiesLen = 0;

static BRPeer *g_savedPeers = NULL;
static size_t g_savedPeersCount = 0;

/* ---------- Priority peer injection ---------- */

#include <netdb.h>
#include <arpa/inet.h>

/* An injected peer whose services are unknown (0: a legacy cached pool entry, or a
 * services_hex the core could not read) is tagged by the core's seeder rule,
 * BRSeederPeerServices (BRSeederPeers.h): full node + compact filters, never bloom-only, so it
 * still counts toward the filter-first pool. iOS adds seeder peers with the same function.
 * Until 2026-11 this file kept its own copy of the default (INJECT_DEFAULT_SERVICES). */
#include "BRSeederPeers.h"

/* testnet26 priority peers serve compact filters, not bloom — tag them
 * compact-filter-capable (no bloom) so filter-first selection dials them and
 * the relaxed testnet accept gate keeps them. */
#define TESTNET_PRIORITY_PEER_SERVICES (SERVICES_NODE_NETWORK | SERVICES_NODE_COMPACT_FILTERS)

/* testnet26 has no mainnet-shaped seeder infra (api.digiscope.me only knows
 * mainnet peers), so on testnet these two hardcoded public testnet26 nodes
 * stand in for the mainnet priority peers below — same mechanism, same
 * reliability guarantee (always in the pool even if DNS seeds are sparse).
 * testnet26 nodes serve BIP157/158 compact filters (NODE_COMPACT_FILTERS)
 * rather than bloom — bloom is deprecated/off by default on modern Core, so
 * the SPV core only keeps a testnet peer that serves compact filters (see the
 * relaxed accept gate in BRPeerManager.c). 95.111.238.51 is a verified
 * compact-filter testnet26 node; it is listed first. The other two are kept as connectivity
 * fallbacks. They are tagged compact-filter-capable so filter-first selection
 * dials them; the real service bits from each peer's version message govern
 * retention. */
#define TESTNET_PRIORITY_PEER_PORT  12033
static const char *TESTNET_PRIORITY_PEER_IPS[] = {
    "95.111.238.51",
    "164.68.98.125",
    "129.212.182.152",
};
#define TESTNET_PRIORITY_PEER_COUNT \
    (sizeof(TESTNET_PRIORITY_PEER_IPS) / sizeof(TESTNET_PRIORITY_PEER_IPS[0]))

/* MAINNET compact-filter priority peers — the DigiDollar oracle set (oracle-
 * bootstrap, ROADMAP Phase 1 "peer diversity beyond author infrastructure").
 * These are the persistent filter-serving nodes the capability-aware seeder
 * advertises (api.digiscope.me/api/peers?capability=filter); the oracle
 * operators run mainnet Core 9.26 nodes with blockfilterindex +
 * peerblockfilters on. Hardcoding them makes the wallet self-bootstrapping: a
 * reliable, diverse set of BIP157/158 filter nodes is ALWAYS in the pool even
 * if the seeder is unreachable or churns — so a fresh install is never stranded
 * on one seeder or one peer. The author's own server was one of the set until
 * 2026-12; it was replaced and its address went back to the hosting provider, so
 * it was removed, and nothing was put in its place. No entry is special.
 *
 * Raw IP literals (not hostnames) match TESTNET_PRIORITY_PEER_IPS and avoid a
 * DNS dependency on the sovereignty-critical bootstrap path. The live seeder
 * (refreshed hourly via injectFilterPeers) remains the source of FRESH peers
 * when this baked set ages, so a stale IP degrades to "use the seeder", never
 * to "stranded".
 *
 * The set is MIXED: some serve bloom+CF (services 0x44d), some are CF-only
 * (0x449, bloom off by default on modern Core). All of them are tagged
 * compact-filter-capable (no bloom) so BRPeerManager's filter-first selection
 * dials them and the sync-mode-gated mainnet accept gate (admits CF-only,
 * BRPeerManager.c) keeps them; the real service bits from each peer's version
 * message govern retention afterward. They span distinct /16 subnets, but
 * that is only a ROUGH diversity signal — NOT a guarantee of operator/ASN
 * independence (several fall in shared-hosting ranges, e.g. DigitalOcean /
 * Linode, and some may be co-located or author-run). So the cfheaders
 * continuity quorum's (CF_CONTINUITY_REANCHOR_K) real independence is bounded
 * by the actual operator diversity of the seeder set, which this comment
 * cannot vouch for — this is a curated multi-operator bootstrap, strictly
 * better than the single-seeder/single-peer it replaces, not a trustless one.
 * SNAPSHOT 2026-07-15, less one address removed 2026-12-20, plus two added 2026-12-24
 * (162.141.142.246 and 216.36.5.43), less six that did not answer from 2026-12-24 to 2026-12-26 — re-pull from the seeder when operators rotate. */
#define MAINNET_PRIORITY_PEER_SERVICES (SERVICES_NODE_NETWORK | SERVICES_NODE_COMPACT_FILTERS)
#define MAINNET_PRIORITY_PEER_PORT  12024
static const char *MAINNET_PRIORITY_PEER_IPS[] = {
    "129.212.182.152",
    "66.64.43.14",
    "172.104.191.6",
    "103.230.156.247",
    "216.250.127.199",
    "112.213.39.221",
    "95.111.238.51",
    "84.30.137.73",
    "162.141.142.246",
    "216.36.5.43",
};
#define MAINNET_PRIORITY_PEER_COUNT \
    (sizeof(MAINNET_PRIORITY_PEER_IPS) / sizeof(MAINNET_PRIORITY_PEER_IPS[0]))

/* Restore persisted penalties, MINUS any against the hardcoded CF oracle peers.
 *
 * Only the pinned own-node is exempt from being penalized, so the canon fleet can land in
 * the set — and a wallet the fleet is refusing (44% of canon closes are refused at the
 * door) will penalize most of it. That was harmless while the set died with the process,
 * because every launch got a clean slate. Persisting it means a wallet can come back up
 * skipping the entire fleet it must reach FIRST, which is the on-ramp to 0 peers ->
 * watchdog -> recreate -> floor-to-birth.
 *
 * In-session penalties against these peers still apply — that is what stopped the "one peer
 * dialled 122x while the wallet held 0 peers" loop. Only their persistence is dropped. */
static size_t _loadPenaltiesExceptPriority(BRPeerManager *manager, const uint8_t *blob, size_t blobLen)
{
    UInt128 addrs[PEER_PENALTY_RESTORE_MAX];
    uint16_t ports[PEER_PENALTY_RESTORE_MAX];
    time_t until[PEER_PENALTY_RESTORE_MAX];
    UInt128 exempt[MAINNET_PRIORITY_PEER_COUNT];
    size_t exemptCount = 0, count, kept;
    uint8_t filtered[4 + PEER_PENALTY_RESTORE_MAX * BR_PEER_PENALTY_ENTRY_BYTES];
    size_t written;

    count = BRPeerPenaltyDeserialize(blob, blobLen, time(NULL), addrs, ports, until,
                                     PEER_PENALTY_RESTORE_MAX);
    if (count == 0) return 0;

    for (size_t i = 0; i < MAINNET_PRIORITY_PEER_COUNT; i++) {
        struct in_addr ip4;

        if (inet_pton(AF_INET, MAINNET_PRIORITY_PEER_IPS[i], &ip4) != 1) continue;
        exempt[exemptCount] = UINT128_ZERO;
        exempt[exemptCount].u16[5] = 0xffff;
        exempt[exemptCount].u32[3] = ip4.s_addr;
        exemptCount++;
    }

    kept = BRPeerPenaltyDropExempt(addrs, ports, until, count, exempt, exemptCount);
    if (kept < count) {
        LOGI("peer penalties: dropped %zu against the priority fleet on restore", count - kept);
    }
    if (kept == 0) return 0;

    written = BRPeerPenaltySerialize(addrs, ports, until, kept, time(NULL),
                                     filtered, sizeof(filtered));
    if (written == 0) return 0;
    return BRPeerManagerLoadPenalties(manager, filtered, written);
}

/**
 * Resolve a hostname and prepend it to g_savedPeers so the peer manager
 * tries it first. Uses a recent timestamp so it sorts to the top.
 * If resolution fails, logs a warning and returns silently.
 */
/* Resolve a hostname (or IP literal) to an IPv4-mapped UInt128. Touches NO
 * shared state — safe to call WITHOUT g_peerManagerMutex. getaddrinfo() can
 * block for the DNS resolver timeout, so hostname callers (startSync) MUST
 * resolve before taking the lock to avoid stalling lock-contending reads. */
static int _resolveHostToAddr(const char *hostname, UInt128 *out) {
    struct addrinfo hints, *res = NULL;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_INET;  /* IPv4 — most reliable for mobile */
    hints.ai_socktype = SOCK_STREAM;

    int err = getaddrinfo(hostname, NULL, &hints, &res);
    if (err != 0 || !res) {
        LOGW("_resolveHostToAddr: failed to resolve %s: %s", hostname,
             err ? gai_strerror(err) : "no results");
        return 0;
    }

    struct sockaddr_in *ipv4 = (struct sockaddr_in *)res->ai_addr;
    uint32_t ip4 = ipv4->sin_addr.s_addr; /* network byte order */

    /* Build IPv4-mapped IPv6 address (::ffff:x.x.x.x) as UInt128 */
    UInt128 addr = UINT128_ZERO;
    addr.u16[5] = 0xffff;
    addr.u32[3] = ip4;

    freeaddrinfo(res);
    *out = addr;
    return 1;
}

/* Prepend an already-resolved priority-peer address to g_savedPeers (dedup +
 * timestamp bump so it sorts to the top). MUTATES g_savedPeers — the caller
 * MUST hold g_peerManagerMutex. Fast (no DNS).
 *
 * `services` carries the peer's advertised capabilities (from the seeder's
 * services_hex, or MAINNET/TESTNET_PRIORITY_PEER_SERVICES for a hardcoded
 * priority peer). We OR it into an
 * existing entry so a previously handshake-upgraded / filter-tagged peer is
 * never downgraded by a later injection that happens to lack the bit. */
static void _prependSavedPeerAddr(UInt128 addr, uint16_t port, uint64_t services) {
    /* The rule (dedup, services union, newest first, never more than SAVED_PEERS_MAX_COUNT) is
     * saved_peers_prepend_bounded in saved_peers_deserialize.h, where seeder_peers_kat drives it. */
    saved_peers_prepend_bounded(&g_savedPeers, &g_savedPeersCount, addr, port, services,
                                (uint64_t)time(NULL));
}

/* ---------- injectPeerByIp ---------- */

void JNICALL
NativeBridge_injectPeerByIp(JNIEnv *env, jobject thiz,
                                                           jstring ipStr, jint port,
                                                           jlong servicesHex) {
    (void)thiz;
    PEER_GUARD();
    if (!ipStr) return;

    const char *ip = (*env)->GetStringUTFChars(env, ipStr, NULL);
    if (!ip) return;

    /* Tag the peer with the seeder-advertised services (services_hex, read by the
     * core's BRSeederServicesParse through seederServicesParse). This is how a
     * BIP157/158 filter peer (0x44d has SERVICES_NODE_COMPACT_FILTERS) gets
     * recognized by BRPeerManager's filter-first selection so the wallet holds >=2
     * filter peers. servicesHex==0 (unknown) is tagged by the core's rule,
     * BRSeederPeerServices: CF-tagged, not bloom. */
    uint64_t services = BRSeederPeerServices((uint64_t)servicesHex);

    /* Only an IPv4 dotted-quad literal is added, by the core's rule (BRSeederPeerAddress),
     * for the next manager and the live one alike. Every caller passes one (the seeder serves
     * IPv4; the own node is resolved in Kotlin, off this lock). Until 2026-11 the kept copy
     * went through getaddrinfo, which also took a host name (a DNS lookup under PEER_GUARD)
     * or a shortened address such as "10.1", which the live add and iOS refuse. */
    UInt128 addr;
    if (!BRSeederPeerAddress(ip, &addr)) {
        LOGW("injectPeerByIp: not an IPv4 literal, not added");
        (*env)->ReleaseStringUTFChars(env, ipStr, ip);
        return;
    }

    /* Exclusive-mode enforcement (acceptance rig, 2026-07-26): when the user
     * pinned an own-node in exclusive mode, do NOT inject public seeder/priority
     * peers — only the pinned node may enter the pool. Kotlin's seeder injection
     * calls this on a cadence; without the guard it floods public CF peers in
     * even when the user chose exclusive (privacy / sovereignty / metered) mode.
     * The resulting cfilters-from-one-peer-while-headers-climb-from-another
     * racing chain views were what wedged the CF scan on the rig. The own-node
     * is itself injected through this same path (see setPinnedPeer's contract),
     * so it MUST be allowed through — the guard drops only NON-pin peers. */
    BridgePin pin = bridge_pin_snapshot(&g_pinMutex, &g_pin);
    if (! bridge_pin_admits(&pin, addr, (uint16_t)port)) {
        LOGD("injectPeerByIp: exclusive mode — dropping non-pin peer %s", ip);
        (*env)->ReleaseStringUTFChars(env, ipStr, ip);
        return;
    }

    /* Update g_savedPeers for the cold-start case when peer manager doesn't
     * exist yet — _prependSavedPeerAddr dedupes and prepends. */
    _prependSavedPeerAddr(addr, (uint16_t)port, services);
    LOGI("injectPeerByIp: injected %s as priority peer (services=0x%llx)",
         ip, (unsigned long long)services);

    /* If the peer manager is already alive, ALSO add to its live candidate
     * pool. Without this, post-startup injections accumulate in g_savedPeers
     * which is only consumed once at manager creation — the keepalive ends
     * up calling injectPeerByIp on every tick with zero effect, leaving the
     * wallet stuck at 0 peers when the initial peer set fails to dial. */
    if (g_peerManager) {
        /* The core's seeder add: the same address and services rule, as iOS adds them. */
        BRSeederPeerAdd(g_peerManager, ip, (uint16_t)port, (uint64_t)servicesHex);
    }

    (*env)->ReleaseStringUTFChars(env, ipStr, ip);
    _refreshBridgeStatusMirror();
}

/* ---------- setPinnedPeer / clearPinnedPeer / compactFilterPeerStatus ---------- */

/* Pin the peer manager to a single own-node (IP literal only — no DNS under
 * the lock, modeled on addDandelionPeer). `exclusive` also flips
 * the pin's exclusive flag so startSync() suppresses the mainnet canon / testnet26
 * priority-peer prepend; the caller (Kotlin injectCustomNode) is responsible
 * for ALSO adding this peer to the live pool via injectPeerByIp — this
 * function only pins + sets the exclusivity flag. */
static void _setPinnedPeerLocked(JNIEnv *env, jstring ipStr, jint port, jboolean exclusive, int ownNode);

/* A peer the wallet chose (the watchdogs' pick from the seeder's pool): cleared before a rescan. */
void JNICALL
NativeBridge_setPinnedPeer(JNIEnv *env, jobject thiz,
                                                        jstring ipStr, jint port, jboolean exclusive) {
    (void)thiz;
    PEER_GUARD();
    _setPinnedPeerLocked(env, ipStr, port, exclusive, 0);
}

/* The user's own node (SyncService.injectCustomNode): kept through a rescan. */
void JNICALL
NativeBridge_setOwnNodePinnedPeer(JNIEnv *env, jobject thiz,
                                                               jstring ipStr, jint port, jboolean exclusive) {
    (void)thiz;
    PEER_GUARD();
    _setPinnedPeerLocked(env, ipStr, port, exclusive, 1);
}

/* Caller holds PEER_GUARD. */
static void _setPinnedPeerLocked(JNIEnv *env, jstring ipStr, jint port, jboolean exclusive, int ownNode) {
    /* INVARIANT: the pin's exclusive flag must never be live without a matching pin ("only my node" with
     * no pin is said apart, setOwnNodeOnly). bridge_pin_store turns it OFF first and
     * arms it only together with a valid IPv4 pin. Otherwise a malformed IP with exclusive=true would leave
     * exclusive=1 against a stale/zero pin, and injectPeerByIp's exclusive guard would then drop EVERY peer (incl. the
     * own-node's own re-injection) → 0 peers → sync never starts. (Near-zero in practice — the only caller passes a
     * validated IPv4 — but the guard makes the failure total, so close the invariant at the source.)
     * The pin is remembered unconditionally — before the null-check — so a pin set pre-sync (cold start, or against
     * a manager forceReconnect is about to free) survives into the next manager via startSync's re-apply; the live
     * manager, if one exists, is pinned at once. The string is parsed before g_pinMutex is taken. */
    const char *ip = (*env)->GetStringUTFChars(env, ipStr, NULL);
    struct in_addr ip4;
    int valid = (ip && inet_pton(AF_INET, ip, &ip4) == 1);
    UInt128 addr = UINT128_ZERO;
    if (valid) { addr.u16[5] = 0xffff; addr.u32[3] = ip4.s_addr; }
    if (ip) (*env)->ReleaseStringUTFChars(env, ipStr, ip);
    int taken = bridge_pin_store(&g_pinMutex, &g_pin, valid, addr, (uint16_t)port, exclusive ? 1 : 0, ownNode,
                                 _applyPinToManager, g_peerManager);
    if (! taken) LOGI("setPinnedPeer: only the own node is allowed; not pinned");
    _refreshBridgeStatusMirror();
}

/* "Only my node" (OWN-NODE-EXCLUSIVE-UNRESOLVED): remembered like the pin, but apart from it, so clearing the pin
 * when the node's address is not known leaves the wallet dialling nobody. The live manager hangs up at once. */
void JNICALL
NativeBridge_setOwnNodeOnly(JNIEnv *env, jobject thiz, jboolean only) {
    (void)env; (void)thiz;
    PEER_GUARD();
    bridge_pin_set_only(&g_pinMutex, &g_pin, only ? 1 : 0, _applyPinToManager, g_peerManager);
    _refreshBridgeStatusMirror();
}

void JNICALL
NativeBridge_clearPinnedPeer(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    /* Forget the remembered pin unconditionally so it is NOT re-applied to any
     * future manager by startSync; also clear the live manager if present. */
    bridge_pin_forget(&g_pinMutex, &g_pin, _applyPinToManager, g_peerManager);
}

/* As clearPinnedPeer, for the own node's pin only: a watchdog's pick stays. */
void JNICALL
NativeBridge_releaseOwnNodePin(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    bridge_pin_forget_own(&g_pinMutex, &g_pin, _applyPinToManager, g_peerManager);
}

/* 0=UNKNOWN, 1=CONNECTING, 2=CONNECTED_NOT_SERVING, 3=SERVING. */
jint JNICALL
NativeBridge_compactFilterPeerStatus(JNIEnv *env, jobject thiz,
                                                                  jstring ipStr, jint port) {
    (void)thiz;
    PEER_GUARD();
    if (! g_peerManager) return 0; /* BR_CF_PEER_UNKNOWN */
    const char *ip = (*env)->GetStringUTFChars(env, ipStr, NULL);
    jint status = 0;
    struct in_addr ip4;
    if (ip && inet_pton(AF_INET, ip, &ip4) == 1) {
        UInt128 addr = UINT128_ZERO; addr.u16[5] = 0xffff; addr.u32[3] = ip4.s_addr;
        status = (jint)BRPeerManagerCompactFilterPeerStatus(g_peerManager, addr, (uint16_t)port);
    }
    if (ip) (*env)->ReleaseStringUTFChars(env, ipStr, ip);
    return status;
}

/* ---------- peerManagerGeneration ----------
 * How many peer managers this process has built, as of the current one: startSync builds one at first
 * start and on every recreate (forceReconnect, a wallet change), and bumps this right after each build.
 * Only ever incremented, and only there. A new manager starts with no relay or rejection records, so the
 * stranded-send sweep's refusal hold (RefusalHold) ties each sighting to a generation: a hold started on
 * one manager never completes on another. Guarded by g_peerManagerMutex (PEER_GUARD). */
static uint64_t s_peerManagerGeneration;

/* The current peer manager's generation, or 0 while none exists. */
jlong JNICALL
NativeBridge_peerManagerGeneration(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    return g_peerManager ? (jlong)s_peerManagerGeneration : 0;
}

/* ---------- forceReconnect ---------- */

/* Flag the peer manager for a clean recreate on the next startSync(). Recovers a
 * stuck manager (silent mass-disconnect after long Doze idle, where the dead peers
 * still occupy the connection slots so BRPeerManagerConnect won't dial fresh ones).
 * The caller must follow with startSync(), which tears the manager down and rebuilds
 * a fresh one that re-dials from g_savedPeers + the priority peers. */
void JNICALL
NativeBridge_forceReconnect(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) {
        LOGI("forceReconnect: no peer manager — startSync will create one");
        return;
    }
    LOGI("forceReconnect: flagging peer manager for a clean recreate");
    g_peerManagerNeedsRecreate = 1;
    _refreshBridgeStatusMirror();
}

/* ---------- setMaxPeerConnections ---------- */

/* Demand-side load-spread: the wallet holds the full peer set while catching up, then drops to a
 * small count once synced so idle wallets stop pinning slots on the shared filter-node fleet.
 * Reducing gently disconnects the excess (never the download peer or pinned own-node); increasing
 * tops back up. No-op if no manager yet (startSync creates it at the default full count). */
void JNICALL
NativeBridge_setMaxPeerConnections(JNIEnv *env, jobject thiz, jint count) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return;
    if (count < 1) count = 1;
    BRPeerManagerSetMaxConnectCount(g_peerManager, (size_t)count);
    LOGI("setMaxPeerConnections: target=%d", count);
    _refreshBridgeStatusMirror();
}

/* ---------- startSync ---------- */

void JNICALL
NativeBridge_startSync(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;

    if (!g_wallet) {
        LOGW("startSync: wallet not initialized");
        return;
    }

    /* Resolve the priority peer(s) BEFORE taking the lock.
     * getaddrinfo can block for the DNS resolver timeout on a flaky network —
     * exactly when reconnect fires — and the peer lock is contended by reads
     * such as getPeerCount() that run on the main thread. Holding the lock
     * across DNS would turn a brief read into an ANR. Resolution touches no
     * shared state, so it is safe unlocked; the prepend below is under the lock.
     *
     * Both networks now resolve a hardcoded IP-literal priority-peer set
     * (mainnet = the DigiDollar oracle set, testnet = the testnet26 nodes) —
     * IP literals are instant (no real DNS lookup), so no seeder/hostname sits
     * on the bootstrap path for either network. */
    UInt128 mainnetPrioAddr[MAINNET_PRIORITY_PEER_COUNT];
    int haveMainnetPrio[MAINNET_PRIORITY_PEER_COUNT];
    UInt128 testnetPrioAddr[TESTNET_PRIORITY_PEER_COUNT];
    int haveTestnetPrio[TESTNET_PRIORITY_PEER_COUNT];
    if (BRNetworkIsTestnet()) {
        for (size_t i = 0; i < TESTNET_PRIORITY_PEER_COUNT; i++) {
            haveTestnetPrio[i] = _resolveHostToAddr(TESTNET_PRIORITY_PEER_IPS[i], &testnetPrioAddr[i]);
        }
    } else {
        for (size_t i = 0; i < MAINNET_PRIORITY_PEER_COUNT; i++) {
            haveMainnetPrio[i] = _resolveHostToAddr(MAINNET_PRIORITY_PEER_IPS[i], &mainnetPrioAddr[i]);
        }
    }

    PEER_GUARD();

    if (g_peerManager && g_peerManagerNeedsRecreate) {
        /* Don't destroy the peer manager mid-rescan — the rescan needs it alive
         * to find transactions. Defer the recreate ONLY while the rescan is
         * actively progressing, i.e. it still has peers driving it. A rescan
         * "in progress" with 0 peers is a stalled zombie (its only recovery,
         * the keepalive's forceReconnect → this recreate, is exactly what the
         * defer would block) — deferring there deadlocks the wallet at 0 peers
         * until a force-stop. So: defer only if peers > 0; if the rescan has
         * stalled at 0 peers, clear the marker and fall through to recreate a
         * fresh manager (the whole point of the forceReconnect escalation). */
        if (g_isRescanning && BRPeerManagerPeerCount(g_peerManager) > 0) {
            LOGI("startSync: deferring peer manager recreate — rescan in progress");
            return;
        }
        if (g_isRescanning) {
            LOGW("startSync: rescan stalled at 0 peers — clearing marker, recreating fresh manager");
            g_isRescanning = 0;
        }
        /* Wallet was created/recovered after peer manager was initialized (or a reconnect was
         * requested). Destroy and recreate on the current wallet. Only do this ONCE — clear the
         * flag immediately. g_walletSwapped is cleared below, once the new manager exists. */
        g_peerManagerNeedsRecreate = 0;
        LOGI("startSync: recreating peer manager (wallet changed since last init)");
        /* Disconnect's wait is BOUNDED (PEER_DISCONNECT_WAIT_SECS) and peer threads are
         * detached, so it can return with threads still in dispatch. Free then PARKS the
         * manager instead of destroying it under them -- the last thread out frees it
         * (core: BRPeerManagerFree). Freeing regardless was the 2026-09-01 Ultra SIGABRT
         * ("pthread_mutex_lock called on a destroyed mutex" in the peer's own pong drain).
         * Either way the old pointer is dead to us after this line. */
        if (! BRPeerManagerDisconnect(g_peerManager)) {
            LOGW("startSync: disconnect gave up with peer threads still running");
        }
        if (! BRPeerManagerFree(g_peerManager)) {
            LOGW("startSync: old peer manager parked; its last thread will free it");
        }
        g_peerManager = NULL;
    }

    if (g_peerManager) {
        /* Peer manager already exists — only reconnect if not already connected */
        if (BRPeerManagerPeerCount(g_peerManager) > 0) {
            LOGD("startSync: already connected with %zu peers, skipping",
                 BRPeerManagerPeerCount(g_peerManager));
            return;
        }
        LOGI("startSync: peer manager exists, reconnecting");
        BRPeerManagerConnect(g_peerManager);
        return;
    }

    {
        /* Creation gate: do NOT build the peer manager until saved blocks are
         * loaded, or a racing early startSync (onResume / active-screen wake /
         * keepalive) creates it empty and floors the chain at the birth
         * checkpoint. SyncService releases the gate after its load step. The
         * deferred call returns harmlessly; SyncService's own startSync (post
         * load) then creates the manager anchored at the saved tip. */
        if (!g_savedBlocksLoadComplete) {
            LOGI("startSync: deferring manager creation until saved blocks load");
            return;
        }

        /* Prepend the priority peer(s) (resolved above, before the lock) so a
         * reliable node is always in the pool, even if DNS seeds aren't
         * re-queried.
         * Mainnet: the DigiDollar oracle set (MAINNET_PRIORITY_PEER_IPS) — all tagged compact-filter-capable so filter-first
         * selection dials them and the wallet always holds several filter peers,
         * never stranded on one seeder or one peer.
         * Testnet: the hardcoded testnet26 peers in place of the oracle set. */
        BridgePin pin = bridge_pin_snapshot(&g_pinMutex, &g_pin);
        if (! pin.exclusive && ! pin.only) {
            if (BRNetworkIsTestnet()) {
                for (size_t i = 0; i < TESTNET_PRIORITY_PEER_COUNT; i++) {
                    if (haveTestnetPrio[i]) {
                        _prependSavedPeerAddr(testnetPrioAddr[i], TESTNET_PRIORITY_PEER_PORT, TESTNET_PRIORITY_PEER_SERVICES);
                    }
                }
            } else {
                for (size_t i = 0; i < MAINNET_PRIORITY_PEER_COUNT; i++) {
                    if (haveMainnetPrio[i]) {
                        _prependSavedPeerAddr(mainnetPrioAddr[i], MAINNET_PRIORITY_PEER_PORT, MAINNET_PRIORITY_PEER_SERVICES);
                    }
                }
            }
        } else {
            LOGI("startSync: own-node exclusive mode — suppressing priority-peer prepend");
        }

        /* Create peer manager for the active network (mainnet by default;
         * testnet when BRSetNetwork(1) was called at core init).
         * Use g_walletCreationTime (set by createWallet/recoverWallet) so the
         * peer manager starts syncing from the checkpoint nearest to when the
         * wallet was created — not from BIP39_CREATION_TIME (Dec 2017). */
        uint32_t syncFromTime = g_walletCreationTime ? g_walletCreationTime : (uint32_t)time(NULL);
        LOGI("startSync: creating peer manager (testnet=%d, syncFromTime=%u, savedBlocks=%zu, savedPeers=%zu)",
             BRNetworkIsTestnet(), syncFromTime, g_savedBlocksCount, g_savedPeersCount);
        g_peerManager = BRNetworkIsTestnet()
            ? BPPeerManagerTestNetNew(g_wallet, syncFromTime,
                                      g_savedBlocks, g_savedBlocksCount,
                                      g_savedPeers, g_savedPeersCount)
            : BPPeerManagerMainNetNew(g_wallet, syncFromTime,
                                      g_savedBlocks, g_savedBlocksCount,
                                      g_savedPeers, g_savedPeersCount);
        if (!g_peerManager) {
            LOGE("startSync: peer manager creation failed (testnet=%d)", BRNetworkIsTestnet());
            return;
        }
        atomic_store_explicit(&g_tipStale, 0, memory_order_relaxed);   /* of the manager that is gone */
        s_peerManagerGeneration++;   /* a new manager, with no relay or rejection records yet */

        /* OWNERSHIP TRANSFER. BRPeerManagerNewEx adopts the BRMerkleBlock pointers — it inserts
         * them into manager->blocks / manager->orphans and frees them individually as it prunes
         * (BRPeerManager.c: _BRPeerManagerClearMemory and the reorg paths). The bridge must
         * therefore stop treating them as its own.
         *
         * It previously did NOT, and both layers freed the same blocks:
         *   - loadSavedBlocks' "free any previously loaded blocks" loop ran BRMerkleBlockFree over
         *     entries the core had already pruned and freed  -> double free
         *   - getSavedBlocksTip walked ->height over the same dangling pointers  -> UAF
         *   - a manager recreate re-handed the partially-freed array to the constructor, which
         *     hashed and compared freed blocks into a fresh BRSet  -> UAF in BRMerkleBlockEq /
         *     _BRPrevBlockEq
         * ASan on-device 2026-08-05 reported all three: 21 heap-buffer-overflows and 4
         * heap-use-after-frees, every one on a 192-byte region — exactly sizeof(BRMerkleBlock).
         * This is also the likeliest source of the wild BRMerkleBlock* that produced a height of
         * 4,294,967,040 and the false "scan complete — history unverified".
         *
         * Free only the ARRAY, never the elements: the array itself was malloc'd by
         * deserialize_saved_blocks_guarded and is not adopted. Nulling the pointer makes any
         * later use fail loudly as NULL rather than silently as freed memory, and the tip height
         * survives as a cached scalar (see getSavedBlocksTip). */
        if (g_savedBlocks) {
            free(g_savedBlocks);           /* array only — elements now belong to the manager */
            g_savedBlocks = NULL;
            g_savedBlocksCount = 0;
            LOGI("startSync: saved-block ownership transferred to peer manager");
        }

        /* Clear the flags — peer manager is now built with current wallet.
         * Without this, the poll loop's next startSync call would see the
         * stale flag and destroy what we just created. */
        g_peerManagerNeedsRecreate = 0;
        g_walletSwapped = 0;

        /* Set callbacks */
        BRPeerManagerSetCallbacks(g_peerManager, NULL,
                                  bridge_syncStarted,
                                  bridge_syncStopped,
                                  bridge_txStatusUpdate,
                                  bridge_saveBlocks,
                                  bridge_savePeers,
                                  bridge_networkIsReachable,
                                  bridge_threadCleanup);

        /* Apply any BIP 158 state SyncService.kt configured before this point
         * (setSyncMode, setCompactFilterChain, enableAutoCompactFilterFetch). */
        _applyPendingBip158State();
        _applyDandelionState();

        /* Re-apply the persisted re-dial penalties so a fresh manager doesn't start by
         * dialling peers the last session already learned were behind. Entries whose
         * window has lapsed are dropped on read. */
        if (g_savedPenalties && g_savedPenaltiesLen > 0) {
            size_t restored = _loadPenaltiesExceptPriority(g_peerManager, g_savedPenalties,
                                                           g_savedPenaltiesLen);
            if (restored > 0) LOGI("startSync: restored %zu peer penalt%s", restored,
                                   restored == 1 ? "y" : "ies");
        }

        /* Re-apply the own-node pin (remembered at bridge level by setPinnedPeer)
         * so a fresh manager inherits it — the pin's lifecycle mirrors the BIP158
         * state above: injectCustomNode()->setPinnedPeer runs BEFORE this
         * (re)creation in every flow (cold start: g_peerManager==NULL; immediate-
         * apply: forceReconnect frees it here). Without this the live manager's
         * pinnedPort stays 0 and exclusive mode silently dials public peers.
         * Inert for unpinned users (port 0). Runs under PEER_GUARD and g_pinMutex;
         * BRPeerManagerSetPinnedPeer takes manager->lock itself. */
        if (bridge_pin_reapply(&g_pinMutex, &g_pin, _applyPinToManager, g_peerManager))
            LOGI("startSync: re-applied the remembered pin to fresh manager");
    }

    BRPeerManagerConnect(g_peerManager);
    LOGI("startSync: connecting to peers");
    _refreshBridgeStatusMirror();
}

/* ---------- stopSync ---------- */

void JNICALL
NativeBridge_stopSync(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    PEER_GUARD();

    if (g_peerManager) {
        BRPeerManagerDisconnect(g_peerManager);
        LOGI("stopSync: disconnected");
    }
    _refreshBridgeStatusMirror();
}

/* ---------- rescan ---------- */

void JNICALL
NativeBridge_rescan(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    PEER_GUARD();

    if (g_peerManager) {
        LOGI("rescan: triggering BRPeerManagerRescan");
        /* This rescan never sets g_isRescanning, but it can cancel the sync the flag waits for: a connected manager
         * forgets the sync in progress, and with nothing to fetch starts no other. (Not connected, the core's rescan
         * does nothing, and a sync in progress still ends by itself.) Asked before and after: it may have connected in
         * between, and a flag left on refuses every send, while one cleared too early leaves SyncTip's other conditions. */
        int connected = _managerConnected(g_peerManager);
        _clearWatchdogPinBeforeRescan();   /* the rescan keeps only the own node's pin */
        if (!_rescanAndNoteTip(g_peerManager) && (connected || _managerConnected(g_peerManager))) g_isRescanning = 0;
    } else {
        LOGW("rescan: peer manager not initialized");
    }
    _refreshBridgeStatusMirror();
}

/* ---------- isStatusStale ---------- */

/* Separate boolean staleness channel for the lock-free status mirrors — NOT an
 * in-band sentinel (a "-1 peers" value would be misread as a real zero). The
 * value getters below always return the last mirrored sample; this flag is the
 * only way a consumer learns the sample is old (frozen loop) or never taken
 * (cold start before the first refresh). Pure atomic_load + the pure predicate
 * — no PEER_GUARD, no g_peerManager deref. */
jboolean JNICALL
NativeBridge_isStatusStale(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    int64_t last = atomic_load_explicit(&g_mirrorLastRefreshMonotonicMs, memory_order_relaxed);
    return bridge_status_is_stale(last, _nowMonotonicMs(), STATUS_STALE_MS) ? JNI_TRUE : JNI_FALSE;
}

/* ---------- lockHolderInfo ----------
 *
 * Who is holding the native peer-manager lock, and for how long. Returns a human-readable
 * "<seconds>s <func>:<line>", or NULL when the lock is free.
 *
 * DELIBERATELY NO PEER_GUARD, and no g_peerManager dereference. That is the entire point: this is
 * called from the keepalive path precisely WHEN keepAlivePeers is wedged inside JNI waiting on
 * that lock, so anything that tries to acquire it would wedge identically and report nothing.
 * BRPeerManagerLockHeldMs reads file-static atomics only.
 *
 * The release-time [CF-SLOW] profiler cannot cover this case: it logs on unlock, so a lock that is
 * never released produces no output at all. Three separate device runs showed 40+ minute holds
 * with zero [CF-SLOW] lines for exactly that reason. */
jstring JNICALL
NativeBridge_lockHolderInfo(JNIEnv *env, jobject thiz) {
    (void)thiz;
    /* BOTH locks, because they are different and confusing them wasted an afternoon:
     *   PEER_GUARD (g_peerManagerMutex) — the JNI-level recursive guard every bridge entry point
     *                                     holds for its whole body. This is what keepAlivePeers
     *                                     was wedged on for 31 minutes.
     *   manager->lock                   — the core's own mutex, which was cycling normally
     *                                     throughout ("_peerRelayedBlock:2235 held 0.0s").
     * Reporting only the latter produced confident, useless data. */
    const char *gfn = NULL, *mfn = NULL;
    int gline = 0, mline = 0;
    double guardMs = peer_guard_held_ms(&gfn, &gline);
    double mgrMs   = BRPeerManagerLockHeldMs(&mfn, &mline);

    if (guardMs <= 0.0 && mgrMs <= 0.0) return NULL;

    char buf[320];
    snprintf(buf, sizeof(buf), "PEER_GUARD=%.1fs %s:%d | manager->lock=%.1fs %s:%d",
             guardMs / 1000.0, gfn ? gfn : "-", gline,
             mgrMs / 1000.0,   mfn ? mfn : "-", mline);
    return (*env)->NewStringUTF(env, buf);
}

/* ---------- getPeerCount ---------- */

/* Lock-free mirror read — NO PEER_GUARD, NO g_peerManager deref. The mirror is
 * refreshed from BRPeerManagerPeerCount (itself a pure atomic_load) at every
 * safe site; reading it here removes the UAF window the guard existed to close
 * (we no longer touch the freeable pointer) AND the teardown-serialization that
 * was pure harm for a scalar read. Same treatment for the four accessors below. */
jint JNICALL
NativeBridge_getPeerCount(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jint)atomic_load_explicit(&g_mirrorPeerCount, memory_order_relaxed);
}

/* ---------- getHandshakedPeerCount ---------- */

/* PEER-COUNT-HANDSHAKED. The peers whose version/verack handshake has completed: the count a
 * screen shows. getPeerCount above also counts a peer that is still connecting, which is right for
 * a recovery decision (a manager with a dial in flight is not dead) and wrong on a screen. Same
 * lock-free mirror read as getPeerCount. */
jint JNICALL
NativeBridge_getHandshakedPeerCount(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jint)atomic_load_explicit(&g_mirrorHandshakedPeerCount, memory_order_relaxed);
}

/* ---------- serializePeerPenalties / loadPeerPenalties ---------- */
/* The re-dial penalty set was session-scoped, so every cold start re-dialled peers the
 * previous session had already learned were behind — the churn the penalty exists to
 * stop, reintroduced once per launch. Kotlin persists the blob alongside the saved
 * peers and hands it back on the next start. Deadlines are absolute, so a blob whose
 * windows have all lapsed restores nothing. */

jbyteArray JNICALL
NativeBridge_serializePeerPenalties(JNIEnv *env, jobject thiz) {
    (void)thiz;
    PEER_GUARD();

    if (! g_peerManager) {
        LOGI("serializePeerPenalties: no live peer manager — caller keeps its stored set");
        return NULL;
    }

    /* Room for every entry the manager keeps (BR_PEER_PENALTY_MAX, 256: about 6.5 KB, fine on
     * the stack), so a full live set serializes rather than coming back empty. */
    uint8_t buf[BR_PEER_PENALTY_BLOB_MAX];
    size_t written = BRPeerManagerSerializePenalties(g_peerManager, buf, sizeof(buf));
    if (written == 0) {
        LOGW("serializePeerPenalties: serialization reported 0 bytes (buffer %zu)", sizeof(buf));
        return NULL;
    }

    jbyteArray out = (*env)->NewByteArray(env, (jsize)written);
    if (! out) return NULL;
    (*env)->SetByteArrayRegion(env, out, 0, (jsize)written, (const jbyte *)buf);
    return out;
}

jint JNICALL
NativeBridge_loadPeerPenalties(JNIEnv *env, jobject thiz,
                                                            jbyteArray blob) {
    (void)thiz;
    if (! blob) return 0;

    jsize len = (*env)->GetArrayLength(env, blob);
    if (len <= 0) return 0;

    jbyte *bytes = (*env)->GetByteArrayElements(env, blob, NULL);
    if (! bytes) return 0;

    /* Remember it at bridge level FIRST: startSync may not have built the manager yet
     * (cold start loads saved state before creating it), and a later recreate needs it
     * too. */
    uint8_t *copy = malloc((size_t)len);
    if (copy) {
        memcpy(copy, bytes, (size_t)len);
        PEER_GUARD();
        free(g_savedPenalties);
        g_savedPenalties = copy;
        g_savedPenaltiesLen = (size_t)len;

        size_t restored = 0;
        if (g_peerManager) {
            restored = BRPeerManagerLoadPenalties(g_peerManager, g_savedPenalties, g_savedPenaltiesLen);
        }
        (*env)->ReleaseByteArrayElements(env, blob, bytes, JNI_ABORT);
        LOGI("loadPeerPenalties: %zu byte(s) held for the peer manager, %zu applied now",
             g_savedPenaltiesLen, restored);
        return (jint)restored;
    }

    (*env)->ReleaseByteArrayElements(env, blob, bytes, JNI_ABORT);
    return 0;
}

/* ---------- keepAlivePeers ---------- */

#ifdef WALLET_DEBUG_HOOKS
#include <sys/system_properties.h>
/* Debug builds only. `adb shell setprop debug.digibyte.cf_rebuild <hosts>.<n>` replaces the filter-header
 * chain as if <hosts> hosts disagreed with it, once per change of the value; <n> only makes the value new.
 * The value found at the first look is the baseline, so a restart repeats nothing. Under PEER_GUARD. */
static void _debugRebuildOnProperty(void) {
    static char seen[PROP_VALUE_MAX];
    static int looked = 0;
    char now[PROP_VALUE_MAX] = "";
    __system_property_get("debug.digibyte.cf_rebuild", now);
    if (looked && strcmp(now, seen) != 0 && now[0] >= '1' && now[0] <= '9' && g_peerManager) {
        LOGI("cf-debug: rebuild asked for (%s)", now);
        BRPeerManagerDebugReplaceFilterChain(g_peerManager, (uint8_t)(now[0] - '0'));
    }
    strcpy(seen, now);
    looked = 1;
}
#endif

void JNICALL
NativeBridge_keepAlivePeers(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    PEER_GUARD();

    if (g_peerManager) BRPeerManagerKeepAlive(g_peerManager);
#ifdef WALLET_DEBUG_HOOKS
    _debugRebuildOnProperty();
#endif
    /* Idle heartbeat: SyncService calls this every ~10s, so the mirror (and its
     * freshness stamp) stays warm even when no blocks arrive to fire callbacks. */
    _refreshBridgeStatusMirror();
}

/* ---------- getEstimatedBlockHeight ---------- */

jlong JNICALL
NativeBridge_getEstimatedBlockHeight(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jlong)atomic_load_explicit(&g_mirrorEstimatedHeight, memory_order_relaxed);
}

/* ---------- getLastBlockHeight ---------- */

jlong JNICALL
NativeBridge_getLastBlockHeight(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jlong)atomic_load_explicit(&g_mirrorLastHeight, memory_order_relaxed);
}

/* ---------- getSavedBlocksTip ----------
 *
 * Highest height in the in-memory saved-blocks set, or 0 if none loaded.
 * Unlike getLastBlockHeight(), does not depend on the peer manager — safe
 * to call between loadSavedBlocks() and startSync(). SyncService uses this
 * to pick the BIP 158 birth height before the peer manager exists.
 */
jlong JNICALL
NativeBridge_getSavedBlocksTip(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;

    /* Cached scalar, NOT a walk of g_savedBlocks. Those pointers are owned by the peer manager
     * from startSync onward and it frees them as it prunes, so dereferencing them here was a
     * use-after-free — confirmed by ASan on 2026-08-05. The height is captured in
     * loadSavedBlocks while the bridge still owns the array, and stays valid afterwards because
     * it is a value, not a pointer. */
    return (jlong)g_savedBlocksTipHeight;
}

/* ---------- getWalletBirthCheckpointHeight ----------
 *
 * Height of the latest hardcoded checkpoint whose timestamp is at least a
 * week before g_walletCreationTime, mirroring the SPV chain-download
 * anchor in BRPeerManagerNewEx. Returns 0 if no wallet is loaded. Used as
 * the BIP 158 birth-height anchor for fresh wallets that have not yet
 * persisted any blocks.
 */
jlong JNICALL
NativeBridge_getWalletBirthCheckpointHeight(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)env;
    (void)thiz;

    if (!g_wallet || g_walletCreationTime == 0) return 0;

    uint32_t result = 0;
    const BRChainParams *params = BRNetworkIsTestnet() ? &BRTestNetParams : &BRMainNetParams;
    for (size_t i = 0; i < params->checkpointsCount; i++) {
        if (i == 0 ||
            params->checkpoints[i].timestamp + 7*24*60*60 < g_walletCreationTime) {
            result = params->checkpoints[i].height;
        }
    }
    return (jlong)result;
}

/* ---------- getCheckpointTimeAtOrBelow ----------
 *
 * Timestamp of the highest compiled block checkpoint at or below [height] for the ACTIVE
 * network, or 0 if there is none (or the height is negative). Needs no wallet and no peer
 * manager: it reads the same table BRPeerManagerNewEx anchors the header chain from. Handing
 * this time to recoverWalletFromBytes as the creation time makes the anchor (the latest
 * checkpoint more than a week older) a checkpoint at or below [height]. See checkpoint_time.h.
 */
jlong JNICALL
NativeBridge_getCheckpointTimeAtOrBelow(JNIEnv *env, jobject thiz, jlong height) {
    (void)env;
    (void)thiz;

    if (height < 0) return 0;
    const BRChainParams *params = BRNetworkIsTestnet() ? &BRTestNetParams : &BRMainNetParams;
    return (jlong)checkpoint_time_at_or_below(params->checkpoints, params->checkpointsCount, (uint64_t)height);
}

/* ---------- setCallbackHandler ---------- */

void JNICALL
NativeBridge_setCallbackHandler(JNIEnv *env, jobject thiz,
                                                              jobject handler) {
    (void)thiz;

    /* Build the whole new record first; cb_install swaps it in and only then deletes the old
     * global reference (JNI-CB-HANDLER, at g_cb above). */
    BridgeCallback next;
    memset(&next, 0, sizeof(next));

    if (!handler) {
        cb_install(env, &next);
        LOGI("setCallbackHandler: handler cleared");
        return;
    }

    jclass callbackClass = (*env)->GetObjectClass(env, handler);
    if (!callbackClass) {
        LOGE("setCallbackHandler: failed to get handler class; the registered handler is unchanged");
        return;
    }

    /* Every method a callback calls, resolved here against this handler's class. A failed lookup
     * leaves NoSuchMethodError pending, and under a pending error only a release is a legal JNI
     * call: stop at the first one, register nothing, and let the caller see the error. */
    for (size_t i = 0; i < sizeof(CB_METHODS) / sizeof(CB_METHODS[0]); i++) {
        jmethodID mid = (*env)->GetMethodID(env, callbackClass, CB_METHODS[i].name, CB_METHODS[i].sig);
        if (!mid) {
            (*env)->DeleteLocalRef(env, callbackClass);
            LOGE("setCallbackHandler: the handler has no %s%s; the registered handler is unchanged",
                 CB_METHODS[i].name, CB_METHODS[i].sig);
            return;
        }
        *(jmethodID *)((char *)&next + CB_METHODS[i].at) = mid;
    }

    (*env)->DeleteLocalRef(env, callbackClass);

    /* Global ref so the handler survives across JNI calls */
    next.handler = (*env)->NewGlobalRef(env, handler);
    if (!next.handler) {
        LOGE("setCallbackHandler: no global reference; the registered handler is unchanged");
        return;
    }
    cb_install(env, &next);

    LOGI("setCallbackHandler: handler registered, method IDs cached");
}

/* ── Load saved blocks/peers ─────────────────────────────────────────── */

jint JNICALL
NativeBridge_loadSavedBlocks(JNIEnv *env, jobject thiz,
                                                           jbyteArray data) {
    (void)thiz;
    if (!data) return 0;

    jsize len = (*env)->GetArrayLength(env, data);
    if (len < 4) return 0;

    jbyte *buf = (*env)->GetByteArrayElements(env, data, NULL);
    if (!buf) return 0;

    /* Free any previously loaded blocks.
     *
     * SAFE ONLY BECAUSE startSync NULLs g_savedBlocks when it transfers ownership to the peer
     * manager. So reaching here with a non-NULL pointer means these blocks were deserialized but
     * never handed over, and the bridge is still their sole owner. Before that transfer existed,
     * this loop ran BRMerkleBlockFree over entries the core had already pruned and freed — a
     * double free, and one of the three paths ASan flagged on 2026-08-05.
     *
     * If you ever stop NULLing at handover, this becomes a double free again. */
    if (g_savedBlocks) {
        for (size_t i = 0; i < g_savedBlocksCount; i++) {
            if (g_savedBlocks[i]) BRMerkleBlockFree(g_savedBlocks[i]);
        }
        free(g_savedBlocks);
        g_savedBlocks = NULL;
        g_savedBlocksCount = 0;
    }

    /* Guarded, JNI-free deserialize core (saved_blocks_deserialize.h) --
     * caps a corrupt/absurd persisted count and null-checks the
     * allocation, so a bad blob fails closed (0 blocks, re-sync) instead
     * of NULL-deref crashing on every launch. Host KAT:
     * native/src/test/host/saved_blocks_kat/. */
    g_savedBlocksCount = deserialize_saved_blocks_guarded((const uint8_t *)buf, (size_t)len,
                                                           &g_savedBlocks);

    (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);

    /* Cache the tip height NOW, while the bridge still definitively owns these blocks.
     * getSavedBlocksTip used to walk g_savedBlocks[i]->height on demand, but ownership passes to
     * the peer manager at startSync and the core frees individual blocks as it prunes — so that
     * walk was reading freed memory on every call after the first sync began. ASan on-device,
     * 2026-08-05: heap-use-after-free on 192-byte regions (= sizeof(BRMerkleBlock)). A scalar
     * captured here cannot dangle. */
    g_savedBlocksTipHeight = 0;
    for (size_t i = 0; i < g_savedBlocksCount; i++) {
        if (g_savedBlocks[i] && g_savedBlocks[i]->height > g_savedBlocksTipHeight) {
            g_savedBlocksTipHeight = g_savedBlocks[i]->height;
        }
    }

    LOGI("loadSavedBlocks: loaded %zu blocks from persistent storage (tip=%u)",
         g_savedBlocksCount, g_savedBlocksTipHeight);
    return (jint)g_savedBlocksCount;
}

/* Release the startSync creation gate. SyncService calls this once its saved-
 * blocks load step has finished (whether or not any blocks existed), so the
 * peer manager is only ever built AFTER the saved chain is in memory and thus
 * anchors at the saved tip instead of the birth checkpoint. */
void JNICALL
NativeBridge_markSavedBlocksLoadComplete(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    g_savedBlocksLoadComplete = 1;
    LOGI("markSavedBlocksLoadComplete: peer-manager creation now permitted (savedBlocks=%zu)",
         g_savedBlocksCount);
}

/* Suppress the one-time post-first-sync rescan (bridge_syncStopped). That
 * rescan catches txs missed during a from-scratch header-only fast sync, but
 * BRPeerManagerRescan re-floors lastBlock to the birth checkpoint — a ~480k
 * block re-download. A wallet that has synced before (has_synced) already did
 * that scan in a prior session and resumes at the saved tip, so the rescan is
 * pointless and harmful. SyncService calls this at startup for such wallets. */
void JNICALL
NativeBridge_markInitialSyncDone(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    g_initialSyncDone = 1;
    LOGI("markInitialSyncDone: post-first-sync rescan suppressed (wallet already synced)");
}

jint JNICALL
NativeBridge_loadSavedPeers(JNIEnv *env, jobject thiz,
                                                          jbyteArray data) {
    (void)thiz;
    if (!data) return 0;

    jsize len = (*env)->GetArrayLength(env, data);
    if (len < 4) return 0;

    jbyte *buf = (*env)->GetByteArrayElements(env, data, NULL);
    if (!buf) return 0;

    if (g_savedPeers) free(g_savedPeers);
    g_savedPeers = NULL;
    /* Guarded, JNI-free parse (saved_peers_deserialize.h): a corrupt count or a failed
     * allocation leaves no saved peers instead of writing through NULL. */
    g_savedPeersCount = deserialize_saved_peers_guarded((const uint8_t *)buf, (size_t)len,
                                                        &g_savedPeers);

    (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);
    LOGI("loadSavedPeers: loaded %zu peers from persistent storage", g_savedPeersCount);
    return (jint)g_savedPeersCount;
}

/* ---------- BIP 158 bridge ---------- */

static void bridge_saveFilterHeaders(void *info, const BRCompactFilterChain *chain);
static void bridge_saveCFLedger(void *info, const uint8_t *bytes, size_t len);

/* Pending state for BIP 158 setters that get called before the peer manager
 * exists. SyncService.kt configures sync mode / chain / auto-fetch BEFORE
 * calling startSync (which is where the peer manager is created), so without
 * this defer-and-apply layer the setters all no-op. Applied in
 * _applyPendingBip158State after BRPeerManagerSetCallbacks. */
/* Defense-in-depth default: the wallet is CF-only end-to-end (SyncService
 * always calls setSyncMode(COMPACT_FILTERS_ONLY) before startSync), but if a
 * call site is ever missed this pending default must never silently land on
 * bloom — so it's pinned to COMPACT_FILTERS_ONLY rather than the native
 * struct's own BLOOM_ONLY default. */
static int      g_pendingSyncMode          = BR_SYNC_MODE_COMPACT_FILTERS_ONLY;
static int      g_pendingSyncModeSet       = 0;
static uint8_t *g_pendingFilterChain       = NULL;
static size_t   g_pendingFilterChainLen    = 0;
static int      g_pendingAutoFetchEnabled  = 0;
static uint32_t g_pendingAutoFetchStart    = 0;
/* Sticky auto-fetch state — REMEMBERED across in-process peer-manager recreates
 * (unlike g_pendingAutoFetch*, which are consumed once at the cold start). A
 * recreated manager resets its per-manager autoFetchCFiltersEnabled flag (calloc
 * default 0), and cfilter fetching is gated on that flag, so _applyPendingBip158State
 * re-applies auto-fetch on every (re)creation — mirroring the remember-and-re-apply
 * pattern used for the pinned peer in startSync. Uses the LAST Kotlin-set start
 * (which honors a recovery cf_birth_height), not a tip-derived guess that would
 * abandon a deep rescan floor. */
static int      g_autoFetchRemembered      = 0;
static uint32_t g_autoFetchStartRemembered = 0;

static void _applyPendingBip158State(void) {
    if (!g_peerManager) return;

    /* ALWAYS apply the sync mode — NOT only when g_pendingSyncModeSet. On an
     * in-process peer-manager recreate (forceReconnect flags it, startSync frees
     * + rebuilds it) the pending flag was already consumed at the cold start, so
     * gating on it left the FRESH manager on its calloc default
     * BR_SYNC_MODE_BLOOM_ONLY (== 0). Post-4.0.0 BLOOM_ONLY is a DEAD mode (the
     * BIP37 download machinery was excised): such a manager dials peers, can't
     * CF-sync them, hits PROTOCOL_TIMEOUT and penalizes every one → wedged at 0
     * peers until a full process restart. g_pendingSyncMode is pinned to
     * COMPACT_FILTERS_ONLY by default and SyncService sets it CF-only before
     * every cold start, so re-applying it on every manager (re)creation is
     * always correct for this CF-only wallet and is what makes the in-process
     * recreate recover instead of wedging. */
    BRPeerManagerSetSyncMode(g_peerManager, (BRSyncMode)g_pendingSyncMode);
    /* Unconditional: install the CF-header persistence callback regardless of
     * which mode lands (the wallet is always CF-only, so this never loses
     * filter-header persistence). */
    BRPeerManagerSetSaveFilterHeaders(g_peerManager, NULL, bridge_saveFilterHeaders);
    /* Same lifetime as the filter-header persistence callback: install the CF
     * scan-ledger persistence hook on every manager (re)creation (Phase 1). */
    BRPeerManagerSetSaveCFLedger(g_peerManager, NULL, bridge_saveCFLedger);
    LOGI("BIP158: applied syncMode=%d (pendingSet=%d)", g_pendingSyncMode, g_pendingSyncModeSet);
    g_pendingSyncModeSet = 0;

    if (g_pendingFilterChain && g_pendingFilterChainLen > 0) {
        BRCompactFilterChain *chain = BRCompactFilterChainDeserialize(g_pendingFilterChain,
                                                                       g_pendingFilterChainLen);
        if (chain) {
            BRPeerManagerSetCompactFilterChain(g_peerManager, chain);
            LOGI("BIP158: applied pending filter chain (%zu bytes)", g_pendingFilterChainLen);
        } else {
            LOGW("BIP158: pending filter chain failed to deserialize");
        }
        free(g_pendingFilterChain);
        g_pendingFilterChain = NULL;
        g_pendingFilterChainLen = 0;
    }

    if (g_pendingAutoFetchEnabled) {
        BRPeerManagerEnableAutoCompactFilterFetch(g_peerManager, g_pendingAutoFetchStart);
        uint32_t actual = BRPeerManagerGetAutoFetchCFiltersStart(g_peerManager);
        if (actual != g_pendingAutoFetchStart) {
            LOGI("BIP158: applied pending auto-fetch — requested %u, clamped to %u (in-memory window)",
                 g_pendingAutoFetchStart, actual);
        } else {
            LOGI("BIP158: applied pending auto-fetch from height %u", actual);
        }
        g_pendingAutoFetchEnabled = 0;
        g_pendingAutoFetchStart = 0;
    }

    /* Sticky re-arm across in-process recreates. The pending block above fires
     * only once (cold start); on a forceReconnect recreate it's a no-op and the
     * fresh manager has autoFetchCFiltersEnabled=0. cfilter fetching is gated on
     * that flag, so a CF-only recreate would connect + advance headers but never
     * fetch cfilters → tx detection stays dark until a full process restart
     * (exactly the DigiDollar "received but never confirmed / balance didn't
     * increment" class). If Kotlin has ever enabled auto-fetch and the fresh
     * manager isn't armed, re-apply the remembered start (honoring any recovery
     * cf_birth_height). The ==0 gate is safe because BRPeerManagerNewEx
     * calloc-zeroes autoFetchCFiltersStart — a freshly created manager never
     * pre-arms auto-fetch — so ==0 uniquely identifies the recreate case. */
    if (g_autoFetchRemembered &&
        (BRSyncMode)g_pendingSyncMode == BR_SYNC_MODE_COMPACT_FILTERS_ONLY &&
        BRPeerManagerGetAutoFetchCFiltersStart(g_peerManager) == 0) {
        BRPeerManagerEnableAutoCompactFilterFetch(g_peerManager, g_autoFetchStartRemembered);
        LOGI("BIP158: recreate — re-armed auto-fetch from remembered start %u", g_autoFetchStartRemembered);
    }
}

static void bridge_saveFilterHeaders(void *info, const BRCompactFilterChain *chain) {
    (void)info;
    if (!chain) return;

    JNIEnv *env = jni_get_env();
    BridgeCallback cb;
    if (!cb_acquire(env, &cb)) {
        LOGD("bridge_saveFilterHeaders: no JNI env or handler, skipping persist");
        return;
    }
    if (!cb.onSaveFilterHeaders) {
        LOGW("bridge_saveFilterHeaders: onSaveFilterHeaders method not found");
        cb_release(env, &cb);
        return;
    }

    size_t need = BRCompactFilterChainSerialize(chain, NULL, 0);
    if (need == 0) { cb_release(env, &cb); return; }
    uint8_t *buf = malloc(need);
    if (!buf) { cb_release(env, &cb); return; }
    size_t got = BRCompactFilterChainSerialize(chain, buf, need);
    if (got != need) { free(buf); cb_release(env, &cb); return; }

    jbyteArray jbuf = (*env)->NewByteArray(env, (jsize)got);
    (*env)->SetByteArrayRegion(env, jbuf, 0, (jsize)got, (jbyte *)buf);
    (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSaveFilterHeaders, jbuf);
    (*env)->DeleteLocalRef(env, jbuf);
    cb_release(env, &cb);
    free(buf);
}

/* CF scan-ledger persistence callback (mirror of bridge_saveFilterHeaders).
 * Fired from inside the manager lock after each cfheaders extend, with a blob
 * already serialized by BRPeerManager. Hands it to Kotlin's onSaveCfLedger([B),
 * which coalesces + persists (same contract as onSaveFilterHeaders). */
static void bridge_saveCFLedger(void *info, const uint8_t *bytes, size_t len) {
    (void)info;
    if (!bytes || len == 0) return;

    JNIEnv *env = jni_get_env();
    BridgeCallback cb;
    if (!cb_acquire(env, &cb)) {
        LOGD("bridge_saveCFLedger: no JNI env or handler, skipping persist");
        return;
    }
    if (!cb.onSaveCfLedger) {
        LOGW("bridge_saveCFLedger: onSaveCfLedger method not found");
        cb_release(env, &cb);
        return;
    }

    jbyteArray jbuf = (*env)->NewByteArray(env, (jsize)len);
    (*env)->SetByteArrayRegion(env, jbuf, 0, (jsize)len, (const jbyte *)bytes);
    (*env)->CallVoidMethod(env, CB_OBJ(cb), cb.onSaveCfLedger, jbuf);
    (*env)->DeleteLocalRef(env, jbuf);
    cb_release(env, &cb);
}

void JNICALL
NativeBridge_setSyncMode(JNIEnv *env, jobject thiz, jint mode) {
    (void)env; (void)thiz;
    PEER_GUARD();
    BRSyncMode m = (BRSyncMode)mode;
    if (!g_peerManager) {
        /* Defer until startSync creates the peer manager. */
        g_pendingSyncMode = mode;
        g_pendingSyncModeSet = 1;
        LOGI("setSyncMode: peer manager not yet created — deferred mode=%d", (int)mode);
        return;
    }
    BRPeerManagerSetSyncMode(g_peerManager, m);
    /* Unconditional (same reasoning as _applyPendingBip158State above): always
     * install the CF-header save callback so persistence never silently
     * depends on which mode got passed in. */
    BRPeerManagerSetSaveFilterHeaders(g_peerManager, NULL, bridge_saveFilterHeaders);
    LOGI("setSyncMode: mode=%d", (int)mode);
    _refreshBridgeStatusMirror();
}

jint JNICALL
NativeBridge_getSyncMode(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)atomic_load_explicit(&g_mirrorSyncMode, memory_order_relaxed);
}

/* The Dandelion setting and capable peers, remembered whether or not a peer manager exists and
 * replayed onto every one startSync creates (B234: SyncService applies both before the manager
 * exists, so dropping them meant a restarted app never stemmed). Guarded by PEER_GUARD. */
static DandelionState g_dandelion = { 0 };

/* Caller holds PEER_GUARD. The manager's own default is enabled with no capable peers; the
 * remembered state replaces it, so "off" holds natively too. */
static void _applyDandelionState(void) {
    if (!g_peerManager) return;
    BRPeerManagerSetDandelionEnabled(g_peerManager, g_dandelion.enabled);
    for (size_t i = 0; i < g_dandelion.count; i++) {
        BRPeerManagerAddDandelionPeer(g_peerManager, g_dandelion.addrs[i]);
    }
    LOGI("Dandelion: applied enabled=%d, %zu capable peer(s)", g_dandelion.enabled, g_dandelion.count);
}

void JNICALL
NativeBridge_setDandelionEnabled(JNIEnv *env, jobject thiz, jboolean enabled) {
    (void)env; (void)thiz;
    PEER_GUARD();
    dandelion_state_set_enabled(&g_dandelion, enabled ? 1 : 0);
    if (g_peerManager) BRPeerManagerSetDandelionEnabled(g_peerManager, enabled ? 1 : 0);
    LOGI("setDandelionEnabled: %d%s", enabled ? 1 : 0, g_peerManager ? "" : " (remembered for the next peer manager)");
}

void JNICALL
NativeBridge_addDandelionPeer(JNIEnv *env, jobject thiz, jstring ipStr) {
    (void)thiz;
    PEER_GUARD();
    if (!ipStr) return;
    const char *ip = (*env)->GetStringUTFChars(env, ipStr, NULL);
    if (!ip) return;
    UInt128 addr;
    if (dandelion_ipv4_mapped(ip, &addr)) {
        int r = dandelion_state_add(&g_dandelion, addr);
        if (r < 0) LOGW("addDandelionPeer: %s not remembered (list full)", ip);
        if (g_peerManager) BRPeerManagerAddDandelionPeer(g_peerManager, addr);
        LOGI("addDandelionPeer: %s", ip);
    }
    (*env)->ReleaseStringUTFChars(env, ipStr, ip);
}

jboolean JNICALL
NativeBridge_hasDandelionPeer(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return JNI_FALSE;
    return BRPeerManagerHasDandelionPeer(g_peerManager) ? JNI_TRUE : JNI_FALSE;
}

jint JNICALL
NativeBridge_getCFChainTipHeight(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)atomic_load_explicit(&g_mirrorCFTip, memory_order_relaxed);
}

/* --- pkg 5.2: filter-header corroboration, observe-only readouts. Lock-free
 * mirrors exactly like getCFChainTipHeight (refreshed by _refreshBridgeStatusMirror);
 * nothing in the wallet decides on them — they are for logcat / Network Info. */
jint JNICALL
NativeBridge_getCFCorroboratedThrough(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)atomic_load_explicit(&g_mirrorCFCorroboratedThrough, memory_order_relaxed);
}

jint JNICALL
NativeBridge_getCFCheckptDisagreeCount(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)atomic_load_explicit(&g_mirrorCFCheckptDisagreeCount, memory_order_relaxed);
}

/* CF scan-ledger observe-only readouts (Phase 1). Both KEEP PEER_GUARD + a
 * g_peerManager null-check: unlike the scalar status accessors above (which now
 * read lock-free bridge mirrors), these dereference g_peerManager->ledger — the
 * hole-ranges getter WALKS ledger structures to coalesce ranges. There is no
 * scalar mirror to read, so the guard that closes the teardown UAF window must
 * stay. Counts are polled at cadence; ranges are pulled occasionally by a human. */

jlongArray JNICALL
NativeBridge_getCfScanLedgerCounts(JNIEnv *env, jobject thiz) {
    (void)thiz;
    PEER_GUARD();
    uint32_t scannedThrough = 0, outstanding = 0, gaveUp = 0, pending = 0;
    if (g_peerManager) {
        BRPeerManagerCFLedgerCounts(g_peerManager, &scannedThrough, &outstanding, &gaveUp, &pending);
    }
    jlong vals[4] = { (jlong)scannedThrough, (jlong)outstanding, (jlong)gaveUp, (jlong)pending };
    jlongArray out = (*env)->NewLongArray(env, 4);
    if (out) (*env)->SetLongArrayRegion(env, out, 0, 4, vals);
    return out;
}

jlongArray JNICALL
NativeBridge_getCfScanLedgerHoleRanges(JNIEnv *env, jobject thiz) {
    (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return (*env)->NewLongArray(env, 0);

    enum { CF_LEDGER_HOLE_RANGES_CAP = 128 };
    uint32_t starts[CF_LEDGER_HOLE_RANGES_CAP];
    uint32_t ends[CF_LEDGER_HOLE_RANGES_CAP];
    size_t n = BRPeerManagerCFLedgerHoleRanges(g_peerManager, starts, ends, CF_LEDGER_HOLE_RANGES_CAP);

    jlongArray out = (*env)->NewLongArray(env, (jsize)(n * 2));
    if (!out) return NULL;
    if (n > 0) {
        jlong *flat = malloc(n * 2 * sizeof(jlong));
        if (!flat) return out; /* empty-ish array on OOM; caller sees length but no data */
        for (size_t i = 0; i < n; i++) {
            flat[i * 2]     = (jlong)starts[i];
            flat[i * 2 + 1] = (jlong)ends[i];
        }
        (*env)->SetLongArrayRegion(env, out, 0, (jsize)(n * 2), flat);
        free(flat);
    }
    return out;
}

jboolean JNICALL
NativeBridge_restoreCfScanLedger(JNIEnv *env, jobject thiz, jbyteArray data) {
    (void)thiz;
    PEER_GUARD();
    if (!g_peerManager || !data) return JNI_FALSE;

    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) return JNI_FALSE;
    jbyte *buf = (*env)->GetByteArrayElements(env, data, NULL);
    if (!buf) return JNI_FALSE;

    int ok = BRPeerManagerCFLedgerRestore(g_peerManager, (const uint8_t *)buf, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);
    LOGI("restoreCfScanLedger: %s (%d bytes)", ok ? "restored" : "rejected", (int)len);
    return ok ? JNI_TRUE : JNI_FALSE;
}

/* CF scan-frontier + abandonment accessors (paced-convoy fetch, Task 1). Same
 * PEER_GUARD + g_peerManager null-check shape as getCfScanLedgerCounts above
 * (these dereference g_peerManager->cfLedger via a locked manager call, so
 * there is no lock-free scalar mirror to read). */

jlong JNICALL
NativeBridge_getLowestNeededHeight(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    return (jlong)BRPeerManagerLowestNeededHeight(g_peerManager);
}

jlong JNICALL
NativeBridge_getAbandonedBelow(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    return (jlong)BRPeerManagerAbandonedBelow(g_peerManager);
}

/* One step of the abandoned-band backfill: retire what resident headers already allow,
 * then request the next stretch of headers under the band. Returns heights retired by
 * THIS call. Driven from Kotlin rather than BRPeerManagerKeepAlive because KeepAlive
 * already holds manager->lock and the step takes it itself — calling it there would
 * deadlock. Driving it from the sync tick also keeps progress observable. */
jlong JNICALL
NativeBridge_backfillAbandonedBandStep(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    return (jlong)BRPeerManagerBackfillAbandonedBandStep(g_peerManager);
}

jlong JNICALL
NativeBridge_getScanLedgerStart(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    return (jlong)BRPeerManagerScanLedgerStart(g_peerManager);
}

jlong JNICALL
NativeBridge_getAbandonedCount(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    return (jlong)BRPeerManagerAbandonedCount(g_peerManager);
}

/* The measurable counterpart to getAbandonedCount. That one derives from
 * (abandonedBelow - start), and the three ledger re-Init paths reset `start` to the new
 * floor, so it reads ZERO right after the largest abandonment event in the system; this
 * one sums the heights the ledger actually reports as dropped and survives the re-Init.
 * Use it — and only it — when judging whether a change reduced abandonment. */
jlong JNICALL
NativeBridge_getAbandonedHeightsTotal(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    return (jlong)BRPeerManagerAbandonedHeightsTotal(g_peerManager);
}

/* Retry-recovery/watchdog ordering signal. Returns 1 while native retry
 * recovery owns the frontier-pinning hole and 0 otherwise. The retry loop is
 * intentionally unbounded for correctness, so destructive watchdog recovery
 * must remain suppressed while this signal is active.
 *
 * LOCKING: BRPeerManagerHasPendingAbandonment takes manager->lock itself. */
jint JNICALL
NativeBridge_getConvoyAbandonmentPending(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    return (jint)BRPeerManagerHasPendingAbandonment(g_peerManager);
}

jboolean JNICALL
NativeBridge_reanchorCompactFilterChainAtFloor(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) {
        LOGI("reanchorCompactFilterChainAtFloor: peer manager not created — ignoring");
        return JNI_FALSE;
    }
    int r = BRPeerManagerReanchorCompactFilterChainAtFloor(g_peerManager);
    if (r) LOGI("reanchorCompactFilterChainAtFloor: re-anchored filter chain at block floor");
    return r ? JNI_TRUE : JNI_FALSE;
}

jint JNICALL
NativeBridge_rerequestHeadersFromTip(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) {
        LOGI("rerequestHeadersFromTip: peer manager not created — ignoring");
        return 0;
    }
    int sent = BRPeerManagerRerequestHeadersFromTip(g_peerManager);
    if (sent > 0) LOGI("rerequestHeadersFromTip: re-requested headers from %d peer(s)", sent);
    return (jint)sent;
}

jbyteArray JNICALL
NativeBridge_getCompactFilterChain(JNIEnv *env, jobject thiz) {
    (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return NULL;

    const BRCompactFilterChain *chain = BRPeerManagerGetCompactFilterChain(g_peerManager);
    if (!chain) return NULL;

    size_t need = BRCompactFilterChainSerialize(chain, NULL, 0);
    if (need == 0) return NULL;
    uint8_t *buf = malloc(need);
    if (!buf) return NULL;
    size_t got = BRCompactFilterChainSerialize(chain, buf, need);
    if (got != need) { free(buf); return NULL; }

    jbyteArray jbuf = (*env)->NewByteArray(env, (jsize)got);
    (*env)->SetByteArrayRegion(env, jbuf, 0, (jsize)got, (jbyte *)buf);
    free(buf);
    return jbuf;
}

jboolean JNICALL
NativeBridge_setCompactFilterChain(JNIEnv *env, jobject thiz, jbyteArray data) {
    (void)thiz;
    PEER_GUARD();
    if (!data) return JNI_FALSE;

    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) return JNI_FALSE;
    jbyte *buf = (*env)->GetByteArrayElements(env, data, NULL);
    if (!buf) return JNI_FALSE;

    if (!g_peerManager) {
        /* Defer — store a copy until the peer manager is created in startSync. */
        if (g_pendingFilterChain) { free(g_pendingFilterChain); }
        g_pendingFilterChain = (uint8_t *)malloc((size_t)len);
        if (!g_pendingFilterChain) {
            (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);
            LOGW("setCompactFilterChain: out of memory storing pending chain");
            return JNI_FALSE;
        }
        memcpy(g_pendingFilterChain, buf, (size_t)len);
        g_pendingFilterChainLen = (size_t)len;
        (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);
        LOGI("setCompactFilterChain: peer manager not yet created — deferred (%d bytes)", (int)len);
        return JNI_TRUE;
    }

    BRCompactFilterChain *chain = BRCompactFilterChainDeserialize((const uint8_t *)buf, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);
    if (!chain) {
        LOGW("setCompactFilterChain: deserialize failed (len=%d)", (int)len);
        return JNI_FALSE;
    }

    BRPeerManagerSetCompactFilterChain(g_peerManager, chain);
    LOGI("setCompactFilterChain: restored chain (%d bytes)", (int)len);
    return JNI_TRUE;
}

jlong JNICALL
NativeBridge_requestCompactFilters(JNIEnv *env, jobject thiz,
                                                                jlong startHeight, jlong stopHeight) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    if (startHeight < 0 || stopHeight < 0) return 0;
    size_t n = BRPeerManagerRequestCompactFilters(g_peerManager,
                                                  (uint32_t)startHeight, (uint32_t)stopHeight);
    return (jlong)n;
}

void JNICALL
NativeBridge_enableAutoCompactFilterFetch(JNIEnv *env, jobject thiz,
                                                                       jlong startHeight) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (startHeight < 0) startHeight = 0;
    /* Remember the request so a later in-process manager recreate re-arms it
     * (see _applyPendingBip158State). */
    g_autoFetchRemembered = 1;
    g_autoFetchStartRemembered = (uint32_t)startHeight;
    if (!g_peerManager) {
        g_pendingAutoFetchEnabled = 1;
        g_pendingAutoFetchStart = (uint32_t)startHeight;
        LOGI("enableAutoCompactFilterFetch: peer manager not yet created — deferred startHeight=%ld",
             (long)startHeight);
        return;
    }
    BRPeerManagerEnableAutoCompactFilterFetch(g_peerManager, (uint32_t)startHeight);
    LOGI("enableAutoCompactFilterFetch: startHeight=%ld", (long)startHeight);
}

void JNICALL
NativeBridge_disableAutoCompactFilterFetch(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    /* Forget the sticky state so a subsequent recreate does NOT re-arm auto-fetch
     * after an intentional disable. */
    g_autoFetchRemembered = 0;
    g_autoFetchStartRemembered = 0;
    if (!g_peerManager) return;
    BRPeerManagerDisableAutoCompactFilterFetch(g_peerManager);
    LOGI("disableAutoCompactFilterFetch");
}

/* Resume cursor reconciliation (paced-convoy fetch, Task 4, spec Part
 * B1-resume). Call exactly once, right after restoreCfScanLedger, so the
 * forward-fetch cursor (armed at birthHeight-1 by enableAutoCompactFilterFetch,
 * BEFORE the ledger restore) catches up to the restored scan frontier instead of
 * re-requesting already-scanned history on the next forward-fetch tick. Returns
 * the resulting cursor (post-snap) so the Kotlin caller can log before/after
 * without a second round-trip. */
jlong JNICALL
NativeBridge_snapAutoFetchThroughToScanFrontier(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) {
        LOGI("snapAutoFetchThroughToScanFrontier: peer manager not created — ignoring");
        return 0;
    }
    BRPeerManagerSnapAutoFetchThroughToScanFrontier(g_peerManager);
    uint32_t cursor = BRPeerManagerGetAutoFetchCFiltersThrough(g_peerManager);
    LOGI("snapAutoFetchThroughToScanFrontier: cursor now %u", cursor);
    return (jlong)cursor;
}

/* Runtime-readable convoy constants (paced-convoy spec Part C, fix-wave I-3).
 * CF_CONVOY_WINDOW / CF_CONVOY_REARM_MAX used to be HAND-MIRRORED in
 * Bip158WatchdogPolicy.kt with no build-time check, while the spec's own tuning
 * signal tells the operator to raise CF_CONVOY_REARM_MAX in the C header — which
 * would have left the Kotlin suppression bound releasing early and escalating the
 * tip-stall watchdog into a still-productive valve. These two accessors let Kotlin
 * DERIVE both values, so there is no second copy to drift.
 *
 * No PEER_GUARD and no g_peerManager access: these are pure constant readers, so
 * they are valid before the peer manager exists (and cannot deadlock anything). */
jint JNICALL
NativeBridge_getConvoyWindow(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)BRPeerManagerConvoyWindow();
}

jint JNICALL
NativeBridge_getConvoyRearmMax(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)BRPeerManagerConvoyRearmMax();
}

/* Read back the current forward-fetch cursor (autoFetchCFiltersThrough), for
 * before/after logging around snapAutoFetchThroughToScanFrontier above. */
jlong JNICALL
NativeBridge_getAutoFetchCFiltersThrough(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    PEER_GUARD();
    if (!g_peerManager) return 0;
    return (jlong)BRPeerManagerGetAutoFetchCFiltersThrough(g_peerManager);
}

/* ---------- TX-QUEUE (PR 4): "history complete" and the bridge's rescan ----------
 *
 * The send gate (BRSendGate.h) is closed in a new wallet object until the platform says the wallet's
 * history is complete (TX-CORE-4). Kotlin says so only behind SyncTip.atTip() and with no account scan
 * owed (SendHistory.kt); these two are its native half. */

/* 1 while the bridge runs the rescan it starts after a first sync (condition 4 of SyncTip.atTip()). */
jboolean JNICALL
NativeBridge_isBridgeRescanning(JNIEnv *env, jobject thiz)
{
    (void)env; (void)thiz;
    return g_isRescanning ? JNI_TRUE : JNI_FALSE;
}

/* Sets "history complete" on the wallet in memory. Refused (JNI_FALSE, nothing changed) with no wallet,
 * and while the bridge is in its rescan with the flag still off: a second lock behind SyncTip.atTip()
 * (design 5.2). JNI_TRUE when the flag is on after the call. */
jboolean JNICALL
NativeBridge_setSendHistoryComplete(JNIEnv *env, jobject thiz)
{
    (void)env; (void)thiz;
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    if (!g_wallet) return JNI_FALSE;
    if (BRWalletHistoryComplete(g_wallet)) return JNI_TRUE;
    if (g_isRescanning) {
        LOGW("setSendHistoryComplete: the bridge is in its rescan; history complete stays off");
        return JNI_FALSE;
    }
    BRWalletSetHistoryComplete(g_wallet);
    LOGI("setSendHistoryComplete: history complete; the send gate may open");
    return JNI_TRUE;
}
