/* rescan_pinned_peer_kat -- a rescan keeps the user's own node, and releases any other pin.
 *
 * THE INVARIANT THIS PINS
 * -----------------------
 * A rescan moves the tip back (and the wallet's height and the send gate's verified mark with it), and it disconnects
 * the download peer and takes its address out of manager->peers, so that another one is chosen. When the download peer
 * is the pinned one (exclusive or not) the core does neither (core #118): the pinned redial dials only an address
 * still in manager->peers, so a dropped own node stayed lost until the app injected it again, and with an exclusive
 * pin the wallet was left with no peer at all. The pinned peer stays connected, a candidate and the download peer, and
 * is asked for the headers from the moved-back tip (when it is ahead of it). A download peer that is not pinned,
 * including one at the pinned address on another port, is dropped and disconnected as before; with no download peer
 * the rescan only moves the tip back; a manager that is not connected is not touched.
 *
 * The core cannot tell the own node from the other user of the pin slot, the tip-stall and BIP158 watchdogs, which
 * pin a stranger from the seeder's pool. So the bridge releases a pin that is not the own node's before every rescan
 * (bridge/rescan_pin_policy.h, the real header; the two lines of jni_peer.c's _clearWatchdogPinBeforeRescan around
 * it are MIRRORED in bridgeRescan below, because jni_peer.c pulls in <jni.h> and cannot be host-compiled).
 *
 * Sections tagged [pin] must fail under -DRESCAN_PIN_UNFIXED (the old drop of a pinned download peer), and only
 * they; sections tagged [bridge] must fail under -DRESCAN_PIN_POLICY_UNFIXED (the bridge never releases a pin), and
 * only they. Note that "stays the download peer" passes in the core red arm too (the drop only schedules the hang-up;
 * downloadPeer changes when the peer's thread ends it): the arm is caught by the candidate, connection and getheaders
 * checks, not by that one.
 *
 * #includes BRPeer.c and BRPeerManager.c (as download_peer_promote_kat) and drives the real entry with peers that have
 * no socket; the peer's own disconnect callback is then run by hand, as its thread would. BRPeerSendGetheaders is
 * wrapped (by a macro between the two #includes) to count the requests the manager makes.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <time.h>

#include "BRWallet.h"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup

/* Every getheaders the manager sends goes through here (the real one still runs). */
static int g_getheaders = 0;
static BRPeer *g_getheadersPeer = NULL;
static void kat_BRPeerSendGetheaders(BRPeer *peer, const UInt256 locators[], size_t count, UInt256 hashStop)
{
    g_getheaders++;
    g_getheadersPeer = peer;
    BRPeerSendGetheaders(peer, locators, count, hashStop);
}
#define BRPeerSendGetheaders kat_BRPeerSendGetheaders
#include "BRPeerManager.c"
#undef BRPeerSendGetheaders

#include "rescan_pin_policy.h"

static int g_fail = 0;
static uint32_t g_peerHeight = 0;
static void check(int cond, const char *what)
{
    printf("   %s: %s\n", cond ? "PASS" : "FAIL", what);
    if (! cond) g_fail++;
}

static BRWallet *makeWallet(void)
{
    uint8_t seed[64];
    BRBIP39DeriveKey(seed, "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", NULL);
    return BRWalletNew(NULL, 0, BRBIP32MasterPubKeyBIP84(seed, sizeof(seed)));
}

static BRPeer *addPeer(BRPeerManager *m, uint8_t addrByte)
{
    BRPeer *p = BRPeerNew(BRMainNetParams.magicNumber);
    p->address.u16[5] = 0xffff;
    p->address.u8[15] = addrByte;
    p->port = 12024;
    ((BRPeerContext *)p)->status = BRPeerStatusConnected;
    ((BRPeerContext *)p)->gotVerack = 1;
    ((BRPeerContext *)p)->sentVerack = 1;
    ((BRPeerContext *)p)->lastblock = g_peerHeight;   /* every peer reports the fixture's tip */
    array_add(m->connectedPeers, p);
    array_add(m->peers, *p);   /* a known address too, as a dialled peer is */
    return p;
}

static int isCandidate(BRPeerManager *m, BRPeer *p)
{
    for (size_t i = 0; i < array_count(m->peers); i++) if (BRPeerEq(&m->peers[i], p)) return 1;
    return 0;
}

static void killPeer(BRPeerManager *m, BRPeer *peer)
{
    BRPeerCallbackInfo info; memset(&info, 0, sizeof(info));
    info.peer = peer; info.manager = m;
    _peerDisconnected(&info, 0);   /* frees peer */
}

