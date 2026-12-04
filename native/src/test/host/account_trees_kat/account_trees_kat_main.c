// Host KAT for the wallet's account trees (core: BRWallet.h BR_WALLET_ACCOUNT_*, BRWalletOpen.h
// BRWalletOpenWithAccounts).
//
// WHAT IT GATES. A wallet may carry two optional key trees beside its three: m/44'/20'/0' as P2PKH
// ("D..." addresses) and m/49'/20'/0' as P2SH-P2WPKH ("S..." addresses), the paths other wallet apps
// (Coinomi, Ledger, Trezor, Securus) keep coins on. With a tree installed its coins are credited,
// selected, signed and watched like any other; a wallet without one is unchanged
// (wallet_trees_frozen_kat holds that half against a golden file).
//
// ADDRESS VECTORS, FROM MORE THAN ONE SOURCE. A wrong root, coin type or version byte here would
// derive addresses no other wallet ever used, and every coin would stay invisible, so the addresses
// are held to three sources that share no code with each other:
//   1. bip_utils_vectors.txt  python bip_utils 2.12.1 (make_bip_utils_vectors.py): 50 receive and
//                             30 change addresses of each account for four seeds on mainnet, and
//                             for the first seed on testnet;
//   2. the core's own vectors/recovery-derivation/independent.txt (a standard-library Python
//                             model written for Recover funds; profiles 3 and 5, first 10 of each
//                             chain, four seeds);
//   3. account_model.py       a standard-library model written for this KAT (BIP39, BIP32, the two
//                             encodings; no elliptic-curve or encoding code shared with the core).
//                             run.sh runs it and requires its output to be the literals below.
// For "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon
// about", no passphrase, mainnet (P2PKH version 0x1e, P2SH version 0x3f):
//   m/44'/20'/0'/0/0  DG1KhhBKpsyWXTakHNezaDQ34focsXjN1i
//   m/44'/20'/0'/1/0  DRxxhYdXPMKL9y1kZpgLz1GJpaZ23bTcQE
//   m/49'/20'/0'/0/0  SQ9EXABrHztGgefL9aH3FyeRjowdjtLfn4
//   m/49'/20'/0'/1/0  SMYEz7jv2HpjqaGDM3JAATwXLXRpJi8iDw
// and on testnet (P2PKH 0x6f, P2SH 0xc4):
//   m/44'/20'/0'/0/0  mrPBTVKfLVWUmZsmGMdorNSm3Xg2XC54Mj
//   m/49'/20'/0'/0/0  2Mv6TUbqAizWoTJCrQNaRker4SuD6Gw8CjB
// Both phrases used are published BIP39 test vectors; no real wallet's phrase is here.
//
// HOW THE CASES ARE KEPT APART. The vector cases compare the wallet's chains with the files and
// literals. Every other case takes the addresses it pays from a second wallet of the same build
// (g_list, never registered with anything), so a build that derives the WRONG addresses still
// passes them: each comparison arm then turns red only the cases that are about its defect. The
// guard cases that need a signature the wallet signer is not the subject of (the gates, the
// DigiDollar fee) sign with keys the KAT derives itself.
//
// ARMS (run.sh builds each with AddressSanitizer and lists the cases each must turn red):
//   -DACCOUNT_KEYS_DIGIBYTE_ROOT_UNFIXED       the account keys under "DigiByte seed"
//   -DACCOUNT_P2SH_MAINNET_ONLY_UNFIXED        version 63 on testnet
//   -DACCOUNT_SIGN_KEYS_MISSING_UNFIXED        the signer collects no account key
//   -DACCOUNT_CHAINS_NOT_IN_ALLADDRS_UNFIXED   the rebuild of allAddrs leaves the account chains out
//   -DACCOUNT_COLLECT_TEN_SLOTS_UNFIXED        the collector's arrays at ten (a sanitizer report)
//   -DACCOUNT_KEYS_NO_ADDRGEN_BUMP_UNFIXED     an account chain grows without the stamp moving
//   -DACCOUNT_WINDOW_NOT_EXTENDED_UNFIXED      no register-time extension of the account window
//   -DACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED      accounts == 0 still installs the chains
//   -DACCOUNT_RECEIVE_UNCLAMPED_UNFIXED        BRWalletReceiveAddress passes types 3 and 4 through
//
// A CONVENTION, NOT A FINDING: the testnet version bytes here, 0x6f (P2PKH) and 0xc4 (P2SH), are
// the core's existing internal ones (BRAddress.h, BITCOIN_PUBKEY_ADDRESS_TEST and
// BITCOIN_SCRIPT_ADDRESS_TEST). The account chains follow them because an output's address is
// read with them; whether they are DigiByte testnet's real bytes is not this KAT's question.
//
// usage: account_trees_kat <bip_utils_vectors.txt> <core independent.txt> [--case <name>]

#define _GNU_SOURCE
#include "BRWalletOpen.h"
#include "BRWalletFilterElements.h"
#include "BRBIP39Mnemonic.h"
#include "BRKey.h"
#include "BRInt.h"
#include "BRTransaction.h"
#include "BRAddress.h"
#include "BRCrypto.h"
#include "BRNetwork.h"
#include "BRSendGate.h"
#include "BRDigiDollar.h"
#include "BRDigiAsset.h"
#include "BRDerivationProfiles.h"
#include "BRRecoveryDerive.h"
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define ALL BR_WALLET_ACCOUNTS_ALL
#define A44 BR_WALLET_ACCOUNT_COINOMI_44
#define A49 BR_WALLET_ACCOUNT_COINOMI_49
#define DGB 100000000ULL
#define H0 700000u
#define LIST_N 420   // how far the address lists reach on every account chain

typedef struct { const char *phrase, *passphrase; } SeedCase;

static const SeedCase SEEDS[] = {
    { "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", NULL },
    { "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", "TREZOR" },
    { "legal winner thank year wave sausage worth useful legal winner thank yellow", NULL },
    { "legal winner thank year wave sausage worth useful legal winner thank yellow", "TREZOR" },
};
#define N_SEEDS (sizeof(SEEDS)/sizeof(*SEEDS))

// The literals account_model.py must reproduce (run.sh compares). purpose, chain, address.
static const struct { uint32_t purpose, chain; const char *addr; } MODEL[] = {
    { 44, 0, "DG1KhhBKpsyWXTakHNezaDQ34focsXjN1i" },
    { 44, 1, "DRxxhYdXPMKL9y1kZpgLz1GJpaZ23bTcQE" },
    { 49, 0, "SQ9EXABrHztGgefL9aH3FyeRjowdjtLfn4" },
    { 49, 1, "SMYEz7jv2HpjqaGDM3JAATwXLXRpJi8iDw" },
};

// a script no wallet key has (P2WPKH of 20 bytes of 0x66), and its mainnet address
static const uint8_t kOther[22] = { 0x00, 0x14, 0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,
                                    0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66,0x66 };
static char g_otherAddr[96];

static const char *g_vectorsPath, *g_independentPath;
static UInt512 g_seed;          // seed 0
static uint32_t g_ts = 1784980000;
static uint8_t g_tag = 1;

// ---- reporting ---------------------------------------------------------------------------------

static int g_failed, g_caseFailed;

static int eq(const char *a, const char *b) { return a && b && strcmp(a, b) == 0; }
static char g_why[400];

