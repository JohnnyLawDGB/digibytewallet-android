// Host KAT, CATCHUP-KILLED-RESCAN: a wallet killed while it catches up resumes its filter scan.
//
// INVARIANT  Whatever the lead of the block headers over the filter scan, the saved block window
//            reaches down to the lowest height the scan still needs, so the cold-start preflight
//            resumes and a recreate reports no abandoned band. A window within the lead it was sized
//            for is the newest SAVE_BLOCK_COUNT headers, as before.
//
// WHAT HAPPENED (Moto G 5G, 2027-01-01)  The scan stood still at 24,798,743. The convoy holds the
//   headers about 30,000 above the scan, but the tip-stall watchdog's re-request is not held by it
//   (BRPeerManagerRerequestHeadersFromTip), and each answer adds up to 20,000 headers. At 40,858
//   above the scan the newest 32,768 headers no longer reached it; the process was killed, and the
//   next start answered HEADER_WINDOW_MISSING and began again from the wallet's birth.
//
// HOW  A real BRPeerManager and BRWallet; the real _peerRelayedBlock is given every header, with the
//   target the real difficulty rule expects, so the suite runs at the levels the app ships. What the
//   saveBlocks callback hands over is kept behind the apps' own guard (BRSavedBlocksShouldPersist) as
//   the file on disk. The start is the real preflight, deserializer, constructor, arming height,
//   ledger restore and cursor snap, in SyncService's order.
//
// One case per process: argv[1] names it. run.sh owns which arm each case must fail or pass in.
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <stdint.h>
#include <stdlib.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <unistd.h>

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup
#include "BRPeerManager.c"
#include "BRSavedBlocks.h"
#include "BRCFRestorePreflight.h"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"

static int g_fail = 0;
static void check(int c, const char *d) { printf(c ? "  ok   %s\n" : "  FAIL %s\n", d); if (! c) g_fail++; }

#define DEVICE_LEAD 40858u   // 24,839,601 - 24,798,743

// ---- the disk ------------------------------------------------------------------------------------
static uint8_t *g_disk = NULL; static size_t g_diskLen = 0; static uint32_t g_diskTop = 0;
static uint32_t g_saves = 0, g_refused = 0;

static void saveBlocksCb(void *info, int replace, const uint8_t *bytes, size_t len, uint64_t *chk)
{
    (void)info; (void)replace; (void)chk;
    uint32_t top = UInt32GetLE(&bytes[8]);   // [count][len][height]...: the first is the top
    g_saves++;
    if (top < g_diskTop) { g_refused++; return; }   // the apps' guard: never a lower tip
    free(g_disk);
    g_disk = malloc(len); memcpy(g_disk, bytes, len);
    g_diskLen = len; g_diskTop = top;
}

// ---- the live session ----------------------------------------------------------------------------
typedef struct { BRWallet *w; BRPeerManager *m; BRPeer *p; BRPeerCallbackInfo inf; int fd; uint32_t T; UInt256 tip; } Fx;

