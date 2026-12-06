// Host KAT: no signing path reads the wallet's seed while a lock may be clearing it.
//
// The invariant: a sign that races NativeBridge_lockSession (seed_zero: the app's lock, the wipe's
// quiesce) either completes on the intact seed or refuses cleanly. It never signs with a cleared or
// partly cleared seed, and it never crashes. The rule that keeps it (jni_wallet.c): every read and
// every write of g_seed / g_seedValid holds g_seedLock, a leaf lock; a reader copies the seed under it
// (seed_snapshot) and derives from the copy, which it zeroes.
//
// The readers are driven through the bridge's own code, over the host JNI stand-ins of
// identity_sign_bytes_kat (host_jni/ is shared), built under ThreadSanitizer:
//   digiIdSign and digiIdAddress (each for the shared identity on a DigiScope host and the per-site one on
//   another host, with the 4.1.5 wallet properties: shared DigiScope identity, "DigiByte seed" site root),
//   getDigiDollarReceiveAddress, getDigiDollarTaprootKeyHex.
// COINOMI-DIGIID-APP A3 replaced signMessage, signIdentityMessage and identityAddress with the two
// choice-driven natives. With those properties they answer byte for byte what the old three did
// (digiid_core_kat's GOLDEN leg), so the four Digi-ID vectors below are the old ones, unchanged.
// seed_sign_transaction takes its copy through the same seed_snapshot; run.sh's source gate holds every
// g_seed reader to that one function.
//
// Phases:
//   golden     sequential: each reader's answer on the unlocked wallet equals a vector captured from the
//              code before this fix (signatures byte-identical), and each refuses (NULL) once locked.
//   window     one process per reader (`window <reader>`). Thread A calls the reader; the seam
//              (SEED_LOCK_SEAM, compiled into seed_snapshot between its validity check and its copy)
//              stops A there and lets thread B run lockSession. The seam then waits for B to finish,
//              at most SEAM_WAIT_MS. Every flag between the threads is a RELAXED atomic, so the bridge's
//              own synchronization is the only happens-before edge ThreadSanitizer sees.
//                unfixed: B zeroes the seed at once; A copies the cleared seed and signs with it -- an
//                         answer that is neither the golden one nor a refusal -- and TSan reports the race
//                         on g_seed.
//                fixed:   B blocks on g_seedLock, which A holds; the seam times out, A copies the intact
//                         seed and answers the golden value; then B zeroes. TSan clean.
//   stress     (fixed arm) lock + re-create in a loop against every reader in a loop: each answer is the
//              golden value or NULL, nothing else, and TSan stays clean.
//   RED    -DSEED_READ_LOCK_UNFIXED: the lock compiled out (the reads as they were), `window <reader>`.
//   GREEN  all phases.
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>
#include <signal.h>
#include <sched.h>
#include <stdatomic.h>
#include <time.h>
#include <unistd.h>

#include "jni_bridge.h"   /* the bridge's own header, over host_jni/<jni.h> and host_jni/<android/log.h> */
#include "BRKey.h"
#include "BRCrypto.h"

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved);
jboolean JNICALL NativeBridge_createWalletFromBytes(JNIEnv *env, jobject thiz, jbyteArray phraseBytes,
                                                    jbyteArray passphraseBytes);
void JNICALL NativeBridge_lockSession(JNIEnv *env, jobject thiz);
jstring JNICALL NativeBridge_digiIdSign(JNIEnv *env, jobject thiz, jstring message, jstring host, jstring callbackUri,
                                        jint digiScopeIdentity, jint siteKeyRoot);
jstring JNICALL NativeBridge_digiIdAddress(JNIEnv *env, jobject thiz, jstring host, jstring callbackUri,
                                           jint digiScopeIdentity, jint siteKeyRoot);
jstring JNICALL NativeBridge_getDigiDollarReceiveAddress(JNIEnv *env, jobject thiz);
jstring JNICALL NativeBridge_getDigiDollarTaprootKeyHex(JNIEnv *env, jobject thiz);

static int g_fail = 0;
static void check(int cond, const char *what)
{
    printf("   %s: %s\n", cond ? "PASS" : "FAIL", what);
    if (! cond) g_fail++;
}

/* ---- the host VM and env ------------------------------------------------------------------------ */

