/*
 * rescan_pin_policy.h
 *
 * Whether the bridge clears the pin before a rescan (RESCAN-KEEPS-PINNED-PEER). Pure (no JNI) so a host KAT can
 * exercise it (native/src/test/host/rescan_pinned_peer_kat).
 *
 * Since core #118 BRPeerManagerRescan keeps a pinned download peer: it stays connected, a candidate and the download
 * peer, instead of being dropped for a new random one. That is right for the user's own node, the node they paired,
 * and the core cannot tell it from any other pin. The slot has a second user: the tip-stall and BIP158 watchdogs pin a
 * filter peer from the seeder's pool (a stranger) to hold it through a stall. Kept through a rescan, that peer could
 * keep the wallet on the very peer it was stuck on, so a rescan would no longer cure wedges (a) and (b). So the
 * bridge, which knows who set the pin, clears a pin that is not the own node's before every rescan, as
 * clearPinnedPeer does; the watchdogs pin again if the stall comes back.
 *
 * An exclusive pin is never cleared here, whoever set it: only the own node is pinned exclusive, and clearing it
 * would turn the exclusive dial off and send the wallet to public peers.
 */
#ifndef RESCAN_PIN_POLICY_H
#define RESCAN_PIN_POLICY_H

#include <stdint.h>

/* 1: clear the pin before the rescan. pinnedPort == 0 is no pin. ownNode: the pin was set by the own-node path
 * (setOwnNodePinnedPeer). exclusive: the pin dials only this node. */
static inline int rescan_clears_pin(uint16_t pinnedPort, int ownNode, int exclusive)
{
#ifdef RESCAN_PIN_POLICY_UNFIXED
    (void)pinnedPort; (void)ownNode; (void)exclusive;
    return 0;                        /* red arm only (rescan_pinned_peer_kat): never release a pin */
#endif
    if (pinnedPort == 0) return 0;   /* nothing to clear */
    if (ownNode || exclusive) return 0;
    return 1;
}

#endif /* RESCAN_PIN_POLICY_H */
