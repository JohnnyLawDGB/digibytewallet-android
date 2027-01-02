# HoldFast Wallet: Roadmap

> **Read this first (2026-12-31).** Shipped: **4.1.6** (2026-12-29). Next: **4.1.7**.
> This page says where the wallet is, what comes next, and in what order. Older update banners are in
> [`docs/roadmap/HISTORY.md`](docs/roadmap/HISTORY.md). When a release ships, rewrite the two sections below;
> do not stack a new banner on top.

## Where we are

**4.1.6 is out** (versionCode 40106, tag `v4.1.6`) as a signed APK and on digiscope.me. It was sent to Google Play
open testing on 2026-12-31 and is in Google's review; Play users have 4.1.5 until it passes. It carried one send at a
time with one that can wait, "Cancel this send", coins from Coinomi and other wallets watched and spent directly,
Coinomi-compatible Digi-ID, a lost PIN that needs the recovery phrase, and "could not check" where it used to say
"nothing found".

## Next: 4.1.7

**Status: scope set by the owner on 2026-12-31.** Theme: locks you can trust, and screens that say what is true.
Security rows are not listed: the private scope file (`RELEASE-4.1.7-SCOPE.md`) is the full list, and it freezes when
the release branch is cut ([`RELEASING.md`](RELEASING.md) §1). "If ready" rows do not hold the release.

