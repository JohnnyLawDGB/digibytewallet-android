/* peer_list_cap_kat -- the manager's candidate list never holds more than BR_PEER_LIST_MAX_PEERS.
 *
 * THE INVARIANT THIS PINS (PEER-LIST-CAP-ON-ADD)
 * ----------------------------------------------
 * manager->peers holds at most BR_PEER_LIST_MAX_PEERS (BRPeerListCap.h), whichever way a peer comes in: the public
 * BRPeerManagerAddPeer (the canon, the seeder's peers, the own node), the internal add the DNS seed threads and the
 * relayed-peers handler use, and the saved list given to BRPeerManagerNew. Until 2026-12 only the relayed-peers
 * handler trimmed the list (to a literal 2500, the value the bridge restated as SAVED_PEERS_MAX_COUNT).
 *
 * At the limit the list keeps its newest peers, the rule the relayed-peers trim (sort newest first, truncate) always
 * applied: a new peer replaces the oldest one when that one is older than it, and is refused otherwise. The pinned peer
 * (BRPeerIsPinned) and the canon peers (BRPeerCanon.h, by address) are never replaced, and a new peer of either kind
 * is never refused for its age.
 *
 * The canon is protected only on the network's standard port (params->standardPort): matched by address alone, a
 * peer relaying the canon addresses on other ports filled the list with entries nothing could replace, and the own
 * node and every fresh seeder peer were then refused (review of core #119, F1). The trims (the relayed handler's limit
 * and 3-hour cut, BRPeerManagerNew's limit) never remove a protected peer (F2).
 *
 * Three red arms, each judged by section tag: every section carrying the arm's tag must fail at least one check, and
 * no check outside those sections may fail.
 *   [cap]   -DPEER_LIST_CAP_UNFIXED          the add with no limit and no trim of the saved list (BRPeerManager.c);
 *   [port]  -DPEER_LIST_CANON_ANY_PORT_RED   the canon matched by address alone, any port (BRPeerListCap.h): the
 *                                            shape of core #119 at 37a0067;
 *   [trim]  -DPEER_LIST_TRIM_UNPROTECTED_RED the trims cut whatever sits at the end (BRPeerManager.c).
 * Untagged sections are guards that must pass in every build.
 *
 * #includes BRPeer.c and BRPeerManager.c (as rescan_pinned_peer_kat) and drives the real add on a real manager that
 * dials nobody, plus the bridge's saved_peers_deserialize.h for the one-value check.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "BRWallet.h"
#include "BRBIP32Sequence.h"
#include "BRBIP39Mnemonic.h"

#define _dummyThreadCleanup _dummyThreadCleanup_brpeer
#include "BRPeer.c"
#undef _dummyThreadCleanup
#include "BRPeerManager.c"

#include "saved_peers_deserialize.h"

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

/* A distinct IPv4-mapped address for n (10.x.y.z, never a canon address). */
static UInt128 addrOf(uint32_t n)
{
    UInt128 a = UINT128_ZERO;
    a.u16[5] = 0xffff;
    a.u8[12] = 10; a.u8[13] = (uint8_t)(n >> 16); a.u8[14] = (uint8_t)(n >> 8); a.u8[15] = (uint8_t)n;
    return a;
}

static BRPeer peerOf(uint32_t n, uint64_t timestamp)
{
    return (BRPeer){ addrOf(n), 12024, BR_PEER_CANON_SERVICES, timestamp, 0 };
}

static UInt128 canonAddr(size_t i)
{
    UInt128 a = UINT128_ZERO;
    if (! BRPeerCanonParseIPv4(BRPeerCanonIPAt(0, i), &a)) { printf("FIXTURE: canon entry %zu does not parse\n", i); exit(1); }
    return a;
}

static int holds(BRPeerManager *m, UInt128 addr, uint16_t port)
{
    for (size_t i = 0; i < array_count(m->peers); i++)
        if (UInt128Eq(m->peers[i].address, addr) && m->peers[i].port == port) return 1;
    return 0;
}

static uint16_t m_canonPortOf(BRPeerManager *m) { return m->params->standardPort; }

