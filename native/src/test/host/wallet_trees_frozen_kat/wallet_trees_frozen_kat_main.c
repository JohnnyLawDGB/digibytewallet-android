// Host KAT: the answers of today's three-tree wallet, frozen.
//
// WHAT IT GUARDS. A wallet opened by the one recipe (BRWalletOpen.h: BIP84, the legacy m/0H tree,
// BIP86) gives, for a seed and a set of saved transactions, a fixed list of addresses in a fixed
// order, a fixed set of compact-filter elements, a fixed choice of coins and change address for a
// send, and fixed signed bytes. golden.txt holds those answers as produced by the core at
// c8befcb, BEFORE any change that adds key trees to the wallet. A core change that is meant to
// be inert for a wallet opened the old way must leave this suite green with golden.txt UNEDITED:
// a diff to golden.txt is a review stop, not a routine regeneration.
//
// WHAT IS FROZEN, per seed (four seeds: the two public BIP39 test phrases of
// derivation_profiles_kat, each with no passphrase and with "TREZOR"):
//
//   addr_list.{empty,loaded}        every address of BRWalletCopyAllAddrs, in order, plus the
//                                   derived/watched split, the count BRWalletAllAddrsCount gives,
//                                   and the Receive and change addresses. "empty" is the wallet
//                                   with no history; "loaded" is the wallet opened over a fixed
//                                   set of saved records paying addresses on each of the three
//                                   trees (some past the first gap window, so chains extend).
//   filter_elements.{empty,loaded}  BRWalletGetFilterElements: the element count, the byte total
//                                   and the SHA-256 of every element as (length byte, bytes), in
//                                   order. The digest freezes the bytes; the address list beside
//                                   it is what a reader diffs to find WHICH element moved.
//   selection                       the loaded wallet's balance and coin list, and for three send
//                                   amounts the inputs BRWalletCreateTransaction picks (in order)
//                                   and its outputs. Outputs are printed SORTED: the builder
//                                   shuffles them with a time-seeded rand(), so their order is not
//                                   an answer of the wallet and is not frozen.
//   signed_bytes                    raw bytes of transactions signed by BRWalletSignTransaction:
//                                   one P2WPKH input, one BIP84-key P2PKH input, one legacy m/0H
//                                   P2PKH input, one legacy m/0H P2WPKH input, one P2TR input,
//                                   one mixing the three ECDSA forms, one mixing all with P2TR.
//
// DETERMINISM, established by running (2026-12-01, core c8befcb), not assumed:
//   - ECDSA signatures repeat (RFC 6979 nonces).
//   - Schnorr/P2TR signatures ALSO repeat in this core: BRKeyTaprootSchnorrSign passes a NULL
//     aux_rand, which secp256k1 treats as 32 zero bytes. So the P2TR cases are frozen too. If a
//     later core randomizes the Schnorr nonce, the case `signatures_repeat_in_process` goes red
//     first and names the cause; the P2TR lines then have to leave the golden file by a reviewed
//     change, and the ECDSA lines stay.
//   Every signed transaction is built and signed TWICE in the process and the two byte strings
//   compared; run.sh also runs the binary twice (and once more without the sanitizer) and
//   requires identical documents.
//
// MODES
//   <binary> --generate          print the document (this is how golden.txt was made)
//   <binary> <path/golden.txt>   compare; prints RESULT <case> pass|fail per case, ALL PASS
//
// COMPARISON ARMS (run.sh builds each; the named case MUST fail against the committed golden
// file, which shows the comparison can see that kind of change):
//   -DFROZEN_SABOTAGE_ADDR_ORDER    two neighbouring addresses of the list change places
//   -DFROZEN_SABOTAGE_EXTRA_CHAIN   one chain is grown by 30 addresses after the open: the shape
//                                   of "a wallet opened the old way now derives more"
//   -DFROZEN_SABOTAGE_SIGNED_BYTES  one input of each signed transaction gets another sequence
//   -DFROZEN_SABOTAGE_SELECTION     the send is built at twice the fee rate
//
// THE SAME ANSWERS THROUGH THE ACCOUNT-TREE ENTRY POINT (added with the core's account trees;
// golden.txt is not touched by it). -DFROZEN_OPEN_THROUGH_ACCOUNTS_ZERO opens every wallet with
// BRWalletOpenWithAccounts(..., 0, <both account keys>) in place of BRWalletOpenFromSeed. A
// wallet opened with no account bit must be the frozen wallet, even when the caller hands over
// real account keys: run.sh requires that build green against the same golden.txt, and requires
// the core's -DACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED arm (accounts == 0 still installs the chains)
// to turn its address and filter cases red. run.sh skips both on a core that has no
// BRWalletOpenWithAccounts.
//
// No real wallet's phrase is here: both phrases are published BIP39 test vectors.

