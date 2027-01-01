// Host KAT: CF-UNSOLICITED and CF-WINDOW-RESCAN.
//
// INVARIANTS
//   Request  a cfheaders batch enters the filter-header chain only as the answer to a getcfheaders this wallet
//            sent: the same peer (address AND port), a request outstanding, exactly the range asked for, and a stop
//            block our main chain still holds at that height. The first batch of a new chain included. Anything else
//            is dropped: no penalty (an honest answer can be late), and the driver's own request, its timeout and
//            its rotation are left exactly as they were.
//   Rescan   when the filter-header chain is replaced because peers disagree with it, every height that was scanned
//            on the replaced headers and that neither a compiled pin nor a second host stood behind is scanned
//            again, on both rebuild paths (cfheaders disagreement, cfcheckpt corroboration). A payment the replaced
//            headers hid is then found with no user action. Heights whose block is no longer resident cannot be
//            scanned again and stay as they were.
//   Never less  the stretch several hosts dispute is scanned again however many rebuilds came before; no number
//            of hosts turns a scanned height into a gap; and whatever the script, the wallet finds every payment it would
//            find with rebuilds that resume at the scan frontier (run.sh compares the two builds).
//   Bound    a height below the disputed stretch is scanned again at most CF_RESCAN_MAX times, whoever keeps forcing
//            rebuilds.
//
// HOW. The cf_reorg_rewind_kat idiom: BRPeer.c and BRPeerManager.c are #include-d for their statics, and the real
// handlers run against a real manager and wallet. Every peer holds one end of a socket pair, and every answer in here
// is built from the getcfheaders READ OFF THAT SOCKET, so "asked" means the wallet really asked. Filters are real
// BIP158 encodings; the block at PAY pays the wallet, and only its true filter says so.
//
// One case per process: argv[1] names it, "RESULT <case> PASS|FAIL". run.sh owns which arm each case must fail in.
#include <assert.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup
// The real pins cannot be met by made-up headers, so a case can plant one of its own.
#include "BRCompactFilterCheckpoints.h"
static BRCFCheckpoint g_pin;   // height 0: none
static const BRCFCheckpoint *katPinAtOrBelow(uint32_t h)
{
    return (g_pin.height > 0 && h >= g_pin.height) ? &g_pin : BRCFHighestCheckpointAtOrBelow(h);
}
#define BRCFHighestCheckpointAtOrBelow katPinAtOrBelow
#include "BRPeerManager.c"
#include "BRAddress.h"
#include "BRCFRestorePreflight.h"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"

static int g_fail = 0;
static void check(int c, const char *d) { printf(c ? "  ok   %s\n" : "  FAIL %s\n", d); if (! c) g_fail++; }

// ---- BIP158 filter, as in ../cf_gap_rescan_kat ------------------------------------------------------
#define TEST_ROTL64(x, b) (((x) << (b)) | ((x) >> (64 - (b))))
#define TEST_SIP_ROUND(v0, v1, v2, v3) \
    do { v0 += v1; v1 = TEST_ROTL64(v1, 13); v1 ^= v0; v0 = TEST_ROTL64(v0, 32); \
         v2 += v3; v3 = TEST_ROTL64(v3, 16); v3 ^= v2; \
         v0 += v3; v3 = TEST_ROTL64(v3, 21); v3 ^= v0; \
         v2 += v1; v1 = TEST_ROTL64(v1, 17); v1 ^= v2; v2 = TEST_ROTL64(v2, 32); } while (0)

static uint64_t test_siphash24(uint64_t k0, uint64_t k1, const uint8_t *data, size_t len)
{
    uint64_t v0 = 0x736f6d6570736575ULL ^ k0, v1 = 0x646f72616e646f6dULL ^ k1;
    uint64_t v2 = 0x6c7967656e657261ULL ^ k0, v3 = 0x7465646279746573ULL ^ k1;
    uint64_t m = 0;
    size_t i = 0;

    for (; i + 8 <= len; i += 8) {
        m = ((uint64_t)data[i]) | ((uint64_t)data[i+1] << 8) | ((uint64_t)data[i+2] << 16) |
            ((uint64_t)data[i+3] << 24) | ((uint64_t)data[i+4] << 32) | ((uint64_t)data[i+5] << 40) |
            ((uint64_t)data[i+6] << 48) | ((uint64_t)data[i+7] << 56);
        v3 ^= m;
        TEST_SIP_ROUND(v0, v1, v2, v3);
        TEST_SIP_ROUND(v0, v1, v2, v3);
        v0 ^= m;
    }

    m = ((uint64_t)(len & 0xff)) << 56;
    for (size_t j = 0; i + j < len; j++) m |= ((uint64_t)data[i + j]) << (8*j);
    v3 ^= m;
    TEST_SIP_ROUND(v0, v1, v2, v3);
    TEST_SIP_ROUND(v0, v1, v2, v3);
    v0 ^= m;
    v2 ^= 0xff;
    TEST_SIP_ROUND(v0, v1, v2, v3);
    TEST_SIP_ROUND(v0, v1, v2, v3);
    TEST_SIP_ROUND(v0, v1, v2, v3);
    TEST_SIP_ROUND(v0, v1, v2, v3);
    return v0 ^ v1 ^ v2 ^ v3;
}

// high 64 bits of hash*F, without a 128-bit type (the 32-bit build has none)
static uint64_t test_fastrange64(uint64_t hash, uint64_t F)
{
    uint64_t aL = hash & 0xffffffffu, aH = hash >> 32, bL = F & 0xffffffffu, bH = F >> 32;
    uint64_t ll = aL*bL, lh = aL*bH, hl = aH*bL, hh = aH*bH;
    uint64_t mid = (ll >> 32) + (lh & 0xffffffffu) + (hl & 0xffffffffu);

    return hh + (lh >> 32) + (hl >> 32) + (mid >> 32);
}

// A basic filter over one element.
static size_t oneElementFilter(UInt256 blockHash, const uint8_t *el, size_t elLen, uint8_t *out, size_t cap)
{
    uint64_t v = test_fastrange64(test_siphash24(UInt64GetLE(&blockHash.u8[0]), UInt64GetLE(&blockHash.u8[8]), el, elLen),
                                  BR_GCS_BASIC_FILTER_M);
    size_t bit = 0;
    memset(out, 0, cap);
    out[0] = 1;
    for (uint64_t q = v >> BR_GCS_BASIC_FILTER_P; q > 0; q--) { out[1 + bit/8] |= (uint8_t)(1u << (7 - bit%8)); bit++; }
    bit++;
    for (int i = BR_GCS_BASIC_FILTER_P - 1; i >= 0; i--, bit++) {
        if ((v >> i) & 1) out[1 + bit/8] |= (uint8_t)(1u << (7 - bit%8));
    }
    assert(1 + (bit + 7)/8 <= cap);
    return 1 + (bit + 7)/8;
}

// ---- fixture ----------------------------------------------------------------------------------------
#define NPEER 8
#define MAXB  36000
typedef struct {
    const BRChainParams *params;
    BRWallet *w; BRPeerManager *m;
    BRPeer *p[NPEER]; BRPeerCallbackInfo inf[NPEER]; int fd[NPEER];
    uint32_t low, start, tip;     // lowest resident block, first height of the filter-header chain, block tip
    uint32_t pay;                 // the block here pays the wallet
    uint32_t lie;                 // the forged headers leave the honest ones at this height
    uint8_t spk[64]; size_t spkLen;
    UInt256 *hash;                // [h - low]
    UInt256 *good, *bad;          // honest and forged filter header at h, [h - low]
    uint32_t savedScanned; int saves;
    uint8_t *led; size_t ledLen;  // the ledger last handed over to be stored
    int found;                    // the wallet has asked for the block at `pay`
} Fx;

static UInt256 hashOf(uint32_t h, uint32_t tag)
{
    uint8_t b[8]; UInt32SetLE(b, h); UInt32SetLE(b + 4, tag);
    UInt256 r; BRSHA256(&r, b, sizeof(b)); return r;
}

// The filter for the block at h. Honest: commits to the payment at `pay`. Forged: every filter is empty. An empty
// filter carries the block hash after N = 0 so that each has its own hash; a forged one differs in the last byte.
static size_t filterAt(Fx *f, uint32_t h, int forged, uint8_t out[64])
{
    UInt256 bh = f->hash[h - f->low];
    if (! forged && h == f->pay) return oneElementFilter(bh, f->spk, f->spkLen, out, 64);
    out[0] = 0; memcpy(out + 1, bh.u8, 32);
    if (forged && h >= f->lie) out[32] ^= 1;
    return 33;
}
static UInt256 filterHashAt(Fx *f, uint32_t h, int forged)
{
    uint8_t e[64]; size_t n = filterAt(f, h, forged, e);
    UInt256 r; BRSHA256_2(&r, e, n); return r;
}