static void ck(int cond, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
static void ck(int cond, const char *fmt, ...)
{
    va_list ap;

    if (cond || g_caseFailed) return;   // the first failure names the case's reason
    g_caseFailed = 1;
    va_start(ap, fmt);
    vsnprintf(g_why, sizeof(g_why), fmt, ap);
    va_end(ap);
}

// ---- wallets and address lists -----------------------------------------------------------------

static BRWallet *open_accounts(const UInt512 *seed, uint32_t accounts, BRTransaction *txs[], size_t n)
{
    BRMasterPubKey k44, k49;

    if (! BRWalletAccountKeysFromSeed(seed->u8, sizeof(*seed), accounts, &k44, &k49)) return NULL;
    return BRWalletOpenWithAccounts(txs, n, BRWalletMasterKeysFromSeed(seed->u8, sizeof(*seed)), accounts,
                                    &k44, &k49);
}

// The first LIST_N addresses of the four account chains, read from a wallet of this build that is
// used for nothing else. [type - 3][internal][index]
typedef struct { BRAddress a[2][2][LIST_N]; } AddrLists;

static int fill_lists(AddrLists *l, const UInt512 *seed)
{
    BRWallet *w = open_accounts(seed, ALL, NULL, 0);
    int ok = 1;

    if (! w) return 0;
    for (int type = 3; type <= 4; type++) {
        for (int internal = 0; internal <= 1; internal++) {
            if (BRWalletUnusedAddrs(w, l->a[type - 3][internal], LIST_N, internal, type) != LIST_N) ok = 0;
        }
    }
    BRWalletFree(w);
    return ok;
}

static AddrLists g_list;   // seed 0, mainnet

static int on_account_lists(const char *addr)
{
    for (int t = 0; t < 2; t++) for (int in = 0; in < 2; in++) for (int i = 0; i < LIST_N; i++) {
        if (strcmp(g_list.a[t][in][i].s, addr) == 0) return 1;
    }
    return 0;
}

// ---- transactions ------------------------------------------------------------------------------

// `amount` to a script, from a prevout nobody here holds. Built through serialize + the signed
// reader, so its hash is its real one. height TX_UNCONFIRMED for an unconfirmed one.
static BRTransaction *pay_script(const uint8_t *spk, size_t spkLen, uint64_t amount, uint32_t height)
{
    BRTransaction *tx = BRTransactionNew(), *parsed;
    UInt256 prev = UINT256_ZERO;
    uint8_t sig[72], buf[1024];
    size_t len;

    prev.u8[0] = g_tag++;
    prev.u8[1] = 0xa7;
    prev.u8[30] = (uint8_t)(g_ts & 0xff);
    memset(sig, 0x01, sizeof(sig));
    BRTransactionAddInput(tx, prev, 0, 1000*DGB, NULL, 0, sig, sizeof(sig), NULL, 0, TXIN_SEQUENCE);
    BRTransactionAddOutput(tx, amount, spk, spkLen);
    len = BRTransactionSerialize(tx, buf, sizeof(buf));
    BRTransactionFree(tx);
    parsed = (len > 0 && len <= sizeof(buf)) ? BRTransactionParseSigned(buf, len) : NULL;
    if (parsed) {
        parsed->blockHeight = height;
        parsed->timestamp = (height == TX_UNCONFIRMED) ? 0 : g_ts++;
    }
    return parsed;
}

static BRTransaction *pay(const char *addr, uint64_t amount, uint32_t height)
{
    uint8_t spk[64];
    size_t len = BRAddressScriptPubKey(spk, sizeof(spk), addr);

    return len ? pay_script(spk, len, amount, height) : NULL;
}

// Registers a caller-owned object; releases it when the wallet did not take it.
static BRWalletRegisterOutcome reg(BRWallet *w, BRTransaction *tx, BRWalletRegisterCheck mode)
{
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;

    if (! tx) return held;
    BRWalletRegisterTransactionOutcome(w, tx, mode, &held);
    if (! BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(tx);
    return held;
}

// A confirmed coin on `addr`. Returns the wallet's record, or NULL when the wallet did not keep it.
static BRTransaction *coin(BRWallet *w, const char *addr, uint64_t amount, uint32_t height)
{
    BRTransaction *tx = pay(addr, amount, height);

    return (tx && reg(w, tx, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT) ? tx : NULL;
}

// One key the KAT derives itself: purpose 84, 86, 44 or 49.
typedef struct { uint32_t purpose, chain, index; } KeySpec;

static void known_key(BRKey *key, const KeySpec *s)
{
    if (s->purpose == 84) BRBIP32PrivKeyBIP84(key, g_seed.u8, sizeof(g_seed), s->chain, s->index);
    else if (s->purpose == 86) BRBIP32PrivKeyBIP86(key, g_seed.u8, sizeof(g_seed), s->chain, s->index);
    else BRBIP32PrivKeyListAccount(key, 1, g_seed.u8, sizeof(g_seed), s->purpose, s->chain, &s->index);
}

static int sign_known(BRTransaction *tx, const KeySpec specs[], size_t n)
{
    BRKey keys[8];
    int r;

    if (n > 8) return 0;
    for (size_t i = 0; i < n; i++) known_key(&keys[i], &specs[i]);
    r = BRTransactionSign(tx, 0, keys, n);
    for (size_t i = 0; i < n; i++) BRKeyClean(&keys[i]);
    return r && BRTransactionIsSigned(tx);
}

// A spend of coins[i]:0 to kOther, unsigned, unconfirmed.
static BRTransaction *spend_of(BRTransaction *const coins[], size_t n, uint64_t fee)
{
    BRTransaction *tx = BRTransactionNew();
    uint64_t total = 0;

    for (size_t i = 0; i < n; i++) {
        BRTransactionAddInput(tx, coins[i]->txHash, 0, coins[i]->outputs[0].amount, coins[i]->outputs[0].script,
                              coins[i]->outputs[0].scriptLen, NULL, 0, NULL, 0, TXIN_SEQUENCE);
        total += coins[i]->outputs[0].amount;
    }
    BRTransactionAddOutput(tx, total - fee, kOther, sizeof(kOther));
    tx->blockHeight = TX_UNCONFIRMED;
    tx->timestamp = g_ts++;
    return tx;
}

// Every input verifies against the prevout the wallet holds for it (the signer's view, as the
// wallet's own check builds it).
static int inputs_verify(BRWallet *w, const BRTransaction *tx)
{
    BRTransaction *t = BRTransactionCopy(tx);
    int r = 1;

    for (size_t k = 0; k < t->inCount; k++) {
        BRTransaction *p = BRWalletTransactionForHash(w, t->inputs[k].txHash);
        uint32_t n = t->inputs[k].index;

        if (! p || n >= p->outCount) { r = 0; break; }
        BRTxInputSetScript(&t->inputs[k], p->outputs[n].script, p->outputs[n].scriptLen);
        t->inputs[k].amount = p->outputs[n].amount;
    }
    for (size_t i = 0; r && i < t->inCount; i++) r = BRTransactionVerifyInput(t, i);
    BRTransactionFree(t);
    return r;
}

static void bip84_addr(char *out, size_t len, uint32_t chain, uint32_t index)
{
    BRKey key;

    BRBIP32PrivKeyBIP84(&key, g_seed.u8, sizeof(g_seed), chain, index);
    BRKeySegwitAddress(&key, out, len, 0);
    BRKeyClean(&key);
}

// ---- vector files ------------------------------------------------------------------------------

static char *slurp(const char *path)
{
    FILE *f = fopen(path, "rb");
    char *text;
    long len;

    if (! f) return NULL;
    fseek(f, 0, SEEK_END);
    len = ftell(f);
    fseek(f, 0, SEEK_SET);
    text = malloc((size_t)len + 1);
    if (fread(text, 1, (size_t)len, f) != (size_t)len) { free(text); fclose(f); return NULL; }
    text[len] = '\0';
    fclose(f);
    return text;
}

// THE COUNTS HERE. A tree installs its window (50 receive, 30 change) plus the look-ahead cushion of
// SEQUENCE_ACCOUNT_LOOKAHEAD (100): 150 receive and 130 change addresses, 280 per tree, 560 for
// both. (Before the cushion existed these were 50, 30, 80 and 160.) Use extends by the bare window.
//
// The account chains of a wallet, as the last 560 derived addresses of its snapshot:
// BIP44 internal (30), BIP44 external (50), BIP49 internal (30), BIP49 external (50).
// Returns the address at (purpose, chain, index) or NULL.
static const char *chain_addr(const BRAddress *addrs, size_t derived, uint32_t purpose, uint32_t chain, uint32_t index)
{
    size_t base = derived - 560, off;

    if (derived < 560) return NULL;
    if (purpose == 44) off = chain ? 0 : 130;
    else off = chain ? 280 : 410;
    if (index >= (chain ? 130u : 150u)) return NULL;
    return addrs[base + off + index].s;
}

// Compares the wallet of seed `s` on the current network against every matching line of the
// bip_utils file ("acct s purpose net chain index addr") and, on mainnet, of the core's independent
// file ("indep s profile format chain index addr", profile 3 format 0 and profile 5 format 2).
static void compare_vectors(size_t s, const char *net, size_t *compared, size_t *comparedIndep)
{
    UInt512 seed = UINT512_ZERO;
    BRWalletAddrOrigins origins = { 0, 0 };
    size_t count = 0;
    char *text, *line, *save = NULL;

    BRBIP39DeriveKey(seed.u8, SEEDS[s].phrase, SEEDS[s].passphrase);
    BRWallet *w = open_accounts(&seed, ALL, NULL, 0);

    ck(w != NULL, "seed %zu: the wallet did not open with both accounts", s);
    if (! w) return;
    BRAddress *addrs = BRWalletCopyAllAddrs(w, &count, &origins);

    ck(addrs != NULL && origins.derived >= 560, "seed %zu: no snapshot", s);
    if (addrs) {
        text = slurp(g_vectorsPath);
        ck(text != NULL, "cannot read %s", g_vectorsPath);
        for (line = text ? strtok_r(text, "\n", &save) : NULL; line; line = strtok_r(NULL, "\n", &save)) {
            unsigned vs, purpose, chain, index;
            char vnet[8], addr[96];

            if (sscanf(line, "acct %u %u %7s %u %u %95s", &vs, &purpose, vnet, &chain, &index, addr) != 6) continue;
            if (vs != s || strcmp(vnet, net) != 0) continue;
            const char *got = chain_addr(addrs, origins.derived, purpose, chain, index);

            ck(got && strcmp(got, addr) == 0, "seed %zu %s m/%u'/20'/0'/%u/%u: wallet %s, bip_utils %s", s, net,
               purpose, chain, index, got ? got : "<none>", addr);
            (*compared)++;
        }
        free(text);

        text = (strcmp(net, "main") == 0) ? slurp(g_independentPath) : NULL;
        ck(text != NULL || strcmp(net, "main") != 0, "cannot read %s", g_independentPath);
        for (line = text ? strtok_r(text, "\n", &save) : NULL; line; line = strtok_r(NULL, "\n", &save)) {
            unsigned vs, profile, format, chain, index;
            char addr[96];

            if (sscanf(line, "indep %u %u %u %u %u %95s", &vs, &profile, &format, &chain, &index, addr) != 6) continue;
            if (vs != s || ! ((profile == 3 && format == 0) || (profile == 5 && format == 2))) continue;
            const char *got = chain_addr(addrs, origins.derived, profile == 3 ? 44 : 49, chain, index);

            ck(got && strcmp(got, addr) == 0, "seed %zu m/%u'/20'/0'/%u/%u: wallet %s, the core's independent file %s",
               s, profile == 3 ? 44u : 49u, chain, index, got ? got : "<none>", addr);
            (*comparedIndep)++;
        }
        free(text);
        free(addrs);
    }
    BRWalletFree(w);
}

// ---- cases -------------------------------------------------------------------------------------

static void addresses_match_independent_vectors(void)
{
    size_t compared = 0, indep = 0;

    for (size_t s = 0; s < N_SEEDS; s++) compare_vectors(s, "main", &compared, &indep);
    // not vacuous: 4 seeds x (50 + 30) x 2 accounts from bip_utils, 4 x 10 x 2 chains x 2 from the core's file
    ck(compared == 640, "%zu bip_utils lines compared, 640 expected", compared);
    ck(indep == 160, "%zu lines of the core's independent file compared, 160 expected", indep);
}

static void addresses_match_python_model(void)
{
    for (size_t i = 0; i < sizeof(MODEL)/sizeof(*MODEL); i++) {
        const char *got = g_list.a[MODEL[i].purpose == 44 ? 0 : 1][MODEL[i].chain][0].s;

        ck(strcmp(got, MODEL[i].addr) == 0, "m/%u'/20'/0'/%u/0: wallet %s, the model's literal %s", MODEL[i].purpose,
           MODEL[i].chain, got, MODEL[i].addr);
    }
}

static void testnet_addresses_match_independent_vectors(void)
{
    size_t compared = 0, indep = 0;

    BRSetNetwork(1);
    compare_vectors(0, "test", &compared, &indep);
    BRSetNetwork(0);
    ck(compared == 160, "%zu bip_utils testnet lines compared, 160 expected", compared);
}

// On testnet the BIP49 chain address must be the address the wallet reads off an output that pays
// it (version 196), or no coin is ever credited.
static void testnet_p2sh_form_matches_output_address(void)
{
    AddrLists *tl = calloc(1, sizeof(*tl));
    uint8_t redeem[22], script[23];
    char fromScript[96] = "";
    KeySpec ks = { 49, 0, 0 };
    UInt160 pkh, sh;
    BRKey key;

    BRSetNetwork(1);
    ck(fill_lists(tl, &g_seed), "the testnet address lists did not build");
    known_key(&key, &ks);
    pkh = BRKeyHash160(&key);
    BRKeyClean(&key);
    redeem[0] = 0x00; redeem[1] = 0x14; memcpy(&redeem[2], &pkh, 20);
    BRHash160(&sh, redeem, sizeof(redeem));
    script[0] = OP_HASH160; script[1] = 20; memcpy(&script[2], &sh, 20); script[22] = OP_EQUAL;
    BRAddressFromScriptPubKey(fromScript, sizeof(fromScript), script, sizeof(script));

    ck(fromScript[0] == '2', "a testnet P2SH output's address starts with 2 (%s)", fromScript);
    ck(strcmp(tl->a[1][0][0].s, fromScript) == 0, "chain address %s, the address read off the output %s",
       tl->a[1][0][0].s, fromScript);

    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);

    ck(w != NULL, "the testnet wallet did not open");
    if (w) {
        ck(reg(w, pay_script(script, sizeof(script), 3*DGB, H0), BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT,
           "a payment to the testnet BIP49 script was not kept");
        ck(BRWalletBalance(w) == 3*DGB, "balance %llu after a 3 DGB payment to the BIP49 script",
           (unsigned long long)BRWalletBalance(w));
        // the BIP44 chain on testnet, for completeness: version 111
        ck(tl->a[0][0][0].s[0] == 'm' || tl->a[0][0][0].s[0] == 'n', "a testnet BIP44 address starts with m or n (%s)",
           tl->a[0][0][0].s);
        ck(coin(w, tl->a[0][0][0].s, 2*DGB, H0 + 1) != NULL && BRWalletBalance(w) == 5*DGB,
           "a payment to the testnet BIP44 address was not credited");
        BRWalletFree(w);
    }
    BRSetNetwork(0);
    free(tl);
}

// The chain encoder and the Recover-funds scan encoder give the same bytes on mainnet.
static void p2sh_encoder_equals_scan_encoder_on_mainnet(void)
{
    for (uint32_t i = 0; i < 10; i++) {
        KeySpec ks = { 49, i & 1, i };
        char a[BR_RECOVERY_ADDRESS_SLOT] = "", b[BR_RECOVERY_ADDRESS_SLOT] = "";
        BRKey key;

        known_key(&key, &ks);
        ck(BRKeyP2SHSegwitAddress(&key, a, sizeof(a)) > 0, "index %u: the chain encoder wrote nothing", i);
        ck(BRRecoveryAddressForKey(&key, BR_DERIVATION_FORMAT_P2SH_P2WPKH, b, sizeof(b)) == 1,
           "index %u: the scan encoder wrote nothing", i);
        ck(strcmp(a, b) == 0 && a[0] == 'S', "index %u: chain encoder %s, scan encoder %s", i, a, b);
        BRKeyClean(&key);
    }
}

// A coin on one account chain: credited, selected, signed by the wallet, every input verified, and
// the signed spend accepted by the wallet's own checked registration.
static void coin_case(int type, int internal, size_t scriptLen)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    char change[96];

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    BRTransaction *c = coin(w, g_list.a[type - 3][internal][2].s, 5*DGB, H0);

    BRWalletSetBlockHeight(w, H0 + 50);
    ck(c != NULL, "a payment to account address %s was not kept", g_list.a[type - 3][internal][2].s);
    if (c) {
        ck(c->outputs[0].scriptLen == scriptLen, "the coin's script is %zu bytes, %zu expected", c->outputs[0].scriptLen,
           scriptLen);
        ck(BRWalletBalance(w) == 5*DGB, "balance %llu, 5 DGB expected", (unsigned long long)BRWalletBalance(w));
        ck(BRWalletAccountsBalance(w) == 5*DGB, "accounts balance %llu, 5 DGB expected",
           (unsigned long long)BRWalletAccountsBalance(w));

        BRTransaction *tx = BRWalletCreateTransaction(w, 2*DGB, g_otherAddr);

        ck(tx != NULL, "no send was built from the account coin");
        if (tx) {
            ck(tx->inCount == 1 && UInt256Eq(tx->inputs[0].txHash, c->txHash), "the send does not spend the account coin");
            ck(BRWalletSignTransaction(w, tx, 0, g_seed.u8, sizeof(g_seed)) == 1 && BRTransactionIsSigned(tx),
               "BRWalletSignTransaction did not sign the account coin's input");
            ck(inputs_verify(w, tx), "a signed input does not verify");
            bip84_addr(change, sizeof(change), 1, 0);
            int changeSeen = 0;

            for (size_t i = 0; i < tx->outCount; i++) if (strcmp(tx->outputs[i].address, change) == 0) changeSeen = 1;
            ck(tx->outCount == 2 && changeSeen, "the change is not on m/84'/20'/0'/1/0 (%s)", change);
            tx->blockHeight = TX_UNCONFIRMED;
            tx->timestamp = g_ts++;
            // the wallet's own judgement of the signature (a relayed spend of a wallet coin)
            if (! g_caseFailed) {
                BRWalletRegisterOutcome o = reg(w, tx, BR_WALLET_REGISTER_CHECKED);

                ck(o == BR_WALLET_REGISTER_KEPT, "the signed spend was not accepted by the checked registration");
                ck(BRWalletAccountsBalance(w) == 0, "the account coin is still counted after its spend");
                tx = NULL;   // reg kept or released it
            }
            if (tx) BRTransactionFree(tx);
        }
    }
    BRWalletFree(w);
}

static void coin_on_44_credited_selected_signed_verified(void) { coin_case(3, 0, 25); }
static void coin_on_49_credited_selected_signed_verified(void) { coin_case(4, 0, 23); }
// the same on the CHANGE chains (m/purpose'/20'/0'/1/2): the signer's internal key lists
static void coin_on_44_change_chain_signed_verified(void) { coin_case(3, 1, 25); }
static void coin_on_49_change_chain_signed_verified(void) { coin_case(4, 1, 23); }

// One transaction with a P2WPKH, a P2TR and a coin on each of the four account chains (BIP44 and
// BIP49, receive and change) signs in one BRWalletSignTransaction call.
static void mixed_tree_transaction_signs_in_one_call(void)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    BRTransaction *c[6];
    BRAddress a84, a86;

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    BRWalletUnusedAddrs(w, &a84, 1, 0, 1);
    BRWalletUnusedAddrs(w, &a86, 1, 0, 2);
    c[0] = coin(w, a84.s, 1*DGB, H0);
    c[1] = coin(w, g_list.a[0][0][1].s, 2*DGB, H0 + 1);   // BIP44 receive 1
    c[2] = coin(w, g_list.a[1][1][3].s, 3*DGB, H0 + 2);   // BIP49 change 3
    c[3] = coin(w, a86.s, 4*DGB, H0 + 3);
    c[4] = coin(w, g_list.a[0][1][4].s, 5*DGB, H0 + 4);   // BIP44 change 4
    c[5] = coin(w, g_list.a[1][0][6].s, 6*DGB, H0 + 5);   // BIP49 receive 6
    ck(c[0] && c[1] && c[2] && c[3] && c[4] && c[5], "a coin was not kept");
    if (c[0] && c[1] && c[2] && c[3] && c[4] && c[5]) {
        ck(c[0]->outputs[0].scriptLen == 22 && c[1]->outputs[0].scriptLen == 25 && c[2]->outputs[0].scriptLen == 23 &&
           c[3]->outputs[0].scriptLen == 34 && c[4]->outputs[0].scriptLen == 25 && c[5]->outputs[0].scriptLen == 23,
           "the coins are not the four script forms");
        ck(BRWalletBalance(w) == 21*DGB && BRWalletAccountsBalance(w) == 16*DGB, "balance %llu (accounts %llu)",
           (unsigned long long)BRWalletBalance(w), (unsigned long long)BRWalletAccountsBalance(w));

        BRTransaction *tx = spend_of(c, 6, 100000);

        ck(BRWalletSignTransaction(w, tx, 0, g_seed.u8, sizeof(g_seed)) == 1 && BRTransactionIsSigned(tx),
           "BRWalletSignTransaction did not sign all six inputs");
        ck(inputs_verify(w, tx), "a signed input does not verify");
        BRTransactionFree(tx);
    }
    BRWalletFree(w);
}

// A chain moved by growing past its allocation is still in the address set, and its coins still count.
static void chain_grown_past_first_allocation_still_credited(void)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    BRAddress a84;

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    ck(coin(w, g_list.a[0][0][0].s, 2*DGB, H0) != NULL, "the BIP44 coin was not kept");
    ck(coin(w, g_list.a[1][0][1].s, 3*DGB, H0 + 1) != NULL, "the BIP49 coin was not kept");

    // grow every account chain far past its first allocation (150 and 130 slots), so each array moves
    for (int type = 3; type <= 4; type++) {
        for (int internal = 0; internal <= 1; internal++) BRWalletUnusedAddrs(w, NULL, 400, internal, type);
    }
    // and force a balance rebuild: a plain coin on the wallet's own tree
    BRWalletUnusedAddrs(w, &a84, 1, 0, 1);
    ck(coin(w, a84.s, 1*DGB, H0 + 2) != NULL, "the BIP84 coin was not kept");

    ck(BRWalletContainsAddress(w, g_list.a[0][0][0].s) && BRWalletContainsAddress(w, g_list.a[1][0][1].s),
       "an account address left the address set when its chain moved");
    ck(BRWalletContainsAddress(w, g_list.a[0][1][5].s) && BRWalletContainsAddress(w, g_list.a[1][1][5].s) &&
       BRWalletContainsAddress(w, g_list.a[0][0][390].s) && BRWalletContainsAddress(w, g_list.a[1][0][390].s),
       "an account address is missing from the address set after growth");
    ck(BRWalletBalance(w) == 6*DGB, "balance %llu after the chains moved, 6 DGB expected",
       (unsigned long long)BRWalletBalance(w));
    ck(BRWalletAccountsBalance(w) == 5*DGB, "accounts balance %llu, 5 DGB expected",
       (unsigned long long)BRWalletAccountsBalance(w));
    BRWalletFree(w);
}

