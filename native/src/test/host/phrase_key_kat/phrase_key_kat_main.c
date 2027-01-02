// Host KAT: the Komodo Wallet (AtomicDEX) phrase key (KOMODO-PHRASE): core BRPhraseKey.h and BRRecoveryDerive.h,
// and the bridge's own jni_derive.c over derivation_profiles_kat's host JNI.
//
// argv[1] is the core's vectors/phrase-key/independent.txt: keys and addresses derived without the core, and tied
// to the private key, public key and addresses Komodo's own tests state for the same phrases.
//
// Cases (RESULT <case> pass|fail):
//   key           the private key of every vector phrase
//   public_key    its public key
//   addr_d        its D... address, from the core and from the bridge
//   addr_dgb1     its dgb1q... address, by the profile's second encoding, from both
//   exact_string  a capital, a double space or a trailing space is another key: nothing is normalised here
//   refusals      NULL, empty, 512 bytes, a NUL byte; a path, a wrong encoding, a wrong length, no phrase key
//   secret        96 bytes without a passphrase (the seed first), 64 with one; core = bridge
//   seed_paths    every BIP32 derivation gives the same answer for the 96-byte secret as for its seed
//   no_wif        derivePrivateKeyWIF refuses the phrase key
//   caller_bytes  the bridge leaves the caller's secret as it was
//   dd_fee_keys   a DigiDollar fee input found under the phrase key gets that key, in the bridge's and the core's list
//   sign_*        the bridge signs P2PKH, P2WPKH, both together, and an asset-style transfer; the core's own sweep
//                 signer gives the same bytes. The transactions are printed for verify_sweep.py.
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "jni.h"
#include "BRRecoveryDerive.h"
#include "BRLegacySweep.h"
#include "BRDigiDollarFeeKeys.h"
#include "digidollar_fee_keys.h"
#include "wallet_spend_gate.h"

jbyteArray JNICALL NativeBridge_mnemonicToSeed(JNIEnv *, jobject, jbyteArray, jbyteArray);
jbyteArray JNICALL NativeBridge_recoverySecretFromPhrase(JNIEnv *, jobject, jbyteArray, jbyteArray);
jobjectArray JNICALL NativeBridge_deriveAddresses(JNIEnv *, jobject, jbyteArray, jstring, jintArray, jint, jint, jint);
jobjectArray JNICALL NativeBridge_deriveDigiDollarAddresses(JNIEnv *, jobject, jbyteArray, jint, jint);
jstring JNICALL NativeBridge_derivePrivateKeyWIF(JNIEnv *, jobject, jbyteArray, jstring, jintArray);
jstring JNICALL NativeBridge_buildAndSignLegacySweep(JNIEnv *, jobject, jbyteArray, jstring, jintArray, jobjectArray,
                                                     jintArray, jlongArray, jintArray, jintArray, jobjectArray, jstring, jlong);
jstring JNICALL NativeBridge_buildAndSignForeignAssetTransfer(JNIEnv *, jobject, jbyteArray, jstring, jintArray, jobjectArray,
                                                              jintArray, jlongArray, jintArray, jintArray, jobjectArray,
                                                              jobjectArray, jlongArray, jobjectArray, jlong);
int wallet_signed_spend_gate(BRTransaction *tx, const char *who) { (void)tx; (void)who; return 1; }
int __android_log_print(int prio, const char *tag, const char *fmt, ...) { (void)prio; (void)tag; (void)fmt; return 0; }

#include "host_env.h"