static BRMerkleBlock *mkBlock(uint32_t h, UInt256 prev, uint32_t tag)
{
    BRMerkleBlock *b = BRMerkleBlockNew();
    b->version = 0x20000000 | BLOCK_VERSION_SHA256D;
    b->prevBlock = prev; b->blockHash = hashOf(h, tag); b->height = h;
    b->timestamp = 1790000000u + (h % 100000u)*15u; b->target = 0x1a0fffff;
    return b;
}

static void setHeaders(Fx *f, uint32_t h)
{
    uint32_t i = h - f->low;
    UInt256 a = hashOf(f->low, 0xA0);
    f->good[i] = BRGCSFilterHeader(filterHashAt(f, h, 0), i ? f->good[i - 1] : a);
    f->bad[i]  = BRGCSFilterHeader(filterHashAt(f, h, 1), i ? f->bad[i - 1] : a);
}

// Put the next block on the tip directly (the block-header path is not under test).
static void addBlock(Fx *f)
{
    uint32_t h = f->m->lastBlock ? f->tip + 1 : f->low;
    BRMerkleBlock *b = mkBlock(h, h > f->low ? f->hash[h - 1 - f->low] : hashOf(h - 1, 0), 0);
    assert(h - f->low < MAXB);
    f->hash[h - f->low] = b->blockHash;
    BRSetAdd(f->m->blocks, b);
    f->m->lastBlock = b; f->tip = h; f->m->estimatedHeight = h;
    setHeaders(f, h);
}

static void onSaveLedger(void *info, const uint8_t *bytes, size_t len)
{
    Fx *f = info; BRCFScanLedger *l = calloc(1, sizeof(*l));
    if (BRCFScanLedgerParse(l, bytes, len)) { f->savedScanned = BRCFScanLedgerScannedThrough(l); f->saves++; }
    BRCFScanLedgerFree(l); free(l);
    free(f->led); f->led = malloc(len); memcpy(f->led, bytes, len); f->ledLen = len;
}

static BRPeer *mkPeer(Fx *f, int i, uint8_t group, uint8_t host, uint16_t port)
{
    BRPeer *p = BRPeerNew(f->params->magicNumber);
    int sv[2];
    p->address.u8[10] = p->address.u8[11] = 0xff;
    p->address.u8[12] = 11; p->address.u8[13] = group; p->address.u8[15] = host;   // one /16 per group
    p->port = port;
    p->services |= SERVICES_NODE_COMPACT_FILTERS;
    ((BRPeerContext *)p)->status = BRPeerStatusConnected;
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
    fcntl(sv[1], F_SETFL, O_NONBLOCK);
    ((BRPeerContext *)p)->socket = sv[0];
    f->fd[i] = sv[1]; f->p[i] = p;
    f->inf[i] = (BRPeerCallbackInfo){ .peer = p, .manager = f->m, .hash = UINT256_ZERO };
    array_add(f->m->connectedPeers, p);
    return p;
}

static BRPeerManager *mkManager(Fx *f)
{
    BRPeerManager *m = BRPeerManagerNew(f->params, f->w, 0, NULL, 0, NULL, 0);
    BRPeerManagerSetSyncMode(m, BR_SYNC_MODE_COMPACT_FILTERS_ONLY);
    BRPeerManagerSetSaveCFLedger(m, f, onSaveLedger);
    return m;
}

// Blocks [low .. tip] resident, no filter-header chain yet, the scan armed at `start`, `n` peers in n groups.
static void fxInit(Fx *f, const BRChainParams *params, uint32_t low, uint32_t start, uint32_t tip,
                   uint32_t lie, uint32_t pay, int n)
{
    uint8_t seed[64];
    memset(f, 0, sizeof(*f));
    f->params = params; f->low = low; f->start = start; f->lie = lie; f->pay = pay;
    f->hash = calloc(MAXB, 32); f->good = calloc(MAXB, 32); f->bad = calloc(MAXB, 32);
    BRBIP39DeriveKey(seed, "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", NULL);
    f->w = BRWalletNew(NULL, 0, BRBIP32MasterPubKeyBIP84(seed, sizeof(seed)));
    f->spkLen = BRAddressScriptPubKey(f->spk, sizeof(f->spk), BRWalletReceiveAddress(f->w, 0).s);
    f->m = mkManager(f);
    f->m->lastBlock = NULL;
    while (! f->m->lastBlock || f->tip < tip) addBlock(f);
    f->m->autoFetchCFiltersEnabled = 1;
    f->m->autoFetchCFiltersStart = start;
    f->m->autoFetchCFiltersThrough = start - 1;
    BRCFScanLedgerInit(&f->m->cfLedger, start);
    for (int i = 0; i < n; i++) mkPeer(f, i, (uint8_t)(i + 1), 1, params->standardPort);
}
static void fxFree(Fx *f)
{
    BRPeerManagerFree(f->m); BRWalletFree(f->w);
    for (int i = 0; i < NPEER; i++) if (f->p[i]) close(f->fd[i]);
    free(f->hash); free(f->good); free(f->bad); free(f->led);
}

// ---- the wire ---------------------------------------------------------------------------------------
typedef struct { uint32_t start; UInt256 stop; } Ask;

// Every getcfheaders waiting on peer i's socket, oldest first; everything else read is discarded.
static int readAsks(Fx *f, int i, Ask *out, int cap)
{
    static uint8_t buf[1 << 20];
    size_t len = 0; ssize_t r; int n = 0;
    while (len < sizeof(buf) && (r = read(f->fd[i], buf + len, sizeof(buf) - len)) > 0) len += (size_t)r;
    for (size_t o = 0; o + 24 <= len; ) {
        uint32_t plen = UInt32GetLE(&buf[o + 16]);
        if (strncmp((char *)&buf[o + 4], "getcfheaders", 12) == 0 && n < cap) {
            out[n].start = UInt32GetLE(&buf[o + 25]);
            out[n].stop  = UInt256Get(&buf[o + 29]);
            n++;
        }
        o += 24 + plen;
    }
    return n;
}
static int lastAsk(Fx *f, int i, Ask *a)
{
    Ask q[64]; int n = readAsks(f, i, q, 64);
    if (n > 0) *a = q[n - 1];
    return n;
}
static uint32_t heightOf(Fx *f, UInt256 h)
{
    for (uint32_t k = f->tip; k >= f->low; k--) if (UInt256Eq(f->hash[k - f->low], h)) return k;
    return 0;
}

static void drive(Fx *f, int i)
{
    MGR_LOCK(f->m);
    _BRPeerManagerRequestNextCFHeaders(f->m, f->p[i], 0);
    MGR_UNLOCK(f->m);
}
static void timeOut(Fx *f) { f->m->cfHeadersRequestTime -= 1000; }

// Peer i relays the filter hashes [from .. to] under `stop`, honest or forged.
static void relay(Fx *f, int i, uint32_t from, uint32_t to, UInt256 stop, int forged)
{
    static UInt256 hs[MAX_CFHEADERS_RESULTS];
    for (uint32_t h = from; h <= to; h++) hs[h - from] = filterHashAt(f, h, forged);
    UInt256 prev = from > f->low ? (forged ? f->bad : f->good)[from - 1 - f->low] : hashOf(f->low, 0xA0);
    _peerRelayedCFHeaders(&f->inf[i], FILTER_TYPE_BASIC, stop, prev, hs, to - from + 1);
}
static void answer(Fx *f, int i, Ask a, int forged) { relay(f, i, a.start, heightOf(f, a.stop), a.stop, forged); }

// Peer i answers what it was last asked. 0 if it was asked nothing.
static int answerLast(Fx *f, int i, int forged)
{
    Ask a;
    if (! lastAsk(f, i, &a)) return 0;
    answer(f, i, a, forged);
    return 1;
}

