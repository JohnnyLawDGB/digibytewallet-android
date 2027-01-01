# iOS hand-off: which stored ledger the filter headers may stand beside

IDs: CF-WINDOW-RESCAN, STORE-DURABILITY. From the core change that scans heights again when the
filter-header chain is replaced. The core is shared; this part is the platform's, because the platform
writes the two files.

## The rule

**No filter headers are stored while a scan ledger that moved BACK is not on disk.**

A rebuild of the filter-header chain moves the scan back and hands the lower ledger to the save callback
before it hands over any header of the new chain. If the new headers land and that ledger does not, the
next start reads the old ledger, and the heights that were owed another scan read as scanned.

- "Moved back": the ledger's lowest needed height (`max(scannedThrough + 1, abandonedBelow)`) is below the
  one of the ledger last stored.
- The debt is sticky. It starts at the callback, not at the flush, because a scan that has caught up again
  by then looks like one that never moved. It ends when a ledger from after the move is stored, or when the
  stored ledger is deleted.
- A ledger that moved back needs no transaction checkpoint first: it claims less than the file. When the
  checkpoint is refused, store the snapshot from the bottom of the move, not the newest one.
- **A ledger that only moved forward and did not land holds nothing back.** An older, lower ledger beside
  newer headers claims too little, never too much. A wallet above the 100,000-transaction checkpoint limit
  is always in that state; holding its headers would make every cold start fetch them again.

## Android

`core/.../sync/CfLedgerTrail.kt` (the debt), `CfStateFlush.kt` (the order), `CfStateFlushTest` (the cases to
port). The callback notes each snapshot before a flush can take it (`SyncService.onSaveCfLedger`).
