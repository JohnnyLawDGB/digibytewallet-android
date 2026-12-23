/*
 * jni_bridge.h
 *
 * Shared header for the clean JNI bridge (Task 3).
 * Common includes, logging macros, and global state declarations.
 */

#ifndef JNI_BRIDGE_H
#define JNI_BRIDGE_H

#include <jni.h>
#include <android/log.h>
#include <string.h>
#include <stdlib.h>
#include <stdint.h>
#include <time.h>
#include <pthread.h>
#include <stdatomic.h>
#include <sys/time.h>

/* C core headers */
#include "BRWallet.h"
#include "BRPeerManager.h"
#include "BRTransaction.h"
#include "BRKey.h"
#include "BRAddress.h"
#include "BRBIP39Mnemonic.h"
#include "BRBIP39WordsEn.h"
#include "BRBIP32Sequence.h"
#include "BRInt.h"
#include "BRCrypto.h"
#include "BRChainParams.h"
#include "BRMerkleBlock.h"
#include "BRDigiId.h"

/* ---------- Logging macros ---------- */

#define LOG_TAG "DGB-JNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ---------- Global state ---------- */

/* Cached JVM pointer — set in JNI_OnLoad */
extern JavaVM *g_jvm;

/* jni_registry.c: binds NativeBridge's natives; 0 on success. Called once from JNI_OnLoad. */
int dgb_register_natives(JNIEnv *env);

/* Wallet and peer manager — owned by the C core, managed by jni_wallet.c / jni_peer.c */
extern BRWallet     *g_wallet;
extern BRPeerManager *g_peerManager;

/* ---------- Peer manager concurrency guard ----------
 *
 * g_peerManager is created, freed, and read from many threads: MainActivity
 * onResume reconnect, SyncService's 10s keepalive, WalletViewModel pull-to-
 * refresh wake-up, SyncWorker, the BIP158 watchdog, and the tx broadcast /
 * Dandelion-stem path. startSync() tears the manager down (BRPeerManagerFree)
 * and rebuilds it; without serialization a concurrent caller dereferences a
 * pointer another thread is mid-free on → use-after-free / double-free →
 * native SIGSEGV. Every JNI entry point that touches g_peerManager holds this
 * recursive lock for its whole body via PEER_GUARD().
 *
 * IMPORTANT: the BRPeerManager callbacks (bridge_syncStarted / syncStopped /
 * txStatusUpdate) run on the manager's OWN peer threads and MUST NOT take this
 * lock. BRPeerManagerFree() joins those threads while a JVM thread holds the
 * lock, so a lock attempt inside a callback would deadlock. At 0 peers no peer
 * threads exist, which is exactly the reported crash window — pure JVM-thread
 * contention, fully closed here.
 *
 * Initialized recursive in JNI_OnLoad (jni_wallet.c). */
extern pthread_mutex_t g_peerManagerMutex;

/* Who holds g_peerManagerMutex, and since when. Globals (defined in jni_wallet.c beside the
 * mutex) so a thread BLOCKED on the guard can still report the holder: answering must take no
 * lock and dereference no manager pointer.
 *
 * THIS IS A DIFFERENT LOCK FROM manager->lock, and conflating the two cost real time on
 * 2026-08-06. The [CF-SLOW] profiler and BRPeerManagerLockHeldMs instrument manager->lock, which
 * was cycling normally the whole time (readout: "_peerRelayedBlock:2235 held 0.0s") while
 * keepAlivePeers sat wedged for THIRTY-ONE MINUTES on THIS mutex. Instrumenting the healthy lock
 * produced confident and completely useless data.
 *
 * Recursive mutex, so depth is tracked: only the OUTERMOST acquire stamps the holder and only the
 * outermost release clears it. Without that, a nested PEER_GUARD would overwrite the identity of
 * the frame that actually entered, and an inner release would falsely report the lock as free. */
extern _Atomic double       g_peerGuardSinceMs;
extern const char * _Atomic g_peerGuardFn;
extern _Atomic int          g_peerGuardLine;
extern _Atomic int          g_peerGuardDepth;

double bridge_now_ms(void);

/* Milliseconds g_peerManagerMutex has been held right now, 0 if free. Takes NO lock. */
static inline double peer_guard_held_ms(const char **outFn, int *outLine) {
    double since = atomic_load_explicit(&g_peerGuardSinceMs, memory_order_relaxed);
    if (outFn)   *outFn   = atomic_load_explicit(&g_peerGuardFn, memory_order_relaxed);
    if (outLine) *outLine = atomic_load_explicit(&g_peerGuardLine, memory_order_relaxed);
    if (since <= 0.0) return 0.0;
    return bridge_now_ms() - since;
}

static inline void _peerManagerUnlock(int *guard) {
    (void)guard;
    if (atomic_fetch_sub_explicit(&g_peerGuardDepth, 1, memory_order_relaxed) == 1) {
        atomic_store_explicit(&g_peerGuardSinceMs, 0.0, memory_order_relaxed);
    }
    pthread_mutex_unlock(&g_peerManagerMutex);
}