static int isOut(Fx *f, uint32_t h)
{
    for (size_t k = 0; k < f->m->cfLedger.outstandingCount; k++) if (f->m->cfLedger.outstanding[k].height == h) return 1;
    return 0;
}
// Has the wallet, ever, asked for the block that pays it? Once it has, the block counts as delivered.
static int payFound(Fx *f)
{
    for (size_t k = 0; k < CF_SOLICITED_BLOCKS_MAX; k++) {
        if (! f->m->cfSolicitedBlocks[k].used || f->m->cfSolicitedBlocks[k].height != f->pay) continue;
        f->m->cfSolicitedBlocks[k].used = 0;
        BRCFScanLedgerMarkEvaluated(&f->m->cfLedger, f->pay);
        f->found = 1;
    }
    return f->found;
}
// Peer i sends the filter of every outstanding height.
static void serveFilters(Fx *f, int i, int forged)
{
    static uint32_t hs[CF_OUTSTANDING_MAX]; size_t n = f->m->cfLedger.outstandingCount;
    for (size_t k = 0; k < n; k++) hs[k] = f->m->cfLedger.outstanding[k].height;
    for (size_t k = 0; k < n; k++) {
        uint8_t e[64]; size_t len = filterAt(f, hs[k], forged, e);
        _peerRelayedCFilter(&f->inf[i], FILTER_TYPE_BASIC, f->hash[hs[k] - f->low], e, len);
    }
}
static uint32_t cfNext(Fx *f) { return f->m->compactFilterChain ? BRCompactFilterChainNextHeight(f->m->compactFilterChain) : 0; }
static uint32_t scanned(Fx *f) { return BRCFScanLedgerScannedThrough(&f->m->cfLedger); }

// Peer i serves headers and filters until the scan is at the tip.
static void syncFrom(Fx *f, int i, int forged)
{
    for (int k = 0; k < 12 && (cfNext(f) <= f->tip || scanned(f) < f->tip); k++) {   // a peer we refuse gives up
        Ask q;
        for (int j = 0; j < NPEER; j++) if (j != i && f->p[j]) while (lastAsk(f, j, &q));   // the others stay silent
        drive(f, i);
        if (! answerLast(f, i, forged)) { timeOut(f); }
        serveFilters(f, i, forged);
        // the forward fetch KeepAlive would drive
        MGR_LOCK(f->m);
        uint32_t from = f->m->autoFetchCFiltersThrough + 1, to = cfNext(f) - 1;
        if (f->m->compactFilterChain && from <= to && f->m->cfLedger.outstandingCount == 0) {
            if (to > from + MAX_CFILTERS_RESULTS - 1) to = from + MAX_CFILTERS_RESULTS - 1;
            if (_BRPeerManagerRequestCFiltersLocked(f->m, from, to, f->p[i]) > 0) {
                f->m->autoFetchCFiltersThrough = to;
                BRCFScanLedgerRecordRequested(&f->m->cfLedger, from, to, f->p[i]->address, f->p[i]->port, (uint32_t)time(NULL));
            }
        }
        MGR_UNLOCK(f->m);
        serveFilters(f, i, forged);
        payFound(f);
    }
}

// Above the top compiled pin, with no 1000-multiple in [start .. start + 800].
static uint32_t aboveTable(void) { return BRCFTopCheckpointHeight() + 1010u; }

// The common start of the request cases: honest chain through tip - 10, scan caught up, then ten new blocks.
static void requestFx(Fx *f, const BRChainParams *params, uint32_t start, int n)
{
    fxInit(f, params, start - 20, start, start + 20, UINT32_MAX, 0, n);
    syncFrom(f, 0, 0);
    check(cfNext(f) == f->tip + 1 && scanned(f) == f->tip, "setup: chain and scan are at the tip");
    for (int i = 0; i < 10; i++) addBlock(f);
    for (int i = 0; i < n; i++) { Ask a; while (lastAsk(f, i, &a)); }
}

typedef struct { uint32_t next, through; time_t when; UInt128 peer; int mis, dis; } Snap;
static Snap snap(Fx *f)
{
    return (Snap){ cfNext(f), f->m->cfHeadersRequestedThrough, f->m->cfHeadersRequestTime, f->m->cfHeadersPeerAddr,
                   f->m->misbehavinCount, f->m->cfDisagreedCount };
}
static int same(Snap a, Snap b)
{
    return a.next == b.next && a.through == b.through && a.when == b.when && UInt128Eq(a.peer, b.peer) &&
           a.mis == b.mis && a.dis == b.dis;
}

// ---- cases: request ---------------------------------------------------------------------------------

static void case_unrequested_batch_dropped(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 3);
    drive(&f, 0);
    Snap s = snap(&f);
    // continues our tip, runs past the block tip, stops on a block nobody knows
    relay(&f, 1, s.next, f.tip, hashOf(1, 0xEE), 0);
    check(same(s, snap(&f)), "a batch nobody asked for changes nothing: chain, driver, penalties");
    relay(&f, 0, s.next, f.tip, hashOf(1, 0xEE), 0);
    check(same(s, snap(&f)), "nor does one from the asked peer under a stop block we did not name");
    relay(&f, 0, s.next + 3, f.tip, f.hash[f.tip - f.low], 0);
    check(same(s, snap(&f)), "nor one under the right stop block with fewer headers than asked");
    check(answerLast(&f, 0, 0) && cfNext(&f) == f.tip + 1, "the answer to the request then extends the chain");
    fxFree(&f);
}

static void case_other_peer_dropped(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 3);
    mkPeer(&f, 3, 1, 1, BRMainNetParams.standardPort + 1);   // peer 0's address, another port
    Ask a; drive(&f, 0);
    check(lastAsk(&f, 0, &a) == 1, "setup: peer 0 is asked");
    Snap s = snap(&f);
    answer(&f, 1, a, 0);
    check(same(s, snap(&f)), "the asked range from a peer that was not asked is dropped");
    answer(&f, 3, a, 0);
    check(same(s, snap(&f)), "...and from another port of the asked peer's address");
    answer(&f, 0, a, 0);
    check(cfNext(&f) == f.tip + 1, "peer 0's own answer extends the chain");
    s = snap(&f);
    answer(&f, 0, a, 0);
    check(s.next == cfNext(&f) && s.mis == f.m->misbehavinCount, "the same answer again changes nothing");
    fxFree(&f);
}

static void case_first_anchor_dropped(void)
{
    uint32_t start = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, start - 20, start, start + 20, UINT32_MAX, 0, 3);
    relay(&f, 1, start, f.tip, f.hash[f.tip - f.low], 1);
    check(f.m->compactFilterChain == NULL, "an unrequested batch anchors no chain, even with the right range");
    drive(&f, 0);
    relay(&f, 1, start, f.tip, f.hash[f.tip - f.low], 1);
    check(f.m->compactFilterChain == NULL, "...nor while another peer is asked");
    check(answerLast(&f, 0, 0) && f.m->compactFilterChain != NULL && BRCompactFilterChainStartHeight(f.m->compactFilterChain) == start,
          "the asked peer's answer anchors it");
    check(f.m->misbehavinCount == 0, "no penalty");
    fxFree(&f);
}

static void case_short_answer_dropped_and_rotated(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 3);
    Ask a; drive(&f, 0);
    check(lastAsk(&f, 0, &a) == 1 && heightOf(&f, a.stop) == f.tip, "setup: peer 0 is asked through the tip");
    Snap s = snap(&f);
    relay(&f, 0, a.start, a.start + 4, f.hash[a.start + 4 - f.low], 0);   // half of it, honestly labelled
    check(same(s, snap(&f)), "an answer shorter than asked is dropped, no penalty, the request still running");
    timeOut(&f); drive(&f, 0);
    int via = -1; for (int i = 1; i < 3; i++) if (lastAsk(&f, i, &a)) { via = i; answer(&f, i, a, 0); }
    check(via > 0 && cfNext(&f) == f.tip + 1, "the timeout moves the request to another peer, whose answer extends the chain");
    fxFree(&f);
}

// One request, one answer: a lone peer cannot spend a single request three times to force a rebuild.
static void case_answer_counts_once(void)
{
    Fx f; requestFx(&f, &BRTestNetParams, 5010, 1);
    f.lie = f.start; for (uint32_t h = f.low; h <= f.tip; h++) setHeaders(&f, h);
    Ask a; drive(&f, 0);
    check(lastAsk(&f, 0, &a) == 1, "setup: the lone peer is asked once");
    for (int k = 0; k < CF_SINGLE_PEER_REANCHOR_ROUNDS; k++) answer(&f, 0, a, 1);
    check(f.m->cfSingleDisagreeRounds == 1 && f.m->cfReanchorCount == 0, "its answer sent three times is one round");
    fxFree(&f);
}

static void case_source_is_who_answered(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 3);
    Ask a; drive(&f, 0); lastAsk(&f, 0, &a);
    timeOut(&f); drive(&f, 0);
    check(! UInt128Eq(f.m->cfHeadersPeerAddr, f.p[0]->address), "setup: the request moved to another peer");
    answer(&f, 0, a, 0);
    check(cfNext(&f) == f.tip + 1 && UInt128Eq(f.m->cfHeadersPeerAddr, f.p[0]->address),
          "the peer whose late answer extended the chain is its source");
    fxFree(&f);
}