// The collector lists the four account chains after everything else, and their scripts are
// compact-filter elements. Under the ten-slot arm this is where the sanitizer reports.
static void collector_lists_fourteen_chains(void)
{
    BRWallet *plain = BRWalletOpenFromSeed(g_seed.u8, sizeof(g_seed), NULL, 0);
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    BRWalletAddrOrigins op = { 0, 0 }, ow = { 0, 0 };
    size_t np = 0, nw = 0;

    ck(plain != NULL && w != NULL, "a wallet did not open");
    if (plain && w) {
        BRAddress *ap = BRWalletCopyAllAddrs(plain, &np, &op), *aw = BRWalletCopyAllAddrs(w, &nw, &ow);

        ck(ap && aw, "no snapshot");
        if (ap && aw) {
            ck(ow.derived == op.derived + 560 && nw == np + 560, "derived %zu with accounts, %zu without: 560 more expected",
               ow.derived, op.derived);
            ck(BRWalletAllAddrsCount(w) == nw, "the count and the snapshot disagree");
            ck(memcmp(ap, aw, np*sizeof(*ap)) == 0, "the addresses before the account chains differ from a plain wallet's");
            for (uint32_t i = 0; i < 50; i++) {
                ck(eq(chain_addr(aw, ow.derived, 44, 0, i), g_list.a[0][0][i].s), "BIP44 receive %u out of place", i);
                ck(eq(chain_addr(aw, ow.derived, 49, 0, i), g_list.a[1][0][i].s), "BIP49 receive %u out of place", i);
            }
            for (uint32_t i = 0; i < 30; i++) {
                ck(eq(chain_addr(aw, ow.derived, 44, 1, i), g_list.a[0][1][i].s), "BIP44 change %u out of place", i);
                ck(eq(chain_addr(aw, ow.derived, 49, 1, i), g_list.a[1][1][i].s), "BIP49 change %u out of place", i);
            }

            BRWalletFilterElements *fe = BRWalletGetFilterElements(w);
            BRWalletFilterElementsStats st;

            ck(fe != NULL && fe->count == nw, "filter elements %zu, addresses %zu", fe ? fe->count : 0, nw);
            if (fe && fe->count == nw) {
                size_t i44 = ow.derived - 560 + 130, i49 = ow.derived - 560 + 410;   // first receive of each

                ck(fe->elementLens[i44] == 25 && fe->elements[i44][0] == OP_DUP, "the BIP44 element is not a P2PKH script");
                ck(fe->elementLens[i49] == 23 && fe->elements[i49][0] == OP_HASH160, "the BIP49 element is not a P2SH script");
                ck(BRWalletFilterElementsGetStats(w, &st) && st.dropped == 0, "an address was dropped from the elements");
            }
            BRWalletFilterElementsFree(fe);
        }
        free(ap);
        free(aw);
    }
    if (plain) BRWalletFree(plain);
    if (w) BRWalletFree(w);
}