static inline int _peerGuardStamp(void) {
    if (atomic_fetch_add_explicit(&g_peerGuardDepth, 1, memory_order_relaxed) == 0) {
        atomic_store_explicit(&g_peerGuardSinceMs, bridge_now_ms(), memory_order_relaxed);
    }
    return 0;
}

/* Acquire g_peerManagerMutex for the rest of the enclosing scope. The cleanup
 * attribute (Clang/NDK) releases it on EVERY return path, so the many early
 * `return`s in the guarded functions can't leak the lock. */
#define PEER_GUARD() \
    int _peerGuard __attribute__((cleanup(_peerManagerUnlock), unused)) = \
        (pthread_mutex_lock(&g_peerManagerMutex), \
         atomic_store_explicit(&g_peerGuardFn, __func__, memory_order_relaxed), \
         atomic_store_explicit(&g_peerGuardLine, __LINE__, memory_order_relaxed), \
         _peerGuardStamp())

/* ---------- Wallet pointer guard (4.1.2 row 6, N7) ----------
 *
 * createWalletFromBytes / restoreWalletFromBytes free g_wallet and install a new one while holding
 * PEER_GUARD. JNI entry points that read g_wallet without PEER_GUARD -- balance, addresses, quotes,
 * signing, transaction details, many from the UI thread -- could read the old wallet as it was freed.
 * They take WALLET_READ_GUARD() instead: a shared lock, so readers never wait on each other or on a
 * slow peer-manager hold, and only the swap itself (write side, held from the free to the new
 * wallet's assignment) excludes them. A reader never takes PEER_GUARD inside the read guard (the swap
 * holds PEER_GUARD and then waits for the write side); wallet_read_guard_kat gates both rules.
 * WALLET_READ_GUARD_UNFIXED compiles the guard out for that KAT's red arm. */
extern pthread_rwlock_t g_walletRwLock;
static inline void _walletReadUnlock(int *guard) { (void)guard; pthread_rwlock_unlock(&g_walletRwLock); }
#ifdef WALLET_READ_GUARD_UNFIXED
#define WALLET_READ_GUARD() ((void)0)
#define WALLET_TRY_READ() 0
#else
/* 1 when the wallet read lock was taken without waiting; the caller unlocks it. */
#define WALLET_TRY_READ() (pthread_rwlock_tryrdlock(&g_walletRwLock) == 0)
#define WALLET_READ_GUARD() \
    int _walletReadGuard __attribute__((cleanup(_walletReadUnlock), unused)) = \
        (pthread_rwlock_rdlock(&g_walletRwLock), 0)
#endif

/* Session seed — managed by jni_wallet.c, accessed via functions below.
 * g_seed is static to jni_wallet.c — no direct extern access. */
int seed_is_valid(void);
int seed_sign_transaction(BRWallet *wallet, BRTransaction *tx, int forkId);
int seed_derive_key(BRKey *outKey, uint32_t chain, uint32_t index);
/* TX-QUEUE, Cancel this send: the one seed read of the cancel (jni_wallet.c). `entry` is
 * BRPeerManagerCancelSend; its one caller is NativeBridge_cancelSend (cancel_send_kat). */
typedef BRCancelSendResult (*cancel_send_entry_fn)(BRPeerManager *manager, UInt256 txHash, uint64_t approvedFee,
                                                   uint64_t approvedAmount, const UInt256 approvedLater[],
                                                   size_t approvedLaterCount, const void *seed, size_t seedLen,
                                                   const BRCancelSendPlatform *platform, BRTransaction **cancelOut,
                                                   UInt256 **removedOut, size_t *removedCountOut);
BRCancelSendResult seed_cancel_send(cancel_send_entry_fn entry, BRPeerManager *manager, UInt256 txHash,
                                    uint64_t approvedFee, uint64_t approvedAmount, const UInt256 approvedLater[],
                                    size_t approvedLaterCount, const BRCancelSendPlatform *platform,
                                    BRTransaction **cancelOut, UInt256 **removedOut, size_t *removedCountOut);
/* Digi-ID per-site identity through the core's BRDigiId.h (Coinomi design step 2, task A2): the
 * identity of uri[0, uriLen) at account index 0 under `root`, from g_seed. Both write a
 * NUL-terminated answer into out[0, outCap) and return 1, or return 0 with out[0] NUL: locked, an
 * unknown root, no uri, or a buffer too small (BR_DIGIID_ANSWER_CAPACITY and
 * BR_DIGIID_ADDRESS_CAPACITY always suffice). The key is wiped inside the header on every path.
 *   seed_digiid_sign_site     "<address>|<base64 signature>" over msg[0, msgLen) (BRDigiIdSignSite)
 *   seed_digiid_site_address  the P2PKH address alone, nothing signed (BRDigiIdAddress, hasUri 1)
 * Multi-wallet B3 later gives each a ctx first argument. */
int seed_digiid_sign_site(char *out, size_t outCap, BRDigiIdRoot root, const uint8_t *msg, size_t msgLen,
                          const char *uri, size_t uriLen);
