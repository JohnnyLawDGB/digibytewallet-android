/*
 * OWN-NODE-EXCLUSIVE-UNRESOLVED host KAT.
 *
 * INVARIANT: while "Only my node" is on (and the user has not chosen public peers for the session), the wallet dials
 * no other peer, whatever the state of the node's address.
 *
 * The intent used to live inside the pin, so clearing the pin (a name that did not resolve, a name while Tor is on,
 * an address that did not parse) cleared it too. It is now said on its own: BRPeerManagerSetPinnedOnly in the core,
 * BridgePin.only in the bridge, which hands it to every new manager.
 *
 * Every dial is counted at pthread_create (a peer's thread is its dial), which is refused, so nothing leaves the host;
 * a DNS discovery thread is counted apart. Real BRPeer.c, BRPeerManager.c and bridge_pin_state.h.
 *
 * Section tags, read by run.sh: [core] must fail with -DPINNED_ONLY_UNFIXED, [bridge] with -DPIN_ONLY_BRIDGE_UNFIXED,
 * [guard] in neither.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <errno.h>
#include <pthread.h>

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup
#include "BRPeerManager.c"
#include "bridge_pin_state.h"

#define CF    (SERVICES_NODE_NETWORK | SERVICES_NODE_COMPACT_FILTERS)
#define PLAIN SERVICES_NODE_NETWORK
#define OWN   200   /* the own node's last address byte; public peers use 1..99 */

static int g_fail = 0;
static void check(int cond, const char *what)
{
    printf("   %s: %s\n", cond ? "PASS" : "FAIL", what);
    if (! cond) g_fail++;
}
static void section(const char *name) { printf("\n-- %s --\n", name); }

/* ---- the dial counter ---- */
static size_t g_own, g_public, g_dns, g_stops;
static BRPeerManager *g_turnOnAtDial;   /* set: "only" is turned on at the first dial, as another thread would */
int __wrap_pthread_create(pthread_t *t, const pthread_attr_t *a, void *(*fn)(void *), void *arg)
{
    (void)t; (void)a;
    if (fn == _findPeersThreadRoutine) { g_dns++; free(arg); return EAGAIN; }
    if (((BRPeer *)arg)->address.u8[15] == OWN) g_own++; else g_public++;
    if (g_turnOnAtDial) { g_turnOnAtDial->pinnedOnly = 1; g_turnOnAtDial = NULL; }   /* its lock is held here */
    return EAGAIN;
}
static void onStopped(void *info, int error) { (void)info; (void)error; g_stops++; }

/* ---- fixture ---- */
static UInt128 addr(uint8_t last)
{
    return (UInt128) { .u8 = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 10, last, 0, last } };
}
static BRWallet *g_wallet;

static BRPeerManager *manager(void)
{
    BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, g_wallet, (uint32_t)time(NULL), NULL, 0, NULL, 0);
    BRPeerManagerSetCallbacks(m, NULL, NULL, onStopped, NULL, NULL, NULL, NULL, NULL);
    m->syncMode = BR_SYNC_MODE_COMPACT_FILTERS_ONLY;
    m->maxConnectCount = 2;            /* with 8+ peers in the pool: no discovery unless the pool is emptied */
    g_own = g_public = g_dns = g_stops = 0;
    return m;
}
static void pool(BRPeerManager *m, int cf, int plain)
{
    for (int i = 0; i < cf; i++) BRPeerManagerAddPeer(m, addr((uint8_t)(1 + i)), 12024, CF);
    for (int i = 0; i < plain; i++) BRPeerManagerAddPeer(m, addr((uint8_t)(50 + i)), 12024, PLAIN);
}
static BRPeer *connected(BRPeerManager *m, uint8_t last)
{
    BRPeer *p = BRPeerNew(BRMainNetParams.magicNumber);
    p->address = addr(last); p->port = 12024; p->services = CF; p->timestamp = (uint64_t)time(NULL);
    ((BRPeerContext *)p)->status = BRPeerStatusConnected;
    ((BRPeerContext *)p)->gotVerack = ((BRPeerContext *)p)->sentVerack = 1;
    ((BRPeerContext *)p)->threadStarted = 1;
    ((BRPeerContext *)p)->lastblock = m->lastBlock->height;
    array_add(m->connectedPeers, p);
    return p;
}
static void ended(BRPeerManager *m, BRPeer *p)   /* its thread runs the disconnect */
{
    BRPeerCallbackInfo info; memset(&info, 0, sizeof(info));
    info.peer = p; info.manager = m;
    ((BRPeerContext *)p)->status = BRPeerStatusDisconnected;
    _peerDisconnected(&info, 0);
}
static int hungUp(BRPeer *p)
{
    return BRPeerCloseCauseOf(p) == BR_CLOSE_LOCAL_EXPLICIT && ((BRPeerContext *)p)->disconnectTime != DBL_MAX &&
           ((BRPeerContext *)p)->disconnectTime <= (double)time(NULL) + 1;
}
static void done(BRPeerManager *m)
{
    m->downloadPeer = NULL;
    for (size_t i = 0; i < array_count(m->connectedPeers); i++) BRPeerCancelPendingCallbacks(m->connectedPeers[i]);
    BRPeerManagerFree(m);
}

