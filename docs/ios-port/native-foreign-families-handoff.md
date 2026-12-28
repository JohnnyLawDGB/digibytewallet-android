# Hand-off: account trees for a restored wallet (NATIVE-FOREIGN-FAMILIES), Android to iOS

Written 2026-12-24 by the Android session, for the iOS session. Plan task P5-2 ("D 10").
Design: `docs/superpowers/specs/2026-12-01-native-foreign-families-design.md` (cited as "D").
Plan: `docs/superpowers/plans/2026-12-01-native-foreign-families-plan.md`. Companion note for the
restore question and the seed-record keys it shares: `docs/handoffs/2026-12-24-coinomi-steps-2-3.md`.

The iOS port is not in this repository. It is a separate `digibytewallet-ios`; only `docs/ios-port/`
lives here. Everything below was read from the merged Android code and the pinned core. Where the
design says otherwise, the code is what is described, and section 7 lists the differences.

**Status (2026-12-24):** merged on Android `develop` for 4.1.6: the frozen golden KAT #323, core #107
(the account trees) and core #108 (the look-ahead cushion), the KATs #324, the bridge and Kotlin core
#326 (P3), the pin of #108 in #328, the screens #330 (P4a), and Recover funds plus the home card #331
(P4b). The restore question that now carries the choice is Coinomi U1, #347. 4.1.6 is not released.
Still owed, and none of it run yet: the device runs N1 to N9 (`docs/RESTORE-VERIFICATION.md`, D 11.5)
and the funded upgrade test (D 11.4, `RELEASING.md` §4). Pre-publish scenario J is added in the same
PR as this file.

## 1. What it is

A restored wallet can count, spend and watch the coins another wallet app keeps on two older paths,
both under the `"Bitcoin seed"` root:

| Tree | Path | Script | Addresses | Core bit |
|---|---|---|---|---|
| BIP44 | `m/44'/20'/0'` | P2PKH | `D…` | `BR_WALLET_ACCOUNT_COINOMI_44` = `0x1u` |
| BIP49 | `m/49'/20'/0'` | P2SH-P2WPKH | `S…` | `BR_WALLET_ACCOUNT_COINOMI_49` = `0x2u` |

`BR_WALLET_ACCOUNTS_ALL` is `0x3u`. The names say Coinomi because that is where the work began;
Ledger, Trezor and Securus use the same two paths. With the trees on, the wallet has five trees
instead of three. Their coins are credited, selected, signed and matched by compact filters like any
other, and nothing is sent to a server.

## 2. What iOS gets for free by taking the core pin

The core change is additive. An iOS build that keeps its current open call gets today's wallet,
byte for byte. iOS must change nothing to take the pin.

- `BRWalletOpenWithKeys` (`BRWalletOpen.h`) is unchanged. `BR_WALLET_OPEN_TREES` is still `0x7`, and
  `BRWalletMasterKeys` still holds three keys, so iOS's stored record of that struct does not change.
- A wallet opened that way derives, watches, selects and signs exactly as before. Change goes to the
  BIP84 internal chain. `BRWalletReceiveAddress` takes script types 0, 1 and 2 only; 3 and 4 (the
  account types) return `BR_ADDRESS_NONE`.
