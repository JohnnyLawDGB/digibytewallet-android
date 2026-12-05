/*
 * jni_wallet_sign.c
 *
 * JNI bridge for Bitcoin-style message signing (Digi-ID).
 * Derives the first external BIP32 key and signs messages using
 * compact recoverable signatures (BRKeyCompactSign).
 *
 * Returns "address|base64signature" so the caller gets the exact
 * address that corresponds to the signing key.
 */

#include "jni_bridge.h"
#include "signed_message.h"
#include <stdio.h>

/* ---- Base64 encoding ---- */

static const char b64_table[] =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static size_t base64_encode(char *out, size_t outLen,
                            const uint8_t *in, size_t inLen) {
    size_t needed = ((inLen + 2) / 3) * 4 + 1;
    if (!out || outLen < needed) return needed;

    size_t pos = 0;
    for (size_t i = 0; i < inLen; i += 3) {
        uint32_t n = ((uint32_t)in[i]) << 16;
        if (i + 1 < inLen) n |= ((uint32_t)in[i + 1]) << 8;
        if (i + 2 < inLen) n |= (uint32_t)in[i + 2];

        out[pos++] = b64_table[(n >> 18) & 0x3F];
        out[pos++] = b64_table[(n >> 12) & 0x3F];
        out[pos++] = (i + 1 < inLen) ? b64_table[(n >> 6) & 0x3F] : '=';
        out[pos++] = (i + 2 < inLen) ? b64_table[n & 0x3F] : '=';
    }
    out[pos] = '\0';
    return pos;
}

/* ---- The message's bytes, as the app sends them ----
 *
 * A message is signed over the bytes the app sends for it: the standard UTF-8 of the Java string,
 * which is what OkHttp and okio write. GetStringUTFChars gives JNI's modified UTF-8 instead, which
 * writes a character outside the Basic Multilingual Plane (an emoji) as two 3-byte halves and U+0000
 * as two bytes, so a signature over it would not be over the bytes sent. The bytes are read here from
 * the string's UTF-16 code units; a surrogate without its partner is written '?', as Java's and
 * okio's encoders write it. Returns a buffer the caller frees, holding *outLen bytes, or NULL.
 */
static uint8_t *message_utf8(JNIEnv *env, jstring message, size_t *outLen)
{
    jsize n = (*env)->GetStringLength(env, message);
    if (n < 0) return NULL;
    const jchar *units = (*env)->GetStringChars(env, message, NULL);
    if (!units) return NULL;
    /* A unit takes at most 3 bytes; a surrogate pair (two units) takes 4. */
    uint8_t *out = malloc((size_t)n * 3 + 1);
    if (!out) {
        (*env)->ReleaseStringChars(env, message, units);
        return NULL;
    }
    size_t len = 0;
    for (jsize i = 0; i < n; i++) {
        uint32_t c = units[i];
        if (c < 0x80) {
            out[len++] = (uint8_t)c;
        } else if (c < 0x800) {
            out[len++] = (uint8_t)(0xC0 | (c >> 6));
            out[len++] = (uint8_t)(0x80 | (c & 0x3F));
        } else if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && units[i + 1] >= 0xDC00 && units[i + 1] <= 0xDFFF) {
            uint32_t cp = 0x10000 + ((c - 0xD800) << 10) + ((uint32_t)units[i + 1] - 0xDC00);
            i++;
            out[len++] = (uint8_t)(0xF0 | (cp >> 18));
            out[len++] = (uint8_t)(0x80 | ((cp >> 12) & 0x3F));
            out[len++] = (uint8_t)(0x80 | ((cp >> 6) & 0x3F));
            out[len++] = (uint8_t)(0x80 | (cp & 0x3F));
        } else if (c >= 0xD800 && c <= 0xDFFF) {
            out[len++] = '?';
        } else {
            out[len++] = (uint8_t)(0xE0 | (c >> 12));
            out[len++] = (uint8_t)(0x80 | ((c >> 6) & 0x3F));
            out[len++] = (uint8_t)(0x80 | (c & 0x3F));
        }
    }
    (*env)->ReleaseStringChars(env, message, units);
    *outLen = len;
    return out;
}