static int g_caseFail = 0, g_anyFail = 0;
static void failf(const char *c, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
static void failf(const char *c, const char *fmt, ...)
{
    va_list ap;

    if (g_caseFail++ < 5) {
        printf("FAIL: %s: ", c);
        va_start(ap, fmt); vprintf(fmt, ap); va_end(ap);
        printf("\n");
    }
}
static void begin(void) { g_caseFail = 0; }
static void end(const char *c)
{
    printf("RESULT %s %s\n", c, g_caseFail ? "fail" : "pass");
    if (g_caseFail) g_anyFail = 1;
    arena_free();
}

typedef struct { char key[65], pub[67], d[64], b[64], phrase[300]; } Vector;
static Vector g_v[16];
static size_t g_vn = 0;

static void tohex(const void *p, size_t n, char *out)
{
    out[0] = 0;
    for (size_t i = 0; i < n; i++) sprintf(out + 2 * i, "%02x", ((const uint8_t *)p)[i]);
}
static HObj *hobjs(HObj **v, size_t n) { HObj *o = hnew(H_OBJS, (jsize)n, sizeof(jobject)); memcpy(o->data, v, n * sizeof(jobject)); return o; }
static HObj *hlongs(const int64_t *v, size_t n) { HObj *o = hnew(H_INTS, (jsize)n, sizeof(jlong)); memcpy(o->data, v, n * sizeof(jlong)); return o; }

static const char *slot(jobjectArray a, size_t i)
{
    HObj *o = (HObj *)a;
    if (! o || (jsize)i >= o->len) return NULL;
    HObj *s = (HObj *)((jobject *)o->data)[i];
    return s ? (const char *)s->data : NULL;
}

static const uint32_t ZERO2[2] = { 0, 0 };
static const char *const M12 = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";

static void case_vectors(void)
{
    const BRDerivationProfile *p = BRPhraseKeyProfile();
    char hex[140], out[2 * BR_RECOVERY_ADDRESS_SLOT];
    uint8_t secret[BR_RECOVERY_SECRET_LEN];
    BRKey k;

    begin();
    for (size_t i = 0; i < g_vn; i++) {
        uint8_t key[32];
        if (! BRPhraseKeyFromPhrase(key, g_v[i].phrase, strlen(g_v[i].phrase))) { failf("key", "%zu refused", i); continue; }
        tohex(key, 32, hex);
        if (strcmp(hex, g_v[i].key)) failf("key", "%s: %s, expected %s", g_v[i].phrase, hex, g_v[i].key);
    }
    end("key");

    begin();
    for (size_t i = 0; i < g_vn; i++) {
        uint8_t pub[65];
        size_t n;
        BRRecoverySecretFromPhrase(secret, g_v[i].phrase, strlen(g_v[i].phrase), NULL, 0);
        if (! BRRecoveryInputKey(&k, secret, 96, BR_DERIVATION_HMAC_PHRASE, ZERO2, 2)) { failf("public_key", "%zu refused", i); continue; }
        n = BRKeyPubKey(&k, pub, sizeof(pub));
        tohex(pub, n, hex);
        if (strcmp(hex, g_v[i].pub)) failf("public_key", "%s: %s, expected %s", g_v[i].phrase, hex, g_v[i].pub);
        BRKeyClean(&k);
    }
    end("public_key");

    for (size_t f = 0; f < 2; f++) {
        const char *c = f ? "addr_dgb1" : "addr_d";
        begin();
        if (p->formatCount != 2 || p->pathLen != 0 || p->gapExternal != 1 || p->gapInternal != 0 || p->isNative)
            failf(c, "the profile is not one key, two encodings, not native");
        for (size_t i = 0; i < g_vn; i++) {
            const char *want = f ? g_v[i].b : g_v[i].d, *got;
            BRRecoverySecretFromPhrase(secret, g_v[i].phrase, strlen(g_v[i].phrase), NULL, 0);
            out[0] = 0;
            if (! BRRecoveryDeriveAddresses(out, 2, secret, 96, p->hmacKey, p->path, p->pathLen, 1, 1, p->formats[f]) ||
                strcmp(out, want) || out[BR_RECOVERY_ADDRESS_SLOT])
                failf(c, "core: %s, expected %s", out, want);
            got = slot(NativeBridge_deriveAddresses(ENV, NULL, hbytes(secret, 96), hstr(p->hmacKey), hints(ZERO2, 0), 1, 0, p->formats[f]), 0);
            if (! got || strcmp(got, want)) failf(c, "bridge: %s, expected %s", got ? got : "(none)", want);
        }
        end(c);
    }
}

static void case_exact_string(void)
{
    uint8_t a[32], b[32];
    const char *other[] = {
        "Abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
        "abandon  abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about ",
    };
    begin();
    BRPhraseKeyFromPhrase(a, M12, strlen(M12));
    for (size_t i = 0; i < 3; i++) {
        if (! BRPhraseKeyFromPhrase(b, other[i], strlen(other[i]))) failf("exact_string", "%zu refused", i);
        if (! memcmp(a, b, 32)) failf("exact_string", "%zu is the same key", i);
    }
    end("exact_string");
}

static void case_refusals(void)
{
    const char *c = "refusals";
    static char longPhrase[600];
    uint8_t key[32], zero[96] = { 0 }, secret[96];
    char out[4 * BR_RECOVERY_ADDRESS_SLOT];
    const uint32_t hard[1] = { 1 | BIP32_HARD }, at1[2] = { 0, 1 }, chain1[2] = { 1, 0 }, three[3] = { 0, 0, 0 };
    BRKey k;

    begin();
    memset(longPhrase, 'a', sizeof(longPhrase));
    memset(key, 7, 32);
    if (BRPhraseKeyFromPhrase(key, NULL, 5) || memcmp(key, zero, 32)) failf(c, "NULL phrase");
    memset(key, 7, 32);
    if (BRPhraseKeyFromPhrase(key, "", 0) || memcmp(key, zero, 32)) failf(c, "empty phrase");
    memset(key, 7, 32);
    if (BRPhraseKeyFromPhrase(key, longPhrase, 512) || memcmp(key, zero, 32)) failf(c, "512 bytes");
    if (! BRPhraseKeyFromPhrase(key, longPhrase, 511)) failf(c, "511 bytes refused");
    memset(key, 7, 32);
    if (BRPhraseKeyFromPhrase(key, "ab\0cd", 5) || memcmp(key, zero, 32)) failf(c, "a NUL byte");
    memset(secret, 7, 96);
    if (BRRecoverySecretFromPhrase(secret, "ab\0cd", 5, NULL, 0) || memcmp(secret, zero, 96)) failf(c, "secret with a NUL byte");
    if (NativeBridge_recoverySecretFromPhrase(ENV, NULL, hbytes("ab\0cd", 5), NULL)) failf(c, "bridge: a NUL byte");
    if (NativeBridge_recoverySecretFromPhrase(ENV, NULL, hbytes(longPhrase, 512), NULL)) failf(c, "bridge: 512 bytes");
    if (NativeBridge_recoverySecretFromPhrase(ENV, NULL, hbytes(M12, strlen(M12)), hbytes("a\0b", 3))) failf(c, "bridge: a passphrase with a NUL");

    BRRecoverySecretFromPhrase(secret, M12, strlen(M12), NULL, 0);
#define REFUSED(why, len, path, pathLen, fmt) do { \
        if (BRRecoveryDeriveAddresses(out, 4, secret, (len), BR_DERIVATION_HMAC_PHRASE, (path), (pathLen), 1, 0, (fmt))) failf(c, "core derived: %s", why); \
        if (NativeBridge_deriveAddresses(ENV, NULL, hbytes(secret, (len)), hstr(BR_DERIVATION_HMAC_PHRASE), hints((path), (pathLen)), 1, 0, (fmt))) failf(c, "bridge derived: %s", why); \
    } while (0)
    REFUSED("no phrase key", 64, ZERO2, 0, 0);
    REFUSED("a path", 96, hard, 1, 0);
    REFUSED("P2SH-P2WPKH", 96, ZERO2, 0, 2);
    REFUSED("P2TR", 96, ZERO2, 0, 3);
    if (NativeBridge_deriveAddresses(ENV, NULL, hbytes(secret, 95), hstr("Bitcoin seed"), hints(hard, 1), 1, 0, 0)) failf(c, "95 bytes");
    if (BRRecoveryDeriveAddresses(out, 4, secret, 65, "Bitcoin seed", hard, 1, 1, 0, 0)) failf(c, "core took 65 bytes");
    if (BRRecoveryInputKey(&k, secret, 64, BR_DERIVATION_HMAC_PHRASE, ZERO2, 2)) failf(c, "a key without one in the secret");
    if (BRRecoveryInputKey(&k, secret, 96, BR_DERIVATION_HMAC_PHRASE, at1, 2)) failf(c, "index 1");
    if (BRRecoveryInputKey(&k, secret, 96, BR_DERIVATION_HMAC_PHRASE, chain1, 2)) failf(c, "chain 1");
    if (BRRecoveryInputKey(&k, secret, 96, BR_DERIVATION_HMAC_PHRASE, three, 3)) failf(c, "a longer path");
    end(c);
}

