// Host KAT: which coin goes in which sweep transaction (BRLegacySweepPlan.h, KOMODO-PHRASE), and the whole of it
// signed by the bridge: 1,612 synthetic coins of one Komodo phrase key in the proportions of a real wallet of this
// kind (two large coins, the rest mostly below 1 DGB; 3 of them on the dgb1q address). Nothing here is a real coin.
//
// Cases (RESULT <case> pass|fail):
//   one_as_ever     624 coins that fit one transaction: one, all of them, the smallest included
//   at_625          one coin more: two transactions, none over 624 coins, fee and size within the signer's limits
//   largest_first   the coins go largest first; a later transaction may hold at most one larger coin, exchanged for
//                   its smallest so that its fee stays under 5%
//   uneconomic      coins worth no more than their own input's fee are left, when a split is needed
//   trimmed         a tail whose fee would be 5% or more, and that no exchange helps, gives up its smallest coins
//   nothing_worth   only dust: no transaction
//   undecidable     a zero amount, a total above MAX_MONEY, a rate out of range: one transaction, for the signer to refuse
//   sizes           5,000 and 20,000 coins: every coin is in one transaction or left, never both, never missing
//   bridge          legacySweepPlan gives the core's answer
//   stress          the 1,612 coins planned and signed through the bridge, each transaction through the real signed-spend
//                   gate and into the wallet it pays, printed for verify_sweep.py
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "jni.h"
#include "BRRecoveryDerive.h"
#include "BRLegacySweepPlan.h"
#include "wallet_spend_gate.h"

jlongArray JNICALL NativeBridge_legacySweepPlan(JNIEnv *, jobject, jlongArray, jlong);
jbyteArray JNICALL NativeBridge_recoverySecretFromPhrase(JNIEnv *, jobject, jbyteArray, jbyteArray);
jobjectArray JNICALL NativeBridge_deriveAddresses(JNIEnv *, jobject, jbyteArray, jstring, jintArray, jint, jint, jint);
jstring JNICALL NativeBridge_buildAndSignLegacySweep(JNIEnv *, jobject, jbyteArray, jstring, jintArray, jobjectArray,
                                                     jintArray, jlongArray, jintArray, jintArray, jobjectArray, jstring, jlong);
// The gate every signed transaction passes is the bridge's own (signed_spend_gate.h: the send gate, the spent set and
// the reservation of its coins), over the wallet being swept into: a transaction of 624 coins must pass it, and so must
// the next one while the first is not confirmed.
#include "signed_spend_gate.h"
static BRWallet *g_wallet_to = NULL;
static double g_now = 1000;
int wallet_signed_spend_gate(BRTransaction *tx, const char *who) { (void)who; return signed_spend_gate(g_wallet_to, tx, g_now); }
int __android_log_print(int prio, const char *tag, const char *fmt, ...) { (void)prio; (void)tag; (void)fmt; return 0; }

#include "host_env.h"

#define RATE 100000
#define N_MAX 20000
static int g_caseFail = 0, g_anyFail = 0;
static void failf(const char *c, const char *fmt, ...)
{
    va_list ap;
    if (g_caseFail++ < 5) { printf("FAIL: %s: ", c); va_start(ap, fmt); vprintf(fmt, ap); va_end(ap); printf("\n"); }
}
static void begin(void) { g_caseFail = 0; }
static void end(const char *c) { printf("RESULT %s %s\n", c, g_caseFail ? "fail" : "pass"); if (g_caseFail) g_anyFail = 1; arena_free(); }

static uint64_t g_amt[N_MAX], g_fees[64];
static int32_t g_txOf[N_MAX];
static size_t g_work[N_MAX];