#ifdef SIGN_MESSAGE_BYTES_UNFIXED
/* Comparison arm of identity_sign_bytes_kat only: the message read as JNI's modified UTF-8, as before. */
static const char *read_message(JNIEnv *env, jstring message, size_t *outLen)
{
    const char *chars = (*env)->GetStringUTFChars(env, message, NULL);
    if (chars) *outLen = strlen(chars);
    return chars;
}
static void release_message(JNIEnv *env, jstring message, const char *chars)
{
    (*env)->ReleaseStringUTFChars(env, message, chars);
}
#else
/* The message's bytes as sent (message_utf8); release with release_message. */
static const char *read_message(JNIEnv *env, jstring message, size_t *outLen)
{
    return (const char *)message_utf8(env, message, outLen);
}
static void release_message(JNIEnv *env, jstring message, const char *chars)
{
    (void)env; (void)message;
    free((void *)chars);
}
#endif

/* ---- Shared signing core ----
 *
 * Signs msgChars with an ALREADY-DERIVED key using the Bitcoin-style
 * "\x19DigiByte Signed Message:\n" scheme and returns "address|base64sig".
 * Cleans the key before returning in every path. Both signMessage (legacy
 * m/0\'/0/0 identity) and signIdentityMessage (per-site SLIP-0013 identity,
 * docs/specs/digiid-key-isolation.md) funnel through here so the two cannot
 * drift in message formatting.
 */
static jstring sign_with_key(JNIEnv *env, BRKey *key, const char *msgChars,
                             size_t msgLen, jint addressFormat, const char *tag) {
    key->compressed = 1;

    /* Get the address for this key */
    char addr[75];
    memset(addr, 0, sizeof(addr));
    if (addressFormat == 2) {
        BRKeySegwitAddress(key, addr, sizeof(addr), 0);
    } else {
        BRKeyAddress(key, addr, sizeof(addr));
    }

    if (addr[0] == '\0') {
        LOGW("%s: failed to derive address", tag);
        BRKeyClean(key);
        return NULL;
    }

    /*
     * Construct Bitcoin-style signed message (signed_message.h):
     *   payload = "\x19DigiByte Signed Message:\n" + compactSize(msgLen) + message
     *   hash = SHA256(SHA256(payload))
     * MSG-LEN: the length is a full compact size at every length.
     */
    size_t totalLen = 0;
    uint8_t *payload = signed_message_payload((const uint8_t *)msgChars, msgLen, &totalLen);
    if (!payload) {
        BRKeyClean(key);
        return NULL;
    }

    /* Double SHA256 */
    UInt256 md;
    BRSHA256_2(&md, payload, totalLen);
    free(payload);

    /* Compact recoverable signature (65 bytes: 1 recovery + 32 r + 32 s) */
    uint8_t compactSig[65];
    size_t sigLen = BRKeyCompactSign(key, compactSig, sizeof(compactSig), md);
    BRKeyClean(key);

    if (sigLen == 0) {
        LOGE("%s: BRKeyCompactSign failed", tag);
        return NULL;
    }

    /* Base64 encode the 65-byte signature */
    char sigB64[92]; /* ceil(65/3)*4 + 1 = 89 */
    base64_encode(sigB64, sizeof(sigB64), compactSig, sigLen);

    /* Return "address|base64signature" */
    char result[256];
    snprintf(result, sizeof(result), "%s|%s", addr, sigB64);

    LOGD("%s: signed successfully (sigLen=%zu)", tag, sigLen);
    return (*env)->NewStringUTF(env, result);
}

/* ---- signMessage JNI (legacy shared identity, m/0'/0/0) ---- */

jstring JNICALL
NativeBridge_signMessage(JNIEnv *env, jobject thiz,
                                                       jstring message, jint addressFormat) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    if (!g_wallet) {
        LOGW("signMessage: wallet not initialized");
        return NULL;
    }
    if (!seed_is_valid()) {
        LOGW("signMessage: session locked — no seed available");
        return NULL;
    }
    if (!message) {
        LOGW("signMessage: message is null");
        return NULL;
    }

    size_t msgLen = 0;
    const char *msgChars = read_message(env, message, &msgLen);
    if (!msgChars) return NULL;

    /* Derive BIP32 key: external chain (0), index 0 — first receive address.
     * This gives a deterministic address for Digi-ID across sessions. */
    BRKey key;
    memset(&key, 0, sizeof(key));
    if (!seed_derive_key(&key, 0, 0)) {
        LOGW("signMessage: failed to derive key — session locked");
        release_message(env, message, msgChars);
        return NULL;
    }

    jstring out = sign_with_key(env, &key, msgChars, msgLen, addressFormat, "signMessage");
    release_message(env, message, msgChars);
    return out;
}

