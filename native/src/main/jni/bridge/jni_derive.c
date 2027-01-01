/**
 * jni_derive.c — JNI entry points for Universal Restore key derivation.
 *
 * These functions are stateless — they do NOT touch g_wallet or any other
 * native global directly. The one wallet question the signers ask -- may this
 * signed transaction leave (no coin of it spent or held by another send) -- goes
 * through jni_wallet.c's wallet_signed_spend_gate (4.1.3, review R3). They exist so the Kotlin RecoveryScanService can probe
 * arbitrary derivation paths with arbitrary HMAC seed keys ("Bitcoin seed"
 * vs "DigiByte seed") to surface funds on non-native paths (BIP44 DGB,
 * BIP44-with-wrong-coin, BIP49 DGB, legacy m/0H with either HMAC) during
 * seed restore.
 *
 * Two entry points:
 *
 *   deriveAddresses   — returns N + M addresses derived under a path prefix.
 *                       Gap limits are external / internal (receive / change).
 *   derivePrivateKeyWIF — returns a WIF-encoded private key for a specific
 *                       full path. Used by LegacySweepService when signing
 *                       inputs spent from non-native addresses.
 *
 * Seeds are zeroed from native memory before being released.
 */

#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include <stdint.h>
#include <android/log.h>

#include "../digibytewallet-core/BRBIP32Sequence.h"
#include "../digibytewallet-core/BRBIP39Mnemonic.h"
#include "../digibytewallet-core/BRKey.h"
#include "../digibytewallet-core/BRAddress.h"
#include "../digibytewallet-core/BRBase58.h"
#include "../digibytewallet-core/BRCrypto.h"
#include "../digibytewallet-core/BRTransaction.h"
#include "../digibytewallet-core/BRInt.h"
#include "jni_seed_buffer.h"
#include "wallet_spend_gate.h"  /* the one wallet question these signers ask */
#include "foreign_tx_fee_guard.h"
#include "asset_tx_checks.h"       /* tx_inputs_distinct: no outpoint listed twice (FOREIGN-ASSET-DISTINCT) */
#include "sweep_fee_guard.h"
#include "BRDigiDollar.h"
#include "BRNetwork.h"
#include "BRRecoveryDerive.h"      /* the recovery secret, and the phrase key's address (KOMODO-PHRASE) */
#include "BRLegacySweepPlan.h"     /* which coin goes in which sweep transaction */
#include "digidollar_transfer_layout.h"
#include "digidollar_fee_keys.h"   /* each fee input's key, from its own derivation (dd_fee_profiles_kat) */
#include "digidollar_transfer_guard.h"   /* distinct inputs and the fee on both sides, before signing (dd_transfer_guard_kat) */

typedef char _seed_buffer_holds_a_recovery_secret[(SEED_BUFFER_SECRET_LEN == BR_RECOVERY_SECRET_LEN) ? 1 : -1];

#define LOG_TAG "DGB-Derive"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/** How far above the size-derived estimate an implied fee may sit before the transaction is
 *  refused. Generous enough for fee-rate disagreement and rounding; tight enough that a missing
 *  change output — the realistic way value gets burned here — cannot slip through. */

static void secure_zero(volatile void *p, size_t n) {
    volatile uint8_t *v = (volatile uint8_t *)p;
    while (n--) *v++ = 0;
}

/** hex "deadbeef" -> bytes. Returns bytes written, or 0 on bad input. */
static size_t hex_to_bytes(const char *hex, uint8_t *out, size_t outMax) {
    if (!hex || !out) return 0;
    size_t n = strlen(hex);
    if (n & 1) return 0;
    size_t byteLen = n / 2;
    if (byteLen > outMax) return 0;
    for (size_t i = 0; i < byteLen; i++) {
        int hi = hex[i * 2], lo = hex[i * 2 + 1];
        hi = (hi >= '0' && hi <= '9') ? hi - '0' :
             (hi >= 'a' && hi <= 'f') ? hi - 'a' + 10 :
             (hi >= 'A' && hi <= 'F') ? hi - 'A' + 10 : -1;
        lo = (lo >= '0' && lo <= '9') ? lo - '0' :
             (lo >= 'a' && lo <= 'f') ? lo - 'a' + 10 :
             (lo >= 'A' && lo <= 'F') ? lo - 'A' + 10 : -1;
        if (hi < 0 || lo < 0) return 0;
        out[i] = (uint8_t)((hi << 4) | lo);
    }
    return byteLen;
}

static void bytes_to_hex(const uint8_t *bytes, size_t n, char *out) {
    static const char HEX[] = "0123456789abcdef";
    for (size_t i = 0; i < n; i++) {
        out[i * 2] = HEX[(bytes[i] >> 4) & 0xf];
        out[i * 2 + 1] = HEX[bytes[i] & 0xf];
    }
    out[n * 2] = '\0';
}

/** addressFormat: 0=P2PKH, 1=P2WPKH bech32, 2=P2SH-P2WPKH.
 *  Returns 1 on success (addr populated + NUL terminated), 0 on failure. */
static int pubkey_to_address(BRKey *key, int addressFormat, char *out, size_t outLen) {
    if (outLen > 0) out[0] = '\0';
    switch (addressFormat) {
        case 0: {
            size_t n = BRKeyAddress(key, out, outLen);
            return (n > 0 && n <= outLen) ? 1 : 0;
        }
        case 1: {
            size_t n = BRKeySegwitAddress(key, out, outLen, OP_0);
            return (n > 0 && n <= outLen) ? 1 : 0;
        }
        case 2: {
            /* P2SH-wrapped P2WPKH: redeemScript = OP_0 <push20> <hash160(pubkey)>,
             * then wrap in P2SH. */
            UInt160 pkh = BRKeyHash160(key);
            uint8_t witness[22];
            witness[0] = 0x00; /* OP_0 */
            witness[1] = 0x14; /* push 20 bytes */
            memcpy(&witness[2], &pkh, 20);

            UInt160 scriptHash;
            BRHash160(&scriptHash, witness, sizeof(witness));

            uint8_t data[21];
            data[0] = DIGIBYTE_SCRIPT_ADDRESS;
            memcpy(&data[1], &scriptHash, 20);

            size_t n = BRBase58CheckEncode(out, outLen, data, sizeof(data));
            return (n > 0 && n <= outLen) ? 1 : 0;
        }
        case 3: {
            /* P2TR / BIP86. The scan needs this to see DigiDollar at all: a DD token output is
             * an ordinary P2TR script at m/86'/20'/0', and without this branch deriveAddresses
             * returned 0 for the format — so those addresses were never derived, never queried,
             * and a wallet holding DigiDollar reported nothing about it. */
            size_t n = BRKeyTaprootAddress(key, out, outLen);
            return (n > 0 && n <= outLen) ? 1 : 0;
        }
        default:
            return 0;
    }
}

/**
 * Convert a BIP39 mnemonic phrase to its 64-byte seed, with optional passphrase.
 *
 * Kotlin signature:
 *   external fun mnemonicToSeed(
 *       phraseBytes: ByteArray,      // UTF-8 bytes of the mnemonic
 *       passphrase: ByteArray?       // NFKD UTF-8 bytes, null = no passphrase
 *   ): ByteArray
 *
 * Caller should zero the returned ByteArray via fill(0) once done scanning.
 */
jbyteArray JNICALL
NativeBridge_mnemonicToSeed(
    JNIEnv *env, jobject thiz,
    jbyteArray phraseBytes,
    jbyteArray passphrase)
{
    (void)thiz;
    if (!phraseBytes) return NULL;

    const jsize phraseLen = (*env)->GetArrayLength(env, phraseBytes);
    jbyte *phraseRaw = (*env)->GetByteArrayElements(env, phraseBytes, NULL);
    if (!phraseRaw) return NULL;

    /* BRBIP39DeriveKey needs a NUL-terminated phrase. Copy to an on-stack
     * buffer so we can NUL-terminate without mutating the caller's array. */
    char phraseCopy[512];
    if ((size_t)phraseLen >= sizeof(phraseCopy)) {
        (*env)->ReleaseByteArrayElements(env, phraseBytes, phraseRaw, JNI_ABORT);
        return NULL;
    }
    memcpy(phraseCopy, phraseRaw, (size_t)phraseLen);
    phraseCopy[phraseLen] = '\0';
    (*env)->ReleaseByteArrayElements(env, phraseBytes, phraseRaw, JNI_ABORT);

    /* Bytes, not a jstring: a String cannot be zeroed on the Kotlin side, and a JNI string
     * pointer must not be written through (see jni_seed_buffer.h). Copied into a buffer we own
     * so it can be wiped like the phrase beside it. */
    char passCopy[129];
    passCopy[0] = '\0';
    if (passphrase) {
        const jsize passLen = (*env)->GetArrayLength(env, passphrase);
        if (passLen < 0 || (size_t)passLen >= sizeof(passCopy)) {
            secure_zero(phraseCopy, sizeof(phraseCopy));
            return NULL;
        }
        if (passLen > 0) (*env)->GetByteArrayRegion(env, passphrase, 0, passLen, (jbyte *)passCopy);
        passCopy[passLen] = '\0';
#ifndef BIP39_NUL_UNFIXED
        /* As in jni_wallet.c's passphrase_copy: an embedded NUL is refused, never truncated (4.1.2 row 25). */
        if (passLen > 0 && memchr(passCopy, 0, (size_t)passLen) != NULL) {
            secure_zero(phraseCopy, sizeof(phraseCopy));
            secure_zero(passCopy, sizeof(passCopy));
            return NULL;
        }
#endif
    }

    uint8_t seed[64];
    BRBIP39DeriveKey(seed, phraseCopy, passCopy[0] ? passCopy : NULL);
    secure_zero(phraseCopy, sizeof(phraseCopy));
    secure_zero(passCopy, sizeof(passCopy));

    jbyteArray result = (*env)->NewByteArray(env, sizeof(seed));
    if (!result) {
        secure_zero(seed, sizeof(seed));
        return NULL;
    }
    (*env)->SetByteArrayRegion(env, result, 0, sizeof(seed), (const jbyte *)seed);
    secure_zero(seed, sizeof(seed));
    return result;
}

