/*
 * jni_wallet.c
 *
 * JNI bridge for wallet operations: mnemonic generation, wallet creation,
 * session management, address derivation, balance, and address validation.
 *
 * All JNI function names match app.aroundtheblock.wallet.core.bridge.NativeBridge.
 */

#include "jni_bridge.h"
#include "coin_reservation.h"
#include "spend_guard.h"
#include "signed_spend_gate.h"
#include "wallet_spend_gate.h"
#include "BRNetwork.h"
#include "BRDigiDollar.h"
#include "BRWalletFilterElements.h"
#include "BRWalletOpen.h"
#include "BROutpointClassify.h"   /* BRWalletSpentOutpoints */
#include "tx_details_format.h"
#include "tx_rows_list.h"

/* ---------- Global state definitions ---------- */

JavaVM       *g_jvm          = NULL;
BRWallet     *g_wallet       = NULL;
BRPeerManager *g_peerManager = NULL;
pthread_mutex_t g_peerManagerMutex;  /* recursive; initialized in JNI_OnLoad. Guards all g_peerManager access — see PEER_GUARD in jni_bridge.h */
pthread_rwlock_t g_walletRwLock = PTHREAD_RWLOCK_INITIALIZER;   /* jni_bridge.h: WALLET_READ_GUARD */

/* PEER_GUARD holder tracking — see jni_bridge.h. Answers "who holds g_peerManagerMutex and for
 * how long" WITHOUT taking any lock, so a thread already blocked on the guard can report it. */
_Atomic double       g_peerGuardSinceMs = 0.0;
const char * _Atomic g_peerGuardFn      = NULL;
_Atomic int          g_peerGuardLine    = 0;
_Atomic int          g_peerGuardDepth   = 0;

double bridge_now_ms(void) {
    struct timeval tv;
    gettimeofday(&tv, NULL);
    return (double)tv.tv_sec * 1000.0 + (double)tv.tv_usec / 1000.0;
}
/* The session seed. Every read and every write of g_seed and g_seedValid holds g_seedLock, and goes
 * through one of three functions below: seed_install (create/restore), seed_zero (lock, wipe) and
 * seed_snapshot (every reader). A reader never derives from g_seed itself: it copies it under the
 * lock, derives from the copy and zeroes it. So a sign that races a lock either took its copy before
 * the clear (signs with the intact seed) or after it (refuses); it never sees bytes being zeroed or
 * overwritten.
 *
 * Lock order: g_seedLock is a LEAF. Nothing runs while it is held but memcpy/secure_zero, so it nests
 * inside PEER_GUARD and WALLET_READ_GUARD and never the other way round, and no derivation or signing
 * runs under it. seed_read_lock_kat gates the rule.
 * SEED_READ_LOCK_UNFIXED compiles the lock out for that KAT's red arm only; SEED_LOCK_SEAM gives the
 * KAT a hook between seed_snapshot's validity check and its copy. Neither is set in any app build. */
static uint8_t  g_seed[64];
static int      g_seedValid = 0;
static pthread_mutex_t g_seedLock = PTHREAD_MUTEX_INITIALIZER;
#ifdef SEED_READ_LOCK_UNFIXED
#define SEED_LOCK()   ((void)0)
#define SEED_UNLOCK() ((void)0)
#else
#define SEED_LOCK()   pthread_mutex_lock(&g_seedLock)
#define SEED_UNLOCK() pthread_mutex_unlock(&g_seedLock)
#endif
#ifdef SEED_LOCK_SEAM
void seed_lock_seam(void);   /* defined by seed_read_lock_kat only */
#define SEED_SEAM() seed_lock_seam()
#else
#define SEED_SEAM() ((void)0)
#endif

/* Copy the seed into out[64] under the lock. 1: out holds the seed, and the caller secure_zeroes it.
 * 0: the session is locked, and out is zeroed. */
static int seed_snapshot(uint8_t out[64]) {
    SEED_LOCK();
    int valid = g_seedValid;
    if (valid) {
        SEED_SEAM();
        memcpy(out, g_seed, 64);
    }
    SEED_UNLOCK();
    if (!valid) secure_zero(out, 64);
    return valid;
}

/* Install a new session seed (create/restore). */
static void seed_install(const uint8_t seed[64]) {
    SEED_LOCK();
    memcpy(g_seed, seed, 64);
    g_seedValid = 1;
    SEED_UNLOCK();
}

BRMasterPubKey g_mpk;
int           g_mpkValid     = 0;
uint32_t      g_walletCreationTime = 0;
int           g_peerManagerNeedsRecreate = 0;
int           g_walletSwapped = 0;   /* see jni_bridge.h */

/* ---------- JNI_OnLoad ---------- */

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;

    /* Recursive mutex serializing every g_peerManager access across the bridge
     * (jni_peer.c / jni_transaction.c / jni_wallet.c). Recursive so a future
     * nested guarded call on the same thread can't self-deadlock. */
    pthread_mutexattr_t attr;
    pthread_mutexattr_init(&attr);
    pthread_mutexattr_settype(&attr, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(&g_peerManagerMutex, &attr);
    pthread_mutexattr_destroy(&attr);

    /* Bind NativeBridge's natives (jni_registry.c). A failure here is a Kotlin/C mismatch:
     * failing the load turns it into one clear error at startup instead of an
     * UnsatisfiedLinkError on whichever method drifted, whenever it is first called. */
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK || !env) {
        LOGE("JNI_OnLoad: no JNIEnv");
        return JNI_ERR;
    }
    if (dgb_register_natives(env) != 0) {
        LOGE("JNI_OnLoad: native registration failed — see the JNI registry lines above");
        return JNI_ERR;
    }

    LOGI("JNI_OnLoad: core-lib loaded, JVM cached");
    return JNI_VERSION_1_6;
}

/* ---------- generateMnemonic ---------- */

jstring JNICALL
NativeBridge_generateMnemonic(JNIEnv *env, jobject thiz, jint entropyBits) {
    (void)thiz;

    /* Validate entropy: BIP39 supports 128, 160, 192, 224, 256 bits */
    if (entropyBits < 128 || entropyBits > 256 || (entropyBits % 32) != 0) {
        LOGW("generateMnemonic: invalid entropyBits=%d", entropyBits);
        return NULL;
    }

    size_t entropyLen = (size_t)(entropyBits / 8);
    uint8_t entropy[32]; /* max 256 bits = 32 bytes */

    /* Generate cryptographic random entropy */
    /* BRRand is NOT cryptographic — use /dev/urandom directly */
    FILE *f = fopen("/dev/urandom", "rb");
    if (!f) {
        LOGE("generateMnemonic: failed to open /dev/urandom");
        return NULL;
    }
    size_t read = fread(entropy, 1, entropyLen, f);
    fclose(f);
    if (read != entropyLen) {
        LOGE("generateMnemonic: short read from /dev/urandom");
        secure_zero(entropy, sizeof(entropy));
        return NULL;
    }

    /* Encode entropy to BIP39 mnemonic */
    size_t phraseLen = BRBIP39Encode(NULL, 0, BRBIP39WordsEn, entropy, entropyLen);
    if (phraseLen == 0) {
        LOGE("generateMnemonic: BRBIP39Encode returned 0");
        secure_zero(entropy, sizeof(entropy));
        return NULL;
    }

    char phrase[phraseLen];
    BRBIP39Encode(phrase, sizeof(phrase), BRBIP39WordsEn, entropy, entropyLen);

    /* Zero entropy immediately */
    secure_zero(entropy, sizeof(entropy));

    jstring result = (*env)->NewStringUTF(env, phrase);

    /* Zero the phrase buffer */
    secure_zero(phrase, sizeof(phrase));

    LOGD("generateMnemonic: generated %d-bit mnemonic", entropyBits);
    return result;
}

/* ---------- isValidMnemonic ----------
 * Validates a BIP39 recovery phrase including the checksum (the last word
 * encodes a checksum over the entropy). Returns false for phrases that are the
 * right length and use real wordlist words but fail the checksum — the exact
 * case where a typo'd/made-up phrase would otherwise be accepted, build no
 * wallet, and leave sync stuck at "Connecting" forever. Lets the UI reject it
 * at input time. Does NOT create or touch any wallet state. */
jboolean JNICALL
NativeBridge_isValidMnemonic(JNIEnv *env, jobject thiz, jstring phrase) {
    (void)thiz;
    if (!phrase) return JNI_FALSE;
    const char *phraseChars = (*env)->GetStringUTFChars(env, phrase, NULL);
    if (!phraseChars) return JNI_FALSE;
    int valid = BRBIP39PhraseIsValid(BRBIP39WordsEn, phraseChars);
    (*env)->ReleaseStringUTFChars(env, phrase, phraseChars);
    return valid ? JNI_TRUE : JNI_FALSE;
}

