// peer_canon_kat: the built-in compact-filter peers (core BRPeerCanon.h) are what the header says they are, and the
// Android bridge's own copy (jni_peer.c) is the same list in the same order. The lists decide what a fresh wallet
// dials, what the penalty set exempts and what the peer list protects: two that differ do those things to different
// peers. (NetworkDestinationsGateTest compares the mainnet lists too; this suite also runs in the core's CI, covers the
// testnet list, and checks the core's own parser against inet_pton.)
//
// bridge_lists.inc is written by run.sh from jni_peer.c, never by hand.
#include <arpa/inet.h>
#include <stdio.h>
#include <string.h>
#include "BRPeerCanon.h"
#include "bridge_lists.inc"

static int fails;
#define CHECK(ok, ...) do { if (!(ok)) { fails++; printf("FAIL: " __VA_ARGS__); printf("\n"); } } while (0)

static void check(const char *name, int testnet, const char *const *bridge, size_t bridgeCount)
{
    size_t count = 0, i, j;
    const char *const *core = BRPeerCanonIPs(testnet, &count);

    CHECK(count == BRPeerCanonCount(testnet), "%s: two counts", name);
    CHECK(count > 0 && count <= BR_PEER_CANON_MAX_COUNT, "%s: %zu entries do not fit a caller's array", name, count);
    CHECK(count == bridgeCount, "%s: the core has %zu entries, the bridge %zu", name, count, bridgeCount);
    for (i = 0; i < count; i++) {
        UInt128 a = UINT128_ZERO;
        CHECK(core[i] && BRPeerCanonParseIPv4(core[i], &a), "%s: entry %zu is not an IPv4 literal: %s", name, i,
              core[i] ? core[i] : "(none)");
        if (!core[i]) continue;
        for (j = 0; j < i; j++) CHECK(!core[j] || strcmp(core[i], core[j]) != 0, "%s: %s is listed twice", name, core[i]);
        if (i < bridgeCount) CHECK(strcmp(core[i], bridge[i]) == 0, "%s: entry %zu is %s in the core, %s in the bridge",
                                   name, i, core[i], bridge[i]);
    }
    printf("%s: %zu entries\n", name, count);
}

// The core's parser takes what inet_pton takes, to the same IPv4-mapped address, and refuses what it refuses.
static void checkParser(void)
{
    static const char *const said[] = {
        "1.2.3.4", "0.0.0.0", "255.255.255.255", "10.0.200.9", "256.1.1.1", "1.2.3", "1.2.3.4.5", "1.2.3.4 ", " 1.2.3.4",
        "01.2.3.4", "1.2.3.04", "1..2.3", "1.2.3.", ".1.2.3", "", "a.b.c.d", "1.2.3.4a", "0x1.2.3.4", "-1.2.3.4",
        "1.2.3.1000", "::1", "digiscope.me",
    };
    size_t i;

    for (i = 0; i < sizeof(said) / sizeof(*said); i++) {
        struct in_addr ip4;
        UInt128 mine = UINT128_ZERO, theirs = UINT128_ZERO;
        int ok = BRPeerCanonParseIPv4(said[i], &mine), want = inet_pton(AF_INET, said[i], &ip4) == 1;
        CHECK(ok == want, "parser: \"%s\" is %s here and %s by inet_pton", said[i], ok ? "taken" : "refused",
              want ? "taken" : "refused");
        if (! ok || ! want) continue;
        theirs.u16[5] = 0xffff;
        theirs.u32[3] = ip4.s_addr;
        CHECK(UInt128Eq(mine, theirs), "parser: \"%s\" gives another address than inet_pton", said[i]);
    }
}

int main(void)
{
    checkParser();
    check("mainnet", 0, bridgeMainnet, sizeof(bridgeMainnet) / sizeof(*bridgeMainnet));
    check("testnet", 1, bridgeTestnet, sizeof(bridgeTestnet) / sizeof(*bridgeTestnet));
    printf(fails ? "peer_canon_kat: FAIL (%d)\n" : "peer_canon_kat: PASS\n", fails);
    return fails ? 1 : 0;
}