/* ---- signIdentityMessage JNI (per-site SLIP-0013 identity, m/13'/A'/B'/C'/D') ----
 *
 * siteUri must be the site's canonical callback URL (scheme://host/path, no
 * query) so the per-login nonce never perturbs the identity. Address format is
 * fixed to legacy P2PKH — the format the Digi-ID ecosystem verifies against.
 */
jstring JNICALL
NativeBridge_signIdentityMessage(JNIEnv *env, jobject thiz,
                                                              jstring message, jstring siteUri,
                                                              jint index) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    if (!g_wallet) {
        LOGW("signIdentityMessage: wallet not initialized");
        return NULL;
    }
    if (!seed_is_valid()) {
        LOGW("signIdentityMessage: session locked — no seed available");
        return NULL;
    }
    if (!message || !siteUri || index < 0) {
        LOGW("signIdentityMessage: bad arguments");
        return NULL;
    }

    const char *uriChars = (*env)->GetStringUTFChars(env, siteUri, NULL);
    if (!uriChars) return NULL;

    BRKey key;
    memset(&key, 0, sizeof(key));
    int derived = seed_derive_identity_key(&key, uriChars, (uint32_t)index);
    (*env)->ReleaseStringUTFChars(env, siteUri, uriChars);
    if (!derived) {
        LOGW("signIdentityMessage: identity derivation failed");
        return NULL;
    }

    size_t msgLen = 0;
    const char *msgChars = read_message(env, message, &msgLen);
    if (!msgChars) {
        BRKeyClean(&key);
        return NULL;
    }

    jstring out = sign_with_key(env, &key, msgChars, msgLen, /*addressFormat=*/0,
                                "signIdentityMessage");
    release_message(env, message, msgChars);
    return out;
}

/* ---- identityAddress JNI (4.1.2 row 16) ----
 *
 * The P2PKH address a Digi-ID login would sign with, without signing anything: the per-site
 * SLIP-0013 identity for siteUri, or the shared m/0'/0/0 identity when siteUri is null.
 * Same derivation and address format as signIdentityMessage / signMessage(…, 0).
 *
 * No Kotlin code has called it since Android adopted Q4 A (2026-11-17). Its only caller was the
 * identity card on the Digi-ID confirm screen, where a restored wallet picked between the two
 * identities, and that card is gone. It stays, with its digiid_core_kat cases, until the core
 * lane decides (docs/handoffs/2026-11-17-android-q4a.md).
 */
jstring JNICALL
NativeBridge_identityAddress(JNIEnv *env, jobject thiz, jstring siteUri, jint index) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    if (!g_wallet || !seed_is_valid() || index < 0) {
        LOGW("identityAddress: wallet not ready or bad arguments");
        return NULL;
    }

    BRKey key;
    memset(&key, 0, sizeof(key));
    int derived;
    if (siteUri) {
        const char *uriChars = (*env)->GetStringUTFChars(env, siteUri, NULL);
        if (!uriChars) return NULL;
        derived = seed_derive_identity_key(&key, uriChars, (uint32_t)index);
        (*env)->ReleaseStringUTFChars(env, siteUri, uriChars);
    } else {
        derived = index == 0 && seed_derive_key(&key, 0, 0);
    }
    if (!derived) {
        BRKeyClean(&key);
        LOGW("identityAddress: derivation failed");
        return NULL;
    }

    key.compressed = 1;
    char addr[75];
    memset(addr, 0, sizeof(addr));
    BRKeyAddress(&key, addr, sizeof(addr));
    BRKeyClean(&key);
    if (addr[0] == '\0') return NULL;
    return (*env)->NewStringUTF(env, addr);
}