// Peer i's connection closes, through the core's own handler, and the same node connects again.
static void reconnect(Fx *f, int i, uint8_t group, uint8_t host)
{
    int fd = f->fd[i];
    f->m->maxConnectCount = 0;                      // nothing is dialled in its place
    ((BRPeerContext *)f->p[i])->status = BRPeerStatusDisconnected;
    _peerDisconnected(&f->inf[i], 0);
    close(fd);
    mkPeer(f, i, group, host, f->params->standardPort);
}

// What a peer was asked goes with its connection, and what everyone was asked goes with the chain it was about.
static void case_old_requests_forgotten(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 2);
    Ask a; drive(&f, 0); lastAsk(&f, 0, &a);
    reconnect(&f, 0, 1, 1);
    Snap s = snap(&f);
    answer(&f, 0, a, 0);
    check(s.next == cfNext(&f), "a new connection owes no answer to the last one's request");
    // asked before its connect callback ran: that request stands
    MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
    drive(&f, 0); check(lastAsk(&f, 0, &a) == 1, "the new connection is asked");
    MGR_LOCK(f.m); _BRPeerManagerOnFilterCapablePeerConnected(f.m, &f.inf[0], f.p[0]); MGR_UNLOCK(f.m);
    answer(&f, 0, a, 0);
    check(cfNext(&f) == f.tip + 1, "a request sent before the connect callback ran is answered");
    fxFree(&f);

    requestFx(&f, &BRMainNetParams, aboveTable(), 5);
    f.lie = UINT32_MAX - 1;
    drive(&f, 0); lastAsk(&f, 0, &a);
    MGR_LOCK(f.m); _BRPeerManagerReanchorAtFloorLocked(f.m, 1); MGR_UNLOCK(f.m);
    check(f.m->compactFilterChain == NULL && f.m->autoFetchCFiltersStart == a.start, "setup: the chain is gone, the same range is wanted");
    Ask b; int via = lastAsk(&f, 0, &b) ? 0 : 1;
    check(via == 1, "setup: another peer is asked for it");
    answer(&f, 0, a, 0);
    check(f.m->compactFilterChain == NULL, "an answer to a request about the old chain does not anchor the new one");
    fxFree(&f);
}

// ---- cases: honest peers keep working (every arm) ---------------------------------------------------

static void case_late_answer_no_penalty(void)
{
    for (int lateFirst = 0; lateFirst < 2; lateFirst++) {
        Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 3);
        Ask a, b; drive(&f, 0); lastAsk(&f, 0, &a);
        timeOut(&f); drive(&f, 0);
        int via = lastAsk(&f, 1, &b) ? 1 : lastAsk(&f, 2, &b) ? 2 : 0;
        check(via > 0, "setup: the timed-out request moved to another peer");
        answer(&f, lateFirst ? 0 : via, lateFirst ? a : b, 0);
        check(cfNext(&f) == f.tip + 1, "whichever asked peer answers first extends the chain");
        answer(&f, lateFirst ? via : 0, lateFirst ? b : a, 0);
        check(cfNext(&f) == f.tip + 1 && f.m->misbehavinCount == 0 && f.m->cfDisagreedCount == 0,
              "the other answer costs its peer nothing");
        check(BRPeerConnectStatus(f.p[0]) == BRPeerStatusConnected && BRPeerConnectStatus(f.p[via]) == BRPeerStatusConnected,
              "...and both stay connected");
        fxFree(&f);
    }
}

// A lone peer slower than the timeout, with a new block before every retry: its answers are always to the request
// before the last. It must still carry the chain forward.
static void case_slow_lone_peer_progresses(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 1);
    Ask a, prev; uint32_t next0 = cfNext(&f);
    drive(&f, 0); check(lastAsk(&f, 0, &prev) == 1, "setup: asked");
    for (int k = 0; k < 5; k++) {
        addBlock(&f); timeOut(&f); drive(&f, 0);
        int got = lastAsk(&f, 0, &a);
        answer(&f, 0, prev, 0);
        if (got) prev = a;
        if (lastAsk(&f, 0, &a)) prev = a;    // the continuation the append asked for
    }
    check(cfNext(&f) > next0 + 9, "a peer slower than the timeout still extends the chain");
    check(f.m->misbehavinCount == 0, "...unpenalised");
    fxFree(&f);
}

static void case_reorg_between_request_and_answer(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 2);
    Ask a; drive(&f, 0); lastAsk(&f, 0, &a);
    UInt256 old = f.hash[f.tip - f.low];
    // the tip is replaced; the filter-header chain had not reached it
    BRMerkleBlock *b = mkBlock(f.tip, f.hash[f.tip - 1 - f.low], 7);
    f.hash[f.tip - f.low] = b->blockHash; BRSetAdd(f.m->blocks, b); f.m->lastBlock = b;
    uint32_t next = cfNext(&f), tip = f.tip;
    relay(&f, 0, a.start, tip, old, 0);
    check(cfNext(&f) == next && f.m->misbehavinCount == 0 && f.m->cfDisagreedCount == 0,
          "an answer ending on the replaced block is dropped without penalty");
    setHeaders(&f, tip);
    drive(&f, 1);                                   // no timeout to wait for
    int via = lastAsk(&f, 0, &a) ? 0 : lastAsk(&f, 1, &a) ? 1 : -1;
    if (via >= 0) answer(&f, via, a, 0);
    check(cfNext(&f) == tip + 1, "the range is asked again at once and the chain follows the new tip");
    fxFree(&f);
}

static void case_testnet_and_own_node(void)
{
    Fx f; requestFx(&f, &BRTestNetParams, 5010, 1);
    drive(&f, 0); answerLast(&f, 0, 0);
    check(cfNext(&f) == f.tip + 1, "testnet: the asked peer's answer extends the chain");
    fxFree(&f);

    requestFx(&f, &BRMainNetParams, aboveTable(), 1);
    BRPeerManagerSetPinnedPeer(f.m, f.p[0]->address, f.p[0]->port, /*exclusive=*/1);
    drive(&f, 0); answerLast(&f, 0, 0);
    check(cfNext(&f) == f.tip + 1, "own node, exclusive: its answer extends the chain");
    fxFree(&f);
}

static void case_rebuilt_manager(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 1);
    size_t n = BRCompactFilterChainSerialize(f.m->compactFilterChain, NULL, 0);
    uint8_t *buf = malloc(n); BRCompactFilterChainSerialize(f.m->compactFilterChain, buf, n);
    BRPeerManagerFree(f.m); close(f.fd[0]);
    f.m = mkManager(&f);
    UInt256 prev = hashOf(f.low - 1, 0);
    for (uint32_t h = f.low; h <= f.tip; h++) {
        BRMerkleBlock *b = mkBlock(h, prev, 0); prev = b->blockHash;
        BRSetAdd(f.m->blocks, b); f.m->lastBlock = b;
    }
    BRPeerManagerSetCompactFilterChain(f.m, BRCompactFilterChainDeserialize(buf, n)); free(buf);
    uint32_t next = cfNext(&f);
    f.m->autoFetchCFiltersEnabled = 1; f.m->autoFetchCFiltersStart = next; f.m->autoFetchCFiltersThrough = next - 1;
    BRCFScanLedgerInit(&f.m->cfLedger, next);
    mkPeer(&f, 0, 1, 1, BRMainNetParams.standardPort);
    MGR_LOCK(f.m); _BRPeerManagerOnFilterCapablePeerConnected(f.m, &f.inf[0], f.p[0]); MGR_UNLOCK(f.m);
    check(answerLast(&f, 0, 0) && cfNext(&f) == f.tip + 1, "a rebuilt manager asks on connect and takes the answer");
    fxFree(&f);
}

// The probes that follow a disagreement are requests too: three hosts that answer them still win the chain back.
static void case_probe_answers_count(void)
{
    Fx f; requestFx(&f, &BRMainNetParams, aboveTable(), 4);
    f.lie = f.start; for (uint32_t h = f.low; h <= f.tip; h++) setHeaders(&f, h);
    drive(&f, 1);
    check(answerLast(&f, 1, 1) && f.m->cfDisagreedCount == 1, "setup: the asked peer contradicts our tip");
    check(answerLast(&f, 2, 1) && answerLast(&f, 3, 1), "the other filter peers are probed, and answer");
    check(f.m->cfReanchorCount == 1 && f.m->compactFilterChain == NULL, "three agreeing hosts replace the chain");
    fxFree(&f);
}

// ---- cases: rescan ----------------------------------------------------------------------------------

