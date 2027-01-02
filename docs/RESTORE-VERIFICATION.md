# Restore path verification

Which wallets this app can actually restore, proven against wallets funded on DigiByte mainnet.

> **Scope, 2026-12-31 (4.1.6).** Runs A to H on this page are **sweeps**: Recover funds finds coins on
> another wallet's paths and moves them to this wallet. That was the only way up to 4.1.5.
> 4.1.6 (shipped 2026-12-29) has a second way for two of these paths, BIP44 `m/44'/20'/0'` and BIP49
> `m/49'/20'/0'`: a restored wallet can hold them as its own key trees, counted and spent in
> place, found by compact filters with nothing sent to a server (NATIVE-FOREIGN-FAMILIES,
> `docs/superpowers/specs/2026-12-01-native-foreign-families-design.md`). It has
> the core engine (`account_trees_kat`, `wallet_trees_frozen_kat`), the restore answers
> "Coinomi" and "Another wallet", the Settings row, and pre-publish scenario J on an emulator.
> It was run with real coins on mainnet, on emulators, on 2026-12-03 and 2026-12-04. What passed
> and what was not run is under "Native account trees: runs N1 to N9" below.
>
> **Securus Wallet** (Android package `io.securus.wallet` 1.3.9) uses standard BIP39 with an
> optional passphrase and the DigiByte paths `m/44'/20'/0'`, `m/49'/20'/0'` and `m/84'/20'/0'`.
> That was read from its compiled code. It was not confirmed by running the app: its servers no
> longer resolve in DNS, so its users migrate by phrase. The paths themselves are proven rows
> below; that a Securus phrase lands on them is not proven by a run.

Universal Restore probes every derivation convention in the table below. A DigiByte seed
produces completely different addresses depending on which wallet wrote it — same twelve words,
different derivation path or HMAC key, different coins — so restore has to try all of them. Until
2026-08-28, most of those probes had never been pointed at a wallet that held anything.

## What kinds of value

A DigiByte wallet holds three different things and they are not interchangeable. Getting the
derivation right is only half the job — a scan that finds the right addresses can still leave
value behind if it does not understand what is sitting on them.

| Kind | Lives at | What recovery does | Status |
|---|---|---|---|
| **Plain DGB** | any scanned profile | Swept into the destination in one transaction per profile. | **proven** |
| **DigiAsset** | a specific UTXO + OP_RETURN marker | Held back from the sweep — spending it as DGB destroys it — then moved in its own transaction, before the sweep, while the fee money is still there. | **proven** |
| **DigiDollar** | `m/86'/20'/0'`, zero-value P2TR | Found via a separate DD-aware lookup, then moved in its own Taproot transaction before the sweep. | **proven** |

### DigiDollar was invisible, not broken

A DigiDollar token output carries **zero satoshis** — the cents live in the transaction's
OP_RETURN — and the reconcile endpoint filters zero-value outputs out of the UTXO set entirely.
Measured on mainnet: an address holding $1.00 answers `balance 0, utxo_count 0` through the
ordinary lookup. The scan also derived P2PKH, P2WPKH and P2SH-P2WPKH only, so `m/86'` addresses
were never asked about at all.

So a wallet was emptied of its DGB and its assets and told nothing about its dollars — "no funds
found" about money that exists, one layer up.

Three things had to change: a Taproot address format in the derivation, a separate DD-aware lookup
(the backend has one, keyed by the `DD…` encoding), and a transfer builder that a foreign seed can
sign. The last needed no new cryptography — `BRTransactionSign` already matches P2TR inputs by
their taproot output key and BIP341-signs them, and BIP86 is plain BIP32 under the standard HMAC.
Both were pinned in a KAT *before* the flow was designed on top of them.

```
9194b9fe07c7864e…   version 0x02000770   19 confirmations

vout0  witness_v1_taproot   the dollars
vout1  0.16 DGB change
vout2  nulldata 6a02444401020164

the chain's own decoder: { type: TRANSFER, decoded: true, total_dd_cents: 100 }
source wallet: 0 cents, 0 unspent
```

