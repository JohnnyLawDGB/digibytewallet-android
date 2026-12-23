/* download_peer_swap_kat -- BRPeerManagerSwapDownloadPeer drops the download peer and nothing else.
 *
 * THE INVARIANT THIS PINS
 * -----------------------
 * A download that is too slow moves to another peer: the download peer is disconnected and its address leaves the
 * candidates, so another one is chosen, and the tip, the wallet's height and the send gate's verified mark stay where
 * they were. With no download peer, or a manager that is not connected, nothing changes; nor when the download peer is
 * the pinned one (the paired own node, exclusive or not): it stays connected and a candidate (red arm
 * -DDOWNLOAD_PEER_SWAP_PIN_UNFIXED, the first swap, which dropped it). Before this entry the only way
 * to change the download peer was BRPeerManagerRescan, which also moves the tip back to a checkpoint: the red arm
 * (-DDOWNLOAD_PEER_SWAP_UNFIXED) is that.
 *
 * #includes BRPeer.c and BRPeerManager.c (as download_peer_promote_kat) and drives the real entry with peers that have
 * no socket; the peer's own disconnect callback is then run by hand, as its thread would.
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
#include "BRPeerManager.c"

static int g_fail = 0;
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

int main(void)
{
    printf("\n-- a connected manager: the download peer goes, the tip stays --\n");
    {
        BRWallet *w = makeWallet();
        BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, w, (uint32_t)time(NULL), NULL, 0, NULL, 0);
        BRPeer *dl = addPeer(m, 0x01), *a = addPeer(m, 0x02), *b = addPeer(m, 0x03);
        BRMerkleBlock *tipBefore;
        uint32_t tip = BRPeerManagerLastBlockHeight(m), mark;

        BRMerkleBlock *top = BRMerkleBlockNew();   /* headers 50 above the start, as a synced wallet has */
        top->height = tip + 50; top->blockHash.u8[0] = 0x77; top->prevBlock = m->lastBlock->blockHash;
        top->timestamp = (uint32_t)time(NULL) - 60;
        BRSetAdd(m->blocks, top);
        m->lastBlock = top;
        tip = top->height;
        m->downloadPeer = dl;
        m->isConnected = 1;
        m->maxConnectCount = 0;                     /* the fixture dials nobody */
        BRWalletSetBlockHeight(w, tip);
        tipBefore = m->lastBlock; mark = BRWalletVerifiedMark(w);

        check(BRPeerManagerSwapDownloadPeer(m) == 1, "it says it dropped one");
        check(BRPeerCloseCauseOf(dl) == BR_CLOSE_LOCAL_EXPLICIT, "the download peer is disconnected by the wallet");
        check(BRPeerDisconnectTagOf(dl) == BR_DISC_TAG_DOWNLOAD_SWAP, "...tagged as a download swap");
        check(! isCandidate(m, dl), "its address is no longer a candidate");
        check(isCandidate(m, a) && isCandidate(m, b), "the others' are");
        check(m->lastBlock == tipBefore && m->lastBlock->height == tip, "the tip did not move");
        check(BRWalletVerifiedMark(w) == mark, "nor the wallet's verified mark, which a rescan lowers");

        killPeer(m, dl);                            /* its thread's way out */
        check(m->downloadPeer != NULL && m->downloadPeer != dl && (m->downloadPeer == a || m->downloadPeer == b),
              "another connected peer took the download");
        check(m->isConnected == 1, "the manager is still connected");

        drainPeers(m);
        BRPeerManagerFree(m);
        BRWalletFree(w);
    }

    printf("\n-- no download peer, or not connected: nothing changes --\n");
    {
        BRWallet *w = makeWallet();
        BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, w, (uint32_t)time(NULL), NULL, 0, NULL, 0);
        BRPeer *a = addPeer(m, 0x02);
        uint32_t tip = BRPeerManagerLastBlockHeight(m);

        m->maxConnectCount = 0;
        m->isConnected = 1;
        m->downloadPeer = NULL;
        check(BRPeerManagerSwapDownloadPeer(m) == 0, "no download peer: nothing dropped");
        check(BRPeerConnectStatus(a) == BRPeerStatusConnected && isCandidate(m, a), "the peer there is untouched");
        m->downloadPeer = a;
        m->isConnected = 0;
        check(BRPeerManagerSwapDownloadPeer(m) == 0, "not connected: nothing dropped");
        check(BRPeerConnectStatus(a) == BRPeerStatusConnected && isCandidate(m, a), "...and nothing touched");
        check(BRPeerManagerLastBlockHeight(m) == tip, "the tip did not move");
        m->downloadPeer = NULL;

        drainPeers(m);
        BRPeerManagerFree(m);
        BRWalletFree(w);
    }

    /* The paired own node, pinned exclusive or not, is never swapped: the drop would take its address out of
     * m->peers, and the pinned redial dials only an address still there, so it would not come back. */
    for (int exclusive = 1; exclusive >= 0; exclusive--) {
        printf("\n-- a pinned download peer (%s): not swapped --\n", exclusive ? "exclusive" : "not exclusive");
        BRWallet *w = makeWallet();
        BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, w, (uint32_t)time(NULL), NULL, 0, NULL, 0);
        BRPeer *dl = addPeer(m, 0x01), *a = addPeer(m, 0x02);
        uint32_t tip = BRPeerManagerLastBlockHeight(m);

        m->downloadPeer = dl; m->isConnected = 1; m->maxConnectCount = 0;
        BRPeerManagerSetPinnedPeer(m, dl->address, dl->port, exclusive);
        check(BRPeerManagerSwapDownloadPeer(m) == 0, "the pinned download peer is not swapped");
        check(isCandidate(m, dl), "...it stays a candidate (the pinned redial reads m->peers)");
        check(BRPeerConnectStatus(dl) == BRPeerStatusConnected && BRPeerCloseCauseOf(dl) == BR_CLOSE_UNKNOWN &&
              m->downloadPeer == dl, "...and stays connected, the download peer");
        check(isCandidate(m, a) && BRPeerConnectStatus(a) == BRPeerStatusConnected, "the other peer is untouched");
        check(BRPeerManagerLastBlockHeight(m) == tip, "the tip did not move");
        m->downloadPeer = NULL;

        drainPeers(m);
        BRPeerManagerFree(m);
        BRWalletFree(w);
    }

    printf("\n%s (%d failure%s)\n", g_fail ? "FAILED" : "PASSED", g_fail, g_fail == 1 ? "" : "s");
    return g_fail ? 1 : 0;
}
