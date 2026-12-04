// Host KAT: explicitly-watched address set (Receive-screen pins).
//
// Verifies BRWalletAddWatchedAddress: an address OUTSIDE the derived gap window is
// (a) not contained before watching, (b) contained after, (c) present in
// BRWalletAllAddrs (so it flows into the BIP158 filter match set), and (d) adding
// many (past the 16-slot initial array, forcing realloc) never dangles — run under
// -fsanitize=address. This is the fix for the compact-filter address-set gap:
// a receive to a pinned address is scanned in every block even if derivation never
// reaches it after a restart.
//
// ACCOUNT TREES (BRWallet.h BR_WALLET_ACCOUNT_*). A pinned account address far past the account
// installed chain (150 receive, 130 change: the window of 50 and 30 plus the look-ahead cushion) must become DERIVED, not merely watched: the pin is resolved by
// extending the account chain, so a payment to it is credited, counted and signable. An address
// past the installed chain is inside the resolve's reach (200 past the chain's unused tail) and one
// far beyond it is not: that one stays watch-only, and a payment to it is refused rather than credited
// without a key. Shown red once, against a copy of the core whose resolve loop stops at script
// type 2 as before account trees (the loop has no seam): the pinned account address stays
// watch-only and its payment is refused.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include "BRWalletOpen.h"
#include "BRTransaction.h"
#include "BRWallet.h"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"
#include "BRAddress.h"
#include "BRKey.h"

static int g_fail = 0;
static void check(int c, const char *d){ printf(c?"PASS: %s\n":"FAIL: %s\n", d); if(!c) g_fail++; }

static const char *kMnemonic =
    "abandon abandon abandon abandon abandon abandon abandon abandon "
    "abandon abandon abandon about";

// derive the segwit (P2WPKH) external address at `idx` from mpk84
static BRAddress segwitAddrAt(BRMasterPubKey mpk, uint32_t idx) {
    uint8_t pub[BRBIP32PubKey(NULL, 0, mpk, SEQUENCE_EXTERNAL_CHAIN, idx)];
    size_t len = BRBIP32PubKey(pub, sizeof(pub), mpk, SEQUENCE_EXTERNAL_CHAIN, idx);
    BRKey key; BRAddress a = BR_ADDRESS_NONE;
    if (BRKeySetPubKey(&key, pub, len)) BRKeySegwitAddress(&key, a.s, sizeof(a), OP_0);
    return a;
}

// the address at chain/idx of an account key: BIP44 as P2PKH, BIP49 as P2SH-P2WPKH
static BRAddress accountAddrAt(BRMasterPubKey mpk, int purpose, uint32_t chain, uint32_t idx) {
    uint8_t pub[BRBIP32PubKey(NULL, 0, mpk, chain, idx)];
    size_t len = BRBIP32PubKey(pub, sizeof(pub), mpk, chain, idx);
    BRKey key; BRAddress a = BR_ADDRESS_NONE;
    if (BRKeySetPubKey(&key, pub, len)) {
        if (purpose == 44) BRKeyAddress(&key, a.s, sizeof(a)); else BRKeyP2SHSegwitAddress(&key, a.s, sizeof(a));
    }
    return a;
}

// a confirmed payment of `amount` to addr from a prevout nobody holds; returns 1 when the wallet kept it
static BRTransaction *g_last;
static int payTo(BRWallet *w, const char *addr, uint64_t amount, uint8_t tag) {
    g_last = NULL;
    uint8_t spk[64], sig[72], buf[512];
    size_t spkLen = BRAddressScriptPubKey(spk, sizeof(spk), addr), len;
    BRTransaction *tx = BRTransactionNew(), *p;
    UInt256 prev = UINT256_ZERO;

    prev.u8[0] = tag; prev.u8[7] = 0x3c;
    memset(sig, 0x01, sizeof(sig));
    BRTransactionAddInput(tx, prev, 0, 0, NULL, 0, sig, sizeof(sig), NULL, 0, TXIN_SEQUENCE);
    BRTransactionAddOutput(tx, amount, spk, spkLen);
    len = BRTransactionSerialize(tx, buf, sizeof(buf));
    BRTransactionFree(tx);
    p = BRTransactionParseSigned(buf, len);
    if (! p) return 0;
    p->blockHeight = 700000 + tag; p->timestamp = 1784980000 + tag;
    BRWalletRegisterTransaction(w, p);
    if (BRWalletTransactionForHash(w, p->txHash) == p) { g_last = p; return 1; }
    BRTransactionFree(p);
    return 0;
}