The fee is a **consensus floor of 0.1 DGB**, roughly twice a DigiAsset transfer — so a wallet can
comfortably move its assets and still be unable to move its dollars. Recovery refuses early with
the figure rather than letting the network reject a signed transaction, and reports the balance
either way: dollars found and not moved are still dollars you should know about.

## Which derivation

| Profile | Path | HMAC | Format | Status |
|---|---|---|---|---|
| BIP84 DGB *(this wallet)* | `m/84'/20'/0'` | Bitcoin seed | `dgb1q…` | **proven** |
| Legacy DigiByte mobile *(pre-BIP84 BreadWallet)* | `m/0'` | **DigiByte seed** | `D…` | **proven** |
| BIP44 DGB *(Coinomi, Trezor, Ledger)* | `m/44'/20'/0'` | Bitcoin seed | `D…` | **proven** |
| BIP84 key, legacy encoding *(Legacy receive tab)* | `m/84'/20'/0'` | Bitcoin seed | `D…` | **proven** |
| Legacy `m/0'` standard HMAC *(early non-DGB forks)* | `m/0'` | Bitcoin seed | `D…` | **proven** |
| BIP44 wrong-coin *(seed typed into a BTC wallet)* | `m/44'/0'/0'` | Bitcoin seed | `D…` | **proven** |
| BIP49 wrapped segwit | `m/49'/20'/0'` | Bitcoin seed | `S…` | **proven** |
| Komodo Wallet (AtomicDEX), standard mode *(4.1.7)* | none: one key, SHA-256 of the phrase | none | `D…`, `dgb1q…` | host tests only, **not run on mainnet** |

Two rows are easy to confuse, and both are DigiByte on the DigiByte chain. **BIP49** is coin type
`20'` — DigiByte's own P2SH form, the `S…` addresses Coinomi and Trezor hand out for "wrapped
segwit". **BIP44 wrong-coin** is coin type `0'`, Bitcoin's, which is what a DGB seed typed into a
Bitcoin wallet derives. Neither is DGB sent to a Bitcoin address — `1…` and `bc1…` carry version
bytes this wallet refuses, so those sends never leave. (`3…` is the exception, and not a safe one:
DigiByte's legacy P2SH version byte is 5, the same as Bitcoin's, so the two encodings are
byte-identical and `BRAddressIsValid` accepts a Bitcoin P2SH address. Tracked separately.) The
"HMAC" column is the BIP32 master-key salt, not the coin — `"Bitcoin seed"` is the standard BIP32
constant that nearly every wallet uses, DigiByte included.

---

## The message that matters most

"No recoverable funds found", reported about a wallet that visibly holds money, is the worst thing
this feature could say. It is also the easiest mistake to make, because an unanswerable lookup
reads exactly like an empty one.

BIP49 was that case for a long time, and both halves of it are now fixed — the lookup answers, and
the sweep signs (Run H). The rule it forced is what remains load-bearing: a scan that could not
check every path has NOT established that there are no funds, and must say so as its own outcome,
distinct from both "no funds" and "everything is down".

```
wallet holds       0.01 DGB on m/49'/20'/0'/0/0  (confirmed, untouched)

the app said       Couldn't finish checking
                   "Some derivation paths could not be checked, so this is
                    not a final answer — there may be funds we haven't seen."
                   Unchecked: BIP49 DGB (P2SH-wrapped segwit)
```

It names the path it could not check and refuses to call the answer final — the rule in
`PartialScanFailureTest`, written against an earlier bug, holding on live money.

The warning above is no longer reachable for BIP49, and that is the point of Run H's first half:
while the backend rejected `S…` outright, this fired on **every** restore of **every** wallet. A
caveat that is always on says nothing at all.

---

## Fifty assets, one output