/* jni_peer.c's _applyPinToManager, MIRRORED. */
static void applyPin(void *ctx, const BridgePin *pin)
{
    BRPeerManager *m = ctx;
    if (! m) return;
    if (pin->port != 0) BRPeerManagerSetPinnedPeer(m, pin->addr, pin->port, pin->exclusive);
    else BRPeerManagerClearPinnedPeer(m);
    BRPeerManagerSetPinnedOnly(m, pin->only);
}
static pthread_mutex_t L = PTHREAD_MUTEX_INITIALIZER;

int main(void)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    BRMasterPubKey mpk; memset(&mpk, 0, sizeof(mpk)); mpk.fingerPrint = 0x11223344;
    g_wallet = BRWalletNew(NULL, 0, mpk);
    BRPeerManager *m;

    section("[core] only the own node, its address never known: nobody is dialled");
    m = manager(); pool(m, 6, 6);
    BRPeerManagerSetPinnedOnly(m, 1);
    BRPeerManagerConnect(m);
    check(g_public == 0 && g_own == 0, "no peer is dialled");
    check(g_dns == 0, "no DNS seed is asked");
    check(g_stops == 1, "the pass ends as a failed sync, once");
    done(m);

    section("[core] the pin is cleared (the name stopped resolving): still nobody");
    m = manager(); pool(m, 6, 6);
    BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 1);
    BRPeerManagerSetPinnedOnly(m, 1);
    BRPeerManagerClearPinnedPeer(m);
    BRPeerManagerConnect(m);
    check(g_public == 0 && g_own == 0, "no peer is dialled");
    done(m);

    section("[core] an empty pool: no DNS discovery, with or without a pin");
    m = manager();
    BRPeerManagerSetPinnedOnly(m, 1);
    BRPeerManagerConnect(m);
    check(g_dns == 0, "no pin: no DNS seed is asked");
    BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 1);
    BRPeerManagerConnect(m);
    check(g_dns == 0 && g_public == 0, "pinned: no DNS seed is asked");
    done(m);

    section("[core] the address is found: the own node, and only it, is dialled (pin not marked exclusive)");
    m = manager(); pool(m, 6, 6);
    BRPeerManagerSetPinnedOnly(m, 1);
    BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 0);
    BRPeerManagerAddPeer(m, addr(OWN), 12024, CF);
    BRPeerManagerConnect(m);
    check(g_own > 0, "the own node is dialled");
    check(g_public == 0, "no other peer is");
    done(m);

    section("[core] turned on while public peers are connected: they are hung up on, the own node stays");
    m = manager(); pool(m, 6, 6); m->maxConnectCount = 3;
    {
        BRPeer *a = connected(m, 1), *b = connected(m, 2), *own = connected(m, OWN);
        m->downloadPeer = a; m->isConnected = 1;
        BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 1);
        BRPeerManagerSetPinnedOnly(m, 1);
        check(hungUp(a) && hungUp(b), "both public peers are hung up on");
        check(BRPeerDisconnectTagOf(a) == BR_DISC_TAG_PINNED_ONLY, "...for not being the pinned node");
        check(! hungUp(own), "the own node is not");
        ended(m, a);
        check(m->downloadPeer != b, "a public peer on its way out is not made the download peer");
        ended(m, b);
        check(g_public == 0, "no public peer is dialled in their place");
    }
    done(m);

    section("[core] the pin is cleared while the own node is connected: it is hung up on like any other");
    m = manager(); pool(m, 6, 6);
    {
        BRPeer *own = connected(m, OWN);
        BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 1);
        BRPeerManagerSetPinnedOnly(m, 1);
        BRPeerManagerClearPinnedPeer(m);
        check(hungUp(own), "no pin, no peer");
    }
    done(m);

    section("[core] the pin moves to another address: the old one is hung up on, the new one stays");
    m = manager(); pool(m, 6, 6);
    {
        BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 1);
        BRPeerManagerSetPinnedOnly(m, 1);
        BRPeer *old = connected(m, OWN), *new = connected(m, OWN + 1);
        BRPeerManagerSetPinnedPeer(m, addr(OWN + 1), 12024, 1);
        check(hungUp(old), "the address no longer pinned is hung up on");
        check(! hungUp(new), "the pinned one is not");
    }
    done(m);

    section("[core] a dial already under way when it is turned on ends at the handshake");
    m = manager(); pool(m, 6, 6);
    {
        BRPeer *late = connected(m, 1);
        BRPeerCallbackInfo info; memset(&info, 0, sizeof(info));
        info.peer = late; info.manager = m;
        m->pinnedOnly = 1;   /* as SetPinnedOnly leaves it, had the peer had no socket to close yet */
        _peerConnected(&info);
        check(hungUp(late) || BRPeerCloseCauseOf(late) == BR_CLOSE_LOCAL_EXPLICIT, "it is hung up on");
        check(m->downloadPeer == NULL, "it is not made the download peer");
    }
    done(m);

    section("[core] turned on in the middle of a dial pass: the pass stops there");
    m = manager(); pool(m, 0, 12);
    g_turnOnAtDial = m;
    BRPeerManagerConnect(m);
    check(g_public == 1, "one dial (the one that was under way), and no more");
    done(m);

    section("[core] [bridge] no address, then a rebuilt manager with public peers saved: nobody is dialled");
    {
        BridgePin pin; memset(&pin, 0, sizeof(pin));
        bridge_pin_set_only(&L, &pin, 1, applyPin, NULL);     /* cold start: no manager yet */
        bridge_pin_forget(&L, &pin, applyPin, NULL);          /* clearPinnedPeer: the name did not resolve */
        m = manager(); pool(m, 6, 6);
        check(bridge_pin_reapply(&L, &pin, applyPin, m) == 1, "there is something to hand to the new manager");
        BRPeerManagerConnect(m);
        check(g_public == 0, "no peer is dialled");
        done(m);
    }

    section("[bridge] what may enter the pool");
    {
        BridgePin pin; memset(&pin, 0, sizeof(pin));
        bridge_pin_set_only(&L, &pin, 1, applyPin, NULL);
        check(! bridge_pin_admits(&pin, addr(1), 12024), "no pin: no public peer");
        check(! bridge_pin_admits(&pin, UINT128_ZERO, 0), "no pin: the zero address is not the pin");
        bridge_pin_store(&L, &pin, 1, addr(OWN), 12024, 1, 1, applyPin, NULL);
        check(bridge_pin_admits(&pin, addr(OWN), 12024), "pinned: the own node");
        check(! bridge_pin_admits(&pin, addr(1), 12024), "pinned: no public peer");
        bridge_pin_forget(&L, &pin, applyPin, NULL);
        check(! bridge_pin_admits(&pin, addr(1), 12024), "cleared again: no public peer");
    }

    section("[bridge] a watchdog's pick is neither stored nor kept");
    {
        BridgePin pin; memset(&pin, 0, sizeof(pin));
        bridge_pin_store(&L, &pin, 1, addr(1), 12024, 0, 0, applyPin, NULL);
        bridge_pin_set_only(&L, &pin, 1, applyPin, NULL);
        check(pin.port == 0, "one pinned before goes");
        check(bridge_pin_store(&L, &pin, 1, addr(2), 12024, 0, 0, applyPin, NULL) == 0 && pin.port == 0,
              "one offered now is refused");
        check(bridge_pin_release_for_rescan(&L, &pin, applyPin, NULL) == 0 && pin.only == 1, "a rescan leaves it on");
    }

    section("[core] [bridge] \"Use public peers\" with no address: public peers are dialled again, and only then");
    {
        BridgePin pin; memset(&pin, 0, sizeof(pin));
        m = manager(); pool(m, 6, 6);
        bridge_pin_set_only(&L, &pin, 1, applyPin, m);
        BRPeerManagerConnect(m);
        check(g_public == 0, "before: nobody");
        bridge_pin_set_only(&L, &pin, 0, applyPin, m);
        check(bridge_pin_admits(&pin, addr(1), 12024), "after: public peers may be added");
        BRPeerManagerConnect(m);
        check(g_public > 0, "after: and are dialled");
        done(m);
    }

    section("[bridge] \"Use public peers\" with the own node pinned: the pin stays, and is an ordinary one at once");
    {
        BridgePin pin; memset(&pin, 0, sizeof(pin));
        bridge_pin_store(&L, &pin, 1, addr(OWN), 12024, 1, 1, applyPin, NULL);
        bridge_pin_set_only(&L, &pin, 0, applyPin, NULL);
        check(pin.port == 12024 && pin.exclusive == 0, "the own node stays pinned, not exclusive");
        check(bridge_pin_admits(&pin, addr(1), 12024), "public peers may be added before the next pin");
    }

    section("[bridge] no address after \"Use public peers\": the own node's pin is released, a watchdog's is not");
    {
        BridgePin pin; memset(&pin, 0, sizeof(pin));
        bridge_pin_store(&L, &pin, 1, addr(1), 12024, 0, 0, applyPin, NULL);
        check(bridge_pin_forget_own(&L, &pin, applyPin, NULL) == 0 && pin.port == 12024, "a watchdog's pick stays");
        bridge_pin_store(&L, &pin, 1, addr(OWN), 12024, 0, 1, applyPin, NULL);
        check(bridge_pin_forget_own(&L, &pin, applyPin, NULL) == 1 && pin.port == 0 && pin.ownNode == 0,
              "the own node's goes");
    }

    section("[guard] never turned on: the pin's exclusive flag is the only rule, as before");
    m = manager(); pool(m, 6, 6);
    BRPeerManagerConnect(m);
    check(g_public > 0, "no pin: public peers are dialled");
    done(m);
    m = manager(); pool(m, 6, 6);
    BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 1);
    BRPeerManagerConnect(m);
    check(g_public == 0, "an exclusive pin: no other peer");
    BRPeerManagerClearPinnedPeer(m);
    BRPeerManagerConnect(m);
    check(g_public > 0, "cleared: public peers again (BRPeerManagerClearPinnedPeer's contract, which iOS uses)");
    done(m);
    m = manager();
    BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 1);
    BRPeerManagerConnect(m);
    check(g_dns > 0, "an exclusive pin alone still asks the DNS seeds");
    done(m);
    m = manager(); pool(m, 6, 6);
    {
        BRPeer *a = connected(m, 1);
        BRPeerManagerSetPinnedPeer(m, addr(OWN), 12024, 1);
        BRPeerManagerClearPinnedPeer(m);
        check(! hungUp(a), "pinning and clearing hang up on nobody");
    }
    done(m);

    BRWalletFree(g_wallet);
    printf(g_fail ? "\nFAILED: %d check(s)\n" : "\nPASSED\n", g_fail);
    return g_fail ? 1 : 0;
}