static BRWallet *makeWallet(void)
{
    uint8_t seed[64];
    BRBIP39DeriveKey(seed, "abandon abandon abandon abandon abandon abandon abandon abandon "
                           "abandon abandon abandon about", NULL);
    return BRWalletNew(NULL, 0, BRBIP32MasterPubKeyBIP84(seed, sizeof(seed)));
}
static uint32_t topCheckpoint(void) { return BRMainNetParams.checkpoints[BRMainNetParams.checkpointsCount - 1].height; }
// The block's own hash, as the deserializer computes it again at the next start.
static void stamp(BRMerkleBlock *b)
{
    uint8_t buf[256]; size_t n = BRMerkleBlockSerialize(b, buf, sizeof(buf));
    assert(n >= 80);
    BRSHA256_2(&b->blockHash, buf, 80);
}
static BRMerkleBlock *mkBlock(uint32_t h, UInt256 prev)
{
    BRMerkleBlock *b = BRMerkleBlockNew();
    b->version = 0x20000000 | BLOCK_VERSION_SHA256D;
    b->prevBlock = prev;
    b->height = h;
    b->timestamp = 1790000000u + (h - topCheckpoint())*15u;
    b->target = 0x1a0fffff;
    return b;
}
static void addPeer(Fx *f)
{
    int sv[2];

    f->p = BRPeerNew(BRMainNetParams.magicNumber);
    f->p->address.u8[10] = f->p->address.u8[11] = 0xff; f->p->address.u8[12] = 10; f->p->address.u8[15] = 1;
    f->p->port = 12024;
    f->p->services |= SERVICES_NODE_COMPACT_FILTERS;
    ((BRPeerContext *)f->p)->status = BRPeerStatusConnected;
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
    ((BRPeerContext *)f->p)->socket = sv[0]; f->fd = sv[1];
    fcntl(f->fd, F_SETFL, O_NONBLOCK);
    array_add(f->m->connectedPeers, f->p);
    f->m->isConnected = 1;
    f->inf = (BRPeerCallbackInfo){ .peer = f->p, .manager = f->m, .hash = UINT256_ZERO };
}
// A wallet that had scanned to `synced` and was closed there: the saved run is the newest 32,768.
static void fxInit(Fx *f, uint32_t synced)
{
    static BRMerkleBlock *run[SAVE_BLOCK_COUNT];

    memset(f, 0, sizeof(*f));
    for (uint32_t i = 0; i < SAVE_BLOCK_COUNT; i++) {
        run[i] = mkBlock(synced - (SAVE_BLOCK_COUNT - 1) + i, f->tip);
        stamp(run[i]);
        f->tip = run[i]->blockHash;
    }
    f->w = makeWallet();
    f->m = BRPeerManagerNew(&BRMainNetParams, f->w, 0, run, SAVE_BLOCK_COUNT, NULL, 0);
    BRPeerManagerSetCallbacks(f->m, NULL, NULL, NULL, NULL, saveBlocksCb, NULL, NULL, NULL);
    BRPeerManagerSetSyncMode(f->m, BR_SYNC_MODE_COMPACT_FILTERS_ONLY);
    addPeer(f);
    f->m->estimatedHeight = synced + 200000;
    f->T = synced;
    BRPeerManagerEnableAutoCompactFilterFetch(f->m, synced);
}
static void fxFree(Fx *f) { BRPeerManagerFree(f->m); BRWalletFree(f->w); close(f->fd); }

static void relayTo(Fx *f, uint32_t tip)
{
    while (f->T < tip) {
        uint32_t expected = 0;
        BRMerkleBlock *b = mkBlock(f->T + 1, f->tip), *prev = BRSetGet(f->m->blocks, &b->prevBlock);
        if (prev && _BRPeerManagerDiffV4ExpectedLocked(f->m, b, prev, &expected)) b->target = expected;
        stamp(b);
        f->tip = b->blockHash;
        _peerRelayedBlock(&f->inf, b);
        f->T++;
    }
}
// The scan moves on: every height up to `h` requested and evaluated, through the real ledger.
static void scanTo(Fx *f, uint32_t h)
{
    uint32_t from = BRCFScanLedgerScannedThrough(&f->m->cfLedger) + 1;
    while (from <= h) {
        uint32_t to = (h - from >= 999) ? from + 999 : h;
        BRCFScanLedgerRecordRequested(&f->m->cfLedger, from, to, f->p->address, f->p->port, 1);
        for (uint32_t k = from; k <= to; k++) BRCFScanLedgerMarkEvaluated(&f->m->cfLedger, k);
        from = to + 1;
    }
}
static int getheadersSent(Fx *f)
{
    static uint8_t buf[1 << 20]; size_t n = 0; ssize_t r; int c = 0;
    while (n < sizeof(buf) && (r = read(f->fd, buf + n, sizeof(buf) - n)) > 0) n += (size_t)r;
    for (size_t i = 0; i + 10 <= n; i++) if (! memcmp(buf + i, "getheaders", 10)) c++;
    return c;
}

// ---- the next start ------------------------------------------------------------------------------
typedef struct { BRCFRestoreReset preflight; uint32_t lastBlock, lowest, abandoned; int resolvable, gated; } Start;

