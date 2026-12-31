# BIP Compliance Matrix

Every BIP (and SLIP) this wallet is affected by, with current status
and file references. Kept in sync with `ROADMAP.md` phases. Last checked
against the code of 4.1.6 (2026-12-31).

## Matrix

| BIP / SLIP | Title | Status | Location |
|------------|-------|--------|----------|
| BIP 11 | M-of-N Standard Transactions | Planned (Phase 3 — multisig) | — |
| BIP 13 | P2SH addresses | Implemented | `native/…/BRAddress.{c,h}` |
| BIP 16 | P2SH evaluation | Implemented (via C core) | `native/…/BRTransaction.c` |
| BIP 21 | URI scheme (`digibyte:…`) | Implemented | `core/…/model/DigiByteUri.kt` |
| BIP 22 / 23 / 152 | Block template / Compact blocks | Not applicable (wallet, not miner/node) | — |
| BIP 32 | Hierarchical Deterministic Wallets | Implemented (non-standard variant — see detail §1) | `native/…/BRBIP32Sequence.{c,h}` |
| BIP 37 | Connection Bloom filtering | **Removed**; the code was deleted in v4.0.0 (see §3) | — |
| BIP 39 | Mnemonic code for seeds | Implemented — 12- and 24-word phrases, optional passphrase (see §8) | `native/…/BRBIP39Mnemonic.{c,h}` + `BRBIP39WordsEn.h` |
| BIP 44 | Multi-account hierarchy | Partial: account 0 only. A restored wallet can watch and spend `m/44'/20'/0'` (P2PKH) beside its own trees (4.1.6, see §9); Recover funds sweeps it | `native/…/BRBIP32Sequence.c`, `BRWalletOpen.h` |
| BIP 49 | Derivation for P2WPKH-nested-in-P2SH | Partial: account 0 only, as BIP 44: `m/49'/20'/0'` in a restored wallet (4.1.6, see §9), and Recover funds. The wallet hands out no such receive address | `native/…/BRBIP32Sequence.c`, `BRWalletOpen.h`, `BRTransaction.c` |
| BIP 84 | Derivation for P2WPKH (native SegWit) | Implemented (v3.4.0+) | `native/…/BRBIP32Sequence.c` (see detail §2) |
| BIP 86 | Derivation for single-key P2TR | Implemented — receive and key-path spend (`m/86'/20'/0'`); see §7 | `native/…/BRBIP32Sequence.c`, `app/…/ui/wallet/ReceiveScreen.kt` |
| BIP 111 | `NODE_BLOOM` service bit advertisement | Not applicable since v4.0.0: the wallet uses no bloom filters and asks peers for `NODE_COMPACT_FILTERS` | — |
| BIP 125 | Opt-in Replace-by-Fee | Not started. "Cancel this send" (4.1.6) is not fee bumping: it is a payment to yourself that spends the same coin | Phase 3 |
| BIP 141 | Segregated Witness | Implemented (via C core) | `native/…/BRTransaction.c`, `BRAddress.c` |
| BIP 143 | Signature hash for SegWit | Implemented | `native/…/BRTransaction.c` |
| BIP 157 | Client-side block filtering (P2P) | **Implemented — the wallet's sole sync path** (see §4) | `native/…/BRCompactFilterChain.{c,h}`, `native/…/BRPeer.c` (cfheaders/cfilter handlers) |
| BIP 158 | Compact Block Filters for light clients | **Implemented** — GCS filter decoder (see §4) | `native/…/BRGCSFilter.{c,h}` |
| BIP 173 | Bech32 encoding | Implemented | `native/…/BRBech32.{c,h}` |
| BIP 174 | Partially Signed Bitcoin Transactions (PSBT) | **Planned — Phase 3** (not implemented; no code exists yet — see §6) | — |
| BIP 340 | Schnorr Signatures | Implemented | `native/…/BRKey.c` (`BRKeySchnorrSign`), `native/…/secp256k1` (schnorrsig module) |
| BIP 341 / 342 | Taproot / Tapscript | **Partial** — BIP 341 key-path (BIP 86) receive + spend shipped; no script path and no BIP 342 tapscript (see §7) | `native/…/BRTransaction.c`, `native/…/BRKey.c`, `native/…/BRAddress.c` |
| SLIP-0010 | Universal private key derivation | Not applicable (BIP 32 variant used directly) | — |
| SLIP-0013 | Authentication using deterministic hierarchy | Implemented — Digi-ID's per-site identity (`m/13'/A'/B'/C'/D'`). Its master key is one of two roots: `DIGIBYTE` (`"DigiByte seed"`, the §1 variant, the default) or `STANDARD` (`"Bitcoin seed"`, for a phrase from Coinomi or another wallet, since 4.1.6). The wallet's record says which; the core chooses the identity for each request | `native/…/BRDigiId.h` (`BRDigiIdChooseIdentity`); `core/…/digiid/DigiIdSigner.kt` |
| SLIP-0044 | Registered coin types | Implemented (coin type 20 for DigiByte) | `native/…/BRBIP32Sequence.c` |

## Details per BIP

### §1 — BIP 32 (non-standard variant)

This wallet's C core inherits a deviation from strict BIP 32 for the
pre-BIP84 wallet path: the HMAC-SHA512 key string for master key
generation is `"DigiByte seed"` instead of the BIP 32 canonical
`"Bitcoin seed"`. The derivation path is also `m/0'/chain/index`
instead of `m/44'/coin'/account'/chain/index`.

