// Host KAT: outputs of a DigiAsset issuance whose rules this wallet cannot read are held as asset
// outputs, never spent as plain DGB (INT-2026-12-04-A).
//
// Invariant: the wallet never spends, as a plain or fee coin, an output that DigiAsset Core may credit
// with units.
//
// Part 1 reads the shared vectors (core vectors/rules-issuance-held/vectors.txt, also read by Android's
// RulesIssuanceHeldVectorsTest) and asks, for every output the vector marks:
//   - the classifier, BRTxOutputIsAsset (what BRWallet.c's plain-coin set is built from);
//   - the decoder, BRAssetTargetsOutput with the units that came in unknown (the hold pass, detection);
//   - the count-side carrier, BRAssetRowCarrierOf;
//   - BRAssetMaxDeliverable, for an issuance with rules: bounded by the amount issued.
// Part 2 registers a third party's rules issuance that pays this wallet at a middle output (the
// review's probe), beside a plain receive, and checks the wallet: the output is an asset output, its
// value is not in the plain balance, and no plain send selects it.
//
// Red arm: -DASSET_RULES_ISSUANCE_UNFIXED -DASSET_TARGETS_UNFIXED=16384 builds both readers as they
// were; run.sh requires the named checks to FAIL there.

#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <stdint.h>
#include "BRWallet.h"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"
#include "BRAddress.h"
#include "BRDigiAsset.h"
#include "BRAssetHoldings.h"
#include "BRAssetAllocate.h"

static int g_fail = 0;
static void check(int c, const char *d) { printf(c ? "PASS: %s\n" : "FAIL: %s\n", d); if (! c) g_fail++; }

static uint8_t kForeign[25] = { 0x76,0xa9,0x14, 1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20, 0x88,0xac };
static const uint8_t kPlaceholder[1] = { 0 };

static int unhex(const char *h, uint8_t *out, size_t cap)
{
    size_t n = strlen(h), i;
    if (n % 2 || n / 2 > cap) return -1;
    for (i = 0; i < n / 2; i++) {
        unsigned v;
        if (sscanf(h + 2 * i, "%2x", &v) != 1) return -1;
        out[i] = (uint8_t)v;
    }
    return (int)(n / 2);
}

static void finalizeTxHash(BRTransaction *tx)
{
    size_t len = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *data = malloc(len);
    BRTransaction *t;
    if (! data) return;
    len = BRTransactionSerialize(tx, data, len);
    t = BRTransactionParse(data, len);
    if (t) { tx->txHash = t->txHash; tx->wtxHash = t->wtxHash; BRTransactionFree(t); }
    free(data);
}

// One transaction of `layout` ('r' the carrier, anything else a P2PKH of 600 sats to `spk`, or to the
// foreign script when spk is NULL; `ownVout` >= 0 pays only that output to spk).
static BRTransaction *buildTx(const uint8_t *payload, size_t payloadLen, const char *layout,
                              const uint8_t *spk, size_t spkLen, int ownVout, uint8_t seedByte)
{
    BRTransaction *tx = BRTransactionNew();
    UInt256 h;
    uint8_t s[2 + 80];
    size_t i;

    memset(h.u8, seedByte, 32);
    BRTransactionAddInput(tx, h, 0, 100000, kForeign, sizeof(kForeign), kPlaceholder, 0, kPlaceholder, 0, TXIN_SEQUENCE);
    s[0] = 0x6a; s[1] = (uint8_t)payloadLen; memcpy(s + 2, payload, payloadLen);
    for (i = 0; layout[i]; i++) {
        if (layout[i] == 'r') BRTransactionAddOutput(tx, 0, s, payloadLen + 2);
        else if (spk && (ownVout < 0 || (size_t)ownVout == i)) BRTransactionAddOutput(tx, 600, spk, spkLen);
        else BRTransactionAddOutput(tx, 600, kForeign, sizeof(kForeign));
    }
    finalizeTxHash(tx);
    return tx;
}

static const char *vectorsPath(void)
{
    const char *p = getenv("RULES_HELD_VECTORS");
    return p ? p : "vectors.txt";
}

