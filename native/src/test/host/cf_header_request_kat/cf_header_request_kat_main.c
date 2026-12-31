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
//            headers hid is then found with no user action. Heights whose block is no longer resident are surfaced,
//            never left reading as scanned.
//   Bound    a height is scanned again at most CF_RESCAN_MAX times, whoever keeps forcing rebuilds.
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
#include "BRPeerManager.c"
#include "BRAddress.h"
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
#define NPEER 5
#define MAXB  8000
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
    free(f->hash); free(f->good); free(f->bad);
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
static int blockAsked(Fx *f, uint32_t h)
{
    for (size_t k = 0; k < CF_SOLICITED_BLOCKS_MAX; k++)
        if (f->m->cfSolicitedBlocks[k].used && f->m->cfSolicitedBlocks[k].height == h) return 1;
    return 0;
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
    for (int k = 0; k < 200 && (cfNext(f) <= f->tip || scanned(f) < f->tip); k++) {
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
    timeOut(&f); drive(&f, 1);
    int via = lastAsk(&f, 0, &a) ? 0 : lastAsk(&f, 1, &a) ? 1 : -1;
    if (via >= 0) answer(&f, via, a, 0);
    check(cfNext(&f) == tip + 1, "the range is asked again and the chain follows the new tip");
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
    check(scanned(&f) == f.tip && ! blockAsked(&f, f.pay), "setup: forged headers and filters scanned to the tip, the payment missed");
    f.saves = 0;
    disagree(&f, 1, 2, 3, 0);
    check(f.m->cfReanchorCount == 1 && f.m->compactFilterChain == NULL, "setup: three honest hosts win the chain back");
    printf("  after the rebuild: scan resumes at %u; the forged stretch began at %u; the payment is at %u\n",
           BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger), f.lie, f.pay);
    check(BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) <= f.lie, "no forged height is left reading as scanned");
    check(f.saves > 0 && f.savedScanned < f.lie, "...nor in the stored ledger, before the new chain is stored");
    heal(&f, 2);
    check(blockAsked(&f, f.pay), "the hidden payment's block is asked for, with no user action");
    fxFree(&f);
}

static void case_corroborated_rebuild_rescans(void)
{
    // The lie starts more than 1000 below the one height the re-check compares.
    uint32_t s = aboveTable();
    uint32_t h = BRCFTopCheckpointHeight() + 3000u;
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, h + 20, s + 30, s + 40, 4);
    syncFrom(&f, 0, 1);
    check(scanned(&f) == f.tip && ! blockAsked(&f, f.pay), "setup: forged headers and filters scanned to the tip, the payment missed");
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
    check(blockAsked(&f, f.pay), "the hidden payment's block is asked for, with no user action");
    fxFree(&f);
}

static void case_lone_hatch_rescans(void)
{
    Fx f; fxInit(&f, &BRTestNetParams, 5000, 5010, 5070, 5040, 5050, 1);
    syncFrom(&f, 0, 1);
    check(scanned(&f) == f.tip && ! blockAsked(&f, f.pay), "setup (testnet): the payment is missed");
    ((BRPeerContext *)f.p[0])->status = BRPeerStatusDisconnected;
    mkPeer(&f, 1, 2, 1, BRTestNetParams.standardPort);
    for (int r = 0; r < CF_SINGLE_PEER_REANCHOR_ROUNDS; r++) disagree(&f, 1, -1, -1, 0);
    check(f.m->cfReanchorCount == 1, "setup: the lone-peer rounds rebuild the chain");
    heal(&f, 1);
    check(blockAsked(&f, f.pay), "the hidden payment's block is asked for");
    fxFree(&f);
}

static void case_backed_heights_not_rescanned(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 80, 0, 4);
    syncFrom(&f, 0, 0);
    uint32_t backed = f.tip;                    // peer 1's next batch continues it: a second host stands behind it
    addBlock(&f); drive(&f, 1); answerLast(&f, 1, 0); serveFilters(&f, 1, 0);
    while (f.tip < s + 100) addBlock(&f);
    MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
    syncFrom(&f, 1, 1);
    check(scanned(&f) == f.tip, "setup: scanned to the tip, forged from s + 80");
    disagree(&f, 0, 2, 3, 0);
    printf("  scan resumes at %u; two hosts stood behind the chain through %u\n",
           BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger), backed);
    check(f.m->cfReanchorCount == 1 && BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == backed + 1,
          "the scan goes back to just above what two hosts stood behind, and no lower");
    fxFree(&f);
}