int seed_digiid_site_address(char *out, size_t outCap, BRDigiIdRoot root, const char *uri, size_t uriLen);
void seed_zero(void);

/* Comparison arms of digiid_core_kat's NATIVES leg (the choice-driven Digi-ID natives in
 * jni_wallet_sign.c and the two accessors above), tested by VALUE as a set of bits. Unset or =0 is
 * what ships; nothing but the host KAT sets it.
 *   1   the address native passes DIGIBYTE whatever root the choice named
 *   2   the sign native does (1 and 2 together: two natives wired to different roots, showing one
 *       address and signing with another)
 *   4   a DigiScope host whose wallet is SITE takes the shared path
 *   8   the two properties are swapped at the BRDigiIdChooseIdentity call
 *   16  a locked session still derives (the per-site path's seed check is gone)
 *   32  a callback that names another host than `host` is accepted (the two are not cross-checked)
 *   64  the sign native signs with the request's own callback, not the URI the choice named */
#ifndef DIGIID_BRIDGE_UNFIXED
#define DIGIID_BRIDGE_UNFIXED 0
#endif
#define DIGIID_BRIDGE_RED_ADDRESS_ROOT_DIGIBYTE 1
#define DIGIID_BRIDGE_RED_SIGN_ROOT_DIGIBYTE    2
#define DIGIID_BRIDGE_RED_SITE_TAKES_SHARED     4
#define DIGIID_BRIDGE_RED_PROPERTIES_SWAPPED    8
#define DIGIID_BRIDGE_RED_LOCKED_DERIVES        16
#define DIGIID_BRIDGE_RED_HOST_UNCHECKED        32
#define DIGIID_BRIDGE_RED_SIGNS_REQUEST_URI     64

/* Master public key — derived once from seed */
extern BRMasterPubKey g_mpk;
extern int            g_mpkValid;

/* Wallet creation timestamp — used to pick the right sync checkpoint.
 * Set by createWallet (current time) or recoverWallet (user-provided). */
extern uint32_t g_walletCreationTime;

/* Flag: set to 1 when createWallet/recoverWallet is called (and by forceReconnect), so
 * startSync knows to recreate the peer manager. A request, not a statement about the wallet:
 * forceReconnect sets it while the manager still holds the current g_wallet. */
extern int g_peerManagerNeedsRecreate;

/* Flag: 1 from the first moment g_wallet stops being the wallet g_peerManager was built with
 * (createWalletFromBytes / recoverWalletFromBytes set it BEFORE they free the old wallet) until
 * startSync has rebuilt the manager on the current g_wallet (cleared where the new manager is
 * created). While it is set, a wallet-side removal must name only g_wallet: the manager's
 * removal would act on a wallet that is not this one. Distinct from g_peerManagerNeedsRecreate so
 * a plain reconnect request does not switch the removal off the manager-locked path. Guarded by
 * PEER_GUARD, as g_peerManager is. */
extern int g_walletSwapped;

/* jni_transaction_persist.c: the records loadSerializedTransactions parsed for the disk restore. Once
 * restoreWalletFromBytes has built a wallet from them the bridge keeps no pointer to any of them; creating a
 * wallet or recovering one from a phrase drops a pending load, so no wallet is built from another's. */
void saved_transactions_release_after_build(BRWallet *wallet);
void saved_transactions_discard(void);

/* The callback handler (NativeCallback) and its method IDs are private to jni_peer.c (g_cb there,
 * JNI-CB-HANDLER): a callback reaches the handler only through cb_acquire/cb_release. */

/* ---------- Helper functions ---------- */

/* The "<vout>|<satoshis>|<scriptHex>" listing of tx's outputs as a String[] (jni_asset.c). Parsing is
 * the caller's: outside bytes are read with BRTransactionParseSigned (jni_asset.c), the wallet's own
 * unsigned draft with BRTransactionParse (jni_transaction.c). who names the caller in the log. */
jobjectArray bridge_transaction_outputs(JNIEnv *env, const BRTransaction *tx, const char *who);

/* Get JNIEnv for the current thread, attaching if necessary. */
static inline JNIEnv *jni_get_env(void) {
    if (!g_jvm) return NULL;
    JNIEnv *env;
    int status = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        status = (*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL);
        if (status != JNI_OK) return NULL;
    }
    return env;
}

/* Secure memory zeroing — guaranteed not optimized away.
 * explicit_bzero is provided by Bionic (Android libc) since API 17
 * and is explicitly defined to be non-optimizable by the compiler/LTO. */
static inline void secure_zero(void *ptr, size_t len) {
    /* Volatile write + compiler barrier — safe against LTO.
     * memset_s (C11) and explicit_bzero are not reliably available
     * across all NDK versions, so we use the proven volatile + barrier pattern. */
    volatile uint8_t *p = (volatile uint8_t *)ptr;
    while (len--) *p++ = 0;
    __asm__ __volatile__("" ::: "memory");  /* compiler barrier — prevents LTO elision */
}

#endif /* JNI_BRIDGE_H */
