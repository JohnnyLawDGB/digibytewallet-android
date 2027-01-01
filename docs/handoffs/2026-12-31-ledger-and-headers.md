# iOS hand-off: storing the scan ledger and the filter headers together

IDs: CF-WINDOW-RESCAN, STORE-DURABILITY. From the core change that scans heights again when the
filter-header chain is replaced. The core is shared; this part is the platform's, because the platform
writes the two files.

**Invariant: the stored ledger never claims a height that neither the stored filter headers nor the saved
transactions back.**

A ledger claims every height up to its `requestedThrough`, except its holes (outstanding and parked): the
next start does not look at those again. It claims heights above a hole too, so `scannedThrough` is not the
measure. A claim stops being true when the filter-header chain is rebuilt: what was judged from some height
up was judged on headers that are gone.

## The rule

1. **Take both states at one moment**, under the lock the two core callbacks use to hand them over. The
   core calls the ledger callback before the header callback, so the pair then belongs to one chain.
2. **Remember the bottom**: at each ledger callback, the lowest height that is open in the new ledger and
   that the one before it claimed (the first of a session: the file). It is kept until the file is replaced.
   From the bottom up, the stored ledger's claims are void.
3. **Compare the new headers with the stored ones**: do they still hold the stored chain's last header at its
   height? Keep that header and height from the restore at start and from each header write that lands; after
   one that failed the file can be either, so the new headers must carry on both. Do not assume: with nothing to compare, treat them as another chain, but then a device with no room for the
   header file never stores a ledger.
4. **The same chain:** transaction checkpoint, ledger, headers.
   **Another chain:** headers, then checkpoint and ledger, and the ledger only if the headers landed.
5. **No headers land while the stored ledger claims anything from the bottom up.** The new ledger settles
   that in the first order of rule 4. Where it cannot be stored, and always before the headers of another
   chain, a **bare ledger** does: `scannedThrough` = `requestedThrough` = B - 1, no holes, B = the lower of
   the bottom and the stored ledger's lowest needed height, and the stored surfaced mark (`abandonedBelow`)
   if it is not above B. It claims nothing the file did not, so it needs no checkpoint and passes a refused
   one.
6. The checkpoint is written **after** the pair is taken, so that it covers what the ledger claims.
7. Saves take turns. After a failed ledger write, read the file again: it can have been replaced.

A refused checkpoint (a wallet above the 100,000-transaction limit) never holds headers back. Its frozen
ledger is safe beside newer headers **because** of rule 5, not by itself: a frozen ledger with a hole can
claim too much after a rebuild. (An earlier version of this note said it never could. That was wrong.)

The core adds the last piece: `BRPeerManagerCFLedgerRestore` drops what a ledger claims above the filter
headers restored from disk, for a stop between the two writes. So set the stored chain before the ledger is
restored. A manager that was given no stored chain keeps the ledger as it is.

## Android

`core/.../sync/CfPendingState.kt` (rules 1, 2, 4.1), `CfStateFlush.kt` (3 to 6). Port the tests:
`CfStateFlushTest`, and above all `CfLedgerModelTest`, which runs moves, saves, refusals, failures, kills and
restarts in random order against a model and checks the invariant after every write.
