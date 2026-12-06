/*
 * digiid_core_bridge_main.c -- BRDigiId.h against the Android bridge it moved from, end to end.
 *
 * Compiles the bridge's OWN jni_wallet_sign.c and jni_wallet.c (with the core under them), over
 * identity_sign_bytes_kat's stand-ins for <jni.h> and <android/log.h>, boots it through the real JNI_OnLoad,
 * creates a wallet from a phrase through the real entry point, and calls the real choice-driven natives,
 * NativeBridge_digiIdSign and NativeBridge_digiIdAddress (Coinomi step 2: since task A3 the only ones; the
 * natives of 4.1.5, signMessage, signIdentityMessage and identityAddress, are gone, and bridge_golden.txt holds
 * what they answered). Each answer (or NULL) is held byte for byte to what the header answers (or refuses) for
 * the same seed -- the phrase's BRBIP39DeriveKey, as the bridge derives it -- the same message bytes and the
 * same URI bytes.
 *
 * The host env's strings are UTF-16, as a JVM's are; its GetStringUTFChars writes what ART's does (art_utf
 * below, transcribed from ART's runtime/jni/jni_internal.cc and libdexfile/dex/utf-inl.h: a surrogate pair
 * as its four-byte character, against the JNI specification, U+0000 as C0 80 and a lone surrogate as its
 * own three bytes). The header is handed BRDigiIdUriBytesFromUtf16's bytes for the URI, and
 * BRDigiIdUtf8FromUtf16's for the message, so the sweep holds both encoders to what the bridge hashes.
 *
 * The sweep's golden stream asks what a wallet on the upgrade row (SHARED + DIGIBYTE) asks; after it, a stream
 * that is not golden asks with every value of both properties, and the answers are held to the header's own
 * choose-then-derive.
 *
 *   digiid_core_bridge sweep    four phrases, a fixed pseudo-random stream of messages, URIs, indexes
 *                               and address formats, and long messages around 0xffff bytes.
 *   digiid_core_bridge print    the bridge's answers for the hand cases' fixed inputs (how the
 *                               literals in digiid_core_kat_main.c were read off the bridge).
 *   digiid_core_bridge natives <case|list>
 *                               the choice-driven natives of task A2 (digiIdSign, digiIdAddress,
 *                               digiIdIdentityKind, isDigiScopeHost): one case per run (THE CHOICE-DRIVEN
 *                               NATIVES, below; run.sh's NATIVES leg).
 *
 * THE GOLDEN FILE (bridge_golden.txt, run.sh's GOLDEN leg). Every `ADDRESS ...` and `SIGN ...` line of `print`,
 * and every `SWEEP ...` line of `sweep`, is the bridge's answer alone: the header has no part in it. `sweep`
 * prints one SWEEP line per phrase and one for the long messages: how many answers the bridge gave there and
 * the SHA-256 of all of them in order (golden_add below). Those lines were written to bridge_golden.txt once,
 * from the bridge of 4.1.5, before the Coinomi design's step 2 touches it, and run.sh compares them on every
 * run. Holding the bridge to the header says nothing once the bridge calls the header; the file still holds
 * it to the answers it gave before.
 *
 * Exit 0 when every answer agrees.
 */
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "jni_bridge.h"   /* the bridge's own header, over host_jni/<jni.h> and host_jni/<android/log.h> */
#include "BRBIP39Mnemonic.h"
#include "BRBase58.h"
#include "BRDigiId.h"

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved);
jboolean JNICALL NativeBridge_createWalletFromBytes(JNIEnv *env, jobject thiz, jbyteArray phraseBytes,
                                                    jbyteArray passphraseBytes);
jstring JNICALL NativeBridge_digiIdSign(JNIEnv *env, jobject thiz, jstring message, jstring host, jstring callbackUri,
                                        jint digiScopeIdentity, jint siteKeyRoot);
jstring JNICALL NativeBridge_digiIdAddress(JNIEnv *env, jobject thiz, jstring host, jstring callbackUri, jint digiScopeIdentity,
                                           jint siteKeyRoot);

static int g_fail = 0;
static void check(int cond, const char *fmt, ...)
{
    va_list ap;
    if (! cond) g_fail++;
    printf(cond ? "PASS: " : "FAIL: ");
    va_start(ap, fmt);
    vprintf(fmt, ap);
    va_end(ap);
    printf("\n");
}

/* ---- the host VM and env (as identity_sign_bytes_kat's) ------------------------------------------ */

typedef struct { jsize len; jbyte *data; } HostArray;
typedef struct { jsize len; jchar *units; char *text; } HostString;

/* Every string handed out is freed at the end of the step that made it. */
static void *g_owned[4096];
static size_t g_ownedCount = 0;
static void *own(void *p)
{
    if (g_ownedCount < sizeof(g_owned) / sizeof(*g_owned)) g_owned[g_ownedCount++] = p;
    else { fprintf(stderr, "host env: too many objects\n"); exit(2); }
    return p;
}
static void release_all(void)
{
    while (g_ownedCount > 0) free(g_owned[--g_ownedCount]);
}

static HostArray *hostArray(const void *bytes, size_t len)
{
    HostArray *a = own(calloc(1, sizeof(*a)));
    a->len = (jsize)len;
    a->data = own(calloc(len ? len : 1, 1));
    if (len) memcpy(a->data, bytes, len);
    return a;
}