// A wallet opened the plain way lists no account chain (the guard the ten-slot arm keeps green).
static void accounts_off_lists_no_account_chain(void)
{
    BRWallet *w = BRWalletOpenFromSeed(g_seed.u8, sizeof(g_seed), NULL, 0);
    BRAddress a;

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    ck(BRWalletAccounts(w) == 0 && BRWalletAccountsBalance(w) == 0, "a plain wallet reports an account tree");
    ck(BRWalletUnusedAddrs(w, &a, 1, 0, 3) == 0 && BRWalletUnusedAddrs(w, &a, 1, 1, 4) == 0,
       "a plain wallet derived an account address");
    ck(! BRWalletContainsAddress(w, g_list.a[0][0][0].s) && ! BRWalletContainsAddress(w, g_list.a[1][0][0].s),
       "a plain wallet contains an account address");
    ck(BRWalletAllAddrsCount(w) > 1000, "the plain wallet lists %zu addresses", BRWalletAllAddrsCount(w));
    BRWalletFree(w);
}

// Every append to an account chain moves the address-set stamp.
static void append_bumps_addr_gen(void)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    for (int type = 3; type <= 4; type++) {
        uint64_t g0 = 0, g1 = 0;
        size_t c0 = 0, c1 = 0;

        BRWalletAddrSetKey(w, &g0, &c0);
        BRWalletUnusedAddrs(w, NULL, SEQUENCE_GAP_LIMIT_INTERNAL_ACCOUNT + SEQUENCE_ACCOUNT_LOOKAHEAD + 7, 1, type);
        BRWalletAddrSetKey(w, &g1, &c1);
        ck(c1 == c0 + 7, "type %d: the chain grew by %zu, 7 expected", type, c1 - c0);
        ck(g1 != g0, "type %d: the address set grew and the stamp did not move", type);
    }
    BRWalletFree(w);
}

// A payment 60 past the first window is seen, because each use moves the window on. The wallet
// under test is never asked for addresses here: only registrations extend it.
static void payment_60_past_window_is_seen(void)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    for (int t = 0; t < 2; t++) {
        // installed: receive 0..149 (window 50 + cushion 100), change 0..129
        ck(BRWalletContainsAddress(w, g_list.a[t][0][149].s) && ! BRWalletContainsAddress(w, g_list.a[t][0][150].s),
           "type %d: the installed receive chain is not indices 0..149", t + 3);
        ck(! BRWalletContainsAddress(w, g_list.a[t][0][190].s), "index 190 is inside the installed chain");
        ck(coin(w, g_list.a[t][0][145].s, 1*DGB, H0) != NULL, "type %d: the payment to index 145 was not kept", t + 3);
        ck(BRWalletContainsAddress(w, g_list.a[t][0][195].s) && ! BRWalletContainsAddress(w, g_list.a[t][0][196].s),
           "type %d: after index 145 the chain does not end 50 past it (the register-time window)", t + 3);
        ck(coin(w, g_list.a[t][0][190].s, 1*DGB, H0 + 1) != NULL,
           "type %d: the payment to index 190 was not kept (the window did not move after index 145)", t + 3);
        ck(coin(w, g_list.a[t][0][209].s, 1*DGB, H0 + 2) != NULL,
           "type %d: the payment to index 209, 60 past the installed chain, was not kept", t + 3);
        // the change chain moves too: 30 past the last used
        ck(coin(w, g_list.a[t][1][125].s, 1*DGB, H0 + 3) != NULL, "type %d: the payment to change 125 was not kept", t + 3);
        ck(coin(w, g_list.a[t][1][150].s, 1*DGB, H0 + 4) != NULL, "type %d: the payment to change 150 was not kept", t + 3);
    }
    ck(BRWalletBalance(w) == 10*DGB, "balance %llu, 10 DGB expected", (unsigned long long)BRWalletBalance(w));
    BRWalletFree(w);
}