/**
 * The recovery secret of a phrase (KOMODO-PHRASE): what Recover funds hands every step in place of the bare
 * seed. 96 bytes without a passphrase: the BIP39 seed, then the phrase key (Komodo Wallet's one key, made from
 * the phrase string itself). 64 bytes, the seed alone, with a passphrase. Null on a refusal. The rule is the
 * core's BRRecoverySecretFromPhrase; the phrase is hashed exactly as given, so the caller normalises it.
 *
 * Kotlin signature:
 *   external fun recoverySecretFromPhrase(phraseBytes: ByteArray, passphrase: ByteArray?): ByteArray?
 *
 * Caller zeroes the returned ByteArray.
 */
jbyteArray JNICALL
NativeBridge_recoverySecretFromPhrase(
    JNIEnv *env, jobject thiz,
    jbyteArray phraseBytes,
    jbyteArray passphrase)
{
    (void)thiz;
    if (!phraseBytes) return NULL;

    char phrase[BR_RECOVERY_PHRASE_MAX + 1], pass[BR_RECOVERY_PASSPHRASE_MAX + 1];
    const jsize phraseLen = (*env)->GetArrayLength(env, phraseBytes);
    const jsize passLen = passphrase ? (*env)->GetArrayLength(env, passphrase) : 0;
    if (phraseLen <= 0 || (size_t)phraseLen > BR_RECOVERY_PHRASE_MAX) return NULL;
    if (passLen < 0 || (size_t)passLen > BR_RECOVERY_PASSPHRASE_MAX) return NULL;

    (*env)->GetByteArrayRegion(env, phraseBytes, 0, phraseLen, (jbyte *)phrase);
    if (passLen > 0) (*env)->GetByteArrayRegion(env, passphrase, 0, passLen, (jbyte *)pass);

    uint8_t secret[BR_RECOVERY_SECRET_LEN];
    const size_t n = BRRecoverySecretFromPhrase(secret, phrase, (size_t)phraseLen, pass, (size_t)passLen);
    secure_zero(phrase, sizeof(phrase));
    secure_zero(pass, sizeof(pass));

    jbyteArray result = n ? (*env)->NewByteArray(env, (jsize)n) : NULL;
    if (result) (*env)->SetByteArrayRegion(env, result, 0, (jsize)n, (const jbyte *)secret);
    secure_zero(secret, sizeof(secret));
    return result;
}

/**
 * Which coin goes in which sweep transaction, by the core's BRLegacySweepPlan.
 *
 * Kotlin signature:
 *   external fun legacySweepPlan(amounts: LongArray, feePerKb: Long): LongArray?
 *
 * Returns [n, fee of transaction 0 .. n-1, then per coin the number of its transaction or -1]. Null when
 * there are no coins or memory ran out.
 */
jlongArray JNICALL
NativeBridge_legacySweepPlan(
    JNIEnv *env, jobject thiz,
    jlongArray amounts,
    jlong feePerKb)
{
    (void)thiz;
    if (!amounts) return NULL;
    const jsize count = (*env)->GetArrayLength(env, amounts);
    if (count <= 0) return NULL;

    /* A negative amount or rate reads as one above every bound, and the signer refuses it. */
    const size_t maxTxs = BRLegacySweepPlanMaxTxs((size_t)count, (uint64_t)feePerKb);
    uint64_t *sats = (uint64_t *)calloc((size_t)count, sizeof(uint64_t));
    uint64_t *fees = (uint64_t *)calloc(maxTxs, sizeof(uint64_t));
    int32_t *txOf = (int32_t *)calloc((size_t)count, sizeof(int32_t));
    size_t *work = (size_t *)calloc((size_t)count, sizeof(size_t));
    jlong *out = (jlong *)calloc(1 + maxTxs + (size_t)count, sizeof(jlong));
    jlong *amt = (*env)->GetLongArrayElements(env, amounts, NULL);
    jlongArray result = NULL;

    if (sats && fees && txOf && work && out && amt) {
        for (jsize i = 0; i < count; i++) sats[i] = (uint64_t)amt[i];
        const size_t n = BRLegacySweepPlan(sats, (size_t)count, (uint64_t)feePerKb, txOf, fees, maxTxs, work);
        out[0] = (jlong)n;
        for (size_t t = 0; t < n; t++) out[1 + t] = (jlong)fees[t];
        for (jsize i = 0; i < count; i++) out[1 + n + (size_t)i] = (jlong)txOf[i];
        const jsize len = (jsize)(1 + n + (size_t)count);
        result = (*env)->NewLongArray(env, len);
        if (result) (*env)->SetLongArrayRegion(env, result, 0, len, out);
    }
    if (amt) (*env)->ReleaseLongArrayElements(env, amounts, amt, JNI_ABORT);
    free(sats); free(fees); free(txOf); free(work); free(out);
    return result;
}

/**
 * Derive external + internal addresses under a hardened path prefix.
 *
 * Kotlin signature:
 *   external fun deriveAddresses(
 *       seedBytes: ByteArray,        // BIP39 seed bytes (NOT mnemonic string)
 *       hmacKey: String,             // "Bitcoin seed" or "DigiByte seed"
 *       prefixPath: IntArray,        // [44|HARD, 20|HARD, 0|HARD] for BIP44 DGB
 *       gapExternal: Int,            // count of 0/i addresses to return
 *       gapInternal: Int,            // count of 1/i addresses to return
 *       addressFormat: Int           // 0=P2PKH, 1=P2WPKH, 2=P2SH-P2WPKH, 3=P2TR (BIP86)
 *   ): Array<String>
 *
 * Returns external[0..gapExternal-1] followed by internal[0..gapInternal-1].
 * Empty strings mark positions where derivation failed (should be rare —
 * the pubkey curve can reject an index, advance and skip in that case).
 */