static BRPeerManager *newManager(BRWallet *w, const BRPeer peers[], size_t count)
{
    BRPeerManager *m = BRPeerManagerNew(&BRMainNetParams, w, (uint32_t)time(NULL), NULL, 0, peers, count);
    m->maxConnectCount = 0;   /* the fixture dials nobody */
    return m;
}

/* Fill the list to the limit through the internal add, peer n at timestamp base + n (so peer 0 is the oldest). */
static void fill(BRPeerManager *m, uint64_t base)
{
    for (uint32_t n = 0; n < BR_PEER_LIST_MAX_PEERS; n++) {
        BRPeer p = peerOf(n, base + n);
        _BRPeerManagerAddPeer(m, &p);
    }
}

int main(void)
{
    BRWallet *w = makeWallet();
    uint64_t now = (uint64_t)time(NULL), base = now - 100000;
    char what[200];

    printf("-- guard: the limit is one value, the core's --\n");
    check(BR_PEER_LIST_MAX_PEERS == 2500, "BR_PEER_LIST_MAX_PEERS is 2500, the trim's old literal");
    check(SAVED_PEERS_MAX_COUNT == BR_PEER_LIST_MAX_PEERS, "the bridge's SAVED_PEERS_MAX_COUNT is the core's limit");

    printf("-- guard: under the limit a peer is added once --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        int a = BRPeerManagerAddPeer(m, addrOf(1), 12024, BR_PEER_CANON_SERVICES);
        int b = BRPeerManagerAddPeer(m, addrOf(1), 12024, BR_PEER_CANON_SERVICES);
        int c = BRPeerManagerAddPeer(m, addrOf(2), 12024, BR_PEER_CANON_SERVICES);
        check(a == 1 && b == 0 && c == 1, "a new peer answers 1, a known one 0");
        check(array_count(m->peers) == 2, "the list holds the two distinct peers");
        BRPeerManagerFree(m);
    }

    printf("-- [cap] the public add stops at the limit --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        size_t added = 0;
        for (uint32_t n = 0; n < BR_PEER_LIST_MAX_PEERS + 500; n++)
            added += (size_t)BRPeerManagerAddPeer(m, addrOf(n), 12024, BR_PEER_CANON_SERVICES);
        snprintf(what, sizeof(what), "after %d distinct adds the list holds %zu (limit %d)",
                 BR_PEER_LIST_MAX_PEERS + 500, array_count(m->peers), BR_PEER_LIST_MAX_PEERS);
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, what);
        /* An add past the limit answers 1 only when the clock ticked since the oldest add (it replaced that one). */
        check(added >= BR_PEER_LIST_MAX_PEERS, "...and every add under it answered 1");
        BRPeerManagerFree(m);
    }

    printf("-- [cap] at the limit a newer peer replaces the oldest --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        fill(m, base);
        int r = BRPeerManagerAddPeer(m, addrOf(900000), 12024, BR_PEER_CANON_SERVICES);
        check(r == 1, "the new peer (timestamp now) is added");
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "the list still holds the limit");
        check(! holds(m, addrOf(0), 12024), "the oldest peer is the one it replaced");
        check(holds(m, addrOf(1), 12024), "...and the second oldest is still there");
        BRPeerManagerFree(m);
    }

    printf("-- [cap] at the limit an older peer (a DNS seed's, a relayed one) is refused --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        fill(m, base);
        BRPeer old = peerOf(900001, base - 10);
        size_t r = _BRPeerManagerAddPeer(m, &old);
        check(r == 0, "the internal add answers 0");
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "the list still holds the limit");
        check(! holds(m, old.address, old.port), "the older peer is not in the list");
        check(holds(m, addrOf(0), 12024), "...and the oldest peer was kept");
        BRPeerManagerFree(m);
    }

    printf("-- [cap] the pinned peer is never replaced --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        fill(m, base);
        BRPeerManagerSetPinnedPeer(m, addrOf(0), 12024, 0);   /* the oldest is the pinned one */
        int r = BRPeerManagerAddPeer(m, addrOf(900002), 12024, BR_PEER_CANON_SERVICES);
        check(r == 1, "the new peer is added");
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "the list still holds the limit");
        check(holds(m, addrOf(0), 12024), "the pinned peer, the oldest, is still there");
        check(! holds(m, addrOf(1), 12024), "...and the oldest unpinned one was replaced");
        BRPeerManagerFree(m);
    }

    printf("-- guard: a peer at the pinned address on another port is not the pinned peer --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        fill(m, base);
        BRPeerManagerSetPinnedPeer(m, addrOf(0), 12025, 0);
        BRPeer p = peerOf(900003, now);
        size_t slot = BRPeerListCapSlot(m->peers, array_count(m->peers), &p, m->pinnedAddr, m->pinnedPort, NULL, 0, 12024);
        check(slot < array_count(m->peers) && UInt128Eq(m->peers[slot].address, addrOf(0)),
              "the slot chosen is the oldest peer, whose port is not the pin's");
        BRPeerManagerFree(m);
    }

    printf("-- [cap] a canon peer is never replaced --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        BRPeer canon = { canonAddr(0), 12024, BR_PEER_CANON_SERVICES, base - 50, 0 };   /* older than every other */
        _BRPeerManagerAddPeer(m, &canon);
        for (uint32_t n = 0; n + 1 < BR_PEER_LIST_MAX_PEERS; n++) {
            BRPeer p = peerOf(n, base + n);
            _BRPeerManagerAddPeer(m, &p);
        }
        int r = BRPeerManagerAddPeer(m, addrOf(900004), 12024, BR_PEER_CANON_SERVICES);
        check(r == 1, "the new peer is added");
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "the list still holds the limit");
        check(holds(m, canon.address, 12024), "the canon peer, the oldest, is still there");
        check(! holds(m, addrOf(0), 12024), "...and the oldest other peer was replaced");
        BRPeerManagerFree(m);
    }

    printf("-- [cap] a new canon or pinned peer is never refused for its age --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        fill(m, now);   /* every peer newer than the two below */
        BRPeer canon = { canonAddr(1), 12024, BR_PEER_CANON_SERVICES, base, 0 };
        size_t r1 = _BRPeerManagerAddPeer(m, &canon);
        BRPeerManagerSetPinnedPeer(m, addrOf(800000), 12024, 1);
        BRPeer pinned = peerOf(800000, base);
        size_t r2 = _BRPeerManagerAddPeer(m, &pinned);
        check(r1 == 1 && holds(m, canon.address, 12024), "an old canon peer is added to a full list");
        check(r2 == 1 && holds(m, pinned.address, 12024), "an old pinned peer is added to a full list");
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "the list still holds the limit");
        check(! holds(m, addrOf(0), 12024) && ! holds(m, addrOf(1), 12024), "...the two oldest others made room");
        BRPeerManagerFree(m);
    }

    printf("-- [cap] a saved list longer than the limit keeps its newest peers --\n");
    {
        size_t n = BR_PEER_LIST_MAX_PEERS + 300;
        BRPeer *saved = calloc(n, sizeof(BRPeer));
        if (! saved) { printf("FIXTURE: no memory\n"); return 1; }
        for (size_t i = 0; i < n; i++) saved[i] = peerOf((uint32_t)i, base + i);   /* the last ones are the newest */
        BRPeerManager *m = newManager(w, saved, n);
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "BRPeerManagerNew holds the limit");
        check(! holds(m, addrOf(0), 12024) && ! holds(m, addrOf(299), 12024), "the 300 oldest were left out");
        check(holds(m, addrOf(300), 12024) && holds(m, addrOf((uint32_t)n - 1), 12024), "the newest were kept");
        BRPeerManagerFree(m);
        free(saved);
    }

    printf("-- [cap] the relayed-peers path holds the limit too --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        fill(m, base);
        BRPeer relayed[100];
        for (uint32_t i = 0; i < 100; i++) relayed[i] = peerOf(700000 + i, now - i);
        /* _peerRelayedPeers' own add, before its sort and trim: */
        for (uint32_t i = 0; i < 100; i++) _BRPeerManagerAddPeer(m, &relayed[i]);
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "the list holds the limit before any trim");
        check(holds(m, relayed[0].address, 12024) && ! holds(m, addrOf(99), 12024),
              "the 100 newer peers replaced the 100 oldest");
        BRPeerManagerFree(m);
    }

    printf("-- [port] a canon address on another port is an ordinary peer --\n");
    {
        BRPeer *full = calloc(BR_PEER_LIST_MAX_PEERS, sizeof(BRPeer));
        UInt128 canon[BR_PEER_CANON_MAX_COUNT];
        size_t canonCount = BRPeerCanonAddrs(0, canon, BR_PEER_CANON_MAX_COUNT);
        if (! full) { printf("FIXTURE: no memory\n"); return 1; }
        for (size_t i = 0; i < BR_PEER_LIST_MAX_PEERS; i++)
            full[i] = (BRPeer){ canon[i % canonCount], (uint16_t)(20000 + i), BR_PEER_CANON_SERVICES, base + i, 0 };
        BRPeer p = { addrOf(5), 12024, BR_PEER_CANON_SERVICES, now, 0 };
        check(BRPeerListCapSlot(full, BR_PEER_LIST_MAX_PEERS, &p, UINT128_ZERO, 0, canon, canonCount, 12024) == 0,
              "a full list of canon addresses on other ports gives up its oldest to a newer peer");
        check(! BRPeerListIsProtected(&full[0], UINT128_ZERO, 0, canon, canonCount, 12024),
              "canon address, port 20000: not protected");
        free(full);
    }

    printf("-- [port] the canon is protected on its network's standard port, and only there --\n");
    {
        BRPeer *full = calloc(BR_PEER_LIST_MAX_PEERS, sizeof(BRPeer));
        UInt128 canon[BR_PEER_CANON_MAX_COUNT];
        size_t canonCount = BRPeerCanonAddrs(0, canon, BR_PEER_CANON_MAX_COUNT);
        if (! full) { printf("FIXTURE: no memory\n"); return 1; }
        for (size_t i = 0; i < BR_PEER_LIST_MAX_PEERS; i++)   /* a pure-function list: repeats are allowed here */
            full[i] = (BRPeer){ canon[i % canonCount], 12024, BR_PEER_CANON_SERVICES, base, 0 };
        BRPeer p = { addrOf(5), 12024, BR_PEER_CANON_SERVICES, now, 0 };
        check(BRPeerListCapSlot(full, BR_PEER_LIST_MAX_PEERS, &p, UINT128_ZERO, 0, canon, canonCount, 12024) == BR_PEER_LIST_REFUSE,
              "no slot: every entry is a canon address on the standard port");
        check(BRPeerListCapSlot(full, 10, &p, UINT128_ZERO, 0, canon, canonCount, 12024) == 10, "under the limit: append");
        check(BRPeerListCapSlot(full, BR_PEER_LIST_MAX_PEERS, &p, UINT128_ZERO, 0, canon, canonCount, 12033) == 0,
              "on testnet26's port (12033) the same entries are ordinary peers");
        {
            BRPeerManager *t = BRPeerManagerNew(&BRTestNetParams, w, (uint32_t)time(NULL), NULL, 0, NULL, 0);
            UInt128 tc = UINT128_ZERO;
            BRPeerCanonParseIPv4(BRPeerCanonIPAt(1, 1), &tc);   /* a testnet26-only canon address */
            check(t->listCanonCount == BR_PEER_CANON_TESTNET_COUNT && UInt128Eq(t->listCanon[1], tc),
                  "a testnet manager protects the testnet canon (from its params)");
            check(m_canonPortOf(t) == 12033, "...on testnet26's standard port");
            BRPeerManagerFree(t);
        }
        free(full);
    }

    printf("-- [cap][port] canon addresses relayed on other ports cannot lock out the pin or the seeder --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        uint64_t relayMax = now + 10*60 - 2*60*60;   /* the newest stamp BRPeer.c's addr clamp lets through */
        UInt128 canon[BR_PEER_CANON_MAX_COUNT];
        size_t cc = BRPeerCanonAddrs(0, canon, BR_PEER_CANON_MAX_COUNT);
        BRPeer *relayer = BRPeerNew(BRMainNetParams.magicNumber);
        BRPeerCallbackInfo info; memset(&info, 0, sizeof(info));
        info.peer = relayer; info.manager = m;
        for (size_t i = 0; i < cc; i++) BRPeerManagerAddPeer(m, canon[i], 12024, BR_PEER_CANON_SERVICES);
        for (int b = 0; b < 3; b++) {
            BRPeer junk[1000];
            for (int i = 0; i < 1000; i++) {
                int k = b * 1000 + i;
                junk[i] = (BRPeer){ canon[k % cc], (uint16_t)(20000 + k), BR_PEER_CANON_SERVICES, relayMax, 0 };
            }
            _peerRelayedPeers(&info, junk, 1000);   /* the real handler: add, sort, trims */
        }
        BRPeerManagerSetPinnedPeer(m, addrOf(600000), 12024, 0);
        int r1 = BRPeerManagerAddPeer(m, addrOf(600000), 12024, BR_PEER_CANON_SERVICES);
        int r2 = BRPeerManagerAddPeer(m, addrOf(600001), 12024, BR_PEER_CANON_SERVICES);
        int realCanon = 1;
        for (size_t i = 0; i < cc; i++) realCanon &= holds(m, canon[i], 12024);
        check(r1 == 1 && holds(m, addrOf(600000), 12024), "the own node (pinned) is added after the flood");
        check(r2 == 1 && holds(m, addrOf(600001), 12024), "a fresh seeder peer (stamp now) is added after the flood");
        check(realCanon, "every canon peer on the standard port is still there");
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "the list holds the limit");
        BRPeerFree(relayer);
        BRPeerManagerFree(m);
    }

    printf("-- [trim] the relayed handler's 3-hour trim keeps the pin and the canon --\n");
    {
        BRPeerManager *m = newManager(w, NULL, 0);
        BRPeer *relayer = BRPeerNew(BRMainNetParams.magicNumber);
        BRPeerCallbackInfo info; memset(&info, 0, sizeof(info));
        info.peer = relayer; info.manager = m;
        BRPeer canon = { canonAddr(2), 12024, BR_PEER_CANON_SERVICES, now - 6*60*60, 0 };
        BRPeer pinned = peerOf(500000, now - 6*60*60);
        _BRPeerManagerAddPeer(m, &canon);
        _BRPeerManagerAddPeer(m, &pinned);
        BRPeerManagerSetPinnedPeer(m, pinned.address, pinned.port, 1);
        for (uint32_t n = 0; n < 1500; n++) { BRPeer p = peerOf(n, now - 5*60*60 + n); _BRPeerManagerAddPeer(m, &p); }
        BRPeer fresh[10];
        for (uint32_t i = 0; i < 10; i++) fresh[i] = peerOf(510000 + i, now - i);
        _peerRelayedPeers(&info, fresh, 10);
        snprintf(what, sizeof(what), "the trim ran: the list holds %zu (1000 expected)", array_count(m->peers));
        check(array_count(m->peers) == 1000, what);
        check(holds(m, pinned.address, pinned.port), "the pinned peer (the oldest) survived the trim");
        check(holds(m, canon.address, 12024), "the canon peer (as old) survived the trim");
        BRPeerFree(relayer);
        BRPeerManagerFree(m);
    }

    printf("-- [cap][trim] a saved list longer than the limit keeps its canon peers --\n");
    {
        size_t n = BR_PEER_LIST_MAX_PEERS + 300;
        BRPeer *saved = calloc(n, sizeof(BRPeer));
        if (! saved) { printf("FIXTURE: no memory\n"); return 1; }
        for (size_t i = 0; i + 1 < n; i++) saved[i] = peerOf((uint32_t)i, base + 10 + i);
        saved[n - 1] = (BRPeer){ canonAddr(3), 12024, BR_PEER_CANON_SERVICES, base, 0 };   /* the oldest of all */
        BRPeerManager *m = newManager(w, saved, n);
        check(array_count(m->peers) == BR_PEER_LIST_MAX_PEERS, "BRPeerManagerNew holds the limit");
        check(holds(m, canonAddr(3), 12024), "the canon peer, the oldest, was kept");
        check(! holds(m, addrOf(0), 12024) && holds(m, addrOf((uint32_t)n - 2), 12024),
              "the oldest others were left out, the newest kept");
        BRPeerManagerFree(m);
        free(saved);
    }

    BRWalletFree(w);
    if (g_fail) { printf("FAILED (%d check(s))\n", g_fail); return 1; }
    printf("PASSED\n");
    return 0;
}