// Change of a send that spends only account coins goes to the BIP84 internal chain.
static void change_is_bip84_internal(void)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    char change[96];

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    ck(coin(w, g_list.a[0][0][0].s, 4*DGB, H0) != NULL && coin(w, g_list.a[1][0][0].s, 4*DGB, H0 + 1) != NULL,
       "an account coin was not kept");
    BRWalletSetBlockHeight(w, H0 + 50);
    bip84_addr(change, sizeof(change), 1, 0);

    BRTransaction *tx = BRWalletCreateTransaction(w, 6*DGB, g_otherAddr);

    ck(tx != NULL && tx->inCount == 2 && tx->outCount == 2, "the send was not built from the two account coins");
    if (tx) {
        for (size_t i = 0; i < tx->outCount; i++) {
            if (strcmp(tx->outputs[i].address, g_otherAddr) == 0) continue;
            ck(strcmp(tx->outputs[i].address, change) == 0, "change went to %s, not m/84'/20'/0'/1/0 (%s)",
               tx->outputs[i].address, change);
            ck(! on_account_lists(tx->outputs[i].address), "change went to an account address");
        }
        BRTransactionFree(tx);
    }
    ck(strcmp(BRWalletInternalChangeAddress(w).s, change) == 0, "the wallet's change address is not m/84'/20'/0'/1/0");
    BRWalletFree(w);
}

// Receive hands out script types 0, 1 and 2 only, and none of them is an account address.
static void receive_is_never_an_account_address(void)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    char first84[96];

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    ck(coin(w, g_list.a[0][0][0].s, 1*DGB, H0) != NULL && coin(w, g_list.a[1][0][0].s, 1*DGB, H0 + 1) != NULL,
       "an account coin was not kept");
    bip84_addr(first84, sizeof(first84), 0, 0);
    for (int type = 0; type <= 2; type++) {
        BRAddress r = BRWalletReceiveAddress(w, type);

        ck(r.s[0] != '\0' && ! on_account_lists(r.s), "Receive type %d handed out an account address (%s)", type, r.s);
        if (type == 1) ck(strcmp(r.s, first84) == 0, "Receive is %s, not m/84'/20'/0'/0/0 (%s)", r.s, first84);
        if (type == 2) ck(strncmp(r.s, "dgb1p", 5) == 0, "Receive type 2 is not a Taproot address (%s)", r.s);
    }
    // Types 3 and 4 are the account trees' in BRWalletUnusedAddrs. Receive must hand out nothing
    // for them, with the trees installed: the empty address, as for any value outside 0..2.
    for (int type = 3; type <= 4; type++) {
        BRAddress r = BRWalletReceiveAddress(w, type);

        ck(r.s[0] == '\0', "Receive type %d handed out %s%s", type, r.s,
           on_account_lists(r.s) ? ", an account address" : "");
    }
    if (! g_caseFailed) {   // (past this point an unclamped Receive would trip BRWalletUnusedAddrs' assert)
        static const int outside[] = { 5, 7, -1, 1000 };

        for (size_t i = 0; i < sizeof(outside)/sizeof(*outside); i++) {
            ck(BRWalletReceiveAddress(w, outside[i]).s[0] == '\0', "Receive type %d handed out an address", outside[i]);
        }
    }
    BRWalletFree(w);
}

