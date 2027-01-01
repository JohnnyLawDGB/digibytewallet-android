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
2. **Notice a rebuild at the callbacks**, not at the save. Either the new ledger has a height open that the
   ledger before it claimed (remember the lowest: the *bottom*), or the new headers do not carry on the ones
   before. The first headers of a session count as a rebuild: nothing says which chain the file holds.
   It stays noticed until a save has stored headers.
3. **No rebuild:** transaction checkpoint, ledger, then headers, as before. One that fails stops no other.
4. **A rebuild:** each step only if the one before landed:
   1. if the stored ledger claims anything from the bottom up, a **bare ledger**: `scannedThrough` =
      `requestedThrough` = B - 1, no holes, B = the lower of the bottom and the stored ledger's lowest needed
      height. It claims nothing the file did not, so it needs no checkpoint and passes a refused one;
   2. the headers;
   3. the transaction checkpoint and the new ledger.
5. The checkpoint is written **after** the pair is taken, so that it covers what the ledger claims.
6. Saves take turns. After a failed ledger write, read the file again: it can have been replaced.

A refused checkpoint (a wallet above the 100,000-transaction limit) never holds headers back. Its frozen
ledger is safe beside newer headers **because** of step 4.1, not by itself: a frozen ledger with a hole can
claim too much after a rebuild. (An earlier version of this note said it never could. That was wrong.)

The core adds the last piece: `BRPeerManagerCFLedgerRestore` drops what a ledger claims above the restored
chain, for a stop between the two writes. So restore the chain before the ledger.

## Android

`core/.../sync/CfPendingState.kt` (rules 1, 2, 4.1), `CfStateFlush.kt` (3 to 6). Port the tests:
`CfStateFlushTest`, and above all `CfLedgerModelTest`, which runs moves, saves, refusals, failures, kills and
restarts in random order against a model and checks the invariant after every write.