/* ---- The choice-driven Digi-ID natives (Coinomi design step 2, task A2) ----
 *
 * One call per question, and the C side makes the choice: each takes the request's PARSED host, its
 * callback URL (null for DigiScope with no request, as the Hub's own login), and the signing wallet's two
 * properties, digiScopeIdentity (BR_DIGIID_SCOPE_*: 1 SHARED, 2 SITE) and siteKeyRoot (BR_DIGIID_ROOT_*: 1
 * DIGIBYTE, 2 STANDARD). Each asks BRDigiIdChooseIdentity once (THE CHOICE, the one copy of the DigiScope
 * list) and acts on its answer, so the app cannot sign with a key the choice did not name, and the address
 * a screen shows (digiIdAddress) is derived exactly as the signature (digiIdSign) is:
 *   SHARED  today's shared path, unchanged (question 11): seed_derive_key(0, 0), sign_with_key, P2PKH;
 *   SITE    the per-site identity of choice.uri under choice.root, through BRDigiId.h
 *           (seed_digiid_sign_site / seed_digiid_site_address), account index 0, P2PKH.
 * For SHARED + DIGIBYTE (every wallet before step 3) the answers are byte for byte today's signMessage(…, 0)
 * on a DigiScope host and signIdentityMessage(…, callback, 0) / identityAddress(callback, 0) elsewhere
 * (digiid_core_kat, NATIVES leg). The host and callback are read with GetStringUTFChars, as
 * signIdentityMessage reads its URI, so the URI bytes hashed are unchanged; the message with message_utf8.
 * Refused (null, or kind 0): no wallet; a locked session (sign and address only); a property but 1 or 2; a
 * null or empty host; a host off the list with no callback; a callback that does not name `host`
 * (digiid_callback_names_host), so a DigiScope host cannot be paired with another site's callback. digiIdIdentityKind and isDigiScopeHost need no
 * seed and no wallet, and answer while locked.
 * The three natives above stay until task A3 moves every caller here and removes them. */

typedef struct {
    const char *host;          /* GetStringUTFChars, or NULL */
    const char *uri;           /* GetStringUTFChars, or NULL */
    BRDigiIdChoice choice;     /* choice.uri may point into uri: release only after it is used */
} DigiIdAsked;

static void digiid_release(JNIEnv *env, jstring host, jstring callbackUri, DigiIdAsked *a) {
    if (a->host) (*env)->ReleaseStringUTFChars(env, host, a->host);
    if (a->uri) (*env)->ReleaseStringUTFChars(env, callbackUri, a->uri);
    a->host = NULL;
    a->uri = NULL;
    memset(&a->choice, 0, sizeof(a->choice));
}

static char digiid_lower(char c) { return (c >= 'A' && c <= 'Z') ? (char)(c - 'A' + 'a') : c; }

/* 1 when callback[0, cbLen) is "https://" or "http://" and then an authority (its bytes up to the first '/' or
 * the end) that is, ignoring ASCII letter case, exactly host[0, hostLen) or host, ':' and one or more digits.
 * DigiIdRequest.parse builds every callback so (scheme://authority/path, the authority accepted only when it
 * is the parsed host or host:port up to letter case), and its domain is that host: a real request always
 * passes. A pair that fails is a caller mixing two requests, and is refused, never signed. */
static int digiid_callback_names_host(const char *cb, size_t cbLen, const char *host, size_t hostLen) {
    size_t p, end, i;
    if (cbLen >= 8 && memcmp(cb, "https://", 8) == 0) p = 8;
    else if (cbLen >= 7 && memcmp(cb, "http://", 7) == 0) p = 7;
    else return 0;
    for (end = p; end < cbLen && cb[end] != '/'; end++) {}
    if (hostLen == 0 || end - p < hostLen) return 0;
    for (i = 0; i < hostLen; i++) if (digiid_lower(cb[p + i]) != host[i]) return 0;
    if (end - p == hostLen) return 1;
    if (cb[p + hostLen] != ':' || end - p == hostLen + 1) return 0;
    for (i = p + hostLen + 1; i < end; i++) if (cb[i] < '0' || cb[i] > '9') return 0;
    return 1;
}

/* Reads the request and asks THE CHOICE once. 1 with a->choice the identity to sign with; 0 refused
 * (a->choice all zero). The caller calls digiid_release either way. */