static BRPeerManager *managerFromDisk(BRWallet *w, const uint8_t *ledger, size_t ledgerLen)
{
    BRMerkleBlock **blocks = NULL;
    size_t n = BRSavedBlocksDeserialize(g_disk, g_diskLen, &blocks);
    BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, w, 0, blocks, n, NULL, 0);
    free(blocks);
    BRPeerManagerSetSyncMode(m, BR_SYNC_MODE_COMPACT_FILTERS_ONLY);
    BRPeerManagerEnableAutoCompactFilterFetch(m, (uint32_t)BRCFRestoreArmHeight(1, g_diskTop, 0, 0, 0));
    BRPeerManagerCFLedgerRestore(m, ledger, ledgerLen);
    BRPeerManagerSnapAutoFetchThroughToScanFrontier(m);
    return m;
}
static Start restart(const uint8_t *ledger, size_t ledgerLen)
{
    Start s; memset(&s, 0, sizeof(s));
    s.preflight = BRCFRestorePreflight(ledger, ledgerLen, 1, g_disk, g_diskLen, g_disk != NULL, 1, 1);
    BRWallet *w = makeWallet();
    BRPeerManager *m = managerFromDisk(w, ledger, ledgerLen);
    s.lastBlock = BRPeerManagerLastBlockHeight(m);
    s.lowest = BRPeerManagerLowestNeededHeight(m);
    s.abandoned = BRPeerManagerAbandonedBelow(m);
    s.resolvable = ! UInt256IsZero(_BRPeerManagerBlockHashAtHeight(m, s.lowest));
    s.gated = _cfConvoyHdrGated(m);
    BRPeerManagerFree(m); BRWalletFree(w);
    return s;
}
// The session goes on after the kill: a new manager over what is on disk, with a peer and saves.
static void killAndGoOn(Fx *f, const uint8_t *ledger, size_t ledgerLen)
{
    fxFree(f); memset(f, 0, sizeof(*f));
    f->w = makeWallet();
    f->m = managerFromDisk(f->w, ledger, ledgerLen);
    BRPeerManagerSetCallbacks(f->m, NULL, NULL, NULL, NULL, saveBlocksCb, NULL, NULL, NULL);
    addPeer(f);
    f->m->estimatedHeight = topCheckpoint() + 400000;
    f->T = f->m->lastBlock->height;
    f->tip = f->m->lastBlock->blockHash;
}
static size_t ledgerOf(Fx *f, uint8_t *out, size_t cap) { return BRPeerManagerCFLedgerSerialize(f->m, out, cap); }
static uint32_t diskCount(void) { return g_disk ? UInt32GetLE(g_disk) : 0; }
static uint32_t diskFloor(void)
{
    uint32_t h = 0;
    return (g_disk && BRCFRestoreSavedBlocksFloor(g_disk, g_diskLen, &h)) ? h : 0;
}
static uint8_t g_ledger[1 << 17];

// The header at `h` is no longer resident, as after a prune: the chain in memory starts above it.
static void dropHeader(Fx *f, uint32_t h)
{
    BRMerkleBlock *b = f->m->lastBlock;
    while (b && b->height > h) b = BRSetGet(f->m->blocks, &b->prevBlock);
    assert(b && b->height == h);
    BRSetRemove(f->m->blocks, b);
    BRMerkleBlockFree(b);
}

// ---- cases ---------------------------------------------------------------------------------------

// The device's day. The scan stands at F; the headers run on through the ungated re-request.
static void case_killed_catchup_resumes_at_the_scan(void)
{
    uint32_t F = topCheckpoint() + 100000;
    Fx f; fxInit(&f, F);
    check(BRPeerManagerLowestNeededHeight(f.m) == F, "setup: the scan stands at F");
    relayTo(&f, F + 20000);
    check(_cfConvoyHdrGated(f.m) == 1, "setup: one answer of 20,000 headers closes the convoy's gate");
    getheadersSent(&f);
    check(BRPeerManagerRerequestHeadersFromTip(f.m) == 1 && getheadersSent(&f) == 1,
          "setup: the tip-stall re-request goes out although the gate is closed");
    relayTo(&f, F + 40000);
    relayTo(&f, F + DEVICE_LEAD);
    check(f.m->lastBlock->height == F + DEVICE_LEAD, "setup: the header tip is 40,858 above the scan");
    size_t n = ledgerOf(&f, g_ledger, sizeof(g_ledger));
    check(n > 0 && g_disk != NULL, "setup: the ledger and a window are on disk");
    fxFree(&f);

    Start s = restart(g_ledger, n);
    printf("       window [%u..%u] (%u), scan needs %u, preflight %s\n", diskFloor(), g_diskTop, diskCount(), F,
           BRCFRestoreResetName(s.preflight));
    check(s.preflight == BR_CF_RESTORE_RESUME, "kill: the next start resumes, no rebuild from birth");
    check(s.lowest == F, "kill: the scan goes on at F, nothing above it is claimed");
    check(s.abandoned == 0, "recreate: no band is reported as abandoned");
    check(s.resolvable, "kill: the scan's next block is resident");
    check(s.gated == 1 && s.lastBlock == g_diskTop, "kill: the headers wait for the scan from the window's top");
    check(diskCount() <= SAVE_BLOCK_COUNT, "the window is no larger than before");
}