/* ---------- setNetwork ----------
 * Runtime mainnet/testnet selection. MUST be called before any wallet or
 * peer-manager creation — BRSetNetwork() flips the process-global consulted
 * by BRAddress/BRKey (address version bytes) and by the peer-manager's
 * BRChainParams selection (jni_peer.c). Defaults to mainnet (isTestnet=0)
 * inside the C core itself (BRNetwork.c g_isTestnet = 0), so an app that
 * never calls this — or calls it with false — behaves exactly as before this
 * function existed. */
void JNICALL
NativeBridge_setNetwork(JNIEnv *env, jobject thiz, jboolean isTestnet) {
    (void)env;
    (void)thiz;
    BRSetNetwork(isTestnet ? 1 : 0);
    LOGI("setNetwork: isTestnet=%d", isTestnet ? 1 : 0);
}

/*
 * OPTIONAL BIP39 passphrase (the "12+1 / 24+1" word).
 *
 * BRBIP39DeriveKey builds its PBKDF2 salt as a stack VLA sized by the passphrase:
 *
 *     char salt[strlen("mnemonic") + strlen(passphrase) + 1];
 *
 * so an unbounded passphrase is a stack overflow. The Kotlin layer caps the length and NFKD-
 * normalises (BRBIP39DeriveKey does neither — its header states normalisation is the caller's
 * job), but native must not depend on a caller staying honest, so the bound is enforced here too.
 *
 * A NULL or empty passphrase yields salt "mnemonic", which is exactly what every wallet created
 * before this feature derived — absent and empty must stay the same wallet.
 */
#define PASSPHRASE_MAX 128

/* Copy the passphrase out of a jbyteArray into a buffer we own.
 *
 * A jbyteArray rather than a jstring, matching the mnemonic. `GetStringUTFChars` hands back a
 * pointer the VM may or may not own, cannot be zeroed safely (writing through a JNI pointer we do
 * not own is exactly the bug jni_seed_buffer.h exists to prevent), and on the Kotlin side forces
 * the secret to live in an immutable String that can never be wiped. Bytes can be wiped on both
 * sides of the boundary.
 *
 * Returns 1 on success (out is NUL-terminated), 0 if the passphrase is too long. JNI_ABORT on
 * release: we only ever read, so there is nothing to write back.
 */
static int passphrase_copy(JNIEnv *env, jbyteArray passphrase, char *out, size_t outSize) {
    out[0] = '\0';
    if (!passphrase) return 1;

    const jsize len = (*env)->GetArrayLength(env, passphrase);
    if (len < 0 || (size_t)len >= outSize) {
        /* Deliberately does NOT log the length. It is an attribute of a secret, and Kotlin
         * already rejects over-long values before reaching here — this is the backstop. */
        LOGW("passphrase rejected: too long");
        return 0;
    }
    if (len > 0) {
        (*env)->GetByteArrayRegion(env, passphrase, 0, len, (jbyte *)out);
    }
    out[len] = '\0';
#ifndef BIP39_NUL_UNFIXED
    /* The derivation reads the passphrase as a C string: an embedded NUL would derive the wallet of the
     * part before it (4.1.2 row 25). Refused, never truncated -- Kotlin refuses it first; this is the
     * backstop. */
    if (len > 0 && memchr(out, 0, (size_t)len) != NULL) {
        secure_zero(out, outSize);
        LOGW("passphrase rejected: contains a NUL");
        return 0;
    }
#endif
    return 1;
}

/* NULL for an empty passphrase, so absent and "" derive identically. */
static const char *passphrase_or_null(const char *buf) {
    return (buf && buf[0] != '\0') ? buf : NULL;
}

/* ---------- createWalletFromBytes ---------- */

jboolean JNICALL
NativeBridge_createWalletFromBytes(JNIEnv *env, jobject thiz,
                                                                  jbyteArray phraseBytes,
                                                                  jbyteArray passphrase) {
    (void)thiz;
    /* The swap of g_wallet is serialised with every other user of the pair (g_wallet,
     * g_peerManager): a publish or removal on another JNI thread cannot interleave with it.
     * Peer threads never take this guard, so there is no lock-order question; the cost is that a
     * create may wait behind a startSync's bounded disconnect wait. */
    PEER_GUARD();

    /* A wallet is never built from records loaded for another one: creating a wallet first drops any
     * pending load, so no later restore can build from it. (-DSAVED_TX_PENDING_LOAD_UNFIXED, the host
     * KAT's comparison arm only, keeps it.) */
#ifndef SAVED_TX_PENDING_LOAD_UNFIXED
    saved_transactions_discard();
#endif

    if (!phraseBytes) {
        LOGW("createWalletFromBytes: phraseBytes is null");
        return JNI_FALSE;
    }

    jsize phraseLen = (*env)->GetArrayLength(env, phraseBytes);
    if (phraseLen <= 0 || phraseLen > 1024) {
        LOGW("createWalletFromBytes: invalid length=%d", phraseLen);
        return JNI_FALSE;
    }

    /* Copy phrase bytes to a null-terminated C string on the stack */
    char phraseChars[phraseLen + 1];
    (*env)->GetByteArrayRegion(env, phraseBytes, 0, phraseLen, (jbyte *)phraseChars);
    phraseChars[phraseLen] = '\0';

    if (!BRBIP39PhraseIsValid(BRBIP39WordsEn, phraseChars)) {
        LOGW("createWalletFromBytes: invalid BIP39 phrase");
        secure_zero(phraseChars, sizeof(phraseChars));
        return JNI_FALSE;
    }

    /* The passphrase is copied HERE, not at function entry.
     *
     * It used to be read at the top, which left three `return JNI_FALSE` paths between the copy
     * and the only secure_zero — a null phrase, a bad length, and an invalid BIP39 phrase all
     * returned with the plaintext still on the stack. Adding three more zeroing calls would have
     * worked until someone added a fourth early return.
     *
     * Copying it after every validation removes the paths instead of guarding them: the buffer
     * now exists only in the region that uses it. */
    char passBuf[PASSPHRASE_MAX + 1];
    if (!passphrase_copy(env, passphrase, passBuf, sizeof(passBuf))) {
        secure_zero(passBuf, sizeof(passBuf));
        secure_zero(phraseChars, sizeof(phraseChars));
        return JNI_FALSE;
    }

    uint8_t seed[64];
    BRBIP39DeriveKey(seed, phraseChars, passphrase_or_null(passBuf));
    secure_zero(phraseChars, sizeof(phraseChars));
    secure_zero(passBuf, sizeof(passBuf));

    /* The one wallet recipe, shared with iOS (BRWalletOpen.h): BIP84 + legacy m/0H + BIP86,
     * all from the SAME seed. A new wallet used to get BRWalletNew here (no legacy tree) while
     * every later unlock went through restoreWalletFromBytes (BRWalletNewDual); both now open
     * the same three trees. */
    BRWalletMasterKeys keys = BRWalletMasterKeysFromSeed(seed, sizeof(seed));

    if (g_wallet) {
        LOGW("createWalletFromBytes: wallet already exists, freeing old one");
        /* Marked before the swap begins, not after it ends: from the first moment this
         * g_wallet stops being the one the peer manager was built with, g_walletSwapped says
         * so, and anything that reads the pair between here and the next startSync takes the
         * path that names only g_wallet. The recreate request is set here too, so a failure
         * below (no new wallet) still has startSync rebuild the manager. */
        g_walletSwapped = 1;
        g_peerManagerNeedsRecreate = 1;
    }
    /* The swap excludes every WALLET_READ_GUARD reader, from the free to the new wallet's assignment. */
    pthread_rwlock_wrlock(&g_walletRwLock);
    if (g_wallet) BRWalletFree(g_wallet);
    g_wallet = BRWalletOpenWithKeys(NULL, 0, keys);
    pthread_rwlock_unlock(&g_walletRwLock);
    if (!g_wallet) {
        LOGE("createWalletFromBytes: BRWalletOpenWithKeys failed");
        secure_zero(seed, sizeof(seed));
        return JNI_FALSE;
    }

    seed_install(seed);
    g_mpk = keys.bip84;
    g_mpkValid = 1;
    /* A freshly-created wallet has no history before now, so stamp the real
     * creation time. getWalletBirthCheckpointHeight / BRPeerManagerNewEx then
     * anchor the SPV + BIP158 sync to the newest checkpoint >=1 week old — a
     * short, bounded catch-up that self-updates as checkpoints ship and never
     * goes stale. Matches createWallet (see above).
     *
     * (Previously hardcoded to 2025-02-01 to give the DigiRunner sync game
     * airtime, but a FIXED past date makes every new wallet re-scan an
     * ever-growing span — ~3.17M blocks / ~1.5 years by mid-2026 — hunting
     * for transactions that cannot exist before the wallet was created.) */
    g_walletCreationTime = (uint32_t)time(NULL);  /* New wallet = now */
    g_peerManagerNeedsRecreate = 1;

    secure_zero(seed, sizeof(seed));

    LOGI("createWalletFromBytes: wallet created successfully (creationTime=%u)", g_walletCreationTime);
    return JNI_TRUE;
}