/* Everything the host env hands out stays reachable from here, so the leak checker reports only what the
 * bridge itself allocates and does not free (its message bytes, a string it did not release). */
static void *g_kept[256];
static size_t g_keptCount = 0;
static void *keep(void *p)
{
    if (g_keptCount < sizeof(g_kept) / sizeof(*g_kept)) g_kept[g_keptCount++] = p;
    return p;
}

/* A Java byte[] as the host env hands it out. */
typedef struct { jsize len; jbyte *data; } HostArray;

static HostArray *hostArray(const void *bytes, size_t len)
{
    HostArray *a = keep(calloc(1, sizeof(*a)));
    a->len = (jsize)len;
    a->data = keep(calloc(len ? len : 1, 1));
    if (bytes && len) memcpy(a->data, bytes, len);
    return a;
}

/* A Java String as the host env holds it: UTF-16 code units. `text` is set for a string the bridge made
 * (NewStringUTF), so the KAT can read the bridge's answer. */
typedef struct { jsize len; jchar *units; char *text; } HostString;

static HostString *hostString(const jchar *units, size_t len)
{
    HostString *s = keep(calloc(1, sizeof(*s)));
    s->len = (jsize)len;
    s->units = keep(calloc(len ? len : 1, sizeof(jchar)));
    if (len) memcpy(s->units, units, len * sizeof(jchar));
    return s;
}

static jsize h_GetArrayLength(JNIEnv *e, jarray a) { (void)e; return ((HostArray *)a)->len; }
static jbyte *h_GetByteArrayElements(JNIEnv *e, jbyteArray a, jboolean *isCopy)
{
    (void)e;
    if (isCopy) *isCopy = JNI_FALSE;
    return ((HostArray *)a)->data;
}
static void h_ReleaseByteArrayElements(JNIEnv *e, jbyteArray a, jbyte *elems, jint mode)
{
    (void)e; (void)a; (void)elems; (void)mode;
}
static void h_GetByteArrayRegion(JNIEnv *e, jbyteArray a, jsize start, jsize len, jbyte *buf)
{
    (void)e;
    memcpy(buf, ((HostArray *)a)->data + start, (size_t)len);
}

static jsize h_GetStringLength(JNIEnv *e, jstring s) { (void)e; return ((HostString *)s)->len; }
static const jchar *h_GetStringChars(JNIEnv *e, jstring s, jboolean *isCopy)
{
    (void)e;
    HostString *h = s;
    jchar *copy = malloc((h->len ? (size_t)h->len : 1) * sizeof(jchar));
    memcpy(copy, h->units, (size_t)h->len * sizeof(jchar));
    if (isCopy) *isCopy = JNI_TRUE;
    return copy;
}
static void h_ReleaseStringChars(JNIEnv *e, jstring s, const jchar *chars) { (void)e; (void)s; free((void *)chars); }

/* Modified UTF-8, as the JNI specification defines GetStringUTFChars: each UTF-16 unit on its own (so a
 * surrogate pair is two 3-byte sequences), and U+0000 as C0 80, so the result holds no zero byte. */
static const char *h_GetStringUTFChars(JNIEnv *e, jstring s, jboolean *isCopy)
{
    (void)e;
    HostString *h = s;
    unsigned char *out = malloc((size_t)h->len * 3 + 1);
    size_t n = 0;
    for (jsize i = 0; i < h->len; i++) {
        uint32_t c = h->units[i];
        if (c != 0 && c < 0x80) {
            out[n++] = (unsigned char)c;
        } else if (c < 0x800) {
            out[n++] = (unsigned char)(0xC0 | (c >> 6));
            out[n++] = (unsigned char)(0x80 | (c & 0x3F));
        } else {
            out[n++] = (unsigned char)(0xE0 | (c >> 12));
            out[n++] = (unsigned char)(0x80 | ((c >> 6) & 0x3F));
            out[n++] = (unsigned char)(0x80 | (c & 0x3F));
        }
    }
    out[n] = 0;
    if (isCopy) *isCopy = JNI_TRUE;
    return (const char *)out;
}
static void h_ReleaseStringUTFChars(JNIEnv *e, jstring s, const char *chars) { (void)e; (void)s; free((void *)chars); }

static jstring h_NewStringUTF(JNIEnv *e, const char *bytes)
{
    (void)e;
    HostString *s = hostString(NULL, 0);
    s->text = keep(strdup(bytes));
    return s;
}