// One new block; peers a, b, c (in turn asked, probed, probed) say our tip is wrong. `forged` is what they claim.
static void disagree(Fx *f, int a, int b, int c, int forged)
{
    addBlock(f);
    MGR_LOCK(f->m); f->m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f->m);
    Ask q; for (int i = 0; i < NPEER; i++) if (f->p[i]) while (lastAsk(f, i, &q));
    drive(f, a);
    answerLast(f, a, forged);
    if (b >= 0) answerLast(f, b, forged);
    if (c >= 0) answerLast(f, c, forged);
}
// The honest peer that was asked for the new chain's first batch answers; then peer `via` serves the rest.
static void heal(Fx *f, int via)
{
    MGR_LOCK(f->m); f->m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f->m);
    Ask q; for (int i = 0; i < NPEER; i++) if (f->p[i]) while (lastAsk(f, i, &q));
    syncFrom(f, via, 0);
}

static void case_quorum_rebuild_rescans(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 30, s + 40, 4);
    syncFrom(&f, 0, 1);
    check(scanned(&f) == f.tip && ! payFound(&f), "setup: forged headers and filters scanned to the tip, the payment missed");
    f.saves = 0;
    disagree(&f, 1, 2, 3, 0);
    check(f.m->cfReanchorCount == 1 && f.m->compactFilterChain == NULL, "setup: three honest hosts win the chain back");
    printf("  after the rebuild: scan resumes at %u; the forged stretch began at %u; the payment is at %u\n",
           BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger), f.lie, f.pay);
    check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) <= f.lie, "no forged height is left reading as scanned");
    check(f.saves > 0 && f.savedScanned < f.lie, "...nor in the stored ledger, before the new chain is stored");
    heal(&f, 2);
    check(payFound(&f), "the hidden payment's block is asked for, with no user action");
    fxFree(&f);
}

static void case_corroborated_rebuild_rescans(void)
{
    // The lie starts more than 1000 below the one height the re-check compares.
    uint32_t s = aboveTable();
    uint32_t h = BRCFTopCheckpointHeight() + 3000u;
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, h + 20, s + 30, s + 40, 4);
    syncFrom(&f, 0, 1);
    check(scanned(&f) == f.tip && ! payFound(&f), "setup: forged headers and filters scanned to the tip, the payment missed");
    for (int i = 1; i <= 2; i++) {
        MGR_LOCK(f.m);
        int k = _cfCkAskSlot(f.m, f.p[i], 1);
        f.m->cfCkAskThrough[k] = 0; f.m->cfCkAskSeen[k] = f.tip;
        _BRPeerManagerRequestCFCheckptLocked(f.m, f.p[i], /*recheck=*/1);
        MGR_UNLOCK(f.m);
        check(answerLast(&f, i, 0), "setup: a second host answers the re-check probe");
    }
    check(f.m->cfReanchorCount == 1 && f.m->compactFilterChain == NULL, "setup: two honest hosts rebuild the chain");
    printf("  after the rebuild: scan resumes at %u; the forged stretch began at %u\n",
           BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger), f.lie);
    check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) <= f.lie, "no forged height is left reading as scanned");
    heal(&f, 2);
    check(payFound(&f), "the hidden payment's block is asked for, with no user action");
    fxFree(&f);
}

static void case_lone_hatch_rescans(void)
{
    Fx f; fxInit(&f, &BRTestNetParams, 5000, 5010, 5070, 5040, 5050, 1);
    syncFrom(&f, 0, 1);
    check(scanned(&f) == f.tip && ! payFound(&f), "setup (testnet): the payment is missed");
    ((BRPeerContext *)f.p[0])->status = BRPeerStatusDisconnected;
    mkPeer(&f, 1, 2, 1, BRTestNetParams.standardPort);
    for (int r = 0; r < CF_SINGLE_PEER_REANCHOR_ROUNDS; r++) disagree(&f, 1, -1, -1, 0);
    check(f.m->cfReanchorCount == 1, "setup: the lone-peer rounds rebuild the chain");
    heal(&f, 1);
    check(payFound(&f), "the hidden payment's block is asked for");
    fxFree(&f);
}

static void case_backed_heights_not_rescanned(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 80, 0, 4);
    syncFrom(&f, 0, 0);
    uint32_t backed = f.tip;                    // peer 1's next batch continues it: a second host stands behind it
    addBlock(&f); drive(&f, 1); answerLast(&f, 1, 0); serveFilters(&f, 1, 0);
    while (f.tip < s + 1200) addBlock(&f);          // the disputed stretch itself starts above that
    MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
    syncFrom(&f, 1, 1);
    check(scanned(&f) == f.tip, "setup: scanned to the tip, forged from s + 80");
    disagree(&f, 0, 2, 3, 0);
    printf("  scan resumes at %u; two hosts stood behind the chain through %u\n",
           BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger), backed);
    check(f.m->cfReanchorCount == 1 && BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == backed + 1,
          "the scan goes back to just above what two hosts stood behind, and no lower");
    heal(&f, 0); f.m->cfReanchorCount = 0;
    drive(&f, 2); addBlock(&f); drive(&f, 2); answerLast(&f, 2, 0); heal(&f, 2);
    uint32_t next = cfNext(&f);
    disagree(&f, 1, 3, 0, 1);
    check(f.m->cfReanchorCount == 1 && BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == next - 1000,
          "the last 1000 heights are scanned again when several hosts dispute them, whoever stood behind them");
    fxFree(&f);
}

// Blocks under `floor` leave memory, as the pruner frees them.
static void dropBlocksBelow(Fx *f, uint32_t floor)
{
    for (uint32_t h = f->low; h < floor; h++) {
        BRMerkleBlock k; k.blockHash = f->hash[h - f->low];
        BRMerkleBlock *b = BRSetRemove(f->m->blocks, &k); if (b) BRMerkleBlockFree(b);
    }
    f->m->floorMemoValid = 0; f->m->mainIndexCount = 0;
}

// Peers a and b (another network group each) answer the single-height re-check.
static void recheck(Fx *f, int a, int b, int forged)
{
    int v[2] = { a, b };
    for (int j = 0; j < 2; j++) {
        Ask q; while (lastAsk(f, v[j], &q));
        MGR_LOCK(f->m);
        int k = _cfCkAskSlot(f->m, f->p[v[j]], 1);
        f->m->cfCkAskThrough[k] = 0; f->m->cfCkAskSeen[k] = f->tip;
        _BRPeerManagerRequestCFCheckptLocked(f->m, f->p[v[j]], /*recheck=*/1);
        MGR_UNLOCK(f->m);
        answerLast(f, v[j], forged);
    }
}

// Peers 1, 2 and 3 replace the chain `times` times; clean appends restore the re-anchor budget in between.
static void burn(Fx *f, int times, int *forged)
{
    for (int r = 0; r < times; r++) {
        disagree(f, 1, 2, 3, ! *forged);
        *forged = ! *forged;
        for (int k = 0; k <= CF_REANCHOR_REFUND_CLEAN_APPENDS + 1; k++) {
            if (k > 0) addBlock(f);
            MGR_LOCK(f->m); f->m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f->m);
            syncFrom(f, 1, *forged);
        }
    }
}

// The bound is already spent when several hosts replace the chain, through the re-check or (viaQuorum) through
// cfheaders: the stretch they dispute is scanned again all the same.
static void spentBound(int viaQuorum)
{
    uint32_t s = aboveTable(), h = BRCFTopCheckpointHeight() + 2000u;
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 20, s + 900, 5);
    int forged = 0;
    syncFrom(&f, 0, 0);
    burn(&f, 3, &forged);
    while (f.tip < h + 20) addBlock(&f);
    MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
    syncFrom(&f, 1, 1);
    check(forged == 1 && scanned(&f) == f.tip && ! payFound(&f), "setup: the forged chain is scanned, the payment missed");
    int c0 = f.m->cfReanchorCount;
    if (! viaQuorum) {
        ((BRPeerContext *)f.p[2])->status = ((BRPeerContext *)f.p[3])->status = BRPeerStatusDisconnected;
        recheck(&f, 0, 4, 0);
    }
    else disagree(&f, 0, 2, 4, 0);
    check(f.m->cfReanchorCount == c0 + 1, "setup: honest hosts rebuild the chain");
    heal(&f, 0);
    check(payFound(&f), viaQuorum ? "quorum: the payment is found though the bound was spent"
                                           : "re-check: the payment is found though the bound was spent");
    fxFree(&f);
}
static void case_spent_bound_keeps_disputed_window(void) { spentBound(0); spentBound(1); }