| Item | What it means | State |
|---|---|---|
| **PIN-LAYER** | The app PIN takes part in encrypting the recovery phrase, so skipping the PIN check opens nothing. After a restart the PIN is asked once, then the fingerprint works. A forgotten PIN needs the recovery phrase. An older version cannot open a wallet that has been moved to this | accepted; built and reviewed, draft PR #345; being tested on emulators, phones next; not merged |
| **Fingerprint opt-in** | "Skip" means no fingerprint, and the Settings switch works. Issue #217, items 1 to 4. Item 5 shipped in 4.1.6. PIN-LAYER touches the same screens | accepted; items 1, 2 and 4 are built in PR #345, not merged; item 3 stays open |
| **ASSET-SAYS-BROADCAST** | An asset send says "Transaction broadcast" only when a peer has taken it, and "Sent, not yet relayed" otherwise, as DGB and DigiDollar sends do | **merged** (#395) |
| **DigiAsset media player** | Play a DigiAsset's video or audio in the app, after a tap, from a file downloaded once. Design: [`docs/superpowers/specs/2026-11-22-asset-media-player-design.md`](docs/superpowers/specs/2026-11-22-asset-media-player-design.md) | accepted (owner, 2026-12-31, back from 4.1.8); **merged** (#393, #396, #397, #398); the checks on phones and with hostile files (MEDIA-CHECK) are under way |
| **Address book, payment notes, CSV export** | Names for addresses, a note on a payment, and the history as a file. Names and notes stay on the phone and a wipe erases them; the file goes where the user saves it | **merged** (#386, #388, #392) |
| **SCAN-HISTORY-UNSAID** | "Scan for missing funds" says so when the address history could not be read, instead of ending with "No missing funds found" | **merged** (#395) |
| **SCAN-413-WORDS** | The same scan tells the owner of a very large wallet that the server will not take it, instead of "check network" | **merged** (#395) |
| **KOMODO-PHRASE** | "Recover funds" finds and moves DGB from a Komodo Wallet (AtomicDEX) phrase, on both of its address types, and splits a sweep of very many coins into several transactions, for every address format. Design: [`docs/superpowers/specs/2027-01-01-komodo-phrase-design.md`](docs/superpowers/specs/2027-01-01-komodo-phrase-design.md) | accepted (owner, 2027-01-01); built, draft PR #402; not merged, not yet tried on mainnet |
| **RECOVERY-EMPTY-ASSET-CHANGE** | Recover funds also moves plain DGB that an earlier asset send left as change on the other phrase | if ready |
| **Screens that match the app** | The Tor setting says up front that the app goes back to a direct connection when Tor fails. Other screens are read against the code and corrected the same way | **merged** (#395) |
| **Host suites in CI** | One flaky red arm, and shards that a slow runner cannot push over the time limit | the shards are **merged** (#394); the flaky arm if ready |

## After 4.1.7

- **4.1.8 (planned):** combining small coins, the paper wallet sweep, and opening a DigiByte Desktop key file in
  "Recover funds" (owner, 2027-01-01).
- **Multi-wallet step 2** is its own release: one sync engine for every wallet and an instant switch. Plan:
  [`docs/superpowers/plans/2026-11-17-multi-wallet-step2.md`](docs/superpowers/plans/2026-11-17-multi-wallet-step2.md).
- **Choosing chains by accumulated work** is still the scheduled structural change under Phase 1.
- Everything else follows the phase order below: sovereignty first.

## Dates that do not move

| By | What |
|---|---|
| 2027-01-15 | Refresh the block and filter checkpoints, or `checkpoint_staleness_kat` fails CI ([`RELEASING.md`](RELEASING.md) §2). It warns about two weeks earlier |
| about 2027-02-21 | DigiScope's certificate renews. 4.1.6 accepts the renewed one; 4.1.5 and older may lose DigiScope |

## Principles, in priority order

1. **Sovereignty first.** Anything that removes a trusted intermediary or
   hardens the local trust model comes before feature breadth. The
   compact-filter-only data layer, hardware-sealed key material, peer
   diversity beyond author-operated infrastructure, and coercion
   resistance are the work this wallet exists to do.
2. **Legibility second.** The wallet is the kind of software where the
   threat model must be stated in prose a hostile reviewer can audit.
   `docs/ARCHITECTURE.md`, `docs/THREAT_MODEL.md`, `docs/BIP_COMPLIANCE.md`,
   and `docs/PROCESS_FLOWS.md` shipped with Phase 0 and are maintained
   *with* the code they describe. **This roadmap is itself a legibility
   deliverable** — a stale roadmap is a legibility bug, and the June
   revision had become one (it described `SyncMode.BOTH` as the default
   months after bloom was removed). Corollary adopted with this
   revision: the roadmap header version and the feature-inventory
   appendix are updated in the same PR as any release that changes them.
3. **Feature velocity third.** PSBT, watch-only, vault management,
   coin control, and contacts are sequenced so they compose cleanly on
   top of the sovereign data layer — not against it. A feature that
   would require a trusted backend to ship quickly doesn't get shipped.

## Current state

Rewritten 2026-12-31 for 4.1.6. The long form with its reasoning is in
[`docs/roadmap/HISTORY.md`](docs/roadmap/HISTORY.md).

**What is sovereign today**

- **The data layer.** Compact block filters (BIP 157/158) are the only sync path. The code that could hand the
  wallet's addresses to a peer is gone. A chain that contradicts a built-in checkpoint is refused at
  that checkpoint.
- **Keys.** The recovery phrase is sealed under a Keystore key bound to the screen lock from creation, where the phone
  has one. The PIN has a rate limit. Digi-ID uses a separate identity per site.
- **Balances.** Computed on the phone from block data, never fetched from an explorer. "Scan for missing funds" and
  Recover funds are labelled lookups that the user starts. By itself the wallet asks a server about its own
  unconfirmed transactions and its DigiAssets, by transaction or asset ID, never by address.
- **DigiDollar** send, receive and balance on mainnet.
- **Your own node.** Pair it by QR code, alone or next to the public peers.

**What is not, and this roadmap is built around**

- **Few filter peers.** The built-in list has ten nodes, and most of the network serves no filters. The way out is own
  nodes and oracle operators serving filters, not more clever peer selection.
- **The seeder** (`api.digiscope.me/api/peers`) is run by the wallet's author. It gives peers only, but it is still one
  party.
- **DigiScope** also answers the labelled lookups, DigiAsset data and the Hub.
- **The price** comes from CoinGecko and Binance. It is display only.
- **Tor is optional and off by default.** When it is on and fails, the app shows a banner and goes back to a direct
  connection.
- **The app PIN is a gate, not a key.** PIN-LAYER above changes that.
- **No outside audit yet.**

## Anti-patterns we will not ship

These have held since the June 2026 revision:

- **Explorer REST for balance or history** visible in the UI. Includes
  "fast-path" balance on cold start. (`reconcile` stays a labeled
  recovery tool, not a display path.)
- **Push notifications for incoming transactions.** Requires disclosing
  addresses to a server. Hard no.
- **Cloud seed backup**, even encrypted.
- **"Just ask the seeder."** The seeder is a bootstrap concession, not
  a data source, and the oracle-bootstrap track shrinks it further.
- **Explorer-backed transaction detail.** All context shown for a tx
  must be derivable from data the SPV client already has. (This rule is
  also what *admits* the multi-algo security dashboard — see Phase 3 —
  because algo bits and nBits are already in every validated header.)
- **Price feeds coupled to wallet state.** Cosmetic price is fine;
  request bodies that correlate to wallet activity are not. This rule
  gains teeth with DigiDollar: never fetch a quote for the exact
  collateral or mint amount in flight.
- **Hub-as-data-layer.** The Hub must not become a side-channel for
  transaction or address metadata.
- **DigiDollar-specific addition — no hosted vault dashboard in the
  data path.** Vault state (collateral, time-lock height, mint
  capacity) must be derived from the user's own filter-matched blocks
  and headers, not from a DigiScope API. DigiScope may *mirror* vault
  state for the web experience; the wallet must never *depend* on it.

## Phase summary

| Phase | Theme | Rough size | Status / ships with |
|-------|-------|-----------|---------------------|
| 0 | Legibility prerequisite | M | ✅ **Done** — `ARCHITECTURE.md`, `THREAT_MODEL.md`, `BIP_COMPLIANCE.md`, `PROCESS_FLOWS.md` in `docs/` |
| 1 | Sovereign data layer | L | ✅ Client shipped (v3.5.39) & hardened through v4.0.46, bloom **removed** (v3.10.x), own-node pairing shipped, **`cfcheckpt` active rejection SHIPPED v4.0.41**. 🚧 Remainder: oracle-bootstrap (seeder demotion) |
| 1.5 | **v4.0.0** | S | ✅ **Shipped** (bloom major): cut on the bloom trigger *ahead* of the never-stranded remainder; the shipped line is now **v4.1.6** |
| 2 | Key & trust hardening | S–M | ✅ PIN rate limit, screen-lock binding, per-site Digi-ID, visible Tor failure, Coinomi sign-in. 🚧 4.1.7: the PIN takes part in the encryption (PR #345). ⛔ Duress PIN cancelled |
| 3 | Feature velocity on the sovereign layer | L | 🚧 PSBT pulled forward as the **DigiDollar vault enabler**; security dashboard added; multisig stays last |
| 4 | Audit, distribution + hardware | M | 🚧 Google Play: open testing. F-Droid follows. The third-party audit has not started; it **gates** DigiDollar vaults on mainnet |

---

## Phase 0 — Legibility prerequisite ✅

Complete. `docs/ARCHITECTURE.md`, `docs/THREAT_MODEL.md`,
`docs/BIP_COMPLIANCE.md`, and `docs/PROCESS_FLOWS.md` exist and named
the seeder-as-third-party, PIN rate-limit gap, and Tor fallback
behavior in public before the fixes landed. Standing obligation (not a
phase): these documents update in the same PR as code that changes
their claims.

---

## Phase 1 — Sovereign data layer

**Client: shipped and hardened.** Native GCS decoder,
`cfheaders`/`cfilter` handlers, filter-header persistence and
continuity re-anchor, dead-socket peer floor, responsive-peer filter
download with failover, checkpoint cross-check groundwork (v3.10.25).
Bloom is gone from the wire. Historical rationale lives in the June
roadmap in git history; it does not need to be re-litigated here.

**Remainder — the strandability problem.** Three coordinated tracks,
already designed, now sequenced as the top of the whole roadmap because
every sovereignty claim is hollow if a fresh install can sit at 0 peers:

1. **Own-node track, Model C (decided). Pairing flow shipped (Seq
   1.1/1.2).** Tiered: the user's own DigiByte node as a pinned CF peer
   first (Model B semantics), with wallet↔node JSON-RPC (Model A) as a
   later tier for capabilities CF can't express. v3.10.1 shipped the
   primitive (Settings → Network Info → custom node); the first-class,
   one-screen "pair with your node" flow has now shipped on top of it:
   QR-scan a `dgbnode://host:port?net=&label=` URI, verify the node
   actually serves `NODE_COMPACT_FILTERS` (native CF-peer status
   accessor: SERVING / CONNECTING / dark), pin it (reserved dial slot,
   churn-eviction-exempt), and surface health on the main screen — with
   a loud banner and a "use public peers" escape hatch if a pinned node
   goes dark. Additive by default (own node prioritized, public fleet
   stays as backup); an opt-in **exclusive** mode talks to the paired
   node only. **Clearnet host:port only** — the `dgbnode://` grammar
   reserves an onion host but the parser rejects it today; Tor onion
   pairing is deferred to Sequence 2.5 (couples to the Tor
   no-clearnet-fallback gap). Spec:
   `docs/superpowers/specs/2026-07-14-own-node-first-class-pairing.md`
   (builds on `docs/superpowers/specs/2026-07-11-cf-fleet-reliability-own-node-track.md`).
2. **Oracle-bootstrap peer discovery.** Hardcode the multi-operator
   DigiDollar oracle-node set as CF bootstrap peers; let the pool bloom
   from `addr` gossip; demote `api.digiscope.me` to optional accelerant.
   Spec: `docs/superpowers/specs/2026-07-08-oracle-bootstrap-peer-discovery.md`.
   **DigiDollar depends on it:** oracle operators
   enabling `blockfilterindex=1` + `peerblockfilters=1` is now a
   *prerequisite* for DigiDollar vaults on mainnet in this wallet; one
   operator checklist simultaneously fixes CF
   fleet thinness and gives the stablecoin's own infrastructure a
   second job. The two mainnet gates embedding the testnet-only CF
   exception must generalize (or operators run Path B) before
   activation; resolve the Path A/B open decision when the oracle
   roster is frozen.
3. **Checkpoint verification of filter headers.** ✅ v4.0.41 (corrected in v4.0.43).

**Effort:** M remaining (the L was the client, and it's done).

---

## Phase 2 — Key & trust hardening

Mostly done. The detailed record of each item is in [`docs/roadmap/HISTORY.md`](docs/roadmap/HISTORY.md).

| # | Item | State |
|---|---|---|
| 1 | PIN rate limit | ✅ v3.10.35 |
| 2 | Duress / decoy PIN | ⛔ Cancelled 2026-08-16. Do not build it, or the on-chain beacon it proposed, under another name |
| 3 | Recovery-phrase key bound to the screen lock | ✅ v4.0.77; from wallet creation since 4.1.4. What remains open: CRITICAL-1 in `CLAUDE.md` |
| 4 | Digi-ID key per site | ✅ The shared key signs only for DigiScope's two hosts (4.1.5). What remains open: CRITICAL-4 in `CLAUDE.md`. Any new key path is recorded in `docs/derivation/` before it ships |
| 5 | Tor failure is visible | ✅ Banner with "Retry now". Saying so before Tor is turned on is in 4.1.7 |
| 6 | Coinomi-compatible Digi-ID | ✅ 4.1.6 |
| 7 | The PIN takes part in the encryption (PIN-LAYER) | 4.1.7, PR #345 |
| 8 | Fingerprint opt-in and binding (issue #217) | 4.1.7 |

---

## Phase 3 — Feature velocity on the sovereign layer

Reframed. The June roadmap sequenced PSBT as generic feature velocity
with multisig as the motivating consumer. The motivating consumer is
now **DigiDollar vault management** — the flow where users lock
meaningful DGB collateral behind Taproot time-locks is exactly where
cold-key signing stops being an enthusiast feature and becomes table
stakes. "Open, mint against, and redeem a decentralized-stablecoin
vault from a phone, with keys that never touch the phone" is not a
feature parity item; nothing else on any chain does it.

**Deliverables, in order:**

1. **PSBT (BIP 174) foundation.** Decode/validate from QR or file,
   signing UI, finalized-PSBT output. New `core/…/psbt/` package.
   Must handle the Taproot (BIP 371 fields) cases DigiDollar vault
   scripts require, not just legacy/SegWit — that's the reason it moved
   up, so it's in scope from the first PR.
2. **Watch-only wallets.** `xpub`/descriptor import, read-only
   derivation and history (privately, via the CF layer), construct
   unsigned PSBTs for a cold signer.
3. **DigiDollar vault lifecycle.** Open vault (lock DGB collateral
   under the Taproot time-lock template), mint, redeem, monitor
   collateral ratio — with vault state derived on-device from
   filter-matched blocks per the anti-patterns rule, and every
   signing path expressible as hot-key *or* PSBT-round-trip to a cold
   signer. Builds on the shipped send/wire-format work
   (`docs/superpowers/specs/2026-07-03…07-05` series). Mainnet
   activation gating: see Phase 4 audit note.
4. **Multi-algo security dashboard.** Live per-algo difficulty and
   DigiShield adjustment, effective chainwork, blocks-per-algo cadence
   — computed entirely from the version bits and nBits in headers the
   SPV client already validates. Passes the "derivable from data the
   client already has" rule with zero network additions; it is the
   wallet-native companion to DigiScope's Gauntlet and the cheapest
   genuine differentiation in this phase. No SPV wallet on any chain
   shows users the live security model of their own chain.
5. **Sovereign price feed (oracle Schnorr blockstamps).** The DGB/USD
   rate is the last trusted third party in the default data path — today
   it comes from CoinGecko → Binance. Once the DigiDollar oracles are
   live, read it instead from their Schnorr-signed price attestations
   stamped on-chain: verify the signatures against the known oracle
   pubkey set on-device, then demote the CoinGecko/Binance APIs to a
   clearly-labeled fallback. Same "derivable from data the client already
   validates, zero trusted-API additions" rule as the dashboard above —
   and the wallet already dials these same oracle nodes for compact
   filters (Phase 1 oracle-bootstrap), so it adds no new trust surface.
   The client seam already exists (`OraclePriceProvider` /
   `PriceSource.ORACLE` in `core/…/PriceProvider.kt`, plus the Settings
   toggle that already notes "requires DigiByte v9 on mainnet"); only the
   concrete signature-verifying provider is missing. Gated on oracle
   liveness (testnet26 now → mainnet).
6. **Coin control / UTXO management.** List, freeze, manual-select.
   On `core/…/UtxoManager.kt`. Urgency now comes from vaults (choosing
   collateral UTXOs) and from DigiAsset sends, which must never select an
   asset-bearing output as an ordinary input.
7. **Replace-by-fee (RBF).** Send-screen toggle + bump action.
8. **Sweep paper wallet (WIF).** Privately queryable now via CF.
9. **Address book / labels.** Local only; no cloud sync.
10. **Multisig (2-of-3, N-of-M).** Still last, and now for a cleaner
   reason than the June revision's: the bloom-privacy objection is
   moot (bloom is gone), but multisig composes on descriptors +
   PSBT + watch-only, all of which vault work exercises and hardens
   first. Vault-grade collateral custody is also multisig's natural
   first customer.

Shipped out of the June ordering and removed from this list:
**DigiAsset send** (v3.5.21–3.5.28, with per-asset history and image
rendering) — the June appendix still called it stubbed.

**Effort:** L overall. PSBT-with-Taproot is M; vault lifecycle is M
(client-side; protocol work is in the DigiDollar repos); dashboard is
S–M; the rest are each S.

---

## Phase 4 — Audit, distribution + hardware

**The third-party audit is a gate, not a deliverable.** It gates one thing:

- **DigiDollar vaults on mainnet in this wallet** (lock collateral, mint,
  redeem). DigiDollar send, receive and balance are already on mainnet.
  Vault features on testnet, or on mainnet behind an expert flag, are
  acceptable before the audit. (Owner,
  2026-12-31: the gate is for vaults only.)
- ~~**Public promotion of the duress PIN.**~~ Moot — the feature was
  cancelled 2026-08-16. The underlying rule still binds anything like it:
  a coercion-safety feature that fails adversarial review is worse than
  its absence.

**Distribution, resequenced again (2026-08-27): Play first, F-Droid
follows.** The Play Console developer account is **approved**, so
publishing is no longer gated on anything external — which removes the
constraint that put F-Droid first. Getting real installs on real devices
now beats waiting on the last ~10% of reproducible-build verification,
and digiscope.me already leads its homepage with the wallet. The Play
listing's timing condition is met: v4.0.0 shipped, so the listing carries
the strongest true claims. Play's crypto-wallet review is still erratic;
the threat model + audit report remain the mitigation.

F-Droid follows, and its rationale is unchanged — the sovereignty
audience lives there and its review process rewards exactly the
legibility docs this repo already has. It is simply no longer the gate.

**Hardware & reach, after:**

- **Coldcard via animated QR** — direct consumer of Phase 3's PSBT
  work; vault users are its natural first audience.
- **NFC tap-to-pay** (present payment request over HCE; read-side
  deferred).
- **Several wallets on one phone**: step 1 shipped in 4.1.5
  (multi-wallet step 1). Step 2 is its own release, after 4.1.7.

**Effort:** M, dominated by audit scheduling (external) and Play review
latency (external).

---

## Appendix — Feature inventory

Baseline against a modern self-custodial wallet. Status is **v4.1.6**. On 2026-12-31 every "Not started" row
was searched for in the code and nothing was found; "Shipped" rows older than 4.1.5 were not tested again.

| Feature | Status | Notes |
|---------|--------|-------|
| Send (SPV broadcast) | Shipped | Native-SegWit fee-sizing bug fixed v3.10.15 |
| Receive (address + QR) | Shipped | SegWit, Legacy, **Taproot P2TR (v3.10.0)** |
| Fee selection | Partial | One default fee (the minimum relay fee) + optional custom fee; RBF in Phase 3 |
| BIP 21 payment URIs | Shipped | |
| QR scanning | Shipped | |
| PIN lock | Shipped | Argon2id; **rate-limit shipped v3.10.35** (exponential backoff) |
| Duress / decoy PIN | ⛔ Cancelled | Decision 2026-08-16 (`docs/specs/HANDOFF_2026-08-16.md`); design kept as a record only |
| Biometric unlock | Shipped, with gaps | The choice made at setup is not kept and the Settings switch only displays (issue #217). The seed key itself is bound to device authentication since v4.0.77 |
| Seed backup / verify | Shipped | |
| Seed recovery | Shipped | Universal Restore + foreign-seed sweep (v3.9.0) |
| Self-healing startup | Shipped | v3.10.23 |
| Tx history / detail | Shipped | |
| Multi-network | Shipped | mainnet / testnet26 flavors, network toggle |
| Digi-ID | Shipped | Per-site identities; the shared key signs only for DigiScope's two hosts (4.1.5). Coinomi-compatible sign-in shipped in 4.1.6 |
| DigiAsset send/receive | **Shipped** | v3.5.21–3.5.28 |
| DigiAsset video and audio | Merged (#393, #396, #397, #398); checks on phones open | 4.1.7 |
| DigiDollar send/receive | **Shipped** | Live on **mainnet** since the softfork activated 2026-07-18 (send/receive/balance); vault lifecycle is Phase 3 |
| DigiDollar vault lifecycle | Not started | Phase 3 item 3 — the flagship |
| PSBT (BIP 174 + Taproot fields) | Not started | Phase 3 item 1 |
| Watch-only (xpub/descriptor) | Not started | Phase 3 item 2 |
| Multi-algo security dashboard | Not started | Phase 3 item 4 |
| Coin control | Not started | Phase 3 |
| RBF | Not started | Phase 3. "Cancel this send" (4.1.6) replaces a stuck send with a payment to yourself; there is no fee bump |
| Sweep paper wallet | Not started | 4.1.8 (planned) |
| Address book | Merged (#388) | 4.1.7, local only |
| Multisig | Not started | Phase 3, last — post-PSBT/vaults |
| Hardware wallet (Coldcard QR) | Not started | Phase 4 |
| Hardware wallet (USB) | Out of scope | QR preferred |
| Several wallets on one phone | **Shipped 4.1.5** (step 1) | Step 2 is its own release, after 4.1.7 |
| Older key trees (BIP44, BIP49) held by the wallet itself | Shipped (4.1.6) | NATIVE-FOREIGN-FAMILIES. Turned on by the restore answers "Coinomi" and "Another wallet" or in Settings |
| One send in flight, one that waits, with cancel | Shipped (4.1.6) | TX-QUEUE |
| BIP 157/158 compact filters | **Shipped: only sync path** | Bloom wire path removed v3.10.5–3.10.15; checkpoint cross-check (observe) v3.10.25; filter-header checkpoints enforced since v4.0.41 |
| BIP 37 bloom | **Removed** | Not fallback — removed |
| Dandelion++ | Shipped v3.7.0 | Opt-in stem submission |
| Tor as transport | Shipped, opt-in OFF | 2026-07-02 decision; loud fallback shipped (v3.5.42, v3.6.6; Phase 2 item 5) |
| Own-node pairing | **Shipped**: first-class flow | Primitive v3.10.1 + QR-scan/verify/pin/health (Seq 1.1/1.2), additive default + exclusive mode. Clearnet only: onion pairing and oracle-bootstrap remain Phase 1 remainder (`cfcheckpt` rejection shipped v4.0.41) |
| In-app bug reporting | Shipped v3.10.26 | Pre-filled device/sync context; DGB bounties |
| CSV export | Merged (#392) | 4.1.7 |
| Google Play | **Shipped** (open testing) | Same package and signing key as the sideload APK |
| F-Droid | Not started | Phase 4, after Play; reproducible-build verification ~90% |
| Payment notes | Merged (#386) | 4.1.7, local only |
| Combine small coins | Not started | 4.1.8 (planned). A wallet of very many small coins cannot send them in one transaction (a known issue in `BUG-BOUNTY.md`) |
| Third-party audit | Not started | Phase 4 **gate** for DigiDollar vaults on mainnet |

## Versioning

- **4.X.Y**: current line (at **v4.1.6**). `Y` = patch; `X` = minor
  feature batches. (The 3.X.Y line closed at v3.10.x; v4.0.0 = the bloom
  wire-path removal, the major it earned.)
- **4.0.0 — trigger resolved.** The June revision left the major
  trigger as an open decision after "4.0.0 = BIP157/158 lands" died
  (it shipped inside 3.5.x). Its own fallback candidate — removal of
  the legacy bloom path — has since *happened* (v3.10.5–3.10.15).
  The decision then was that v4.0.0 would ship when Phase 1's remainder
  landed (own-node pairing, oracle bootstrap, active `cfcheckpt`
  rejection). What happened: **v4.0.0 shipped on the bloom-removal
  trigger, ahead of that remainder** (phase summary, row 1.5). Subsequent major candidates: the multisig/PSBT line as 5.0.0
  if it warrants it.

## What this roadmap is not

- Not a sprint plan. Effort sizes are rough; dependencies are called
  out but dates are not.
- Not exhaustive. UX fixes, translations, detekt hygiene, and
  dependency bumps happen continuously and don't belong here.
- Not a commitment to this exact order. A critical user-reported bug
  takes priority mid-phase — v3.10.22's sync-freeze fix over a planned
  feature is the standing example of that rule working.