An asset moves in its own transaction and two transactions cannot spend the same UTXO, so moving
*N* assets needs *N* spendable outputs — and a transfer's change goes to the destination, never
back to fund the next. Holders with 50+ assets and a single UTXO are common. Until v4.0.71 such a
wallet moved exactly one asset and stranded the rest.

Combining assets into one transaction does not fix it: an instruction costs ~2 bytes and the
80-byte OP_RETURN holds roughly 38 against 50 needed, and it would concentrate every asset onto
one output where a single plain-DGB spend destroys all of them. Splitting the DGB first keeps each
asset in its own transaction.

```
wallet             3 assets, 1 spendable output

fan-out            1 input -> 3 fee outputs, fee 30,600
                   c7c262159bfa5d17…   — then waited 19s and re-scanned
moved              ec7deca10005f59b…
                   cbb7064da98db061…
                   d8c24c33d77b7e2b…
swept              0.04785317 DGB
source wallet      0 UTXOs

before v4.0.71     1 asset moved, 2 stranded with no DGB behind them
```

The split waits for a confirmation rather than chaining — DigiByte inherits Bitcoin's
`limitdescendantcount`, so dozens of unconfirmed children of one parent are rejected. It then
re-scans rather than predicting the new UTXO set, and the loop is bounded at one split because
after one there is an output per asset.

Cost for fifty assets: 61,361 sats each plus a 190,400-sat split fee — about **0.033 DGB**.
Verified with three; the arithmetic is linear from there.

## Run A — BIP44, and the change chain

The derivation Coinomi, Trezor, Ledger and Atomic produce, so it carries more real migration
traffic than anything else here. Funded deliberately awkwardly: receive index 0, receive index
**2** with nothing on 1, and — for the first time — an output on the **change chain**.

```
profile detected   BIP44 DGB — m/44'/20'/0'
found              0.15006 DGB across …/0/0, …/0/2 and …/1/0
asset moved        53d13136239b559e…  funded by 0.05, fee 54,700
swept              57eade41887a76ac…  0.10 DGB
source wallet      0 UTXOs
```

The change output had never been tested. Every earlier run funded receive addresses only, yet any
wallet that has ever spent has coins on `…/1/i`. A scan walking only chain 0 would have reported
0.10 DGB and left a third of the money behind — confidently, with no error.

## Run B — Legacy BreadWallet

The `"DigiByte seed"` HMAC is the entire identity of the bread-era derivation and the one detail
third-party tools get wrong, so this path could only be tested with a wallet built for it. Funds
were placed on **three separate receive indices**.

```
profile detected   Legacy DigiByte mobile wallet — m/0'
found              0.60006 DGB across m/0'/0/0, /1, /2
asset moved        33972374b1efd6ef…  funded by the 0.05 output, fee 54,700
swept              40c0132b1b475c34…  0.55 DGB
source wallet      0 UTXOs
```

Also proved assets can move off a legacy P2PKH wallet, not just a native segwit one — different
derivation, different address format, different signing path.

## Run C — BIP84 key in legacy encoding

A user of this wallet who received on the Legacy `D…` tab. Same key, written the other way.
Recovery once answered "no funds found" about coins that existed because of exactly this.

```
found              0.1 DGB under "BIP84 DGB (current wallet)"
swept              333c77a8d3cd0ae7…
source wallet      0 UTXOs
```

## Run D — Two assets, one fee pool

Each asset moves in its own transaction, so several assets share one pool of DGB without
colliding. The allocator draws smallest-first; the sweep takes what the moves did not spend.

```
2 assets, 5 plain outputs (0.04 · 0.05 · 0.30 · 0.45 · 0.70)

asset A moved      0debe97d799f1b89…  funded by 0.04 — smallest first
asset B moved      431f0f4d72fc27bd…  funded by 0.05
swept              ac4965ac9cd75c81…  1.45 DGB — the exact complement
source wallet      0 UTXOs
```

Log line that matters: `2 outpoint(s) already claimed by the DigiAsset move(s); sweeping 3`.
Nothing estimated — the plans are built first, so what they spend is a fact and the sweep is
defined as everything else.