static void case_secret(void)
{
    uint8_t secret[96], seed[64], key[32];
    HObj *b;

    begin();
    BRRecoveryMnemonicToSeed(seed, M12, strlen(M12), NULL, 0);
    BRPhraseKeyFromPhrase(key, M12, strlen(M12));
    if (BRRecoverySecretFromPhrase(secret, M12, strlen(M12), NULL, 0) != 96 || memcmp(secret, seed, 64) || memcmp(secret + 64, key, 32))
        failf("secret", "without a passphrase it is not the seed and the key");
    b = NativeBridge_recoverySecretFromPhrase(ENV, NULL, hbytes(M12, strlen(M12)), NULL);
    if (! b || b->len != 96 || memcmp(b->data, secret, 96)) failf("secret", "bridge differs without a passphrase");
    b = NativeBridge_recoverySecretFromPhrase(ENV, NULL, hbytes(M12, strlen(M12)), hbytes("", 0));
    if (! b || b->len != 96 || memcmp(b->data, secret, 96)) failf("secret", "an empty passphrase is not none");
    BRRecoveryMnemonicToSeed(seed, M12, strlen(M12), "TREZOR", 6);
    if (BRRecoverySecretFromPhrase(secret, M12, strlen(M12), "TREZOR", 6) != 64 || memcmp(secret, seed, 64)) failf("secret", "with a passphrase it is not the seed alone");
    for (size_t i = 64; i < 96; i++) if (secret[i]) failf("secret", "key bytes with a passphrase");
    b = NativeBridge_recoverySecretFromPhrase(ENV, NULL, hbytes(M12, strlen(M12)), hbytes("TREZOR", 6));
    if (! b || b->len != 64 || memcmp(b->data, seed, 64)) failf("secret", "bridge differs with a passphrase");
    end("secret");

    begin();
    BRRecoverySecretFromPhrase(secret, M12, strlen(M12), NULL, 0);
    size_t count;
    const BRDerivationProfile *t = BRDerivationProfiles(&count);
    for (size_t i = 0; i < count; i++) {
        char a[10 * BR_RECOVERY_ADDRESS_SLOT], c[10 * BR_RECOVERY_ADDRESS_SLOT];
        BRKey k1, k2;
        uint32_t path[8] = { 0 };

        if (strcmp(t[i].hmacKey, BR_DERIVATION_HMAC_PHRASE) == 0) failf("seed_paths", "the table holds the phrase key");
        if (! BRRecoveryDeriveAddresses(a, 10, secret, 64, t[i].hmacKey, t[i].path, t[i].pathLen, 5, 5, t[i].formats[0]) ||
            ! BRRecoveryDeriveAddresses(c, 10, secret, 96, t[i].hmacKey, t[i].path, t[i].pathLen, 5, 5, t[i].formats[0])) failf("seed_paths", "core refused %zu", i);
        jobjectArray x = NativeBridge_deriveAddresses(ENV, NULL, hbytes(secret, 96), hstr(t[i].hmacKey), hints(t[i].path, t[i].pathLen), 5, 5, t[i].formats[0]);
        for (size_t s = 0; s < 10; s++) {
            const char *w = a + s * BR_RECOVERY_ADDRESS_SLOT, *b2 = slot(x, s);
            if (! w[0] || strcmp(w, c + s * BR_RECOVERY_ADDRESS_SLOT) || ! b2 || strcmp(w, b2)) failf("seed_paths", "profile %zu slot %zu differs", i, s);
        }
        memcpy(path, t[i].path, t[i].pathLen * sizeof(uint32_t));
        path[t[i].pathLen + 1] = 3;
        BRBIP32PrivKeyArrayPath(&k1, secret, 64, t[i].hmacKey, path, t[i].pathLen + 2);
        if (! BRRecoveryInputKey(&k2, secret, 96, t[i].hmacKey, path, t[i].pathLen + 2) || memcmp(&k1.secret, &k2.secret, 32)) failf("seed_paths", "profile %zu key differs", i);
    }
    {
        jobjectArray d1 = NativeBridge_deriveDigiDollarAddresses(ENV, NULL, hbytes(secret, 64), 2, 1);
        jobjectArray d2 = NativeBridge_deriveDigiDollarAddresses(ENV, NULL, hbytes(secret, 96), 2, 1);
        for (size_t s = 0; s < 3; s++) if (! slot(d1, s) || ! slot(d2, s) || strcmp(slot(d1, s), slot(d2, s))) failf("seed_paths", "DigiDollar slot %zu differs", s);
    }
    end("seed_paths");

    begin();
    if (NativeBridge_derivePrivateKeyWIF(ENV, NULL, hbytes(secret, 96), hstr(BR_DERIVATION_HMAC_PHRASE), hints(ZERO2, 2))) failf("no_wif", "the phrase key came back as a String");
    if (! NativeBridge_derivePrivateKeyWIF(ENV, NULL, hbytes(secret, 96), hstr("Bitcoin seed"), hints(ZERO2, 2))) failf("no_wif", "an ordinary path was refused");
    end("no_wif");

    begin();
    b = hbytes(secret, 96);
    NativeBridge_deriveAddresses(ENV, NULL, b, hstr(BR_DERIVATION_HMAC_PHRASE), hints(ZERO2, 0), 1, 0, 0);
    if (memcmp(b->data, secret, 96)) failf("caller_bytes", "the caller's secret was changed");
    end("caller_bytes");

    begin();
    DdFeeInputPath dd[2] = { { .hmacKey = "Bitcoin seed", .prefix = { 84 | BIP32_HARD, 20 | BIP32_HARD, 0 | BIP32_HARD }, .prefixLen = 3, .index = 4 },
                             { .hmacKey = BR_DERIVATION_HMAC_PHRASE } };
    BRDigiDollarFeeInputPath cd[2] = { { .hmacKey = "Bitcoin seed", .prefix = { 84 | BIP32_HARD, 20 | BIP32_HARD, 0 | BIP32_HARD }, .prefixLen = 3, .index = 4 },
                                       { .hmacKey = BR_DERIVATION_HMAC_PHRASE } };
    BRKey keys[2], ckeys[2];
    if (! dd_fee_input_keys(keys, dd, 2, secret, 96) || ! BRDigiDollarFeeInputKeys(ckeys, cd, 2, secret, 96)) failf("dd_fee_keys", "refused");
    else if (memcmp(&keys[1].secret, key, 32) || memcmp(&ckeys[1].secret, key, 32) || memcmp(&keys[0].secret, &ckeys[0].secret, 32) || ! memcmp(&keys[0].secret, key, 32))
        failf("dd_fee_keys", "wrong keys");
    if (dd_fee_input_keys(keys, dd, 2, secret, 64) || BRDigiDollarFeeInputKeys(ckeys, cd, 2, secret, 64)) failf("dd_fee_keys", "a key for a secret without one");
    end("dd_fee_keys");
}