// Peers 5, 6 and 7 are one host. It alone is connected, and has the chain replaced: only the bounded part of the
// rescan serves such a rebuild, so what comes back is what nobody else stood behind.
static void oneHostRebuilds(Fx *f, int forged)
{
    for (int i = 0; i < 5; i++) if (f->p[i]) ((BRPeerContext *)f->p[i])->status = BRPeerStatusDisconnected;
    for (int i = 5; i < 8; i++) mkPeer(f, i, 9, 9, (uint16_t)(12024 + i));
    disagree(f, 5, 6, 7, forged);
}

// Replace every block from `fork` up with a branch one block longer.
static void reorg(Fx *f, uint32_t fork, uint32_t tag)
{
    UInt256 prev = f->hash[fork - 1 - f->low];
    uint32_t top = f->tip + 1;
    BRMerkleBlock *b = NULL;
    for (uint32_t h = fork; h <= top; h++) {
        b = mkBlock(h, prev, tag); prev = b->blockHash;
        f->hash[h - f->low] = b->blockHash; BRSetAdd(f->m->blocks, b);
    }
    f->m->lastBlock = b; f->tip = top; f->m->estimatedHeight = top;
    f->m->mainIndexCount = 0; f->m->floorMemoValid = 0;
    for (uint32_t h = f->low; h <= f->tip; h++) setHeaders(f, h);
    MGR_LOCK(f->m); _BRPeerManagerCFFollowReorgLocked(f->m, fork, f->p[0]); f->m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f->m);
    Ask q; for (int i = 0; i < NPEER; i++) if (f->p[i]) while (lastAsk(f, i, &q));
}

// Two hosts stood behind the old branch. Nobody but their one source stands behind the new one's headers.
static void case_backing_ends_at_a_fork(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, UINT32_MAX, 0, 5);
    syncFrom(&f, 0, 0);
    addBlock(&f); drive(&f, 1); answerLast(&f, 1, 0); heal(&f, 1);
    addBlock(&f); drive(&f, 2); answerLast(&f, 2, 0); heal(&f, 2);   // two hosts through s + 61
    f.lie = s + 40; f.pay = s + 45;
    reorg(&f, s + 40, 9);
    syncFrom(&f, 0, 1);
    check(scanned(&f) == f.tip && ! payFound(&f), "setup: the new branch is scanned on forged headers");
    oneHostRebuilds(&f, 0);
    check(f.m->cfReanchorCount == 1 && BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == s + 40,
          "the replaced heights are scanned again, from the fork");
    heal(&f, 5);
    check(payFound(&f), "the payment on the new branch is found");
    fxFree(&f);
}

// The bound counts blocks and a scan. New blocks (a reorg), a new scan or a new chain are not what it counted: a
// rebuild by one host, which only the bounded part serves, has their payment found.
static void case_bound_forgets_what_was_replaced(void)
{
    static const char *what[3] = { "a reorg: the payment on the new branch is found",
                                   "a scan armed again: the payment is found", "a chain set again: the payment is found" };
    for (int how = 0; how < 3; how++) {
        uint32_t s = aboveTable();
        Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 20, 0, 1);
        mkPeer(&f, 4, 4, 4, 12024);
        for (int i = 1; i <= 3; i++) mkPeer(&f, i, 9, 9, (uint16_t)(12024 + i));   // one host
        int forged = 0;
        syncFrom(&f, 0, 0);
        if (how == 0) {                             // one run ends: a second host stands above it, then another rebuild
            disagree(&f, 1, 2, 3, 1); heal(&f, 0);
            addBlock(&f); drive(&f, 4); answerLast(&f, 4, 0); heal(&f, 4);
            addBlock(&f); drive(&f, 0); answerLast(&f, 0, 0); heal(&f, 0);
            disagree(&f, 1, 2, 3, 1); heal(&f, 0);
            check(f.m->cfRescanSettled >= s + 50, "a run is settled");
            f.lie = s + 40; f.pay = s + 45;
            reorg(&f, s + 40, 9);
        }
        else {
            burn(&f, 3, &forged);
            check(f.m->cfRescanCount == CF_RESCAN_MAX, "the bound is spent");
            f.pay = s + 45;                         // the forged headers held now already leave it out
            for (uint32_t h = f.low; h <= f.tip; h++) setHeaders(&f, h);
            if (how == 1) BRPeerManagerEnableAutoCompactFilterFetch(f.m, s);
            else {
                BRPeerManagerSetCompactFilterChain(f.m, NULL);
                MGR_LOCK(f.m);
                f.m->autoFetchCFiltersStart = s; f.m->autoFetchCFiltersThrough = s - 1;
                _BRPeerManagerReinitCFLedgerLocked(f.m, s);
                MGR_UNLOCK(f.m);
            }
            MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; f.m->cfReanchorCount = 0; MGR_UNLOCK(f.m);
        }
        syncFrom(&f, 0, 1);
        check(scanned(&f) == f.tip && ! payFound(&f), "scanned again from the start on forged headers, the payment missed");
        int c0 = f.m->cfReanchorCount;
        disagree(&f, 1, 2, 3, 0);
        check(f.m->cfReanchorCount == c0 + 1, "setup: one host rebuilds the chain");
        heal(&f, 4);
        check(payFound(&f), what[how]);
        fxFree(&f);
    }
}

// Two hosts stood behind the chain; it is rebuilt, and what they said of it says nothing about the new one.
static void case_backing_ends_with_the_chain(void)
{
    uint32_t s = aboveTable(), h = BRCFTopCheckpointHeight() + 2000u;
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, h + 10, h - 500, 0, 5);
    syncFrom(&f, 0, 0);
    addBlock(&f); drive(&f, 1); answerLast(&f, 1, 0); heal(&f, 1);
    addBlock(&f); drive(&f, 0); answerLast(&f, 0, 0); heal(&f, 0);
    recheck(&f, 2, 3, 1);
    check(f.m->compactFilterChain == NULL, "setup: two hosts rebuild the chain below what two others stood behind");
    MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; f.m->cfReanchorCount = 0; MGR_UNLOCK(f.m);
    syncFrom(&f, 2, 1);
    check(scanned(&f) == f.tip, "setup: one host's forged headers are scanned to the tip");
    oneHostRebuilds(&f, 0);
    check(f.m->cfReanchorCount == 1, "setup: it is rebuilt again");
    printf("  %u rebuild(s), the scan resumes at h%+d, the lie began at h-500\n", f.m->cfReanchorCount,
           (int)(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) - h));
    check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) <= f.lie, "the forged heights are scanned again");
    fxFree(&f);
}

static void case_pin_backs_what_is_below_it(void)
{
    for (int match = 0; match < 2; match++) {
        uint32_t s = aboveTable();
        Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 1200, s + 30, 0, 4);
        syncFrom(&f, 0, 1);
        g_pin.height = s + 20; g_pin.filterHeader = match ? f.bad[s + 20 - f.low] : hashOf(1, 0xCC);
        disagree(&f, 1, 2, 3, 0);
        g_pin.height = 0;
        check(f.m->cfReanchorCount == 1 && BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == (match ? s + 21 : s),
              match ? "what a matching pin covers is not scanned again, what is above it is"
                    : "a pin the chain does not match backs nothing");
        fxFree(&f);
    }
}

// The scan is honest and complete, and its older blocks have left memory. One host (on three ports), or the user's own
// node as the only peer allowed, has the chain replaced.
static void case_one_host_makes_no_gap(void)
{
    for (int own = 0; own < 2; own++) {
        uint32_t s = aboveTable();
        Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 10, 0, 1);
        if (own) BRPeerManagerSetPinnedPeer(f.m, f.p[0]->address, f.p[0]->port, /*exclusive=*/1);
        else for (int i = 1; i <= 3; i++) mkPeer(&f, i, 9, 9, (uint16_t)(12024 + i));
        syncFrom(&f, 0, 0);
        check(scanned(&f) == f.tip, "setup: honestly scanned to the tip");
        dropBlocksBelow(&f, s + 30);
        uint32_t before = scanned(&f);
        if (own) for (int r = 0; r < CF_SINGLE_PEER_REANCHOR_ROUNDS; r++) disagree(&f, 0, -1, -1, 1);
        else disagree(&f, 1, 2, 3, 1);
        check(f.m->cfReanchorCount == 1 && f.m->compactFilterChain == NULL, "setup: the chain is replaced");
        check(BRPeerManagerAbandonedBelow(f.m) == 0, own ? "own node: no scanned height becomes a gap"
                                                         : "one host on three ports: no scanned height becomes a gap");
        if (own) check(scanned(&f) >= before, "own node: what it stood behind is not scanned again");
        fxFree(&f);
    }
}