static int digiid_choose(JNIEnv *env, jstring host, jstring callbackUri, jint digiScopeIdentity,
                         jint siteKeyRoot, DigiIdAsked *a) {
    memset(a, 0, sizeof(*a));
    if (!host) return 0;
    a->host = (*env)->GetStringUTFChars(env, host, NULL);
    if (!a->host) return 0;
    if (callbackUri) {
        a->uri = (*env)->GetStringUTFChars(env, callbackUri, NULL);
        if (!a->uri) return 0;
    }
    size_t hostLen = strlen(a->host), uriLen = a->uri ? strlen(a->uri) : 0;
#if !(DIGIID_BRIDGE_UNFIXED & DIGIID_BRIDGE_RED_HOST_UNCHECKED)
    if (uriLen > 0 && !digiid_callback_names_host(a->uri, uriLen, a->host, hostLen)) return 0;
#endif
#if (DIGIID_BRIDGE_UNFIXED & DIGIID_BRIDGE_RED_PROPERTIES_SWAPPED)
    BRDigiIdStatus status = BRDigiIdChooseIdentity(&a->choice, a->host, hostLen, a->uri, uriLen,
                                                   (BRDigiIdScopeIdentity)siteKeyRoot, (BRDigiIdRoot)digiScopeIdentity);
#else
    BRDigiIdStatus status = BRDigiIdChooseIdentity(&a->choice, a->host, hostLen, a->uri, uriLen,
                                                   (BRDigiIdScopeIdentity)digiScopeIdentity, (BRDigiIdRoot)siteKeyRoot);
#endif
    if (status != BR_DIGIID_OK) {
        memset(&a->choice, 0, sizeof(a->choice));
        return 0;
    }
#if (DIGIID_BRIDGE_UNFIXED & DIGIID_BRIDGE_RED_SITE_TAKES_SHARED)
    if (a->choice.kind == BR_DIGIID_IDENTITY_SITE && BRDigiIdIsDigiScopeHost(a->host, hostLen)) {
        a->choice.kind = BR_DIGIID_IDENTITY_SHARED;
        a->choice.uri = NULL;
        a->choice.uriLen = 0;
        a->choice.root = BR_DIGIID_ROOT_NONE;
    }
#endif
    return a->choice.kind == BR_DIGIID_IDENTITY_SHARED || a->choice.kind == BR_DIGIID_IDENTITY_SITE;
}

/* g_wallet present and, for the per-site path, the seed resident. Called under WALLET_READ_GUARD. */
static int digiid_wallet_ready(const char *tag) {
    if (!g_wallet) {
        LOGW("%s: wallet not initialized", tag);
        return 0;
    }
#if !(DIGIID_BRIDGE_UNFIXED & DIGIID_BRIDGE_RED_LOCKED_DERIVES)
    if (!seed_is_valid()) {
        LOGW("%s: session locked — no seed available", tag);
        return 0;
    }
#endif
    return 1;
}

jstring JNICALL
NativeBridge_digiIdSign(JNIEnv *env, jobject thiz, jstring message, jstring host, jstring callbackUri,
                        jint digiScopeIdentity, jint siteKeyRoot) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    if (!digiid_wallet_ready("digiIdSign")) return NULL;
    if (!message) {
        LOGW("digiIdSign: message is null");
        return NULL;
    }

    DigiIdAsked a;
    if (!digiid_choose(env, host, callbackUri, digiScopeIdentity, siteKeyRoot, &a)) {
        LOGW("digiIdSign: no identity chosen (bad host, callback or wallet property)");
        digiid_release(env, host, callbackUri, &a);
        return NULL;
    }

    size_t msgLen = 0;
    const char *msgChars = read_message(env, message, &msgLen);
    if (!msgChars) {
        digiid_release(env, host, callbackUri, &a);
        return NULL;
    }

    jstring out = NULL;
    if (a.choice.kind == BR_DIGIID_IDENTITY_SHARED) {
        BRKey key;
        memset(&key, 0, sizeof(key));
        if (seed_derive_key(&key, 0, 0)) {
            out = sign_with_key(env, &key, msgChars, msgLen, /*addressFormat=*/0, "digiIdSign");   /* wipes key */
        } else {
            BRKeyClean(&key);
            LOGW("digiIdSign: failed to derive key — session locked");
        }
    } else {
#if (DIGIID_BRIDGE_UNFIXED & DIGIID_BRIDGE_RED_SIGN_ROOT_DIGIBYTE)
        BRDigiIdRoot root = BR_DIGIID_ROOT_DIGIBYTE;
#else
        BRDigiIdRoot root = a.choice.root;
#endif
#if (DIGIID_BRIDGE_UNFIXED & DIGIID_BRIDGE_RED_SIGNS_REQUEST_URI)
        const char *siteUri = a.uri;
        size_t siteUriLen = a.uri ? strlen(a.uri) : 0;
#else
        const char *siteUri = a.choice.uri;   /* the URI THE CHOICE named: DigiScope's login URL on a DigiScope host */
        size_t siteUriLen = a.choice.uriLen;
#endif
        char answer[BR_DIGIID_ANSWER_CAPACITY];
        if (seed_digiid_sign_site(answer, sizeof(answer), root, (const uint8_t *)msgChars, msgLen,
                                  siteUri, siteUriLen)) {
            out = (*env)->NewStringUTF(env, answer);
        } else {
            LOGW("digiIdSign: per-site signing refused");
        }
        secure_zero(answer, sizeof(answer));
    }

    release_message(env, message, msgChars);
    digiid_release(env, host, callbackUri, &a);
    return out;
}