#define _GNU_SOURCE
#include "BRWalletOpen.h"
#include "BRWalletFilterElements.h"
#include "BRBIP39Mnemonic.h"
#include "BRKey.h"
#include "BRInt.h"
#include "BRTransaction.h"
#include "BRAddress.h"
#include "BRCrypto.h"
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct { const char *phrase, *passphrase; } SeedCase;

static const SeedCase SEEDS[] = {
    { "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", NULL },
    { "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", "TREZOR" },
    { "legal winner thank year wave sausage worth useful legal winner thank yellow", NULL },
    { "legal winner thank year wave sausage worth useful legal winner thank yellow", "TREZOR" },
};
#define N_SEEDS (sizeof(SEEDS)/sizeof(*SEEDS))

static FILE *g_doc;        // the document being produced
static int g_internalFail; // a step of the build itself did not work (never a comparison verdict)

static void emit(const char *section, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
static void emit(const char *section, const char *fmt, ...)
{
    va_list ap;

    fprintf(g_doc, "%s ", section);
    va_start(ap, fmt);
    vfprintf(g_doc, fmt, ap);
    va_end(ap);
    fputc('\n', g_doc);
}

static void hex(char *out, const uint8_t *in, size_t len)
{
    static const char d[] = "0123456789abcdef";

    for (size_t i = 0; i < len; i++) { out[2*i] = d[in[i] >> 4]; out[2*i + 1] = d[in[i] & 0xf]; }
    out[2*len] = '\0';
}

// ---- the addresses the fixed records pay: straight from the seed, not from the wallet ----------

typedef enum { TREE_BIP84, TREE_LEGACY, TREE_BIP86 } Tree;
typedef enum { ENC_P2PKH, ENC_P2WPKH, ENC_P2TR } Encoding;

static void derive(char *addr, size_t len, const UInt512 *seed, Tree tree, uint32_t chain, uint32_t index,
                   Encoding enc)
{
    BRKey key;

    if (tree == TREE_BIP84) BRBIP32PrivKeyBIP84(&key, seed->u8, sizeof(*seed), chain, index);
    else if (tree == TREE_BIP86) BRBIP32PrivKeyBIP86(&key, seed->u8, sizeof(*seed), chain, index);
    else BRBIP32PrivKey(&key, seed->u8, sizeof(*seed), chain, index);   // m/0H, "DigiByte seed"

    addr[0] = '\0';
    if (enc == ENC_P2PKH) BRKeyAddress(&key, addr, len);
    else if (enc == ENC_P2WPKH) BRKeySegwitAddress(&key, addr, len, 0);
    else BRKeyTaprootAddress(&key, addr, len);
    BRKeyClean(&key);
}

// The fixed saved records. One output each, paid from a prevout no wallet owns. Index 14 and 12
// are past the first gap window of 10 but inside the look-ahead, so a loaded wallet's chains
// are longer than an empty one's.
typedef struct { const char *name; Tree tree; uint32_t chain, index; Encoding enc; uint64_t amount; } Record;

static const Record RECORDS[] = {
    { "bip84_p2wpkh_ext_3",   TREE_BIP84,  0, 3,  ENC_P2WPKH, 150000000ULL },
    { "bip84_p2wpkh_ext_14",  TREE_BIP84,  0, 14, ENC_P2WPKH, 275000000ULL },
    { "bip84_p2pkh_ext_2",    TREE_BIP84,  0, 2,  ENC_P2PKH,  320000000ULL },
    { "bip84_p2wpkh_int_1",   TREE_BIP84,  1, 1,  ENC_P2WPKH, 41000000ULL },
    { "legacy_p2pkh_ext_5",   TREE_LEGACY, 0, 5,  ENC_P2PKH,  510000000ULL },
    { "legacy_p2wpkh_ext_7",  TREE_LEGACY, 0, 7,  ENC_P2WPKH, 63000000ULL },
    { "legacy_p2pkh_int_2",   TREE_LEGACY, 1, 2,  ENC_P2PKH,  77000000ULL },
    { "bip86_p2tr_ext_3",     TREE_BIP86,  0, 3,  ENC_P2TR,   880000000ULL },
    { "bip86_p2tr_int_12",    TREE_BIP86,  1, 12, ENC_P2TR,   99000000ULL },
};
#define N_RECORDS (sizeof(RECORDS)/sizeof(*RECORDS))

// Built through serialize + BRTransactionParseSigned, the reader the bridge's loader uses, so the
// record's hash is its real one.
static BRTransaction *saved_record(const char *addr, uint64_t amount, uint8_t tag)
{
    BRTransaction *tx = BRTransactionNew();
    UInt256 prev = UINT256_ZERO;
    uint8_t sig[72], script[128], buf[1024];
    size_t scriptLen, len;

    prev.u8[0] = tag;
    prev.u8[1] = 0x5a;
    prev.u8[31] = 0xf0;
    memset(sig, 0x01, sizeof(sig));
    BRTransactionAddInput(tx, prev, 0, 100000000000ULL, NULL, 0, sig, sizeof(sig), NULL, 0, TXIN_SEQUENCE);
    scriptLen = BRAddressScriptPubKey(script, sizeof(script), addr);
    if (scriptLen == 0) { BRTransactionFree(tx); return NULL; }
    BRTransactionAddOutput(tx, amount, script, scriptLen);
    len = BRTransactionSerialize(tx, buf, sizeof(buf));
    BRTransactionFree(tx);
    if (len == 0 || len > sizeof(buf)) return NULL;
    tx = BRTransactionParseSigned(buf, len);
    if (tx) {
        tx->blockHeight = 100 + tag;
        tx->timestamp = 1600000000 + 600*(uint32_t)tag;
    }
    return tx;
}

// How every wallet here is opened: the one recipe, or (see the header) the account-tree entry
// point with no account bit.
static BRWallet *open_wallet(const UInt512 *seed, BRTransaction *recs[], size_t n)
{
#ifdef FROZEN_OPEN_THROUGH_ACCOUNTS_ZERO
    BRMasterPubKey k44, k49;

    if (! BRWalletAccountKeysFromSeed(seed->u8, sizeof(*seed), BR_WALLET_ACCOUNTS_ALL, &k44, &k49)) return NULL;
    return BRWalletOpenWithAccounts(recs, n, BRWalletMasterKeysFromSeed(seed->u8, sizeof(*seed)), 0, &k44, &k49);
#else
    return BRWalletOpenFromSeed(seed->u8, sizeof(*seed), recs, n);
#endif
}

// ---- sections ----------------------------------------------------------------------------------

static void addr_list_section(const char *section, BRWallet *w)
{
    BRWalletAddrOrigins origins = { 0, 0 };
    size_t count = 0;
    BRAddress *addrs;

#ifdef FROZEN_SABOTAGE_EXTRA_CHAIN
    // Comparison arm only: a wallet that derives more than the frozen one did.
    BRWalletUnusedAddrs(w, NULL, SEQUENCE_GAP_LIMIT_EXTERNAL + 130, 0, 0);
#endif
    addrs = BRWalletCopyAllAddrs(w, &count, &origins);
    if (! addrs) { g_internalFail = 1; emit(section, "ERROR no address snapshot"); return; }
#ifdef FROZEN_SABOTAGE_ADDR_ORDER
    if (count > 41) { BRAddress t = addrs[40]; addrs[40] = addrs[41]; addrs[41] = t; }   // comparison arm only
#endif
    emit(section, "count %zu derived %zu watched %zu counted %zu", count, origins.derived, origins.watched,
         BRWalletAllAddrsCount(w));
    for (size_t i = 0; i < count; i++) emit(section, "%zu %s", i, addrs[i].s);
    free(addrs);

    BRAddress receive = BRWalletReceiveAddress(w, 1), change = BRWalletInternalChangeAddress(w);

    emit(section, "receive %s", receive.s);
    emit(section, "change %s", change.s);
}

static void filter_section(const char *section, BRWallet *w)
{
    BRWalletFilterElements *fe = BRWalletGetFilterElements(w);
    uint8_t *flat, md[32];
    char mdHex[65];
    size_t total = 0, off = 0;

    if (! fe) { g_internalFail = 1; emit(section, "ERROR no filter elements"); return; }
    for (size_t i = 0; i < fe->count; i++) total += 1 + fe->elementLens[i];
    flat = malloc(total ? total : 1);
    for (size_t i = 0; i < fe->count; i++) {
        if (fe->elementLens[i] > 255) g_internalFail = 1;
        flat[off++] = (uint8_t)fe->elementLens[i];
        memcpy(flat + off, fe->elements[i], fe->elementLens[i]);
        off += fe->elementLens[i];
    }
    BRSHA256(md, flat, total);
    hex(mdHex, md, sizeof(md));
    emit(section, "count %zu bytes %zu sha256 %s", fe->count, total - fe->count, mdHex);
    free(flat);
    BRWalletFilterElementsFree(fe);
}

static int cmp_lines(const void *a, const void *b)
{
    return strcmp(*(const char *const *)a, *(const char *const *)b);
}

static void selection_section(const char *section, BRWallet *w, const char *payTo)
{
    static const uint64_t AMOUNTS[] = { 30000000ULL, 600000000ULL, 2300000000ULL };
    size_t n = BRWalletUTXOs(w, NULL, 0);
    BRUTXO *utxos = calloc(n ? n : 1, sizeof(*utxos));

    n = BRWalletUTXOs(w, utxos, n);
    emit(section, "balance %llu coins %zu", (unsigned long long)BRWalletBalance(w), n);
    for (size_t i = 0; i < n; i++) {
        BRTransaction *t = BRWalletTransactionForHash(w, utxos[i].hash);

        emit(section, "coin %zu %s:%u %llu %s", i, u256hex(UInt256Reverse(utxos[i].hash)), utxos[i].n,
             (unsigned long long)(t ? t->outputs[utxos[i].n].amount : 0), t ? t->outputs[utxos[i].n].address : "?");
    }
    free(utxos);

#ifdef FROZEN_SABOTAGE_SELECTION
    BRWalletSetFeePerKb(w, 2*BRWalletFeePerKb(w));   // comparison arm only
#endif
    emit(section, "fee_per_kb %llu", (unsigned long long)BRWalletFeePerKb(w));

    for (size_t a = 0; a < sizeof(AMOUNTS)/sizeof(*AMOUNTS); a++) {
        BRTransaction *tx = BRWalletCreateTransaction(w, AMOUNTS[a], payTo);
        uint64_t in = 0, out = 0;

        if (! tx) { emit(section, "send %llu not_built", (unsigned long long)AMOUNTS[a]); continue; }
        for (size_t i = 0; i < tx->inCount; i++) {
            emit(section, "send %llu in %zu %s:%u %llu %s", (unsigned long long)AMOUNTS[a], i,
                 u256hex(UInt256Reverse(tx->inputs[i].txHash)), tx->inputs[i].index,
                 (unsigned long long)tx->inputs[i].amount, tx->inputs[i].address);
            in += tx->inputs[i].amount;
        }

        // the outputs, sorted: their order in the transaction is shuffled and is not an answer
        char *lines[8];
        size_t nl = 0;

        for (size_t i = 0; i < tx->outCount && nl < 8; i++) {
            const char *role = strcmp(tx->outputs[i].address, payTo) == 0 ? "payee" :
                               (BRWalletContainsAddress(w, tx->outputs[i].address) ? "change" : "other");

            if (asprintf(&lines[nl], "%s %llu %s", role, (unsigned long long)tx->outputs[i].amount,
                         tx->outputs[i].address) < 0) { g_internalFail = 1; break; }
            nl++;
            out += tx->outputs[i].amount;
        }
        qsort(lines, nl, sizeof(*lines), cmp_lines);
        for (size_t i = 0; i < nl; i++) {
            emit(section, "send %llu out %s", (unsigned long long)AMOUNTS[a], lines[i]);
            free(lines[i]);
        }
        emit(section, "send %llu fee %llu outputs %zu", (unsigned long long)AMOUNTS[a],
             (unsigned long long)(in - out), tx->outCount);
        BRTransactionFree(tx);
    }
}

// One signed transaction: the inputs spend the named fixed records, one output to payTo.
// Returns the malloc'd hex of the signed bytes, or NULL.
static char *sign_once(BRWallet *w, const UInt512 *seed, BRTransaction *recs[], const int which[], size_t n,
                       const char *payTo)
{
    BRTransaction *tx = BRTransactionNew();
    uint8_t script[128], buf[4096];
    uint64_t total = 0;
    size_t scriptLen, len;
    char *out = NULL;

    for (size_t i = 0; i < n; i++) {
        const BRTransaction *p = recs[which[i]];
        uint32_t sequence = TXIN_SEQUENCE;

#ifdef FROZEN_SABOTAGE_SIGNED_BYTES
        if (i == 0) sequence = TXIN_SEQUENCE - 1;   // comparison arm only
#endif
        BRTransactionAddInput(tx, p->txHash, 0, p->outputs[0].amount, p->outputs[0].script,
                              p->outputs[0].scriptLen, NULL, 0, NULL, 0, sequence);
        total += p->outputs[0].amount;
    }
    scriptLen = BRAddressScriptPubKey(script, sizeof(script), payTo);
    BRTransactionAddOutput(tx, total - 100000, script, scriptLen);

    if (BRWalletSignTransaction(w, tx, 0, seed->u8, sizeof(*seed)) == 1 && BRTransactionIsSigned(tx)) {
        len = BRTransactionSerialize(tx, buf, sizeof(buf));
        if (len > 0 && len <= sizeof(buf)) {
            out = malloc(2*len + 1);
            hex(out, buf, len);
        }
    }
    BRTransactionFree(tx);
    return out;
}

static int g_sigRepeat = 1;   // every signed transaction came out the same twice

static void signed_section(const char *section, BRWallet *w, const UInt512 *seed, BRTransaction *recs[],
                           const char *payTo)
{
    // indexes into RECORDS
    static const struct { const char *name; int which[5]; size_t n; } TXS[] = {
        { "p2wpkh",            { 0 }, 1 },
        { "bip84_p2pkh",       { 2 }, 1 },
        { "legacy_p2pkh",      { 4 }, 1 },
        { "legacy_p2wpkh",     { 5 }, 1 },
        { "p2tr",              { 7 }, 1 },
        { "mixed_ecdsa",       { 0, 2, 4 }, 3 },
        { "mixed_with_p2tr",   { 1, 6, 5, 8, 3 }, 5 },
    };

    for (size_t t = 0; t < sizeof(TXS)/sizeof(*TXS); t++) {
        char *a = sign_once(w, seed, recs, TXS[t].which, TXS[t].n, payTo);
        char *b = sign_once(w, seed, recs, TXS[t].which, TXS[t].n, payTo);

        if (! a || ! b) emit(section, "%s not_signed", TXS[t].name);
        else {
            if (strcmp(a, b) != 0) g_sigRepeat = 0;
            emit(section, "%s %s", TXS[t].name, a);
        }
        free(a);
        free(b);
    }
}

static void build_document(void)
{
    for (size_t s = 0; s < N_SEEDS; s++) {
        UInt512 seed = UINT512_ZERO, other = UINT512_ZERO;
        char section[64], payTo[96], addr[96];
        BRTransaction *recs[N_RECORDS];
        int built = 1;

        BRBIP39DeriveKey(seed.u8, SEEDS[s].phrase, SEEDS[s].passphrase);
        // the payee: an address of ANOTHER of the four seeds, so it is never this wallet's own
        BRBIP39DeriveKey(other.u8, SEEDS[(s + 1) % N_SEEDS].phrase, SEEDS[(s + 1) % N_SEEDS].passphrase);
        derive(payTo, sizeof(payTo), &other, TREE_BIP84, 0, 0, ENC_P2WPKH);

        // ---- no history ----
        BRWallet *w = open_wallet(&seed, NULL, 0);

        if (! w) { g_internalFail = 1; continue; }
        snprintf(section, sizeof(section), "s%zu.addr_list.empty", s);
        addr_list_section(section, w);
        snprintf(section, sizeof(section), "s%zu.filter_elements.empty", s);
        filter_section(section, w);
        BRWalletFree(w);

        // ---- opened over the fixed saved records ----
        for (size_t i = 0; i < N_RECORDS; i++) {
            derive(addr, sizeof(addr), &seed, RECORDS[i].tree, RECORDS[i].chain, RECORDS[i].index, RECORDS[i].enc);
            recs[i] = saved_record(addr, RECORDS[i].amount, (uint8_t)(i + 1));
            if (! recs[i]) built = 0;
        }
        if (! built) {
            g_internalFail = 1;
            for (size_t i = 0; i < N_RECORDS; i++) if (recs[i]) BRTransactionFree(recs[i]);
            continue;
        }

        w = open_wallet(&seed, recs, N_RECORDS);
        if (! w) {
            g_internalFail = 1;
            for (size_t i = 0; i < N_RECORDS; i++) BRTransactionFree(recs[i]);
            continue;
        }
        for (size_t i = 0; i < N_RECORDS; i++) {   // every record must have been kept, or the case is void
            if (BRWalletTransactionForHash(w, recs[i]->txHash) != recs[i]) g_internalFail = 1;
        }

        snprintf(section, sizeof(section), "s%zu.addr_list.loaded", s);
        addr_list_section(section, w);
        snprintf(section, sizeof(section), "s%zu.filter_elements.loaded", s);
        filter_section(section, w);
        snprintf(section, sizeof(section), "s%zu.signed_bytes", s);
        signed_section(section, w, &seed, recs, payTo);
        snprintf(section, sizeof(section), "s%zu.selection", s);
        selection_section(section, w, payTo);   // last: it may hand out a change address

        BRWalletFree(w);   // frees the kept records
        memset(&seed, 0, sizeof(seed));
    }
}

// ---- comparison --------------------------------------------------------------------------------

typedef struct { char **lines; size_t count; } Doc;

static Doc split(char *text)
{
    Doc d = { NULL, 0 };
    size_t cap = 0;

    for (char *p = text; p && *p; ) {
        char *nl = strchr(p, '\n');

        if (nl) *nl = '\0';
        if (*p && *p != '#') {
            if (d.count == cap) { cap = cap ? 2*cap : 1024; d.lines = realloc(d.lines, cap*sizeof(*d.lines)); }
            d.lines[d.count++] = p;
        }
        p = nl ? nl + 1 : NULL;
    }
    return d;
}

static size_t section_len(const char *line)
{
    const char *sp = strchr(line, ' ');

    return sp ? (size_t)(sp - line) : strlen(line);
}

static int g_failed;

static void result(const char *name, int pass, const char *detail)
{
    if (! pass) {
        printf("FAIL: %s%s%s\n", name, detail ? ": " : "", detail ? detail : "");
        g_failed = 1;
    }
    printf("RESULT %s %s\n", name, pass ? "pass" : "fail");
}

// Lines of `section` in a and in b must be the same sequence.
static void compare_section(const char *section, const Doc *got, const Doc *want)
{
    size_t gi = 0, wi = 0, len = strlen(section), seen = 0;
    char why[400] = "";
    int pass = 1;

    for (;;) {
        while (gi < got->count && (section_len(got->lines[gi]) != len || strncmp(got->lines[gi], section, len))) gi++;
        while (wi < want->count && (section_len(want->lines[wi]) != len || strncmp(want->lines[wi], section, len))) wi++;
        if (gi >= got->count && wi >= want->count) break;
        if (gi >= got->count || wi >= want->count) {
            snprintf(why, sizeof(why), "line %zu of the section: %s has more lines (%.120s)", seen,
                     gi >= got->count ? "golden.txt" : "this build",
                     gi >= got->count ? want->lines[wi] : got->lines[gi]);
            pass = 0;
            break;
        }
        if (strcmp(got->lines[gi], want->lines[wi]) != 0) {
            snprintf(why, sizeof(why), "line %zu of the section: this build `%.130s`, golden.txt `%.130s`", seen,
                     got->lines[gi] + len + 1, want->lines[wi] + len + 1);
            pass = 0;
            break;
        }
        gi++; wi++; seen++;
    }
    if (pass && seen == 0) { pass = 0; snprintf(why, sizeof(why), "no lines in either document"); }
    result(section, pass, pass ? NULL : why);
}

int main(int argc, char **argv)
{
    char *docText = NULL, *goldenText = NULL;
    size_t docLen = 0;

    if (argc != 2) { fprintf(stderr, "usage: %s --generate | <golden.txt>\n", argv[0]); return 2; }

    g_doc = open_memstream(&docText, &docLen);
    build_document();
    fclose(g_doc);

    if (strcmp(argv[1], "--generate") == 0) {
        if (g_internalFail || ! g_sigRepeat) {
            fprintf(stderr, "refusing to generate: %s\n",
                    g_internalFail ? "a build step failed" : "a signature did not repeat");
            return 1;
        }
        fputs("# wallet_trees_frozen_kat golden file. Generated by `wallet_trees_frozen_kat --generate`\n"
              "# at core c8befcb (2026-12-01), before any account-tree change. DO NOT EDIT OR REGENERATE\n"
              "# to make a core change pass: a wallet opened the old way must still give these answers.\n",
              stdout);
        fputs(docText, stdout);
        free(docText);
        return 0;
    }

    FILE *f = fopen(argv[1], "rb");

    if (! f) { fprintf(stderr, "cannot open %s\n", argv[1]); return 2; }
    fseek(f, 0, SEEK_END);
    long glen = ftell(f);
    fseek(f, 0, SEEK_SET);
    goldenText = malloc((size_t)glen + 1);
    if (fread(goldenText, 1, (size_t)glen, f) != (size_t)glen) { fprintf(stderr, "short read\n"); return 2; }
    goldenText[glen] = '\0';
    fclose(f);

    Doc got = split(docText), want = split(goldenText);

    result("document_built", ! g_internalFail, "a record, a wallet or a snapshot did not build");
    result("signatures_repeat_in_process", g_sigRepeat,
           "a transaction signed twice gave different bytes: the signer is no longer deterministic");

    static const char *KINDS[] = { "addr_list.empty", "filter_elements.empty", "addr_list.loaded",
                                   "filter_elements.loaded", "signed_bytes", "selection" };
    char section[64];

    for (size_t s = 0; s < N_SEEDS; s++) {
        for (size_t k = 0; k < sizeof(KINDS)/sizeof(*KINDS); k++) {
            snprintf(section, sizeof(section), "s%zu.%s", s, KINDS[k]);
            compare_section(section, &got, &want);
        }
    }

    // Nothing in either document may sit outside the sections compared above, and the two must be
    // the same length: a line the per-section walk never visits would be a hole in the gate.
    size_t expected = 0;
    int stray = 0;

    for (size_t i = 0; i < want.count; i++) {
        int known = 0;

        for (size_t s = 0; s < N_SEEDS && ! known; s++) {
            for (size_t k = 0; k < sizeof(KINDS)/sizeof(*KINDS) && ! known; k++) {
                snprintf(section, sizeof(section), "s%zu.%s", s, KINDS[k]);
                if (section_len(want.lines[i]) == strlen(section) &&
                    strncmp(want.lines[i], section, strlen(section)) == 0) known = 1;
            }
        }
        if (! known) stray = 1;
        expected++;
    }
    result("no_line_outside_a_section", ! stray && got.count == expected,
           "golden.txt and this build's document differ in length, or golden.txt has an unknown section");

    free(got.lines);
    free(want.lines);
    free(docText);
    free(goldenText);
    if (! g_failed) printf("ALL PASS\n");
    return g_failed ? 1 : 0;
}