/* ---------- recoverWalletFromBytes ----------
 * Recover a wallet from a phrase the user entered (WalletManager.recoverWallet). It is never built from
 * loaded records: any pending load is dropped first -- it was loaded for a disk restore, possibly of
 * another wallet -- and the wallet is then built as restoreWalletFromBytes builds it, from no records.
 * `accounts`: as for restoreWalletFromBytes.
 */
jboolean JNICALL NativeBridge_restoreWalletFromBytes(JNIEnv *env, jobject thiz, jbyteArray phraseBytes,
                                                     jlong creationTimestamp, jbyteArray passphrase,
                                                     jint accounts);

jboolean JNICALL
NativeBridge_recoverWalletFromBytes(JNIEnv *env, jobject thiz,
                                                                   jbyteArray phraseBytes,
                                                                   jlong creationTimestamp,
                                                                   jbyteArray passphrase,
                                                                   jint accounts) {
    PEER_GUARD();   /* the drop and the swap are one step for every other user of (g_wallet, g_peerManager) */

    /* (-DSAVED_TX_PENDING_LOAD_UNFIXED, the host KAT's comparison arm only, keeps the pending load.) */
#ifndef SAVED_TX_PENDING_LOAD_UNFIXED
    saved_transactions_discard();
#endif
    jboolean ok = NativeBridge_restoreWalletFromBytes(env, thiz, phraseBytes, creationTimestamp, passphrase, accounts);
    if (ok) LOGI("recoverWalletFromBytes: wallet recovered, creationTime=%u", g_walletCreationTime);
    return ok;
}

/* ---------- restoreWalletFromBytes ----------
 * Restore the wallet from its stored phrase and the records loadSerializedTransactions loaded for it
 * (WalletManager.restoreFromDisk: the load, then this). The only entry that builds a wallet from loaded
 * records; after the build the bridge keeps none of them (saved_transactions_release_after_build).
 *
 * `accounts` (NATIVE-FOREIGN-FAMILIES): the account trees to open beside the three every wallet has, as
 * BR_WALLET_ACCOUNT_* bits (BRWallet.h). Its only source is the wallet's seed record (`watched_accounts`),
 * and createWalletFromBytes has no such argument: a created wallet cannot carry the bits.
 *   - 0 is the open every wallet had before account trees existed: the same BRWalletOpenWithKeys calls,
 *     and no account key is derived. It is NOT BRWalletOpenWithAccounts(..., 0, ...).
 *   - With bits set, the account master public keys are derived from the seed on this stack, the wallet
 *     is opened with BRWalletOpenWithAccounts, and the keys are zeroed. None is stored.
 *   - A bit outside BR_WALLET_ACCOUNTS_ALL refuses the open before anything is read or swapped: the
 *     wallet that is loaded stays loaded. A wallet that would lack a tree its record names is never
 *     opened, because its balance would be short without saying so.
 */
jboolean JNICALL
NativeBridge_restoreWalletFromBytes(JNIEnv *env, jobject thiz,
                                    jbyteArray phraseBytes,
                                    jlong creationTimestamp,
                                    jbyteArray passphrase,
                                    jint accounts) {
    (void)thiz;
    PEER_GUARD();   /* the swap is serialised with every other user of (g_wallet, g_peerManager) */

    if (accounts < 0 || ((uint32_t)accounts & ~BR_WALLET_ACCOUNTS_ALL) != 0) {
        LOGW("restoreWalletFromBytes: unknown account tree bits; not opened");
        return JNI_FALSE;
    }
#ifdef BRIDGE_ACCOUNTS_ARG_UNFIXED
    accounts = 0;   /* comparison arm only (saved_tx_array_kat); never defined in a production build */
#endif

    if (!phraseBytes) {
        LOGW("restoreWalletFromBytes: phraseBytes is null");
        return JNI_FALSE;
    }

    jsize phraseLen = (*env)->GetArrayLength(env, phraseBytes);
    if (phraseLen <= 0 || phraseLen > 1024) {
        LOGW("restoreWalletFromBytes: invalid length=%d", phraseLen);
        return JNI_FALSE;
    }

    char phraseChars[phraseLen + 1];
    (*env)->GetByteArrayRegion(env, phraseBytes, 0, phraseLen, (jbyte *)phraseChars);
    phraseChars[phraseLen] = '\0';

    if (!BRBIP39PhraseIsValid(BRBIP39WordsEn, phraseChars)) {
        LOGW("restoreWalletFromBytes: invalid BIP39 phrase");
        secure_zero(phraseChars, sizeof(phraseChars));
        return JNI_FALSE;
    }

    /* The passphrase is copied HERE, not at function entry.
     *
     * It used to be read at the top, which left three `return JNI_FALSE` paths between the copy
     * and the only secure_zero — a null phrase, a bad length, and an invalid BIP39 phrase all
     * returned with the plaintext still on the stack. Adding three more zeroing calls would have
     * worked until someone added a fourth early return.
     *
     * Copying it after every validation removes the paths instead of guarding them: the buffer
     * now exists only in the region that uses it. */
    char passBuf[PASSPHRASE_MAX + 1];
    if (!passphrase_copy(env, passphrase, passBuf, sizeof(passBuf))) {
        secure_zero(passBuf, sizeof(passBuf));
        secure_zero(phraseChars, sizeof(phraseChars));
        return JNI_FALSE;
    }

    uint8_t seed[64];
    BRBIP39DeriveKey(seed, phraseChars, passphrase_or_null(passBuf));
    secure_zero(phraseChars, sizeof(phraseChars));
    secure_zero(passBuf, sizeof(passBuf));

    /* The one wallet recipe, shared with iOS (BRWalletOpen.h): BIP84 + legacy m/0H + BIP86. */
    BRWalletMasterKeys keys = BRWalletMasterKeysFromSeed(seed, sizeof(seed));

    /* The account trees' master public keys, only when the record names one. Derived before the swap, so
     * a derivation that fails leaves the loaded wallet as it was. */
    BRMasterPubKey account44 = BR_MASTER_PUBKEY_NONE, account49 = BR_MASTER_PUBKEY_NONE;
    if (accounts != 0 &&
        ! BRWalletAccountKeysFromSeed(seed, sizeof(seed), (uint32_t)accounts, &account44, &account49)) {
        LOGE("restoreWalletFromBytes: account keys not derived; not opened");
        secure_zero(&account44, sizeof(account44));
        secure_zero(&account49, sizeof(account49));
        secure_zero(seed, sizeof(seed));
        return JNI_FALSE;
    }

    if (g_wallet) {
        /* Marked before the swap begins — see createWalletFromBytes. */
        g_walletSwapped = 1;
        g_peerManagerNeedsRecreate = 1;
    }

    extern BRTransaction **g_savedTransactions;
    extern size_t g_savedTransactionCount;

    /* The swap excludes every WALLET_READ_GUARD reader, from the free to the new wallet's assignment. */
    pthread_rwlock_wrlock(&g_walletRwLock);
    if (g_wallet) BRWalletFree(g_wallet);
    if (accounts != 0) {
        int withSaved = (g_savedTransactions && g_savedTransactionCount > 0);
        if (withSaved) LOGI("restoreWalletFromBytes: restoring with %zu saved transactions", g_savedTransactionCount);
        BRWallet *opened = BRWalletOpenWithAccounts(withSaved ? g_savedTransactions : NULL,
                                                    withSaved ? g_savedTransactionCount : 0, keys,
                                                    (uint32_t)accounts, &account44, &account49);
        /* A wallet that lacks a tree it was asked for is not a wallet to show: the open has failed, as
         * it has when the core returns none. */
        if (opened && BRWalletAccounts(opened) != (uint32_t)accounts) {
            LOGE("restoreWalletFromBytes: the account trees asked for were not installed");
            /* The wallet owns the records it took: the array lets go of them before the wallet frees them. */
            saved_transactions_release_after_build(opened);
            BRWalletFree(opened);
            opened = NULL;
        }
        g_wallet = opened;
    } else   /* accounts == 0: the six lines below are the open as it was before account trees, unedited */
    if (g_savedTransactions && g_savedTransactionCount > 0) {
        LOGI("restoreWalletFromBytes: restoring with %zu saved transactions", g_savedTransactionCount);
        g_wallet = BRWalletOpenWithKeys(g_savedTransactions, g_savedTransactionCount, keys);
    } else {
        g_wallet = BRWalletOpenWithKeys(NULL, 0, keys);
    }
    pthread_rwlock_unlock(&g_walletRwLock);
    secure_zero(&account44, sizeof(account44));
    secure_zero(&account49, sizeof(account49));
    /* The wallet owns the records it took, and the bridge keeps none of them (jni_transaction_persist.c).
     * Nothing else uses the new wallet before this: the swap holds PEER_GUARD, and no peer manager is
     * built on it until startSync. (-DSAVED_TX_ARRAY_UNFIXED, the host KAT's comparison arm only, leaves
     * the array naming them.) */
#ifndef SAVED_TX_ARRAY_UNFIXED
    saved_transactions_release_after_build(g_wallet);
#endif
    if (!g_wallet) {
        LOGE("restoreWalletFromBytes: the wallet was not opened");
        secure_zero(seed, sizeof(seed));
        return JNI_FALSE;
    }

    seed_install(seed);
    g_mpk = keys.bip84;
    g_mpkValid = 1;

    secure_zero(seed, sizeof(seed));

    g_walletCreationTime = creationTimestamp > 0 ? (uint32_t)creationTimestamp : (uint32_t)time(NULL);
    g_peerManagerNeedsRecreate = 1;

    LOGI("restoreWalletFromBytes: wallet built, creationTime=%u", g_walletCreationTime);
    return JNI_TRUE;
}