static uint32_t g_rng = 20270101;
static uint32_t rnd(void) { g_rng ^= g_rng << 13; g_rng ^= g_rng >> 17; g_rng ^= g_rng << 5; return g_rng; }
// A wallet of payouts: two large coins somewhere in the list, the rest 0.0026 to about 1 DGB, more small than large.
static void wallet(size_t n)
{
    for (size_t i = 0; i < n; i++) {
        double x = (rnd() % 100000) / 100000.0;
        g_amt[i] = 260000 + (uint64_t)(x * x * 99000000.0);
    }
    if (n > 1000) { g_amt[417] = 2500000000000ull; g_amt[1203] = 900000000000ull; }
}
static size_t plan(size_t n) { return BRLegacySweepPlan(g_amt, n, RATE, g_txOf, g_fees, 64, g_work); }

static int desc(const void *a, const void *b)
{
    const uint64_t x = *(const uint64_t *)a, y = *(const uint64_t *)b;
    return (x < y) - (x > y);
}

// Every rule a plan of more than one transaction keeps; returns the coins left.
static size_t check(const char *c, size_t n, size_t txs)
{
    static uint64_t total[64], lo[64], hi[64];
    static size_t cnt[64];
    static uint64_t sorted[N_MAX];
    static size_t odd[64];
    size_t left = 0, taken = 0;
    uint64_t maxLeft = 0;

    memset(total, 0, sizeof(total)); memset(cnt, 0, sizeof(cnt)); memset(hi, 0, sizeof(hi)); memset(odd, 0, sizeof(odd));
    for (size_t i = 0; i < n; i++) if (g_txOf[i] != BR_LEGACY_SWEEP_PLAN_LEFT) sorted[taken++] = g_amt[i];
    qsort(sorted, taken, sizeof(*sorted), desc);
    for (size_t t = 0; t < 64; t++) lo[t] = UINT64_MAX;
    for (size_t i = 0; i < n; i++) {
        int32_t t = g_txOf[i];
        if (t == BR_LEGACY_SWEEP_PLAN_LEFT) { left++; if (g_amt[i] > maxLeft) maxLeft = g_amt[i]; continue; }
        if (t < 0 || (size_t)t >= txs) { failf(c, "coin %zu in transaction %d of %zu", i, t, txs); return left; }
        total[t] += g_amt[i]; cnt[t]++;
        if (g_amt[i] < lo[t]) lo[t] = g_amt[i];
        if (g_amt[i] > hi[t]) hi[t] = g_amt[i];
        size_t from = (size_t)t * 624, to = from + 623 < taken ? from + 623 : taken - 1;
        if (from >= taken || g_amt[i] > sorted[from] || g_amt[i] < sorted[to]) odd[t]++;
    }
    for (size_t t = 0; t < txs; t++) {
        uint64_t fee = 0;
        size_t est = 0;
        if (! cnt[t] || cnt[t] > 624) failf(c, "transaction %zu holds %zu coins", t, cnt[t]);
        if (BRLegacySweepFeeCheck(total[t], cnt[t], RATE, &est, &fee) != BR_LEGACY_SWEEP_FEE_CHECK_OK) failf(c, "the signer would refuse transaction %zu", t);
        if (est > TX_MAX_SIZE || fee != g_fees[t]) failf(c, "transaction %zu: estimate %zu, fee %llu, planned %llu", t, est, (unsigned long long)fee, (unsigned long long)g_fees[t]);
        if (odd[t] > (t ? 1 : txs - 1)) failf(c, "transaction %zu: %zu coins out of order", t, odd[t]);
        if (t == 0 && hi[0] != sorted[0]) failf(c, "the largest coin is not in the first transaction");
        if (left && t && lo[t] < maxLeft) failf(c, "a larger coin than one in transaction %zu was left", t);
    }
    return left;
}