jobjectArray JNICALL
NativeBridge_deriveAddresses(
    JNIEnv *env, jobject thiz,
    jbyteArray seedBytes,
    jstring hmacKey,
    jintArray prefixPath,
    jint gapExternal,
    jint gapInternal,
    jint addressFormat)
{
    (void)thiz;
    if (!seedBytes || !hmacKey || !prefixPath) return NULL;
    if (gapExternal < 0 || gapInternal < 0) return NULL;
    /* 3 (P2TR) since 4.1.2 row 34: Recover funds scans m/86'/20'/0', the taproot addresses Receive hands
     * out; pubkey_to_address writes the BIP86 key-path address from the public key alone. */
    if (addressFormat < 0 || addressFormat > 3) return NULL;

    const jsize seedLen = (*env)->GetArrayLength(env, seedBytes);
    jbyte *seedRaw = (*env)->GetByteArrayElements(env, seedBytes, NULL);
    if (!seedRaw) return NULL;

    /* Take a private copy and hand the caller's array straight back, untouched.
     * Never wipe seedRaw: JNI_ABORT can only discard writes made to a COPY, and
     * whether GetByteArrayElements gave us one is unspecified. LegacySweepService
     * loads the seed once and reuses it across derivation profiles, so wiping in
     * place would empty it for every profile after the first. See
     * jni_seed_buffer.h. */
    SeedBuffer seed;
    const int seedOk = seed_buffer_take(&seed, seedRaw, (size_t)seedLen);
    (*env)->ReleaseByteArrayElements(env, seedBytes, seedRaw, JNI_ABORT);
    if (!seedOk) {
        LOGW("rejecting a seed of %d bytes (expected 1..%u)", (int)seedLen, SEED_BUFFER_MAX);
        return NULL;
    }

    const char *hmac = (*env)->GetStringUTFChars(env, hmacKey, NULL);
    if (!hmac) {
        seed_buffer_release(&seed);
        return NULL;
    }

    const jsize pathLen = (*env)->GetArrayLength(env, prefixPath);
    jint *pathJ = (*env)->GetIntArrayElements(env, prefixPath, NULL);
    uint32_t *path = NULL;
    if (pathLen > 0) {
        path = (uint32_t *)malloc((size_t)pathLen * sizeof(uint32_t));
        if (!path) {
            (*env)->ReleaseIntArrayElements(env, prefixPath, pathJ, JNI_ABORT);
            (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
            seed_buffer_release(&seed);
            return NULL;
        }
        for (jsize i = 0; i < pathLen; i++) path[i] = (uint32_t)pathJ[i];
    }

    /* KOMODO-PHRASE: the phrase key has no path and one address; the core answers it. A secret without the
     * key (a passphrase wallet's), a path, or an encoding Komodo does not use: null, never another key's. */
    if (BRDerivationIsPhraseKey(hmac)) {
        char only[BR_RECOVERY_ADDRESS_SLOT];
        const int derived = BRRecoveryDeriveAddresses(only, 1, seed.bytes, seed.total, hmac, path,
                                                      (size_t)pathLen, 1, 0, addressFormat);
        if (path) { secure_zero(path, (size_t)pathLen * sizeof(uint32_t)); free(path); }
        (*env)->ReleaseIntArrayElements(env, prefixPath, pathJ, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        if (!derived || !only[0]) return NULL;

        jclass strings = (*env)->FindClass(env, "java/lang/String");
        if (!strings) return NULL;
        jobjectArray one = (*env)->NewObjectArray(env, gapExternal + gapInternal, strings, NULL);
        if (one && gapExternal > 0) (*env)->SetObjectArrayElement(env, one, 0, (*env)->NewStringUTF(env, only));
        return one;
    }

    BRMasterPubKey mpk = BRBIP32MasterPubKeyPath(
        seed.bytes, seed.len,
        hmac, path, (size_t)pathLen);

    /* Clean up intermediates now — seed memory zeroed and released. */
    if (path) { secure_zero(path, (size_t)pathLen * sizeof(uint32_t)); free(path); }
    (*env)->ReleaseIntArrayElements(env, prefixPath, pathJ, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
    seed_buffer_release(&seed);

    const int total = gapExternal + gapInternal;
    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    if (!stringClass) return NULL;
    jobjectArray result = (*env)->NewObjectArray(env, total, stringClass, NULL);
    if (!result) return NULL;

    uint8_t pub[33];
    char addr[91]; /* bech32 max plus margin */
    BRKey childKey;

    int outIdx = 0;
    for (int chain = 0; chain < 2; chain++) {
        const int gap = (chain == 0) ? gapExternal : gapInternal;
        for (int index = 0; index < gap; index++) {
            size_t pubLen = BRBIP32PubKey(pub, sizeof(pub), mpk,
                                          (uint32_t)chain, (uint32_t)index);
            if (pubLen == 0) { outIdx++; continue; }

            BRKeySetPubKey(&childKey, pub, pubLen);
            if (pubkey_to_address(&childKey, addressFormat, addr, sizeof(addr))) {
                jstring js = (*env)->NewStringUTF(env, addr);
                (*env)->SetObjectArrayElement(env, result, outIdx, js);
                (*env)->DeleteLocalRef(env, js);
            }
            BRKeyClean(&childKey);
            outIdx++;
        }
    }

    return result;
}

/**
 * Derive WIF-encoded private key at an arbitrary full path.
 *
 * Kotlin signature:
 *   external fun derivePrivateKeyWIF(
 *       seedBytes: ByteArray,
 *       hmacKey: String,             // "Bitcoin seed" or "DigiByte seed"
 *       fullPath: IntArray           // e.g. [44|HARD, 20|HARD, 0|HARD, 0, 5]
 *   ): String?
 */
jstring JNICALL
NativeBridge_derivePrivateKeyWIF(
    JNIEnv *env, jobject thiz,
    jbyteArray seedBytes,
    jstring hmacKey,
    jintArray fullPath)
{
    (void)thiz;
    if (!seedBytes || !hmacKey || !fullPath) return NULL;

    const jsize seedLen = (*env)->GetArrayLength(env, seedBytes);
    jbyte *seedRaw = (*env)->GetByteArrayElements(env, seedBytes, NULL);
    if (!seedRaw) return NULL;

    /* Take a private copy and hand the caller's array straight back, untouched.
     * Never wipe seedRaw: JNI_ABORT can only discard writes made to a COPY, and
     * whether GetByteArrayElements gave us one is unspecified. LegacySweepService
     * loads the seed once and reuses it across derivation profiles, so wiping in
     * place would empty it for every profile after the first. See
     * jni_seed_buffer.h. */
    SeedBuffer seed;
    const int seedOk = seed_buffer_take(&seed, seedRaw, (size_t)seedLen);
    (*env)->ReleaseByteArrayElements(env, seedBytes, seedRaw, JNI_ABORT);
    if (!seedOk) {
        LOGW("rejecting a seed of %d bytes (expected 1..%u)", (int)seedLen, SEED_BUFFER_MAX);
        return NULL;
    }

    const char *hmac = (*env)->GetStringUTFChars(env, hmacKey, NULL);
    if (!hmac) {
        seed_buffer_release(&seed);
        return NULL;
    }

    const jsize pathLen = (*env)->GetArrayLength(env, fullPath);
    jint *pathJ = (*env)->GetIntArrayElements(env, fullPath, NULL);
    uint32_t *path = NULL;
    if (pathLen > 0) {
        path = (uint32_t *)malloc((size_t)pathLen * sizeof(uint32_t));
        if (!path) {
            (*env)->ReleaseIntArrayElements(env, fullPath, pathJ, JNI_ABORT);
            (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
            seed_buffer_release(&seed);
            return NULL;
        }
        for (jsize i = 0; i < pathLen; i++) path[i] = (uint32_t)pathJ[i];
    }

    /* KOMODO-PHRASE: the phrase key never leaves as a String. */
    const int phraseKey = BRDerivationIsPhraseKey(hmac);
    BRKey key;
    if (phraseKey) memset(&key, 0, sizeof(key));
    else BRBIP32PrivKeyArrayPath(&key, seed.bytes, seed.len, hmac, path, (size_t)pathLen);

    if (path) { secure_zero(path, (size_t)pathLen * sizeof(uint32_t)); free(path); }
    (*env)->ReleaseIntArrayElements(env, fullPath, pathJ, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
    seed_buffer_release(&seed);

    if (phraseKey) return NULL;

    char wif[80];
    size_t n = BRKeyPrivKey(&key, wif, sizeof(wif));
    BRKeyClean(&key);

    if (n == 0) return NULL;
    jstring result = (*env)->NewStringUTF(env, wif);
    secure_zero(wif, sizeof(wif));
    return result;
}

/**
 * Build + sign a sweep transaction spending legacy-path UTXOs into one
 * destination address.
 *
 * Each input references a UTXO on a non-native derivation path. We derive
 * the per-input private key from seed + hmacKey + (prefixPath + chain +
 * index), wire the UTXO's scriptPubKey into the BRTransaction input, then
 * call BRTransactionSign which picks the right scriptSig / witness format
 * based on the scriptPubKey shape (P2PKH or P2WPKH).
 *
 * P2SH-P2WPKH (BIP49) inputs are signed too: BRTransactionSign matches the
 * input on hash160(redeemScript), signs BIP143 and writes the witness and
 * the scriptSig that pushes the redeem script (bip49_sign_kat; a mainnet
 * spend is Run H of docs/RESTORE-VERIFICATION.md).
 *
 * Returns the hex of the fully-signed tx, or null on any parse / sign /
 * validation failure.
 *
 * Kotlin signature:
 *   external fun buildAndSignLegacySweep(
 *       seedBytes: ByteArray,
 *       hmacKey: String,
 *       prefixPath: IntArray,
 *       txidsHex: Array<String>,
 *       vouts: IntArray,
 *       amounts: LongArray,
 *       chainIndices: IntArray,
 *       addressIndices: IntArray,
 *       scriptPubKeysHex: Array<String>,
 *       destAddress: String,
 *       feePerKb: Long
 *   ): String?
 */
jstring JNICALL
NativeBridge_buildAndSignLegacySweep(
    JNIEnv *env, jobject thiz,
    jbyteArray seedBytes,
    jstring hmacKey,
    jintArray prefixPath,
    jobjectArray txidsHex,
    jintArray vouts,
    jlongArray amounts,
    jintArray chainIndices,
    jintArray addressIndices,
    jobjectArray scriptPubKeysHex,
    jstring destAddress,
    jlong feePerKb)
{
    (void)thiz;
    if (!seedBytes || !hmacKey || !prefixPath || !txidsHex || !vouts ||
        !amounts || !chainIndices || !addressIndices || !scriptPubKeysHex ||
        !destAddress) {
        return NULL;
    }

    const jsize inputCount = (*env)->GetArrayLength(env, txidsHex);
    if (inputCount <= 0) return NULL;
    if ((*env)->GetArrayLength(env, vouts) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, amounts) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, chainIndices) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, addressIndices) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, scriptPubKeysHex) != inputCount) return NULL;

    /* ── Pull seed + hmacKey + prefixPath. Seed zeroed before return. ── */
    const jsize seedLen = (*env)->GetArrayLength(env, seedBytes);
    jbyte *seedRaw = (*env)->GetByteArrayElements(env, seedBytes, NULL);
    if (!seedRaw) return NULL;

    /* Take a private copy and hand the caller's array straight back, untouched.
     * Never wipe seedRaw: JNI_ABORT can only discard writes made to a COPY, and
     * whether GetByteArrayElements gave us one is unspecified. LegacySweepService
     * loads the seed once and reuses it across derivation profiles, so wiping in
     * place would empty it for every profile after the first. See
     * jni_seed_buffer.h. */
    SeedBuffer seed;
    const int seedOk = seed_buffer_take(&seed, seedRaw, (size_t)seedLen);
    (*env)->ReleaseByteArrayElements(env, seedBytes, seedRaw, JNI_ABORT);
    if (!seedOk) {
        LOGW("rejecting a seed of %d bytes (expected 1..%u)", (int)seedLen, SEED_BUFFER_MAX);
        return NULL;
    }

    const char *hmac = (*env)->GetStringUTFChars(env, hmacKey, NULL);
    if (!hmac) {
        seed_buffer_release(&seed);
        return NULL;
    }

    const jsize prefixLen = (*env)->GetArrayLength(env, prefixPath);
    jint *prefixJ = (*env)->GetIntArrayElements(env, prefixPath, NULL);

    /* ── Derive per-input keys and parse UTXO data. ── */
    BRKey *keys = (BRKey *)calloc((size_t)inputCount, sizeof(BRKey));
    if (!keys) {
        (*env)->ReleaseIntArrayElements(env, prefixPath, prefixJ, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        return NULL;
    }

    BRTransaction *tx = BRTransactionNew();
    if (!tx) {
        free(keys);
        (*env)->ReleaseIntArrayElements(env, prefixPath, prefixJ, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        return NULL;
    }

    jint *voutJ = (*env)->GetIntArrayElements(env, vouts, NULL);
    jlong *amtJ = (*env)->GetLongArrayElements(env, amounts, NULL);
    jint *chainJ = (*env)->GetIntArrayElements(env, chainIndices, NULL);
    jint *addrIdxJ = (*env)->GetIntArrayElements(env, addressIndices, NULL);

    int ok = 1;
    uint64_t totalIn = 0;

    /* Build the full path buffer once — reused per input. */
    uint32_t *fullPath = (uint32_t *)malloc(
        ((size_t)prefixLen + 2) * sizeof(uint32_t));
    if (!fullPath) { ok = 0; }
    else for (jsize i = 0; i < prefixLen; i++) fullPath[i] = (uint32_t)prefixJ[i];

    for (jsize i = 0; ok && i < inputCount; i++) {
        jstring txidJ = (jstring)(*env)->GetObjectArrayElement(env, txidsHex, i);
        jstring scriptJ = (jstring)(*env)->GetObjectArrayElement(env, scriptPubKeysHex, i);
        if (!txidJ || !scriptJ) { ok = 0; break; }

        const char *txidStr = (*env)->GetStringUTFChars(env, txidJ, NULL);
        const char *scriptStr = (*env)->GetStringUTFChars(env, scriptJ, NULL);

        uint8_t txidBytes[32];
        uint8_t scriptBytes[128];
        size_t txidLen = hex_to_bytes(txidStr, txidBytes, sizeof(txidBytes));
        size_t scriptLen = hex_to_bytes(scriptStr, scriptBytes, sizeof(scriptBytes));

        (*env)->ReleaseStringUTFChars(env, txidJ, txidStr);
        (*env)->ReleaseStringUTFChars(env, scriptJ, scriptStr);
        (*env)->DeleteLocalRef(env, txidJ);
        (*env)->DeleteLocalRef(env, scriptJ);

        if (txidLen != 32 || scriptLen == 0) { ok = 0; break; }
        /* SWEEP-ABS-CEIL: an amount is positive and the total does not wrap, so the fee bounds below
         * are taken over the total the caller listed. */
        if (amtJ[i] <= 0 || (uint64_t)amtJ[i] > UINT64_MAX - totalIn) { ok = 0; break; }

        /* txid hex is big-endian display; internal is little-endian. */
        UInt256 txHash;
        for (int k = 0; k < 32; k++) txHash.u8[k] = txidBytes[31 - k];

        /* Derive key at prefix + chain + index. */
        fullPath[prefixLen] = (uint32_t)chainJ[i];
        fullPath[prefixLen + 1] = (uint32_t)addrIdxJ[i];
        if (!BRRecoveryInputKey(&keys[i], seed.bytes, seed.total, hmac, fullPath, (size_t)prefixLen + 2)) {
            ok = 0;
            break;
        }
        /* BRRecoveryInputKey → BRKeySetSecret(compressed=1) internally. */

        BRTransactionAddInput(tx, txHash, (uint32_t)voutJ[i],
                              (uint64_t)amtJ[i],
                              scriptBytes, scriptLen,
                              NULL, 0,   /* no pre-existing signature */
                              NULL, 0,   /* no pre-existing witness */
                              TXIN_SEQUENCE);

        totalIn += (uint64_t)amtJ[i];
    }

    (*env)->ReleaseIntArrayElements(env, vouts, voutJ, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, amounts, amtJ, JNI_ABORT);
    (*env)->ReleaseIntArrayElements(env, chainIndices, chainJ, JNI_ABORT);
    (*env)->ReleaseIntArrayElements(env, addressIndices, addrIdxJ, JNI_ABORT);

    if (fullPath) { secure_zero(fullPath, ((size_t)prefixLen + 2) * sizeof(uint32_t)); free(fullPath); }
    (*env)->ReleaseIntArrayElements(env, prefixPath, prefixJ, JNI_ABORT);

    /* FOREIGN-ASSET-DISTINCT: every input names a different outpoint. Asked of the inputs as
     * assembled, before anything is signed and before the signed-spend gate claims a coin: a sweep
     * that lists an outpoint twice signs nothing. */
    if (ok && !tx_inputs_distinct(tx)) {
        LOGW("buildAndSignLegacySweep: an outpoint is listed twice among the inputs; not signed");
        ok = 0;
    }

    if (!ok) {
        for (jsize i = 0; i < inputCount; i++) BRKeyClean(&keys[i]);
        free(keys);
        BRTransactionFree(tx);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        return NULL;
    }

    /* ── Add destination output. ── */
    const char *destStr = (*env)->GetStringUTFChars(env, destAddress, NULL);
    uint8_t destScript[48];
    size_t destScriptLen = BRAddressScriptPubKey(destScript, sizeof(destScript), destStr);
    (*env)->ReleaseStringUTFChars(env, destAddress, destStr);
    if (destScriptLen == 0) {
        for (jsize i = 0; i < inputCount; i++) BRKeyClean(&keys[i]);
        free(keys);
        BRTransactionFree(tx);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        return NULL;
    }

    /* ── The fee backstop (SWEEP-ABS-CEIL; see sweep_fee_guard.h). ──
     * The legacy P2PKH sighash does NOT commit to input amounts, so a stale or under-reported
     * amounts[] still produces a VALID signature, and the unreported remainder is paid to the miner
     * (bug #2). Kotlin binds each parent to its txid and reads the amount from it; this is the
     * backstop, and the same bounds apply to EVERY sweep, single-input sweeps included: the rate is
     * within [minimum relay, 10x default], the fee is under an absolute ceiling, the fee is under 5% of
     * the listed total (an under-report big enough to make the estimated fee a large share of what is
     * listed is refused), and more than dust is left. An under-report smaller than that is a stated
     * residual: only the Kotlin parent binding sees it (sweep_fee_guard.h). */
    uint64_t fee = 0;
    const SweepFeeVerdict sweepVerdict = sweep_fee_check(totalIn, (size_t)inputCount, (int64_t)feePerKb, &fee);
    if (sweepVerdict != SWEEP_FEE_OK) {
        /* K1-RECOVERY: the rule and counts, never the amounts (Android logging ships in release). */
        LOGW("buildAndSignLegacySweep: fee backstop refused (verdict=%d inputs=%d)",
             (int)sweepVerdict, (int)inputCount);
        for (jsize i = 0; i < inputCount; i++) BRKeyClean(&keys[i]);
        free(keys);
        BRTransactionFree(tx);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        return NULL;
    }

    uint64_t outAmount = totalIn - fee;
    BRTransactionAddOutput(tx, outAmount, destScript, destScriptLen);

    /* ── Sign. forkId=0 for DGB (no BCH/BSV replay). ── */
    int signOk = BRTransactionSign(tx, 0, keys, (size_t)inputCount);

    for (jsize i = 0; i < inputCount; i++) BRKeyClean(&keys[i]);
    free(keys);
    (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
    seed_buffer_release(&seed);

    if (!signOk || !BRTransactionIsSigned(tx)) {
        LOGW("buildAndSignLegacySweep: signing failed (signOk=%d)", signOk);
        BRTransactionFree(tx);
        return NULL;
    }
    /* No coin of it is spent or held by another signed send (signed_spend_gate.h; 4.1.3, review R3). */
    if (!wallet_signed_spend_gate(tx, "buildAndSignLegacySweep")) { BRTransactionFree(tx); return NULL; }

    /* ── Serialize and return hex. ── */
    size_t serLen = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *ser = (uint8_t *)malloc(serLen);
    if (!ser) { BRTransactionFree(tx); return NULL; }
    BRTransactionSerialize(tx, ser, serLen);

    char *hex = (char *)malloc(serLen * 2 + 1);
    if (!hex) { free(ser); BRTransactionFree(tx); return NULL; }
    bytes_to_hex(ser, serLen, hex);

    BRTransactionFree(tx);
    free(ser);

    jstring result = (*env)->NewStringUTF(env, hex);
    free(hex);
    return result;
}

/**
 * Test-support: parse a serialized transaction (hex) and report whether
 * BRTransactionIsSigned() holds. Used by the Layer-B signed-tx known-answer
 * vector (LegacySweepSignedTxKatTest) to assert the sweep signer emits a
 * fully-signed, consensus-shaped tx without a live wallet. Stateless; touches
 * no native global.
 *
 * Kotlin signature:
 *   external fun isRawTransactionSigned(rawTxHex: String): Boolean
 */
jboolean JNICALL
NativeBridge_isRawTransactionSigned(
    JNIEnv *env, jobject thiz, jstring rawTxHex)
{
    (void)thiz;
    if (!rawTxHex) return JNI_FALSE;

    const char *hex = (*env)->GetStringUTFChars(env, rawTxHex, NULL);
    if (!hex) return JNI_FALSE;

    size_t hexLen = strlen(hex);
    if (hexLen == 0 || (hexLen & 1)) {
        (*env)->ReleaseStringUTFChars(env, rawTxHex, hex);
        return JNI_FALSE;
    }

    size_t bufLen = hexLen / 2;
    uint8_t *buf = (uint8_t *)malloc(bufLen);
    if (!buf) {
        (*env)->ReleaseStringUTFChars(env, rawTxHex, hex);
        return JNI_FALSE;
    }

    size_t n = hex_to_bytes(hex, buf, bufLen);
    (*env)->ReleaseStringUTFChars(env, rawTxHex, hex);
    if (n != bufLen) { free(buf); return JNI_FALSE; }

    BRTransaction *tx = BRTransactionParse(buf, bufLen);
    free(buf);
    if (!tx) {
        LOGW("isRawTransactionSigned: BRTransactionParse failed");
        return JNI_FALSE;
    }

    jboolean isSigned = BRTransactionIsSigned(tx) ? JNI_TRUE : JNI_FALSE;
    BRTransactionFree(tx);
    return isSigned;
}

/**
 * Build and sign a transaction from a FOREIGN seed with CALLER-SPECIFIED outputs.
 *
 * buildAndSignLegacySweep derives keys from any seed but can only produce one plain output.
 * buildAndSignAssetTransferTx builds arbitrary outputs — DigiAsset markers, OP_RETURN and all —
 * but signs with g_wallet's session seed, so it cannot touch a wallet the user is migrating FROM.
 * Moving a DigiAsset out of an old wallet needs both halves, which is this.
 *
 * The DigiAsset structure is decided in Kotlin and arrives as outputAddresses / outputAmounts /
 * outputScriptsHex, exactly as the asset-send path already does it. An empty address means the
 * output is a raw script (the OP_RETURN marker) taken from outputScriptsHex instead.
 *
 * ## The fee is IMPLIED, and that is the dangerous part
 *
 * The sweep computes `out = totalIn - fee`, so it cannot leak value. Here the caller states the
 * outputs, and whatever is left over becomes the fee — including anything the caller forgot to
 * account for. A transfer that spends a 6,000-sat asset UTXO plus a 100,000-sat fee UTXO and
 * writes back only the asset output burns roughly 100,000 sats on a transaction that should cost
 * about 40,000. Nothing rejects that: it is a perfectly valid transaction, and the miner keeps
 * the difference.
 *
 * So the implied fee is checked in BOTH directions before signing:
 *   too LOW  — below the relay minimum, the transaction simply never confirms.
 *   too HIGH — far above what the size justifies, which means the caller lost track of value.
 *              Refused rather than signed, because the loss is silent and irreversible.
 *
 * @return signed transaction hex, or NULL on any refusal (each logged with its reason).
 */
jstring JNICALL
NativeBridge_buildAndSignForeignAssetTransfer(
    JNIEnv *env, jobject thiz,
    jbyteArray seedBytes,
    jstring hmacKey,
    jintArray prefixPath,
    jobjectArray txidsHex,
    jintArray vouts,
    jlongArray amounts,
    jintArray chainIndices,
    jintArray addressIndices,
    jobjectArray scriptPubKeysHex,
    jobjectArray outputAddresses,
    jlongArray outputAmounts,
    jobjectArray outputScriptsHex,
    jlong feePerKb)
{
    (void)thiz;
    if (!seedBytes || !hmacKey || !prefixPath || !txidsHex || !vouts || !amounts ||
        !chainIndices || !addressIndices || !scriptPubKeysHex ||
        !outputAddresses || !outputAmounts || !outputScriptsHex) return NULL;

    const jsize inputCount = (*env)->GetArrayLength(env, txidsHex);
    const jsize outputCount = (*env)->GetArrayLength(env, outputAddresses);
    if (inputCount <= 0 || outputCount <= 0) return NULL;
    if ((*env)->GetArrayLength(env, vouts) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, amounts) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, chainIndices) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, addressIndices) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, scriptPubKeysHex) != inputCount) return NULL;
    if ((*env)->GetArrayLength(env, outputAmounts) != outputCount) return NULL;
    if ((*env)->GetArrayLength(env, outputScriptsHex) != outputCount) return NULL;

    const jsize seedLen = (*env)->GetArrayLength(env, seedBytes);
    jbyte *seedRaw = (*env)->GetByteArrayElements(env, seedBytes, NULL);
    if (!seedRaw) return NULL;

    /* Private copy; the caller's array goes straight back untouched. See jni_seed_buffer.h. */
    SeedBuffer seed;
    const int seedOk = seed_buffer_take(&seed, seedRaw, (size_t)seedLen);
    (*env)->ReleaseByteArrayElements(env, seedBytes, seedRaw, JNI_ABORT);
    if (!seedOk) {
        LOGW("buildAndSignForeignAssetTransfer: rejecting a seed of %d bytes", (int)seedLen);
        return NULL;
    }

    const char *hmac = (*env)->GetStringUTFChars(env, hmacKey, NULL);
    if (!hmac) { seed_buffer_release(&seed); return NULL; }

    const jsize prefixLen = (*env)->GetArrayLength(env, prefixPath);
    jint *prefixJ = (*env)->GetIntArrayElements(env, prefixPath, NULL);

    BRKey *keys = (BRKey *)calloc((size_t)inputCount, sizeof(BRKey));
    if (!keys) {
        (*env)->ReleaseIntArrayElements(env, prefixPath, prefixJ, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        return NULL;
    }

    BRTransaction *tx = BRTransactionNew();
    if (!tx) {
        free(keys);
        (*env)->ReleaseIntArrayElements(env, prefixPath, prefixJ, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        return NULL;
    }

    jint  *voutJ    = (*env)->GetIntArrayElements(env, vouts, NULL);
    jlong *amtJ     = (*env)->GetLongArrayElements(env, amounts, NULL);
    jint  *chainJ   = (*env)->GetIntArrayElements(env, chainIndices, NULL);
    jint  *addrIdxJ = (*env)->GetIntArrayElements(env, addressIndices, NULL);
    jlong *outAmtJ  = (*env)->GetLongArrayElements(env, outputAmounts, NULL);

    int ok = 1;
    uint64_t totalIn = 0;
    uint32_t *fullPath = (uint32_t *)calloc((size_t)prefixLen + 2, sizeof(uint32_t));
    if (!fullPath) ok = 0;

    /* ── Inputs: derive the signing key for each, at its own (chain, index). ── */
    for (jsize i = 0; ok && i < inputCount; i++) {
        jstring txidJ   = (jstring)(*env)->GetObjectArrayElement(env, txidsHex, i);
        jstring scriptJ = (jstring)(*env)->GetObjectArrayElement(env, scriptPubKeysHex, i);
        if (!txidJ || !scriptJ) { ok = 0; break; }

        const char *txidStr   = (*env)->GetStringUTFChars(env, txidJ, NULL);
        const char *scriptStr = (*env)->GetStringUTFChars(env, scriptJ, NULL);

        uint8_t txidBytes[32];
        uint8_t scriptBytes[256];
        size_t txidLen   = txidStr   ? hex_to_bytes(txidStr, txidBytes, sizeof(txidBytes)) : 0;
        size_t scriptLen = scriptStr ? hex_to_bytes(scriptStr, scriptBytes, sizeof(scriptBytes)) : 0;

        if (txidStr)   (*env)->ReleaseStringUTFChars(env, txidJ, txidStr);
        if (scriptStr) (*env)->ReleaseStringUTFChars(env, scriptJ, scriptStr);
        (*env)->DeleteLocalRef(env, txidJ);
        (*env)->DeleteLocalRef(env, scriptJ);

        if (txidLen != 32 || scriptLen == 0 || amtJ[i] <= 0) { ok = 0; break; }

        UInt256 txHash;
        /* Display-order hex is reversed relative to internal byte order. */
        for (int b = 0; b < 32; b++) txHash.u8[b] = txidBytes[31 - b];

        for (jsize p = 0; p < prefixLen; p++) fullPath[p] = (uint32_t)prefixJ[p];
        fullPath[prefixLen]     = (uint32_t)chainJ[i];
        fullPath[prefixLen + 1] = (uint32_t)addrIdxJ[i];
        if (!BRRecoveryInputKey(&keys[i], seed.bytes, seed.total, hmac, fullPath, (size_t)prefixLen + 2)) {
            ok = 0;
            break;
        }

        BRTransactionAddInput(tx, txHash, (uint32_t)voutJ[i], (uint64_t)amtJ[i],
                              scriptBytes, scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
        totalIn += (uint64_t)amtJ[i];
    }

    /* ── Outputs: address outputs, or raw scripts for the DigiAsset OP_RETURN. ── */
    uint64_t totalOut = 0;
    for (jsize i = 0; ok && i < outputCount; i++) {
        jstring addrJ   = (jstring)(*env)->GetObjectArrayElement(env, outputAddresses, i);
        jstring scriptJ = (jstring)(*env)->GetObjectArrayElement(env, outputScriptsHex, i);
        if (!addrJ) { ok = 0; break; }

        const char *addrStr = (*env)->GetStringUTFChars(env, addrJ, NULL);
        uint8_t scriptBytes[256];
        size_t scriptLen = 0;

        if (addrStr && addrStr[0] != '\0') {
            scriptLen = BRAddressScriptPubKey(scriptBytes, sizeof(scriptBytes), addrStr);
            (*env)->ReleaseStringUTFChars(env, addrJ, addrStr);
            if (scriptLen == 0) {
                LOGW("buildAndSignForeignAssetTransfer: invalid output address at %d", (int)i);
                ok = 0;
            }
        } else {
            if (addrStr) (*env)->ReleaseStringUTFChars(env, addrJ, addrStr);
            if (!scriptJ) { ok = 0; }
            else {
                const char *scriptStr = (*env)->GetStringUTFChars(env, scriptJ, NULL);
                scriptLen = scriptStr ? hex_to_bytes(scriptStr, scriptBytes, sizeof(scriptBytes)) : 0;
                if (scriptStr) (*env)->ReleaseStringUTFChars(env, scriptJ, scriptStr);
                if (scriptLen == 0) {
                    LOGW("buildAndSignForeignAssetTransfer: empty raw script at %d", (int)i);
                    ok = 0;
                }
            }
        }

        (*env)->DeleteLocalRef(env, addrJ);
        if (scriptJ) (*env)->DeleteLocalRef(env, scriptJ);

        if (ok) {
            if (outAmtJ[i] < 0) { ok = 0; break; }
            BRTransactionAddOutput(tx, (uint64_t)outAmtJ[i], scriptBytes, scriptLen);
            totalOut += (uint64_t)outAmtJ[i];
        }
    }

    (*env)->ReleaseIntArrayElements(env, vouts, voutJ, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, amounts, amtJ, JNI_ABORT);
    (*env)->ReleaseIntArrayElements(env, chainIndices, chainJ, JNI_ABORT);
    (*env)->ReleaseIntArrayElements(env, addressIndices, addrIdxJ, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, outputAmounts, outAmtJ, JNI_ABORT);
    if (fullPath) { secure_zero(fullPath, ((size_t)prefixLen + 2) * sizeof(uint32_t)); free(fullPath); }
    (*env)->ReleaseIntArrayElements(env, prefixPath, prefixJ, JNI_ABORT);

    /* FOREIGN-ASSET-DISTINCT: every input names a different outpoint. Asked of the inputs as
     * assembled, before anything is signed and before the signed-spend gate claims a coin: a
     * transfer that lists an outpoint twice signs nothing. */
    if (ok && !tx_inputs_distinct(tx)) {
        LOGW("buildAndSignForeignAssetTransfer: an outpoint is listed twice among the inputs; not signed");
        ok = 0;
    }

    if (!ok || totalOut > totalIn) {
        if (totalOut > totalIn) {
            LOGW("buildAndSignForeignAssetTransfer: outputs exceed inputs");
        }
        for (jsize i = 0; i < inputCount; i++) BRKeyClean(&keys[i]);
        free(keys);
        BRTransactionFree(tx);
        (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
        seed_buffer_release(&seed);
        return NULL;
    }

    /* ── The implied fee, checked BOTH ways. See foreign_tx_fee_guard.h. ──
     * The band lives in a JNI-free header so foreign_tx_fee_guard_kat can pin its exact
     * boundaries on the host; reaching them on a device needs a real asset and a real fee
     * UTXO, which is not a test you run per commit. */
    uint64_t impliedFee = 0, expectedFee = 0;
    const ForeignTxFeeVerdict feeVerdict = foreign_tx_fee_check(
        totalIn, totalOut, (size_t)inputCount, (size_t)outputCount,
        (uint64_t)feePerKb, &impliedFee, &expectedFee);

    switch (feeVerdict) {
        case FOREIGN_TX_FEE_OK:
            break;
        case FOREIGN_TX_FEE_TOO_LOW:
            LOGW("buildAndSignForeignAssetTransfer: implied fee below what this size needs — "
                 "would not relay");
            ok = 0;
            break;
        case FOREIGN_TX_FEE_TOO_HIGH:
            /* The caller lost track of value — almost always a missing change output. Burning
             * it is silent and irreversible, so refuse rather than sign. */
            LOGW("buildAndSignForeignAssetTransfer: implied fee is over %dx the expected — "
                 "refusing to burn the difference (missing change output?)",
                 FOREIGN_TX_MAX_FEE_FACTOR);
            ok = 0;
            break;
        case FOREIGN_TX_FEE_OVERSPEND:
            /* Already caught above; kept so a future reordering cannot fall through silently. */
            LOGW("buildAndSignForeignAssetTransfer: outputs exceed inputs");
            ok = 0;
            break;
    }

    int signOk = 0;
    if (ok) signOk = BRTransactionSign(tx, 0, keys, (size_t)inputCount);

    for (jsize i = 0; i < inputCount; i++) BRKeyClean(&keys[i]);
    free(keys);
    (*env)->ReleaseStringUTFChars(env, hmacKey, hmac);
    seed_buffer_release(&seed);

    if (!ok || !signOk || !BRTransactionIsSigned(tx)) {
        LOGW("buildAndSignForeignAssetTransfer: signing failed or refused (ok=%d signOk=%d)", ok, signOk);
        BRTransactionFree(tx);
        return NULL;
    }
    /* No coin of it is spent or held by another signed send (signed_spend_gate.h; 4.1.3, review R3). */
    if (!wallet_signed_spend_gate(tx, "buildAndSignForeignAssetTransfer")) { BRTransactionFree(tx); return NULL; }

    size_t len = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *ser = (uint8_t *)malloc(len);
    if (!ser) { BRTransactionFree(tx); return NULL; }
    len = BRTransactionSerialize(tx, ser, len);
    BRTransactionFree(tx);

    char *hex = (char *)malloc(len * 2 + 1);
    if (!hex) { free(ser); return NULL; }
    for (size_t i = 0; i < len; i++) sprintf(hex + i * 2, "%02x", ser[i]);
    hex[len * 2] = '\0';
    free(ser);

    jstring result = (*env)->NewStringUTF(env, hex);
    free(hex);
    return result;
}

/**
 * Build and sign a DigiDollar TRANSFER from a FOREIGN seed.
 *
 * ## Why this cannot reuse buildAndSignForeignAssetTransfer
 *
 * Two reasons, both structural:
 *
 *  1. A DigiDollar token output is **zero-value by construction** — the cents live in the
 *     OP_RETURN, not in the output's satoshi amount. The asset signer rejects any input with
 *     `amount <= 0` outright, which is correct for it and fatal here.
 *  2. A DD transaction is identified by its **nVersion**, `0x02000770` — the 0x0770 marker in the
 *     low 16 bits and the type in the top byte. `BRTransactionNew()` cannot express that, and a
 *     DD transfer without it is simply not a DD transfer.
 *
 * ## The layout is consensus-significant
 *
 * Mirrored from BRWalletCreateDigiDollarTransfer, which carries the comment
 * "NO shuffle (output order is consensus-significant)":
 *
 *     inputs   DD outpoints at value 0, THEN the DGB fee inputs
 *     outputs  vout0  recipient P2TR, value 0
 *              [DGB change]
 *              OP_RETURN LAST — 6a 02 'DD' 01 02 <push cents>
 *
 * Recovery always moves the WHOLE balance, so there is never DD change and never a second cent
 * push. That is deliberate: a partial DD transfer would need a change output this wallet owns on
 * the foreign seed's taproot chain, and leaving dollars behind is the thing recovery exists to
 * avoid.
 *
 * ## A derivation per fee input, on purpose
 *
 * The dollars sit at m/86'/20'/0'; the DGB paying their fee sits wherever the scan found it —
 * BIP84, BIP44, the bread path — and the fee one transfer needs may only be covered by coins found
 * under two of them. So the DD inputs carry the m/86' prefix, and EVERY fee input carries its own
 * HMAC key and prefix (feeHmacKeys[i], feePrefixPaths[i]) besides its chain and index; the keys are
 * derived in digidollar_fee_keys.h. One derivation for all of them would sign a coin of another
 * profile with the wrong key and produce a transaction that is not signed in full.
 *
 * ## Checked before signing (DD-FEE-CEIL)
 *
 * Before anything is signed dd_transfer_check (digidollar_transfer_guard.h) must hold on the
 * assembled transfer: feePerKb is within the native bound, every input names a different outpoint,
 * and the fee is not below the required fee (the 0.1 DGB floor, or what the size needs at feePerKb),
 * not above approvedMaxFeeSats, and not above the band over the required fee whatever was approved.
 * A call with no rate or no approved fee (either not above zero) is refused before any input is
 * read. A refused transfer is not signed and claims no coin.
 *
 * @param feePerKb            the rate the caller sized the transfer at; above zero and not above
 *                            DD_TRANSFER_MAX_FEE_PER_KB.
 * @param approvedMaxFeeSats  the most the transfer may pay: the fee of the plan being signed; above zero.
 * @return signed transaction hex, or NULL on any refusal (each logged with its reason).
 */
jstring JNICALL
NativeBridge_buildAndSignForeignDigiDollarTransfer(
    JNIEnv *env, jobject thiz,
    jbyteArray seedBytes,
    jobjectArray ddTxidsHex, jintArray ddVouts, jobjectArray ddScriptsHex,
    jintArray ddChains, jintArray ddIndices,
    jobjectArray feeHmacKeys, jobjectArray feePrefixPaths,
    jobjectArray feeTxidsHex, jintArray feeVouts, jlongArray feeAmounts,
    jobjectArray feeScriptsHex, jintArray feeChains, jintArray feeIndices,
    jstring recipientKeyHex,
    jstring changeAddress, jlong changeAmount,
    jlong cents,
    jlong feePerKb, jlong approvedMaxFeeSats)
{
    (void)thiz;
    if (!seedBytes || !ddTxidsHex || !ddVouts || !ddScriptsHex || !ddChains || !ddIndices ||
        !feeHmacKeys || !feePrefixPaths || !feeTxidsHex || !feeVouts || !feeAmounts ||
        !feeScriptsHex || !feeChains || !feeIndices || !recipientKeyHex) return NULL;
    if (feePerKb <= 0 || approvedMaxFeeSats <= 0) {
        LOGW("foreignDD: no fee rate or no approved fee (DD-FEE-CEIL)");
        return NULL;
    }

    const jsize ddCount  = (*env)->GetArrayLength(env, ddTxidsHex);
    const jsize feeCount = (*env)->GetArrayLength(env, feeTxidsHex);
    if (ddCount <= 0 || feeCount <= 0) {
        LOGW("foreignDD: need at least one DD input and one fee input");
        return NULL;
    }
    /* Each fee input carries its own derivation: the profile the scan found its coin under. */
    if ((*env)->GetArrayLength(env, feeHmacKeys) != feeCount ||
        (*env)->GetArrayLength(env, feePrefixPaths) != feeCount ||
        (*env)->GetArrayLength(env, feeVouts) != feeCount || (*env)->GetArrayLength(env, feeAmounts) != feeCount ||
        (*env)->GetArrayLength(env, feeScriptsHex) != feeCount ||
        (*env)->GetArrayLength(env, feeChains) != feeCount || (*env)->GetArrayLength(env, feeIndices) != feeCount) {
        LOGW("foreignDD: the fee inputs' arrays disagree on how many there are");
        return NULL;
    }
    if (!dd_cents_in_range((int64_t)cents)) {
        LOGW("foreignDD: the amount is outside the consensus per-output range");
        return NULL;
    }

    const jsize seedLen = (*env)->GetArrayLength(env, seedBytes);
    jbyte *seedRaw = (*env)->GetByteArrayElements(env, seedBytes, NULL);
    if (!seedRaw) return NULL;
    SeedBuffer seed;
    const int seedOk = seed_buffer_take(&seed, seedRaw, (size_t)seedLen);
    (*env)->ReleaseByteArrayElements(env, seedBytes, seedRaw, JNI_ABORT);
    if (!seedOk) { LOGW("foreignDD: rejecting a seed of %d bytes", (int)seedLen); return NULL; }

    /* Recipient taproot output key X(Q), 32 bytes. Used verbatim — no re-tweak, matching
     * BRWalletCreateDigiDollarTransfer's "recipient (verbatim, no re-tweak)". */
    const char *rkHex = (*env)->GetStringUTFChars(env, recipientKeyHex, NULL);
    uint8_t recipientKey[32];
    size_t rkLen = rkHex ? hex_to_bytes(rkHex, recipientKey, sizeof(recipientKey)) : 0;
    if (rkHex) (*env)->ReleaseStringUTFChars(env, recipientKeyHex, rkHex);
    if (rkLen != 32) { LOGW("foreignDD: recipient key must be 32 bytes"); seed_buffer_release(&seed); return NULL; }

    BRTransaction *tx = BRTransactionNew();
    if (!tx) { seed_buffer_release(&seed); return NULL; }
    tx->version = DD_TX_VERSION_TRANSFER;   /* 0x0770 marker | type 2 */

    BRKey *keys = (BRKey *)calloc((size_t)(ddCount + feeCount), sizeof(BRKey));
    if (!keys) { BRTransactionFree(tx); seed_buffer_release(&seed); return NULL; }

    int ok = 1;

    /* ── outputs FIRST: their order is consensus-significant and must not depend on inputs ── */
    uint8_t rspk[34];
    size_t rspkLen = dd_recipient_script(recipientKey, rspk);
    BRTransactionAddOutput(tx, 0, rspk, rspkLen);           /* vout0 recipient, value 0 */

    if (changeAddress && changeAmount > 0) {
        const char *ca = (*env)->GetStringUTFChars(env, changeAddress, NULL);
        uint8_t cspk[42];
        size_t cl = ca ? BRAddressScriptPubKey(cspk, sizeof(cspk), ca) : 0;
        if (ca) (*env)->ReleaseStringUTFChars(env, changeAddress, ca);
        if (cl == 0) { LOGW("foreignDD: change address did not encode"); ok = 0; }
        else BRTransactionAddOutput(tx, (uint64_t)changeAmount, cspk, cl);
    }

    if (ok) {   /* OP_RETURN LAST — recovery moves the whole balance, so no DD change push */
        uint8_t orr[32];
        size_t ol = dd_op_return_script((int64_t)cents, 0, orr, sizeof(orr));
        if (ol == 0) { LOGW("foreignDD: OP_RETURN would not encode"); ok = 0; }
        else BRTransactionAddOutput(tx, 0, orr, ol);
    }

    /* ── inputs: DD first at value 0, then the DGB fee inputs ── */
    jint *ddV = (*env)->GetIntArrayElements(env, ddVouts, NULL);
    jint *ddC = (*env)->GetIntArrayElements(env, ddChains, NULL);
    jint *ddI = (*env)->GetIntArrayElements(env, ddIndices, NULL);

    /* The dollars always live at m/86'/20'/0' under the standard HMAC. foreign_taproot_sign_kat
     * pins that this generic derivation equals BRBIP32PrivKeyBIP86, so BRTransactionSign can
     * match the input by its taproot output key and Schnorr-sign it. */
    uint32_t ddPath[5] = { 86u | 0x80000000u, 20u | 0x80000000u, 0u | 0x80000000u, 0u, 0u };

    for (jsize i = 0; ok && i < ddCount; i++) {
        jstring tj = (jstring)(*env)->GetObjectArrayElement(env, ddTxidsHex, i);
        jstring sj = (jstring)(*env)->GetObjectArrayElement(env, ddScriptsHex, i);
        if (!tj || !sj) { ok = 0; break; }
        const char *ts = (*env)->GetStringUTFChars(env, tj, NULL);
        const char *ss = (*env)->GetStringUTFChars(env, sj, NULL);
        uint8_t txid[32], spk[42];
        size_t tl = ts ? hex_to_bytes(ts, txid, sizeof(txid)) : 0;
        size_t sl = ss ? hex_to_bytes(ss, spk, sizeof(spk)) : 0;
        if (ts) (*env)->ReleaseStringUTFChars(env, tj, ts);
        if (ss) (*env)->ReleaseStringUTFChars(env, sj, ss);
        (*env)->DeleteLocalRef(env, tj); (*env)->DeleteLocalRef(env, sj);
        if (tl != 32 || sl == 0) { LOGW("foreignDD: bad DD input at %d", (int)i); ok = 0; break; }

        UInt256 h; for (int b = 0; b < 32; b++) h.u8[b] = txid[31 - b];
        ddPath[3] = (uint32_t)ddC[i]; ddPath[4] = (uint32_t)ddI[i];
        BRBIP32PrivKeyArrayPath(&keys[i], seed.bytes, seed.len, "Bitcoin seed", ddPath, 5);
        /* value 0 — the cents are in the OP_RETURN, not the output amount */
        BRTransactionAddInput(tx, h, (uint32_t)ddV[i], 0, spk, sl, NULL, 0, NULL, 0, TXIN_SEQUENCE);
    }
    (*env)->ReleaseIntArrayElements(env, ddVouts, ddV, JNI_ABORT);
    (*env)->ReleaseIntArrayElements(env, ddChains, ddC, JNI_ABORT);
    (*env)->ReleaseIntArrayElements(env, ddIndices, ddI, JNI_ABORT);

    jint *fV = (*env)->GetIntArrayElements(env, feeVouts, NULL);
    jlong *fA = (*env)->GetLongArrayElements(env, feeAmounts, NULL);
    jint *fC = (*env)->GetIntArrayElements(env, feeChains, NULL);
    jint *fI = (*env)->GetIntArrayElements(env, feeIndices, NULL);
    /* Each fee input's derivation, held here as plain values: its HMAC key (copied), its prefix, and the
     * chain and index of its address. The keys are derived from these in one place, dd_fee_input_keys. */
    DdFeeInputPath *feePaths = (DdFeeInputPath *)calloc((size_t)feeCount, sizeof(DdFeeInputPath));
    char (*feeHmacs)[DD_FEE_HMAC_MAX] = calloc((size_t)feeCount, DD_FEE_HMAC_MAX);
    if (!feePaths || !feeHmacs || !fV || !fA || !fC || !fI) ok = 0;

    for (jsize i = 0; ok && i < feeCount; i++) {
        jstring tj = (jstring)(*env)->GetObjectArrayElement(env, feeTxidsHex, i);
        jstring sj = (jstring)(*env)->GetObjectArrayElement(env, feeScriptsHex, i);
        jstring hj = (jstring)(*env)->GetObjectArrayElement(env, feeHmacKeys, i);
        jintArray pj = (jintArray)(*env)->GetObjectArrayElement(env, feePrefixPaths, i);
        int got = tj && sj && hj && pj;
        uint8_t txid[32], spk[42];
        size_t tl = 0, sl = 0;
        if (got) {
            const char *ts = (*env)->GetStringUTFChars(env, tj, NULL);
            const char *ss = (*env)->GetStringUTFChars(env, sj, NULL);
            const char *hs = (*env)->GetStringUTFChars(env, hj, NULL);
            tl = ts ? hex_to_bytes(ts, txid, sizeof(txid)) : 0;
            sl = ss ? hex_to_bytes(ss, spk, sizeof(spk)) : 0;
            if (hs && strlen(hs) > 0 && strlen(hs) < DD_FEE_HMAC_MAX) {
                memcpy(feeHmacs[i], hs, strlen(hs) + 1);
                feePaths[i].hmacKey = feeHmacs[i];
            }
            if (ts) (*env)->ReleaseStringUTFChars(env, tj, ts);
            if (ss) (*env)->ReleaseStringUTFChars(env, sj, ss);
            if (hs) (*env)->ReleaseStringUTFChars(env, hj, hs);
            const jsize pl = (*env)->GetArrayLength(env, pj);
            if (pl >= 0 && pl <= DD_FEE_PATH_MAX) {
                jint prefix[DD_FEE_PATH_MAX];
                (*env)->GetIntArrayRegion(env, pj, 0, pl, prefix);
                for (jsize p = 0; p < pl; p++) feePaths[i].prefix[p] = (uint32_t)prefix[p];
                feePaths[i].prefixLen = (size_t)pl;
            } else {
                feePaths[i].prefixLen = DD_FEE_PATH_MAX + 1;   /* refused by dd_fee_input_keys */
            }
            feePaths[i].chain = (uint32_t)fC[i];
            feePaths[i].index = (uint32_t)fI[i];
        }
        if (tj) (*env)->DeleteLocalRef(env, tj);
        if (sj) (*env)->DeleteLocalRef(env, sj);
        if (hj) (*env)->DeleteLocalRef(env, hj);
        if (pj) (*env)->DeleteLocalRef(env, pj);
        if (!got || tl != 32 || sl == 0 || fA[i] <= 0 || !feePaths[i].hmacKey) {
            LOGW("foreignDD: bad fee input at %d", (int)i); ok = 0; break;
        }

        UInt256 h; for (int b = 0; b < 32; b++) h.u8[b] = txid[31 - b];
        BRTransactionAddInput(tx, h, (uint32_t)fV[i], (uint64_t)fA[i], spk, sl,
                              NULL, 0, NULL, 0, TXIN_SEQUENCE);
    }

    /* Every fee input's key, each from its own derivation, so coins found under two profiles can pay
     * one transfer's fee (dd_fee_profiles_kat signs such a transfer on the host). */
    if (ok && !dd_fee_input_keys(&keys[ddCount], feePaths, (size_t)feeCount, seed.bytes, seed.total)) {
        LOGW("foreignDD: a fee input's derivation cannot be used");
        ok = 0;
    }

    if (feePaths) { secure_zero(feePaths, (size_t)feeCount * sizeof(DdFeeInputPath)); free(feePaths); }
    free(feeHmacs);
    if (fV) (*env)->ReleaseIntArrayElements(env, feeVouts, fV, JNI_ABORT);
    if (fA) (*env)->ReleaseLongArrayElements(env, feeAmounts, fA, JNI_ABORT);
    if (fC) (*env)->ReleaseIntArrayElements(env, feeChains, fC, JNI_ABORT);
    if (fI) (*env)->ReleaseIntArrayElements(env, feeIndices, fI, JNI_ABORT);

    /* DD-FEE-CEIL, before signing: every input a different outpoint, and the fee on both sides. The
     * 0.1 DGB DigiDollar fee floor is this wallet's policy, copied from DigiByte Core's own DigiDollar
     * builder (it is not a consensus rule); the ceiling is the fee the caller approved, held inside
     * the band over the required fee. The sums are read from the assembled transaction. */
    if (ok) {
        const DdTransferVerdict ddVerdict = dd_transfer_check(tx, (uint64_t)feePerKb,
                                                              (uint64_t)approvedMaxFeeSats, NULL);
        if (ddVerdict != DD_TRANSFER_OK) {
            LOGW("foreignDD: not signed (DD-FEE-CEIL verdict %d: 2 duplicate input, 3 change over the fee "
                 "inputs, 4 fee below the required fee, 5 fee above the approved fee, 6 fee above the band, "
                 "7 rate out of range)",
                 (int)ddVerdict);
            ok = 0;
        }
    }

    int signOk = 0;
    if (ok) signOk = BRTransactionSign(tx, 0, keys, (size_t)(ddCount + feeCount));

    for (jsize i = 0; i < ddCount + feeCount; i++) BRKeyClean(&keys[i]);
    free(keys);
    seed_buffer_release(&seed);

    if (!ok || !signOk || !BRTransactionIsSigned(tx)) {
        LOGW("foreignDD: signing failed or refused (ok=%d signOk=%d)", ok, signOk);
        BRTransactionFree(tx);
        return NULL;
    }
    /* No coin of it is spent or held by another signed send (signed_spend_gate.h; 4.1.3, review R3). */
    if (!wallet_signed_spend_gate(tx, "buildAndSignForeignDigiDollarTransfer")) { BRTransactionFree(tx); return NULL; }

    size_t len = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *ser = (uint8_t *)malloc(len);
    if (!ser) { BRTransactionFree(tx); return NULL; }
    len = BRTransactionSerialize(tx, ser, len);
    BRTransactionFree(tx);

    char *hex = (char *)malloc(len * 2 + 1);
    if (!hex) { free(ser); return NULL; }
    for (size_t i = 0; i < len; i++) sprintf(hex + i * 2, "%02x", ser[i]);
    hex[len * 2] = '\0';
    free(ser);

    jstring result = (*env)->NewStringUTF(env, hex);
    free(hex);
    return result;
}

/**
 * Derive a FOREIGN seed's DigiDollar addresses at m/86'/20'/0', in both encodings.
 *
 * Returns one entry per address, formatted:
 *
 *     "<ddAddress>|<taprootOutputKeyHex>|<chain>|<index>"
 *
 * Both forms come back together on purpose. They are the same taproot output key written two
 * ways, and each half is needed for a different step: the "DD…" form is what the backend's
 * DigiDollar endpoint is keyed by, and X(Q) is what locates the token output inside a transaction
 * and what the recipient field of a transfer takes. Deriving them in separate calls would let
 * them drift, and a mismatch means looking up one wallet's dollars while trying to spend
 * another's.
 *
 * External chain first (chain 0), then internal (chain 1), matching deriveAddresses.
 */
jobjectArray JNICALL
NativeBridge_deriveDigiDollarAddresses(
    JNIEnv *env, jobject thiz,
    jbyteArray seedBytes,
    jint gapExternal,
    jint gapInternal)
{
    (void)thiz;
    if (!seedBytes || gapExternal < 0 || gapInternal < 0) return NULL;

    const jsize seedLen = (*env)->GetArrayLength(env, seedBytes);
    jbyte *seedRaw = (*env)->GetByteArrayElements(env, seedBytes, NULL);
    if (!seedRaw) return NULL;
    SeedBuffer seed;
    const int seedOk = seed_buffer_take(&seed, seedRaw, (size_t)seedLen);
    (*env)->ReleaseByteArrayElements(env, seedBytes, seedRaw, JNI_ABORT);
    if (!seedOk) {
        LOGW("deriveDigiDollarAddresses: rejecting a seed of %d bytes", (int)seedLen);
        return NULL;
    }

    const int total = gapExternal + gapInternal;
    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    if (!stringClass) { seed_buffer_release(&seed); return NULL; }
    jobjectArray result = (*env)->NewObjectArray(env, total, stringClass, NULL);
    if (!result) { seed_buffer_release(&seed); return NULL; }

    int outIdx = 0;
    for (int chain = 0; chain < 2; chain++) {
        const int gap = (chain == 0) ? gapExternal : gapInternal;
        for (int index = 0; index < gap; index++, outIdx++) {
            BRKey key;
            /* m/86'/20'/0'/chain/index. foreign_taproot_sign_kat pins that this is the same key
             * the BIP86 helper produces, so what is derived here is what BRTransactionSign will
             * later match against the input's taproot output key. */
            BRBIP32PrivKeyBIP86(&key, seed.bytes, seed.len, (uint32_t)chain, (uint32_t)index);

            uint8_t xq[32];
            if (!BRKeyTaprootOutputKey(&key, xq)) { BRKeyClean(&key); continue; }

            char dd[128];
            size_t n = BRDigiDollarAddressEncode(dd, sizeof(dd), xq, BRNetworkIsTestnet());
            BRKeyClean(&key);
            if (n == 0) continue;

            char line[256];
            int w = snprintf(line, sizeof(line), "%s|", dd);
            if (w < 0 || (size_t)w >= sizeof(line)) continue;
            for (int b = 0; b < 32; b++) w += sprintf(line + w, "%02x", xq[b]);
            snprintf(line + w, sizeof(line) - (size_t)w, "|%d|%d", chain, index);

            jstring js = (*env)->NewStringUTF(env, line);
            if (js) {
                (*env)->SetObjectArrayElement(env, result, outIdx, js);
                (*env)->DeleteLocalRef(env, js);
            }
        }
    }

    seed_buffer_release(&seed);
    return result;
}