// A DigiDollar send whose DGB fee coin is a P2PKH account coin still pays the relay fee for its
// signed size (the builder estimates 68 bytes per fee input; the fee floor covers the difference).
static void dd_send_with_p2pkh_fee_coin_meets_relay_fee(void)
{
    static const uint8_t kPlaceholder[1] = { 0 };
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    uint8_t spk[64], recipient[32], buf[2048];
    UInt256 ph;

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    BRAddress ta = BRWalletReceiveAddress(w, 2);
    size_t spkLen = BRAddressScriptPubKey(spk, sizeof(spk), ta.s), len;
    BRTransaction *dd = BRTransactionNew(), *t;
    uint8_t orr[9] = { 0x6a, 0x02, 0x44, 0x44, 0x01, 0x02, 0x02, 0x10, 0x27 };   // "DD" type 2, 10000 cents

    dd->version = 0x02000770;
    memset(ph.u8, 0x31, 32);
    BRTransactionAddInput(dd, ph, 0, 0, spk, spkLen, kPlaceholder, 0, kPlaceholder, 0, 0xffffffff);
    BRTransactionAddOutput(dd, 0, spk, spkLen);
    BRTransactionAddOutput(dd, 0, orr, sizeof(orr));
    len = BRTransactionSerialize(dd, buf, sizeof(buf));
    t = BRTransactionParse(buf, len);
    if (t) { dd->txHash = t->txHash; dd->wtxHash = t->wtxHash; BRTransactionFree(t); }
    dd->blockHeight = 23700000;
    dd->timestamp = g_ts++;
    ck(reg(w, dd, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "the DigiDollar coin was not kept");
    ck(BRWalletDigiDollarBalance(w) == 10000, "DigiDollar balance %llu cents", (unsigned long long)BRWalletDigiDollarBalance(w));
    ck(coin(w, g_list.a[0][0][0].s, 2*DGB, 23700001) != NULL, "the P2PKH fee coin was not kept");
    BRWalletSetBlockHeight(w, 23700050);

    memset(recipient, 0xCD, sizeof(recipient));
    BRTransaction *tx = BRWalletCreateDigiDollarTransfer(w, recipient, 5000);

    ck(tx != NULL, "no DigiDollar transfer was built with a P2PKH fee coin");
    if (tx) {
        KeySpec ks[2] = { { 86, 0, 0 }, { 44, 0, 0 } };
        uint64_t in = 0, out = 0;
        int p2pkhIn = 0;

        for (size_t i = 0; i < tx->inCount; i++) {
            in += tx->inputs[i].amount;
            if (tx->inputs[i].scriptLen == 25) p2pkhIn = 1;
        }
        for (size_t i = 0; i < tx->outCount; i++) out += tx->outputs[i].amount;
        ck(p2pkhIn, "the transfer's fee coin is not the P2PKH account coin");
        ck(sign_known(tx, ks, 2), "the transfer did not sign");
        size_t vsize = BRTransactionVSize(tx);

        ck(in > out && in - out >= vsize*TX_FEE_PER_KB/1000, "fee %llu for %zu signed vbytes is under the relay fee",
           (unsigned long long)(in - out), vsize);
        ck(in - out >= 10000000ULL, "fee %llu is under the 0.1 DGB floor", (unsigned long long)(in - out));
        for (size_t i = 0; i < tx->outCount; i++) {
            ck(! on_account_lists(tx->outputs[i].address), "a DigiDollar transfer output went to an account address");
        }
        BRTransactionFree(tx);
    }
    BRWalletFree(w);
}

static size_t snapshot_equal(BRWallet *a, BRWallet *b)
{
    size_t na = 0, nb = 0, same = 0;
    BRAddress *aa = BRWalletCopyAllAddrs(a, &na, NULL), *ab = BRWalletCopyAllAddrs(b, &nb, NULL);

    if (aa && ab && na == nb && memcmp(aa, ab, na*sizeof(*aa)) == 0) same = na;
    free(aa);
    free(ab);
    return same;
}

// The fixed saved records of the open cases: on every account chain and one on BIP84. The two
// BIP49 receives sit at 30 and 170: the second is inside the chain only because the first moved
// it, and what is installed past it (through 320) is past the chain's first allocation of 150,
// so the array moves while the wallet opens.
#define N_SAVED 6
static void saved_records(BRTransaction *recs[N_SAVED])
{
    char a84[96];

    bip84_addr(a84, sizeof(a84), 0, 0);
    g_tag = 0x60;   // the same records (and hashes) every time they are built
    g_ts = 1784990000;
    recs[0] = pay(g_list.a[0][0][3].s, 2*DGB, H0);       // BIP44 receive 3
    recs[1] = pay(g_list.a[0][1][2].s, 3*DGB, H0 + 1);   // BIP44 change 2
    recs[2] = pay(g_list.a[1][0][30].s, 5*DGB, H0 + 2);  // BIP49 receive 30
    recs[3] = pay(g_list.a[1][1][1].s, 7*DGB, H0 + 3);   // BIP49 change 1
    recs[4] = pay(a84, 11*DGB, H0 + 4);
    recs[5] = pay(g_list.a[1][0][170].s, 13*DGB, H0 + 5); // BIP49 receive 170
}

static void release_unkept(BRWallet *w, BRTransaction *recs[], size_t n)
{
    for (size_t i = 0; i < n; i++) {
        if (recs[i] && (! w || BRWalletTransactionForHash(w, recs[i]->txHash) != recs[i])) BRTransactionFree(recs[i]);
    }
}

// BRWalletOpenWithAccounts with 0 is BRWalletOpenWithKeys: the same addresses, elements, balance
// and signed bytes, even when the caller passes real account keys beside the 0.
static void accounts_off_equals_open_with_keys(void)
{
    BRWalletMasterKeys trees = BRWalletMasterKeysFromSeed(g_seed.u8, sizeof(g_seed));
    BRTransaction *ra[N_SAVED], *rb[N_SAVED];
    BRMasterPubKey k44, k49;

    ck(BRWalletAccountKeysFromSeed(g_seed.u8, sizeof(g_seed), ALL, &k44, &k49) == 1, "the account keys did not derive");
    saved_records(ra);
    saved_records(rb);
    BRWallet *a = BRWalletOpenWithAccounts(ra, N_SAVED, trees, 0, &k44, &k49);
    BRWallet *b = BRWalletOpenWithKeys(rb, N_SAVED, trees);

    ck(a != NULL && b != NULL, "a wallet did not open");
    if (a && b) {
        ck(BRWalletAccounts(a) == 0, "accounts == 0 installed tree bits %u", BRWalletAccounts(a));
        ck(snapshot_equal(a, b) > 1000, "the address list differs from BRWalletOpenWithKeys' (%zu and %zu addresses)",
           BRWalletAllAddrsCount(a), BRWalletAllAddrsCount(b));
        ck(BRWalletBalance(a) == 11*DGB && BRWalletBalance(b) == 11*DGB,
           "balance %llu and %llu: only the BIP84 record is credited by a wallet with no account tree",
           (unsigned long long)BRWalletBalance(a), (unsigned long long)BRWalletBalance(b));
        ck(BRWalletAccountsBalance(a) == 0, "an accounts balance with no account tree");

        BRWalletFilterElements *fa = BRWalletGetFilterElements(a), *fb = BRWalletGetFilterElements(b);
        int same = fa && fb && fa->count == fb->count;

        for (size_t i = 0; same && i < fa->count; i++) {
            same = fa->elementLens[i] == fb->elementLens[i] &&
                   memcmp(fa->elements[i], fb->elements[i], fa->elementLens[i]) == 0;
        }
        ck(same, "the filter elements differ from BRWalletOpenWithKeys'");
        BRWalletFilterElementsFree(fa);
        BRWalletFilterElementsFree(fb);

        // the same signed bytes for a spend of the BIP84 record
        uint8_t ba[1024], bb[1024];
        size_t la = 0, lb = 0;

        for (int k = 0; k < 2; k++) {
            BRTransaction *coins[1] = { k ? rb[4] : ra[4] };
            BRTransaction *tx = spend_of(coins, 1, 100000);

            if (BRWalletSignTransaction(k ? b : a, tx, 0, g_seed.u8, sizeof(g_seed)) == 1) {
                if (k) lb = BRTransactionSerialize(tx, bb, sizeof(bb));
                else la = BRTransactionSerialize(tx, ba, sizeof(ba));
            }
            BRTransactionFree(tx);
        }
        ck(la > 0 && la == lb && memcmp(ba, bb, la) == 0, "the signed bytes differ from BRWalletOpenWithKeys'");
    }
    release_unkept(a, ra, N_SAVED);
    release_unkept(b, rb, N_SAVED);
    if (a) BRWalletFree(a);
    if (b) BRWalletFree(b);
}

// Saved transactions that pay account addresses are credited at open.
static void saved_account_txs_credited_at_open(void)
{
    BRTransaction *recs[N_SAVED], *orig[N_SAVED];
    int kept = 1;

    saved_records(recs);
    memcpy(orig, recs, sizeof(recs));
    BRWallet *w = open_accounts(&g_seed, ALL, recs, N_SAVED);

    ck(w != NULL, "the wallet did not open");
    if (w) {
        ck(memcmp(orig, recs, sizeof(recs)) == 0, "the open rewrote the caller's array");
        for (size_t i = 0; i < N_SAVED; i++) if (BRWalletTransactionForHash(w, recs[i]->txHash) != recs[i]) kept = 0;
        ck(kept, "a saved record was not kept");
        ck(BRWalletBalance(w) == 41*DGB, "balance %llu at open, 41 DGB expected", (unsigned long long)BRWalletBalance(w));
        ck(BRWalletAccountsBalance(w) == 30*DGB, "accounts balance %llu at open, 30 DGB expected",
           (unsigned long long)BRWalletAccountsBalance(w));
        for (size_t i = 0; i < N_SAVED; i++) {
            ck(BRWalletAmountReceivedFromTx(w, recs[i]) == recs[i]->outputs[0].amount, "record %zu is not credited", i);
        }
        // at open each chain reaches window + cushion past its last used address: receive 170 used,
        // so through index 320 (170 + 150)
        ck(BRWalletContainsAddress(w, g_list.a[1][0][320].s) && ! BRWalletContainsAddress(w, g_list.a[1][0][321].s),
           "the BIP49 receive chain is not 150 past the last used address");
        ck(BRWalletContainsAddress(w, g_list.a[0][0][153].s) && ! BRWalletContainsAddress(w, g_list.a[0][0][154].s),
           "the BIP44 receive chain is not 150 past the last used address");
        ck(BRWalletContainsAddress(w, g_list.a[0][1][132].s) && ! BRWalletContainsAddress(w, g_list.a[0][1][133].s),
           "the BIP44 change chain is not 130 past the last used address");
    }
    release_unkept(w, recs, N_SAVED);
    if (w) BRWalletFree(w);
}

// One tree without the other; the installer is add-only and refuses what it does not know.
static void one_bit_only(void)
{
    BRWalletMasterKeys trees = BRWalletMasterKeysFromSeed(g_seed.u8, sizeof(g_seed));
    BRMasterPubKey k44, k49, none = BR_MASTER_PUBKEY_NONE, n44, n49;
    BRAddress a;

    BRWalletAccountKeysFromSeed(g_seed.u8, sizeof(g_seed), ALL, &k44, &k49);
    for (int t = 0; t < 2; t++) {   // t: the tree that is ON
        BRWallet *w = open_accounts(&g_seed, t == 0 ? A44 : A49, NULL, 0);

        ck(w != NULL, "the wallet did not open with one account");
        if (! w) continue;
        ck(BRWalletAccounts(w) == (t == 0 ? A44 : A49), "tree bits %u", BRWalletAccounts(w));
        ck(BRWalletContainsAddress(w, g_list.a[t][0][0].s) && BRWalletContainsAddress(w, g_list.a[t][1][0].s),
           "the installed tree's addresses are missing");
        ck(! BRWalletContainsAddress(w, g_list.a[1 - t][0][0].s) && ! BRWalletContainsAddress(w, g_list.a[1 - t][1][0].s),
           "the tree that is off has addresses in the set");
        ck(BRWalletUnusedAddrs(w, &a, 1, 0, 4 - t) == 0, "the tree that is off derived an address");
        ck(coin(w, g_list.a[t][0][0].s, 2*DGB, H0) != NULL, "a payment to the installed tree was not kept");
        ck(coin(w, g_list.a[1 - t][0][0].s, 3*DGB, H0 + 1) == NULL, "a payment to the tree that is off was kept");
        ck(BRWalletBalance(w) == 2*DGB, "balance %llu, 2 DGB expected", (unsigned long long)BRWalletBalance(w));
        BRWalletFree(w);
    }

    // BRWalletSetAccountKeys directly: only the named tree, add-only, idempotent, nothing for an unknown bit
    BRWallet *w = BRWalletOpenWithKeys(NULL, 0, trees);

    ck(w != NULL, "the wallet did not open");
    if (w) {
        size_t base = BRWalletAllAddrsCount(w);

        BRWalletSetAccountKeys(w, 0x4u, &k44, &k49);
        ck(BRWalletAccounts(w) == 0 && BRWalletAllAddrsCount(w) == base, "an unknown bit installed something");
        BRWalletSetAccountKeys(w, ALL | 0x8u, &k44, &k49);
        ck(BRWalletAccounts(w) == 0, "a known bit beside an unknown one was installed");
        BRWalletSetAccountKeys(w, A44, &k44, &k49);   // the BIP49 key is passed, its bit is not
        ck(BRWalletAccounts(w) == A44 && BRWalletAllAddrsCount(w) == base + 280, "installing BIP44 alone: bits %u, %zu addresses",
           BRWalletAccounts(w), BRWalletAllAddrsCount(w) - base);
        BRWalletSetAccountKeys(w, A44, &k49, NULL);   // again, with another key: nothing changes
        ck(BRWalletAllAddrsCount(w) == base + 280 && BRWalletContainsAddress(w, g_list.a[0][0][0].s),
           "a second install of the same tree changed it");
        BRWalletSetAccountKeys(w, A49, NULL, NULL);
        BRWalletSetAccountKeys(w, A49, NULL, &none);
        ck(BRWalletAccounts(w) == A44, "a tree was installed with no key");
        BRWalletSetAccountKeys(w, A49, NULL, &k49);
        ck(BRWalletAccounts(w) == ALL && BRWalletAllAddrsCount(w) == base + 560, "adding BIP49: bits %u, %zu addresses",
           BRWalletAccounts(w), BRWalletAllAddrsCount(w) - base);
        BRWalletSetAccountKeys(w, 0, NULL, NULL);
        ck(BRWalletAccounts(w) == ALL, "a tree was removed");
        BRWalletFree(w);
    }

    // the open and the key derivation refuse what they do not know
    ck(BRWalletOpenWithAccounts(NULL, 0, trees, 0x4u, &k44, &k49) == NULL, "an unknown bit opened a wallet");
    ck(BRWalletOpenWithAccounts(NULL, 0, trees, A44, NULL, &k49) == NULL, "a named tree with no key opened a wallet");
    ck(BRWalletOpenWithAccounts(NULL, 0, trees, A49, &k44, &none) == NULL, "a named tree with an empty key opened a wallet");
    n44 = k44; n49 = k49;
    ck(BRWalletAccountKeysFromSeed(g_seed.u8, sizeof(g_seed), 0x4u, &n44, &n49) == 0 &&
       memcmp(&n44, &none, sizeof(none)) == 0 && memcmp(&n49, &none, sizeof(none)) == 0,
       "the key derivation accepted an unknown bit, or left a key behind");
    ck(BRWalletAccountKeysFromSeed(g_seed.u8, sizeof(g_seed), A49, &n44, &n49) == 1 &&
       memcmp(&n44, &none, sizeof(none)) == 0 && memcmp(&n49, &k49, sizeof(k49)) == 0,
       "the key derivation for BIP49 alone wrote the wrong keys");
    ck(BRWalletAccountKeysFromSeed(g_seed.u8, sizeof(g_seed), 0, &n44, &n49) == 1 && memcmp(&n49, &none, sizeof(none)) == 0,
       "the key derivation for no account did not answer 1 with empty keys");
    ck(memcmp(&k44, &k49, sizeof(k44)) != 0 && memcmp(&k44, &trees.bip84, sizeof(k44)) != 0, "two trees share a key");
}

// An empty key is empty whatever its struct's padding bytes hold. BRMasterPubKey has padding, so
// a caller's "no key" built field by field does not compare equal to BR_MASTER_PUBKEY_NONE; read
// as a real key it would set the tree's bit over a zero key.
static void empty_key_with_dirty_padding_is_no_key(void)
{
    BRWalletMasterKeys trees = BRWalletMasterKeysFromSeed(g_seed.u8, sizeof(g_seed));
    BRMasterPubKey none = BR_MASTER_PUBKEY_NONE, dirty, k44, k49;

    memset(&dirty, 0xA5, sizeof(dirty));   // every byte, padding included
    dirty.fingerPrint = 0;
    dirty.chainCode = UINT256_ZERO;
    memset(dirty.pubKey, 0, sizeof(dirty.pubKey));
    BRWalletAccountKeysFromSeed(g_seed.u8, sizeof(g_seed), ALL, &k44, &k49);

    ck(sizeof(BRMasterPubKey) > sizeof(uint32_t) + sizeof(UInt256) + 33, "BRMasterPubKey has no padding: this case shows nothing");
    ck(memcmp(&dirty, &none, sizeof(none)) != 0, "the fixture's padding is not dirty");
    ck(BRMasterPubKeyIsNone(&dirty) && BRMasterPubKeyIsNone(&none) && BRMasterPubKeyIsNone(NULL) &&
       ! BRMasterPubKeyIsNone(&k44) && ! BRMasterPubKeyIsNone(&k49), "BRMasterPubKeyIsNone misreads a key");
    ck(BRWalletOpenWithAccounts(NULL, 0, trees, A44, &dirty, &k49) == NULL, "an empty BIP44 key with dirty padding opened a wallet");
    ck(BRWalletOpenWithAccounts(NULL, 0, trees, A49, &k44, &dirty) == NULL, "an empty BIP49 key with dirty padding opened a wallet");

    BRWallet *w = BRWalletOpenWithKeys(NULL, 0, trees);

    ck(w != NULL, "the wallet did not open");
    if (w) {
        size_t base = BRWalletAllAddrsCount(w);

        BRWalletSetAccountKeys(w, ALL, &dirty, &dirty);
        ck(BRWalletAccounts(w) == 0 && BRWalletAllAddrsCount(w) == base, "an empty key with dirty padding installed a tree (bits %u)",
           BRWalletAccounts(w));
        BRWalletSetAccountKeys(w, ALL, &k44, &dirty);
        ck(BRWalletAccounts(w) == A44, "bits %u after a real BIP44 key and an empty BIP49 key", BRWalletAccounts(w));
        BRWalletFree(w);
    }
}

// A send that spends an account coin closes the send gate like any send: the signer's question
// (G1), the registration (G2) and the publish question (G3) all refuse the next one.
static void gates_see_account_spend(void)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    BRTransaction *c44 = coin(w, g_list.a[0][0][0].s, 3*DGB, H0), *c49 = coin(w, g_list.a[1][0][0].s, 3*DGB, H0 + 1);

    BRWalletSetBlockHeight(w, H0 + 50);
    BRWalletSetHistoryComplete(w);
    ck(c44 && c49, "an account coin was not kept");
    if (c44 && c49) {
        KeySpec k44 = { 44, 0, 0 }, k49 = { 49, 0, 0 };
        BRTransaction *S = spend_of(&c44, 1, 100000), *T = spend_of(&c49, 1, 100000), *T2;
        BRSendGateAnswer g = BRWalletSendGate(w);
        UInt256 s, t;

        ck(sign_known(S, &k44, 1) && sign_known(T, &k49, 1), "a spend of an account coin did not sign");
        s = S->txHash; t = T->txHash;
        ck(g.state == BR_SEND_GATE_OPEN && g.enforced == 1, "the gate is not open and enforced before the send");
        ck(BRWalletSendGateSignerAllows(w, S) == 1, "G1 refuses the first send of an account coin");
        ck(reg(w, S, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_KEPT, "the first send was not taken");
        g = BRWalletSendGate(w);
        ck(g.state == BR_SEND_GATE_WAITING && UInt256Eq(g.txHash, s) && g.confirmations == 0,
           "the gate does not wait for the send of the account coin");

        BRSendGateTxAnswer a = BRWalletSendGateForTx(w, T);

        ck(a.spendsWalletCoin && ! a.held && a.verdict == BR_SEND_GATE_TX_WAIT,
           "the second send is not read as a spend of a wallet coin that must wait");
        ck(BRWalletSendGateSignerAllows(w, T) == 0, "G1 allows a second send while the first has no confirmation");
        ck(BRWalletSendGatePublishAllows(w, T, NULL) == 0, "G3 allows a second send while the first has no confirmation");
        T2 = BRTransactionCopy(T);
        ck(reg(w, T2, BR_WALLET_REGISTER_OWN_SEND) == BR_WALLET_REGISTER_GATE_CLOSED, "G2 took a second send while closed");
        ck(BRWalletTransactionForHash(w, t) == NULL && ! BRWalletOutpointSpent(w, c49->txHash, 0),
           "the refused send left a trace in the wallet");

        BRWalletUpdateTransactions(w, &s, 1, H0 + 100, g_ts++);
        BRWalletSetBlockHeight(w, H0 + 102);
        ck(BRWalletSendGate(w).state == BR_SEND_GATE_OPEN, "the gate is not open at 3 confirmations");
        ck(BRWalletSendGateSignerAllows(w, T) == 1, "G1 refuses the second send once the first has 3 confirmations");
        BRTransactionFree(T);
    }
    BRWalletFree(w);
}

// A DigiAsset output on an account address is held once, as an asset: not a plain coin, not in the
// balance, never selected for a plain send.
static void asset_on_account_address_held_once(void)
{
    static const uint8_t kCarrier[8] = { 0x6a, 0x06, 0x44, 0x41, 0x01, 0x15, 0x00, 0x0a };
    static const uint8_t kPlaceholder[1] = { 0 };
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    uint8_t spk[64], buf[2048];
    UInt256 ph;

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    for (int t = 0; t < 2; t++) {
        size_t spkLen = BRAddressScriptPubKey(spk, sizeof(spk), g_list.a[t][0][0].s), len;
        BRTransaction *x = BRTransactionNew(), *p;
        BRUTXO held[4], plain[8];

        memset(ph.u8, 0x41 + t, 32);
        BRTransactionAddInput(x, ph, 0, 0, kOther, sizeof(kOther), kPlaceholder, 0, kPlaceholder, 0, 0xffffffff);
        BRTransactionAddOutput(x, 10000, spk, spkLen);           // the output the instruction names: ours
        BRTransactionAddOutput(x, 0, kCarrier, sizeof(kCarrier));
        BRTransactionAddOutput(x, 5000000, kOther, sizeof(kOther));
        len = BRTransactionSerialize(x, buf, sizeof(buf));
        p = BRTransactionParse(buf, len);
        if (p) { x->txHash = p->txHash; x->wtxHash = p->wtxHash; BRTransactionFree(p); }
        x->blockHeight = H0 + (uint32_t)t;
        x->timestamp = g_ts++;
        UInt256 xh = x->txHash;

        ck(BRTxOutputIsAsset(x, &x->outputs[0]) == 1, "the fixture's output 0 is not an asset output");
        ck(reg(w, x, BR_WALLET_REGISTER_CHECKED) == BR_WALLET_REGISTER_KEPT, "type %d: the asset transaction was not kept", t + 3);
        ck(BRWalletAssetUTXOs(w, held, 4) == (size_t)(t + 1) && UInt256Eq(held[t].hash, xh) && held[t].n == 0,
           "type %d: the asset output is not held exactly once", t + 3);
        ck(BRWalletOutpointAssetState(w, xh, 0) == 1, "type %d: the asset output's state is %d, HELD (1) expected", t + 3,
           BRWalletOutpointAssetState(w, xh, 0));
        ck(BRWalletUTXOs(w, plain, 8) == 0, "type %d: the asset output is a plain coin", t + 3);
        ck(BRWalletBalance(w) == 0 && BRWalletAccountsBalance(w) == 0, "type %d: the asset output's value is in a balance", t + 3);
    }
    // a plain coin beside them: a send takes it and neither asset output
    BRTransaction *c = coin(w, g_list.a[0][0][1].s, 2*DGB, H0 + 5);

    BRWalletSetBlockHeight(w, H0 + 50);
    ck(c != NULL && BRWalletBalance(w) == 2*DGB, "the plain account coin is not the whole balance");
    if (c) {
        BRTransaction *tx = BRWalletCreateTransaction(w, 1*DGB, g_otherAddr);

        ck(tx && tx->inCount == 1 && UInt256Eq(tx->inputs[0].txHash, c->txHash), "a plain send took an asset output");
        if (tx) BRTransactionFree(tx);
    }
    BRWalletFree(w);
}

static int cmp_addr(const void *a, const void *b) { return strcmp(((const BRAddress *)a)->s, ((const BRAddress *)b)->s); }

// With account trees installed every address is listed exactly once, also when a watched pin IS an
// account address inside the window: the pin is emitted by its chain and not again in the watched
// tail, so there is no duplicate compact-filter element either.
static void pinned_account_address_listed_once(void)
{
    BRWallet *w = open_accounts(&g_seed, ALL, NULL, 0);
    BRWalletAddrOrigins before = { 0, 0 }, after = { 0, 0 };
    size_t nb = 0, na = 0;

    ck(w != NULL, "the wallet did not open");
    if (! w) return;
    free(BRWalletCopyAllAddrs(w, &nb, &before));
    BRWalletAddWatchedAddress(w, g_list.a[0][0][3].s);    // BIP44 receive 3, inside the window
    BRWalletAddWatchedAddress(w, g_list.a[1][1][2].s);    // BIP49 change 2, inside the window
    BRWalletAddWatchedAddress(w, g_list.a[1][0][0].s);
    BRWalletAddWatchedAddress(w, g_list.a[0][0][3].s);    // again

    BRAddress *addrs = BRWalletCopyAllAddrs(w, &na, &after);

    ck(addrs != NULL, "no snapshot");
    if (addrs) {
        size_t hits = 0, dups = 0;

        ck(na == nb && after.derived == before.derived && after.watched == 0,
           "pinning account addresses inside the window changed the list: %zu addresses (%zu watched), %zu before", na,
           after.watched, nb);
        for (size_t i = 0; i < na; i++) if (strcmp(addrs[i].s, g_list.a[0][0][3].s) == 0) hits++;
        ck(hits == 1, "the pinned BIP44 address is listed %zu times", hits);
        qsort(addrs, na, sizeof(*addrs), cmp_addr);
        for (size_t i = 1; i < na; i++) if (strcmp(addrs[i].s, addrs[i - 1].s) == 0) dups++;
        ck(dups == 0, "%zu addresses are listed more than once with account trees installed", dups);
        ck(BRWalletAllAddrsCount(w) == na, "the count and the snapshot disagree");

        BRWalletFilterElements *fe = BRWalletGetFilterElements(w);
        size_t same = 0;

        ck(fe != NULL && fe->count == na, "filter elements %zu, addresses %zu", fe ? fe->count : 0, na);
        if (fe) {   // no element twice: compare every pair of equal length (1605 elements)
            for (size_t i = 0; i < fe->count; i++) for (size_t j = i + 1; j < fe->count; j++) {
                if (fe->elementLens[i] == fe->elementLens[j] &&
                    memcmp(fe->elements[i], fe->elements[j], fe->elementLens[i]) == 0) same++;
            }
            ck(same == 0, "%zu compact-filter elements are duplicates", same);
        }
        BRWalletFilterElementsFree(fe);
        free(addrs);
    }
    // a pin that is NOT derived (another wallet's address) is listed once too, in the watched tail
    BRWalletAddWatchedAddress(w, g_otherAddr);
    free(BRWalletCopyAllAddrs(w, &na, &after));
    ck(after.watched == 1 && BRWalletContainsAddress(w, g_otherAddr), "a pin that is not derived is not in the watched tail once");
    BRWalletFree(w);
}

// Account trees are a second argument, not more bits in the tree set: the constant every platform
// asserts is still the three trees.
static void open_trees_constant_is_seven(void)
{
    ck(BR_WALLET_OPEN_TREES == 0x7u, "BR_WALLET_OPEN_TREES is 0x%x", BR_WALLET_OPEN_TREES);
    ck(BR_WALLET_OPEN_TREES == (BR_WALLET_TREE_BIP84 | BR_WALLET_TREE_LEGACY | BR_WALLET_TREE_BIP86),
       "BR_WALLET_OPEN_TREES is not the three trees");
    ck(BR_WALLET_ACCOUNT_COINOMI_44 == 0x1u && BR_WALLET_ACCOUNT_COINOMI_49 == 0x2u && BR_WALLET_ACCOUNTS_ALL == 0x3u,
       "the account bits are not 1 and 2");
    ck(sizeof(BRWalletMasterKeys) == 3*sizeof(BRMasterPubKey), "BRWalletMasterKeys is not three keys");
}

// ---- main --------------------------------------------------------------------------------------

static const struct { const char *name; void (*run)(void); } CASES[] = {
    { "addresses_match_independent_vectors", addresses_match_independent_vectors },
    { "addresses_match_python_model", addresses_match_python_model },
    { "testnet_addresses_match_independent_vectors", testnet_addresses_match_independent_vectors },
    { "testnet_p2sh_form_matches_output_address", testnet_p2sh_form_matches_output_address },
    { "p2sh_encoder_equals_scan_encoder_on_mainnet", p2sh_encoder_equals_scan_encoder_on_mainnet },
    { "coin_on_44_credited_selected_signed_verified", coin_on_44_credited_selected_signed_verified },
    { "coin_on_49_credited_selected_signed_verified", coin_on_49_credited_selected_signed_verified },
    { "coin_on_44_change_chain_signed_verified", coin_on_44_change_chain_signed_verified },
    { "coin_on_49_change_chain_signed_verified", coin_on_49_change_chain_signed_verified },
    { "mixed_tree_transaction_signs_in_one_call", mixed_tree_transaction_signs_in_one_call },
    { "chain_grown_past_first_allocation_still_credited", chain_grown_past_first_allocation_still_credited },
    { "collector_lists_fourteen_chains", collector_lists_fourteen_chains },
    { "accounts_off_lists_no_account_chain", accounts_off_lists_no_account_chain },
    { "append_bumps_addr_gen", append_bumps_addr_gen },
    { "payment_60_past_window_is_seen", payment_60_past_window_is_seen },
    { "change_is_bip84_internal", change_is_bip84_internal },
    { "receive_is_never_an_account_address", receive_is_never_an_account_address },
    { "dd_send_with_p2pkh_fee_coin_meets_relay_fee", dd_send_with_p2pkh_fee_coin_meets_relay_fee },
    { "accounts_off_equals_open_with_keys", accounts_off_equals_open_with_keys },
    { "saved_account_txs_credited_at_open", saved_account_txs_credited_at_open },
    { "one_bit_only", one_bit_only },
    { "empty_key_with_dirty_padding_is_no_key", empty_key_with_dirty_padding_is_no_key },
    { "gates_see_account_spend", gates_see_account_spend },
    { "asset_on_account_address_held_once", asset_on_account_address_held_once },
    { "pinned_account_address_listed_once", pinned_account_address_listed_once },
    { "open_trees_constant_is_seven", open_trees_constant_is_seven },
};
#define N_CASES (sizeof(CASES)/sizeof(*CASES))

int main(int argc, char **argv)
{
    const char *only = NULL;

    if (argc == 2 && strcmp(argv[1], "--list") == 0) {
        for (size_t i = 0; i < N_CASES; i++) printf("%s\n", CASES[i].name);
        return 0;
    }
    if (argc != 3 && ! (argc == 5 && strcmp(argv[3], "--case") == 0)) {
        fprintf(stderr, "usage: %s <bip_utils_vectors.txt> <independent.txt> [--case <name>] | --list\n", argv[0]);
        return 2;
    }
    g_vectorsPath = argv[1];
    g_independentPath = argv[2];
    if (argc == 5) only = argv[4];

    BRBIP39DeriveKey(g_seed.u8, SEEDS[0].phrase, SEEDS[0].passphrase);
    BRAddressFromScriptPubKey(g_otherAddr, sizeof(g_otherAddr), kOther, sizeof(kOther));

    // The address lists come from a wallet with both account trees, read with BRWalletUnusedAddrs,
    // which does not go through the collector: so they also build in the ten-slot arm.
    if (! fill_lists(&g_list, &g_seed)) { printf("FAIL: setup: the address lists did not build\n"); return 1; }

    int ran = 0;

    for (size_t i = 0; i < N_CASES; i++) {
        if (only && strcmp(only, CASES[i].name) != 0) continue;
        g_caseFailed = 0;
        g_why[0] = '\0';
        CASES[i].run();
        if (g_caseFailed) { printf("FAIL: %s: %s\n", CASES[i].name, g_why); g_failed = 1; }
        printf("RESULT %s %s\n", CASES[i].name, g_caseFailed ? "fail" : "pass");
        fflush(stdout);
        ran++;
    }
    if (ran == 0) { fprintf(stderr, "no such case: %s\n", only ? only : ""); return 2; }
    memset(&g_seed, 0, sizeof(g_seed));
    if (! g_failed) printf("ALL PASS\n");
    return g_failed ? 1 : 0;
}