static void case_below_floor_is_surfaced(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 10, 0, 4);
    syncFrom(&f, 0, 1);
    for (uint32_t h = f.low; h < s + 30; h++) {               // the blocks under s + 30 are no longer resident
        BRMerkleBlock k; k.blockHash = f.hash[h - f.low];
        BRMerkleBlock *b = BRSetRemove(f.m->blocks, &k); if (b) BRMerkleBlockFree(b);
    }
    f.m->floorMemoValid = 0; f.m->mainIndexCount = 0;
    disagree(&f, 1, 2, 3, 0);
    check(f.m->compactFilterChain == NULL && BRCFScanLedgerLowestNeededHeight(&f.m->cfLedger) == s + 30,
          "the resident part is scanned again");
    check(BRPeerManagerAbandonedBelow(f.m) == s + 30, "the part whose blocks are gone is surfaced, not left as scanned");
    fxFree(&f);
}

// Three colluding hosts keep replacing the chain, each time after enough clean appends to restore the re-anchor
// budget. No height is scanned again more than CF_RESCAN_MAX times.
static void case_rescans_are_bounded(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 60, s + 20, 0, 4);
    static unsigned again[4096];
    int rebuilds = 0, forged = 0;
    unsigned most = 0;
    syncFrom(&f, 0, forged);
    for (int r = 0; r < 12; r++) {
        uint32_t before = scanned(&f); int c0 = f.m->cfReanchorCount;
        disagree(&f, 1, 2, 3, ! forged);
        if (f.m->cfReanchorCount > c0) rebuilds++;
        for (uint32_t h = scanned(&f) + 1; h <= before; h++) if (++again[h - f.low] > most) most = again[h - f.low];
        forged = ! forged;
        for (int k = 0; k <= CF_REANCHOR_REFUND_CLEAN_APPENDS + 1; k++) {
            if (k > 0) addBlock(&f);
            MGR_LOCK(f.m); f.m->cfHeadersRequestedThrough = 0; MGR_UNLOCK(f.m);
            syncFrom(&f, 1, forged);
        }
    }
    printf("  %d rebuilds; the most any height was scanned again: %u\n", rebuilds, most);
    check(rebuilds == 12, "setup: the chain was replaced twelve times");
    check(most <= 3, "no height is scanned again more than three times");
    fxFree(&f);
}

// The cfcheckpt path may name a height below what two hosts vouched for. Those rewinds are bounded the same way.
static void case_backed_window_rewinds_bounded(void)
{
    uint32_t s = aboveTable();
    Fx f; fxInit(&f, &BRMainNetParams, s - 20, s, s + 20, UINT32_MAX, 0, 2);
    syncFrom(&f, 0, 0);
    int moved = 0;
    for (int r = 0; r < 12; r++) {
        addBlock(&f); drive(&f, r & 1); answerLast(&f, r & 1, 0);
        syncFrom(&f, r & 1, 0);
        MGR_LOCK(f.m);
        uint32_t before = scanned(&f);
        _cfRewindUnbackedLocked(f.m, s);
        if (before >= s && scanned(&f) < s) moved++;
        MGR_UNLOCK(f.m);
        syncFrom(&f, r & 1, 0);
    }
    printf("  the first height was sent back %d time(s)\n", moved);
    check(moved >= 1 && moved <= 3, "a height two hosts stand behind is sent back at most three times");
    fxFree(&f);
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
    { "testnet_and_own_node",             case_testnet_and_own_node },
    { "rebuilt_manager",                  case_rebuilt_manager },
    { "quorum_rebuild_rescans",           case_quorum_rebuild_rescans },
    { "corroborated_rebuild_rescans",     case_corroborated_rebuild_rescans },
    { "lone_hatch_rescans",               case_lone_hatch_rescans },
    { "backed_heights_not_rescanned",     case_backed_heights_not_rescanned },
    { "below_floor_is_surfaced",          case_below_floor_is_surfaced },
    { "rescans_are_bounded",              case_rescans_are_bounded },
    { "backed_window_rewinds_bounded",    case_backed_window_rewinds_bounded },
};

int main(int argc, char **argv)
{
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
