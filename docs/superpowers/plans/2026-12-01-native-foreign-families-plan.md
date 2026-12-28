# NATIVE-FOREIGN-FAMILIES: build plan for 4.1.6

> **Status 2026-12-24: P0 to P5 MERGED. Runs N1 to N9: most passed on 2026-12-03 and 2026-12-04; what was not run is in `docs/RESTORE-VERIFICATION.md`. Owed before 4.1.6 ships: the funded upgrade test (D 11.4).**
> The table below is as of 2026-12-02 except its last three rows.
> Written on 2026-12-01 at `origin/develop` `b72c93d1b`, core pin `c8befcb`. Design:
> `docs/superpowers/specs/2026-12-01-native-foreign-families-design.md`. Its section numbers
> are cited as "D 3.2". Where this work sits in the release, and what it shares files with:
> `docs/superpowers/plans/2026-12-02-4.1.6-completion-roadmap.md`.
>
> | PR | State on 2026-12-02 |
> |---|---|
> | P0 | merged: android #323 (2026-12-01) |
> | P1 | merged: core #107, `98040bc7c` (2026-12-01) |
> | P1 follow-up, not in this plan | merged: core #108, `98551148b` (2026-12-02), the look-ahead cushion: account chains derive 150 receive and 130 change at open; register time keeps 50 and 30 |
> | P2 | merged: android #324 (2026-12-02), pin `98040bc7c` |
> | Pin of core #108 (the roadmap's F-PIN) | not merged. The KAT edits are on branch `feat/account-lookahead-kats`; the submodule pointer there is still `98040bc7c` on 2026-12-02; no pull request. Core CI's push run on `develop` at `98551148b` failed in `account_trees_kat`, so the pin needs the rule-7 dispatch run with `android_ref` set to that branch (`docs/development-process.md`) |
> | P3 (the roadmap's P3a = task P3-1, and P3b = tasks P3-2 and P3-3; the split is "Landing P3" below) | merged as one PR: android #326 (2026-12-03) |
> | P4 | merged: P4a android #330, P4b android #331 (2026-12-05) |
> | P5 | P5-1 (pre-publish scenario J) and P5-2 (documents, the iOS hand-off) merged as one PR: android #366 (2026-12-24). The runs N1 to N9: `docs/RESTORE-VERIFICATION.md` |
>
> Since P4 the restore answers "Coinomi" and "Another wallet" and the Settings row turn the account
> trees on. 4.1.6 is held until P0 to P5 are merged (owner, 2026-12-01).
>
> **As built (#324), different from task P2-1:** `cf_gap_rescan_kat`, `watched_addr_kat` and
> `unconfirmed_spend_sig_kat` were extended. The cases meant for the other five suites are in
> the new `account_trees_kat`. That suite has no line in `.github/kat-shards/timings.txt` yet.
>
> **Owner, 2026-12-01: "go with your defaults".** Design questions Q1 to Q6 are answered with
> the default each states: add-only (Q1); "Coinomi" and "Another wallet" both turn the families
> on when the Coinomi restore question is built (Q2); no spend-first rule (Q3); DigiAsset change
> stays on its source address (Q4); windows of 50 receive and 30 change (Q5); the empty-wallet
> card's first button becomes "Look in this wallet" (Q6).

> **P3, 2026-12-02: built, on `feat/account-trees-bridge`, as ONE pull request** (the lead's brief;
> "Landing P3" below says two). It waits for Mark like every gated PR. What the code decided where
> this plan left it open, and where it differs:
>
> - **The one entry before the PIN prompt** is `SpendAuth.authorizeSpend` (app): DGB, DigiDollar and
>   DigiAsset sends, the sweep and the recovery move pass it; Digi-ID, Hub sign-in, node pairing and
>   wallet management keep `SpendAuth.authorize` and are not refused. The three sends build their
>   transaction at Review, before that entry, so the same question is also asked in
>   `SpendPreflight.completed` (core), ahead of the pre-spend pass: nothing is built for an owed
>   wallet. The sweep and the recovery move build nothing before the prompt.
> - **The refusal's text** is the existing `send_wait_for_sync` (design 8.2, "the existing wait
>   wording"). `send_wait_accounts_scan` arrives with P4-7's 13 languages; P3 adds no string.
> - **A scan covers the accounts only when its floor reaches theirs** (`AccountScanPolicy.rescanCover`):
>   a manual rebuild or a one-time rebuild of an owed wallet first carries `accounts_scan_floor` into
>   its floor, and writes `accounts_covered` only then.
> - **After review:** `addWatchedAccounts(accounts, height, dateSecs)` stores the floor before the
>   setting (height 0 is genesis, stored as 1) and gives the legacy wallet's other network the date
>   (`accounts_scan_date`), which that network's next start turns into its own height; a null date
>   ("I don't remember") is genesis. Until it is converted and scanned, that network refuses sends.
>   A rebuild with no stored floor scans from genesis. A first sync covers only the trees the loaded
>   wallet was opened with, and only when its scan really begins at or below their floor. A send also
>   needs every watched account covered and loaded. `rebuildForAccounts` answers `STARTED`,
>   `NOT_STARTED` or `SENDS_PENDING`. P4-2 handles all three, passes the date with the height, and
>   after `SENDS_PENDING` tells the user to restart the app: the retry runs only at a start.
> - **Bridge KAT:** `saved_tx_array_kat` gained `accounts_argument` and the seam
>   `BRIDGE_ACCOUNTS_ARG_UNFIXED`. Not named by P3-1; added so the argument has a red arm.
> - **Not in P3:** the comment at `kt-core:recovery/DerivationProfile.kt:36-39` (P4-6 decides it);
>   TX-QUEUE app PR 4 has not merged, so the line for its description is still owed there.

**Row invariant.** A restored wallet that says its phrase came from another wallet app counts,
spends and watches the coins on `m/44'/20'/0'` and `m/49'/20'/0'` as its own, with nothing sent
to a server. A wallet that does not say so is byte for byte the wallet it is today.

Path short forms are the design's: `core:`, `bridge:`, `host:`, `kt-core:`, `app:`;
`kt-core-test:` is `core/src/test/java/app/aroundtheblock/wallet/core/`, `app-test:` is
`app/src/test/java/app/aroundtheblock/wallet/`.

---

## 0. What is already true (checked, not assumed)

| Fact | Evidence |
|---|---|
| The engine work is already specified as task C15, with names fixed by ruling G44 | `docs/superpowers/plans/2026-11-17-multi-wallet-step2.md:1423-1472` |
| `watched_accounts` already has a store, a key and a spelling | `docs/superpowers/plans/2026-11-22-coinomi-digiid-steps2-3.md:119-150` |
| Neither is built: no `watchedAccounts`, `siteKeyRoot` or `BRWalletOpenWithAccounts` in the tree | grep, 2026-12-01 |
| BIP49 signs and verifies in the core, with a KAT and a mainnet run | `core:BRTransaction.c:1085-1160`, `:1266`; `host:bip49_sign_kat`; `docs/RESTORE-VERIFICATION.md:317-382` |
| Two comments still say it does not | `bridge:jni_derive.c:412-415`, `kt-core:bridge/NativeBridge.kt:907-909` |
| Every ownership test is "address in `allAddrs`"; nothing is keyed by tree | D 2.2 |
| Plain and DigiDollar change already go to BIP84; Receive cannot return another tree | `core:BRWallet.c:2029`, `:2258-2262`; `bridge:jni_wallet.c:578-581` |
| DigiAsset change goes to the source address | `core:BRAssetSend.c:443-444` |
| The collector's chain arrays are full at ten | `core:BRWallet.c:1454-1483` |
| The scan ledger does not record the address set | `core:BRCFScanLedger.h:436-484` |
| A full chain rebuild from a height exists and is shared with iOS | `kt-core:WalletManager.kt:926-946`, `core:BRChainRebuild.h` |
| TX-QUEUE core PRs 1 and 2 are in the pin; Cancel is not built | core `c8befcb`; no `BRPeerManagerCancelSend` in the core |
| The iOS port is not in this repository | no Swift source; `docs/ios-port/` only |
| A docs-only PR runs the whole CI; the only doc guard is the version check | `.github/workflows/ci.yml:5-6`, `scripts/check-doc-version.sh` |

## 1. PR split and order

No squash merges. "Gated" means the PR waits for Mark even when review and CI pass
(`docs/development-process.md:54-56`).

| # | PR | Repo | Gated | Queues it sits in |
|---|---|---|---|---|
| P0 | Freeze today's answers: `wallet_trees_frozen_kat` | android | no | host KAT |
| P1 | Account trees in the core | core | **yes** | `core:BRWallet.c` track, ahead of TX-QUEUE PR 3 |
| P2 | Pin P1; the KATs | android | **yes** | host KAT; pin |
| P3 | Bridge argument; the setting's store; the owed rule | android | **yes** | registry PR (rule 6); `WalletManager.kt` cluster |
| P4 | UI and the enable flow | android | **yes** | strings cluster; `AppNavigation.kt` cluster |
| P5 | Pre-publish scenario J; docs; iOS hand-off | android | no | none |

Order: **P0, P1, P2, P3, P4, P5.** P0 merges before P1 is opened for review, so the golden file
predates the change it guards. P1 merges and core `develop` CI is green before P2 is opened.
P3 does not open while another registry PR is open.

Work in a worktree cut from `origin/develop`, never in the main checkout. Push core to its
`develop`, not only to a feature branch (`scripts/check-submodule-pin.sh`).

**What is inert at each merge**

- After P0: nothing changed but a test.
- After P1: no caller of the new entry points exists in either app.
- After P2: the bridge still calls `BRWalletOpenWithKeys` only. The app cannot open an account
  tree.
- After P3: the app can, if a record holds `watched_accounts`. Nothing writes one outside
  tests. A release cut here ships the feature dark.
- After P4: reachable.

---

## 2. Tasks

Every task that adds behaviour starts with its failing test, and every gate is shown red on
the unfixed shape before it is shown green.

### Task P0-1: `wallet_trees_frozen_kat` [test-only]

**Files**
- Create `host:wallet_trees_frozen_kat/wallet_trees_frozen_kat_main.c`, `run.sh`,
  `golden.txt`.
- `.github/kat-shards/timings.txt`: no edit needed; a new suite is planned at 60 seconds.

**Cases**, for the four seeds of `host:derivation_profiles_kat` ("abandon … about" and
"legal winner … yellow", each with no passphrase and with "TREZOR"):
- `addr_list`: every address of `BRWalletCopyAllAddrs`, in order, after `BRWalletOpenFromSeed`
  with no transactions, and again after loading a fixed set of saved transactions that use
  addresses on each of the three trees.
- `filter_elements`: the bytes of `BRWalletGetFilterElements` for the same two states.
- `signed_bytes`: the raw bytes of four transactions signed by `BRWalletSignTransaction`: one
  P2WPKH input, one BIP84 P2PKH input, one legacy `m/0H` P2PKH input, one mixing the three.
  A P2TR case is included only if two runs give the same bytes; the KAT prints which.
- `selection`: the inputs and the change address `BRWalletCreateTransaction` picks from a fixed
  UTXO set.

- [ ] **Step 1.** Write the KAT with a generator mode that prints the golden file. Run it at
  pin `c8befcb`. Commit `golden.txt`.
- [ ] **Step 2.** Run twice more, one with the address sanitizer. Expected: identical.
- [ ] **Step 3.** Red arm, local to the KAT: a one-line change to the expected address order.
  Expected FAIL. This shows the comparison is real, before the core has a seam for it.
- [ ] **Step 4.** `./scripts/run-host-kats.sh wallet_trees_frozen_kat`, then open the PR.

### Task P1-1: the collector's bound [core]

**Files:** `core:BRWallet.c` (`_BRWalletCollectAddrsLocked`).

- [ ] Replace the literal 10 with `WALLET_CHAIN_SLOTS` (14) and add
  `_Static_assert` that the number of chains listed cannot exceed it. No other change. The
  wallet still lists ten.
- [ ] Seam: `ACCOUNT_COLLECT_TEN_SLOTS_UNFIXED` keeps the arrays at ten. It is exercised in
  P2 once the account chains exist.

### Task P1-2: derivation [core]

**Files:** `core:BRBIP32Sequence.h/.c`, `core:BRAddress.h/.c`, `core:BRKey.h/.c`,
`core:BRWalletOpen.h`.

```c
#define BIP44_PURPOSE 44
#define BIP49_PURPOSE 49
#define SEQUENCE_GAP_LIMIT_EXTERNAL_ACCOUNT 50
#define SEQUENCE_GAP_LIMIT_INTERNAL_ACCOUNT 30
void BRBIP32PrivKeyListAccount(BRKey keys[], size_t keysCount, const void *seed, size_t seedLen,
                               uint32_t purpose, uint32_t chain, const uint32_t indexes[]);
size_t BRKeyP2SHSegwitAddress(BRKey *key, char *addr, size_t addrLen);   // follows BRNetworkIsTestnet()
int  BRWalletAccountKeysFromSeed(const void *seed, size_t seedLen, uint32_t accounts,
                                 BRMasterPubKey *bip44, BRMasterPubKey *bip49);
```

- [ ] `BRWalletAccountKeysFromSeed` uses `BRBIP32MasterPubKeyPath` with "Bitcoin seed"
  (`core:BRBIP32Sequence.h:129`). It zeroes its intermediates. It returns 0 for an unknown bit.
- [ ] `BRBIP32PrivKeyListAccount` is a new function. `BRBIP32PrivKeyListBIP84`, `…BIP86` and
  `BRBIP32PrivKeyList` are not edited.
- [ ] `core:BRRecoveryDerive.h`'s encoder is left as it is (always version 63); the KAT holds
  the two encoders equal on mainnet.
- [ ] Seams: `ACCOUNT_KEYS_DIGIBYTE_ROOT_UNFIXED` (the account key under "DigiByte seed"),
  `ACCOUNT_P2SH_MAINNET_ONLY_UNFIXED` (version 63 on testnet).

### Task P1-3: the trees [core]

**Files:** `core:BRWallet.h/.c`, `core:BRWalletOpen.h`, `core:BRPeerManager.c`.

- [ ] Struct fields, `array_new`, `array_free` (D 3.2).
- [ ] `BRWalletSetAccountKeys`: stores the keys and bits, pre-generates the windows, re-runs
  the balance under the lock. Idempotent for the same bits; refuses to clear a bit.
- [ ] `BRWalletUnusedAddrs` types 3 and 4. The assert at `core:BRWallet.c:958` widens. A type
  whose bit is off returns 0. The "was the chain moved" test (`:1031-1033`) and the full
  rebuild of `allAddrs` (`:1052-1095`) list the four arrays.
- [ ] `_BRWalletCollectAddrsLocked` lists them after Taproot, only when their bit is on.
- [ ] Register-time extension (`:2755-2771`) and `_BRWalletResolveWatchedToDerived`
  (`:1643-1647`) cover the installed types, with the account gap constants.
- [ ] `_BRPeerManagerPregenAddrWindow` (`core:BRPeerManager.c:1236-1244`) adds types 3 and 4.
- [ ] `BRWalletOpenWithAccounts`, `BRWalletAccounts`, `BRWalletAccountsBalance`.
  `BRWalletOpenWithKeys` and `BR_WALLET_OPEN_TREES` are not edited.
- [ ] Seams: `ACCOUNT_CHAINS_NOT_IN_ALLADDRS_UNFIXED`, `ACCOUNT_KEYS_NO_ADDRGEN_BUMP_UNFIXED`,
  `ACCOUNT_WINDOW_NOT_EXTENDED_UNFIXED`, `ACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED`.

### Task P1-4: the signer [core]

**Files:** `core:BRWallet.c` (`BRWalletSignTransaction`).

- [ ] Four index arrays and counts, filled inside the lock only when the bit is on. Four calls
  to `BRBIP32PrivKeyListAccount` appended after the Taproot keys. The existing six derivations
  keep their order, so the key list of an accounts-off wallet is the same list.
- [ ] `BRWalletGetAddressPrivateKey` (`core:BRWallet.c:2310-2349`) is not extended. It has no
  account case and none is added.
- [ ] Seam: `ACCOUNT_SIGN_KEYS_MISSING_UNFIXED`.

**Landing P1.** One PR, tasks in the order above, each its own commit. Before opening:
the full KAT sweep against a local pin, the Linux strict compile, and
`./scripts/run-host-kats.sh wallet_trees_frozen_kat` unedited. The PR text states that it lands
ahead of TX-QUEUE PR 3 and why (D 12).

### Task P2-1: pin and KATs [gated]

**Files**
- The submodule pin.
- Create `host:account_trees_kat/` (`account_trees_kat_main.c`, `run.sh`,
  `account_model.py`).
- Extend `host:wallet_open_kat`, `filter_elements_kat`, `addr_set_distinct_kat`,
  `legacy_gap_uaf_kat`, `cf_gap_rescan_kat`, `watched_addr_kat`, `bip49_sign_kat`,
  `unconfirmed_spend_sig_kat`.
- `.github/kat-shards/timings.txt` after the first green run.

**`account_trees_kat` cases** (D 11.1 has the meaning of each)

| Case | Red under |
|---|---|
| `addresses_match_independent_vectors` (4 seeds, 50 + 30 per account) | `ACCOUNT_KEYS_DIGIBYTE_ROOT_UNFIXED` |
| `addresses_match_python_model` (first receive and change of each account) | the same |
| `testnet_p2sh_form_matches_output_address` | `ACCOUNT_P2SH_MAINNET_ONLY_UNFIXED` |
| `coin_on_44_credited_selected_signed_verified` | `ACCOUNT_SIGN_KEYS_MISSING_UNFIXED` |
| `coin_on_49_credited_selected_signed_verified` | the same |
| `mixed_tree_transaction_signs_in_one_call` (P2WPKH + P2PKH + P2SH-P2WPKH + P2TR) | the same |
| `chain_grown_past_first_allocation_still_credited` | `ACCOUNT_CHAINS_NOT_IN_ALLADDRS_UNFIXED` |
| `collector_lists_fourteen_chains` (address sanitizer) | `ACCOUNT_COLLECT_TEN_SLOTS_UNFIXED` |
| `append_bumps_addr_gen` | `ACCOUNT_KEYS_NO_ADDRGEN_BUMP_UNFIXED` |
| `payment_60_past_window_is_seen` | `ACCOUNT_WINDOW_NOT_EXTENDED_UNFIXED` |
| `change_is_bip84_internal`, `receive_is_never_an_account_address` | guard cases: green in every arm |
| `dd_send_with_p2pkh_fee_coin_meets_relay_fee` | guard |
| `accounts_off_equals_open_with_keys` | `ACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED` |
| `saved_account_txs_credited_at_open` | `ACCOUNT_CHAINS_NOT_IN_ALLADDRS_UNFIXED` |
| `one_bit_only` (44 on, 49 off, and the reverse) | guard |
| `gates_see_account_spend` (a send of an account coin closes G1, G2 and G3 like any send) | guard |
| `asset_on_account_address_held_once` | guard |

`run.sh` follows `host:wallet_open_kat/run.sh`: it checks each seam occurs exactly once in the
core, builds green and each red arm with the address sanitizer, and requires every red case to
fail and every guard case to pass in each arm.

- [ ] **Step 1.** Write the cases against the P1 branch. Run each arm. Expected: the table.
- [ ] **Step 2.** `wallet_trees_frozen_kat` green with `golden.txt` unedited. A diff to
  `golden.txt` in this PR is a stop.
- [ ] **Step 3.** `account_model.py`: standard library only, no code shared with the core.
  Its two addresses per account for "abandon … about" are committed as literals in the KAT.
- [ ] **Step 4.** The whole sweep, `./scripts/run-host-kats.sh`, and
  `./scripts/check-submodule-pin.sh`. Open the PR.

### Task P3-1: the bridge [gated · registry PR]

**Files**
- `bridge:jni_wallet.c`: `recoverWalletFromBytes` and `restoreWalletFromBytes` gain
  `jint accounts`. With 0 the code path is the one at `:423-441`, unedited. With bits set it
  derives the account keys from the seed already on the stack, calls
  `BRWalletOpenWithAccounts`, and zeroes them. An unknown bit refuses the open.
  `createWalletFromBytes` is not changed.
- `bridge:jni_wallet.c`: `walletAccounts()` and `accountsBalance()` natives (read-only).
- `kt-core:bridge/NativeBridge.kt` and its `native/src/androidTest` copy;
  `bridge:jni_registry_gen.h` by `python3 scripts/gen-jni-registry.py`.
- `bridge:jni_derive.c:412-415`, `kt-core:bridge/NativeBridge.kt:907-909`,
  `kt-core:recovery/DerivationProfile.kt:36-39`: the stale comments. The third only if the
  check of P4-6 confirms it is stale.
- Re-anchor the host suites that compile `jni_wallet.c`.

- [ ] Follow `docs/development-process.md` rule 6: regenerate, push, wait for its CI, one
  registry PR at a time.

### Task P3-2: the setting's store [gated]

**Files**
- Create `kt-core:wallets/WatchedAccounts.kt`: `enum WatchedAccount { COINOMI_BIP44,
  COINOMI_BIP49 }` with its stored name and its bit; `sealed` read result
  `Known(set) | Unreadable`; `read(prefs)`, `add(prefs, set): Boolean` (one checked
  `commit()`, put back on a refused write). It takes the prefs as an argument and never reads
  `ActiveWallet`.
- `kt-core:WalletManager.kt`: `storeSeedRecord` keeps the key on a rewrite of the same wallet
  and writes the given set on a new record; `recoverWallet` and `storeRecordOnly` take the
  set; `createWallet` passes none; the restore natives are passed the bits;
  `watchedAccounts()`, `addWatchedAccounts(set)` (refused unless `wasRestored()`).
- `kt-core:wallets/WalletProvisioner.kt`: `add(…)` passes the set through.
- If Coinomi task A1 has merged, `WatchedAccount` and the record edit already exist: this task
  then only adds the bit mapping and the reader in `WalletManager`. If it has not, A1 later
  reuses this file. Either way there is one enum and one key.

**Tests first**
- `kt-core-test:wallets/WatchedAccountsStoreTest.kt`: absent reads empty; round trip on the
  legacy name and an `_<id>` name; add never removes; a present but unknown value reads
  `Unreadable`; a refused commit changes nothing in the process's view.
- `kt-core-test:SeedRecordWatchedAccountsTest.kt`: a restore with the choice writes record and
  set in one commit, and a failed commit leaves neither; `migrateLegacyNulPassphrase` and the
  seed-key migration keep the key; a create over a file holding a stale key writes none;
  `addWatchedAccounts` on a created record is refused.
- Extend `wallets/UpgradeFrom414Test.kt`, `WalletWipeEveryWalletTest.kt`,
  `wallets/WalletRemovalTest.kt`, `WipeLeavesNoWalletNamesTest.kt`,
  `wallets/WalletProvisionerTest.kt` (D 11.2).
- `kt-core-test:bridge/AccountBitsTest.kt`: names to bits 1 and 2, empty to 0, `Unreadable`
  to 0 with the "could not be read" state set.

### Task P3-3: the owed rule [gated]

**Files**
- Create `kt-core:sync/AccountScanPolicy.kt`: `owed(hasStoredSyncState, watched, covered)`,
  `sendAllowed(owed)` (false while owed), `historyComplete(owed, …)` (never true while owed),
  and `coveredAfter(event, watched)` for the three events of D 8.2.
- `kt-core:sync/HistoryRebuildOnUpgrade.kt`: the key `accounts_covered` in its existing
  per-wallet, per-network prefs, read and written through its existing accessors. The clears
  of a rebuild keep it; the step after the clears writes it.
- `kt-core:WalletManager.kt`: `rebuildForAccounts(height)`, which is
  `rebuildFromChainRescanFrom(height)` (`:926-946`) followed by the covered write on true.
  No new step is added to the rebuild sequence itself; if `core:BRChainRebuild.h` must name
  the write as a step to keep iOS in line, that is a core comment change and rides P1.
- `app:service/SyncService.kt`: at a network's first sync from birth with nothing stored,
  write covered. Read-only use of owed for the notice.
- The key `accounts_scan_floor` beside `accounts_covered` (D 8.2), written by the enable flow
  before the setting.
- **The send refusal (D 8.2).** Step 1 of this task lists every spend-class entry (DGB,
  DigiDollar and asset sends, sweep, recovery moves, the node-pairing and Digi-ID paths are
  not sends and are not refused) and the one Kotlin function they share before the PIN prompt.
  `AccountScanPolicy.sendAllowed` is asked there. The refusal shows `send_wait_accounts_scan`.
- **The retry at start.** The start-up rebuild runner
  (`kt-core:sync/HistoryRebuildOnUpgrade.kt`) treats "owed and a floor stored" as an armed
  rerun: lower the floor, clear, write covered, before anything loads the cache.
- **TX-QUEUE.** This PR does not wait for TX-QUEUE app PR 4. If PR 4 has merged, the place it
  calls `BRWalletSetHistoryComplete` asks `historyComplete(owed, …)` in this PR. If it has
  not, PR 4's description gains the line "an owed account scan is history not complete
  (`AccountScanPolicy`)", and its test covers it. Nothing changes in the core.

**Tests first**
- `kt-core-test:sync/AccountScanPolicyTest.kt`: every row: nothing watched; watched and
  covered; watched, not covered, no stored state (not owed: the first sync covers it);
  watched, not covered, stored state (owed); one account covered and two watched (owed).
  `sendAllowed` is false exactly when owed.
- `kt-core-test:sync/AccountScanSendRefusalTest.kt`: with the setting written and no rebuild
  (the state a `false` return or a killed process leaves), each spend-class entry is refused
  before any PIN prompt, builds nothing and reserves nothing; after `rebuildForAccounts`
  returns true the refusal is the ordinary not-synced one. Red arm: the policy returning true
  while owed lets a send through. A source gate asserts each listed entry calls the policy.
- `kt-core-test:sync/AccountScanRetryAtStartTest.kt`: owed with a floor at start runs the
  rebuild once, before the cache is loaded; owed with no floor (should not happen) is refused
  for sends and offered in Settings, never scanned from a guessed height; a second start after
  a successful run does nothing.
- `kt-core-test:sync/HistoryRebuildAccountsCoveredTest.kt`: a rebuild that returns false
  writes nothing; one that returns true writes the set; the manual rebuild from the Reconcile
  screen with accounts on also writes it; the wipe leaves no trace.

**Landing P3.** P3-1 is its own PR (registry). P3-2 and P3-3 are one PR after it. Before each:
`./gradlew :core:testMainnetDebugUnitTest :app:testMainnetPlayDebugUnitTest
:app:testMainnetSideloadDebugUnitTest --continue`, full, not focused.

### Task P4-1: the restore choice [gated · strings cluster]

**Files**
- `app:ui/onboarding/RecoveryDateScreen.kt`: the checkbox row above the Continue button, in
  both modes.
- `app:ui/onboarding/OnboardingViewModel.kt`: holds the answer; clears it when the phrase
  changes and in `wipeMnemonicFromMemory`; `recoverWallet` (`:441-475`) and `commitAdd`
  (`:547`) pass the set.
- If Coinomi U1 (`PhraseSourceScreen`) has merged: no checkbox; the answers "Coinomi" and
  "Another wallet" give the set, per Q2. The Coinomi design's table row is amended in the same
  PR.
- **2026-12-19:** P4a merged first, with the checkbox. Coinomi U1 (draft PR, branch
  `feat/coinomi-u1-restore-question`) removes it again: the answers give the set, and
  `restore_other_app_title` / `restore_other_app_body` become U1's `restore_source_watch_note`.

**Tests first:** `app-test:ui/onboarding/OnboardingWatchedAccountsTest.kt`: first run and ADD
mode, choice on and off, give the record the expected set; a changed phrase clears the answer.

### Task P4-2: the enable flow [gated]

**Files**
- Create `app:ui/settings/WatchAccountsScreen.kt` and `WatchAccountsViewModel.kt`; route
  `watch_accounts` in `app:ui/navigation/AppNavigation.kt`.
- Reuses `recoveryDateOptions` (`app:ui/onboarding/RecoveryDateScreen.kt:362`) and the spend
  gate's PIN or biometric prompt.
- The order of D 7.2, each step checked: date; PIN; `addWatchedAccounts` commit;
  `rebuildForAccounts(h)`; on true, the restart the Reconcile screen performs
  (`app:ui/settings/ReconcileScreen.kt:355-363`); on false, the "did not start" state.
- The native work runs off the main thread, in a detached worker, as the Reconcile screen's
  does. `withTimeout` is not used to bound it.

**Tests first:** `app-test:ui/settings/WatchAccountsFlowTest.kt`: the commit failing stops
before the rebuild and shows `watch_accounts_not_started`; the floor is written before the
setting; the rebuild returning false leaves the setting written and the scan owed, shows
`watch_accounts_on_scan_pending` and never the "nothing was changed" text;
a created wallet cannot reach the route; the floor passed is the lower of the chosen date's
floor and the wallet's birth.

### Task P4-3: Settings rows [gated · strings cluster]

**Files:** `app:ui/settings/SettingsScreen.kt`, `SettingsViewModel.kt`. The three states of
D 9.2. Hidden for a created wallet. "Scan again" runs `rebuildForAccounts` with the same date
flow.

### Task P4-4: Recover funds overlay [gated]

**Files:** `kt-core:recovery/RecoveryScanService.kt` (a result filter that takes "the outpoints
the wallet holds" as an argument), `app:ui/recovery/RecoverFundsViewModel.kt`,
`RecoverFundsScreen.kt`.

**Tests first:** `kt-core-test:recovery/RecoveryScanAccountsOverlayTest.kt`: accounts on, a
BIP44 hit the wallet holds is removed and one it does not hold stays; accounts off, the result
is today's; a foreign phrase is never filtered; BIP44 wrong-coin is never filtered.
`app-test:ui/recovery/RecoverFundsAccountsOfferTest.kt`: the "Count these in this wallet" offer
shows only for a restored wallet's own phrase with accounts off and a hit on one of the two
profiles.

### Task P4-5: the home card [gated · strings cluster]

**Files:** `app:ui/wallet/WalletScreen.kt` (`RestoreNudgeBanner`, `:1032`),
`WalletViewModel.kt`. Two buttons when accounts are off, one when on. `RestoreNudge.of`
(`app:ui/wallet/RestoreNudge.kt:28-43`) is not changed. The owed notice of D 8.2 is a second,
separate banner.

**Tests first:** extend `app-test:ui/wallet/RestoreNudgeTest.kt`.

### Task P4-6: reconcile with `S…` addresses [gated]

- [ ] Before any code: one manual POST of a known public `S…` address to the reconcile
  endpoint. Record the answer in the PR.
- [ ] If it is accepted: correct the comment at `kt-core:recovery/DerivationProfile.kt:36-39`
  and add a contract test with a recorded response.
- [ ] If it is refused: `ChainReconciliationService` (`:146`, `:383`) sends `S…` addresses in
  their own batch and reports them as "not checked" rather than failing the run. Owner told
  before the PR opens.

### Task P4-7: strings

`app/src/main/res/values*/strings_wallet.xml`, all 13. English:

| Key | English |
|---|---|
| `restore_other_app_title` | `This phrase came from another wallet app` |
| `restore_other_app_body` | `Coinomi, Ledger, Trezor, Securus and others keep coins on older address types. Turn this on and this wallet also counts and spends them. Nothing is sent to any server. Stop using the phrase in the other app.` |
| `set_watch_accounts` | `Also look for coins from another wallet app` |
| `set_watch_accounts_sub` | `For a phrase first used in Coinomi, Ledger, Trezor or Securus` |
| `set_watch_accounts_on` | `Counting coins from another wallet app` |
| `set_watch_accounts_on_sub` | `%1$s still on older addresses. They move to this wallet as you spend.` |
| `set_watch_accounts_owed` | `The search for older coins has not run on this network` |
| `set_watch_accounts_unreadable` | `This setting could not be read. Your coins are safe. Restart the app, or restore from your phrase.` |
| `watch_accounts_title` | `Look for coins from another wallet app` |
| `watch_accounts_when` | `When was this phrase first used?` |
| `watch_accounts_cost` | `The wallet checks every block since then on this phone. This can take hours. You cannot send until it finishes. Nothing is sent to any server.` |
| `watch_accounts_cannot_undo` | `This cannot be turned off later.` |
| `watch_accounts_start` | `Start` |
| `watch_accounts_not_started` | `The search did not start. Nothing was changed. Try again.` (only when the setting's own write failed) |
| `watch_accounts_on_scan_pending` | `Older address types are now on for this wallet, but the search has not run yet. You cannot send until it has. The app will try again the next time it starts, or tap Scan again.` |
| `send_wait_accounts_scan` | `Your wallet is rebuilding its history. You can send when it has finished.` |
| `watch_accounts_scan_again` | `Scan again` |
| `watch_accounts_running` | `Looking for coins from another wallet app` |
| `restore_nudge_look_here` | `Look in this wallet` |
| `recover_count_here` | `Count these in this wallet` |
| `recover_count_here_sub` | `No sweep and no fee. The coins stay where they are and this wallet spends them.` |
| `recover_beyond_window` | `Found further out than this wallet looks` |

Gates: `LocaleResourceParityTest`; `OnboardingHardcodedStringTest.COVERED` gains
`ui/settings/WatchAccountsScreen.kt` and `ui/settings/SettingsScreen.kt` if it is not listed.

**Landing P4.** Suggested as two PRs for review: **P4a** (P4-1, P4-2, P4-3, P4-7) and **P4b**
(P4-4, P4-5, P4-6). Device runs N1 to N9 (D 11.5) and the funded upgrade test (D 11.4) are
done on the P4 build and reported in the PR before the owner is asked to merge. Test sends are
on the Note 8 mule, within the budget; the Ultra gets a release-signed build only.

### Task P5-1: pre-publish scenario J [test-only]

**Files:** `scripts/pre-publish-test.sh` (header and dispatch),
`scripts/test-helpers/test-scenarios.sh`, `self-test.sh`, `self-test-dumps/`.

- Restore the public test phrase with the choice on. PASS needs: the Settings row
  "Counting coins from another wallet app" present, and the Receive screen's address starting
  `dgb1`.
- `--self-test`: canned screens where the row is absent, and where Receive shows a `D…`
  address, must each say FAIL.
- `PREPUB_SABOTAGE=J`: restore with the choice off; J must FAIL.
- Run on API 28, 33, 34, 35 with `--self-test` after the change.

### Task P5-2: docs

- `CLAUDE.md`: the seed record's `watched_accounts` key; `accounts_covered` under
  `dgb_history_rebuild`; one paragraph under Key Architecture Decisions naming the invariant
  and pointing at the design. No restating of it.
- `docs/RESTORE-VERIFICATION.md`: runs N1 to N9 with txids.
- `docs/superpowers/plans/2026-11-17-multi-wallet-step2.md` C15 and
  `docs/superpowers/specs/2026-11-17-coinomi-digiid-design.md` "Funds on Coinomi's paths":
  the pointer notes this design PR adds are replaced by "built in 4.1.6" with what remains
  (B9, U3, the back-scan bands).
- `ROADMAP.md`: the item moves to shipped.
- `docs/ios-port/native-foreign-families-handoff.md` (D 10): what iOS takes for free, what it
  must build to adopt, and the parity warning.

---

## 3. Queue and conflict notes

- **`core:BRWallet.c`.** P1 goes in before TX-QUEUE PR 3 (D 12). If PR 3 is already open when
  P1 is ready, PR 3 rebases; its `cancel_send_kat` gains a P2PKH and a P2SH-P2WPKH input case
  in that rebase. (State 2026-12-02: P1 went in first as core #107. Cancel merged after it as
  core #109 on 2026-12-02.)
- **Registry.** P3-1, Coinomi A2 and A3, and TX-QUEUE app PR 4 each change the JNI table. One
  at a time, each regenerated after the one before it merges.
- **`WalletManager.kt` and the seed record.** P3-2 and Coinomi A1 edit `storeSeedRecord`. The
  second to land rebases on the first and keeps one writer rule: a rewrite of the same wallet
  keeps every key it does not own.
- **Strings.** P4 and any other open strings PR touch the same 13 files. Merge the base into
  the branch before the final CI run.
- **Open PRs do not get CI fixes by themselves.** If a KAT script changes on `develop` while
  P2 is open, merge `develop` into P2.

## 4. Release gate for 4.1.6

All of: P0 to P5 merged; the pin of core #108 merged; the whole KAT sweep in one go; pre-publish `Overall: PASS` with J;
the funded upgrade test of D 11.4; runs N1 to N9 recorded; the reconcile check of P4-6
recorded; `scripts/check-submodule-pin.sh` green on the release pin.

## 5. Not decided here

- (Decided since: the owner answered Q1 to Q6 on 2026-12-01, see the top of this file. And
  TX-QUEUE, Cancel included, is in the 4.1.6 scope: owner, 2026-12-02.)
- iOS adoption. Not planned here; the hand-off note is the whole of this plan's iOS work.