static void vectorChecks(void)
{
    FILE *f = fopen(vectorsPath(), "r");
    char line[1024], name[128], hexs[600], layout[64], msg[256];
    int read = 0;

    check(f != NULL, "the shared vectors file opens");
    if (! f) return;

    while (fgets(line, sizeof(line), f)) {
        uint8_t payload[80];
        int plen;
        size_t vout, carrier = 0;
        BRTransaction *tx;
        BRAssetHeader h;
        BRAssetTransferInstruction insts[BR_ASSET_MAX_INSTRUCTIONS];
        BRAssetScriptKind kind;
        char txid[65];
        int i;

        if (line[0] != 'v' || sscanf(line, "v %127s %599s %63s", name, hexs, layout) != 3) continue;
        read++;
        plen = unhex(hexs, payload, sizeof(payload));
        if (plen < 0) { snprintf(msg, sizeof msg, "%s: payload reads", name); check(0, msg); continue; }
        tx = buildTx(payload, (size_t)plen, layout, NULL, 0, -1, 0x07);
        for (i = 0; i < 32; i++) sprintf(txid + 2 * i, "%02x", tx->txHash.u8[31 - i]);
        while (layout[carrier] && layout[carrier] != 'r') carrier++;
        memset(&h, 0, sizeof(h));
        kind = BRAssetDecodeInstructions(tx->outputs[carrier].script, tx->outputs[carrier].scriptLen, &h, insts,
                                         BR_ASSET_MAX_INSTRUCTIONS);

        for (vout = 0; layout[vout]; vout++) {
            char want = layout[vout];
            int classifier, decoder, rowc;
            BRAssetRow row;
            int32_t firstPlain = (carrier == 0) ? 1 : 0;

            if (want == 'r' || want == '-') continue;
            classifier = BRTxOutputIsAsset(tx, &tx->outputs[vout]) ? 1 : 0;
            decoder = (kind == BR_ASSET_SCRIPT_ASSET)
                ? BRAssetTargetsOutput(h.operation, h.version, BRAssetHeaderHasRules(&h), h.hasTotalQuantity,
                                       h.totalQuantity, (int32_t)vout, 1, firstPlain, 0, 0, (int32_t)tx->outCount,
                                       insts, h.instructionCount)
                : BRAssetTargetsOutput(DA_UNDEFINED, 0, 0, 0, 0, (int32_t)vout, 1, firstPlain, 0, 0,
                                       (int32_t)tx->outCount, NULL, 0);
            memset(&row, 0, sizeof(row));
            row.txid = txid;
            row.vout = (int32_t)vout;
            rowc = BRAssetRowCarrierOf(&row, tx);

            if (want == '1') {
                snprintf(msg, sizeof msg, "%s: the classifier holds output %zu", name, vout);
                check(classifier == 1, msg);
                snprintf(msg, sizeof msg, "%s: the decoder holds output %zu", name, vout);
                check(decoder == 1, msg);
                snprintf(msg, sizeof msg, "%s: the count-side carrier does not read output %zu as untargeted", name, vout);
                check(rowc != BR_ASSET_ROW_CARRIER_NOT_TARGETED, msg);
            } else {
                snprintf(msg, sizeof msg, "%s: output %zu is not held (classifier %d, decoder %d)", name, vout,
                         classifier, decoder);
                check(classifier == 0 && decoder == 0, msg);
            }
        }

        if (kind == BR_ASSET_SCRIPT_ASSET && h.operation == DA_ISSUANCE && BRAssetHeaderHasRules(&h)) {
            for (vout = 0; layout[vout]; vout++) {
                BRAssetDeliverable d = BRAssetMaxDeliverable(&h, insts, h.instructionCount, (int32_t)vout,
                                                             (int32_t)tx->outCount);
                if (layout[vout] == 'r') continue;
                snprintf(msg, sizeof msg, "%s: output %zu is bounded by the amount issued", name, vout);
                check(! d.unbounded && d.max == h.totalQuantity, msg);
            }
        }
        BRTransactionFree(tx);
    }
    fclose(f);
    check(read >= 10, "every shared vector was read");
}

static void walletChecks(void)
{
    static const char *kMnemonic =
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
    uint8_t seed[64], spk[64], payload[80];
    size_t spkLen, i;
    BRWallet *w;
    BRAddress a0;
    BRTransaction *plain, *iss, *send;
    char hexs[200];
    int plen, tookHeld = 0;

    BRBIP39DeriveKey(seed, kMnemonic, NULL);
    w = BRWalletNew(NULL, 0, BRBIP32MasterPubKeyBIP84(seed, sizeof(seed)));
    check(w != NULL, "wallet created");
    if (! w) return;
    a0 = BRWalletReceiveAddress(w, 0);
    spkLen = BRAddressScriptPubKey(spk, sizeof(spk), a0.s);
    check(spkLen > 0, "our scriptPubKey resolves");

    plain = BRTransactionNew();
    {
        UInt256 h; memset(h.u8, 0x11, 32);
        BRTransactionAddInput(plain, h, 0, 0, spk, spkLen, kPlaceholder, 0, kPlaceholder, 0, 0xffffffff);
    }
    BRTransactionAddOutput(plain, 20000000, spk, spkLen);
    finalizeTxHash(plain);
    check(BRWalletRegisterTransaction(w, plain) != 0, "plain DGB receive registered");
    BRWalletUpdateTransactions(w, &plain->txHash, 1, 700000, 1784980000);

    // The review's probe: a third party's opcode-4 issuance; Core credits output 2, which pays us.
    snprintf(hexs, sizeof hexs, "44410304%s0a10000f020510",
             "1111111111111111111111111111111111111111111111111111111111111111");
    plen = unhex(hexs, payload, sizeof(payload));
    iss = buildTx(payload, (size_t)plen, "prpp", spk, spkLen, 2, 0x22);
    iss->outputs[2].amount = 5000000;   // worth spending, so a plain send would want it
    finalizeTxHash(iss);
    check(BRWalletRegisterTransaction(w, iss) != 0, "rules issuance paying us at output 2 registered");
    BRWalletUpdateTransactions(w, &iss->txHash, 1, 700001, 1784980100);

    {
        BRUTXO o = { iss->txHash, 2 };
        check(BRWalletUtxoIsAsset(w, &o) == 1, "the rules issuance's output 2 is an asset output");
    }
    check(BRWalletBalance(w) == 20000000, "the rules issuance's output is not in the plain balance");

    send = BRWalletCreateTransaction(w, 22000000, a0.s);
    check(send == NULL, "a plain send that would need the rules issuance's output fails instead");
    if (send) BRTransactionFree(send);

    send = BRWalletCreateTransaction(w, 15000000, a0.s);
    check(send != NULL, "a plain send within the plain balance still succeeds");
    if (send) {
        for (i = 0; i < send->inCount; i++)
            if (UInt256Eq(send->inputs[i].txHash, iss->txHash)) tookHeld = 1;
        BRTransactionFree(send);
    }
    check(! tookHeld, "plain coin selection never picks the rules issuance's output");

    BRWalletFree(w);
}

int main(void)
{
    vectorChecks();
    walletChecks();
    printf(g_fail ? "\n%d CHECK(S) FAILED\n" : "\nALL PASS\n", g_fail);
    return g_fail ? 1 : 0;
}
