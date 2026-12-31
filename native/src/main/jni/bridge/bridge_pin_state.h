/*
 * bridge_pin_state.h
 *
 * The bridge's remembered pin (the own node, or a watchdog's pick from the seeder's pool) and every operation on it,
 * each under the pin's own lock. Pure (no JNI) so a host KAT can exercise the real operations
 * (native/src/test/host/rescan_pinned_peer_kat), including the race below.
 *
 * WHY A LOCK OF ITS OWN. Every JNI entry that touches the pin holds PEER_GUARD, but the release before the first-sync
 * rescan runs in bridge_syncStopped, a core callback that cannot take PEER_GUARD (a callback can fire while a JNI
 * thread holds PEER_GUARD and waits on the manager). Without a lock, a setOwnNodePinnedPeer landing between that
 * release's decision and its clear had its new own-node pin erased, while Kotlin believed ownNodePinned = true; and
 * the clear could leave exclusive = 1 beside port = 0, so injectPeerByIp's exclusive guard dropped every peer.
 *
 * LOCK ORDER. The pin lock is a leaf. Held, it may take only the peer manager's lock, inside the apply callback
 * (BRPeerManagerSetPinnedPeer / BRPeerManagerClearPinnedPeer, which take manager->lock and release it). No path holds
 * manager->lock and then takes the pin lock: the core calls its callbacks (syncStopped included) after releasing
 * manager->lock, and the core never calls into this header. PEER_GUARD may be held when the pin lock is taken, never
 * taken while it is held. Nothing here waits on a peer thread (no BRPeerManagerFree, no Disconnect), so the lock is
 * held only for a few stores and one manager-lock section.
 *
 * "ONLY MY NODE" IS NOT THE PIN (OWN-NODE-EXCLUSIVE-UNRESOLVED). `only` is what the user asked for, stated by
 * setOwnNodeOnly and changed by nothing else. The pin comes and goes with the node's address (a name that does not
 * resolve, a name while Tor is on); `only` stays, reaches every new manager, and with no pin means nobody is dialled.
 * While it is on, a peer the wallet picked itself (ownNode 0) is neither stored nor kept.
 *
 * PIN_ONLY_BRIDGE_UNFIXED: red arm only (own_node_only_kat), a bridge that does not know the intent.
 * RESCAN_PIN_RACE_UNFIXED: red arm only (rescan_pinned_peer_kat), the lock taken by nobody.
 * RESCAN_PIN_RACE_HOOK: KAT seam only, run between the release's decision and its clear.
 */
#ifndef BRIDGE_PIN_STATE_H
#define BRIDGE_PIN_STATE_H

#include <pthread.h>
#include <stdint.h>
#include "BRInt.h"
#include "rescan_pin_policy.h"

typedef struct {
    UInt128  addr;
    uint16_t port;        /* 0: no pin (the address is then inert) */
    int      exclusive;   /* dial only this node; never 1 without a pin stored with it */
    int      ownNode;     /* 1: set by the own-node path (setOwnNodePinnedPeer), kept through a rescan */
    int      only;        /* 1: the user allows no peer but the own node, pinned or not (setOwnNodeOnly) */
} BridgePin;

/* Hands the pin to the live manager, under the pin lock. pin->port == 0: clear the manager's pin. */
typedef void (*BridgePinApply)(void *ctx, const BridgePin *pin);

static inline void bridge_pin_lock(pthread_mutex_t *lock)
{
#ifndef RESCAN_PIN_RACE_UNFIXED
    pthread_mutex_lock(lock);
#else
    (void)lock;
#endif
}

static inline void bridge_pin_unlock(pthread_mutex_t *lock)
{
#ifndef RESCAN_PIN_RACE_UNFIXED
    pthread_mutex_unlock(lock);
#else
    (void)lock;
#endif
}

/* setPinnedPeer / setOwnNodePinnedPeer. Exclusivity goes off first and comes back only with a valid pin; an invalid
 * one leaves the stored address and port, and the manager, as they were. Refused (0) for a peer that is not the own
 * node while only the own node is allowed. */
static inline int bridge_pin_store(pthread_mutex_t *lock, BridgePin *g, int valid, UInt128 addr, uint16_t port,
                                   int exclusive, int ownNode, BridgePinApply apply, void *ctx)
{
    bridge_pin_lock(lock);
    if (g->only && ! ownNode) {
        bridge_pin_unlock(lock);
        return 0;
    }
    g->exclusive = 0;
    if (valid) {
        g->addr = addr;
        g->port = port;
        g->exclusive = exclusive ? 1 : 0;
        g->ownNode = ownNode ? 1 : 0;
        if (apply) apply(ctx, g);
    }
    bridge_pin_unlock(lock);
    return 1;
}