// Everything is scanned and the older blocks have left memory. Several hosts, in as many network groups, have the chain
// replaced, through cfheaders or through the re-check. What is resident is scanned again; what is not stays scanned,
// and never becomes a gap, which would hold sends.
static void case_below_floor_stays_scanned(void)
{
    static const char *resident[3] = { "quorum: the resident part is scanned again",
        "quorum, a long chain: the disputed stretch is scanned again", "re-check: the disputed stretch is scanned again" };
    static const char *noGap[3] = { "quorum: no scanned height becomes a gap",
        "quorum, a long chain: no scanned height becomes a gap", "re-check: no scanned height becomes a gap" };
    for (int how = 0; how < 3; how++) {
        uint32_t s = aboveTable(), h = BRCFTopCheckpointHeight() + 3000u;
        uint32_t tip = how == 0 ? s + 60 : h + 20, floor = how == 0 ? s + 30 : h - 200;
        Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, tip, how == 0 ? s + 10 : h - 5, 0, how == 2 ? 3 : 4);
        syncFrom(&f, 0, how == 0);
        check(scanned(&f) == f.tip, "setup: scanned to the tip");
        dropBlocksBelow(&f, floor);
        if (how == 2) recheck(&f, 1, 2, 1);
        else disagree(&f, 1, 2, 3, how == 1);
        check(f.m->cfReanchorCount == 1 && f.m->compactFilterChain == NULL, "setup: the chain is replaced");
        check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == floor, resident[how]);
        check(BRPeerManagerAbandonedBelow(f.m) == 0, noGap[how]);
        fxFree(&f);
    }
}

// What a cold start would decide from the ledger last handed over and the block window the core would store now.
static BRCFRestoreReset coldStart(Fx *f)
{
    BRMerkleBlock **w = calloc(SAVE_BLOCK_COUNT, sizeof(*w)), *b = f->m->lastBlock;
    size_t n = 0, len = 0;
    for (; b && n < SAVE_BLOCK_COUNT; n++) { w[n] = b; b = BRSetGet(f->m->blocks, &b->prevBlock); }
    uint8_t *blob = _serializeSavedBlocks(w, n, &len);
    BRCFRestoreReset r = BRCFRestorePreflight(f->led, f->ledLen, 1, blob, len, 1, 1, 1);
    free(blob); free(w);
    return r;
}

// More blocks are resident than are ever stored. All were scanned on one host's word, and the chain is replaced: the
// scan goes back no further than the stored window reaches, now and after the blocks that come before its next save,
// so a cold start resumes.
static void case_rescan_stays_inside_the_stored_window(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 34000, UINT32_MAX, 0, 1);
    for (int i = 1; i <= 3; i++) mkPeer(&f, i, 9, 9, (uint16_t)(12024 + i));
    for (int k = 0; k < 6; k++) syncFrom(&f, 0, 0);
    check(scanned(&f) == f.tip, "setup: scanned to the tip");
    f.lie = s + 33990; for (uint32_t h = f.lie; h <= f.tip; h++) setHeaders(&f, h);
    disagree(&f, 1, 2, 3, 1);
    check(f.m->cfReanchorCount == 1 && f.m->compactFilterChain == NULL, "setup: the chain is replaced");
    check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == f.tip - (SAVE_BLOCK_COUNT - SAVE_BLOCK_INTERVAL),
          "the scan goes back as deep as the stored block window is sure to reach");
    check(coldStart(&f) == BR_CF_RESTORE_RESUME, "a cold start resumes");
    for (int i = 0; i < 1500; i++) addBlock(&f);
    check(coldStart(&f) == BR_CF_RESTORE_RESUME, "also once the window has moved on");
    fxFree(&f);
}

// Both files as a cold start reads them: the filter headers stored through `through`, and the ledger beside them.
static uint8_t *saveLedger(Fx *f, size_t *n)
{
    *n = BRPeerManagerCFLedgerSerialize(f->m, NULL, 0);
    uint8_t *led = malloc(*n); BRPeerManagerCFLedgerSerialize(f->m, led, *n);
    return led;
}
static void restoreChain(Fx *f, uint32_t through)
{
    BRCompactFilterChainTruncate(f->m->compactFilterChain, through + 1);
    size_t n = BRCompactFilterChainSerialize(f->m->compactFilterChain, NULL, 0);
    uint8_t *b = malloc(n); BRCompactFilterChainSerialize(f->m->compactFilterChain, b, n);
    BRPeerManagerSetCompactFilterChain(f->m, BRCompactFilterChainDeserialize(b, n));
    free(b);
}

// A restored ledger claims no height above the filter headers stored beside it: nobody stored what it was judged on.
// Also when an answer has already extended the restored chain by the time the ledger is restored.
static void case_restored_ledger_ends_at_the_chain(void)
{
    for (int answered = 0; answered < 2; answered++) {
        uint32_t s = aboveTable();
        Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 41, s + 50, 2);
        syncFrom(&f, 0, 1);
        check(scanned(&f) == f.tip && ! payFound(&f), "setup: scanned on forged headers, the payment missed");
        size_t n; uint8_t *led = saveLedger(&f, &n);
        restoreChain(&f, s + 40);
        if (answered) { f.m->cfHeadersRequestedThrough = 0; drive(&f, 1); check(answerLast(&f, 1, 0) && cfNext(&f) == f.tip + 1, "setup: an answer first"); }
        UInt32SetLE(&led[20], s + 55);                            // surfaced up to there: a mark, not a scan
        check(BRPeerManagerCFLedgerRestore(f.m, led, n) == 1, "setup: the ledger is restored");
        BRPeerManagerSnapAutoFetchThroughToScanFrontier(f.m);
        check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == s + 41, "the scan resumes where the stored headers end");
        heal(&f, 1);
        check(payFound(&f), "the payment above them is found");
        free(led);
        led = saveLedger(&f, &n);
        uint32_t before = scanned(&f);
        restoreChain(&f, f.tip);
        check(BRPeerManagerCFLedgerRestore(f.m, led, n) == 1 && scanned(&f) == before, "a ledger the headers cover is restored as it is");
        free(led);
        fxFree(&f);
    }
}

// An in-process recreate restores the ledger but no chain, and arms at a height remembered from long ago. Whether the
// first headers come before or after the ledger is restored, a finished scan stays finished.
static void case_recreate_keeps_a_finished_scan(void)
{
    for (int answered = 0; answered < 2; answered++) {
        uint32_t s = aboveTable();
        Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 3000, UINT32_MAX, 0, 1);
        syncFrom(&f, 0, 0);
        check(scanned(&f) == f.tip, "setup: scanned to the tip");
        size_t n; uint8_t *led = saveLedger(&f, &n);
        BRPeerManagerSetCompactFilterChain(f.m, NULL);
        BRPeerManagerEnableAutoCompactFilterFetch(f.m, s);
        f.m->cfHeadersRequestedThrough = 0;
        Ask q; while (lastAsk(&f, 0, &q));
        drive(&f, 0);
        if (answered) check(answerLast(&f, 0, 0) && cfNext(&f) < f.tip, "setup: the first answer is in");
        check(BRPeerManagerCFLedgerRestore(f.m, led, n) == 1, "setup: the ledger is restored");
        BRPeerManagerSnapAutoFetchThroughToScanFrontier(f.m);
        check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == f.tip + 1, answered ? "after the first answer the scan is still finished"
                                                                                       : "before any answer the scan is still finished");
        free(led); fxFree(&f);
    }
}

// The record of what the bound sent back ends where the disputed stretch starts: that stretch is outside the bound.
static void case_bound_counts_below_the_window(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 1500, s + 1490, 0, 4);
    syncFrom(&f, 0, 0);
    uint32_t next = cfNext(&f);
    disagree(&f, 1, 2, 3, 1);
    check(f.m->cfReanchorCount == 1, "setup: the chain is replaced");
    check(f.m->cfRescanCount == 1 && f.m->cfRescanHigh == next - CF_REBUILD_WINDOW - 1,
          "the bound's record covers what lies below the disputed stretch, and no more");
    fxFree(&f);
}