/* ---------- lockSession ---------- */

void JNICALL
NativeBridge_lockSession(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;

    seed_zero();
    LOGI("lockSession: seed zeroed");
}

/* ---------- Seed accessor functions ---------- */
/* These provide controlled access to g_seed so other .c files
 * never touch the global directly. */

int seed_is_valid(void) {
    SEED_LOCK();
    int valid = g_seedValid;
    SEED_UNLOCK();
    return valid;
}

int seed_sign_transaction(BRWallet *wallet, BRTransaction *tx, int forkId) {
    /* TX-QUEUE G1 (PR 4): the wallet's send gate, asked before the seed is read. A send the gate holds back
     * (another send of this wallet has fewer than 3 confirmations, or the history is not complete) is never
     * signed. */
    /* No wallet is an unknown gate: refused, never skipped (review of PR 4). */
    if (!wallet || !BRWalletSendGateSignerAllows(wallet, tx)) {
        LOGW("seed_sign_transaction: no wallet, or the send gate holds this send back; not signed");
        return 0;
    }
    uint8_t seed[64];
    if (!seed_snapshot(seed)) return 0;
    /* A coin the wallet already holds as spent is never signed again (spend_guard.h): the reservation
     * below ends when a send registers, and a signer handed its coins never asked the wallet. */
    if (!spend_guard_inputs_unspent(wallet, tx)) {
        secure_zero(seed, sizeof(seed));
        LOGW("seed_sign_transaction: a coin it spends is already spent by a registered send; not signed");
        return 0;
    }
    int signedOk = BRWalletSignTransaction(wallet, tx, forkId, seed, sizeof(seed));
    secure_zero(seed, sizeof(seed));
    if (!signedOk) return 0;
    /* A coin signed for one send is never signed into another before the first is published
     * (coin_reservation.h). Refused: the caller frees the transaction; its signature never leaves. */
    if (!coin_reservation_claim(tx->txHash, tx->inputs, tx->inCount, coin_reservation_now())) {
        LOGW("seed_sign_transaction: a coin it spends is held by another signed send; not signed");
        return 0;
    }
    /* Asked again now the claim is held: a send that registered while this one was signing released its
     * claim at registration, so the check above can have passed and the claim been granted. Any other send
     * on these coins now either still holds its claim (refused above) or is registered (refused here). */
    if (!spend_guard_inputs_unspent(wallet, tx)) {
        coin_reservation_release(tx->txHash);
        LOGW("seed_sign_transaction: a coin it spends was spent by a send registered meanwhile; not signed");
        return 0;
    }
    return 1;
}

/* ---------- setLogTagKey ---------- */
/* This install's key for log tags (BRLogTxTag; 4.1.3, review R7). Not a secret of the wallet: it only makes a
 * txid's log tag unlinkable to the chain. Fewer than 32 bytes are ignored and tags stay "--------". */
void JNICALL
NativeBridge_setLogTagKey(JNIEnv *env, jobject thiz, jbyteArray key) {
    (void)thiz;
    if (!key || (*env)->GetArrayLength(env, key) < 32) return;
    uint8_t k[32];
    (*env)->GetByteArrayRegion(env, key, 0, 32, (jbyte *)k);
    BRLogTagSetKey(k);
    secure_zero(k, sizeof(k));
}

int wallet_signed_spend_gate(BRTransaction *tx, const char *who) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    /* TX-QUEUE G1: with no wallet the send gate cannot be asked, and signed_spend_gate would skip it (it
     * takes NULL for the host tests of the claim alone). A recovery signature never leaves without it. */
    if (!g_wallet) {
        LOGW("%s: no wallet is loaded, so the send gate cannot be asked; not signed", who ? who : "signer");
        return 0;
    }
    if (!signed_spend_gate(g_wallet, tx, coin_reservation_now())) {
        LOGW("%s: a coin it spends is spent by a registered send or held by another signed send; not signed",
             who ? who : "signer");
        return 0;
    }
    return 1;
}

int seed_derive_key(BRKey *outKey, uint32_t chain, uint32_t index) {
    uint8_t seed[64];
    if (!seed_snapshot(seed)) return 0;
    BRBIP32PrivKey(outKey, seed, sizeof(seed), chain, index);
    secure_zero(seed, sizeof(seed));
    return 1;
}

/* The per-site identity through BRDigiId.h (jni_bridge.h). Each takes its own copy of the seed with
 * seed_snapshot (never the global seed itself, never its lock), derives from the copy and zeroes it on every return.
 * The `work` bytes the header hashes are the URI (and, to sign, the message): not secret, but zeroed
 * before they are freed all the same. */
static int digiid_take_seed(uint8_t seed[64]) {
#if (DIGIID_BRIDGE_UNFIXED & DIGIID_BRIDGE_RED_LOCKED_DERIVES)
    (void)seed_snapshot(seed);   /* comparison arm: a locked session derives from the zeroed copy */
    return 1;
#else
    return seed_snapshot(seed);
#endif
}

int seed_digiid_sign_site(char *out, size_t outCap, BRDigiIdRoot root, const uint8_t *msg, size_t msgLen,
                          const char *uri, size_t uriLen) {
    if (out && outCap > 0) out[0] = '\0';
    if (!out || !msg || !uri) return 0;

    size_t workCap = BRDigiIdSignSiteWorkSize(uriLen, msgLen);
    if (workCap == 0) return 0;
    uint8_t *work = malloc(workCap);
    if (!work) return 0;
    uint8_t seed[64];
    if (!digiid_take_seed(seed)) {
        free(work);
        return 0;
    }
    BRDigiIdStatus status = BRDigiIdSignSite(out, outCap, seed, sizeof(seed), root, msg, msgLen, uri, uriLen, 0,
                                             work, workCap);
    secure_zero(seed, sizeof(seed));
    secure_zero(work, workCap);
    free(work);
    if (status != BR_DIGIID_OK) {
        if (outCap > 0) out[0] = '\0';
        return 0;
    }
    return 1;
}

int seed_digiid_site_address(char *out, size_t outCap, BRDigiIdRoot root, const char *uri, size_t uriLen) {
    if (out && outCap > 0) out[0] = '\0';
    if (!out || !uri) return 0;

    size_t workCap = BRDigiIdIndexesWorkSize(uriLen);
    if (workCap == 0) return 0;
    uint8_t *work = malloc(workCap);
    if (!work) return 0;
    uint8_t seed[64];
    if (!digiid_take_seed(seed)) {
        free(work);
        return 0;
    }
    BRDigiIdStatus status = BRDigiIdAddress(out, outCap, seed, sizeof(seed), root, 1, uri, uriLen, 0, work, workCap);
    secure_zero(seed, sizeof(seed));
    secure_zero(work, workCap);
    free(work);
    if (status != BR_DIGIID_OK) {
        if (outCap > 0) out[0] = '\0';
        return 0;
    }
    return 1;
}