## Run E — Legacy `m/0'` and the wrong-coin accident

The two rarest paths, funded and swept together. Neither is produced by any current software; both
are what a decade-old phrase actually decodes to.

```
Legacy m/0' standard HMAC   swept dec5560d815d73fd…   0.02 DGB → 0 UTXOs
BIP44 wrong-coin m/44'/0'   swept 5adc7e613bb5ab76…   0.02 DGB → 0 UTXOs
```

## Run F — A wallet holding only DigiDollar

The case a real user is most likely to hit, and the one that stayed broken longest. Wallet A was
swept clean of DGB, then sent $1.00 in DigiDollar
(`3ffcb1f3e4df97d777bb9e69c3bfaf6463a6168c5a233d5d0cfd9b65cc892215`, height 24,119,554). It now
holds a dollar and not one satoshi.

A DigiDollar token output carries zero satoshis, so it never lands in the UTXO findings — and the
screen decided between "here is what we found" and "no funds found" from those findings alone.
The wallet reported **"Couldn't finish checking"** over a real dollar, with no button to move it.
The dollar was not merely unmovable; it was unreachable.

Fixed, the same scan reads:

```
scan      $1.00 in DigiDollar found
          (the BIP49 caveat, still fired at the time, is shown alongside rather
           than swallowed by the findings branch — Run H later removed its cause)
run       Nothing was moved
          $1.00 in DigiDollar was left behind — it could not be moved
          Needs 0.1 DGB for the network fee — this wallet has 0 DGB.
```

Three separate honesty failures, all on one screen: dollars invisible when they were the only
value; a green "Sweep submitted" tick over a run that broadcast nothing; and the refusal shown as
`BELOW_FEE_FLOOR: a DigiDollar transfer needs 10000000 sats of DGB` — machine wording, in
satoshis, in English only, to someone looking at their own money.

The refusal itself is correct. DigiDollar's consensus fee floor is 0.1 DGB, roughly twice an
asset transfer, so a swept-clean wallet genuinely cannot move its dollars. The wallet's job is to
say so, in the user's language, and to keep the dollar visible until it can.

Then the same wallet, topped up and re-run — the refusal is a state, not a dead end:

```
funded    0.15 DGB → dgb1qmrllqjkkuxx9ul0p7g289vgd54uz83ct6z7wht
          8d8a66be3ceff796…  height 24,119,699

scan      $1.00 in DigiDollar found
          Recoverable balance 0.15 DGB — BIP84 DGB, m/84'/20'/0'
run       Sweep submitted
          $1.00 in DigiDollar moved into this wallet
          06389c00502ed392…  height 24,119,707

source    dd_balance_cents 0, unspent_count 0
```

The whole 0.15 went to the transfer: the 0.1 floor plus its fee, with the remainder below the
change dust threshold, so the BIP84 sweep that followed carried 0 DGB. That is the correct
outcome, not a loss — moving the dollar is what the DGB was there to do.

## Run G — Two dollars, and the outpoint that was already gone

Setting up the multi-outpoint case exposed a bug that had shipped since v4.0.72.

The DigiDollar endpoint lists **every** transaction that touched an address — the spends as well
as the receives — and reports only the live balance beside them. `DigiDollarScan` located a token
output in each listed transaction that paid the address's key, with nothing to tell a live receive
from one already consumed. Measured on the same wallet:

```
dd_balance_cents 200   unspent_count 2   tx_count 4

3ffcb1f3…  pays wallet A's taproot key   ← already spent by 06389c00…
06389c00…  does not
3c04fb1d…  pays wallet A's taproot key   ← live
83e20313…  pays wallet A's taproot key   ← live
```

Three located outpoints for two dollars. The transfer built from them would spend an input that no
longer exists, and the network would reject the entire recovery.

It survived until now on the shape of the data: with a single receive, the spend pays the
*recipient's* key and its DGB change goes to a BIP84 address, so nothing in it matches and the
stale outpoint never appears. Reuse the DigiDollar address — receive twice, spend once — and it
breaks. That is ordinary use.