static void drainPeers(BRPeerManager *m)
{
    for (size_t i = 0; i < array_count(m->connectedPeers); i++) BRPeerCancelPendingCallbacks(m->connectedPeers[i]);
}

typedef struct { BRWallet *w; BRPeerManager *m; uint32_t tip; } Fixture;

/* A connected manager whose headers run 50 above the checkpoint it started from, as a synced wallet's do. */
static Fixture makeFixture(void)
{
    Fixture f;
    f.w = makeWallet();
    f.m = BRPeerManagerNew(&BRMainNetParams, f.w, (uint32_t)time(NULL), NULL, 0, NULL, 0);
    BRMerkleBlock *top = BRMerkleBlockNew();
    top->height = f.m->lastBlock->height + 50; top->blockHash.u8[0] = 0x77; top->prevBlock = f.m->lastBlock->blockHash;
    top->timestamp = (uint32_t)time(NULL) - 60;
    BRSetAdd(f.m->blocks, top);
    f.m->lastBlock = top;
    f.tip = top->height;
    g_peerHeight = f.tip;
    f.m->estimatedHeight = f.tip;
    f.m->isConnected = 1;
    f.m->maxConnectCount = 0;                     /* the fixture dials nobody */
    BRWalletSetBlockHeight(f.w, f.tip);
    g_getheaders = 0; g_getheadersPeer = NULL;
    if (BRWalletVerifiedMark(f.w) != f.tip) { printf("FIXTURE: the verified mark is not at the tip\n"); exit(1); }
    return f;
}

static void freeFixture(Fixture *f)
{
    f->m->downloadPeer = NULL;
    drainPeers(f->m);
    BRPeerManagerFree(f->m);
    BRWalletFree(f->w);
}

static void checkTipMovedBack(Fixture *f)
{
    check(f->m->lastBlock->height < f->tip, "the tip moved back");
    check(BRWalletVerifiedMark(f->w) == f->m->lastBlock->height, "...and the wallet's verified mark followed it down");
    check(f->m->syncStartHeight == f->m->lastBlock->height + 1, "...and the sync starts again from there");
}

/* The bridge's rescan entry: release a pin that is not the own node's, then rescan. MIRRORS jni_peer.c
 * _clearWatchdogPinBeforeRescan + BRPeerManagerRescan; the decision is the real rescan_clears_pin. */
static void bridgeRescan(BRPeerManager *m, uint16_t *bridgePinnedPort, int pinIsOwnNode, int exclusive)
{
    if (rescan_clears_pin(*bridgePinnedPort, pinIsOwnNode, exclusive)) {
        *bridgePinnedPort = 0;
        BRPeerManagerClearPinnedPeer(m);
    }
    BRPeerManagerRescan(m);
}

static void checkDroppedAsBefore(Fixture *f, BRPeer *dl)
{
    check(! isCandidate(f->m, dl), "the download peer's address is no longer a candidate");
    check(BRPeerCloseCauseOf(dl) == BR_CLOSE_LOCAL_EXPLICIT && BRPeerDisconnectTagOf(dl) == BR_DISC_TAG_DOWNLOAD_SWAP,
          "...and it is disconnected by the wallet, as a download swap");
    check(g_getheaders == 0, "...and nothing is asked of it before a new download peer is chosen");
}

static void checkKeptAndAsked(Fixture *f, BRPeer *dl)
{
    check(isCandidate(f->m, dl), "the pinned peer stays a candidate (the pinned redial reads m->peers)");
    check(BRPeerConnectStatus(dl) == BRPeerStatusConnected && BRPeerCloseCauseOf(dl) == BR_CLOSE_UNKNOWN,
          "...and stays connected, not hung up on");
    check(f->m->downloadPeer == dl, "...and stays the download peer (passes in the red arm too, see the header)");
    check(g_getheaders == 1 && g_getheadersPeer == dl, "...which is sent one getheaders");
    check(BRPeerDisconnectTagOf(dl) == BR_DISC_TAG_SYNC && ((BRPeerContext *)dl)->disconnectTime != DBL_MAX &&
          ((BRPeerContext *)dl)->currentBlockHeight == f->m->lastBlock->height,
          "...from the moved-back tip, with the sync timeout armed");
}