static const struct JNINativeInterface g_table = {
    .GetArrayLength = h_GetArrayLength,
    .GetByteArrayElements = h_GetByteArrayElements,
    .ReleaseByteArrayElements = h_ReleaseByteArrayElements,
    .GetByteArrayRegion = h_GetByteArrayRegion,
    .GetStringLength = h_GetStringLength,
    .GetStringChars = h_GetStringChars,
    .ReleaseStringChars = h_ReleaseStringChars,
    .GetStringUTFChars = h_GetStringUTFChars,
    .ReleaseStringUTFChars = h_ReleaseStringUTFChars,
    .NewStringUTF = h_NewStringUTF,
};
static JNIEnv g_envValue = &g_table;
static JNIEnv *env = &g_envValue;

static jint h_GetEnv(JavaVM *vm, void **out, jint version)
{
    (void)vm; (void)version;
    *out = (void *)env;
    return JNI_OK;
}
static const struct JNIInvokeInterface g_invoke = { .GetEnv = h_GetEnv };
static JavaVM g_vmValue = &g_invoke;

/* jni_registry.c is not compiled here; JNI_OnLoad's registration step succeeds. */
int dgb_register_natives(JNIEnv *e) { (void)e; return 0; }

/* The bridge's log lines are not part of what this KAT checks. */
int __android_log_print(int prio, const char *tag, const char *fmt, ...)
{
    (void)prio; (void)tag; (void)fmt;
    return 0;
}

static const char *kMnemonic =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
static HostArray *g_phrase;
static jstring g_message, g_siteUri, g_siteHost, g_digiScopeHost;
/* The wallet properties every wallet has before Coinomi step 3: BR_DIGIID_SCOPE_SHARED, BR_DIGIID_ROOT_DIGIBYTE. */
#define SCOPE_SHARED 1
#define ROOT_DIGIBYTE 1

static jstring jstr(const char *ascii)
{
    size_t n = strlen(ascii);
    jchar units[256];
    for (size_t i = 0; i < n && i < 256; i++) units[i] = (jchar)(unsigned char)ascii[i];
    return hostString(units, n);
}

/* The answer of a call, as text, or NULL for a refusal. */
static const char *text(jstring s) { return s ? ((HostString *)s)->text : NULL; }

static const char *r_signShared(void)
{
    return text(NativeBridge_digiIdSign(env, NULL, g_message, g_digiScopeHost, NULL, SCOPE_SHARED, ROOT_DIGIBYTE));
}
static const char *r_signSite(void)
{
    return text(NativeBridge_digiIdSign(env, NULL, g_message, g_siteHost, g_siteUri, SCOPE_SHARED, ROOT_DIGIBYTE));
}
static const char *r_addressSite(void)
{
    return text(NativeBridge_digiIdAddress(env, NULL, g_siteHost, g_siteUri, SCOPE_SHARED, ROOT_DIGIBYTE));
}
static const char *r_addressShared(void)
{
    return text(NativeBridge_digiIdAddress(env, NULL, g_digiScopeHost, NULL, SCOPE_SHARED, ROOT_DIGIBYTE));
}
static const char *r_ddAddress(void) { return text(NativeBridge_getDigiDollarReceiveAddress(env, NULL)); }
static const char *r_ddKeyHex(void) { return text(NativeBridge_getDigiDollarTaprootKeyHex(env, NULL)); }

/* Golden answers for the abandon…about wallet, captured from the code BEFORE this fix (develop 9866d171a;
 * the Digi-ID four from signMessage(…, 0), signIdentityMessage(…, siteUri, 0) and identityAddress, which the
 * readers below replace):
 * the fix must not change one byte of any of them. */
#define GOLDEN_SIGN_MESSAGE \
    "DGAf4MmtdP6D6QY1KREaznT3DZwxeAkWyn|IJfa83J6M26NUdVWygP+T7sgvXlLezRRDRIfYqRUVEMANdYC46ArRAAer1vZNb2FgEDnPr50b0tHI4YUYjgEVBU="
#define GOLDEN_SIGN_IDENTITY \
    "DPeEMYki92jeUSDgjkrfrTMVpvGWCHYd68|H/zr8zcfQz7pi1y1vywAsG7q30C04U0rEMX6BIvH/ooRfjgcWnIV3fL/c3DwxuusIseIjyKFNB279qr1KYNEfv8="