/* setOwnNodeOnly: whether the own node is the only peer allowed. On: a pin the wallet picked itself goes. Off: the
 * pin that is left is an ordinary one, at once, so peers added next are not refused for it. */
static inline void bridge_pin_set_only(pthread_mutex_t *lock, BridgePin *g, int only, BridgePinApply apply, void *ctx)
{
#ifndef PIN_ONLY_BRIDGE_UNFIXED
    bridge_pin_lock(lock);
    g->only = only ? 1 : 0;
    if (g->only && ! g->ownNode) {
        g->addr = UINT128_ZERO;
        g->port = 0;
    }
    g->exclusive = (g->only && g->port != 0) ? 1 : 0;
    if (apply) apply(ctx, g);
    bridge_pin_unlock(lock);
#else
    (void)lock; (void)g; (void)only; (void)apply; (void)ctx;
#endif
}

/* May this address enter the pool? Any, unless the wallet is held to the own node; then the pin alone. */
static inline int bridge_pin_admits(const BridgePin *pin, UInt128 addr, uint16_t port)
{
    if (! pin->exclusive && ! pin->only) return 1;
    return pin->port != 0 && port == pin->port && UInt128Eq(addr, pin->addr);
}

/* clearPinnedPeer: forget the pin, so no later manager gets it, and clear the live manager's. `only` stays. */
static inline void bridge_pin_forget(pthread_mutex_t *lock, BridgePin *g, BridgePinApply apply, void *ctx)
{
    bridge_pin_lock(lock);
    g->exclusive = 0;
    g->addr = UINT128_ZERO;
    g->port = 0;
    g->ownNode = 0;
    if (apply) apply(ctx, g);
    bridge_pin_unlock(lock);
}

/* releaseOwnNodePin: as bridge_pin_forget, for the own node's pin only. 1: released. */
static inline int bridge_pin_forget_own(pthread_mutex_t *lock, BridgePin *g, BridgePinApply apply, void *ctx)
{
    int released = 0;

    bridge_pin_lock(lock);
    int ours = g->ownNode;
#ifdef PIN_ONLY_BRIDGE_UNFIXED
    ours = 1;   /* red arm only: whoever set it */
#endif
    if (g->port != 0 && ours) {
        g->exclusive = 0;
        g->addr = UINT128_ZERO;
        g->port = 0;
        g->ownNode = 0;
        if (apply) apply(ctx, g);
        released = 1;
    }
    bridge_pin_unlock(lock);
    return released;
}

/* Before a rescan: release the pin unless it is the own node's (rescan_clears_pin), deciding and clearing under one
 * hold of the lock. 1: released. */
static inline int bridge_pin_release_for_rescan(pthread_mutex_t *lock, BridgePin *g, BridgePinApply apply, void *ctx)
{
    int released = 0;

    bridge_pin_lock(lock);
    if (rescan_clears_pin(g->port, g->ownNode, g->exclusive)) {
#ifdef RESCAN_PIN_RACE_HOOK
        RESCAN_PIN_RACE_HOOK();
#endif
        g->port = 0;
        g->ownNode = 0;
        g->exclusive = 0;
        if (apply) apply(ctx, g);
        released = 1;
    }
    bridge_pin_unlock(lock);
    return released;
}

/* startSync: hand the remembered pin, and "only my node", to a new manager. 1: there was either. */
static inline int bridge_pin_reapply(pthread_mutex_t *lock, BridgePin *g, BridgePinApply apply, void *ctx)
{
    int had = 0;

    bridge_pin_lock(lock);
    if (g->port != 0 || g->only) {
        if (apply) apply(ctx, g);
        had = 1;
    }
    bridge_pin_unlock(lock);
    return had;
}

/* A consistent copy, for the readers that decide on the pin (injectPeerByIp's exclusive guard, startSync). */
static inline BridgePin bridge_pin_snapshot(pthread_mutex_t *lock, BridgePin *g)
{
    BridgePin copy;

    bridge_pin_lock(lock);
    copy = *g;
    bridge_pin_unlock(lock);
    return copy;
}

#endif /* BRIDGE_PIN_STATE_H */