static void accountPins(const uint8_t seed[64]) {
    BRMasterPubKey k44, k49;
    BRWalletAccountKeysFromSeed(seed, 64, BR_WALLET_ACCOUNTS_ALL, &k44, &k49);
    BRWallet *w = BRWalletOpenWithAccounts(NULL, 0, BRWalletMasterKeysFromSeed(seed, 64), BR_WALLET_ACCOUNTS_ALL, &k44, &k49);
    check(w != NULL, "account wallet opened"); if (! w) return;

    // Past the installed chain (receive 0..149, change 0..129) and inside the resolve's reach, which is 200
    // unused addresses past the last used one: index 199 on receive, 179 on change. (150 past the bare window.)
    BRAddress far44 = accountAddrAt(k44, 44, 0, 199), far49c = accountAddrAt(k49, 49, 1, 179);
    // past the reach: once index 199 is used below, the reach ends at 399
    BRAddress out44 = accountAddrAt(k44, 44, 0, 460);
    BRWalletAddrOrigins o = { 0, 0 }; size_t n = 0;

    check(far44.s[0] == 'D' && far49c.s[0] == 'S', "the far account addresses are the trees' forms");
    check(! BRWalletContainsAddress(w, far44.s) && ! BRWalletContainsAddress(w, far49c.s),
          "account addresses past the installed chain are NOT contained before pinning");
    check(payTo(w, far44.s, 100000000ULL, 1) == 0, "a payment to one before it is pinned is refused");

    BRWalletAddWatchedAddress(w, far44.s);
    BRWalletAddWatchedAddress(w, far49c.s);
    free(BRWalletCopyAllAddrs(w, &n, &o));
    check(BRWalletContainsAddress(w, far44.s) && BRWalletContainsAddress(w, far49c.s), "both are contained after pinning");
    check(o.watched == 0, "CRUX: both pins were resolved into the DERIVED set (nothing is left watch-only)");

    check(payTo(w, far44.s, 300000000ULL, 2) == 1, "CRUX: a payment to the pinned BIP44 address past the installed chain is kept");
    BRTransaction *c44 = g_last; g_last = NULL;
    check(payTo(w, far49c.s, 500000000ULL, 3) == 1, "CRUX: a payment to the pinned BIP49 change address past the installed chain is kept");
    BRTransaction *c49 = g_last;
    check(BRWalletBalance(w) == 800000000ULL && BRWalletAccountsBalance(w) == 800000000ULL,
          "CRUX: both payments are credited, on the account chains");

    // credited means signable: one transaction spending both
    if (c44 && c49) {
    BRTransaction *tx = BRTransactionNew();
    uint8_t other[22] = { 0x00, 0x14 }; memset(&other[2], 0x66, 20);
    BRTransactionAddInput(tx, c44->txHash, 0, c44->outputs[0].amount, c44->outputs[0].script, c44->outputs[0].scriptLen,
                          NULL, 0, NULL, 0, TXIN_SEQUENCE);
    BRTransactionAddInput(tx, c49->txHash, 0, c49->outputs[0].amount, c49->outputs[0].script, c49->outputs[0].scriptLen,
                          NULL, 0, NULL, 0, TXIN_SEQUENCE);
    BRTransactionAddOutput(tx, 799900000ULL, other, sizeof(other));
    check(BRWalletSignTransaction(w, tx, 0, seed, 64) == 1 && BRTransactionIsSigned(tx),
          "CRUX: the wallet signs a spend of both coins (credit iff derived, derived means a key)");
    BRTxInputSetScript(&tx->inputs[0], c44->outputs[0].script, c44->outputs[0].scriptLen);
    BRTxInputSetScript(&tx->inputs[1], c49->outputs[0].script, c49->outputs[0].scriptLen);
    tx->inputs[0].amount = c44->outputs[0].amount; tx->inputs[1].amount = c49->outputs[0].amount;
    check(BRTransactionVerifyInput(tx, 0) == 1 && BRTransactionVerifyInput(tx, 1) == 1, "both signatures verify");
    BRTransactionFree(tx);
    }

    // past the reach: watch-only, matched by filters, never credited
    BRWalletAddWatchedAddress(w, out44.s);
    free(BRWalletCopyAllAddrs(w, &n, &o));
    check(BRWalletContainsAddress(w, out44.s) && o.watched == 1, "an account address past the resolve's reach stays watch-only");
    check(payTo(w, out44.s, 700000000ULL, 4) == 0 && BRWalletBalance(w) == 800000000ULL,
          "a payment to a watch-only address is refused, not credited without a key");
    BRWalletFree(w);

    // a wallet with no account tree: the same pin stays watch-only and is never credited
    w = BRWalletOpenWithKeys(NULL, 0, BRWalletMasterKeysFromSeed(seed, 64));
    check(w != NULL, "plain wallet opened"); if (! w) return;
    BRWalletAddWatchedAddress(w, far44.s);
    free(BRWalletCopyAllAddrs(w, &n, &o));
    check(o.watched == 1 && payTo(w, far44.s, 100000000ULL, 5) == 0 && BRWalletBalance(w) == 0,
          "with no account tree the pinned account address is watch-only and its payment refused");
    BRWalletFree(w);
}