#define GOLDEN_IDENTITY_SITE \
    "DPeEMYki92jeUSDgjkrfrTMVpvGWCHYd68"
#define GOLDEN_IDENTITY_SHARED \
    "DGAf4MmtdP6D6QY1KREaznT3DZwxeAkWyn"
#define GOLDEN_DD_ADDRESS \
    "DD2kFC8U9uXT8Todwx8PX44ax61eipJ2YyEo2nTu2WyftaLFn7tM"
#define GOLDEN_DD_KEYHEX \
    "c658b546f759d43b3472685c282f6024ab34109550cb8e7a23fd665bd19cd5d1"
static const struct { const char *name; const char *(*call)(void); const char *golden; } kReaders[] = {
    { "digiIdSignShared", r_signShared, GOLDEN_SIGN_MESSAGE },
    { "digiIdSignSite", r_signSite, GOLDEN_SIGN_IDENTITY },
    { "digiIdAddressSite", r_addressSite, GOLDEN_IDENTITY_SITE },
    { "digiIdAddressShared", r_addressShared, GOLDEN_IDENTITY_SHARED },
    { "getDigiDollarReceiveAddress", r_ddAddress, GOLDEN_DD_ADDRESS },
    { "getDigiDollarTaprootKeyHex", r_ddKeyHex, GOLDEN_DD_KEYHEX },
};
#define NREADERS ((int)(sizeof(kReaders) / sizeof(*kReaders)))

static int same(const char *a, const char *b) { return a && b && strcmp(a, b) == 0; }

static void unlock_wallet(void)
{
    check(NativeBridge_createWalletFromBytes(env, NULL, g_phrase, NULL) == JNI_TRUE, "the wallet is (re)created");
}

/* ---- the seam: seed_snapshot calls it between its validity check and its copy ------------------- */

#ifndef SEAM_WAIT_MS
#define SEAM_WAIT_MS 300
#endif
static atomic_int g_seamArmed, g_inWindow, g_zeroed;   /* relaxed only: see the header */

static long now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
}

void seed_lock_seam(void)
{
    if (! atomic_exchange_explicit(&g_seamArmed, 0, memory_order_relaxed)) return;
    atomic_store_explicit(&g_inWindow, 1, memory_order_relaxed);
    long until = now_ms() + SEAM_WAIT_MS;
    while (! atomic_load_explicit(&g_zeroed, memory_order_relaxed) && now_ms() < until) sched_yield();
}

static int g_reader;
static const char *g_answer;

static void *window_reader(void *arg)
{
    (void)arg;
    g_answer = kReaders[g_reader].call();
    return NULL;
}

static void *window_locker(void *arg)
{
    (void)arg;
    while (! atomic_load_explicit(&g_inWindow, memory_order_relaxed)) sched_yield();
    NativeBridge_lockSession(env, NULL);
    atomic_store_explicit(&g_zeroed, 1, memory_order_relaxed);
    return NULL;
}

/* One reader against one lock, inside the window. Prints the outcome run.sh reads. */
static void window(int i)
{
    unlock_wallet();
    g_reader = i;
    g_answer = NULL;
    atomic_store_explicit(&g_inWindow, 0, memory_order_relaxed);
    atomic_store_explicit(&g_zeroed, 0, memory_order_relaxed);
    atomic_store_explicit(&g_seamArmed, 1, memory_order_relaxed);
    printf("   [step] %s against a lock\n", kReaders[i].name);
    pthread_t a, b;
    pthread_create(&b, NULL, window_locker, NULL);
    pthread_create(&a, NULL, window_reader, NULL);
    pthread_join(a, NULL);
    pthread_join(b, NULL);
    const char *outcome = same(g_answer, kReaders[i].golden) ? "INTACT"
                        : g_answer == NULL ? "REFUSED" : "CLEARED-SEED";
    printf("   [window] %s: %s%s%s\n", kReaders[i].name, outcome, g_answer && ! same(g_answer, kReaders[i].golden) ? " " : "",
           g_answer && ! same(g_answer, kReaders[i].golden) ? g_answer : "");
    check(kReaders[i].call() == NULL, "after the lock the reader refuses");
}

/* ---- stress: lock + re-create against every reader --------------------------------------------- */

