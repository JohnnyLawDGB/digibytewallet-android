// For host KATs that #include BRPeerManager.c and hand cfheaders batches to _peerRelayedCFHeaders themselves.
//
// The core takes a cfheaders batch only as the answer to a getcfheaders it sent (CF-UNSOLICITED; proven, with requests
// read off the wire, in cf_header_request_kat). The suites that include this file are about what happens to an answer
// AFTER that check, so their batches are given the request they answer: this peer, this range, this stop block.
// The range is the one the stop block implies when it is resident; for a made-up stop hash it is the next range the
// chain expects, ending on the main chain's block there. A rig that holds no block at that height gets one stub block:
// as its tip, linked straight to the old tip (its block floor does not move), or under its lowest block.
//
// Include it after BRPeerManager.c: from here on the suite's own calls go through cfAnswerAsAsked; the handler the
// core registers with a peer is untouched.
#ifndef cf_asked_h
#define cf_asked_h

static void cfAnswerAsAsked(void *info, uint8_t filterType, UInt256 stopHash, UInt256 prevFilterHeader,
                            const UInt256 *filterHashes, size_t count)
{
    BRPeerManager *m = ((BRPeerCallbackInfo *)info)->manager;
    const BRPeer *peer = ((BRPeerCallbackInfo *)info)->peer;

    if (count > 0) {
        MGR_LOCK(m);
        BRMerkleBlock *sb = BRSetGet(m->blocks, &stopHash);
        uint32_t start = m->compactFilterChain ? BRCompactFilterChainNextHeight(m->compactFilterChain)
                         : (m->autoFetchCFiltersEnabled ? m->autoFetchCFiltersStart : 0);
        if (sb && sb->height != BLOCK_UNKNOWN_HEIGHT && sb->height + 1 >= count) start = sb->height + 1 - (uint32_t)count;
        uint32_t stop = start + (uint32_t)count - 1;
        if (! sb) {
            BRMerkleBlock *low = m->lastBlock, *b;
            UInt256 ours = _BRPeerManagerBlockHashAtHeight(m, stop);
            if (! UInt256IsZero(ours)) stopHash = ours;
            else {
                sb = BRMerkleBlockNew();
                sb->blockHash = stopHash;
                sb->height = stop;
                while (low && low->height > stop && (b = BRSetGet(m->blocks, &low->prevBlock))) low = b;
                if (! low || low->height < stop) {
                    if (low) sb->prevBlock = low->blockHash;
                    m->lastBlock = sb;
                }
                else low->prevBlock = stopHash;
                BRSetAdd(m->blocks, sb);
            }
        }
        _cfHeadersAskNoteLocked(m, peer, filterType, start, stop, stopHash);
        MGR_UNLOCK(m);
    }
    _peerRelayedCFHeaders(info, filterType, stopHash, prevFilterHeader, filterHashes, count);
}
#define _peerRelayedCFHeaders cfAnswerAsAsked

#endif // cf_asked_h
