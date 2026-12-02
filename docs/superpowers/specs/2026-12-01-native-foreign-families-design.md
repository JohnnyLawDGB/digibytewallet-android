# NATIVE-FOREIGN-FAMILIES: BIP44 and BIP49 coins as native trees of a restored wallet (4.1.6 design)

> **Status 2026-12-02: PARTLY BUILT. Nothing a user can do turns the account trees on yet.**
> Written as a design on 2026-12-01 at `origin/develop` `b72c93d1b`, core pin `c8befcb`; line
> cites are from those trees. The plan is
> `docs/superpowers/plans/2026-12-01-native-foreign-families-plan.md`. Where this work sits in
> the release: `docs/superpowers/plans/2026-12-02-4.1.6-completion-roadmap.md`.
>
> **Merged.** PR 0: `wallet_trees_frozen_kat` with `golden.txt`, generated at core `c8befcb`
> (android #323, 2026-12-01). PR 1: account trees in the core (core #107, `98040bc7c`,
> 2026-12-01). PR 2: the pin to `98040bc7c`, `account_trees_kat` and the extended suites
> (android #324, 2026-12-02). A follow-up this design did not have: the account chains'
> look-ahead cushion (core #108, `98551148b`, 2026-12-02); see the note in section 4.1.
>
> **Not merged.** The android pin of core #108 (prepared on branch
> `feat/account-lookahead-kats`). PR 3 (bridge argument, the `watched_accounts` setting, the
> owed-scan send refusal): no pull request on 2026-12-02. PR 4 (screens, strings in 13
> languages, the enable flow) and PR 5 (pre-publish scenario J, documents, device runs N1 to
> N9): not started. 4.1.6 is held until all of it is merged (owner, 2026-12-01).
>
> **As built, where this text and the code differ, the code is right:** the windows (sections
> 4.1 and 4.2), the suites that were extended (section 11.1: #324 extended `cf_gap_rescan_kat`,
> `watched_addr_kat` and `unconfirmed_spend_sig_kat`, and put the other planned cases in the new
> `account_trees_kat`), and the order against Cancel (section 12).
>
> **This is not a new idea in this repo.** It is the engine half of "Coinomi step 4", already
> approved on 2026-11-17 (`docs/superpowers/specs/2026-11-17-coinomi-digiid-design.md:71-72`,
> `:256-292`) and already written as task C15 of multi-wallet step 2
> (`docs/superpowers/plans/2026-11-17-multi-wallet-step2.md:1423-1472`). Both said it lands
> "with multi-wallet step 2". The owner's decision for 4.1.6 moves it ahead of step 2. This
> document is what changes when it is built alone, on today's one-wallet engine. Where C15 or
> ruling G44 already fixed a name, this design uses that name.

Path short forms: `core:` is `native/src/main/jni/digibytewallet-core/`, `bridge:` is
`native/src/main/jni/bridge/`, `host:` is `native/src/test/host/`, `kt-core:` is
`core/src/main/java/app/aroundtheblock/wallet/core/`, `app:` is
`app/src/main/java/app/aroundtheblock/wallet/`.

## 0. The short version

- **Family.** The owner's word for one other-wallet key tree. Two are in scope: BIP44
  `m/44'/20'/0'` (P2PKH, `D…` addresses) and BIP49 `m/49'/20'/0'` (P2SH-P2WPKH, `S…`
  addresses). In code a family is an **account tree** (the name C15 and G44 fixed), and the
  per-wallet setting is `watched_accounts`.
- A restored wallet that has the setting opens with five trees instead of three. The two new
  trees are derived chains of the core wallet with their signing keys, so their coins are
  credited, selected, signed and watched by compact filters like any other.
- The setting is off unless the user turns it on: at restore ("This phrase came from another
  wallet app") or later in Settings. A created wallet can never have it.
- With the setting off the wallet derives, watches and signs exactly as 4.1.5 does. A frozen
  golden KAT, committed before the core changes, proves it.
- Change still goes to the wallet's own BIP84 chain and Receive still hands out only HoldFast
  addresses. Both already hold in the code and need no change (section 5).
- Turning it on for a wallet that has already synced runs the existing full chain rebuild from
  a date the user picks. There is no new recovery path.
- The setting is add-only. There is no "off" (section 7.3).
- Six PRs (the plan splits two for review): one test-only freeze, one core PR, then four Android PRs. The core PR lands before
  TX-QUEUE's Cancel PR (section 12).

## 1. Decisions this design is built to

The owner's five, not reopened here:

1. Only for wallets made by a restore, chosen at restore time, plus a Settings control for
   wallets already restored. Never for a wallet created in HoldFast.
2. Change goes to the wallet's own BIP84 address. Receive hands out HoldFast addresses only.
3. Recover funds (the sweep) stays for families still not tracked.
4. DigiAssets on those addresses come under the existing accounting rule and the existing
   transfer-rule gate. Neither is loosened.
5. Every code PR is on the spend path and waits for the owner's merge. Core first, core
   `develop` CI green, then the pin (`docs/development-process.md:22-23`).

## 2. What the code says today

### 2.1 The wallet recipe

- One recipe, shared with iOS: `BRWalletMasterKeysFromSeed` derives three master public keys
  (BIP84, legacy `m/0H` "DigiByte seed", BIP86) and `BRWalletOpenWithKeys` opens the wallet
  over them (`core:BRWalletOpen.h:60-99`). The tree set is the constant
  `BR_WALLET_OPEN_TREES` = `0x7` (`core:BRWalletOpen.h:48-51`).
- The bridge derives the keys from the seed at every open and stores none of them:
  create at `bridge:jni_wallet.c:297` and `:312`, restore and unlock at `:423` and `:439-441`.
- The struct holds one array of addresses per chain: BIP84 P2PKH and P2WPKH
  (`core:BRWallet.c:79-80`), four legacy arrays (`:89-92`), two Taproot arrays (`:96-97`).
- `BRWalletUnusedAddrs(wallet, addrs, gapLimit, internal, scriptType)` accepts script types
  0, 1 and 2 only (`core:BRWallet.c:949-958`). Types 0 and 1 are two encodings of the **same**
  BIP84 key (`:993`); type 2 is the BIP86 key.
- Gap limits: `SEQUENCE_GAP_LIMIT_EXTERNAL` 10 and `_INTERNAL` 5 are what the code uses for
  BIP84 and Taproot, plus 100 of look-ahead at open (`core:BRBIP32Sequence.h:56-57`,
  `core:BRWallet.c:721-724`, `:866-867`). The `_BIP84` constants 20 and 10
  (`core:BRBIP32Sequence.h:48-49`) have no reader in `BRWallet.c`.
- The legacy `m/0H` tree is a **fixed** window of 150 receive and 50 change addresses
  (`core:BRBIP32Sequence.h:53-54`, `core:BRWallet.c:793-804`). Nothing ever extends it: the
  register-time extension covers script types 0, 1 and 2 only (`core:BRWallet.c:2755-2771`).
  The new trees must not copy that.

### 2.2 "Credit iff derived", and everything that follows from it

Every ownership question in the core is one test: is the output's address in `allAddrs`, the
set of derived addresses.

| Question | Where | Keyed by |
|---|---|---|
| Is this transaction the wallet's | `core:BRWallet.c:246-265` | output address in `allAddrs` |
| Balance and the UTXO list | `core:BRWallet.c:525` | output address in `allAddrs` |
| Amount received, amount sent | `core:BRWallet.c:3569-3600` | output address in `allAddrs` |
| "Own unconfirmed" walk, 24 generations | `core:BRWallet.c:1769-1816`, `core:BRWallet.h:322` | outpoint, then address in `allAddrs` |
| Was a spend of a wallet coin signed | `core:BRWallet.c:2491-2500` | outpoint, then address in `allAddrs` |
| TX-QUEUE gates G1, G2, G3 | `core:BRWallet.c:3332-3342`, `:3428-3491` | transaction; "wallet coin" by address in `allAddrs` |
| Coin reservation | `core:BRCoinReservation.h:13-22` | outpoint |
| Asset holding and overrides | `core:BRWallet.c:305-313`, `:4018-4026` | outpoint |
| One-family hold | `core:BRWallet.c:340-348` | transaction and output index |

**Nothing is keyed by tree.** Once a family's addresses are in `allAddrs`, every row above
covers its coins with no further change. That is why the watched-address route cannot do this
job (`core:BRWallet.c:1618-1633`, and the disposition banner of
`docs/specs/restore-flow-asset-aware.md`): a watched address matches filters but is never
credited, because the signer could not find its key.

### 2.3 Signing

- `BRWalletSignTransaction` finds each input's address in a chain array, collects the chain
  index, and derives one key list per tree: BIP84, legacy, BIP86 (`core:BRWallet.c:2355-2470`).
  An input on any other tree gets no key.
- The batch derivers are fixed per tree: `BRBIP32PrivKeyListBIP84`, `BRBIP32PrivKeyListBIP86`,
  `BRBIP32PrivKeyList` (`core:BRBIP32Sequence.h:90-110`). There is no list deriver for
  `m/44'` or `m/49'`. The single-key `BRBIP32PrivKeyArrayPath` exists
  (`core:BRBIP32Sequence.h:135`).
- **BIP49 signing works today.** `BRTransactionSign` has the P2SH-P2WPKH branch: it matches
  `hash160(redeemScript)`, signs BIP143, writes the witness and a scriptSig that is one push of
  the redeem script (`core:BRTransaction.c:1085-1160`). `BRTransactionVerifyInput` checks the
  same form (`core:BRTransaction.c:1266`, `:1313`). `host:bip49_sign_kat` verifies the
  signature against an independent sighash, and Run H of `docs/RESTORE-VERIFICATION.md:317-382`
  is a mainnet spend. Recover funds sweeps BIP49 today
  (`kt-core:recovery/LegacySweepService.kt:169`).
- **The brief's doubt is settled: the comment is stale.** `bridge:jni_derive.c:412-415` says
  BIP49 is "NOT yet supported end-to-end". So does `kt-core:bridge/NativeBridge.kt:907-909`.
  Both predate core commit `f13a668`. The plan corrects them.
- Coin selection already knows all four templates and their sizes: signable scripts at
  `core:BRWallet.c:1718-1730`, input sizes P2WPKH 68, P2TR 58, P2SH-P2WPKH 91, P2PKH 148 at
  `:1734-1740`.

### 2.4 Change and Receive

- Plain sends: change is `BRWalletUnusedAddrs(wallet, &addr, 1, 1, 1)`, the BIP84 internal
  chain (`core:BRWallet.c:2029`).
- DigiDollar sends: DigiDollar change to the Taproot internal chain, DGB change to the BIP84
  internal chain (`core:BRWallet.c:2258-2262`).
- Receive: the bridge maps its format argument to script type 0, 1 or 2 and nothing else
  (`bridge:jni_wallet.c:578-581`).

Decision 2 therefore holds for plain and DigiDollar sends with no code change. **It does not
hold for DigiAsset sends**: see section 6.3.

### 2.5 The watch set and its bound

- Filter elements are built from one locked snapshot of every derived address,
  `BRWalletCopyAllAddrs`, each turned into a script by `BRAddressScriptPubKey`
  (`core:BRWalletFilterElements.c:65-135`). An address that cannot be encoded is counted, not
  dropped silently (`:94-101`). `BRAddressScriptPubKey` writes the 23-byte P2SH script for an
  `S…` address (`core:BRAddress.c:390-428`).
- There is no cap on the element count. The buffers are sized exactly. The heap overflow in
  this area's history was the old two-call size-then-fill form
  (`core:BRWalletFilterElements.c:76-78`); the snapshot replaced it.
- **The one fixed bound is in the collector.** `_BRWalletCollectAddrsLocked` lists chains in
  `BRAddress *chains[10]; size_t counts[10];` and all ten slots are in use: four BIP84, four
  legacy, two Taproot (`core:BRWallet.c:1454-1483`). Four more chains write past both arrays.
  This is the first thing the core PR changes, with a compile-time check.
- The element cache is keyed by `(addrGen, count, network)` through `BRWalletAddrSetKey`
  (`core:BRPeerManager.c:6920-6956`). Every chain append must bump `addrGen`
  (`core:BRWallet.c:757`, `:1017`).
- When a chain grows during a sync, the scan ledger is rewound so the heights already matched
  against the smaller set are matched again (`core:BRPeerManager.c:10712-10739`,
  `host:cf_gap_rescan_kat`). The trigger is a change in the address count around a
  transaction's registration (`core:BRPeerManager.c:2734-2735`, `:2829-2836`), so it covers any
  chain. It first restores the look-ahead through `_BRPeerManagerPregenAddrWindow`, which
  lists script types 0, 1 and 2 only (`core:BRPeerManager.c:1236-1244`).
- The scan ledger records heights, not the address set they were scanned with
  (`core:BRCFScanLedger.h:436-484`). **An address set that grows by any other route, such as a
  new tree, is never matched against heights already scanned.** Section 7 is built on this.

### 2.6 The recovery scan

- Profiles: `kt-core:recovery/DerivationProfile.kt:79-145`, mirrored by
  `core:BRDerivationProfiles.h:91-139`. BIP44 DGB (`:109-116`) and BIP49 DGB (`:125-132`) are
  `isNative = false`. BIP44 wrong-coin `m/44'/0'/0'` (`:117-124`) is a separate profile and is
  out of scope here (decision 3).
- The scan sends derived addresses to `api.digiscope.me/api/wallet/reconcile`, or to the
  user's own node when one is set (`kt-core:reconcile/DgbNodeClient.kt:73`, `:154-155`,
  `:451`).
- For the wallet's own phrase the screen offers only non-native profiles with funds
  (`kt-core:recovery/RecoveryScanService.kt:47-48`,
  `app:ui/recovery/RecoverFundsViewModel.kt:306`). A native profile's hits are not offered.
- "Made by a restore" is `wallet_origin == "restored"` in the wallet's seed record
  (`kt-core:WalletManager.kt:95-97`, `:1809`). It is per wallet and erased by the wipe and by
  wallet removal.
- The home card of PR #319 shows for a restored wallet that is loaded, synced and empty
  (`app:ui/wallet/RestoreNudge.kt:28-43`). Its button opens Recover funds
  (`app:ui/navigation/AppNavigation.kt:462`).

## 3. Core data model

### 3.1 Names

From ruling G44 and task C15, unchanged:

```c
// core:BRWalletOpen.h
#define BR_WALLET_ACCOUNT_COINOMI_44  0x1u   // m/44'/20'/0'  "Bitcoin seed"  P2PKH
#define BR_WALLET_ACCOUNT_COINOMI_49  0x2u   // m/49'/20'/0'  "Bitcoin seed"  P2SH-P2WPKH
#define BR_WALLET_ACCOUNTS_ALL        0x3u

int  BRWalletAccountKeysFromSeed(const void *seed, size_t seedLen, uint32_t accounts,
                                 BRMasterPubKey *bip44, BRMasterPubKey *bip49);
void BRWalletSetAccountKeys(BRWallet *w, uint32_t accounts,
                            const BRMasterPubKey *bip44, const BRMasterPubKey *bip49);
BRWallet *BRWalletOpenWithAccounts(BRTransaction *txs[], size_t txCount, BRWalletMasterKeys trees,
                                   uint32_t accounts, const BRMasterPubKey *bip44,
                                   const BRMasterPubKey *bip49);
uint32_t BRWalletAccounts(BRWallet *w);            // the bits installed
uint64_t BRWalletAccountsBalance(BRWallet *w);     // satoshis on account chains (display only)
```

The names say "Coinomi" because that is where the work began. The same two paths are what
Ledger, Trezor and Securus use, and the UI never shows the constant's name.

`BR_WALLET_OPEN_TREES` stays `0x7` and `BRWalletMasterKeys` stays three keys. The accounts are
a second argument, not a fourth and fifth tree in the struct. Reason: iOS stores a 212-byte
record of that struct
(`docs/superpowers/plans/2026-11-17-multi-wallet-step2.md:212`), and a caller that passes
`accounts = 0` must get today's wallet with no way to get it wrong.

### 3.2 The struct and the chains

Added to `struct BRWalletStruct`, beside the Taproot fields:

```c
uint32_t accounts;                     // 0: no account tree; never set by BRWalletNew
BRMasterPubKey account44PubKey, account49PubKey;
BRAddress *account44ExternalChain, *account44InternalChain;   // P2PKH
BRAddress *account49ExternalChain, *account49InternalChain;   // P2SH-P2WPKH
```

One chain array per tree and direction. Unlike BIP84, an account key is written in one
encoding only: nobody hands out `m/44'` as bech32.

`BRWalletUnusedAddrs` gains two script types: **3** is the BIP44 account as P2PKH, **4** is the
BIP49 account as P2SH-P2WPKH. Like type 2 without its key (`core:BRWallet.c:966-969`), a call
for a type whose account bit is off returns 0 and derives nothing. Types 0, 1 and 2 keep their
code paths untouched.

Every site that lists chains changes in the same PR. The list is C15's, checked against the
code:

| Site | Where | Change |
|---|---|---|
| Allocation and free | `core:BRWallet.c:673-683`, `:3816-3823` | four more arrays |
| Derivation | `core:BRWallet.c:949-1100` | types 3 and 4; their key; their encoder |
| The realloc rebuild of `allAddrs` | `core:BRWallet.c:1030-1096` | list the four arrays (the legacy precedent: chains left out here vanished on a realloc, `:1070-1071`) |
| The collector | `core:BRWallet.c:1454-1483` | `chains[14]`, `counts[14]`, a compile-time check, account chains listed after Taproot |
| Register-time extension | `core:BRWallet.c:2755-2771` | types 3 and 4 when their bit is on |
| Watched-address resolve | `core:BRWallet.c:1643-1647` | loop over the installed types |
| Peer-manager look-ahead | `core:BRPeerManager.c:1236-1244` | types 3 and 4 |
| The signer | `core:BRWallet.c:2355-2470` | section 5 |
| `addrGen` | every append | bumped, as today |

**Order at open** follows the Taproot precedent (`core:BRWallet.c:869-885`):
`BRWalletOpenWithAccounts` runs `BRWalletOpenWithKeys`, then `BRWalletSetAccountKeys`, which
pre-generates the windows and re-runs the balance under the lock so saved transactions on
account addresses are credited.

**The P2SH-P2WPKH encoder is network-aware.** The scan's encoder always writes version byte 63
(`core:BRRecoveryDerive.h:114-131`), while the address the wallet computes from an output's
script uses 196 on testnet (`core:BRAddress.c:308-311`). A chain address written with 63 on
testnet would never equal an output's address, so nothing would be credited. The core PR adds
one encoder in `BRAddress.c` that follows `BRNetworkIsTestnet()`, and the account chain uses
it. Mainnet bytes are identical to the scan's; the KAT holds the two together.

### 3.3 How the flag reaches the core, and "inert when off"

- The flag is the `accounts` bitmask. Its only source is the wallet's seed record (section 8).
- The bridge's restore natives gain an `accounts` argument. `createWalletFromBytes` does not:
  a created wallet has no way to carry the bits. That is decision 1 enforced by the signature.
- With `accounts == 0` the bridge calls `BRWalletOpenWithKeys` exactly as today. It does not
  call `BRWalletOpenWithAccounts(…, 0, …)`. The 4.1.5 path is the same call, not an equivalent
  one.
- The seed is resident at every open (`bridge:jni_wallet.c:297`, `:423`), so the two account
  keys are derived there, used, and never stored. This PR set puts no key material at rest.
  Storing them is multi-wallet step 2's key record (R4,
  `docs/superpowers/specs/2026-11-16-multi-wallet-design.md:103-109`), still unbuilt.