void seed_zero(void) {
    SEED_LOCK();
    secure_zero(g_seed, sizeof(g_seed));
    g_seedValid = 0;
    SEED_UNLOCK();
}

/* ---------- getReceiveAddress ---------- */

jstring JNICALL
NativeBridge_getReceiveAddress(JNIEnv *env, jobject thiz,
                                                             jint index, jint format) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    if (!g_wallet) {
        LOGW("getReceiveAddress: wallet not initialized");
        return NULL;
    }

    /* format: 0=legacy(P2PKH), 1=p2sh-segwit (not directly supported), 2=bech32(P2WPKH),
     * 3=taproot(P2TR, dgb1p). BRWalletReceiveAddress threads its arg straight into
     * BRWalletUnusedAddrs' scriptType (0=P2PKH, 1=P2WPKH, 2=P2TR). */
    int scriptType = (format == 3) ? 2 : (format == 2) ? 1 : 0;

    BRAddress addr = BRWalletReceiveAddress(g_wallet, scriptType);
    if (addr.s[0] == '\0') {
        LOGW("getReceiveAddress: empty address returned");
        return NULL;
    }

    return (*env)->NewStringUTF(env, addr.s);
}

/* ---------- addWatchedAddresses ----------
 * Pin every Receive-screen address into the wallet's permanent watch set so a
 * receive to it is always in the BIP158 match set / balance detection, even if
 * derivation never reaches it after a restart. Idempotent; invalid entries ignored. */
void JNICALL
NativeBridge_addWatchedAddresses(JNIEnv *env, jobject thiz,
                                                              jobjectArray addrs) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !addrs) return;
    jsize n = (*env)->GetArrayLength(env, addrs);
    for (jsize i = 0; i < n; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, addrs, i);
        if (!js) continue;
        const char *s = (*env)->GetStringUTFChars(env, js, NULL);
        if (s) {
            BRWalletAddWatchedAddress(g_wallet, s);
            (*env)->ReleaseStringUTFChars(env, js, s);
        }
        (*env)->DeleteLocalRef(env, js);
    }
}

/* ---------- getDigiDollarReceiveAddress ----------
 *
 * The wallet's canonical DigiDollar receive address: the BIP86 taproot owner key at
 * m/86'/20'/0'/0/0 (index 0 of the same watched P2TR receive chain the wallet already
 * scans), tap-tweaked to its output key X(Q) and Base58Check-encoded as "TD…" (testnet) /
 * "DD…" (mainnet) for the active runtime network. This is the SAME output key as the
 * wallet's first dgbt1p… P2TR address, so DigiDollar sent here is detected and spendable
 * with the key we sign with (seed_sign_transaction derives the same path). Requires an
 * unlocked session (seed_snapshot). Returns null if locked or on derivation failure. */
jstring JNICALL
NativeBridge_getDigiDollarReceiveAddress(JNIEnv *env, jobject thiz) {
    (void)thiz;

    uint8_t seed[64];
    if (!seed_snapshot(seed)) {
        LOGW("getDigiDollarReceiveAddress: session locked (no seed)");
        return NULL;
    }

    BRKey key;
    memset(&key, 0, sizeof(key));
    BRBIP32PrivKeyBIP86(&key, seed, sizeof(seed), 0, 0); /* m/86'/20'/0'/0/0 owner key */
    secure_zero(seed, sizeof(seed));

    uint8_t outputKey[32];
    int ok = BRKeyTaprootOutputKey(&key, outputKey); /* X(Q): BIP341 tap-tweaked output key */
    BRKeyClean(&key);                                /* zero the private key immediately */
    if (!ok) {
        LOGW("getDigiDollarReceiveAddress: taproot output-key derivation failed");
        return NULL;
    }

    char addr[128];
    memset(addr, 0, sizeof(addr));
    size_t n = BRDigiDollarAddressEncode(addr, sizeof(addr), outputKey, BRNetworkIsTestnet());
    if (n == 0) {
        LOGW("getDigiDollarReceiveAddress: address encode failed");
        return NULL;
    }

    return (*env)->NewStringUTF(env, addr);
}

/* ---------- getChangeAddress ---------- */

jstring JNICALL
NativeBridge_getChangeAddress(JNIEnv *env, jobject thiz,
                                                            jint index, jint format) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    (void)index;
    (void)format;

    if (!g_wallet) {
        LOGW("getChangeAddress: wallet not initialized");
        return NULL;
    }

    BRAddress addr = BRWalletInternalChangeAddress(g_wallet);
    if (addr.s[0] == '\0') {
        LOGW("getChangeAddress: empty address returned");
        return NULL;
    }

    return (*env)->NewStringUTF(env, addr.s);
}

/* ---------- getBalance ---------- */

jlong JNICALL
NativeBridge_getBalance(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)env;
    (void)thiz;

    if (!g_wallet) return 0;
    return (jlong)BRWalletBalance(g_wallet);
}

/* ---------- walletAccounts / accountsBalance (NATIVE-FOREIGN-FAMILIES; read-only) ---------- */

/* The account trees the loaded wallet was opened with, as BR_WALLET_ACCOUNT_* bits; 0 with none, and
 * with no wallet loaded. */
jint JNICALL
NativeBridge_walletAccounts(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)env;
    (void)thiz;

    if (!g_wallet) return 0;
    return (jint)BRWalletAccounts(g_wallet);
}

/* Satoshis on the account chains (BRWalletAccountsBalance). For display only: no spend reads it. */
jlong JNICALL
NativeBridge_accountsBalance(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)env;
    (void)thiz;

    if (!g_wallet) return 0;
    return (jlong)BRWalletAccountsBalance(g_wallet);
}

/* ---------- getDigiDollarBalance (cents) ---------- */

jlong JNICALL
NativeBridge_getDigiDollarBalance(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)env;
    (void)thiz;

    if (!g_wallet) return 0;
    return (jlong)BRWalletDigiDollarBalance(g_wallet);
}

/* ---------- isWalletLoaded ---------- */

jboolean JNICALL
NativeBridge_isWalletLoaded(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)env; (void)thiz;
    return g_wallet != NULL ? JNI_TRUE : JNI_FALSE;
}

/* ---------- isValidAddress ---------- */

jboolean JNICALL
NativeBridge_isValidAddress(JNIEnv *env, jobject thiz,
                                                          jstring address) {
    (void)thiz;

    if (!address) return JNI_FALSE;

    const char *addrChars = (*env)->GetStringUTFChars(env, address, NULL);
    if (!addrChars) return JNI_FALSE;

    /* Empty string check */
    if (addrChars[0] == '\0') {
        (*env)->ReleaseStringUTFChars(env, address, addrChars);
        return JNI_FALSE;
    }

    int valid = BRAddressIsValid(addrChars);
    (*env)->ReleaseStringUTFChars(env, address, addrChars);

    return valid ? JNI_TRUE : JNI_FALSE;
}

/* ---------- getTransactionCount ---------- */

jint JNICALL
NativeBridge_getTransactionCount(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)env; (void)thiz;
    if (!g_wallet) return 0;
    return (jint)BRWalletTransactions(g_wallet, NULL, 0);
}

/* ---------- getAllTransactionHashes ---------- */

/*
 * public static native String[] getAllTransactionHashes();
 *
 * Returns every wallet-known transaction's display-order hex txid.
 * Unlike getTransactionDetails() this does not truncate to 50 and
 * does not compute balances, making it cheap enough to use as input
 * to a full native-asset-detection sweep after sync completion.
 */
jobjectArray JNICALL
NativeBridge_getAllTransactionHashes(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet) return NULL;

    size_t txCount = BRWalletTransactions(g_wallet, NULL, 0);
    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    if (!stringClass) return NULL;
    jobjectArray result = (*env)->NewObjectArray(env, (jsize)txCount, stringClass, NULL);
    if (!result) return NULL;
    if (txCount == 0) return result;

    /* The hashes are copied while the wallet holds its lock: a wallet transaction pointer is not kept
     * past it (tx_read_snapshot_kat). */
    UInt256 *hashes = malloc(txCount * sizeof(UInt256));
    if (!hashes) return result;
    txCount = BRWalletTransactionHashes(g_wallet, hashes, txCount);

    for (size_t i = 0; i < txCount; i++) {
        char hashHex[65];
        for (int j = 0; j < 32; j++) {
            sprintf(&hashHex[j * 2], "%02x", hashes[i].u8[31 - j]);
        }
        hashHex[64] = '\0';
        jstring s = (*env)->NewStringUTF(env, hashHex);
        if (s) {
            (*env)->SetObjectArrayElement(env, result, (jsize)i, s);
            (*env)->DeleteLocalRef(env, s);
        }
    }
    free(hashes);
    return result;
}