- The proof is `wallet_trees_frozen_kat` (#323). Its `golden.txt` was generated at core `c8befcb`,
  before any tree was added: the full address list in order, the filter elements, coin selection and
  signed bytes, for four seeds. Its ACCOUNTS ZERO arm opens the same wallets through
  `BRWalletOpenWithAccounts` with no bit set and must match the same file. **A diff to `golden.txt` is a
  review stop, not a regeneration.** Run it against any core pin iOS takes.

The new API, as merged:

```c
// BRWallet.h
#define BR_WALLET_ACCOUNT_COINOMI_44  0x1u
#define BR_WALLET_ACCOUNT_COINOMI_49  0x2u
#define BR_WALLET_ACCOUNTS_ALL        (BR_WALLET_ACCOUNT_COINOMI_44 | BR_WALLET_ACCOUNT_COINOMI_49)
void     BRWalletSetAccountKeys(BRWallet *wallet, uint32_t accounts,
                                const BRMasterPubKey *bip44, const BRMasterPubKey *bip49);
uint32_t BRWalletAccounts(BRWallet *wallet);          // the bits installed
uint64_t BRWalletAccountsBalance(BRWallet *wallet);   // satoshis on account chains; display only

// BRWalletOpen.h (static inline)
int BRWalletAccountKeysFromSeed(const void *seed, size_t seedLen, uint32_t accounts,
                                BRMasterPubKey *bip44, BRMasterPubKey *bip49);
BRWallet *BRWalletOpenWithAccounts(BRTransaction *transactions[], size_t txCount,
                                   BRWalletMasterKeys trees, uint32_t accounts,
                                   const BRMasterPubKey *bip44, const BRMasterPubKey *bip49);
```

- `BRWalletOpenWithAccounts` opens the three-tree wallet with its saved transactions, then installs
  the trees and re-runs the balance, so saved transactions on account addresses are credited. It
  returns NULL for an unknown bit or a named tree with no key.
- `BRWalletSetAccountKeys` is add-only. A tree once installed stays; there is no remove.
- Each tree's window is 50 receive and 30 change past the last used address, plus a look-ahead of
  100 (`SEQUENCE_*_ACCOUNT`, `SEQUENCE_ACCOUNT_LOOKAHEAD` in `BRBIP32Sequence.h`): 150 and 130 at open.
- `BRChainRebuild.h` holds the rebuild sequence as data (`BRChainRebuildStepAt`,
  `BRChainRebuildReloadStepAt`). It names an iOS in-session executor; this repo cannot say whether iOS
  has built one.

## 3. What iOS must build to adopt it

Mirror Android. Same names, same values, same rules.

**3.1 The stored value.** `watched_accounts` in the wallet's own seed record, a set of the names
`coinomi_bip44` and `coinomi_bip49` (`WatchedAccounts.kt`). The Coinomi note's section 1 already lists
it; this matches it.

- Absent reads as none. Names on disk; the bits exist only at the open call.
- Add-only. The writer refuses a record whose `wallet_origin` is not `restored`, so a created wallet
  can never have it.
- A value that is present and cannot be read (wrong type, or a name this build does not know) is
  **Unreadable, never none.** No writer overwrites it. The wallet opens with its three trees, the scan
  record is dropped first (`dropAccountsCovered`; the wallet is not opened until that lands), and no
  send starts.
- Every rewrite of the record (seed-key migration, passphrase migration) keeps the key.
- One more key not in the Coinomi note's table: `watched_accounts_added_later` (boolean), written with
  the set when the trees are turned on after the restore. It says the wallet's birth is not their floor.

**3.2 The open call.** The bridge (`jni_wallet.c`, `restoreWalletFromBytes` /
`recoverWalletFromBytes`, argument `accounts`) does this, and iOS should too:

- bits 0: call `BRWalletOpenWithKeys` exactly as before. Do not call `BRWalletOpenWithAccounts(…, 0, …)`.
- bits set: derive the two keys with `BRWalletAccountKeysFromSeed` from the resident seed, open with
  `BRWalletOpenWithAccounts`, then zero the keys. No key is stored.
- refuse the open for an unknown bit, and treat a wallet whose `BRWalletAccounts()` differs from the
  bits asked as a failed open. A wallet short of a tree shows a short balance without saying so.
- the create call has no accounts argument.
- Android also reads `walletAccounts()` (the bits loaded) and `accountsBalance()` for display.

**3.3 The per-network scan record.** In `dgb_history_rebuild` (per wallet and network), keys from
`HistoryRebuildOnUpgrade.kt`:

| Key | Meaning |
|---|---|
| `accounts_covered` | string set: the trees this network's stored history was scanned with from a floor |
| `accounts_covered_floor` | the floor that scan really reached; absent = not known |
| `accounts_scan_floor` | height the scan for the trees starts from; only ever lowered; genesis is stored as 1 |
| `accounts_scan_date` | unix seconds chosen while running the record's other network; converted to that network's floor at its next start |
| `accounts_date_settled` | earliest date already converted here |

A restore that chose the trees writes the floor (and the other network's date) **before** the seed
record, then writes the record, then opens (`recordThenOpen`). The floor is the highest checkpoint
more than a week before the chosen date (`AccountScanPolicy.floorForDate`). After the open, with
nothing stored on this network, it records the trees as covered.

**3.4 The "owed" rule and the send refusal.** `AccountScanPolicy` is pure; `AccountScan` reads the
stores. A scan is owed when this network has stored sync state and `watched_accounts` is not a subset
of `accounts_covered`. It is computed, never stored. A send is allowed only when all of these hold:
the setting reads, nothing is owed, every watched tree is covered, the wallet in memory was opened
with every watched tree, and the scan has reached the tip (`has_synced`). `AccountScan.sendWait`
names the reason: `UNREADABLE`, `SCAN_OWED`, `RESTART`, `SEARCHING`, or null.

- It is asked before the PIN prompt (`SpendAuth.authorizeSpend`) and before anything is built
  (`SpendPreflight`), for DGB, DigiDollar and DigiAsset sends, the sweep and recovery moves.
- The TX-QUEUE send gate never marks the history complete while it refuses (`SendHistory`,
  `accountScanClear`), so the core's gate refuses at the signer too.
- An owed scan with a floor is retried at the next start, before anything loads the transaction
  cache, without asking the user (`HistoryRebuildOnUpgrade.runAtProcessStart`). It waits for the
  wallet's own unsettled sends, under the same cap as the one-time rebuild.

**3.5 The restore choice.** One question, "Where is this phrase from?" (`PhraseSourceScreen.kt`,
`WalletIdentityProperties.forRestored`). Coinomi note, section 5, has the text.

| Answer | `watched_accounts` |
|---|---|
| This app or the DigiByte app | none |
| Coinomi | both |
| Another wallet | both |
| Not sure | none |

A created wallet gets none. The date screen has no checkbox (D 9.1 banner).

**3.6 Settings, Recovery section** (`WatchAccountsFlow.kt`, `watchAccountsRow`). The reason to refuse
decides first, so a refused wallet always shows why:

| Row | When | Shown |
|---|---|---|
| HIDDEN | not a restored wallet | nothing |
| OFFER | restored, none watched | "Also look for coins from another wallet app" |
| OWED | `SCAN_OWED` | search not run here; cannot send; tap to run |
| RESTART | `RESTART` | the app must restart before sending |
| LOOKING | `SEARCHING` | "Looking for coins from another wallet app" |
| ON | watched and settled | "Counting coins from another wallet app", with `BRWalletAccountsBalance` (masked when balances are hidden) |
| UNREADABLE | setting or record unreadable | cannot send; restart or restore |

The flow may start from OFFER, OWED and ON ("Scan again").

**3.7 Turning it on for a synced wallet** (`WatchAccountsScreen`, `WalletManager.addWatchedAccounts`,
`rebuildForAccounts`). In this order:

1. The user picks a date on the restore's date list; the wallet's creation year is preselected. "I
   don't remember" is genesis. The screen states the cost and that it cannot be undone.
2. PIN or biometric.
3. Store the floor for this network, and the date for the record's other network, then add both trees
   to `watched_accounts` in one checked commit. If the floor does not land, the setting is not written.
4. Run the existing full chain rebuild from the floor (`rebuildFromChainRescanFrom`, the
   `BRChainRebuild.h` sequence). Answers: `STARTED` (restart the app), `NOT_STARTED`, `SENDS_PENDING`.
   On the last two the setting stays written, the scan is owed, sends are refused, and the next start
   retries. A rebuild writes `accounts_covered` only once its floor reaches `accounts_scan_floor`.

There is no new recovery path, and no near-tip resume for this. The flow always adds both trees.

**3.8 Recover funds** (`OwnAccountsOverlay.kt`, `RecoverFundsViewModel`). On the wallet's own phrase,
with trees loaded: a BIP44 DGB or BIP49 DGB hit drops every outpoint the wallet already holds
(`classifyOutpoints`); what remains is past the window and is offered for sweep as before, marked
"Not counted by this wallet". With the trees off on a restored wallet, a hit on either path offers
"Count these in this wallet", which opens the flow of 3.7; sweep stays. The home card
(`RestoreNudge`) offers "Look in this wallet" only while the trees are off.

**3.9 Invariants iOS must keep.** Change goes to BIP84. Receive never hands out an account address.
There is no "off": the only way back to three trees is a wipe and a restore without the choice.
DigiAsset change stays on its source address (D 6.3), so an asset on a `D…` address keeps its
remainder there. The transfer-rule gate is unchanged.

## 4. The parity warning

Until iOS builds section 3, the same phrase shows different balances on the two apps. Restored on
Android as "Coinomi" or "Another wallet", the wallet counts the `m/44'` `D…` and `m/49'` `S…` coins.
Restored on iOS, it does not. **iOS is the one missing coins.** iOS also cannot spend them: its sends
select only the three trees it opened. Nothing is lost on chain, and nothing tells the iOS user.

What to tell an iOS user meanwhile: if a phrase from Coinomi, Ledger, Trezor or Securus shows less
than expected, use Recover funds to find and sweep the older coins into the wallet's own addresses.
That path still exists on both platforms. Do not tell them the two apps will agree.

## 5. Tests to port or mirror

Host KATs (run against iOS's pin as they are): `wallet_trees_frozen_kat`, `account_trees_kat`
(addresses for "abandon … about" and the other seeds against independent vectors and
`account_model.py`; credit, selection, signing, mixed inputs, change on BIP84, Receive never an
account address), and the suites #324 extended: `cf_gap_rescan_kat`, `watched_addr_kat`,
`unconfirmed_spend_sig_kat`. `saved_tx_array_kat` holds the bridge argument (`accounts_argument`,
red arm `BRIDGE_ACCOUNTS_ARG_UNFIXED`); iOS needs its own equivalent for its open call.

Kotlin tests to mirror in Swift: `WatchedAccountsStoreTest`, `SeedRecordWatchedAccountsTest`,
`AccountBitsTest`, `AccountScanPolicyTest`, `AccountScanSendRefusalTest`,
`AccountScanRetryAtStartTest`, `HistoryRebuildAccountsCoveredTest`, `RestoreWithAccountsDurableTest`,
`OnboardingPhraseSourceTest`, `OnboardingWatchedAccountsTest`, `WatchAccountsFlowTest`,
`WatchAccountsViewModelTest`, `RecoveryScanAccountsOverlayTest`, `RecoverFundsAccountsOfferTest`,
`RestoreNudgeTest`, and the wipe and upgrade tests that read the key (`UpgradeFrom414Test`,
`WalletWipeEveryWalletTest`, `WalletRemovalTest`, `WipeLeavesNoWalletNamesTest`).

Pre-publish scenario J (`scripts/pre-publish-test.sh`, added with this file): restore the public test
phrase answering "Another wallet"; Receive still shows a `dgb1…` address; once synced, Settings shows
"Counting coins from another wallet app". It sends nothing. An iOS UI test should assert the same.

## 6. Not yet shown on Android

Device runs N1 to N9 (real sends from `D…` and `S…` coins, a mixed send, a later deposit, enable on a
synced wallet, a DigiAsset on a `D…` address, a kill between the setting and the rebuild, lock and
force-stop) and the funded upgrade test. Treat the feature as unproven on a device until they pass.

## 7. Where the design and the merged code differ

- D 3.1 puts every name in `BRWalletOpen.h`. The bits, `BRWalletSetAccountKeys`, `BRWalletAccounts`
  and `BRWalletAccountsBalance` are in `BRWallet.h`; the two helpers are inline in `BRWalletOpen.h`.
- D 8.2 names two keys. The code has five (3.3) and the seed-record key `watched_accounts_added_later`.
- D 8.2 refuses sends when owed. The code also refuses when unreadable, when a tree is not covered
  even with nothing stored, when the loaded wallet lacks a tree, and until the scan reaches the tip.
- D 9.2 has three Settings states. The code has seven (3.6).
- D 9.1 and D 11.3 describe a checkbox; the restore question replaced it (U1, #347), and scenario J
  answers "Another wallet".
- D 8.2 says the core gate is not yet wired. TX-QUEUE PR 4 (#343) has merged, and the history is never
  marked complete while the account scan refuses.