**The proof.** "Inert" here means: for the same seed and the same saved transactions, a wallet
opened with accounts off produces the same address list in the same order, the same filter
elements, the same selection and the same signed bytes as the core at `c8befcb`.

- **PR 0 freezes today's answers before any core change.** A new host KAT,
  `wallet_trees_frozen_kat`, runs at the current pin and commits a golden file: the full
  `BRWalletCopyAllAddrs` list, the filter-element bytes, and the raw bytes of signed
  transactions for a fixed set of inputs (one per existing input type and one mixed), for four
  seeds. ECDSA signing is deterministic in this core; the Schnorr case is added only if the
  frozen run shows it repeats, and the KAT says which.
- The pin PR must keep that golden file green **without editing it**. A diff to the golden
  file in the pin PR is a review stop.
- Red arm: a build that installs the account chains with `accounts == 0` must fail the golden
  comparison. That shows the KAT can see the difference it guards.

## 4. Watch set and compact-filter matching

### 4.1 Gap limits

Other wallets use a gap of 20 on both chains. The numbers here:

| | Receive | Change |
|---|---|---|
| Other wallets' rule | 20 | 20 |
| **Account window kept past the last used address (register-time extension)** | **50** | **30** |
| **Derived at open (window plus `SEQUENCE_ACCOUNT_LOOKAHEAD` 100; core #108)** | **150** | **130** |

Reasons:

- The window must be at least the other wallet's gap, at the moment of scanning, not only at
  open. During a scan the chain is walked in block order; an address at most 20 past the last
  used one can be paid next. A window below 20 can miss it.
- BIP84's "+100 at open" exists for this wallet's own change addresses used after the last
  save (`core:BRWallet.c:711-720`). HoldFast never issues an account address, so that reason
  does not apply. The account window is the same size at open and after each use.
  **Changed by core #108 (2026-12-02):** account chains now carry a +100 look-ahead like the
  wallet's own chains, so they derive 150 receive and 130 change at open. The register-time
  extension is unchanged at 50 and 30. The reason is in the body of core #108.
- 50 and 30 leave room for a user who skipped addresses in the old app, and cost little.
- Deeper holes stay reachable: the watched-address resolve derives up to 200 further
  (`core:BRWallet.c:1616`), and Recover funds still probes 200 and 100
  (`core:BRDerivationProfiles.h:65-66`). Section 9.3 keeps that path open.

Two new constants in `core:BRBIP32Sequence.h`: `SEQUENCE_GAP_LIMIT_EXTERNAL_ACCOUNT` 50 and
`SEQUENCE_GAP_LIMIT_INTERNAL_ACCOUNT` 30. They are used at install, at register time and in the
peer manager's look-ahead, so the window is "50 unused past the last used" at all times.
(As built: core #108 added a third, `SEQUENCE_ACCOUNT_LOOKAHEAD` 100, used at open.)

### 4.2 Cost

Elements today, at open: BIP84 430 (two encodings of 110 and 105), legacy 400, Taproot 215:
about 1,045. Two accounts add 160, about 15 percent. (That was the count before core #108.
With its look-ahead each tree derives 150 + 130 at open, so the two add more; the body of core
#108 has the figures.) Matching cost grows with the element
count; there is no size limit to hit (section 2.5). Use extends a window by the number of
addresses used, as for every other chain.

### 4.3 Extension on use

Registering a transaction extends types 3 and 4 beside the others. The growth rewind of
section 2.5 then re-matches the heights at and above the frontier, and its look-ahead restore
includes the account types. `cf_gap_rescan_kat` gains a case where the growing chain is an
account chain.

## 5. Balance, history, selection, signing

- **Balance, history, "is mine", fee and size estimates.** No change beyond the chains
  (section 2.2). Fee and size already follow the input's script
  (`core:BRWallet.c:1734-1740`). `BRWalletMaxOutputAmount` sizes every input at 148
  (`core:BRWallet.c:3784`), which over-estimates and is safe.
- **Coin selection order: no new rule.** Selection walks `wallet->utxos` in transaction order,
  oldest first, within each pass (`core:BRWallet.c:1952-1970`). A migrating user's account
  coins are older than anything received in HoldFast, so they are already taken first. A
  "foreign first" pass would change the function TX-QUEUE's Cancel reads, for no gain in the
  common case. A user who wants the old addresses empty at once sends the whole balance to
  their own Receive address. This is question Q3.
- **Dust and zero-value outputs.** The economic-coin rule is by amount and input size
  (`core:BRWallet.c:1744-1752`); a small P2PKH coin costs 148 bytes to spend and falls to the
  last pass sooner than a P2WPKH coin of the same value. That is the rule working.
- **24 unconfirmed generations, G1, G2, G3, reservation.** All by outpoint or transaction
  (section 2.2). No change. Two consequences to state to the user, both existing behaviour:
  a send that spends account coins closes the gate like any send, and a rescan makes sending
  wait (`docs/superpowers/specs/2026-11-22-tx-queue-design.md:25-30`).
- **Signing.** Four more index arrays in `BRWalletSignTransaction` (account 44 and 49,
  internal and external), filled only when the bit is on, and one new batch deriver:

  ```c
  // core:BRBIP32Sequence.h -- m/purpose'/20'/0'/chain/index, "Bitcoin seed"
  void BRBIP32PrivKeyListAccount(BRKey keys[], size_t keysCount, const void *seed, size_t seedLen,
                                 uint32_t purpose, uint32_t chain, const uint32_t indexes[]);
  ```

  The existing BIP84, legacy and BIP86 derivers are not edited. `BRTransactionSign` needs no
  change: P2PKH matches on the key hash, P2SH-P2WPKH on the redeem-script hash, and it is
  given one key list for the whole transaction, so a transaction mixing trees signs in one
  call.
- **Taproot, DigiDollar, Digi-ID.** Untouched. DigiDollar outputs live only on the BIP86
  chains. A DigiDollar send may now draw a P2PKH or P2SH coin for its DGB fee
  (`core:BRWallet.c:2231-2245`); its size estimate assumes 68 bytes per fee input (`:2243`),
  but the fee is floored at 0.1 DGB (`core:BRWallet.c:2046`), which covers a 100 kB
  transaction at the relay rate (`core:BRTransaction.h:38`, `:42`). No change; the KAT pins it
  with a P2PKH fee coin. Digi-ID keys come from `m/0'` and SLIP-0013 paths and never from an
  account tree.

## 6. DigiAssets

### 6.1 Accounting

The rule is unchanged: a row counts if and only if the native wallet holds that exact output.
Kotlin asks the core by outpoint (`kt-core:asset/AssetManager.kt:661`, `:2606`) and builds its
"owned scripts" from `dumpAllAddresses` (`kt-core:asset/AssetManager.kt:1214-1219`), which is
`BRWalletCopyAllAddrs`. An asset on a `D…` or `S…` account address becomes held the moment the
chain is derived, and not before. No Kotlin ownership code changes.

### 6.2 The transfer-rule gate

Unchanged. `AssetTransferRuleGate` judges the asset's issuance, not the holder's address type.

### 6.3 Where the code refutes "change always goes to BIP84"

A DigiAsset send pays its asset change, its DGB change and its last output to the **source**
script, the address the asset sits on (`core:BRAssetSend.c:443-444`,
`core:BRAssetSendPlan.h:308-309`). For an asset on an account address, a partial send leaves
the remainder on that same account address.

This design keeps that. The last output carries the implicit asset change, and where it goes
is one of the two fund-safety rules of asset accounting. Moving it to another chain is a change
to asset send, not to key trees, and it would need its own design and KATs. The remainder
stays held and counted, because the account address is now native. The cost is that an account
address holding assets does not drain by itself. Question Q4.

The asset fee estimate is a flat 150 bytes per input (`core:BRAssetSendPlan.h:24`), above both
new input sizes.

## 7. Turning it on, and why there is no "off"

### 7.1 At restore

The record carries the accounts before the first open, so the first scan, from the date the
user picks, already matches all five trees. No extra scan, no extra cost.

### 7.2 On a wallet that has already synced

The scan ledger does not know the address set changed (section 2.5), and a synced wallet
ignores a stored scan floor
(`app:service/CfRestorePreflight.kt:76-84`). A rewind of the ledger alone would be a new
recovery path. CLAUDE.md allows two routes: `recreatePeerManagerResumingNearTip()`, which by
design resumes near the tip and so cannot find old coins, or a deliberate full rescan.

**The route is the deliberate full rescan that already exists:**
`WalletManager.rebuildFromChainRescanFrom(height)` (`kt-core:WalletManager.kt:926-946`), the
sequence of `core:BRChainRebuild.h` that the Reconcile screen uses
(`app:ui/settings/ReconcileScreen.kt:553`). It stops sync, arms the rerun, lowers the floor,
clears the transaction cache and the app restarts. Nothing new is added to it.

The steps of "Also look for coins from another wallet app":

1. The user picks when the phrase was first used in the other app, on the existing year
   picker (`app:ui/onboarding/RecoveryDateScreen.kt:362`). The year of the wallet's stored
   creation time is preselected. "I don't remember" is the genesis time, as at restore
   (`:112-115`), with a line saying that scan takes many hours.
2. PIN or biometric. This changes what the wallet holds, and the seed must be resident.
3. One `commit()` writes `watched_accounts` (section 8.1). If it fails, nothing else happens.
4. `rebuildFromChainRescanFrom(h)`, where `h` is the checkpoint floor for the chosen date
   (`core:BRRecoveryDate.h:58`) when that is below the wallet's own birth height. If it
   returns false, no chain data was cleared, but the setting **was** written in step 3 and
   cannot be taken back. The screen says so: the older address types are now on for this
   wallet, the search has not run yet, sending waits until it has, and the app will try again
   at its next start. The scan is owed (section 8.2). The chosen floor was stored before step
   3, so the retry needs no answer from the user.
5. On true the app restarts, as the Reconcile screen does. The wallet opens with five trees
   and scans from the floor.

What the user sees meanwhile: the normal sync screen and percentage. The balance rebuilds as
the scan climbs, as after any rebuild. Sending waits until history is complete (TX-QUEUE as
built). The Settings line reads "Looking for coins from another wallet app" until the scan
reaches the tip.

Cost, stated in the UI before the PIN prompt: every block since the chosen date is matched
again. CLAUDE.md records about 1.4 million blocks in six hours on one device. Multi-wallet
step 2's back-scan bands will make this a scan of the two new chains only; until then it is a
whole-wallet rebuild.

**Quick start** is ADD mode only and looks up native profiles through a server
(`app:ui/onboarding/QuickStartScans.kt:82-85`). It keeps its profile list. An ADD-mode restore
that chose the families shows its quick-start figure without account coins until the scan
reaches them. The quick-start text already says the figure is provisional.

### 7.3 Turning it off: not offered

The approved rule is that `watched_accounts` is add-only
(`docs/superpowers/plans/2026-11-17-multi-wallet-step2.md:227`). This design keeps it, for
these reasons:

- Off would remove coins from the balance and rows from history while the coins still exist.
- Saved transactions that spend account coins would lose their inputs; a send would read as a
  receive of its own change.
- A later payment to an old address would be missed, which is the case the feature exists for.
- "Forbid while the balance is non-zero" does not make it safe: an empty account address can
  be paid tomorrow.
- Leaving it on costs 160 filter elements.

A user who restored with it by mistake loses nothing. The only way to a three-tree wallet is
the wipe and a restore without the choice. So the Settings control is an action ("Also look
for coins…") that becomes a status line once done, not a two-way switch. Question Q1.

## 8. Persistence

### 8.1 The setting

`watched_accounts`, a string set with values `"coinomi_bip44"` and `"coinomi_bip49"`, in the
wallet's own seed-record prefs file (`dgb_wallet_seed` or `dgb_wallet_seed_<id>`). This is the
store, key and spelling the Coinomi plan already chose
(`docs/superpowers/plans/2026-11-22-coinomi-digiid-steps2-3.md:119-150`). Absent means empty.
Names on disk; the bits `1` and `2` exist at the bridge call only.

- Resolved through `WalletStores.seedRecordPrefs(scope)`
  (`kt-core:WalletManager.kt:224-225`). No new store name, so every shipped build's wipe and
  wallet removal already erase it (`kt-core:WalletDataEraser.kt:423-431`,
  `kt-core:wallets/WalletStoreEraser.kt:82`).
- The writer is add-only and refuses a record whose `wallet_origin` is not `restored`.
- The seed-record writer must not drop the key when it rewrites a record (the seed-key
  migration, the NUL-passphrase migration). Coinomi task A1 has the same requirement for its
  three keys; whichever lands first adds the rule and its test.
- A value that is present but unreadable is treated as "unknown", never as empty: the wallet
  opens with three trees and Settings says the setting could not be read.
- The legacy wallet's record serves both networks, so the setting covers both.

### 8.2 "Has this network's history been scanned with these accounts"

The setting is per wallet, the chain data is per wallet and network, and step 4 of section 7.2
can fail after step 3. One more value is needed: **`accounts_covered`**, the set of accounts
this network's stored history was scanned with from a floor.

- It lives in the existing per-wallet, per-network prefs `dgb_history_rebuild`
  (`kt-core:wallets/WalletStores.kt:6-7`), which the rebuild already owns and every shipped
  wipe already erases. No new store.
- Written: at a restore, for the network restored on; when a rebuild started by section 7.2
  has cleared the cache; and when a network's first sync starts from the wallet's birth with
  nothing stored.
- Rule, one pure function: a scan is **owed** when this network has stored sync state and
  `watched_accounts` is not a subset of `accounts_covered`. It is computed, not stored, so a
  process that dies between the setting's commit and the rebuild finds it owed at the next
  start with nothing more written.
- A third value in the same prefs, **`accounts_scan_floor`**, is the height chosen in step 1 of
  7.2. It is written before the setting, in its own commit: alone it changes nothing.
- **An owed scan is "history not complete".** That is TX-QUEUE's approved rule D5: no send
  starts while the history is not complete
  (`docs/superpowers/specs/2026-11-22-tx-queue-design.md:572`, `:829-831`, `:1866`). While
  owed, the wallet has the trees on and still reads as synced, so its balance and its coin set
  may lack the older coins. Every spend-class action is refused with the existing wait wording,
  not just told about it.
- **What refuses, in each order of landing.** The core's gate is inert until a platform first
  states a wallet's history (`core:BRWallet.h:555-557`; the as-built note of the TX-QUEUE
  design, `:16-23`), and no bridge or Kotlin code calls it today. The only refusal in the tree
  is the plain-send screen's `canSend = hasPeers && isFullySynced`
  (`app:ui/wallet/SendScreen.kt:92-93`), which an owed wallet passes. So this feature carries
  its own platform refusal and does not depend on TX-QUEUE's app PR 4:
  - `AccountScanPolicy.sendAllowed(owed)` is asked at the one Kotlin entry every spend-class
    action passes before its PIN prompt (DGB, DigiDollar and asset sends, sweep, recovery
    moves). Owed means refused.
  - When TX-QUEUE's app PR 4 lands, whichever is second wires the same fact into the core: an
    owed wallet is opened with `BRWalletClearHistoryComplete` and is never given
    `BRWalletSetHistoryComplete`, so G1 refuses at the signer as well. The Kotlin refusal
    stays.
- **An owed scan is retried at the next start**, by the start-up rebuild runner, before
  anything loads the transaction cache, from `accounts_scan_floor`. That is the armed-rerun
  mechanism the manual rebuild already uses (`kt-core:WalletManager.kt:870-880`). It asks the
  user nothing. Settings also offers it.
- Owed ends when the rebuild has cleared the cache and written `accounts_covered`. From there
  the wallet is in an ordinary rebuild: `has_synced` is gone
  (`kt-core:sync/HistoryRebuildOnUpgrade.kt:542`), the wallet reads as not synced, and sending
  waits for the tip by the rules that already exist.

### 8.3 Saved transactions, saved blocks, downgrade

- The saved-transaction file holds every transaction in the wallet's list and nothing prunes
  "not ours" at save or at load (`core:BRWallet.c:1289-1328`, `:813-825`). Its format does not
  change. Saved blocks, the filter-header chain and the ledger are per chain and do not change.
- **Downgrade to 4.1.5** (sideload only): 4.1.5 does not read `watched_accounts`, opens three
  trees, and keeps the saved transactions. Account coins are missing from the balance and
  spends of them show wrong amounts. Nothing on chain is lost and no file is damaged. Back on
  4.1.6 the saved transactions are credited again at open. What 4.1.5 scanned in between was
  matched without the account addresses, so a payment to an old address in that time needs
  Settings, "Scan again". Whether 4.1.5's record rewrites keep the unknown key is not verified
  (section 14).
- The multi-wallet key record (`dgb_wallet_keys_<id>`, reserved, unwritten) is not touched.
  When step 2 builds it, its accounts block is filled from `watched_accounts` (task B9). The
  bit values here are the ones C1 reserves.

## 9. UI

Every string ships in all 13 languages of `AppLocale.SUPPORTED`
(`kt-core:locale/AppLocale.kt:50-63`) in the PR that adds it, and each touched screen is in
`OnboardingHardcodedStringTest.COVERED`. The plan has the key table. Seed and fund warnings
stay machine-translated and unreviewed, as the picker already says.

### 9.1 Restore

One choice on the date screen (`app:ui/onboarding/RecoveryDateScreen.kt`), off by default,
both in first-run and ADD mode:

> **This phrase came from another wallet app**
> Coinomi, Ledger, Trezor, Securus and others keep coins on older address types. Turn this on
> and this wallet also counts and spends them. Nothing is sent to any server.

The date screen is where the record is written (`RecoveryDateScreen.kt:193-221`), so the
answer rides the same commit.

**Coinomi's restore question (task U1, not built) asks nearly the same thing.** When U1 lands
there is one question, not two: the answers "Coinomi" and "Another wallet" set both accounts
and this checkbox goes away. That amends one row of the approved Coinomi table, which gives
"another wallet" an empty `watchedAccounts`
(`docs/superpowers/specs/2026-11-17-coinomi-digiid-design.md:100`). Question Q2.

### 9.2 Settings

In Settings, Recovery section (`app:ui/settings/SettingsScreen.kt:158` is the Recover funds
entry), shown only when `wasRestored()`:

- Not on: a row "Also look for coins from another wallet app", opening the flow of 7.2.
- On: a status row "Counting coins from another wallet app", with the amount still on old
  addresses (`BRWalletAccountsBalance`) and "Scan again".
- Scan owed: the row says the search has not run, that sending waits until it has, and offers
  it. The send screens show the wait line of 8.2.

A created wallet never sees the row.

### 9.3 Recover funds

- Own phrase, accounts on: the BIP44 DGB and BIP49 DGB profiles are still scanned, but an
  outpoint the native wallet already holds is removed from the result
  (`NativeBridge.classifyOutpoints`, `kt-core:reconcile/ChainReconciliationService.kt:285`).
  What remains is a coin past the watched window. It is offered for sweep as today. This is a
  per-wallet overlay in the app; `DerivationProfile.BUILT_INS` and
  `core:BRDerivationProfiles.h` do not change, as C15 specified.
- Own phrase, accounts off, restored wallet, a hit on BIP44 DGB or BIP49 DGB: the result card
  offers "Count these in this wallet" (section 7.2) above "Sweep". Sweep stays available.
- Every other profile, and any foreign phrase: unchanged (decision 3).

### 9.4 The home card of PR #319

For a restored, synced, empty wallet with accounts off, the card's first button becomes
"Look in this wallet" (section 7.2) and "Check other formats" stays as the second. The first
is private and finds the two families most migrating users have; the second asks a server and
covers the rest. With accounts on, the card is as today. The card's show rule
(`app:ui/wallet/RestoreNudge.kt:28-43`) gains no input: it already hides once anything is
found.

### 9.5 The reconcile screen

`ChainReconciliationService` sends every address of `dumpAllAddresses` to the reconcile
endpoint when the user runs a reconcile
(`kt-core:reconcile/ChainReconciliationService.kt:146`). With accounts on that list includes
`S…` addresses. `kt-core:recovery/DerivationProfile.kt:36-39` says the backend refuses them
and fails the batch; `docs/RESTORE-VERIFICATION.md:322-327` says that was fixed. The UI PR
carries a test against the live endpoint's contract before it merges (section 14).

## 10. iOS

**The iOS port is not in this repository.** No Swift source exists in this tree or in the
core; `core:BRWalletOpen.h:10-17` names a separate `digibytewallet-ios`. The brief and
CLAUDE.md's memory note say otherwise; only `docs/ios-port/` lives here.

- The core change is additive. An iOS build that keeps calling `BRWalletOpenWithKeys` gets
  today's wallet, byte for byte. iOS must change nothing to take the pin.
- To adopt the feature iOS needs: the `watched_accounts` value in its wallet record, the
  `BRWalletOpenWithAccounts` call when it is set, the rebuild of `core:BRChainRebuild.h` on
  enable, and the same two UI entries.
- Parity rule until then: a phrase restored on Android with the families on and on iOS without
  shows different balances. The hand-off note (plan task D2) says so, and says which of the two
  is missing coins.

## 11. Tests

### 11.1 Host KATs

| Suite | New or extended | What it shows |
|---|---|---|
| `wallet_trees_frozen_kat` | new, PR 0 | accounts off equals the frozen 4.1.5 answers (3.3) |
| `account_trees_kat` | new | addresses for `m/44'` and `m/49'` on "abandon … about" and on the three other seeds of `derivation_profiles_kat` equal `core:vectors/recovery-derivation/independent.txt` (profiles 3 and 5); a coin on each chain is credited, selected, signed through `BRWalletSignTransaction` and passes `BRTransactionVerifyInput`; a transaction mixing P2WPKH, P2PKH, P2SH-P2WPKH and P2TR inputs signs in one call; change is a BIP84 internal address; `BRWalletReceiveAddress` never returns an account address; a DigiDollar send with a P2PKH fee coin is accepted by the size rule |
| `wallet_open_kat` | extended | `BRWalletOpenWithAccounts` with 0 equals `BRWalletOpenWithKeys`; saved transactions on account addresses are credited at open; `BR_WALLET_OPEN_TREES` is still `0x7` |
| `filter_elements_kat` | extended | account scripts are elements when on and absent when off; nothing is dropped |
| `addr_set_distinct_kat`, `legacy_gap_uaf_kat` | extended | every address once; a chain grown past its first allocation is still in `allAddrs` (run under the address sanitizer) |
| `cf_gap_rescan_kat` | extended | growth of an account chain rewinds the ledger |
| `watched_addr_kat` | extended | a pinned account address 150 past the window becomes derived |
| `bip49_sign_kat` | extended | the testnet address form |
| `unconfirmed_spend_sig_kat` | extended | a block-delivered spend of an account coin by the other wallet is a spend, also after a reload from saved transactions |

Red arms, each of which must fail exactly its own cases (the first five are C15's):
`ACCOUNT_SIGN_KEYS_MISSING_UNFIXED`, `ACCOUNT_CHAINS_NOT_IN_ALLADDRS_UNFIXED`,
`ACCOUNT_P2SH_MAINNET_ONLY_UNFIXED`, `ACCOUNT_KEYS_NO_ADDRGEN_BUMP_UNFIXED`,
`ACCOUNT_KEYS_DIGIBYTE_ROOT_UNFIXED`, plus `ACCOUNT_COLLECT_TEN_SLOTS_UNFIXED` (the collector
left at ten slots; the address sanitizer reports it), `ACCOUNT_WINDOW_NOT_EXTENDED_UNFIXED`
(no register-time extension; a payment 60 past the first window is missed) and
`ACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED` (3.3).

The address vectors are checked a second way: a standard-library Python model of BIP39, BIP32
and the two encodings, in the manner of `host:digiid_core_kat/slip13_model.py`, reproduces the
first receive and change address of each account for "abandon … about". The model shares no
code with the core.

### 11.2 Kotlin

- `WatchedAccountsStoreTest`: absent reads empty; round trip on the legacy and an `_<id>`
  name; add-only; refused for a created record; unreadable is not empty; a failed commit
  changes nothing.
- `SeedRecord…` tests: every record rewrite keeps the key; a create writes none.
- `AccountScanPolicyTest`: the owed rule of 8.2, every row.
- `UpgradeFrom414Test`, `WalletWipeEveryWalletTest`, `WalletRemovalTest`,
  `WipeLeavesNoWalletNamesTest`: a 4.1.4 and a 4.1.5 record read as empty and stay
  byte-identical; the wipe and a removal leave no trace of either key.
- Bridge argument test: the names map to bits 1 and 2 and nothing else.
- UI: the restore choice writes the record's value in the record's commit; the Settings row's
  three states; the enable flow's order and its failure branch; the Recover-funds overlay; the
  card's two buttons; `LocaleResourceParityTest` and `OnboardingHardcodedStringTest`.

### 11.3 Pre-publish

A new scenario (letter J; I is reserved for Coinomi's T1): restore the public test phrase with
the choice on, on an emulator; assert the Settings status row; assert Receive shows a `dgb1`
address. It sends nothing, like the rest of the suite. `--self-test` and a `PREPUB_SABOTAGE`
arm are added with it.

### 11.4 Funded upgrade test (`RELEASING.md` §4)

A 4.1.5 install of a restored wallet that has BIP84 coins and whose phrase also has BIP44 and
BIP49 coins. Upgrade: balance unchanged. Turn the families on: after the scan, the balance is
the sum, by hand against a block explorer.

### 11.5 Device tests with real sends

On the Note 8 mule, release-signed on the Ultra. Each is a named run in
`docs/RESTORE-VERIFICATION.md`:

| Run | What |
|---|---|
| N1 | Restore-time choice: a phrase with a BIP44 coin and a BIP49 coin shows both after the first sync, with no request to the reconcile endpoint in the log |
| N2 | Send spending only a BIP44 (`D…`) coin; change lands on a `dgb1` address; confirms |
| N3 | Send spending only a BIP49 (`S…`) coin; confirms |
| N4 | One send mixing a `dgb1`, a `D…` and an `S…` input; confirms |
| N5 | A later deposit to an old `D…` address, made from another wallet while HoldFast is at the tip, appears without any scan |
| N6 | Settings enable on a wallet synced for days: date picker, restart, scan, coins appear; sending waits and then works |
| N7 | A DigiAsset on a `D…` account address: counted once; a full send moves it; a partial send leaves the remainder on the same address and still counted |
| N8 | Kill the app between the setting's write and the rebuild: on reopening, a send is refused with the wait line; the next start runs the scan from the stored floor without asking |
| N9 | Lock, unlock, force-stop and reopen with the families on: same balance, no rescan |

## 12. PR plan

| # | Repo | What | Inert at this PR | Gated |
|---|---|---|---|---|
| 0 | android | `wallet_trees_frozen_kat` and its golden file, at pin `c8befcb` | test-only | no (test-only; independent review) |
| 1 | core | Account trees: sections 3, 4, 5. The API of 3.1, the network-aware encoder, `BRBIP32PrivKeyListAccount`, the two gap constants | nothing in either app calls the new entry points; `BRWalletOpenWithKeys` is unedited | **yes** |
| 2 | android | Pin to PR 1. `account_trees_kat`, the extended suites, the Python model | the bridge is unchanged; PR 0's golden file green and unedited | **yes** |
| 3 | android | Bridge: `accounts` on the two restore natives (registry PR, rule 6). Kotlin: the `watched_accounts` store, the owed rule, `WalletManager` passing the bits. The stale BIP49 comments | no writer of the setting exists outside tests | **yes** |
| 4 | android | UI of section 9, strings in 13 languages, the enable flow of 7.2 | n/a: this is the PR that makes it reachable | **yes** |
| 5 | android | Pre-publish scenario J; `CLAUDE.md`; `docs/RESTORE-VERIFICATION.md` runs; the iOS hand-off note; banners on the Coinomi design and C15 | test and docs | no |

PR 5's device runs N1 to N9 are done on PR 4's build before PR 4 merges; PR 5 records them.

**Against TX-QUEUE.** Core PRs 1 and 2 of TX-QUEUE are merged (`c8befcb`). Its PR 3, Cancel,
is not built. **This design's core PR lands before Cancel.** (State 2026-12-02: it did. Core
#107 merged on 2026-12-01; Cancel merged after it as core #109 on 2026-12-02.) Reasons:

- This PR adds entries at the sites that list chains and adds key lists to the signer. It does
  not change selection, the gates or the own-unconfirmed walk. Cancel adds a plan, a signer
  entry and a swap. Rebasing Cancel over this PR touches few lines; the reverse order leaves
  Cancel's KAT with no account input in it.
- A cancel re-spends the inputs of the send it replaces. With this PR in first,
  `cancel_send_kat` is written with P2PKH and P2SH-P2WPKH inputs from the start, and its fee
  sizing is checked against the 148 and 91 byte inputs.
- 4.1.6 is held for this feature, and TX-QUEUE's own rule ships Cancel only with its app PRs
  4, 5, 7 and 8 (`docs/superpowers/specs/2026-11-22-tx-queue-design.md:2028-2030`).

**Against the bridge queue.** PR 3 is a registry PR. Only one is open at a time
(`docs/development-process.md:33-36`). It queues behind Coinomi A2 and A3 if they are open, and
TX-QUEUE's app PR 4 queues behind it or ahead of it, never beside it.

**Against multi-wallet step 2.** Its `BRWallet.c` order was "C8, C13, C15"
(`docs/superpowers/plans/2026-11-17-multi-wallet-step2.md:247`). After this work C15 is done
except for what depends on bands; B9 and U3 remain. PR 5 adds that note to the plan.

## 13. Risks: what could lose funds, and its guard

| # | Risk | Guard |
|---|---|---|
| 1 | A coin is credited but cannot be signed (a chain without its key list) | chains and key lists land in one core PR; `ACCOUNT_SIGN_KEYS_MISSING_UNFIXED`; selection takes only signable templates (`core:BRWallet.c:1718-1730`) |
| 2 | The collector writes past ten slots | fourteen slots and a compile-time check; `ACCOUNT_COLLECT_TEN_SLOTS_UNFIXED` under the address sanitizer |
| 3 | Account chains drop out of `allAddrs` on a realloc and the balance vanishes | the rebuild lists them; `ACCOUNT_CHAINS_NOT_IN_ALLADDRS_UNFIXED` |
| 4 | Wrong derivation: wrong root, wrong coin type, wrong version byte | vectors from three sources: the core's independent file, the Python model, the mainnet runs; `ACCOUNT_KEYS_DIGIBYTE_ROOT_UNFIXED`, `ACCOUNT_P2SH_MAINNET_ONLY_UNFIXED` |
| 5 | Change or a Receive address lands on an account chain, where a later three-tree open would not see it | no code path derives a type 3 or 4 address for output; KAT cases on change and Receive |
| 6 | The setting is on but old blocks were never matched (the rebuild returned false, or the process died after the setting's commit): the wallet reads as synced with coins missing, and a send is built on an incomplete coin set | owed is computed from `accounts_covered`, so it survives a crash; owed is "history not complete" and every spend-class action is refused; the rebuild is retried at the next start (8.2); N8 |
| 7 | A wallet with accounts off behaves differently after the pin | PR 0's golden file; the off path is the same call as 4.1.5 |
| 8 | A spend of an account coin made by the other wallet is judged "unsigned", so the coin is counted twice | `BRTransactionVerifyInput` handles all three forms (`core:BRTransaction.c:1266`); the `unconfirmed_spend_sig_kat` case; N5 |
| 9 | The seed-record rewrite drops `watched_accounts`: coins vanish at the next migration | rewrite tests; an unreadable value is not treated as empty |
| 10 | An asset on an account address is destroyed by a plain send | unchanged guards: asset and one-family outputs are never plain coins (`core:BRWallet.c:1960-1961`), the override list is by outpoint; N7 |
| 11 | The user spends from the old app and HoldFast at the same time | the two transactions conflict on chain; one confirms. Same as any phrase used in two apps. The restore text says to stop using the old app |
| 12 | A coin past the 50 and 30 window is never seen | growth rewind; Recover funds stays and offers what the wallet does not hold (9.3) |
| 13 | Reconcile fails for every wallet with the families on | the live contract test of 9.5 before PR 4 merges |

Privacy, not funds: one transaction that mixes account inputs and BIP84 inputs links the old
wallet's addresses to the new one's on chain. A sweep links them the same way. The restore
text does not promise otherwise.

## 14. Not verified

- **iOS.** Not in this checkout. Whether it calls `BRWalletOpenWithKeys`, and what its record
  holds, was read from documents only.
- **The reconcile endpoint and `S…` addresses.** Two files in the tree disagree (9.5). Not
  tested against the live service.
- **Schnorr determinism** for the golden file (3.3). To be established by running PR 0.
- **4.1.5's record rewrites and unknown keys** (8.3). Read, not run.
- **Risk 8 after a reload.** `walletSigCheck` marks and how a saved transaction is treated at
  load were not traced to the end; the KAT case decides it.
- **Scan time from an early date.** One measured figure exists (CLAUDE.md). A scan from 2014
  was not timed.
- **Securus.** Its paths were read from the compiled code of `io.securus.wallet` 1.3.9
  (2026-11-30): `m/44'/20'/0'`, `m/49'/20'/0'` and `m/84'/20'/0'`, standard BIP39 with an
  optional passphrase. They were not confirmed by running the app: its servers no longer
  resolve, so it cannot show a DigiByte address. The address index layout after the account
  level is assumed standard (`chain/index`).
- **No KAT was built or run for this document.** Line numbers are from the tree at the commits
  named in the banner.

## 15. Questions for the owner

**Answered 2026-12-01: the owner took every default below ("go with your defaults").**

- **Q1. Is add-only acceptable, with no way to turn the families off short of the wipe?**
  Default: yes (7.3). It is the rule already approved for `watchedAccounts`.
- **Q2. When Coinomi's restore question is built, do both "Coinomi" and "Another wallet" turn
  the families on, replacing this design's checkbox?** Default: yes. That changes one row of
  the approved Coinomi table.
- **Q3. Spend account coins first by rule?** Default: no. Oldest-first already does it in the
  common case, and the selection code stays as TX-QUEUE left it (section 5).
- **Q4. Leave DigiAsset change on the old address for now?** Default: yes (6.3). Moving it is
  its own design.
- **Q5. The windows: 50 receive and 30 change.** Default: those. Larger costs filter work on
  every block for every such wallet; smaller risks the other wallet's gap of 20.
- **Q6. The first button on the empty-wallet card becomes "Look in this wallet", with the
  DigiScope check second.** Default: yes (9.4).