static HostString *hostString(const jchar *units, size_t len)
{
    HostString *s = own(calloc(1, sizeof(*s)));
    s->len = (jsize)len;
    s->units = own(calloc(len ? len : 1, sizeof(jchar)));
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
static void h_ReleaseByteArrayElements(JNIEnv *e, jbyteArray a, jbyte *elems, jint mode) { (void)e; (void)a; (void)elems; (void)mode; }
static void h_GetByteArrayRegion(JNIEnv *e, jbyteArray a, jsize start, jsize len, jbyte *buf)
{
    (void)e;
    memcpy(buf, ((HostArray *)a)->data + start, (size_t)len);
}
static jsize h_GetStringLength(JNIEnv *e, jstring s) { (void)e; return ((HostString *)s)->len; }
static const jchar *h_GetStringChars(JNIEnv *e, jstring s, jboolean *isCopy)
{
    HostString *h = s;
    jchar *copy = malloc((h->len ? (size_t)h->len : 1) * sizeof(jchar));
    (void)e;
    memcpy(copy, h->units, (size_t)h->len * sizeof(jchar));
    if (isCopy) *isCopy = JNI_TRUE;
    return copy;
}
static void h_ReleaseStringChars(JNIEnv *e, jstring s, const jchar *chars) { (void)e; (void)s; free((void *)chars); }

/* What ART's GetStringUTFChars writes for units[0, n) into out (room for 3n + 1): its length, without the
 * NUL it also writes. ART's ConvertUtf16ToUtf8<kUtfUseShortZero = false, kUtfUse4ByteSequence = true,
 * kUtfReplaceBadSurrogates = false> (libdexfile/dex/utf-inl.h; the flags in runtime/jni/jni_internal.cc),
 * line for line. digiid_core_kat_main.c holds the header to the older form of the same rule. */
static size_t art_utf(const jchar *utf16, size_t char_count, unsigned char *out)
{
    size_t k = 0;
    for (size_t i = 0; i < char_count; ++i) {
        int has_trail = i + 1 != char_count && (utf16[i + 1] & 0xfc00u) == 0xdc00u;
        uint16_t ch = utf16[i];
        if (ch < 0x80u && ch != 0u) {
            out[k++] = (unsigned char)ch;                                   /* One byte. */
        } else if (ch < 0x800u) {
            out[k++] = (unsigned char)((ch >> 6) | 0xc0);                   /* Two bytes. */
            out[k++] = (unsigned char)((ch & 0x3f) | 0x80);
        } else if ((ch & 0xfc00u) == 0xd800u && has_trail) {
            const uint32_t offset = (0xd800u << 10) + 0xdc00u - 0x10000u;   /* A valid surrogate pair: four bytes. */
            uint32_t code_point = ((uint32_t)ch << 10) + (uint32_t)utf16[i + 1] - offset;
            ++i;
            out[k++] = (unsigned char)((code_point >> 18) | 0xf0);
            out[k++] = (unsigned char)(((code_point >> 12) & 0x3f) | 0x80);
            out[k++] = (unsigned char)(((code_point >> 6) & 0x3f) | 0x80);
            out[k++] = (unsigned char)((code_point & 0x3f) | 0x80);
        } else {
            out[k++] = (unsigned char)((ch >> 12) | 0xe0);                  /* Three bytes. */
            out[k++] = (unsigned char)(((ch >> 6) & 0x3f) | 0x80);
            out[k++] = (unsigned char)((ch & 0x3f) | 0x80);
        }
    }
    out[k] = 0;
    return k;
}
static const char *h_GetStringUTFChars(JNIEnv *e, jstring s, jboolean *isCopy)
{
    HostString *h = s;
    unsigned char *out = malloc((size_t)h->len * 3 + 1);
    (void)e;
    art_utf(h->units, (size_t)h->len, out);
    if (isCopy) *isCopy = JNI_TRUE;
    return (const char *)out;
}
static void h_ReleaseStringUTFChars(JNIEnv *e, jstring s, const char *chars) { (void)e; (void)s; free((void *)chars); }
static jstring h_NewStringUTF(JNIEnv *e, const char *bytes)
{
    HostString *s = hostString(NULL, 0);
    (void)e;
    s->text = own(strdup(bytes));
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

int dgb_register_natives(JNIEnv *e) { (void)e; return 0; }   /* jni_registry.c is not compiled here */
int __android_log_print(int prio, const char *tag, const char *fmt, ...) { (void)prio; (void)tag; (void)fmt; return 0; }

static const char *answerText(jstring answer) { return answer ? ((HostString *)answer)->text : NULL; }

/* ---- the bridge's answers alone, for bridge_golden.txt ------------------------------------------ */

static uint8_t *g_golden;
static size_t g_goldenLen, g_goldenCap;
static long g_goldenCount;

/* One answer of the bridge's, in order: its text and a newline, or "NULL" and a newline for a refusal. */
static void golden_add(const char *answer)
{
    const char *text = answer ? answer : "NULL";
    size_t n = strlen(text);
    if (g_goldenLen + n + 1 > g_goldenCap) {
        g_goldenCap = (g_goldenLen + n + 1) * 2;
        g_golden = realloc(g_golden, g_goldenCap);
        if (! g_golden) { fprintf(stderr, "out of memory\n"); exit(2); }
    }
    memcpy(g_golden + g_goldenLen, text, n);
    g_golden[g_goldenLen + n] = '\n';
    g_goldenLen += n + 1;
    g_goldenCount++;
}

/* Prints "SWEEP <label>: <count> answers, sha256 <hex>" for the answers added since the last line. */
static void golden_line(const char *label)
{
    uint8_t md[32];
    BRSHA256(md, g_golden ? g_golden : (const uint8_t *)"", g_goldenLen);
    printf("SWEEP %s: %ld answers, sha256 ", label, g_goldenCount);
    for (size_t i = 0; i < sizeof(md); i++) printf("%02x", md[i]);
    printf("\n");
    g_goldenLen = 0;
    g_goldenCount = 0;
}

/* A printed answer: the text, or "NULL" for a refusal (never a null pointer handed to printf). */
static const char *shown(jstring answer) { const char *t = answerText(answer); return t ? t : "NULL"; }

/* ---- the header's side ---------------------------------------------------------------------------- */

static uint8_t g_seed[64];
static uint8_t *g_work;
static size_t g_workCap;

static void need_work(size_t n)
{
    if (n <= g_workCap) return;
    free(g_work);
    g_work = malloc(n);
    g_workCap = n;
}

static int boot_phrase(const char *phrase)
{
    HostArray *p = hostArray(phrase, strlen(phrase));
    int ok = NativeBridge_createWalletFromBytes(env, NULL, p, NULL) == JNI_TRUE;
    BRBIP39DeriveKey(g_seed, phrase, NULL);
    release_all();
    return ok;
}

/* The header's answer for signMessage(units, format): into out, or NULL for a refusal. */
static const char *header_shared(const jchar *units, size_t n, int32_t format, char *out)
{
    size_t len = 0;
    uint8_t *bytes = malloc(3 * n + 1);
    const char *r = NULL;
    if (BRDigiIdUtf8FromUtf16(bytes, 3 * n + 1, &len, units, n) == BR_DIGIID_OK) {
        need_work(BRDigiIdDigestWorkSize(len));
        if (BRDigiIdSignShared(out, BR_DIGIID_ANSWER_CAPACITY, g_seed, sizeof(g_seed), bytes, len, format, g_work, g_workCap) ==
            BR_DIGIID_OK) r = out;
    }
    free(bytes);
    return r;
}

/* The header's bytes for a URI: BRDigiIdUriBytesFromUtf16's, into ub (room for 3 * un + 1). */
static size_t header_uri(const jchar *uri, size_t un, unsigned char *ub)
{
    size_t ulen = 0;
    static const jchar none[1] = { 0 };
    if (BRDigiIdUriBytesFromUtf16(ub, 3 * un + 1, &ulen, uri ? uri : none, uri ? un : 0) != BR_DIGIID_OK) {
        check(0, "BRDigiIdUriBytesFromUtf16 refused a %zu-unit URI", un);
        ulen = 0;
    }
    return ulen;
}

static const char *header_site(const jchar *units, size_t n, const jchar *uri, size_t un, int32_t index, char *out)
{
    size_t len = 0, ulen;
    uint8_t *bytes = malloc(3 * n + 1);
    unsigned char *ub = malloc(3 * un + 1);
    const char *r = NULL;
    ulen = header_uri(uri, un, ub);
    if (BRDigiIdUtf8FromUtf16(bytes, 3 * n + 1, &len, units, n) == BR_DIGIID_OK) {
        need_work(BRDigiIdSignSiteWorkSize(ulen, len));
        if (BRDigiIdSignSite(out, BR_DIGIID_ANSWER_CAPACITY, g_seed, sizeof(g_seed), BR_DIGIID_ROOT_DIGIBYTE, bytes, len, (const char *)ub,
                             ulen, index, g_work, g_workCap) == BR_DIGIID_OK) r = out;
    }
    free(bytes);
    free(ub);
    return r;
}

static const char *header_address(const jchar *uri, size_t un, int hasUri, int32_t index, char *out)
{
    unsigned char *ub = malloc(3 * un + 1);
    size_t ulen = header_uri(uri, hasUri ? un : 0, ub);
    const char *r = NULL;
    need_work(BRDigiIdIndexesWorkSize(ulen));
    if (BRDigiIdAddress(out, BR_DIGIID_ADDRESS_CAPACITY, g_seed, sizeof(g_seed), BR_DIGIID_ROOT_DIGIBYTE, hasUri, (const char *)ub, ulen,
                        index, g_work, g_workCap) == BR_DIGIID_OK) r = out;
    free(ub);
    return r;
}

static int same(const char *a, const char *b) { return (! a && ! b) || (a && b && strcmp(a, b) == 0); }

/* ---- a fixed pseudo-random stream --------------------------------------------------------------- */

static uint64_t RNG = 0x2545f4914f6cdd1dULL;
static uint64_t rnd(void) { RNG ^= RNG << 13; RNG ^= RNG >> 7; RNG ^= RNG << 17; return RNG; }
static uint64_t below(uint64_t n) { return rnd() % n; }

static jchar rnd_unit(void)
{
    switch (below(10)) {
        case 0: return 0x0000;
        case 1: return (jchar)(0xD800 + below(0x400));   /* a high surrogate */
        case 2: return (jchar)(0xDC00 + below(0x400));   /* a low surrogate */
        case 3: return (jchar)(0x80 + below(0x780));     /* two bytes */
        case 4: return (jchar)(0x800 + below(0xD000));   /* three bytes */
        case 5: return (jchar)(0xE000 + below(0x2000));
        default: return (jchar)(0x20 + below(0x5f));     /* printable ASCII */
    }
}

static size_t rnd_message(jchar *out, size_t cap)
{
    size_t n = (size_t)below(cap), i;
    for (i = 0; i < n; i++) {
        if (below(6) == 0 && i + 1 < n) {   /* a whole surrogate pair */
            out[i++] = (jchar)(0xD800 + below(0x400));
            out[i] = (jchar)(0xDC00 + below(0x400));
        }
        else out[i] = rnd_unit();
    }
    return n;
}

/* The sweep's callback URLs: an off-list base (its host in URI_HOSTS) with random units after its path, so the
 * authority is always the base's. A request's host and callback are one request's, as DigiIdRequest.parse makes
 * them, and no base is a DigiScope host: a DigiScope host's own callback signs nothing per-site (THE CHOICE). */
static const char *URI_BASES[] = { "https://example.com/callback", "http://localhost:8080/auth", "https://Example.COM/cb",
                                   "https://site.example/login" };
static const char *URI_HOSTS[] = { "example.com", "localhost", "example.com", "site.example" };

static size_t rnd_uri_from(jchar *out, size_t cap, size_t *base)
{
    size_t which = (size_t)below(sizeof(URI_BASES) / sizeof(*URI_BASES));
    const char *b = URI_BASES[which];
    size_t n = strlen(b), i, extra;
    if (base) *base = which;
    for (i = 0; i < n; i++) out[i] = (jchar)(unsigned char)b[i];
    extra = (size_t)below(cap - n);
    for (i = 0; i < extra; i++) {
        if (below(16) == 0 && i + 1 < extra) {   /* a whole surrogate pair: an emoji in the path */
            out[n + i++] = (jchar)(0xD800 + below(0x400));
            out[n + i] = (jchar)(0xDC00 + below(0x400));
        }
        else out[n + i] = below(8) == 0 ? rnd_unit() : (jchar)(0x21 + below(0x5e));
    }
    return n + extra;
}
static size_t rnd_uri(jchar *out, size_t cap) { return rnd_uri_from(out, cap, NULL); }

static const char *PHRASES[] = {
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
    "legal winner thank year wave sausage worth useful legal winner thank yellow",
    "letter advice cage absurd amount doctor acoustic avoid letter advice cage above",
    "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong",
};

static jstring jascii(const char *text)
{
    size_t n = strlen(text);
    jchar *u = calloc(n ? n : 1, sizeof(jchar));
    for (size_t i = 0; i < n; i++) u[i] = (jchar)(unsigned char)text[i];
    jstring s = hostString(u, n);
    free(u);
    return s;
}

/* An ASCII string as UTF-16 units, into u (room for cap): its length. */
static size_t ascii_units(const char *text, jchar *u, size_t cap)
{
    size_t n = strlen(text), i;
    if (n > cap) n = cap;
    for (i = 0; i < n; i++) u[i] = (jchar)(unsigned char)text[i];
    return n;
}

/* ---- the bridge's side of the sweep: the questions a wallet on the upgrade row asks ---------------------- */

/* DigiScope's shared identity signs units[0, n). */
static const char *sweep_shared(const jchar *units, size_t n)
{
    return answerText(NativeBridge_digiIdSign(env, NULL, hostString(units, n), jascii("api.digiscope.me"), NULL, 1, 1));
}
/* The per-site identity of the callback uri[0, un), whose host is `host`, signs units[0, n). */
static const char *sweep_site(const jchar *units, size_t n, const char *host, const jchar *uri, size_t un)
{
    return answerText(NativeBridge_digiIdSign(env, NULL, hostString(units, n), jascii(host), hostString(uri, un), 1, 1));
}
static const char *sweep_site_ascii(const jchar *units, size_t n, const char *host, const char *uri)
{
    return answerText(NativeBridge_digiIdSign(env, NULL, hostString(units, n), jascii(host), jascii(uri), 1, 1));
}
/* The address shown: the per-site identity's for the callback uri[0, un) of `host`, or with no host DigiScope's. */
static const char *sweep_address(const char *host, const jchar *uri, size_t un)
{
    return host ? answerText(NativeBridge_digiIdAddress(env, NULL, jascii(host), hostString(uri, un), 1, 1))
                : answerText(NativeBridge_digiIdAddress(env, NULL, jascii("api.digiscope.me"), NULL, 1, 1));
}

/* The header's own choose-then-derive for a request (host, the callback's UTF-16 units or none) and a message: the
 * answer and the address the natives must give, or 0 when they must refuse. The callback's bytes are
 * BRDigiIdUriBytesFromUtf16's (what GetStringUTFChars hands the bridge); the caller passes only pairs that are one
 * request's (a host and its own callback, or no callback). Answers the kind chosen (BR_DIGIID_IDENTITY_*), 0 refused. */
static int header_choice(const char *host, const jchar *cb, size_t cbn, int hasCb, int scope, int root, const jchar *msg, size_t mn,
                         char answer[BR_DIGIID_ANSWER_CAPACITY], char addr[BR_DIGIID_ADDRESS_CAPACITY])
{
    BRDigiIdChoice c;
    unsigned char *ub = malloc(3 * cbn + 1);
    uint8_t *mb = malloc(3 * mn + 1);
    size_t ulen = hasCb ? header_uri(cb, cbn, ub) : 0, mlen = 0;
    int ok = 0, kind = 0;
    if (BRDigiIdUtf8FromUtf16(mb, 3 * mn + 1, &mlen, msg, mn) == BR_DIGIID_OK &&
        BRDigiIdChooseIdentity(&c, host, strlen(host), hasCb ? (const char *)ub : NULL, ulen, (BRDigiIdScopeIdentity)scope,
                               (BRDigiIdRoot)root) == BR_DIGIID_OK) {
        kind = (int)c.kind;
        if (c.kind == BR_DIGIID_IDENTITY_SHARED) {
            need_work(BRDigiIdDigestWorkSize(mlen) + 64);
            ok = BRDigiIdAddress(addr, BR_DIGIID_ADDRESS_CAPACITY, g_seed, 64, (BRDigiIdRoot)root, 0, NULL, 0, 0, g_work, g_workCap) == BR_DIGIID_OK &&
                 BRDigiIdSignShared(answer, BR_DIGIID_ANSWER_CAPACITY, g_seed, 64, mb, mlen, 0, g_work, g_workCap) == BR_DIGIID_OK;
        } else if (c.kind == BR_DIGIID_IDENTITY_SITE) {
            need_work(BRDigiIdSignSiteWorkSize(c.uriLen, mlen) + BRDigiIdIndexesWorkSize(c.uriLen));
            ok = BRDigiIdAddress(addr, BR_DIGIID_ADDRESS_CAPACITY, g_seed, 64, c.root, 1, c.uri, c.uriLen, 0, g_work, g_workCap) == BR_DIGIID_OK &&
                 BRDigiIdSignSite(answer, BR_DIGIID_ANSWER_CAPACITY, g_seed, 64, c.root, mb, mlen, c.uri, c.uriLen, 0, g_work, g_workCap) ==
                     BR_DIGIID_OK;
        }
    }
    free(ub);
    free(mb);
    return ok ? kind : 0;
}

/* THE CHOICE, swept (not golden): random messages and requests, every value of both properties (and 0, 3, -1), on
 * and off DigiScope's list, with and without a callback; digiIdSign and digiIdAddress against header_choice, answer
 * for answer and refusal for refusal. Drawn after every golden line, so it moves none of them. */
static void choice_sweep(char *h1, char *h3, jchar *msg, jchar *uri, size_t cap)
{
    static const int BAD[] = { 0, 3, -1 };   /* no value, and values no build has given */
    static const char *DS[] = { "digiscope.me", "api.digiscope.me" };
    long agree = 0, differ = 0, answered = 0, refused = 0, site = 0, shared = 0;
    check(boot_phrase(PHRASES[2]), "phrase 2 again, for the choice");
    for (int it = 0; it < 600; it++) {
        size_t base = 0, mn = rnd_message(msg, cap), un = rnd_uri_from(uri, cap, &base), dn;
        int scope = below(5) ? 1 + (int)below(2) : BAD[below(3)], root = below(5) ? 1 + (int)below(2) : BAD[below(3)];
        int pick = (int)below(4), hasCb = 1;
        const char *host;
        jchar dsCb[64];
        const jchar *cb = uri;
        size_t cbn = un;
        char dsText[64];
        switch (pick) {
            case 0: host = DS[below(2)]; hasCb = 0; break;                                 /* DigiScope, no request (the Hub) */
            case 1: host = DS[below(2)];                                                   /* a QR login to DigiScope */
                    snprintf(dsText, sizeof(dsText), "https://%s/api/auth/digiid/callback", host);
                    dn = ascii_units(dsText, dsCb, sizeof(dsCb) / sizeof(*dsCb)); cb = dsCb; cbn = dn; break;
            case 2: host = URI_HOSTS[base]; break;                                         /* a site and its own callback */
            default: host = URI_HOSTS[base]; hasCb = 0; break;                            /* a site with no callback: refused */
        }
        const char *b1 = answerText(NativeBridge_digiIdSign(env, NULL, hostString(msg, mn), jascii(host), hasCb ? hostString(cb, cbn) : NULL,
                                                            scope, root));
        const char *b3 = answerText(NativeBridge_digiIdAddress(env, NULL, jascii(host), hasCb ? hostString(cb, cbn) : NULL, scope, root));
        int want = header_choice(host, cb, cbn, hasCb, scope, root, msg, mn, h1, h3);
        if (same(b1, want ? h1 : NULL) && same(b3, want ? h3 : NULL)) agree++;
        else if (differ++ < 6)
            check(0, "choice step %d (%s, callback %d, scope %d, root %d): the bridge says %s / %s, the header %s / %s", it, host, hasCb, scope,
                  root, b1 ? b1 : "NULL", b3 ? b3 : "NULL", want ? h1 : "NULL", want ? h3 : "NULL");
        if (want) { answered++; if (want == BR_DIGIID_IDENTITY_SHARED) shared++; else site++; }
        else refused++;
        release_all();
    }
    check(differ == 0, "%ld requests of every property value against the header's choose-then-derive: %ld agree, %ld differ", agree + differ, agree,
          differ);
    check(answered > 200 && refused > 150 && site > 100 && shared > 50,
          "the choice stream reaches answers (%ld: %ld shared, %ld per-site) and refusals (%ld)", answered, shared, site, refused);
}

static void sweep(void)
{
    char h1[BR_DIGIID_ANSWER_CAPACITY], h2[BR_DIGIID_ANSWER_CAPACITY], h3[BR_DIGIID_ADDRESS_CAPACITY];
    static jchar msg[200], uri[200];
    long agree = 0, differ = 0, answered = 0, refused = 0;

    check(JNI_OnLoad(&g_vmValue, NULL) == JNI_VERSION_1_6, "the bridge boots (JNI_OnLoad)");
    for (size_t p = 0; p < sizeof(PHRASES) / sizeof(*PHRASES); p++) {
        check(boot_phrase(PHRASES[p]), "a wallet is created from phrase %zu", p);
        for (int it = 0; it < 150; it++) {
            size_t base = 0, mn = rnd_message(msg, sizeof(msg) / sizeof(*msg)), un = rnd_uri_from(uri, sizeof(uri) / sizeof(*uri), &base);
            int hasUri = below(3) != 0;
            /* The three questions a wallet on the upgrade row (SHARED + DIGIBYTE) asks: DigiScope's shared identity signs a
             * message; a site's per-site identity signs it for that site's callback; and the address shown, a site's or
             * (no callback) DigiScope's. */
            const char *b1 = sweep_shared(msg, mn);
            const char *b2 = sweep_site(msg, mn, URI_HOSTS[base], uri, un);
            const char *b3 = sweep_address(hasUri ? URI_HOSTS[base] : NULL, uri, un);
            const char *a1 = header_shared(msg, mn, 0, h1);
            const char *a2 = header_site(msg, mn, uri, un, 0, h2);
            const char *a3 = header_address(uri, un, hasUri, 0, h3);
            const char *bs[3] = { b1, b2, b3 }, *as[3] = { a1, a2, a3 };
            for (int k = 0; k < 3; k++) {
                if (same(bs[k], as[k])) agree++;
                else if (differ++ < 6)
                    check(0, "phrase %zu step %d call %d (hasUri %d): the bridge says %s, the header %s", p, it, k,
                          hasUri, bs[k] ? bs[k] : "NULL", as[k] ? as[k] : "NULL");
                if (bs[k]) answered++;
                else refused++;
                golden_add(bs[k]);
            }
            release_all();
        }
        {
            char label[32];
            snprintf(label, sizeof(label), "phrase %zu", p);
            golden_line(label);
        }
    }

    /* Long messages: the bridge's length prefix around 0xffff, and above it. */
    check(boot_phrase(PHRASES[0]), "phrase 0 again");
    {
        static const size_t lens[] = { 0xfc, 0xfd, 0xfffe, 0xffff, 0x10000, 0x10001, 0x10100, 70000 };
        jchar *big = malloc(70000 * sizeof(jchar));
        for (size_t i = 0; i < 70000; i++) big[i] = (jchar)('a' + i % 26);
        for (size_t i = 0; i < sizeof(lens) / sizeof(*lens); i++) {
            const char *b1 = sweep_shared(big, lens[i]);
            const char *b2 = sweep_site_ascii(big, lens[i], "example.com", "https://example.com/callback");
            const char *a1 = header_shared(big, lens[i], 0, h1);
            static const jchar cb[] = { 'h','t','t','p','s',':','/','/','e','x','a','m','p','l','e','.','c','o','m','/','c','a','l','l','b','a','c','k' };
            const char *a2 = header_site(big, lens[i], cb, sizeof(cb) / sizeof(*cb), 0, h2);
            check(b1 && same(b1, a1), "a %zu-byte message: the shared identity's answer is the bridge's", lens[i]);
            check(b2 && same(b2, a2), "a %zu-byte message: the per-site identity's answer is the bridge's", lens[i]);
            golden_add(b1);
            golden_add(b2);
            release_all();
        }
        free(big);
        golden_line("long messages");
    }

    check(differ == 0, "%ld answers compared over four phrases: %ld agree, %ld differ", agree + differ, agree, differ);
    choice_sweep(h1, h3, msg, uri, sizeof(msg) / sizeof(*msg));
    check(answered == 3 * 150 * 4 && refused == 0, "a wallet on the upgrade row answers every question of the stream: %ld answered, %ld refused",
          answered, refused);

    /* The URI bytes alone: what the bridge's GetStringUTFChars hands seed_derive_identity_key, against
     * BRDigiIdUriBytesFromUtf16, over the URIs above and strings of arbitrary units. */
    {
        long same_bytes = 0, diff_bytes = 0, pairs = 0, nuls = 0, lone = 0;
        unsigned char *ub = malloc(3 * 200 + 1);
        for (int it = 0; it < 20000; it++) {
            size_t un = (it & 1) ? rnd_uri(uri, sizeof(uri) / sizeof(*uri)) : rnd_message(uri, sizeof(uri) / sizeof(*uri)), i;
            HostString *hs = hostString(uri, un);
            const char *art = h_GetStringUTFChars(env, hs, NULL);
            size_t alen = strlen(art), hlen = header_uri(uri, un, ub);
            for (i = 0; i < un; i++) {
                if (uri[i] == 0) nuls++;
                else if (uri[i] >= 0xD800 && uri[i] <= 0xDBFF && i + 1 < un && uri[i + 1] >= 0xDC00 && uri[i + 1] <= 0xDFFF) { pairs++; i++; }
                else if (uri[i] >= 0xD800 && uri[i] <= 0xDFFF) lone++;
            }
            if (alen == hlen && memcmp(art, ub, hlen) == 0) same_bytes++;
            else if (diff_bytes++ < 4) check(0, "a %zu-unit URI: GetStringUTFChars gives %zu bytes, BRDigiIdUriBytesFromUtf16 %zu", un, alen, hlen);
            h_ReleaseStringUTFChars(env, hs, art);
            release_all();
        }
        free(ub);
        check(diff_bytes == 0, "20000 URIs of UTF-16 units: BRDigiIdUriBytesFromUtf16's bytes are GetStringUTFChars's (%ld differ)", diff_bytes);
        check(pairs > 10000 && nuls > 5000 && lone > 5000, "the URIs hold surrogate pairs (%ld), U+0000 (%ld) and lone surrogates (%ld)",
              pairs, nuls, lone);
    }
}

/* The host of an ASCII callback URL "scheme://authority/...", as DigiIdRequest.parse reads it: the authority up to
 * a ':' or '/', lower-cased. Into a static buffer. */
static const char *host_of(const char *cb)
{
    static char h[128];
    const char *a = strstr(cb, "://");
    size_t n = 0;
    a = a ? a + 3 : cb;
    while (a[n] && a[n] != '/' && a[n] != ':' && n + 1 < sizeof(h)) { h[n] = (char)((a[n] >= 'A' && a[n] <= 'Z') ? a[n] - 'A' + 'a' : a[n]); n++; }
    h[n] = '\0';
    return h;
}

/* The bridge's answers for the hand cases' inputs, printed as the literals the hand cases hold. */
static void print(void)
{
    static const char *golden[] = {
        "https://example.com/callback", "https://example.com:8443/callback", "https://example.com:443/callback",
        "https://shop.example.com/digiid/callback/v1", "http://example.com/auth", "http://localhost:8080/auth",
        "https://example.com/cb", "https://example.com/",
        "https://example.com", "https://sub.domain-with-dash.co.uk/digiid/login.php", "http://192.168.1.10:3000/digiid",
        "https://Example.COM/cb", "https://site.example/login",
        /* DigiScope's login URL: the per-site identity a wallet whose digiScopeIdentity is SITE signs DigiScope with. */
        "https://api.digiscope.me/api/auth/digiid/callback",
    };
    static const char *login = "digiid://api.digiscope.me/api/auth/digiid/callback?x=00112233445566778899aabbccddeeff";
    static const char *loginCallback = "https://api.digiscope.me/api/auth/digiid/callback";   /* the login's own callback URL */
    static const char *request = "digiid://example.com/callback?x=abc123";
    static const jchar emoji[] = { 'g', 'm', ' ', 0xD83D, 0xDE00, ' ', '!' };

    JNI_OnLoad(&g_vmValue, NULL);
    boot_phrase(PHRASES[0]);
    for (size_t i = 0; i < sizeof(golden) / sizeof(*golden); i++) {
        /* An off-list site's callback under the upgrade row; DigiScope's login URL as a SITE wallet's DigiScope identity. */
        if (strcmp(golden[i], loginCallback) == 0)
            printf("ADDRESS %s %s\n", golden[i], shown(NativeBridge_digiIdAddress(env, NULL, jascii("api.digiscope.me"), NULL, 2, 1)));
        else
            printf("ADDRESS %s %s\n", golden[i], shown(NativeBridge_digiIdAddress(env, NULL, jascii(host_of(golden[i])), jascii(golden[i]), 1, 1)));
        release_all();
    }
    printf("ADDRESS shared %s\n", shown(NativeBridge_digiIdAddress(env, NULL, jascii("api.digiscope.me"), NULL, 1, 1)));
    {
        static const jchar emojiUri[] = { 'h','t','t','p','s',':','/','/','e','x','a','m','p','l','e','.','c','o','m','/', 0xD83D, 0xDE00 };
        static const jchar nulUri[] = { 'h','t','t','p','s',':','/','/','e','x','a','m','p','l','e','.','c','o','m','/', 'a', 0x0000, 'b' };
        static const jchar loneUri[] = { 'h','t','t','p','s',':','/','/','e','x','a','m','p','l','e','.','c','o','m','/', 'a', 0xD800, 'b' };
        jstring ex = jascii("example.com");
        printf("ADDRESS https://example.com/<U+1F600> %s\n", shown(NativeBridge_digiIdAddress(env, NULL, ex, hostString(emojiUri, 22), 1, 1)));
        printf("ADDRESS https://example.com/a<U+0000>b %s\n", shown(NativeBridge_digiIdAddress(env, NULL, ex, hostString(nulUri, 23), 1, 1)));
        printf("ADDRESS https://example.com/a<U+D800>b %s\n", shown(NativeBridge_digiIdAddress(env, NULL, ex, hostString(loneUri, 23), 1, 1)));
        printf("SIGN site emoji uri %s\n", shown(NativeBridge_digiIdSign(env, NULL, jascii(request), ex, hostString(emojiUri, 22), 1, 1)));
        release_all();
    }
    printf("SIGN shared login format 0 %s\n", shown(NativeBridge_digiIdSign(env, NULL, jascii(login), jascii("api.digiscope.me"), jascii(loginCallback), 1, 1)));
    printf("SIGN shared empty format 0 %s\n", shown(NativeBridge_digiIdSign(env, NULL, jascii(""), jascii("api.digiscope.me"), NULL, 1, 1)));
    printf("SIGN site request %s\n", shown(NativeBridge_digiIdSign(env, NULL, jascii(request), jascii("example.com"), jascii(golden[0]), 1, 1)));
    printf("SIGN site login %s\n", shown(NativeBridge_digiIdSign(env, NULL, jascii(login), jascii("api.digiscope.me"), jascii(loginCallback), 2, 1)));
    printf("SIGN shared request %s\n", shown(NativeBridge_digiIdSign(env, NULL, jascii(request), jascii("digiscope.me"), NULL, 1, 1)));
    printf("SIGN site emoji %s\n", shown(NativeBridge_digiIdSign(env, NULL, hostString(emoji, 7), jascii("site.example"),
                                                                   jascii("https://site.example/login"), 1, 1)));
    release_all();
    boot_phrase("inhale praise target steak garlic cricket paper better evil almost sadness crawl city banner amused fringe fox "
                "insect roast aunt prefer hollow basic ladder");
    printf("ADDRESS bitid inhale %s\n", shown(NativeBridge_digiIdAddress(env, NULL, jascii("bitid.bitcoin.blue"), jascii("http://bitid.bitcoin.blue/callback"), 1, 1)));
    release_all();
}

/* ==== THE CHOICE-DRIVEN NATIVES (Coinomi design step 2, task A2) ====================================
 *
 * digiIdSign, digiIdAddress, digiIdIdentityKind and isDigiScopeHost, the real bodies in jni_wallet_sign.c over
 * the real jni_wallet.c accessors, held to: the three natives they replace (neutrality), the addresses Coinomi
 * signed with and BitID's published vector, the header's own choose-then-derive (the address shown is the
 * address signed), and every refusal. `natives <case>` runs one case; `natives list` names them. run.sh's
 * NATIVES leg builds the bridge once per -DDIGIID_BRIDGE_UNFIXED bit (jni_bridge.h) and each arm must fail
 * exactly the cases it lists. */

#define SCOPE_SHARED 1   /* BR_DIGIID_SCOPE_*, as Kotlin's DigiIdWire passes them */
#define SCOPE_SITE   2
#define ROOT_DIGIBYTE 1  /* BR_DIGIID_ROOT_* */
#define ROOT_STANDARD 2

jstring JNICALL NativeBridge_digiIdSign(JNIEnv *env, jobject thiz, jstring message, jstring host, jstring callbackUri,
                                        jint digiScopeIdentity, jint siteKeyRoot);
jstring JNICALL NativeBridge_digiIdAddress(JNIEnv *env, jobject thiz, jstring host, jstring callbackUri, jint digiScopeIdentity,
                                           jint siteKeyRoot);
jint JNICALL NativeBridge_digiIdIdentityKind(JNIEnv *env, jobject thiz, jstring host, jstring callbackUri, jint digiScopeIdentity,
                                             jint siteKeyRoot);
jboolean JNICALL NativeBridge_isDigiScopeHost(JNIEnv *env, jobject thiz, jstring host);
void JNICALL NativeBridge_lockSession(JNIEnv *env, jobject thiz);

/* digiid_core_kat_main.c's literals (each read off the bridge, measured on Coinomi, or the independent model's,
 * as it says there and as slip13_model.py gives them again). */
static const char *N_ABANDON = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
static const char *N_SHARED_ADDRESS = "DGAf4MmtdP6D6QY1KREaznT3DZwxeAkWyn";
static const char *N_LOGIN = "digiid://api.digiscope.me/api/auth/digiid/callback?x=00112233445566778899aabbccddeeff";
static const char *N_LOGIN_CALLBACK = "https://api.digiscope.me/api/auth/digiid/callback";
static const char *N_LOGIN_ANSWER_P2PKH =
    "DGAf4MmtdP6D6QY1KREaznT3DZwxeAkWyn|IJLIETravKerVp4gJvRQ06/4Iply4OS/rx8qzRCV5MfVJxwTH0pm0cSkHYy8JvOYVUNrD+ldzl5b1qQZZ6CYmqU=";
static const char *N_REQUEST = "digiid://example.com/callback?x=abc123";
static const char *N_REQUEST_CALLBACK = "https://example.com/callback";
static const char *N_REQUEST_SITE_ANSWER =
    "DPeEMYki92jeUSDgjkrfrTMVpvGWCHYd68|H04hUIUu+y0CNyLxVH35AVWVzTxQgDJxiRyH7JP9RUHnEZfnLkA70TurMuFs1A1YTbYfC5y0WF6fROn2Z7SA1dI=";
static const char *N_EMOJI_SITE_ANSWER =
    "DFfdC1dpu7GjqwbHBGwMbuHzwtfBE2r5Wx|IEjMM6/dfsv1K8w5HKPNCFHV/bjkzpPkLyi9KRdyyqm5a70pMTDcL5Bc+HjtmX+FblU+9Up/NIXxIVDNNLfAbDE=";
static const char *N_COINOMI_DIGISCOPE = "DSsC7WWi7mgr4t7xEw9kmcZqgQq6YJjdri";   /* measured on Coinomi, 2026-11-17 */
static const char *N_LOGIN_ANSWER_STANDARD_SITE =
    "DSsC7WWi7mgr4t7xEw9kmcZqgQq6YJjdri|IMx5g483pmrhXxBN7sywXP4364mTuX1jM7F2QAMJZ5CzKifnD1bbptCQGvlXMB78Xo6URQkWkPV1IIbSh/o+lfI=";

static int n_fail_before;
static void n_begin(void) { n_fail_before = g_fail; JNI_OnLoad(&g_vmValue, NULL); }

static const char *n_sign(const char *msg, const char *host, const char *cb, int scope, int root)
{
    return answerText(NativeBridge_digiIdSign(env, NULL, jascii(msg), host ? jascii(host) : NULL, cb ? jascii(cb) : NULL, scope, root));
}
static const char *n_address(const char *host, const char *cb, int scope, int root)
{
    return answerText(NativeBridge_digiIdAddress(env, NULL, host ? jascii(host) : NULL, cb ? jascii(cb) : NULL, scope, root));
}
static int n_kind(const char *host, const char *cb, int scope, int root)
{
    return (int)NativeBridge_digiIdIdentityKind(env, NULL, host ? jascii(host) : NULL, cb ? jascii(cb) : NULL, scope, root);
}
/* The address half of an answer "<address>|<signature>" equals addr. */
static int n_signed_by(const char *answer, const char *addr)
{
    size_t n = addr ? strlen(addr) : 0;
    return answer && addr && n > 0 && strncmp(answer, addr, n) == 0 && answer[n] == '|';
}

/* The rule the natives hold host and callback to, written here apart from the bridge's: no callback (NULL or
 * empty), or "https://" or "http://" followed by an authority (up to the first '/') whose lower-cased text is the host
 * or the host, ':' and digits. What DigiIdRequest.parse gives: its callback is scheme://authority/path and its domain
 * the authority's host. */
static int n_pair_ok(const char *host, const char *cb)
{
    char auth[256], want[300];
    const char *a, *slash;
    size_t n, i;
    if (! cb || ! cb[0]) return 1;
    if (strncmp(cb, "https://", 8) == 0) a = cb + 8;
    else if (strncmp(cb, "http://", 7) == 0) a = cb + 7;
    else return 0;
    slash = strchr(a, '/');
    n = slash ? (size_t)(slash - a) : strlen(a);
    if (n >= sizeof(auth)) return 0;
    for (i = 0; i < n; i++) auth[i] = (char)((a[i] >= 'A' && a[i] <= 'Z') ? a[i] - 'A' + 'a' : a[i]);
    auth[n] = '\0';
    if (! host || ! host[0]) return 0;
    if (strcmp(auth, host) == 0) return 1;
    snprintf(want, sizeof(want), "%s:", host);
    if (strncmp(auth, want, strlen(want)) != 0 || auth[strlen(want)] == '\0') return 0;
    return strspn(auth + strlen(want), "0123456789") == strlen(auth + strlen(want));
}

/* The header's own choose-then-derive for the test's seed (g_seed): the address and the answer over msg that the
 * natives must give, or 0 when they must refuse (the header refuses, or host and callback are not one request's).
 * ASCII host and callback: their bytes are GetStringUTFChars's. */
static int n_header(const char *host, const char *cb, int scope, int root, const char *msg, char addr[BR_DIGIID_ADDRESS_CAPACITY],
                    char answer[BR_DIGIID_ANSWER_CAPACITY])
{
    BRDigiIdChoice c;
    static uint8_t work[4096];
    if (! n_pair_ok(host, cb)) return 0;
    if (BRDigiIdChooseIdentity(&c, host, host ? strlen(host) : 0, cb, cb ? strlen(cb) : 0, (BRDigiIdScopeIdentity)scope,
                               (BRDigiIdRoot)root) != BR_DIGIID_OK) return 0;
    if (c.kind == BR_DIGIID_IDENTITY_SHARED)
        return BRDigiIdAddress(addr, BR_DIGIID_ADDRESS_CAPACITY, g_seed, 64, (BRDigiIdRoot)root, 0, NULL, 0, 0, work, sizeof(work)) == BR_DIGIID_OK &&
               BRDigiIdSignShared(answer, BR_DIGIID_ANSWER_CAPACITY, g_seed, 64, (const uint8_t *)msg, strlen(msg), 0, work, sizeof(work)) == BR_DIGIID_OK;
    return BRDigiIdAddress(addr, BR_DIGIID_ADDRESS_CAPACITY, g_seed, 64, c.root, 1, c.uri, c.uriLen, 0, work, sizeof(work)) == BR_DIGIID_OK &&
           BRDigiIdSignSite(answer, BR_DIGIID_ANSWER_CAPACITY, g_seed, 64, c.root, (const uint8_t *)msg, strlen(msg), c.uri, c.uriLen, 0, work,
                            sizeof(work)) == BR_DIGIID_OK;
}

static const char *SCOPE_NAME[] = { "none", "SHARED", "SITE" };
static const char *ROOT_NAME[] = { "none", "DIGIBYTE", "STANDARD" };

/* A message as UTF-16 units, as a JVM holds it. */
typedef struct { const jchar *u; size_t n; const char *name; } NMsg;
static const jchar NM_ASCII[] = { 'd','i','g','i','i','d',':','/','/','e','x','a','m','p','l','e','.','c','o','m','/','c','b','?','x','=','1' };
static const jchar NM_EMOJI[] = { 'g', 'm', ' ', 0xD83D, 0xDE00, ' ', '!' };              /* a surrogate pair: four UTF-8 bytes */
static const jchar NM_NUL[] = { 'a', 0x0000, 'b', 0x0000 };                              /* U+0000: one 00 byte, not C0 80 */
static const jchar NM_LONE_HIGH[] = { 'x', 0xD800, 'y' };                                /* a lone surrogate: '?' */
static const jchar NM_LONE_LOW[] = { 0xDC00, 'z', 0xDBFF };
static const jchar NM_MIXED[] = { 0x00E9, 0x4E2D, 0xD83D, 0xDE00, 0x0000, 0xDFFF, 0x07FF, 0xFFFF };
static const NMsg NMSGS[] = {
    { NM_ASCII, sizeof(NM_ASCII) / sizeof(jchar), "ASCII" }, { NM_EMOJI, 0, "empty" }, { NM_EMOJI, sizeof(NM_EMOJI) / sizeof(jchar), "emoji" },
    { NM_NUL, sizeof(NM_NUL) / sizeof(jchar), "U+0000" }, { NM_LONE_HIGH, sizeof(NM_LONE_HIGH) / sizeof(jchar), "lone high surrogate" },
    { NM_LONE_LOW, sizeof(NM_LONE_LOW) / sizeof(jchar), "lone low surrogates" }, { NM_MIXED, sizeof(NM_MIXED) / sizeof(jchar), "mixed non-ASCII" },
};
static const char *n_sign_units(const NMsg *m, const char *host, const char *cb, int scope, int root)
{
    return answerText(NativeBridge_digiIdSign(env, NULL, hostString(m->u, m->n), host ? jascii(host) : NULL, cb ? jascii(cb) : NULL, scope, root));
}

/* NEUTRALITY. Every wallet before step 3 is SHARED + DIGIBYTE: on a DigiScope host the natives answer the shared
 * identity's answer (BRDigiIdSignShared, P2PKH: what signMessage(…, 0) answered in 4.1.5) and its address, and
 * elsewhere the callback's per-site identity under DIGIBYTE (BRDigiIdSignSite / BRDigiIdAddress: what
 * signIdentityMessage(…, callback, 0) and identityAddress(callback, 0) answered), byte for byte, over ASCII and
 * non-ASCII messages (an emoji, U+0000, lone surrogates: the bytes message_utf8 writes), with the bridge's literals
 * as well. Until task A3 this case held the natives to the natives of 4.1.5 directly; A3 removed those, and the
 * header was held equal to them answer for answer up to then (the BRIDGE leg), as bridge_golden.txt still is. On a DigiScope host the root does
 * not matter under SHARED (STANDARD too gives the shared identity), and off the list digiScopeIdentity does not (SITE
 * too gives the callback's DIGIBYTE identity). Every host and callback here are one request's. */
static void native_neutral(void)
{
    static const char *DS[] = { "digiscope.me", "api.digiscope.me" };
    static const char *DS_PATH[] = { NULL, "/api/auth/digiid/callback", "/api/digiid-probe/callback" };
    static const struct { const char *host, *cb; } OFF[] = {
        { "example.com", "https://example.com/callback" }, { "example.com", "https://example.com:8443/callback" },
        { "shop.example.com", "https://shop.example.com/digiid/callback/v1" }, { "localhost", "http://localhost:8080/auth" },
        { "www.digiscope.me", "https://www.digiscope.me/api/digiid/callback" }, { "id.digistamp.co", "https://id.digistamp.co/api/auth/digiid/callback" },
        { "example.com", "https://Example.COM/cb" },
    };
    static const jchar EMOJI_MSG[] = { 'g', 'm', ' ', 0xD83D, 0xDE00, ' ', '!' };
    static const NMsg EMOJI = { EMOJI_MSG, 7, "gm <U+1F600> !" };
    size_t i, j, m;
    int r, s;

    n_begin();
    check(boot_phrase(N_ABANDON), "a wallet is created from the test phrase");
    for (i = 0; i < 2; i++) {
        for (j = 0; j < sizeof(DS_PATH) / sizeof(*DS_PATH); j++) {
            char cbuf[128];
            const char *cb = NULL;
            if (DS_PATH[j]) { snprintf(cbuf, sizeof(cbuf), "https://%s%s", DS[i], DS_PATH[j]); cb = cbuf; }
            for (r = ROOT_DIGIBYTE; r <= ROOT_STANDARD; r++) {
                for (m = 0; m < sizeof(NMSGS) / sizeof(*NMSGS); m++) {
                    char hb[BR_DIGIID_ANSWER_CAPACITY];
                    const char *want = header_shared(NMSGS[m].u, NMSGS[m].n, 0, hb);
                    const char *now = n_sign_units(&NMSGS[m], DS[i], cb, SCOPE_SHARED, r);
                    check(want && same(now, want), "%s, callback %s, SHARED + %s, %s message: digiIdSign is the shared identity's P2PKH answer",
                          DS[i], cb ? cb : "none", ROOT_NAME[r], NMSGS[m].name);
                    release_all();
                }
                const char *now = n_address(DS[i], cb, SCOPE_SHARED, r);
                check(same(now, N_SHARED_ADDRESS), "%s, callback %s, SHARED + %s: digiIdAddress is the shared identity's, %s",
                      DS[i], cb ? cb : "none", ROOT_NAME[r], N_SHARED_ADDRESS);
                release_all();
            }
        }
        if (strcmp(DS[i], "api.digiscope.me") == 0)
            check(same(n_sign(N_LOGIN, DS[i], N_LOGIN_CALLBACK, SCOPE_SHARED, ROOT_DIGIBYTE), N_LOGIN_ANSWER_P2PKH),
                  "api.digiscope.me: the login signed SHARED + DIGIBYTE is the bridge's literal (bridge_golden.txt's SIGN shared login format 0)");
        check(same(n_sign(N_LOGIN, DS[i], NULL, SCOPE_SHARED, ROOT_DIGIBYTE), N_LOGIN_ANSWER_P2PKH),
              "%s, no callback: the login signed SHARED + DIGIBYTE is the bridge's literal", DS[i]);
        release_all();
    }
    for (i = 0; i < sizeof(OFF) / sizeof(*OFF); i++) {
        for (s = SCOPE_SHARED; s <= SCOPE_SITE; s++) {
            for (m = 0; m < sizeof(NMSGS) / sizeof(*NMSGS); m++) {
                char hb[BR_DIGIID_ANSWER_CAPACITY];
                jchar cbu[128];
                size_t cbn = ascii_units(OFF[i].cb, cbu, sizeof(cbu) / sizeof(*cbu));
                const char *old = header_site(NMSGS[m].u, NMSGS[m].n, cbu, cbn, 0, hb);
                const char *now = n_sign_units(&NMSGS[m], OFF[i].host, OFF[i].cb, s, ROOT_DIGIBYTE);
                check(old && same(now, old), "%s (%s), %s + DIGIBYTE, %s message: digiIdSign is the callback's DIGIBYTE identity's answer", OFF[i].host,
                      OFF[i].cb, SCOPE_NAME[s], NMSGS[m].name);
                release_all();
            }
            char ha[BR_DIGIID_ADDRESS_CAPACITY];
            jchar cbu[128];
            size_t cbn = ascii_units(OFF[i].cb, cbu, sizeof(cbu) / sizeof(*cbu));
            const char *old = header_address(cbu, cbn, 1, 0, ha);
            const char *now = n_address(OFF[i].host, OFF[i].cb, s, ROOT_DIGIBYTE);
            check(old && same(now, old), "%s (%s), %s + DIGIBYTE: digiIdAddress is the callback's DIGIBYTE identity's, %s", OFF[i].host, OFF[i].cb,
                  SCOPE_NAME[s], old ? old : "NULL");
            release_all();
        }
    }
    check(same(n_sign(N_REQUEST, "example.com", N_REQUEST_CALLBACK, SCOPE_SHARED, ROOT_DIGIBYTE), N_REQUEST_SITE_ANSWER),
          "the request signed SHARED + DIGIBYTE is the bridge's literal (bridge_golden.txt's SIGN site request)");
    check(same(n_sign_units(&EMOJI, "site.example", "https://site.example/login", SCOPE_SHARED, ROOT_DIGIBYTE), N_EMOJI_SITE_ANSWER),
          "\"gm <U+1F600> !\" signed for https://site.example/login, SHARED + DIGIBYTE, is the bridge's literal (bridge_golden.txt's SIGN site emoji)");
    release_all();
}

/* COINOMI THROUGH THE BRIDGE. A wallet restored as from Coinomi (SITE + STANDARD) signs in to DigiScope, on either
 * host and whatever that host's request's callback (or none), as the address Coinomi signed DigiScope's login with;
 * and the login signed is the whole committed answer: always DigiScope's login URL, never the request's own. */
static void native_coinomi(void)
{
    static const char *DS[] = { "api.digiscope.me", "digiscope.me" };
    static const char *PATH[] = { NULL, "", "/api/auth/digiid/callback", "/api/digiid-probe/callback", ":443/x" };
    size_t i, j;

    n_begin();
    check(boot_phrase(N_ABANDON), "a wallet is created from the test phrase");
    for (i = 0; i < 2; i++) {
        for (j = 0; j < sizeof(PATH) / sizeof(*PATH); j++) {
            char cbuf[128];
            const char *cb = NULL;
            if (PATH[j] && PATH[j][0]) { snprintf(cbuf, sizeof(cbuf), "https://%s%s", DS[i], PATH[j]); cb = cbuf; }
            else if (PATH[j]) cb = "";
            check(same(n_address(DS[i], cb, SCOPE_SITE, ROOT_STANDARD), N_COINOMI_DIGISCOPE),
                  "digiIdAddress(%s, %s, SITE, STANDARD) is %s, Coinomi's DigiScope address", DS[i], cb ? cb : "null", N_COINOMI_DIGISCOPE);
            check(same(n_sign(N_LOGIN, DS[i], cb, SCOPE_SITE, ROOT_STANDARD), N_LOGIN_ANSWER_STANDARD_SITE),
                  "digiIdSign(LOGIN, %s, %s, SITE, STANDARD) is the whole committed answer", DS[i], cb ? cb : "null");
            check(n_kind(DS[i], cb, SCOPE_SITE, ROOT_STANDARD) == 2, "and digiIdIdentityKind says per-site (2)");
            release_all();
        }
    }
}

/* THE ADDRESS SHOWN IS THE ADDRESS SIGNED (the roadmap's done-criterion for step 2): over hosts on and off the list,
 * both values of each property, with and without a callback (each host with callbacks of its own requests), digiIdAddress
 * equals the address half of digiIdSign, and both equal the header's choose-then-derive; a refusal is a refusal from all
 * three. */
static void native_shown_is_signed(void)
{
    static const char *HOSTS[] = { "digiscope.me", "api.digiscope.me", "example.com", "www.digiscope.me", "id.digistamp.co", "digiscope.me.",
                                   "bitid.bitcoin.blue" };
    static const char *PATH[] = { NULL, "", "https://%s/api/auth/digiid/callback", "https://%s:8443/cb", "http://%s/x", "https://%s" };
    const char *phrases[] = { N_ABANDON, PHRASES[1] };
    char addr[BR_DIGIID_ADDRESS_CAPACITY], answer[BR_DIGIID_ANSWER_CAPACITY];
    long answered = 0, refused = 0, bad = 0;
    size_t p, h, c;
    int s, r;

    n_begin();
    for (p = 0; p < 2; p++) {
        check(boot_phrase(phrases[p]), "a wallet is created from phrase %zu", p);
        for (h = 0; h < sizeof(HOSTS) / sizeof(*HOSTS); h++) {
            for (c = 0; c < sizeof(PATH) / sizeof(*PATH); c++) {
                char cbuf[160];
                const char *cb = PATH[c];
                if (PATH[c] && PATH[c][0]) { snprintf(cbuf, sizeof(cbuf), PATH[c], HOSTS[h]); cb = cbuf; }
                for (s = SCOPE_SHARED; s <= SCOPE_SITE; s++) {
                    for (r = ROOT_DIGIBYTE; r <= ROOT_STANDARD; r++) {
                        const char *shown = n_address(HOSTS[h], cb, s, r);
                        const char *signedAnswer = n_sign(N_LOGIN, HOSTS[h], cb, s, r);
                        int want = n_header(HOSTS[h], cb, s, r, N_LOGIN, addr, answer);
                        int ok = want ? (same(shown, addr) && same(signedAnswer, answer) && n_signed_by(signedAnswer, shown) &&
                                         n_kind(HOSTS[h], cb, s, r) == (BRDigiIdIsDigiScopeHost(HOSTS[h], strlen(HOSTS[h])) && s == SCOPE_SHARED ? 1 : 2))
                                      : (! shown && ! signedAnswer && n_kind(HOSTS[h], cb, s, r) == 0);
                        if (want) answered++;
                        else refused++;
                        if (! ok && bad++ < 8)
                            check(0, "phrase %zu, %s, callback %s, %s + %s: shown %s, signed %s; the header: %s, %s", p, HOSTS[h], cb ? cb : "none",
                                  SCOPE_NAME[s], ROOT_NAME[r], shown ? shown : "NULL", signedAnswer ? signedAnswer : "NULL", want ? addr : "refused",
                                  want ? answer : "");
                        release_all();
                    }
                }
            }
        }
    }
    check(bad == 0, "%ld requests: the address shown is the address that signs, and both are the header's (%ld differ)", answered + refused, bad);
    check(answered > 200 && refused >= 20, "the sweep reaches answers (%ld) and refusals (%ld: a host off the list with no callback)", answered, refused);
}

/* ONE REQUEST. The host and the callback are one request's: a callback whose authority is not the host (or the host
 * and a port), up to letter case, is refused by all three, under every pair of properties. So a DigiScope host cannot
 * be paired with another site's callback (it would sign with DigiScope's identity for that site), nor another site's
 * host with DigiScope's login URL. What DigiIdRequest.parse gives (a port, an upper-case authority, http) is answered. */
static void native_host_callback_mismatch(void)
{
    static const struct { const char *host, *cb; } BAD[] = {
        { "digiscope.me", "https://example.com/callback" }, { "api.digiscope.me", "https://example.com/callback" },
        { "api.digiscope.me", "https://digiscope.me/api/digiid-probe/callback" }, { "digiscope.me", "https://api.digiscope.me/api/auth/digiid/callback" },
        { "api.digiscope.me", "https://api.digiscope.me.evil.example/api/auth/digiid/callback" },
        { "example.com", "https://api.digiscope.me/api/auth/digiid/callback" }, { "example.com", "https://example.com.evil/x" },
        { "example.com", "https://evil.example.com/x" }, { "example.com", "https://example.com@evil.example/x" },
        { "example.com", "https://evil.example@example.com/x" }, { "example.com", "ftp://example.com/x" }, { "example.com", "example.com/x" },
        { "example.com", "https://example.com:/x" }, { "example.com", "https://example.com:44a/x" }, { "example.com", "https://exampl/x" },
        { "example.com", "https:/example.com/x" }, { "example.com", "HTTPS://example.com/x" }, { "example.com", "https://" },
        { "example.co", "https://example.com/x" },
    };
    static const struct { const char *host, *cb; } GOOD[] = {
        { "example.com", "https://EXAMPLE.com/cb" }, { "example.com", "https://example.com:8443/cb" }, { "example.com", "http://example.com/cb" },
        { "example.com", "https://example.com" }, { "localhost", "http://localhost:8080/auth" },
    };
    size_t i;
    int s, r;

    n_begin();
    check(boot_phrase(N_ABANDON), "a wallet is created from the test phrase");
    for (i = 0; i < sizeof(BAD) / sizeof(*BAD); i++) {
        for (s = SCOPE_SHARED; s <= SCOPE_SITE; s++)
            for (r = ROOT_DIGIBYTE; r <= ROOT_STANDARD; r++)
                check(! n_sign(N_LOGIN, BAD[i].host, BAD[i].cb, s, r) && ! n_address(BAD[i].host, BAD[i].cb, s, r) &&
                          n_kind(BAD[i].host, BAD[i].cb, s, r) == 0 && ! n_pair_ok(BAD[i].host, BAD[i].cb),
                      "host %s with callback %s, %s + %s: not one request's, refused by all three", BAD[i].host, BAD[i].cb, SCOPE_NAME[s], ROOT_NAME[r]);
        release_all();
    }
    for (i = 0; i < sizeof(GOOD) / sizeof(*GOOD); i++) {
        char hb[BR_DIGIID_ANSWER_CAPACITY];
        jchar mu[64], cbu[128];
        size_t mn = ascii_units(N_REQUEST, mu, sizeof(mu) / sizeof(*mu)), cbn = ascii_units(GOOD[i].cb, cbu, sizeof(cbu) / sizeof(*cbu));
        const char *old = header_site(mu, mn, cbu, cbn, 0, hb);
        check(n_pair_ok(GOOD[i].host, GOOD[i].cb) && old && same(n_sign(N_REQUEST, GOOD[i].host, GOOD[i].cb, SCOPE_SHARED, ROOT_DIGIBYTE), old),
              "host %s with callback %s: one request's, signed with the callback's per-site identity", GOOD[i].host, GOOD[i].cb);
        release_all();
    }
}

/* OFF THE LIST UNDER STANDARD: BitID's published vector by its hash160 (BitID writes a Bitcoin address; the
 * natives write DigiByte's), and the independent model's values for other sites (the model's, never measured). */
static void native_off_list_standard(void)
{
    static const char *BITID = "inhale praise target steak garlic cricket paper better evil almost sadness crawl city banner amused fringe fox "
                               "insect roast aunt prefer hollow basic ladder";
    static const struct { const char *host, *cb; int root; const char *addr; } MODEL[] = {
        { "example.com", "https://example.com/callback", ROOT_STANDARD, "DGytfsSEXBrMTaMvptEbhvVotuU4HH3G2k" },
        { "id.digistamp.co", "https://id.digistamp.co/api/auth/digiid/callback", ROOT_STANDARD, "DSVWzkuZumhk7exaDm8Vu8jHhRAJysL5qY" },
        { "id.digistamp.co", "https://id.digistamp.co/api/auth/digiid/callback", ROOT_DIGIBYTE, "DSiRPSLW6SnbTqf5mVcg8gDMuiHsPdz8o9" },
    };
    uint8_t want[21], got[21];
    size_t i;
    int s;

    n_begin();
    check(BRBase58CheckDecode(want, sizeof(want), "1J34vj4wowwPYafbeibZGht3zy3qERoUM1") == 21, "BitID's published address decodes");
    check(boot_phrase(BITID), "a wallet is created from BitID's phrase");
    for (s = SCOPE_SHARED; s <= SCOPE_SITE; s++) {
        const char *addr = n_address("bitid.bitcoin.blue", "http://bitid.bitcoin.blue/callback", s, ROOT_STANDARD);
        const char *answer = n_sign("digiid://bitid.bitcoin.blue/callback?x=1", "bitid.bitcoin.blue", "http://bitid.bitcoin.blue/callback", s, ROOT_STANDARD);
        memset(got, 0, sizeof(got));
        check(addr && BRBase58CheckDecode(got, sizeof(got), addr) == 21 && memcmp(got + 1, want + 1, 20) == 0,
              "%s + STANDARD: BitID's callback gives BitID's published key (hash160 of 1J34vj4wowwPYafbeibZGht3zy3qERoUM1; %s)", SCOPE_NAME[s],
              addr ? addr : "NULL");
        check(n_signed_by(answer, addr), "and digiIdSign signs with that address");
        release_all();
    }
    check(boot_phrase(N_ABANDON), "a wallet is created from the test phrase");
    for (i = 0; i < sizeof(MODEL) / sizeof(*MODEL); i++) {
        for (s = SCOPE_SHARED; s <= SCOPE_SITE; s++) {
            const char *addr = n_address(MODEL[i].host, MODEL[i].cb, s, MODEL[i].root);
            const char *answer = n_sign(N_REQUEST, MODEL[i].host, MODEL[i].cb, s, MODEL[i].root);
            check(same(addr, MODEL[i].addr) && n_signed_by(answer, MODEL[i].addr), "%s, %s + %s: %s (the model's value, not measured)", MODEL[i].cb,
                  SCOPE_NAME[s], ROOT_NAME[MODEL[i].root], MODEL[i].addr);
            release_all();
        }
    }
}

/* REFUSALS. Null from both digiIdSign and digiIdAddress, and kind 0 where the request itself is refused: a property
 * of 0, 3 or -1 in either place; a null or empty host; a host off the list with no callback (null or empty); a
 * locked session; no wallet. digiIdIdentityKind and isDigiScopeHost answer with no wallet and while locked. */
static void native_refusals(void)
{
    static const int BAD[] = { 0, 3, -1, INT32_MIN, INT32_MAX };
    size_t i;
    int k;

    n_begin();
    /* No wallet yet: this process has created none. */
    check(! n_sign(N_LOGIN, "api.digiscope.me", NULL, SCOPE_SHARED, ROOT_DIGIBYTE) && ! n_address("api.digiscope.me", NULL, SCOPE_SHARED, ROOT_DIGIBYTE) &&
          ! n_sign(N_REQUEST, "example.com", N_REQUEST_CALLBACK, SCOPE_SITE, ROOT_STANDARD) &&
          ! n_address("example.com", N_REQUEST_CALLBACK, SCOPE_SITE, ROOT_STANDARD), "no wallet: sign and address refuse, shared and per-site");
    check(n_kind("api.digiscope.me", NULL, SCOPE_SHARED, ROOT_DIGIBYTE) == 1 && n_kind("example.com", N_REQUEST_CALLBACK, SCOPE_SITE, ROOT_DIGIBYTE) == 2 &&
          NativeBridge_isDigiScopeHost(env, NULL, jascii("digiscope.me")) == JNI_TRUE,
          "no wallet: digiIdIdentityKind and isDigiScopeHost still answer");
    release_all();

    check(boot_phrase(N_ABANDON), "a wallet is created from the test phrase");
    check(n_address("example.com", N_REQUEST_CALLBACK, SCOPE_SITE, ROOT_STANDARD) != NULL, "unlocked, the per-site request is answered");
    for (i = 0; i < sizeof(BAD) / sizeof(*BAD); i++) {
        for (k = 1; k <= 2; k++) {
            check(! n_sign(N_LOGIN, "api.digiscope.me", NULL, BAD[i], k) && ! n_address("api.digiscope.me", NULL, BAD[i], k) &&
                  ! n_sign(N_REQUEST, "example.com", N_REQUEST_CALLBACK, BAD[i], k) && ! n_address("example.com", N_REQUEST_CALLBACK, BAD[i], k) &&
                  n_kind("api.digiscope.me", NULL, BAD[i], k) == 0 && n_kind("example.com", N_REQUEST_CALLBACK, BAD[i], k) == 0,
                  "digiScopeIdentity %d (root %d): refused on and off the list, by all three", BAD[i], k);
            check(! n_sign(N_LOGIN, "api.digiscope.me", NULL, k, BAD[i]) && ! n_address("api.digiscope.me", NULL, k, BAD[i]) &&
                  ! n_sign(N_REQUEST, "example.com", N_REQUEST_CALLBACK, k, BAD[i]) && ! n_address("example.com", N_REQUEST_CALLBACK, k, BAD[i]) &&
                  n_kind("api.digiscope.me", NULL, k, BAD[i]) == 0 && n_kind("example.com", N_REQUEST_CALLBACK, k, BAD[i]) == 0,
                  "siteKeyRoot %d (digiScopeIdentity %d): refused on and off the list, by all three", BAD[i], k);
            release_all();
        }
    }
    for (k = 1; k <= 2; k++) {
        check(! n_sign(N_LOGIN, NULL, N_REQUEST_CALLBACK, k, k) && ! n_address(NULL, N_REQUEST_CALLBACK, k, k) && n_kind(NULL, N_REQUEST_CALLBACK, k, k) == 0 &&
              ! n_sign(N_LOGIN, "", N_REQUEST_CALLBACK, k, k) && ! n_address("", N_REQUEST_CALLBACK, k, k) && n_kind("", N_REQUEST_CALLBACK, k, k) == 0,
              "%s + %s: a null host and an empty host are refused", SCOPE_NAME[k], ROOT_NAME[k]);
        check(! n_sign(N_REQUEST, "example.com", NULL, k, k) && ! n_address("example.com", NULL, k, k) && n_kind("example.com", NULL, k, k) == 0 &&
              ! n_sign(N_REQUEST, "example.com", "", k, k) && ! n_address("example.com", "", k, k) && n_kind("example.com", "", k, k) == 0,
              "%s + %s: a host off the list with no callback (null or empty) is refused", SCOPE_NAME[k], ROOT_NAME[k]);
        release_all();
    }
    check(! answerText(NativeBridge_digiIdSign(env, NULL, NULL, jascii("example.com"), jascii(N_REQUEST_CALLBACK), SCOPE_SITE, ROOT_STANDARD)),
          "no message: refused");
    release_all();

    NativeBridge_lockSession(env, NULL);
    for (k = 1; k <= 2; k++) {
        check(! n_sign(N_REQUEST, "example.com", N_REQUEST_CALLBACK, SCOPE_SITE, k) && ! n_address("example.com", N_REQUEST_CALLBACK, SCOPE_SITE, k) &&
              ! n_sign(N_LOGIN, "api.digiscope.me", NULL, SCOPE_SITE, k) && ! n_address("api.digiscope.me", NULL, SCOPE_SITE, k),
              "locked, %s: the per-site identity is neither shown nor signed", ROOT_NAME[k]);
        check(! n_sign(N_LOGIN, "api.digiscope.me", NULL, SCOPE_SHARED, k) && ! n_address("api.digiscope.me", NULL, SCOPE_SHARED, k),
              "locked, %s: the shared identity is neither shown nor signed", ROOT_NAME[k]);
        release_all();
    }
    check(n_kind("api.digiscope.me", NULL, SCOPE_SHARED, ROOT_DIGIBYTE) == 1 && n_kind("example.com", N_REQUEST_CALLBACK, SCOPE_SITE, ROOT_DIGIBYTE) == 2 &&
          n_kind("example.com", NULL, SCOPE_SITE, ROOT_DIGIBYTE) == 0 && NativeBridge_isDigiScopeHost(env, NULL, jascii("api.digiscope.me")) == JNI_TRUE &&
          NativeBridge_isDigiScopeHost(env, NULL, jascii("example.com")) == JNI_FALSE,
          "locked: digiIdIdentityKind and isDigiScopeHost still answer");
    release_all();
}

/* isDigiScopeHost over digiid_core_kat_main.c's list cases, value for value (digiscope_list_*), and the kind each
 * DigiScope host is given under each property pair. */
static void native_digiscope_list(void)
{
    static const char *ON[] = { "digiscope.me", "api.digiscope.me" };
    static const char *OFF[] = {
        "hub.digiscope.me", "a.digiscope.me", "www.digiscope.me", "x.api.digiscope.me", "api.api.digiscope.me", ".digiscope.me", ".api.digiscope.me",
        "pi.digiscope.me", "evil.example.digiscope.me", "notdigiscope.me", "digiscope.me.other.example", "adigiscope.me", "api-digiscope.me",
        "digiscope.me.", "api.digiscope.me.", "example.com", "digiscope.me:443", "api.digiscope.me:8443", "digiscope.me/", " digiscope.me",
        "digiscope.me ", "digiscope.mee", "digiscope_me", "apidigiscope.me", "digiscope.com", "me", "localhost", "API.DigiScope.me", "DigiScope.ME",
        "DIGISCOPE.ME", "Digiscope.me", "digiscope.mE", "API.DIGISCOPE.ME", "api.Digiscope.me", "digiscope.m", "api.digiscop", "",
    };
    static const jchar NUL_INSIDE[] = { 'd', 'i', 'g', 'i', 0, 'c', 'o', 'p', 'e', '.', 'm', 'e' };
    static const jchar NUL_AFTER[] = { 'd', 'i', 'g', 'i', 's', 'c', 'o', 'p', 'e', '.', 'm', 'e', 0 };
    size_t i;
    int s, r;

    n_begin();
    for (i = 0; i < 2; i++) {
        check(NativeBridge_isDigiScopeHost(env, NULL, jascii(ON[i])) == JNI_TRUE, "\"%s\" is a DigiScope host", ON[i]);
        for (s = SCOPE_SHARED; s <= SCOPE_SITE; s++)
            for (r = ROOT_DIGIBYTE; r <= ROOT_STANDARD; r++)
                check(n_kind(ON[i], NULL, s, r) == s, "\"%s\", %s + %s, no callback: kind %d", ON[i], SCOPE_NAME[s], ROOT_NAME[r], s);
        release_all();
    }
    for (i = 0; i < sizeof(OFF) / sizeof(*OFF); i++) {
        char cb[128];
        snprintf(cb, sizeof(cb), "https://%s/api/digiid/callback", OFF[i]);
        check(NativeBridge_isDigiScopeHost(env, NULL, jascii(OFF[i])) == JNI_FALSE, "\"%s\" is not a DigiScope host", OFF[i]);
        if (OFF[i][0] != '\0')
            check(n_kind(OFF[i], cb, SCOPE_SHARED, ROOT_DIGIBYTE) == (n_pair_ok(OFF[i], cb) ? 2 : 0) &&
                      n_kind(OFF[i], NULL, SCOPE_SHARED, ROOT_DIGIBYTE) == 0,
                  "\"%s\": per-site with a callback naming it (refused where no parse gives this host its callback: upper case, a "
                  "slash), refused without one", OFF[i]);
        release_all();
    }
    check(NativeBridge_isDigiScopeHost(env, NULL, hostString(NUL_INSIDE, 12)) == JNI_FALSE &&
          NativeBridge_isDigiScopeHost(env, NULL, hostString(NUL_AFTER, 13)) == JNI_FALSE,
          "a host with U+0000 among its units, or after digiscope.me, is not one (GetStringUTFChars writes C0 80)");
    check(NativeBridge_isDigiScopeHost(env, NULL, NULL) == JNI_FALSE, "no host (null) is not one");
    release_all();
}

static const struct { const char *name; void (*run)(void); } NATIVE_CASES[] = {
    { "native_neutral", native_neutral },
    { "native_coinomi", native_coinomi },
    { "native_shown_is_signed", native_shown_is_signed },
    { "native_off_list_standard", native_off_list_standard },
    { "native_refusals", native_refusals },
    { "native_digiscope_list", native_digiscope_list },
    { "native_host_callback_mismatch", native_host_callback_mismatch },
};

static int natives(const char *which)
{
    size_t i;
    if (strcmp(which, "list") == 0) {
        for (i = 0; i < sizeof(NATIVE_CASES) / sizeof(*NATIVE_CASES); i++) printf("%s\n", NATIVE_CASES[i].name);
        return 0;
    }
    for (i = 0; i < sizeof(NATIVE_CASES) / sizeof(*NATIVE_CASES); i++) {
        if (strcmp(which, NATIVE_CASES[i].name) != 0) continue;
        NATIVE_CASES[i].run();
        release_all();
        free(g_work);
        printf("RESULT %s %s\n", which, g_fail != n_fail_before ? "fail" : "pass");
        return g_fail ? 1 : 0;
    }
    fprintf(stderr, "unknown case %s\n", which);
    return 2;
}

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    if (argc == 3 && strcmp(argv[1], "natives") == 0) return natives(argv[2]);
    if (argc != 2) { fprintf(stderr, "usage: %s sweep|print|natives <case|list>\n", argv[0]); return 2; }
    if (strcmp(argv[1], "print") == 0) print();
    else if (strcmp(argv[1], "sweep") == 0) sweep();
    else { fprintf(stderr, "unknown mode %s\n", argv[1]); return 2; }
    free(g_work);
    free(g_golden);
    printf("RESULT bridge %s\n", g_fail ? "fail" : "pass");
    return g_fail ? 1 : 0;
}