This is load-bearing legacy: every pre-v3.4.0 wallet was created with
this variant. Migrating to standard BIP 32 without a dual-scan recovery
path would silently lose funds for users restoring from seed. See
`docs/derivation/LEGACY_DERIVATION.md` for the full specification with
citations, test vectors, and a "what would break if you fixed this"
section.

From v3.4.0 onward, new wallets derive via standard BIP 32 +
BIP 84 (see §2). Recovery from a pre-v3.4.0 seed goes through the
legacy path; recovery from a v3.4.0+ seed uses BIP 84. A wallet watches
both trees, so neither has to be chosen.

### §2 — BIP 84 (native SegWit)

New wallets (v3.4.0+) derive at `m/84'/20'/0'/chain/index` with
standard `"Bitcoin seed"` HMAC key. This yields addresses compatible
with Ian Coleman's BIP39 tool, Electrum, and any other BIP 84–aware
wallet given the same seed.

Address encoding: bech32 (BIP 173) with HRP `dgb`, producing
`dgb1q…` addresses for external/receive and `dgb1q…` for change.
Legacy P2PKH (`D…`) remains the selectable "legacy" format on the
Receive screen but isn't the default.

### §3 — BIP 37 (removed data path)

Bloom filtering was the wallet's SPV data layer through the v3.4–
v3.10.4 line. It was removed as a data path across the v3.10.5–
v3.10.15 releases when the wallet moved to compact-filters-only, and
the Sync Mode UI toggle was removed with it.

The code went in v4.0.0: `BRBloomFilter.{c,h}`, the filter loader and the
`filterload`/`filteradd`/`merkleblock` handling were deleted from the C
core, so there is nothing left that could send one. What remains:

- Kotlin: `syncModeFor` (`core/…/settings/CustomNode.kt`)
  unconditionally returns `COMPACT_FILTERS_ONLY`. The stored
  `sync_mode` pref is ignored; the enum members
  (`BLOOM_ONLY`, `BOTH`) are retained only for call-site compatibility.

There is no longer a bloom fallback or a 120s bloom watchdog — the old
"compact when peers advertise 0x40, bloom otherwise" transitional
scheme is gone.

### §4 — BIP 157 / 158 (shipped; sole sync path)

Compact block filters have been default-on since v3.5.39 and are the
wallet's only sync path since the bloom removal in the v3.10.x line.
Sync sends no address data. Implementation:

- GCS filter decoder in `native/…/BRGCSFilter.{c,h}`; the
  `getcfheaders`/`cfheaders` and `getcfilters`/`cfilter` wire handlers
  live in `native/…/BRPeer.c`, and the filter-header chain is kept
  by `native/…/BRCompactFilterChain.{c,h}` and persisted to the file
  `saved_filter_headers.bin` (`FilterHeaderStore.kt`). `cf_birth_height` (`dgb_settings`) bounds
  the scan.
- Filter-header trust is continuity-anchored (trust-on-first-use): the
  chain extends from a stored anchor header, and a run of peers that
  disagree with our tip is recorded rather than banned (an honest
  majority disagreeing means our chain is the outlier).
- Hardcoded operator-generated filter-header checkpoints ship in
  `native/…/BRCompactFilterCheckpoints.h` (one every 50,000 blocks,
  DGB mainnet; that file says how far they reach). They were
  observe-only in v3.10.27. Since v4.0.41 they are **enforced**: a
  checkpoint-crossing batch is validated *before* commit, and a mismatch
  rejects the batch and bans the peer, so a divergent header is never
  committed. A checkpoint-confirmed chain also vetoes the re-anchor path,
  closing the single-peer-liar hole.
  The claim it earns is bounded: *the filter chain cannot lie to you
  below the last checkpoint*. Blocks above
  it remain TOFU + continuity + agreement between peers.
- Peer-quorum verification exists for the continuity re-anchor and now
  requires an **agreeing majority with a floor of 3** distinct disagreers
  (was K=2 any-disagree, which could false-fire on an honest reorg).
- Above the newest checkpoint, each filter peer is asked for its own
  filter headers (`getcfcheckpt` when it connects, a single-height
  `getcfheaders` as the tip advances) and the answers are compared with
  the wallet's chain. They are a second opinion, never an anchor.
- If filter peers stall, the session does not fall back to bloom (that
  path was removed); it keeps retrying compact-filter peers.

### §5 — BIP 21 (payment URIs)

`core/…/model/DigiByteUri.kt` parses `digibyte:<address>` URIs with
the standard query parameters: `amount` (DGB, not satoshis),
`label`, `message`. `r` is not honored: we do not follow BIP 70
payment-request URLs for sovereignty reasons (see `ROADMAP.md`
anti-patterns).

