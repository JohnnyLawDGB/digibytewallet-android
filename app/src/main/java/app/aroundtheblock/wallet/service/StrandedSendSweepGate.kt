package app.aroundtheblock.wallet.service

import kotlinx.coroutines.delay

/**
 * The wallet's two peer counts, read on demand. [inFlight] is `NativeBridge.getPeerCount()`: every
 * peer that is not disconnected, including one still dialling or mid-handshake. [handshaken] is
 * `NativeBridge.getHandshakedPeerCount()`: the peers whose version/verack handshake has completed.
 */
internal class PeerCounts(val inFlight: () -> Int, val handshaken: () -> Int)

/**
 * PEER-COUNT-FOLLOWUPS: when the stranded-send sweep may publish a recorded send again.
 *
 * A publish needs a peer that can carry it, which is a handshaken peer. A peer that is still
 * dialling cannot: a fluff sent with only dials in flight goes nowhere, and still costs one of the
 * send's bounded sweep attempts ([StrandedSendSelector]). Over Tor the dials land well before any
 * handshake, so the in-flight count said "ready" for most of the bootstrap. The in-flight count is
 * kept for what it is for, deciding whether a peer manager is dead; it never decides a publish.
 */
internal object StrandedSendSweepGate {

    /** How long the start-of-sync sweep waits for a peer: covers a Tor bootstrap (~90 s) and its handshakes. */
    const val STARTUP_WAIT_MS = 150_000L

    /** How often the start-of-sync wait looks again. */
    const val STARTUP_POLL_MS = 2_000L

    /** A send may be published only with a handshaken peer to carry it. */
    fun canPublish(peers: PeerCounts): Boolean = peers.handshaken() > 0

    /**
     * The periodic sweep is due: the interval has passed since the last one, a handshaken peer is
     * there, and the store holds a pending send. [hasPending] is read last, so a tick that fails the
     * cheaper checks does not open the store.
     */
    fun periodicDue(nowMs: Long, lastMs: Long, intervalMs: Long, peers: PeerCounts, hasPending: () -> Boolean): Boolean =
        nowMs - lastMs >= intervalMs && canPublish(peers) && hasPending()

    /**
     * The start-of-sync wait: true as soon as a handshaken peer is there, false if none arrives
     * within [timeoutMs]. A false skips this sweep only; the periodic one tries again later.
     */
    suspend fun awaitPublishablePeer(
        peers: PeerCounts,
        timeoutMs: Long = STARTUP_WAIT_MS,
        pollMs: Long = STARTUP_POLL_MS,
        pause: suspend (Long) -> Unit = { delay(it) },
    ): Boolean {
        var waited = 0L
        while (!canPublish(peers) && waited < timeoutMs) {
            pause(pollMs); waited += pollMs
        }
        return canPublish(peers)
    }
}