The scan now reads the **inputs** of the same listed transactions and drops any located output
another one spends. That works precisely because the spend is always in the list: being on the
address is the only reason it is listed. No new backend call — the raw transactions were already
being fetched, and `getRawTransactionInputs` parses them through `BRTransactionParse`, the same
hardened parser every other raw-tx path uses. An unreadable transaction proves nothing and so
drops nothing; the worst case is the old behaviour, reported rather than silent.

With the fix, both dollars moved in one transaction. (The log lines are as 4.1.1 printed them; from 4.1.2 they
carry counts only, no amounts, fee, change or transaction id, so the on-chain record below is the check.)

```
found $2.00 in DigiDollar across 2 outpoint(s); 0 cents unlocatable
planned: 200 cents, 2 DD input(s), 1 fee input(s), fee 10000000 sats
MOVED in cb9ffcecf9008479725d0265ee2fb6c351e9509d57976d72c2fac8ce967d4663

on chain   nVersion 0x2000770
  input    83e20313… vout 0     live dollar
  input    3c04fb1d… vout 0     live dollar
  input    8f288238… vout 1     the 0.2 DGB fee
           3ffcb1f3… vout 0     ABSENT — the spent one

source     dd_balance_cents 0, unspent_count 0
```

## Run H — BIP49, the last stranded derivation

Wrapped segwit was the one path this wallet could see and not spend. Two separate things had to
change, and the order mattered.

**The lookup could not answer.** The reconcile backend's address allowlist covered `D…` and
`dgb1…` but not DigiByte's P2SH `S…` form, so one such address failed the whole request — even
though the node validates it (`digibyte-cli validateaddress` → `isvalid: true, isscript: true`)
and the explorer route in the same backend already accepted it. That meant every restore, of every
wallet, ended with `Unchecked: BIP49 DGB (P2SH-wrapped segwit)`. A caveat that is always on says
nothing. The allowlist was aligned; it now fires only when a path genuinely could not be checked.

**The signer had no branch for it.** `BRTransactionSign` matches keys with `BRScriptPKH`, which
compares the scriptPubKey's hash160 against hash160(pubkey). A BIP49 scriptPubKey commits
hash160(*redeemScript*), so no key ever matched and the input fell through unsigned. The new branch
sits before that match and `continue`s after, mirroring the taproot one, and reuses the existing
BIP143 path by pointing `input->script` at the redeemScript for the duration of the sighash call —
BIP143 specifies the same scriptCode for P2SH-P2WPKH as for native P2WPKH, so a second sighash
implementation would have been a second thing to get wrong.

BIP49 is the only input type that carries **both** halves — P2PKH is scriptSig-only, P2WPKH and
P2TR are witness-only:

```
fund       0.12 DGB -> SVGPj4Kt7NKqPk57ecL4Y7YqZXHRhHA6LN
           d388ea96…  height 24,123,155

scan       Recoverable balance 0.12 DGB
           FOUND ON  BIP49 DGB (P2SH-wrapped segwit)  m/49'/20'/0'
           (no warning, no "manual recovery" note — an ordinary finding)

sweep      e2547c6be75b909136ef5eeab9947a0c7745425859d0ace81a54829e9289d36d

on chain   scriptSig  16 0014 94afd11965cea8c67e9c757c7d5398a5981056d9
                      └─ one 22-byte push of the redeemScript
           witness    [0] 3044…01   DER signature + SIGHASH_ALL
                      [1] 03cfec…   compressed pubkey
           out        0.119796 DGB
           vsize      133   (under the 160-byte/input estimate — fee sizing unchanged)

source     0 UTXOs
```

The network verified that signature. No test beats consensus accepting the transaction.

### Guarding the one function that signs everything