jstring JNICALL
NativeBridge_digiIdAddress(JNIEnv *env, jobject thiz, jstring host, jstring callbackUri,
                           jint digiScopeIdentity, jint siteKeyRoot) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    if (!digiid_wallet_ready("digiIdAddress")) return NULL;

    DigiIdAsked a;
    if (!digiid_choose(env, host, callbackUri, digiScopeIdentity, siteKeyRoot, &a)) {
        LOGW("digiIdAddress: no identity chosen (bad host, callback or wallet property)");
        digiid_release(env, host, callbackUri, &a);
        return NULL;
    }

    char addr[BR_DIGIID_ADDRESS_CAPACITY];
    memset(addr, 0, sizeof(addr));
    int ok = 0;
    if (a.choice.kind == BR_DIGIID_IDENTITY_SHARED) {
        /* today's shared path, as identityAddress(null, 0) */
        BRKey key;
        memset(&key, 0, sizeof(key));
        if (seed_derive_key(&key, 0, 0)) {
            key.compressed = 1;
            BRKeyAddress(&key, addr, sizeof(addr));
            ok = addr[0] != '\0';
        }
        BRKeyClean(&key);
    } else {
#if (DIGIID_BRIDGE_UNFIXED & DIGIID_BRIDGE_RED_ADDRESS_ROOT_DIGIBYTE)
        BRDigiIdRoot root = BR_DIGIID_ROOT_DIGIBYTE;
#else
        BRDigiIdRoot root = a.choice.root;
#endif
        ok = seed_digiid_site_address(addr, sizeof(addr), root, a.choice.uri, a.choice.uriLen);
    }
    digiid_release(env, host, callbackUri, &a);

    if (!ok) {
        LOGW("digiIdAddress: derivation failed");
        return NULL;
    }
    return (*env)->NewStringUTF(env, addr);
}

/* 0 refused, 1 shared, 2 per-site (BR_DIGIID_IDENTITY_*): which identity digiIdSign would sign with.
 * Derives nothing, needs no seed and no wallet. */
jint JNICALL
NativeBridge_digiIdIdentityKind(JNIEnv *env, jobject thiz, jstring host, jstring callbackUri,
                                jint digiScopeIdentity, jint siteKeyRoot) {
    (void)thiz;
    DigiIdAsked a;
    jint kind = 0;
    if (digiid_choose(env, host, callbackUri, digiScopeIdentity, siteKeyRoot, &a)) kind = (jint)a.choice.kind;
    digiid_release(env, host, callbackUri, &a);
    return kind;
}

/* THE DIGISCOPE LIST (BRDigiIdIsDigiScopeHost) for a request's parsed host. Needs no seed and no wallet. */
jboolean JNICALL
NativeBridge_isDigiScopeHost(JNIEnv *env, jobject thiz, jstring host) {
    (void)thiz;
    if (!host) return JNI_FALSE;
    const char *chars = (*env)->GetStringUTFChars(env, host, NULL);
    if (!chars) return JNI_FALSE;
    int on = BRDigiIdIsDigiScopeHost(chars, strlen(chars));
    (*env)->ReleaseStringUTFChars(env, host, chars);
    return on ? JNI_TRUE : JNI_FALSE;
}