/* ---------- getTransactionDetails ----------
 * Returns a pipe-separated string for each transaction:
 * "txHash|amount|fee|blockHeight|timestamp|sent|received\n..."
 * Amount is signed: positive = received, negative = sent.
 * sent/received are unsigned raw values for self-send detection.
 * The list is built by tx_details_format.h; this file reads each row from the wallet.
 */

/* TxDetailsRowFn over the copies BRWalletCopyTransactions filled (ctx). */
static int tx_details_row_from_wallet(void *ctx, size_t i, TxDetailsRow *row) {
    BRTransaction *tx = ((BRTransaction **)ctx)[i];
    if (!tx) return 0;

    /* Calculate amount: received - sent */
    uint64_t received = BRWalletAmountReceivedFromTx(g_wallet, tx);
    uint64_t sent = BRWalletAmountSentByTx(g_wallet, tx);
    memcpy(row->txHash, tx->txHash.u8, sizeof(row->txHash));
    row->amount = (int64_t)received - (int64_t)sent;
    row->fee = BRWalletFeeForTx(g_wallet, tx);
    row->blockHeight = tx->blockHeight;

    /* Use tx timestamp if available, otherwise fall back to current time.
     * tx->timestamp is 0 until the block header is processed by the peer manager. */
    row->timestamp = tx->timestamp ? tx->timestamp : (uint32_t)time(NULL);
    row->sent = sent;
    row->received = received;
    return 1;
}

jstring JNICALL
NativeBridge_getTransactionDetails(JNIEnv *env, jobject thiz) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet) return (*env)->NewStringUTF(env, "");

    size_t txCount = BRWalletTransactions(g_wallet, NULL, 0);
    if (txCount == 0) return (*env)->NewStringUTF(env, "");

    /* Copies taken while the wallet holds its lock: a wallet transaction pointer is not kept past it,
     * so a removal on the peer thread cannot free a row being read (tx_read_snapshot_kat). */
    BRTransaction **txs = malloc(txCount * sizeof(BRTransaction *));
    if (!txs) return (*env)->NewStringUTF(env, "");
    txCount = BRWalletCopyTransactions(g_wallet, txs, txCount);

    char *buf = tx_details_format(txCount, tx_details_row_from_wallet, txs);
    for (size_t i = 0; i < txCount; i++) if (txs[i]) BRTransactionFree(txs[i]);
    free(txs);
    if (!buf) return (*env)->NewStringUTF(env, "");
    jstring result = (*env)->NewStringUTF(env, buf);
    free(buf);
    return result;
}

/* ---------- getTransactionRows ----------
 * The activity list: the newest `limit` rows as the shared core computes them (BRTxRows.h), in its
 * order, one "txid|amount|fee|blockHeight|shownTimestamp|sent|received|rule" line each
 * (tx_rows_list.h). `nowSecs` is the caller's clock, the date a pending row shows. DISPLAY ONLY:
 * crediting, asset ingestion, notification gating and the stranded-send sweep read
 * getTransactionDetails, never this.
 */
jstring JNICALL
NativeBridge_getTransactionRows(JNIEnv *env, jobject thiz, jlong nowSecs, jint limit) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || limit <= 0) return (*env)->NewStringUTF(env, "");

    uint32_t now = (nowSecs <= 0) ? 0 : (nowSecs >= (jlong)UINT32_MAX) ? UINT32_MAX : (uint32_t)nowSecs;
    char *buf = tx_rows_list(g_wallet, now, (size_t)limit);
    if (!buf) return (*env)->NewStringUTF(env, "");
    jstring result = (*env)->NewStringUTF(env, buf);
    free(buf);
    return result;
}

/* ---------- getDerivationPath ---------- */

jstring JNICALL
NativeBridge_getDerivationPath(JNIEnv *env, jobject thiz)
{
    (void)thiz;
    return (*env)->NewStringUTF(env, "m/84'/20'/0'");
}

/* ---------- hasLegacyFunds ---------- */

jboolean JNICALL
NativeBridge_hasLegacyFunds(JNIEnv *env, jobject thiz)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)env;
    (void)thiz;
    if (!g_wallet) return JNI_FALSE;
    return BRWalletHasLegacyFunds(g_wallet) ? JNI_TRUE : JNI_FALSE;
}

/* ---------- dumpAllAddresses ---------- */
/* Diagnostic: returns all wallet addresses (BIP84 external + internal + all
 * legacy chains) as a newline-separated string for on-chain cross-checking.
 * Used to answer "is a missing UTXO on an address we're not scanning?" */

jstring JNICALL
NativeBridge_dumpAllAddresses(JNIEnv *env, jobject thiz)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet) return (*env)->NewStringUTF(env, "");

    /* Single-call snapshot. The old two-call BRWalletAllAddrs form sized `count` from one
     * call and refilled from another with the wallet lock released in between, then looped
     * to the RETURN value -- so a chain growing in that window produced a heap over-read
     * here as well as the over-write in the fill. */
    size_t count = 0;
    BRAddress *addrs = BRWalletCopyAllAddrs(g_wallet, &count, NULL);
    if (!addrs || count == 0) { free(addrs); return (*env)->NewStringUTF(env, ""); }

    /* Each address is up to ~62 chars for bech32; reserve 80/address for safety */
    size_t cap = count * 80 + 1;
    char *buf = (char *)malloc(cap);
    if (!buf) { free(addrs); return (*env)->NewStringUTF(env, ""); }
    size_t off = 0;
    for (size_t i = 0; i < count; i++) {
        size_t len = strnlen(addrs[i].s, sizeof(addrs[i].s));
        if (off + len + 2 >= cap) break;
        memcpy(buf + off, addrs[i].s, len);
        off += len;
        buf[off++] = '\n';
    }
    buf[off] = '\0';

    jstring result = (*env)->NewStringUTF(env, buf);
    free(buf);
    free(addrs);
    return result;
}

/* ---------- getFilterElementStats ----------
 * Counters from the most recent BIP158 filter-element build, as
 *   addrs|elements|derived|watched|dropped|allocFailures|firstDroppedPrefix
 * or "" if no build has happened yet.
 *
 * `derived` vs `watched` is the element count BY SOURCE: addresses from the derived
 * chains vs explicitly-watched Receive pins. There is no DigiDollar bucket -- a DD
 * token output is a plain P2TR script, so its element comes from the taproot chain and
 * is counted as derived (see BRWalletFilterElements.h).
 *
 * `dropped` counts addresses with no encodable scriptPubKey. It should be 0; a non-zero
 * value means BRAddressIsValid and BRAddressScriptPubKey have diverged and the match set
 * is quietly smaller than the address set. firstDroppedPrefix is the first 6 characters
 * ONLY -- never a full address, since these counters are surfaced to logs.
 *
 * Takes NO lock (the underlying accessor uses a private leaf mutex), so it must not be
 * given PEER_GUARD: it touches neither g_peerManager nor g_wallet internals, and taking
 * that guard would add contention plus a future deadlock foothold against
 * BRPeerManagerDisconnect's bounded wait on peer threads. */
jstring JNICALL
NativeBridge_getFilterElementStats(JNIEnv *env, jobject thiz)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    BRWalletFilterElementsStats st;
    if (! BRWalletFilterElementsGetStats(g_wallet, &st)) return (*env)->NewStringUTF(env, "");

    char buf[192];
    snprintf(buf, sizeof(buf), "%zu|%zu|%zu|%zu|%zu|%zu|%s",
             st.addrs, st.elements, st.derived, st.watched, st.dropped, st.allocFailures,
             st.firstDroppedPrefix);
    return (*env)->NewStringUTF(env, buf);
}

/* ---------- walletContainsAddress (test-only) ---------- */
/* Test hook for the taproot watch-set coherence tests: returns true if `addr`
 * was previously generated by the wallet (present in wallet->allAddrs). Thin
 * wrapper over BRWalletContainsAddress. Not called from production code. */

jboolean JNICALL
NativeBridge_walletContainsAddress(JNIEnv *env, jobject thiz,
                                                                jstring address)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !address) return JNI_FALSE;

    const char *addrChars = (*env)->GetStringUTFChars(env, address, NULL);
    if (!addrChars) return JNI_FALSE;

    int contained = BRWalletContainsAddress(g_wallet, addrChars);
    (*env)->ReleaseStringUTFChars(env, address, addrChars);
    return contained ? JNI_TRUE : JNI_FALSE;
}