#define CYCLES 12
static atomic_int g_stressDone;
static int g_rounds, g_answers, g_refusals, g_wrong;

static void *stress_locker(void *arg)
{
    (void)arg;
    for (int c = 0; c < CYCLES; c++) {
        NativeBridge_lockSession(env, NULL);
        sched_yield();
        (void)NativeBridge_createWalletFromBytes(env, NULL, g_phrase, NULL);
    }
    atomic_store_explicit(&g_stressDone, 1, memory_order_relaxed);
    return NULL;
}

static void *stress_reader(void *arg)
{
    (void)arg;
    while (! atomic_load_explicit(&g_stressDone, memory_order_relaxed)) {
        for (int i = 0; i < NREADERS; i++) {
            const char *got = kReaders[i].call();
            if (! got) g_refusals++;
            else if (same(got, kReaders[i].golden)) g_answers++;
            else { g_wrong++; printf("   [stress] %s answered %s\n", kReaders[i].name, got); }
        }
        g_rounds++;
    }
    return NULL;
}

static void on_alarm(int sig)
{
    static const char mark[] = "\n   [watchdog] stopped by the in-process alarm\n";
    (void)sig;
    (void)!write(STDOUT_FILENO, mark, sizeof(mark) - 1);
    _exit(142);
}

/* usage: seed_read_lock_kat all               golden, every window, stress (the default)
 *        seed_read_lock_kat window <reader>   the window phase for one reader
 *        seed_read_lock_kat print             the answers, to capture golden vectors */
int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    const char *alarmEnv = getenv("SEED_READ_LOCK_ALARM_S");
    int alarmS = alarmEnv ? atoi(alarmEnv) : 0;
    signal(SIGALRM, on_alarm);
    alarm(alarmS > 0 ? (unsigned)alarmS : 240);

    check(JNI_OnLoad(&g_vmValue, NULL) == JNI_VERSION_1_6, "the bridge boots (JNI_OnLoad)");
    g_phrase = hostArray(kMnemonic, strlen(kMnemonic));
    g_message = jstr("digiid://example.com/callback?x=0123456789abcdef");
    g_siteUri = jstr("https://example.com/callback");
    g_siteHost = jstr("example.com");
    g_digiScopeHost = jstr("digiscope.me");

    const char *mode = argc > 1 ? argv[1] : "all";
    if (strcmp(mode, "print") == 0) {
        unlock_wallet();
        for (int i = 0; i < NREADERS; i++) printf("%s %s\n", kReaders[i].name, kReaders[i].call());
        return g_fail ? 1 : 0;
    }
    if (strcmp(mode, "window") == 0) {
        int which = -1;
        for (int i = 0; argc > 2 && i < NREADERS; i++) if (strcmp(argv[2], kReaders[i].name) == 0) which = i;
        if (which < 0) { printf("unknown reader: %s\n", argc > 2 ? argv[2] : "(none)"); return 2; }
        window(which);
        return g_fail ? 1 : 0;
    }

    /* golden */
    unlock_wallet();
    for (int i = 0; i < NREADERS; i++) {
        const char *got = kReaders[i].call();
        printf("   [golden] %s: %s\n", kReaders[i].name, got ? got : "(null)");
        check(same(got, kReaders[i].golden), "the answer is byte-identical to the pre-fix vector");
    }
    NativeBridge_lockSession(env, NULL);
    for (int i = 0; i < NREADERS; i++) check(kReaders[i].call() == NULL, "a locked session refuses");

    for (int i = 0; i < NREADERS; i++) window(i);

    unlock_wallet();
    pthread_t a, b;
    pthread_create(&b, NULL, stress_locker, NULL);
    pthread_create(&a, NULL, stress_reader, NULL);
    pthread_join(a, NULL);
    pthread_join(b, NULL);
    printf("   [stress] %d locks against %d reader rounds: %d intact answers, %d refusals, %d wrong\n",
           CYCLES, g_rounds, g_answers, g_refusals, g_wrong);
    check(g_wrong == 0, "under contention every answer is the intact one or a refusal");
    check(g_rounds > 0, "the reader ran against the locks");

    if (g_fail) { printf("seed_read_lock_kat: %d check(s) failed\n", g_fail); return 1; }
    printf("seed_read_lock_kat: all phases finished\n");
    return 0;
}