// Kills again and again, the scan moving a little each time: every start resumes further on.
static void case_repeated_kills_make_progress(void)
{
    uint32_t F = topCheckpoint() + 100000;
    Fx f; fxInit(&f, F);
    for (int k = 0; k < 3; k++) {
        relayTo(&f, F + 36000 + (uint32_t)k*4000);
        scanTo(&f, F + 1000*(uint32_t)(k + 1) - 1);
        relayTo(&f, F + 40000 + (uint32_t)k*4000);      // a save boundary after the scan moved
        size_t n = ledgerOf(&f, g_ledger, sizeof(g_ledger));
        Start s = restart(g_ledger, n);
        check(s.preflight == BR_CF_RESTORE_RESUME && s.lowest == F + 1000*(uint32_t)(k + 1) && s.abandoned == 0,
              "repeated: this kill resumes where the scan was");
    }
    check(g_refused == 0, "repeated: the held window's top never falls, the apps' guard takes every save");
    fxFree(&f);
}

// Within the lead the window was sized for, nothing changes.
static void case_normal_lead_saves_the_newest_headers(void)
{
    uint32_t F = topCheckpoint() + 100000, tip = (F + 30000)/SAVE_BLOCK_INTERVAL*SAVE_BLOCK_INTERVAL;
    Fx f; fxInit(&f, F);
    relayTo(&f, tip);
    check(g_diskTop == tip && diskCount() == SAVE_BLOCK_COUNT, "a lead of 30,000 or less saves the newest 32,768");
    scanTo(&f, tip - 1);
    relayTo(&f, tip + SAVE_BLOCK_INTERVAL);
    check(g_diskTop == tip + SAVE_BLOCK_INTERVAL && diskCount() == SAVE_BLOCK_COUNT,
          "a wallet at the tip saves the newest 32,768");
    fxFree(&f);

    // ... and a short chain that does not reach the scan is still saved, as before
    fxInit(&f, F);
    relayTo(&f, F + 1000);
    dropHeader(&f, F - 100);
    BRCFScanLedgerInit(&f.m->cfLedger, F - 200);
    g_diskTop = 0;
    relayTo(&f, F + 2*SAVE_BLOCK_INTERVAL);
    check(g_diskTop > F && diskFloor() == F - 99, "within the lead a short chain is saved as before");
    fxFree(&f);
}

// The boundary, to the block: the last lead the newest window still serves, and the first it does not.
static void case_boundary_is_exact(void)
{
    uint32_t tip = (topCheckpoint() + 200000)/SAVE_BLOCK_INTERVAL*SAVE_BLOCK_INTERVAL;
    uint32_t keeps = SAVE_BLOCK_COUNT - 1 - CLEAR_MEM_CF_RETENTION_MARGIN;
    for (uint32_t over = 0; over <= 1; over++) {
        uint32_t F = tip - keeps - over;
        Fx f; fxInit(&f, F);
        g_diskTop = 0;
        relayTo(&f, tip);
        check(g_diskTop == tip - over, "boundary: the top is the tip, then follows the scan block by block");
        check(diskFloor() == F - CLEAR_MEM_CF_RETENTION_MARGIN, "boundary: the floor is the margin under the scan");
        fxFree(&f);
    }
    // the lowest header a held window may start at is the one the scan needs next
    uint32_t F = tip - 40000;
    Fx f; fxInit(&f, F);
    relayTo(&f, F + 33000);        // the headers after the hole are judged by those just before them
    dropHeader(&f, F - 1);
    g_diskTop = 0;
    relayTo(&f, tip);
    check(diskFloor() == F && g_diskTop == tip - 40000 + SAVE_BLOCK_COUNT - 1 - CLEAR_MEM_CF_RETENTION_MARGIN,
          "boundary: a held window that starts at the scan's next block is saved");
    fxFree(&f);
}