// n coins on the vector's addresses; kinds[i] 0 = D..., 1 = dgb1q.... Signed by the bridge and by the core.
static void case_sign(const char *c, const Vector *v, const int *kinds, size_t n, int asset)
{
    uint8_t secret[96], spk[2][64];
    size_t spkLen[2];
    HObj *txids[8], *scripts[8];
    uint32_t vouts[8], zeros[8] = { 0 };
    int64_t amounts[8], total = 0;
    BRLegacySweepInput in[8];
    char hex[140], dhex[140];
    const char *dest = "dgb1qcr8te4kr609gcawutmrza0j4xv80jy8zrlr2xh";
    uint8_t dspk[64];
    size_t dlen;
    HObj *sec;
    jstring r;

    begin();
    BRRecoverySecretFromPhrase(secret, v->phrase, strlen(v->phrase), NULL, 0);
    sec = hbytes(secret, 96);
    // the coins are locked by the vector's own addresses, not by ones this code derived
    spkLen[0] = BRAddressScriptPubKey(spk[0], 64, v->d);
    spkLen[1] = BRAddressScriptPubKey(spk[1], 64, v->b);
    dlen = BRAddressScriptPubKey(dspk, 64, dest);
    if (! dlen) { dest = v->b; dlen = spkLen[1]; memcpy(dspk, spk[1], dlen); }
    tohex(dspk, dlen, dhex);
    printf("DEST %s\n", asset ? "-" : dhex);
    for (size_t i = 0; i < n; i++) {
        uint8_t id[32], sh[64];
        BRSHA256(id, c, strlen(c));
        id[0] = (uint8_t)i;
        memcpy(in[i].txHash.u8, id, 32);
        for (size_t j = 0; j < 32; j++) sh[j] = id[31 - j];
        tohex(sh, 32, hex);
        txids[i] = hstr(hex);
        vouts[i] = (uint32_t)(i * 3);
        amounts[i] = 90000000 + (int64_t)i * 12345;
        total += amounts[i];
        printf("COIN %s %u %lld ", hex, vouts[i], (long long)amounts[i]);
        tohex(spk[kinds[i]], spkLen[kinds[i]], hex);
        printf("%s\n", hex);
        scripts[i] = hstr(hex);
        in[i].vout = vouts[i]; in[i].amount = (uint64_t)amounts[i]; in[i].chain = in[i].index = 0;
        in[i].script = spk[kinds[i]]; in[i].scriptLen = spkLen[kinds[i]];
    }
    if (asset) {
        const int64_t fee = 60000, outs[3] = { 6000, 0, total - 6000 - fee };
        HObj *addrs[3] = { hstr(dest), hstr(""), hstr(dest) }, *os[3] = { hstr(""), hstr("6a0444410315"), hstr("") };
        r = NativeBridge_buildAndSignForeignAssetTransfer(ENV, NULL, sec, hstr(BR_DERIVATION_HMAC_PHRASE), hints(ZERO2, 0), hobjs(txids, n),
                                                          hints(vouts, n), hlongs(amounts, n), hints(zeros, n), hints(zeros, n), hobjs(scripts, n),
                                                          hobjs(addrs, 3), hlongs(outs, 3), hobjs(os, 3), 100000);
        if (! r) failf(c, "the bridge refused to sign");
        else printf("TX %s %lld %s\n", c, (long long)fee, (char *)((HObj *)r)->data);
        end(c);
        return;
    }
    r = NativeBridge_buildAndSignLegacySweep(ENV, NULL, sec, hstr(BR_DERIVATION_HMAC_PHRASE), hints(ZERO2, 0), hobjs(txids, n), hints(vouts, n),
                                             hlongs(amounts, n), hints(zeros, n), hints(zeros, n), hobjs(scripts, n), hstr(dest), 100000);
    if (! r) failf(c, "the bridge refused to sign");
    else {
        BRTransaction *tx = NULL;
        BRLegacySweepFee fee;
        printf("TX %s %zu %s\n", c, (44 + 160 * n) * 100, (char *)((HObj *)r)->data);
        if (BRLegacySweepBuildAndSign(&tx, secret, 96, BR_DERIVATION_HMAC_PHRASE, NULL, 0, in, n, dest, 100000, &fee) != BR_LEGACY_SWEEP_SIGNED) failf(c, "the core refused to sign");
        else {
            size_t len = BRTransactionSerialize(tx, NULL, 0);
            uint8_t *raw = malloc(len);
            char *h = malloc(2 * len + 1);
            BRTransactionSerialize(tx, raw, len);
            tohex(raw, len, h);
            if (strcmp(h, ((HObj *)r)->data)) failf(c, "the core and the bridge sign different bytes");
            free(raw); free(h); BRTransactionFree(tx);
        }
    }
    if (NativeBridge_buildAndSignLegacySweep(ENV, NULL, hbytes(secret, 64), hstr(BR_DERIVATION_HMAC_PHRASE), hints(ZERO2, 0), hobjs(txids, n), hints(vouts, n),
                                             hlongs(amounts, n), hints(zeros, n), hints(zeros, n), hobjs(scripts, n), hstr(dest), 100000)) failf(c, "signed without the phrase key");
    end(c);
}