int main(void) {
    uint8_t seed[64]; BRBIP39DeriveKey(seed, kMnemonic, NULL);
    BRMasterPubKey mpk84 = BRBIP32MasterPubKeyBIP84(seed, sizeof(seed));
    BRWallet *w = BRWalletNew(NULL, 0, mpk84);
    check(w != NULL, "wallet created"); if (!w){printf("\nFATAL\n");return 1;}

    // index 300 is far beyond the external gap limit (10) — not in the derived set.
    BRAddress far = segwitAddrAt(mpk84, 300);
    check(!BRAddressEq(&far, &BR_ADDRESS_NONE), "derived a far (idx 300) address");
    check(BRWalletContainsAddress(w, far.s) == 0, "far address NOT contained before watching");

    BRWalletAddWatchedAddress(w, far.s);
    check(BRWalletContainsAddress(w, far.s) == 1, "far address contained AFTER watching");
    BRWalletAddWatchedAddress(w, far.s); // idempotent

    // it must also appear in BRWalletAllAddrs (which feeds BRWalletGetFilterElements)
    size_t n = BRWalletAllAddrs(w, NULL, 0);
    BRAddress *all = malloc(n * sizeof(*all));
    n = BRWalletAllAddrs(w, all, n);
    int inAll = 0;
    for (size_t i = 0; i < n; i++) if (strcmp(all[i].s, far.s) == 0) { inAll = 1; break; }
    free(all);
    check(inAll, "far address present in BRWalletAllAddrs (in CF match set)");

    // Add 60 more watched addresses (past the 16-slot initial array -> realloc) and
    // confirm every one is contained afterward. Under ASan, a dangling &array[i]
    // would abort here; the plain-array design must stay clean.
    int allContained = 1;
    for (uint32_t idx = 400; idx < 460; idx++) {
        BRAddress a = segwitAddrAt(mpk84, idx);
        if (BRAddressEq(&a, &BR_ADDRESS_NONE)) continue;
        BRWalletAddWatchedAddress(w, a.s);
    }
    for (uint32_t idx = 400; idx < 460; idx++) {
        BRAddress a = segwitAddrAt(mpk84, idx);
        if (BRAddressEq(&a, &BR_ADDRESS_NONE)) continue;
        if (!BRWalletContainsAddress(w, a.s)) allContained = 0;
    }
    check(allContained, "all 60 watched addresses contained after array growth (no UAF)");

    BRWalletFree(w);
    accountPins(seed);
    printf(g_fail==0 ? "\nALL PASS\n" : "\n%d FAIL\n", g_fail);
    return g_fail == 0 ? 0 : 1;
}