// A scan whose headers are gone cannot be served by any window: the file on disk is not replaced.
static void case_scan_below_resident_headers_keeps_the_file(void)
{
    uint32_t F = topCheckpoint() + 100000;
    Fx f; fxInit(&f, F);
    relayTo(&f, F + 20000);
    uint32_t top = g_diskTop, saves = g_saves;
    BRCFScanLedgerInit(&f.m->cfLedger, F - 90000);     // below the saved run
    relayTo(&f, F + 28000);
    check(g_saves == saves && g_diskTop == top, "no window that cannot serve the scan replaces the file");
    fxFree(&f);
}

// A lead past CF_RETENTION_SPAN_MAX: the scan's own headers are pruned, and the file from before still serves it.
static void case_lead_past_the_retention_span_keeps_the_file(void)
{
    uint32_t F = topCheckpoint() + 50000;
    Fx f; fxInit(&f, F);
    relayTo(&f, F + 156000);
    check(_BRPeerManagerBlockFloor(f.m) > F, "setup: the scan's headers are no longer resident");
    size_t n = ledgerOf(&f, g_ledger, sizeof(g_ledger));
    fxFree(&f);
    Start s = restart(g_ledger, n);
    check(s.preflight == BR_CF_RESTORE_RESUME && s.lowest == F && s.abandoned == 0,
          "span: a window that misses the scan did not replace the file, the next start resumes");
}

// The scan goes on past the held window's top while no header comes (so nothing is saved), then a kill.
static void case_scan_past_the_held_top_resumes(void)
{
    uint32_t F = topCheckpoint() + 100000, need = F + 45001;
    Fx f; fxInit(&f, F);
    relayTo(&f, F + 60000);
    scanTo(&f, need - 1);
    for (int kill = 1; kill <= 2; kill++) {
        size_t n = ledgerOf(&f, g_ledger, sizeof(g_ledger));
        Start s = restart(g_ledger, n);
        check(s.preflight == BR_CF_RESTORE_RESUME && s.abandoned == 0 && s.lowest == need, "past the top: the kill resumes");
        killAndGoOn(&f, g_ledger, n);
        if (f.T < F + 52000) relayTo(&f, F + 52000);
        check(BRPeerManagerLowestNeededHeight(f.m) == need && f.m->autoFetchCFiltersThrough + 1 == need &&
              BRPeerManagerAbandonedBelow(f.m) == 0, "past the top: the scan goes on where it was");
        check(! UInt256IsZero(_BRPeerManagerBlockHashAtHeight(f.m, need)), "past the top: its next block is resident");
    }
    fxFree(&f);
}

// Headers, scan and kills in random order; every kill is a real new session over the same disk. Fixed seeds: 4 and
// 5 rebuild from birth in the earlier shape, 7 and 21 kill most often.
static uint32_t g_r;
static uint32_t rnd(uint32_t n) { g_r ^= g_r << 13; g_r ^= g_r >> 17; g_r ^= g_r << 5; return g_r % n; }
static void case_random_kills_never_rebuild(void)
{
    static const uint32_t seeds[] = { 4, 5, 7, 21 };
    int kills = 0, births = 0, moved = 0;
    for (size_t k = 0; k < sizeof(seeds)/sizeof(*seeds); k++) {
        uint32_t F = topCheckpoint() + 40000;
        Fx f;
        g_r = seeds[k]*2654435761u;
        free(g_disk); g_disk = NULL; g_diskLen = 0; g_diskTop = 0;
        fxInit(&f, F);
        for (int op = 0; op < 14; op++) {
            uint32_t w = rnd(10), need = BRPeerManagerLowestNeededHeight(f.m);
            if (w < 4 && f.T < F + 170000) relayTo(&f, f.T + 500 + rnd(20000));
            else if (w < 7) {
                uint32_t to = need + rnd(15000);
                if (to > f.T) to = f.T;
                if (to > need) scanTo(&f, to);
            }
            else if (g_disk) {
                need = BRPeerManagerLowestNeededHeight(f.m);
                size_t n = ledgerOf(&f, g_ledger, sizeof(g_ledger));
                kills++;
                if (BRCFRestorePreflight(g_ledger, n, 1, g_disk, g_diskLen, 1, 1, 1) != BR_CF_RESTORE_RESUME) { births++; break; }
                killAndGoOn(&f, g_ledger, n);
                if (BRPeerManagerAbandonedBelow(f.m) || BRPeerManagerLowestNeededHeight(f.m) != need) moved++;
            }
        }
        fxFree(&f);
    }
    printf("       %d kills, %d rebuilds\n", kills, births);
    check(births == 0, "random: no kill ends in a rebuild from birth");
    check(moved == 0, "random: no kill moves the scan or leaves a band");
#ifndef SAVE_WINDOW_AT_TIP_UNFIXED
    check(kills >= 15, "setup: the walk kills often enough");
#endif
}