`BRTransactionSign` signs every spend the wallet makes. "The new branch only fires on a shape
nothing else produces" is an argument, not evidence, so `sign_regression_kat` pins the full
serialized bytes of P2PKH, P2WPKH, P2TR and a mixed P2PKH+P2WPKH transaction against a baseline
captured from the unmodified submodule. Byte-equality is legitimate only because both schemes are
deterministic — ECDSA via RFC 6979, Schnorr via `sign32(..., NULL)`, i.e. zero auxiliary
randomness — which was confirmed across three consecutive runs before anything was pinned. All
four stayed byte-identical after the change.

A gate that cannot go red proves nothing, so the signer itself was perturbed four ways (never the
expected strings). Three were caught. The fourth was not, and is documented in the KAT rather than
left implied: removing the taproot branch's `continue` changes nothing, because falling through
reaches `BRScriptPKH`, which finds no hash160 in an `{OP_1, 32, X(Q)}` script. That `continue` is
defensive for *that* shape — and load-bearing for P2SH, whose scriptPubKey does carry a hash160.
Per-input shape assertions were added to cover the fall-through that actually overwrites something.

`bip49_sign_kat` verifies the signature with `secp256k1_ecdsa_verify` against a BIP143 sighash it
computes field by field from the spec. Recomputing with the signer's own helper would only prove
the signer agrees with itself. It also checks the signature does **not** verify against a
one-satoshi-different amount — proof that BIP143 committed to the amount, which makes a BIP49 input
structurally immune to the stale-amount class that `LegacySweepService`'s provenance gate defends
the legacy paths against.

---

## Native account trees: runs N1 to N9 (4.1.6)