/* ---------- registerAssetOutpoint ---------- */
/* Tell the native wallet that (txHashHex, vout) carries DigiAsset units, so it is held
 * out of the spendable DGB UTXO set and plain-DGB coin selection can never destroy it.
 *
 * BRTxOutputIsAsset only recognises outputs an explicit transfer instruction targets.
 * DigiAssets also credits every unassigned input unit to the transaction's LAST output,
 * and deciding whether such a remainder exists needs the INPUT quantities — a chain walk
 * plus a per-outpoint store, both of which live in the Kotlin asset layer. It resolves
 * the answer and registers it here, fail-closed (registered when the remainder is
 * positive OR unknown).
 *
 * Idempotent; survives balance rebuilds but not process restart, so the caller replays
 * its registrations after wallet load. Returns JNI_TRUE if this call newly excluded the
 * outpoint. */
jboolean JNICALL
NativeBridge_registerAssetOutpoint(JNIEnv *env, jobject thiz,
                                                                jstring txHashHex, jint vout)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !txHashHex || vout < 0) return JNI_FALSE;

    const char *hashStr = (*env)->GetStringUTFChars(env, txHashHex, NULL);
    if (!hashStr) return JNI_FALSE;

    jboolean added = JNI_FALSE;
    if (strlen(hashStr) == 64) {
        UInt256 hash = UInt256Reverse(uint256(hashStr)); /* display BE -> internal LE */
        added = BRWalletRegisterAssetOutpoint(g_wallet, hash, (uint32_t)vout) ? JNI_TRUE : JNI_FALSE;
    }
    (*env)->ReleaseStringUTFChars(env, txHashHex, hashStr);
    return added;
}

/* ---------- outpointSpentState ---------- */
/* Sovereign, chain-derived state for an asset outpoint:
 *    0 = SPENT       (the outpoint is in the wallet's spentOutputs set)
 *    1 = HELD        (the wallet knows the funding tx, it is valid, outpoint unspent)
 *   -1 = UNDETECTED  (the wallet doesn't know the funding tx yet — e.g. a
 *                     backend-sourced row the SPV sync hasn't reached)
 *   -2 = CONFLICTED  (the funding tx is known but INVALID — another transaction spent
 *                     its inputs; i.e. a stuck send the user re-sent. Nothing ever
 *                     spends the abandoned attempt's own change, so spent-ness alone
 *                     reads HELD and the asset layer counts that change twice.)
 *   -3 = OTHER_FAMILY (ONE-FAMILY: a DigiDollar output, or an output of a transaction marked
 *                     both DigiDollar and DigiAsset -- never an asset holding)
 * The reconcile marks a Room asset row spent on 0, unspent on 1, and leaves it
 * unchanged on -1 (so a mid-sync wallet never hides a real holding). Uses
 * BRWalletOutpointSpent (the authoritative spentOutputs set), NOT the asset-UTXO
 * array, which is never pruned of spends. */
jint JNICALL
NativeBridge_outpointSpentState(JNIEnv *env, jobject thiz,
                                                             jstring txHashHex, jint vout)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !txHashHex || vout < 0) return -1;

    const char *hashStr = (*env)->GetStringUTFChars(env, txHashHex, NULL);
    if (!hashStr) return -1;

    jint state = -1;
    if (strlen(hashStr) == 64) {
        UInt256 hash = UInt256Reverse(uint256(hashStr)); /* display BE -> internal LE */
        state = BRWalletOutpointAssetState(g_wallet, hash, (uint32_t)vout);
    }
    (*env)->ReleaseStringUTFChars(env, txHashHex, hashStr);
    return state;
}

/* ---------- classifyOutpoints ---------- */
/* Where the wallet's own balance computation put each outpoint, so a caller holding a list of
 * outputs from elsewhere (the node a scan asked) can partition them by the wallet's rule
 * instead of summing them. One code per input "txidHex|vout" line, in order:
 *    1 IN_BALANCE    in the set the DGB balance sums (BRWalletUTXOs). SEND-GATE-SET: named for that
 *                    set, not for what a send may spend -- it also holds an unconfirmed coin someone
 *                    else sent, which selection (BRWalletSelectableUTXOs) never spends
 *    2 HELD          an owned, valid, unspent output kept out of the balance's set because it
 *                    carries DigiAsset units (explicitly, or registered by the asset layer)
 *    3 DIGIDOLLAR    a DigiDollar token output (BRWalletDigiDollarUTXOs)
 *    4 IMMATURE      an owned coin-generation output that has not matured
 *    5 NOT_CREDITED  the wallet holds the transaction but the output does not pay one of its
 *                    derived addresses (a watched-only pin, or a script with no address)
 *    6 PENDING       the wallet holds the transaction as pending (not credited until it confirms)
 *    0 SPENT         the wallet holds a transaction spending the outpoint (a send not yet
 *                    confirmed, since the caller's source reports it unspent)
 *   -1 NOT_HELD      the wallet does not hold the transaction, or it has no such output
 *   -2 CONFLICTED    the wallet holds the transaction but considers it invalid
 *   -3 UNREADABLE    the line did not parse
 * Returns NULL when no wallet is loaded or on allocation failure.
 *
 * Narrowest query for the purpose: the partition arrays (utxos / ddUtxos / assetUtxos) are
 * private to BRWallet.c and only utxos and ddUtxos have locked copy accessors, so HELD is
 * answered by elimination from the same rule _BRWalletUpdateBalance applies to an owned output
 * of a valid, credited transaction: DigiDollar, else asset, else in balance (immature coinbase
 * aside). "Owned" is "derived" -- the derived prefix of one BRWalletCopyAllAddrs snapshot --
 * because the wallet credits only derived addresses. */
static int _cmpAddrStr(const void *a, const void *b)
{
    return strcmp(((const BRAddress *)a)->s, ((const BRAddress *)b)->s);
}

static int _utxoListHas(const BRUTXO *list, size_t n, UInt256 hash, uint32_t idx)
{
    for (size_t i = 0; i < n; i++) if (list[i].n == idx && UInt256Eq(list[i].hash, hash)) return 1;
    return 0;
}

jintArray JNICALL
NativeBridge_classifyOutpoints(JNIEnv *env, jobject thiz,
                                                            jobjectArray outpoints)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !outpoints) return NULL;
    jsize count = (*env)->GetArrayLength(env, outpoints);
    jint *codes = (jint *)calloc(count > 0 ? (size_t)count : 1, sizeof(jint));
    if (!codes) return NULL;

    /* One snapshot of each set for the whole call. */
    size_t nAddr = 0;
    BRWalletAddrOrigins origins = { 0, 0 };
    BRAddress *addrs = BRWalletCopyAllAddrs(g_wallet, &nAddr, &origins);
    size_t nDerived = addrs ? origins.derived : 0;
    if (addrs && nDerived > 1) qsort(addrs, nDerived, sizeof(*addrs), _cmpAddrStr);

    size_t nUtxo = BRWalletUTXOs(g_wallet, NULL, 0);
    BRUTXO *utxos = (BRUTXO *)malloc((nUtxo ? nUtxo : 1) * sizeof(BRUTXO));
    size_t nDd = BRWalletDigiDollarUTXOs(g_wallet, NULL, 0);
    BRUTXO *dds = (BRUTXO *)malloc((nDd ? nDd : 1) * sizeof(BRUTXO));
    if (!utxos || !dds || (nAddr > 0 && !addrs)) {
        free(codes); free(addrs); free(utxos); free(dds);
        return NULL;
    }
    nUtxo = BRWalletUTXOs(g_wallet, utxos, nUtxo);
    nDd = BRWalletDigiDollarUTXOs(g_wallet, dds, nDd);

    for (jsize k = 0; k < count; k++) {
        jint code = -3;
        jstring line = (jstring)(*env)->GetObjectArrayElement(env, outpoints, k);
        const char *s = line ? (*env)->GetStringUTFChars(env, line, NULL) : NULL;
        if (s && strlen(s) > 65 && s[64] == '|') {
            char hex[65];
            char *end = NULL;
            memcpy(hex, s, 64);
            hex[64] = '\0';
            unsigned long v = strtoul(s + 65, &end, 10);
            if (end && *end == '\0' && end != s + 65 && v <= UINT32_MAX) {
                UInt256 hash = UInt256Reverse(uint256(hex)); /* display BE -> internal LE */
                uint32_t n = (uint32_t)v;
                /* a copy taken under the wallet lock: no wallet pointer is kept past it */
                BRTransaction *tx = BRWalletCopyTransactionForHash(g_wallet, hash);
                if (!tx || n >= tx->outCount) code = -1;
                else if (!BRWalletTransactionIsValid(g_wallet, tx)) code = -2;
                else if (_utxoListHas(utxos, nUtxo, hash, n)) code = 1;
                else if (_utxoListHas(dds, nDd, hash, n)) code = 3;
                else if (BRWalletOutpointSpent(g_wallet, hash, n)) code = 0;
                else if (BRWalletTransactionIsPending(g_wallet, tx)) code = 6;
                else {
                    BRAddress key = BR_ADDRESS_NONE;
                    strncpy(key.s, tx->outputs[n].address, sizeof(key.s) - 1);
                    int derived = key.s[0] != '\0' && nDerived > 0 &&
                                  bsearch(&key, addrs, nDerived, sizeof(*addrs), _cmpAddrStr) != NULL;
                    int coinbase = tx->inCount == 1 && UInt256IsZero(tx->inputs[0].txHash) &&
                                   tx->inputs[0].index == UINT32_MAX;
                    if (!derived) code = 5;
                    else if (coinbase) code = 4;
                    else code = 2;
                }
                if (tx) BRTransactionFree(tx);
            }
        }
        if (s) (*env)->ReleaseStringUTFChars(env, line, s);
        if (line) (*env)->DeleteLocalRef(env, line);
        codes[k] = code;
    }

    free(addrs); free(utxos); free(dds);
    jintArray result = (*env)->NewIntArray(env, count);
    if (result) (*env)->SetIntArrayRegion(env, result, 0, count, codes);
    free(codes);
    return result;
}