// A band the scan gave up on is not waited for: the window is held at the lowest height still needed, the
// same height the preflight asks about, not at the last height scanned.
static void case_window_follows_the_lowest_needed_height(void)
{
    uint32_t F = topCheckpoint() + 100000;
    Fx f; fxInit(&f, F);
    f.m->cfLedger.abandonedBelow = F + 10000;
    check(BRPeerManagerLowestNeededHeight(f.m) == F + 10000, "setup: the scan needs F + 10,000");
    relayTo(&f, F + 48000);
    check(diskFloor() == F + 10000 - CLEAR_MEM_CF_RETENTION_MARGIN, "needed: the floor is the margin under the lowest needed height");
    size_t n = ledgerOf(&f, g_ledger, sizeof(g_ledger));
    fxFree(&f);
    Start s = restart(g_ledger, n);
    check(s.preflight == BR_CF_RESTORE_RESUME && s.lowest == F + 10000, "needed: the next start resumes there");
}

// No filter scan to serve: the newest headers, as before.
static void case_unarmed_scan_saves_the_newest_headers(void)
{
    uint32_t F = topCheckpoint() + 100000, tip = (F + 44000)/SAVE_BLOCK_INTERVAL*SAVE_BLOCK_INTERVAL;
    Fx f; fxInit(&f, F);
    BRPeerManagerDisableAutoCompactFilterFetch(f.m);
    relayTo(&f, tip);
    check(g_diskTop == tip && diskCount() == SAVE_BLOCK_COUNT, "an unarmed scan holds nothing back");
    fxFree(&f);
}

static const struct { const char *name; void (*run)(void); } CASES[] = {
    { "killed_catchup_resumes_at_the_scan", case_killed_catchup_resumes_at_the_scan },
    { "repeated_kills_make_progress", case_repeated_kills_make_progress },
    { "boundary_is_exact", case_boundary_is_exact },
    { "scan_below_resident_headers_keeps_the_file", case_scan_below_resident_headers_keeps_the_file },
    { "lead_past_the_retention_span_keeps_the_file", case_lead_past_the_retention_span_keeps_the_file },
    { "random_kills_never_rebuild", case_random_kills_never_rebuild },
    { "scan_past_the_held_top_resumes", case_scan_past_the_held_top_resumes },
    { "window_follows_the_lowest_needed_height", case_window_follows_the_lowest_needed_height },
    { "normal_lead_saves_the_newest_headers", case_normal_lead_saves_the_newest_headers },
    { "unarmed_scan_saves_the_newest_headers", case_unarmed_scan_saves_the_newest_headers },
};

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IOLBF, 0);
    for (size_t i = 0; i < sizeof(CASES)/sizeof(*CASES); i++) {
        if (argc < 2) { puts(CASES[i].name); continue; }
        if (strcmp(argv[1], CASES[i].name)) continue;
        CASES[i].run();
        free(g_disk);
        printf("RESULT %s %s\n", argv[1], g_fail ? "FAIL" : "PASS");
        return g_fail ? 1 : 0;
    }
    return argc < 2 ? 0 : 2;
}