static void stress(const char *dPhrase)
{
    const char *c = "stress";
    enum { COINS = 1612 };
    const char *hmac = BR_DERIVATION_HMAC_PHRASE;
    static uint8_t spk[2][64];
    size_t spkLen[2], txs;
    uint8_t sec[96], dspk[64];
    char hex[200], addr[2][100], dest[100];
    clock_t t0;
    jlong *planned;

    begin();
    HObj *s = NativeBridge_recoverySecretFromPhrase(ENV, NULL, hbytes(dPhrase, strlen(dPhrase)), NULL);
    memcpy(sec, s->data, 96);
    for (int f = 0; f < 2; f++) {
        HObj *a = NativeBridge_deriveAddresses(ENV, NULL, hbytes(sec, 96), hstr(hmac), hints(NULL, 0), 1, 0, f);
        strcpy(addr[f], ((HObj *)((jobject *)a->data)[0])->data);
        spkLen[f] = BRAddressScriptPubKey(spk[f], 64, addr[f]);
    }
    {   // the destination: another phrase's BIP84 address
        uint8_t seed[64];
        const uint32_t p[3] = { 84 | BIP32_HARD, 20 | BIP32_HARD, 0 | BIP32_HARD };
        char out[BR_RECOVERY_ADDRESS_SLOT];
        const char *w = "legal winner thank year wave sausage worth useful legal winner thank yellow";
        BRRecoveryMnemonicToSeed(seed, w, strlen(w), NULL, 0);
        BRRecoveryDeriveAddresses(out, 1, seed, 64, "Bitcoin seed", p, 3, 1, 0, 1);
        strcpy(dest, out);
        g_wallet_to = BRWalletNew(NULL, 0, BRBIP32MasterPubKeyBIP84(seed, sizeof(seed)));
        BRWalletSetHistoryComplete(g_wallet_to);
    }
    size_t dl = BRAddressScriptPubKey(dspk, 64, dest);
    printf("DEST "); for (size_t i = 0; i < dl; i++) printf("%02x", dspk[i]); printf("\n");

    wallet(COINS);
    static char ids[COINS][65];
    for (size_t i = 0; i < COINS; i++) {
        uint8_t id[32];
        uint32_t n = (uint32_t)(i / 2);   // two outputs of one transaction now and then
        int k = i >= COINS - 3;
        BRSHA256(id, &n, 4);
        for (int j = 0; j < 32; j++) sprintf(ids[i] + 2 * j, "%02x", id[j]);
        printf("COIN %s %zu %llu ", ids[i], i % 2, (unsigned long long)g_amt[i]);
        for (size_t j = 0; j < spkLen[k]; j++) printf("%02x", spk[k][j]);
        printf("\n");
    }
    HObj *am = hnew(H_INTS, COINS, sizeof(jlong));
    for (size_t i = 0; i < COINS; i++) ((jlong *)am->data)[i] = (jlong)g_amt[i];
    HObj *r = NativeBridge_legacySweepPlan(ENV, NULL, am, RATE);
    planned = r->data;
    txs = (size_t)planned[0];
    if (txs != 3) failf(c, "%zu transactions, expected 3", txs);
    for (size_t t = 0; t < txs; t++) {
        HObj *tx = hnew(H_OBJS, COINS, sizeof(jobject)), *sc = hnew(H_OBJS, COINS, sizeof(jobject));
        HObj *v = hnew(H_INTS, COINS, sizeof(jint)), *z = hnew(H_INTS, COINS, sizeof(jint)), *a = hnew(H_INTS, COINS, sizeof(jlong));
        jsize n = 0;
        for (size_t i = 0; i < COINS; i++) {
            if (planned[1 + txs + i] != (jlong)t) continue;
            int k = i >= COINS - 3;
            ((jobject *)tx->data)[n] = hstr(ids[i]);
            hex[0] = 0;
            for (size_t j = 0; j < spkLen[k]; j++) sprintf(hex + 2 * j, "%02x", spk[k][j]);
            ((jobject *)sc->data)[n] = hstr(hex);
            ((jint *)v->data)[n] = (jint)(i % 2);
            ((jlong *)a->data)[n] = (jlong)g_amt[i];
            n++;
        }
        tx->len = sc->len = v->len = z->len = a->len = n;
        t0 = clock();
        HObj *signedTx = NativeBridge_buildAndSignLegacySweep(ENV, NULL, hbytes(sec, 96), hstr(hmac), hints(NULL, 0), tx, v, a, z, z, sc, hstr(dest), RATE);
        printf("NOTE transaction %zu: %d inputs, signed in %.1f s with sanitizers\n", t, n, (double)(clock() - t0) / CLOCKS_PER_SEC);
        if (! signedTx) failf(c, "transaction %zu was not signed", t);
        else {
            const char *h = signedTx->data;
            size_t len = strlen(h) / 2;
            uint8_t *raw = malloc(len);
            BRTransaction *reg;
            UInt256 id;

            printf("TX stress_%zu %lld %s\n", t, (long long)planned[1 + t], h);
            // A second signature on the same coins is refused while the first is not registered (its claim stands).
            if (t == 0 && NativeBridge_buildAndSignLegacySweep(ENV, NULL, hbytes(sec, 96), hstr(hmac), hints(NULL, 0), tx, v, a, z, z, sc, hstr(addr[0]), RATE))
                failf(c, "the coins of a signed transaction were signed again");
            // Registered and released, as a send is; the next transaction is signed a second later.
            for (size_t j = 0; j < len; j++) { unsigned b; sscanf(h + 2 * j, "%2x", &b); raw[j] = (uint8_t)b; }
            reg = BRTransactionParseSigned(raw, len);
            id = reg ? reg->txHash : UINT256_ZERO;
            if (! reg || ! BRWalletRegisterTransaction(g_wallet_to, reg)) failf(c, "the wallet did not take transaction %zu", t);
            coin_reservation_release(id);
            free(raw);
            g_now += 1;
        }
    }
    if (g_wallet_to) { BRWalletFree(g_wallet_to); g_wallet_to = NULL; }
    end(c);
}