/**
 * Per "txid|vout" line, whether a transaction this wallet holds spends that output, whoever's coin it is
 * (the core's BRWalletSpentOutpoints): 1, 0, or -3 for a line that does not read. For the coins of another
 * wallet that a sweep from here spends: classifyOutpoints answers NOT_HELD for those, since the wallet does
 * not hold the transaction they came from. Null with no wallet.
 *
 * Kotlin signature:
 *   external fun spentOutpoints(outpoints: Array<String>): IntArray?
 */
jintArray JNICALL
NativeBridge_spentOutpoints(JNIEnv *env, jobject thiz, jobjectArray outpoints)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !outpoints) return NULL;
    const jsize count = (*env)->GetArrayLength(env, outpoints);
    jint *spent = (jint *)calloc(count > 0 ? (size_t)count : 1, sizeof(jint));
    if (!spent) return NULL;

    int ok = 1;
    for (jsize k = 0; ok && k < count; k++) {
        jstring line = (jstring)(*env)->GetObjectArrayElement(env, outpoints, k);
        const char *s = line ? (*env)->GetStringUTFChars(env, line, NULL) : NULL;
        int32_t answer = 0;
        ok = BRWalletSpentOutpoints(g_wallet, &s, 1, &answer);
        spent[k] = (jint)answer;
        if (s) (*env)->ReleaseStringUTFChars(env, line, s);
        if (line) (*env)->DeleteLocalRef(env, line);
    }
    jintArray result = ok ? (*env)->NewIntArray(env, count) : NULL;
    if (result) (*env)->SetIntArrayRegion(env, result, 0, count, spent);
    free(spent);
    return result;
}

/* ---------- balanceCoinsNotListed ---------- */
/* The other half of a scan's comparison: how many of the outputs the wallet's balance sums
 * (BRWalletUTXOs; SEND-GATE-SET: not the set a send may spend) are NOT among the given "txidHex|vout" lines, and their total value, as
 * [count, satoshis]. A non-zero answer means the wallet counts something the caller's source did
 * not report. Read-only and builds nothing; it lists no outpoint. Null when no wallet is loaded or
 * on allocation failure. */
jlongArray JNICALL
NativeBridge_balanceCoinsNotListed(JNIEnv *env, jobject thiz,
                                                             jobjectArray outpoints)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !outpoints) return NULL;
    jsize count = (*env)->GetArrayLength(env, outpoints);
    BRUTXO *listed = (BRUTXO *)calloc(count > 0 ? (size_t)count : 1, sizeof(BRUTXO));
    if (!listed) return NULL;
    size_t nListed = 0;
    for (jsize k = 0; k < count; k++) {
        jstring line = (jstring)(*env)->GetObjectArrayElement(env, outpoints, k);
        const char *s = line ? (*env)->GetStringUTFChars(env, line, NULL) : NULL;
        if (s && strlen(s) > 65 && s[64] == '|') {
            char hex[65];
            char *end = NULL;
            memcpy(hex, s, 64);
            hex[64] = '\0';
            unsigned long v = strtoul(s + 65, &end, 10);
            if (end && *end == '\0' && end != s + 65 && v <= UINT32_MAX) {
                listed[nListed].hash = UInt256Reverse(uint256(hex));
                listed[nListed].n = (uint32_t)v;
                nListed++;
            }
        }
        if (s) (*env)->ReleaseStringUTFChars(env, line, s);
        if (line) (*env)->DeleteLocalRef(env, line);
    }

    size_t nUtxo = BRWalletUTXOs(g_wallet, NULL, 0);
    BRUTXO *utxos = (BRUTXO *)malloc((nUtxo ? nUtxo : 1) * sizeof(BRUTXO));
    if (!utxos) { free(listed); return NULL; }
    nUtxo = BRWalletUTXOs(g_wallet, utxos, nUtxo);

    jlong out[2] = { 0, 0 };
    for (size_t i = 0; i < nUtxo; i++) {
        if (_utxoListHas(listed, nListed, utxos[i].hash, utxos[i].n)) continue;
        BRTransaction *tx = BRWalletCopyTransactionForHash(g_wallet, utxos[i].hash);   /* under the lock */
        out[0]++;
        if (tx && utxos[i].n < tx->outCount) out[1] += (jlong)tx->outputs[utxos[i].n].amount;
        if (tx) BRTransactionFree(tx);
    }
    free(listed); free(utxos);

    jlongArray result = (*env)->NewLongArray(env, 2);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, 2, out);
    return result;
}

/**
 * This wallet's DigiDollar taproot output key X(Q), as hex.
 *
 * getDigiDollarReceiveAddress returns the same key in its "DD…" form, which is what a sender
 * types. A transfer's recipient field takes the raw 32-byte key instead, so recovery needs it in
 * this form to address dollars coming home from a foreign seed.
 *
 * Same key, same path (m/86'/20'/0'/0/0) — expressed the other way rather than derived again, so
 * the two can never disagree about where this wallet's dollars land.
 */
jstring JNICALL
NativeBridge_getDigiDollarTaprootKeyHex(JNIEnv *env, jobject thiz) {
    (void)thiz;
    uint8_t seed[64];
    if (!seed_snapshot(seed)) {
        LOGW("getDigiDollarTaprootKeyHex: session locked (no seed)");
        return NULL;
    }
    BRKey key;
    memset(&key, 0, sizeof(key));
    BRBIP32PrivKeyBIP86(&key, seed, sizeof(seed), 0, 0); /* m/86'/20'/0'/0/0 owner key */
    secure_zero(seed, sizeof(seed));

    uint8_t outputKey[32];
    int ok = BRKeyTaprootOutputKey(&key, outputKey); /* X(Q): BIP341 tap-tweaked output key */
    BRKeyClean(&key);                                /* zero the private key immediately */
    if (!ok) {
        LOGW("getDigiDollarTaprootKeyHex: taproot output-key derivation failed");
        return NULL;
    }
    char hex[65];
    for (int i = 0; i < 32; i++) sprintf(hex + i * 2, "%02x", outputKey[i]);
    hex[64] = '\0';
    return (*env)->NewStringUTF(env, hex);
}

/* TX-QUEUE (PR 4; Cancel this send, design 6.4): the one seed read of the cancel. The seed is copied under
 * its lock (seed_snapshot) into a local, handed to `entry` -- which is BRPeerManagerCancelSend and nothing
 * else: NativeBridge_cancelSend is its one caller and cancel_send_kat holds both -- and zeroed before
 * this returns, on every path. The entry is passed in rather than named here so this file links without
 * the peer manager (host KATs build it alone). A locked session answers BR_CANCEL_SIGN_FAILED. */
BRCancelSendResult seed_cancel_send(cancel_send_entry_fn entry, BRPeerManager *manager, UInt256 txHash,
                                    uint64_t approvedFee, uint64_t approvedAmount, const UInt256 approvedLater[],
                                    size_t approvedLaterCount, const BRCancelSendPlatform *platform,
                                    BRTransaction **cancelOut, UInt256 **removedOut, size_t *removedCountOut)
{
    uint8_t seed[64];
    if (!entry || !seed_snapshot(seed)) return BR_CANCEL_SIGN_FAILED;
    BRCancelSendResult r = entry(manager, txHash, approvedFee, approvedAmount, approvedLater, approvedLaterCount,
                                 seed, sizeof(seed), platform, cancelOut, removedOut, removedCountOut);
    secure_zero(seed, sizeof(seed));
    return r;
}