// A lone peer's rounds rebuild the chain because two hosts, gone since, corroborate a claim. That claim is what the
// rebuild goes by, also when the lone peer makes another: several hosts are behind it, so the disputed stretch is
// scanned again although two hosts once stood behind it.
static void case_lone_rounds_go_by_the_corroborated_claim(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 10, 0, 2);
    syncFrom(&f, 0, 0);
    addBlock(&f); drive(&f, 1); answerLast(&f, 1, 0); heal(&f, 1);
    addBlock(&f); drive(&f, 0); answerLast(&f, 0, 0); heal(&f, 0);
    addBlock(&f); drive(&f, 1); answerLast(&f, 1, 0); heal(&f, 1);
    for (int i = 0; i < 2; i++) ((BRPeerContext *)f.p[i])->status = BRPeerStatusDisconnected;
    mkPeer(&f, 2, 30, 1, BRMainNetParams.standardPort);
    addBlock(&f);
    Ask q; while (lastAsk(&f, 2, &q));
    MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
    drive(&f, 2); answerLast(&f, 2, 1);
    for (int i = 0; i < 2; i++) {                             // the two that left, agreeing on another header
        int k = f.m->cfDisagreedCount++;
        f.m->cfDisagreedPeers[k] = f.p[2]->address; f.m->cfDisagreedPeers[k].u8[13] = (uint8_t)(20 + i);
        f.m->cfDisagreedPorts[k] = 1; f.m->cfDisagreedPrev[k] = hashOf(7, 7);
    }
    for (int r = 1; r < CF_SINGLE_PEER_REANCHOR_ROUNDS; r++) {
        while (lastAsk(&f, 2, &q));
        MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
        drive(&f, 2); answerLast(&f, 2, 1);
    }
    check(f.m->cfReanchorCount == 1 && f.m->compactFilterChain == NULL, "setup: the lone peer's rounds rebuild the chain");
    check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == s, "the disputed stretch is scanned again");
    fxFree(&f);
}

// Many random scripts of honest and forged service, rebuilds by one host and by several, and reorgs. Each prints
// whether the payment was ever found; run.sh requires that no script finds it in the frontier-resume build and not
// here. Hostile hosts can win the chain in one build and not in the other (a chain that starts lower can be disputed
// lower), so what counts is where the wallet stands once honest hosts have it back. The script depends on the seed alone, never on the wallet's state.
#ifndef KAT_SEEDS
#define KAT_SEEDS 24
#endif
static uint32_t g_rnd;
static uint32_t rnd(uint32_t n) { g_rnd ^= g_rnd << 13; g_rnd ^= g_rnd >> 17; g_rnd ^= g_rnd << 5; return g_rnd % n; }
static void case_never_less(void)
{
    const char *from = getenv("KAT_SEED_FROM");     // for a longer run by hand
    uint32_t first = from ? (uint32_t)atoi(from) : 1;
    for (uint32_t seed = first; seed < first + KAT_SEEDS; seed++) {
        uint32_t s = aboveTable();
        g_rnd = seed*2654435761u;
        Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 700 + rnd(300), s + 30, s + 100 + rnd(1800), 5);
        syncFrom(&f, 0, 1);
        for (int op = 0; op < 14; op++) {
            uint32_t what = rnd(8), who = rnd(5), n = 1 + rnd(120); int forged = rnd(4) > 0;
            for (uint32_t k = 0; k < n && f.tip < s + 2600; k++) addBlock(&f);
            MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
            if (what < 2) disagree(&f, (int)who, (int)(who + 1)%5, (int)(who + 2)%5, forged);
            else if (what < 4) recheck(&f, (int)who, (int)(who + 1)%5, forged);
            else if (what == 4) for (int k = 0; k < 4; k++) { addBlock(&f); MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m); syncFrom(&f, (int)who, forged); }
            MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
            Ask q; for (int i = 0; i < 5; i++) while (lastAsk(&f, i, &q));
            syncFrom(&f, (int)who, forged);
            for (int i = 0; i < 5; i++) reconnect(&f, i, (uint8_t)(i + 1), 1);   // whoever was closed is back
        }
        // Every script ends the same way: honest hosts are back in the majority and have the budget to win the chain.
        MGR_LOCK(f.m); f.m->cfReanchorCount = 0; f.m->cfDisagreedCount = 0; MGR_UNLOCK(f.m);
        disagree(&f, 0, 1, 2, 0);
        heal(&f, 3);
        printf("SCRIPT %u %s\n", seed, payFound(&f) ? "found" : "missed");
        if (BRPeerManagerAbandonedBelow(f.m) != 0) check(0, "no script ends with a gap");
        fxFree(&f);
    }
}

// The same three peers replace the chain twelve times. On one host every height is bounded; on three, every height
// below the disputed stretch.
static void case_rescans_are_bounded(void)
{
    for (int several = 0; several < 2; several++) {
        uint32_t s = aboveTable();
        Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, several ? s + 2300 : s + 60, s + 20, 0, 1);
        for (int i = 1; i <= 3; i++) mkPeer(&f, i, (uint8_t)(several ? i + 1 : 9), 9, (uint16_t)(12024 + i));
        static unsigned again[MAXB]; memset(again, 0, sizeof(again));
        uint32_t end = several ? s + 1000 : f.tip;
        int rebuilds = 0, forged = 0; unsigned most = 0;
        syncFrom(&f, 0, forged);
        for (int r = 0; r < 12; r++) {
            uint32_t before = scanned(&f); int c0 = f.m->cfReanchorCount;
            disagree(&f, 1, 2, 3, ! forged);
            if (f.m->cfReanchorCount > c0) rebuilds++;
            for (uint32_t h = scanned(&f) + 1; h <= before && h <= end; h++) if (++again[h - f.low] > most) most = again[h - f.low];
            forged = ! forged;
            for (int k = 0; k <= CF_REANCHOR_REFUND_CLEAN_APPENDS + 1; k++) {
                if (k > 0) addBlock(&f);
                MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
                syncFrom(&f, 1, forged);
            }
        }
        printf("  %d rebuilds; the most any bounded height was scanned again: %u\n", rebuilds, most);
        check(rebuilds == 12, "setup: the chain was replaced twelve times");
        check(most >= 1, "the rebuilds send the scan back");
        check(most <= 3, "no bounded height is scanned again more than three times");
        fxFree(&f);
    }
}

typedef struct { const char *name; void (*fn)(void); } Case;
static const Case CASES[] = {
    { "unrequested_batch_dropped",        case_unrequested_batch_dropped },
    { "other_peer_dropped",               case_other_peer_dropped },
    { "first_anchor_dropped",             case_first_anchor_dropped },
    { "short_answer_dropped_and_rotated", case_short_answer_dropped_and_rotated },
    { "late_answer_no_penalty",           case_late_answer_no_penalty },
    { "slow_lone_peer_progresses",        case_slow_lone_peer_progresses },
    { "reorg_between_request_and_answer", case_reorg_between_request_and_answer },
    { "probe_answers_count",              case_probe_answers_count },
    { "testnet_and_own_node",             case_testnet_and_own_node },
    { "rebuilt_manager",                  case_rebuilt_manager },
    { "quorum_rebuild_rescans",           case_quorum_rebuild_rescans },
    { "corroborated_rebuild_rescans",     case_corroborated_rebuild_rescans },
    { "lone_hatch_rescans",               case_lone_hatch_rescans },
    { "backed_heights_not_rescanned",     case_backed_heights_not_rescanned },
    { "below_floor_stays_scanned",        case_below_floor_stays_scanned },
    { "rescan_stays_inside_the_stored_window", case_rescan_stays_inside_the_stored_window },
    { "restored_ledger_ends_at_the_chain", case_restored_ledger_ends_at_the_chain },
    { "recreate_keeps_a_finished_scan",   case_recreate_keeps_a_finished_scan },
    { "bound_counts_below_the_window",    case_bound_counts_below_the_window },
    { "lone_rounds_go_by_the_corroborated_claim", case_lone_rounds_go_by_the_corroborated_claim },
    { "rescans_are_bounded",              case_rescans_are_bounded },
    { "answer_counts_once",               case_answer_counts_once },
    { "source_is_who_answered",           case_source_is_who_answered },
    { "old_requests_forgotten",           case_old_requests_forgotten },
    { "spent_bound_keeps_disputed_window", case_spent_bound_keeps_disputed_window },
    { "backing_ends_at_a_fork",           case_backing_ends_at_a_fork },
    { "bound_forgets_what_was_replaced",  case_bound_forgets_what_was_replaced },
    { "backing_ends_with_the_chain",      case_backing_ends_with_the_chain },
    { "pin_backs_what_is_below_it",       case_pin_backs_what_is_below_it },
    { "one_host_makes_no_gap",            case_one_host_makes_no_gap },
    { "never_less",                       case_never_less },
};

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IOLBF, 0);
    size_t n = sizeof(CASES)/sizeof(CASES[0]);
    if (argc < 2) { for (size_t i = 0; i < n; i++) printf("%s\n", CASES[i].name); return 2; }
    for (size_t i = 0; i < n; i++) {
        if (strcmp(argv[1], CASES[i].name) != 0) continue;
        printf("case %s\n", CASES[i].name);
        CASES[i].fn();
        printf("RESULT %s %s\n", CASES[i].name, g_fail ? "FAIL" : "PASS");
        return g_fail ? 1 : 0;
    }
    printf("unknown case %s\n", argv[1]);
    return 2;
}