int main(int argc, char **argv)
{
    static const int d1[1] = { 0 }, b1[1] = { 1 }, mix[5] = { 0, 1, 0, 1, 0 };
    char line[700];
    FILE *fp = argc > 1 ? fopen(argv[1], "r") : NULL;

    setvbuf(stdout, NULL, _IOLBF, 0);
    if (! fp) { printf("FAIL: no vectors\n"); return 2; }
    while (fgets(line, sizeof(line), fp) && g_vn < 16) {
        Vector *v = &g_v[g_vn];
        if (sscanf(line, "key %64s %66s %63s %63s %299[^\n]", v->key, v->pub, v->d, v->b, v->phrase) == 5) g_vn++;
    }
    fclose(fp);
    if (g_vn != 6) { printf("FAIL: %zu vectors, expected 6\n", g_vn); return 2; }

    case_vectors();
    case_exact_string();
    case_refusals();
    case_secret();
    case_sign("sign_p2pkh", &g_v[0], d1, 1, 0);       // Komodo's own "bob passphrase"
    case_sign("sign_p2wpkh", &g_v[0], b1, 1, 0);
    case_sign("sign_mixed", &g_v[3], mix, 5, 0);      // a BIP39 phrase, both types in one transaction
    case_sign("sign_asset", &g_v[5], mix, 2, 1);      // 24 words
    printf(g_anyFail ? "SOME FAILED\n" : "ALL PASS\n");
    return g_anyFail;
}
