// peer_canon_kat: the built-in compact-filter peers (core BRPeerCanon.h) are what the header says they are, and the
// Android bridge's own copy (jni_peer.c) is the same list in the same order. The lists decide what a fresh wallet
// dials, what the penalty set exempts and what the peer list protects: two that differ do those things to different
// peers, and nothing else in the tree compares them.
//
// bridge_lists.inc is written by run.sh from jni_peer.c, never by hand.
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

int main(void)
{
    check("mainnet", 0, bridgeMainnet, sizeof(bridgeMainnet) / sizeof(*bridgeMainnet));
    check("testnet", 1, bridgeTestnet, sizeof(bridgeTestnet) / sizeof(*bridgeTestnet));
    printf(fails ? "peer_canon_kat: FAIL (%d)\n" : "peer_canon_kat: PASS\n", fails);
    return fails ? 1 : 0;
}