int main(void)
{
    size_t n, left;

    setvbuf(stdout, NULL, _IOLBF, 0);
    begin();
    wallet(624); g_amt[10] = 5; g_amt[11] = 16000;
    n = plan(624);
    if (n != 1) failf("one_as_ever", "%zu transactions", n);
    for (size_t i = 0; i < 624; i++) if (g_txOf[i] != 0) { failf("one_as_ever", "coin %zu was left or moved", i); break; }
    if (g_fees[0] != (44 + 160 * 624) * 100) failf("one_as_ever", "fee %llu", (unsigned long long)g_fees[0]);
    end("one_as_ever");

    begin();
    wallet(625);
    n = plan(625);
    if (n != 2) failf("at_625", "%zu transactions", n);
    if (n && check("at_625", 625, n) != 0) failf("at_625", "coins were left");
    if (BRLegacySweepPlanMaxInputs(RATE) != 624 || BRLegacySweepPlanMaxInputs(1000000) != 62) failf("at_625", "the most inputs: %zu, %zu", BRLegacySweepPlanMaxInputs(RATE), BRLegacySweepPlanMaxInputs(1000000));
    end("at_625");

    begin();
    wallet(1609);
    n = plan(1609);
    if (n != 3) failf("largest_first", "%zu transactions", n);
    if (g_txOf[417] != 0 || g_txOf[1203] != 0) failf("largest_first", "the large coins are not in the first transaction");
    check("largest_first", 1609, n);
    end("largest_first");

    begin();
    wallet(1609);
    g_amt[3] = 1; g_amt[700] = 16000; g_amt[701] = 16001;
    for (size_t i = 0; i < 1609; i++) if (g_amt[i] < 1000000 && i != 3 && i != 700 && i != 701) g_amt[i] += 1000000;
    n = plan(1609);
    left = check("uneconomic", 1609, n);
    if (g_txOf[3] != -1 || g_txOf[700] != -1) failf("uneconomic", "a coin worth no more than its fee was taken");
    if (g_txOf[701] == -1) failf("uneconomic", "a coin worth more than its fee was left");
    if (left != 2) failf("uneconomic", "%zu left, expected 2", left);
    end("uneconomic");

    begin();
    for (size_t i = 0; i < 1000; i++) g_amt[i] = (i % 10 < 7) ? 50000000 + i : 30000 + i;   // 700 good ones, 300 tiny
    n = plan(1000);
    left = check("trimmed", 1000, n);
    if (n != 2 || left != 0) failf("trimmed", "with room for all: %zu transactions, %zu left", n, left);
    for (size_t i = 0; i < 1000; i++) g_amt[i] = (i < 626) ? 50000000 + i : 30000 + i;
    g_amt[0] = g_amt[1] = 400000;
    n = plan(1000);
    left = check("trimmed", 1000, n);
    if (left == 0 || left >= 376) failf("trimmed", "%zu left", left);
    for (size_t i = 0; i < 1000; i++) if (g_amt[i] >= 400000 && g_txOf[i] == -1 && n < 2) { failf("trimmed", "coin %zu left", i); break; }
    end("trimmed");

    begin();
    for (size_t i = 0; i < 700; i++) g_amt[i] = 9000;
    if (plan(700) != 0) failf("nothing_worth", "a plan for 700 coins of 9,000");
    for (size_t i = 0; i < 700; i++) if (g_txOf[i] != -1) { failf("nothing_worth", "coin %zu is planned", i); break; }
    if (plan(3) != 0) failf("nothing_worth", "a plan for 3 coins of 9,000");
    if (plan(0) != 0) failf("nothing_worth", "a plan for no coins");
    end("nothing_worth");

    begin();
    wallet(700); g_amt[5] = 0;
    if (plan(700) != 1 || g_txOf[699] != 0 || g_fees[0] != 0) failf("undecidable", "a zero amount");
    wallet(700); g_amt[5] = (uint64_t)MAX_MONEY;
    if (plan(700) != 1 || g_txOf[699] != 0) failf("undecidable", "a total above MAX_MONEY");
    wallet(700);
    if (BRLegacySweepPlan(g_amt, 700, 99999, g_txOf, g_fees, 64, g_work) != 1 || BRLegacySweepPlan(g_amt, 700, 1000001, g_txOf, g_fees, 64, g_work) != 1 ||
        BRLegacySweepPlan(g_amt, 700, (uint64_t)-5, g_txOf, g_fees, 64, g_work) != 1) failf("undecidable", "a rate out of range");
    if (BRLegacySweepPlan(g_amt, 700, RATE, g_txOf, g_fees, 1, g_work) != 0) failf("undecidable", "a fee list too short");
    end("undecidable");

    begin();
    for (size_t k = 0; k < 2; k++) {
        const size_t count = k ? 20000 : 5000, want = (count - 1) / 624 + 1;
        wallet(count);
        n = plan(count);
        left = check("sizes", count, n);
        printf("NOTE %zu coins: %zu transactions, %zu left\n", count, n, left);
        if (n != want || left) failf("sizes", "%zu coins: %zu transactions, expected %zu; %zu left", count, n, want, left);
    }
    end("sizes");

    begin();
    wallet(1609); g_amt[9] = 100;
    n = plan(1609);
    {
        HObj *a = hnew(H_INTS, 1609, sizeof(jlong)), *r;
        for (size_t i = 0; i < 1609; i++) ((jlong *)a->data)[i] = (jlong)g_amt[i];
        r = NativeBridge_legacySweepPlan(ENV, NULL, a, RATE);
        if (! r || r->len != (jsize)(1 + n + 1609) || ((jlong *)r->data)[0] != (jlong)n) failf("bridge", "shape");
        else {
            for (size_t t = 0; t < n; t++) if (((jlong *)r->data)[1 + t] != (jlong)g_fees[t]) failf("bridge", "fee %zu", t);
            for (size_t i = 0; i < 1609; i++) if (((jlong *)r->data)[1 + n + i] != g_txOf[i]) { failf("bridge", "coin %zu", i); break; }
        }
        if (NativeBridge_legacySweepPlan(ENV, NULL, hnew(H_INTS, 0, sizeof(jlong)), RATE)) failf("bridge", "a plan for no coins");
    }
    end("bridge");

    stress("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about");
    printf(g_anyFail ? "SOME FAILED\n" : "ALL PASS\n");
    return g_anyFail;
}