QR scanner handles both raw DigiByte addresses and `digibyte:` URIs;
the receive screen generates `digibyte:` URIs in QR form when the
user has entered an amount.

### §6 — BIP 174 (PSBT, planned Phase 3)

Foundation for multisig, watch-only wallets with external signing,
and hardware wallet integration (Coldcard QR, future Trezor/Ledger).
Must land before multisig ships — see `ROADMAP.md` Phase 3 ordering.

Implementation plan:
- PSBT codec (encode, decode, validate) at `core/…/psbt/`.
- PSBT-aware signing flow in the Kotlin layer; the C core signs a
  single input at a time, Kotlin orchestrates the combine/finalize
  steps.
- QR transport for the typical air-gapped signer workflow.

### §7 — BIP 340 / 341 / 342 (Taproot, partial)

What is shipped:

- **BIP 340 (Schnorr):** fully implemented. The vendored secp256k1
  amalgamation is built with the `schnorrsig` + `extrakeys` modules,
  and `BRKeySchnorrSign` / `BRKeyTaggedHash` (`native/…/BRKey.c`) sign
  BIP-340 messages. Covered by the `bip340_kat` host known-answer test.
- **BIP 341 key-path (via BIP 86):** implemented and KAT-tested. The
  C core computes the BIP-341 key-path sighash
  (`_BRTransactionTaprootSighash`, `native/…/BRTransaction.c`), applies
  the BIP-86 taptweak and Schnorr-signs it (`BRKeyTaprootSchnorrSign`,
  `BRKeyTaprootOutputKey`), and recognizes/spends witness-v1 key-path
  inputs by matching the output key X(Q). Host KATs:
  `bip341_sighash_kat`, `bip341_sign_kat`, `bip341_signtx_kat`,
  `taproot_addr_kat`, `bech32m_kat`, `bip86_derivation_kat`,
  `bip86_privkey_kat`.
- **P2TR receive (UI):** shipped in v3.10.0. The Receive screen exposes
  a "Taproot (dgb1p…)" address derived at `m/86'/20'/0'`
  (`app/…/ui/wallet/ReceiveScreen.kt`, `NativeBridge.getReceiveAddress`).
- DigiDollar (a Taproot construct) reuses this key-path signer; its
  address codec and sighash paths carry their own KATs
  (`digidollar_addr_encode_kat`, `digidollar_send_kat`, etc.).

What is NOT implemented (why this is Partial):

- **No BIP 342 (Tapscript):** there is no tapscript execution,
  `OP_CHECKSIGADD`, tapleaf/control-block handling, or script-path
  spend. Only single-key key-path Taproot is supported.
- **No script-path spend of any kind.** Coins on the wallet's own
  Taproot addresses need no separate flow: an ordinary send picks them
  and signs them by the key path.

### §8 — BIP 39 (address vectors, 12 and 24 words)

The committed host KATs hold derivation to address vectors that come from
implementations independent of the C core (Python standard library; the
BIP 39 specification's published test phrases and seeds), so a change
that breaks either phrase length fails CI:

- `derivation_vectors_kat` — the wallet's own trees (BIP 84, BIP 86,
  legacy `m/0'`) for a 12-word and a 24-word phrase, each without and
  with a passphrase.
- `derivation_profiles_kat` — every derivation profile Recover funds
  probes (BIP 44 and BIP 49 included), 12-word phrases.
- `bip39_24w_vectors_kat` — every profile again for four published
  24-word phrases, each without and with a passphrase, through the core,
  the Android bridge and a wallet opened by the recipe create/restore
  call (`BRWalletOpen.h`).
- `bip39_passphrase_kat` — phrase → seed against the published seeds.

All of these are mainnet vectors. Passphrase normalisation (NFKD) is done
in Kotlin before the bridge is called; the vectors use ASCII passphrases.

### §9: BIP 44 and BIP 49 account trees (4.1.6)

A wallet made by a restore can hold two more key trees, `m/44'/20'/0'`
(P2PKH, `D…`) and `m/49'/20'/0'` (P2SH-P2WPKH, `S…`), both under the
standard `"Bitcoin seed"` root. They are off unless the restore question
is answered "Coinomi" or "Another wallet", or the Settings row "Also look
for coins from another wallet app" turns them on; once on, they stay on.
Their coins are found by compact filters, counted and spent in place.
Change goes to the wallet's own BIP 84 chain, and no receive address is
handed out from them. KATs: `account_trees_kat`,
`wallet_trees_frozen_kat`, `bip49_sign_kat`. What was run with real coins:
`docs/RESTORE-VERIFICATION.md`.

## How this doc is kept honest

Every time a BIP's status moves between Planned / Partial /
Implemented, this file and the relevant phase in `ROADMAP.md` are
updated in the same commit. A row flipped to Implemented should have
file:line citations or a reference to the module; a PR without them
hasn't actually shipped the thing.