int main(void)
{
    /* The paired own node as the download peer, pinned exclusive or not. */
    for (int exclusive = 1; exclusive >= 0; exclusive--) {
        printf("\n-- [pin] a pinned download peer (%s): kept through the rescan --\n", exclusive ? "exclusive" : "not exclusive");
        Fixture f = makeFixture();
        BRPeer *dl = addPeer(f.m, 0x01), *a = exclusive ? NULL : addPeer(f.m, 0x02);
        f.m->downloadPeer = dl;
        BRPeerManagerSetPinnedPeer(f.m, dl->address, dl->port, exclusive);

        BRPeerManagerRescan(f.m);
        checkTipMovedBack(&f);
        checkKeptAndAsked(&f, dl);
        check(f.m->isConnected == 1 && array_count(f.m->connectedPeers) == (exclusive ? 1u : 2u),
              "the manager is still connected, with every peer it had");
        if (a) check(isCandidate(f.m, a) && BRPeerConnectStatus(a) == BRPeerStatusConnected, "the other peer is untouched");

        /* The old drop's consequence, made visible: had the rescan hung up, the peer's thread would end it now. */
        if (BRPeerCloseCauseOf(dl) != BR_CLOSE_UNKNOWN) {
            killPeer(f.m, dl);
            printf("   info: after the hang-up: isConnected=%d peers=%zu connected=%zu\n",
                   f.m->isConnected, array_count(f.m->peers), array_count(f.m->connectedPeers));
        }
        freeFixture(&f);
    }

    printf("\n-- [pin] a pinned download peer that is not ahead of the moved-back tip: kept, nothing asked --\n");
    {
        Fixture f = makeFixture();
        BRPeer *dl = addPeer(f.m, 0x01);
        f.m->downloadPeer = dl;
        BRPeerManagerSetPinnedPeer(f.m, dl->address, dl->port, 1);
        ((BRPeerContext *)dl)->lastblock = f.tip - 50;   /* exactly the checkpoint the rescan moves back to */

        BRPeerManagerRescan(f.m);
        check(f.m->lastBlock->height == f.tip - 50, "the tip moved back to the checkpoint");
        check(isCandidate(f.m, dl) && BRPeerCloseCauseOf(dl) == BR_CLOSE_UNKNOWN && f.m->downloadPeer == dl,
              "the pinned peer stays a candidate, connected, the download peer");
        check(g_getheaders == 0, "...and is sent no getheaders: it has nothing above the tip");
        check(((BRPeerContext *)dl)->disconnectTime == DBL_MAX, "...and no sync timeout is armed");
        freeFixture(&f);
    }

    printf("\n-- a download peer that is not pinned, beside a pinned one: dropped and disconnected, as before --\n");
    {
        Fixture f = makeFixture();
        BRPeer *dl = addPeer(f.m, 0x01), *a = addPeer(f.m, 0x02), *pin = addPeer(f.m, 0x03);
        f.m->downloadPeer = dl;
        BRPeerManagerSetPinnedPeer(f.m, pin->address, pin->port, 0);

        BRPeerManagerRescan(f.m);
        checkTipMovedBack(&f);
        checkDroppedAsBefore(&f, dl);
        check(isCandidate(f.m, a) && isCandidate(f.m, pin), "the others' addresses stay");
        check(BRPeerConnectStatus(pin) == BRPeerStatusConnected && BRPeerCloseCauseOf(pin) == BR_CLOSE_UNKNOWN,
              "the pinned peer, connected but not the download peer, is untouched");

        killPeer(f.m, dl);                            /* its thread's way out */
        check(f.m->downloadPeer != NULL && (f.m->downloadPeer == a || f.m->downloadPeer == pin),
              "another connected peer took the download");
        check(f.m->isConnected == 1, "the manager is still connected");
        freeFixture(&f);
    }

    printf("\n-- the pinned address on another port: not the pinned peer, dropped as before --\n");
    {
        Fixture f = makeFixture();
        BRPeer *dl = addPeer(f.m, 0x01), *a = addPeer(f.m, 0x02);
        f.m->downloadPeer = dl;
        BRPeerManagerSetPinnedPeer(f.m, dl->address, (uint16_t)(dl->port + 1), 1);

        BRPeerManagerRescan(f.m);
        checkTipMovedBack(&f);
        checkDroppedAsBefore(&f, dl);
        check(isCandidate(f.m, a) && BRPeerConnectStatus(a) == BRPeerStatusConnected, "the other peer is untouched");
        freeFixture(&f);
    }

    printf("\n-- no pin at all: the download peer is dropped, as before --\n");
    {
        Fixture f = makeFixture();
        BRPeer *dl = addPeer(f.m, 0x01), *a = addPeer(f.m, 0x02);
        f.m->downloadPeer = dl;

        BRPeerManagerRescan(f.m);
        checkTipMovedBack(&f);
        checkDroppedAsBefore(&f, dl);
        check(isCandidate(f.m, a) && BRPeerConnectStatus(a) == BRPeerStatusConnected, "the other peer is untouched");
        killPeer(f.m, dl);
        check(f.m->downloadPeer == a && f.m->isConnected == 1, "the other peer took the download");
        freeFixture(&f);
    }

    printf("\n-- no download peer: only the tip moves back --\n");
    {
        Fixture f = makeFixture();
        BRPeer *a = addPeer(f.m, 0x02);
        BRPeerManagerSetPinnedPeer(f.m, a->address, a->port, 1);
        f.m->downloadPeer = NULL;
        size_t peers = array_count(f.m->peers);

        BRPeerManagerRescan(f.m);
        checkTipMovedBack(&f);
        check(array_count(f.m->peers) == peers && isCandidate(f.m, a), "no address leaves the candidates");
        check(BRPeerConnectStatus(a) == BRPeerStatusConnected && BRPeerCloseCauseOf(a) == BR_CLOSE_UNKNOWN,
              "the connected peer is untouched");
        freeFixture(&f);
    }

    printf("\n-- a manager that is not connected: the rescan does nothing --\n");
    {
        Fixture f = makeFixture();
        BRPeer *dl = addPeer(f.m, 0x01);
        f.m->downloadPeer = dl;
        f.m->isConnected = 0;
        BRPeerManagerSetPinnedPeer(f.m, dl->address, dl->port, 0);

        BRPeerManagerRescan(f.m);
        check(f.m->lastBlock->height == f.tip && BRWalletVerifiedMark(f.w) == f.tip, "the tip and the mark stay");
        check(isCandidate(f.m, dl) && BRPeerCloseCauseOf(dl) == BR_CLOSE_UNKNOWN && f.m->downloadPeer == dl &&
              g_getheaders == 0, "the peer is untouched and asked nothing");
        freeFixture(&f);
    }

    /* The bridge's half: which pin a rescan may keep. */
    printf("\n-- [bridge] rescan_clears_pin: only a non-exclusive pin the wallet chose is released --\n");
    check(rescan_clears_pin(0, 0, 0) == 0, "no pin: nothing to release");
    check(rescan_clears_pin(12024, 0, 0) == 1, "a watchdog's pin (not the own node, not exclusive): released");
    check(rescan_clears_pin(12024, 1, 0) == 0, "the own node, not exclusive: kept");
    check(rescan_clears_pin(12024, 1, 1) == 0, "the own node, exclusive: kept");
    check(rescan_clears_pin(12024, 0, 1) == 0, "an exclusive pin, whoever set it: kept (only the own node is)");

    printf("\n-- [bridge] a watchdog's pinned download peer: released, then dropped as any other --\n");
    {
        Fixture f = makeFixture();
        BRPeer *dl = addPeer(f.m, 0x01), *a = addPeer(f.m, 0x02);
        uint16_t bridgePort = dl->port;
        f.m->downloadPeer = dl;
        BRPeerManagerSetPinnedPeer(f.m, dl->address, dl->port, 0);   /* setPinnedPeer(fp, false) */

        bridgeRescan(f.m, &bridgePort, 0, 0);
        check(bridgePort == 0 && f.m->pinnedPort == 0, "the pin is released, in the bridge and in the manager");
        checkTipMovedBack(&f);
        checkDroppedAsBefore(&f, dl);
        killPeer(f.m, dl);
        check(f.m->downloadPeer == a && f.m->isConnected == 1, "the other peer took the download");
        freeFixture(&f);
    }

    printf("\n-- [pin] the own node's pinned download peer through the bridge: pin kept, peer kept --\n");
    {
        Fixture f = makeFixture();
        BRPeer *dl = addPeer(f.m, 0x01);
        addPeer(f.m, 0x02);
        uint16_t bridgePort = dl->port;
        f.m->downloadPeer = dl;
        BRPeerManagerSetPinnedPeer(f.m, dl->address, dl->port, 0);   /* setOwnNodePinnedPeer(ip, port, false) */

        bridgeRescan(f.m, &bridgePort, 1, 0);
        check(bridgePort == dl->port && f.m->pinnedPort == dl->port, "the pin stays, in the bridge and in the manager");
        checkTipMovedBack(&f);
        checkKeptAndAsked(&f, dl);
        freeFixture(&f);
    }

    printf("\n%s (%d failure%s)\n", g_fail ? "FAILED" : "PASSED", g_fail, g_fail == 1 ? "" : "s");
    return g_fail ? 1 : 0;
}