The funded runs of NATIVE-FOREIGN-FAMILIES (design section 11.5). Seven passed, two of them in part (N6, N7), on emulators on
2026-12-03 and 2026-12-04 with debug builds of the P4 work, on mainnet with real coins; the
evidence, txids included, is in the maintainers' private records. They were not repeated on a
phone, or since the restore question changed (#347); pre-publish scenario J covers that screen
with no coins. The funded upgrade test (`RELEASING.md` §4) passed on the release commit on 2026-12-27, on an
emulator: a restored wallet went from 4.1.5 to 4.1.6 with the same balance, history and addresses, and no
re-sync. Its second half in design 11.4, turning the trees on in that upgraded wallet, is not recorded as run.

**One test wallet serves all nine.** Generate a fresh phrase with
`native/tools/wallet-addresses/run.sh --generate 3 bip44`, then print the same phrase's other
addresses with `run.sh "<that phrase>" 3 bip49` and `run.sh "<that phrase>" 3 bip84`. Never the
public test phrase: bots sweep its deposits. Fund, from another wallet: one coin on `m/44'/20'/0'/0/0`
(`D…`), one on `m/49'/20'/0'/0/0` (`S…`), one on the wallet's own BIP84 address (`dgb1…`), and for
N7 one DigiAsset on a `D…` address. Note the funding block's date: the restore's date choice must
be at or before it.

| Run | What it shows | What it needs | Result |
|---|---|---|---|
| N1 | Restore answered "Another wallet" (or "Coinomi"): after the first sync both account coins are in the balance, and the log shows no request to the reconcile endpoint | the funded phrase; a fresh install; logcat kept | PASS 2026-12-04, emulator, build of #330 |
| N2 | A send spending only the BIP44 (`D…`) coin confirms; its change is on a `dgb1…` address | N1's wallet; coin control or an amount only that coin covers | PASS 2026-12-04, emulator; change on `dgb1…` |
| N3 | A send spending only the BIP49 (`S…`) coin confirms | N1's wallet | not run alone; an `S…` input was signed and confirmed in N4 |
| N4 | One send with a `dgb1…`, a `D…` and an `S…` input confirms | N1's wallet with one coin left on each type (refund after N2 and N3) | PASS 2026-12-04, emulator |
| N5 | A deposit to an old `D…` address, made from another wallet while this one is at the tip, appears with no scan | N1's wallet at the tip; a second wallet to send from | PASS 2026-12-04, emulator |
| N6 | Settings → "Also look for coins from another wallet app" on a wallet synced for days: date, PIN, restart, scan; the coins appear; sends wait for the scan and then work | the same phrase restored answering this app's own, synced for at least a day before | PASS 2026-12-03, emulator (the scan began earlier than the chosen date: slower, safe). Not recorded: that sends wait during the scan, and the days of sync before |
| N7 | A DigiAsset on a `D…` address is counted once; a full send moves it; a partial send leaves the rest on the same address, still counted | an asset funded to `m/44'/20'/0'/0/n`; the transfer-rule gate must allow it (a LOCKED issuance) | PASS 2026-12-04, emulator: partial send; a full send was not recorded |
| N8 | The app killed between the setting's write and the rebuild: on reopening a send is refused with the wait line, and the next start runs the scan from the stored floor without asking | N6's flow, `adb shell am force-stop` timed after the PIN | covered by unit tests; no device run (owner, 2026-12-05) |
| N9 | Lock, unlock, force-stop and reopen with the trees on: the same balance, no rescan | N1's wallet | PASS 2026-12-04, emulator (force-stop and reopen) |

---

## Why assets move before the sweep

Until v4.0.69 the sweep ran first, which forced something to hold DGB back so the assets could pay
their own transfer fee. That hold-back had to guess the fee *before the transfer existed*. It
shipped at 40,000 sats against a real cost of 54,900–70,100, and its own comment called it
"deliberately an over-estimate" while being an under-estimate.

Moving assets first deletes the guess rather than correcting it, and fixes the failure mode: a
move that fails now leaves the wallet untouched, so the retry has everything, instead of leaving
only a reserve that might be too small to move the asset at all.

Net **−469 lines** — the reserve, its constant, three test files and four strings in thirteen
languages, replaced by a set of already-spent outpoints.

---

## Building a test wallet

Most of these derivations cannot be created by any current software — nothing makes a bread-era
wallet any more, and this app only creates BIP84. Test wallets are generated with the same C the
scan uses:

```
native/tools/wallet-addresses/run.sh --generate 3 bip44
```

Profiles: `bread`, `bread-std`, `bip44`, `bip44-btc`, `bip84`, `bip84-legacy`, `bip49`, `bip86`.
The `bip86` profile prints both the `dgb1p…` and `DD…` encodings of the same taproot key —
DigiDollar only accepts the latter, while a scan looks the output up by the former.

`pubkey_to_address` is copied verbatim from `jni_derive.c` rather than reimplemented. If the tool
disagreed with production, the addresses it prints would not be the addresses the scan looks for,
and a funded test wallet would simply scan as empty.

Deriving with a third-party tool would be worse: they assume the `"Bitcoin seed"` HMAC, and the
bread profile's `"DigiByte seed"` HMAC is exactly the detail they get wrong — producing addresses
that look correct and are not.

> **`--generate` produces a real mainnet seed.** Entropy comes from `/dev/urandom` and exists in
> one place only. Anything sent to those addresses is recoverable through that phrase and nothing
> else. It deliberately refuses to hand back a published test vector: the
> `abandon abandon … about` mnemonic is the best-known seed in existence and deposits to it are
> swept by bots within seconds.

---

## Still unproven

Every derivation in the table above except Komodo Wallet's has been funded and swept on mainnet, and all three value
types have moved. For the sweep path nothing on this page is an untested claim.
**Not run (KOMODO-PHRASE, 4.1.7):** a real Komodo phrase, and a sweep split into several transactions. Both are
signed and checked on the host against Komodo's published test vectors and an independent verifier (`phrase_key_kat`,
`sweep_plan_kat`).
**Not run (as of the 4.1.6 release):** of the native account trees, a send from an `S…` coin alone (N3), a full
DigiAsset send from a `D…` address (part of N7), the send wait during a scan (part of N6) and N8 on a
device (the table above); turning the trees on in a wallet upgraded from 4.1.5; and a
restore from a real Securus phrase.

Every transaction identifier above is on DigiByte mainnet and can be checked independently. Test
wallets were funded, drained and discarded.
