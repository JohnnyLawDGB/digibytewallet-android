# HoldFast Wallet

Independent wallet by Around The Block LLC. Not an official DigiByte app. "DigiByte" names the blockchain this app supports.

> Formerly **ATB Wallet for DigiByte (DGB)** and, before that, **DigiByte Mobile**. It is the same app under the same package (`app.aroundtheblock.wallet`) and signing key, so an installed copy updates in place: nothing to migrate, and the recovery phrase is unchanged.

HoldFast Wallet is a full Kotlin rewrite of the community DigiByte Android wallet: a **sovereignty-first** SPV wallet built on Jetpack Compose over a patched native C core. Compact-filters-only sync (BIP157/158), hardware-backed key custody, DigiDollar + Taproot, DigiAssets v2, Digi-ID authentication, and a Community Hub.

> **Status:** Active development — **v4.1.6**. v4.1.6 makes sending safer: one send at a time until it has three confirmations, one more that can wait for your approval, and a way to cancel a send the network has not accepted. It shows and spends coins that Coinomi and other wallets kept at older DigiByte addresses, signs in to sites with a Coinomi phrase's own Digi-ID, asks for the recovery phrase before a lost PIN is replaced, and says "could not check" where it used to say "nothing found". See the top of [ROADMAP.md](ROADMAP.md) for what comes next.

## Download

| Source | Link |
|---|---|
| GitHub Releases (signed APK + `SHA256SUMS`, every version) | **[github.com/JohnnyLawDGB/aroundtheblock-wallet-releases/releases/latest](https://github.com/JohnnyLawDGB/aroundtheblock-wallet-releases/releases/latest)** |
| digiscope.me (latest APK + release notes) | [digiscope.me/downloads](https://digiscope.me/downloads/) · [release notes](https://digiscope.me/wallet/releases/) |

The app is also on [Google Play](https://play.google.com/store/apps/details?id=app.aroundtheblock.wallet), signed with
the same key, so a Play install and a release APK can update each other. F-Droid is still on the roadmap (Phase 4).

**Verify what you installed: [VERIFICATION.md](VERIFICATION.md).** A sideload APK is checked against the release's
`SHA256SUMS` and its signing certificate. A Play install is checked by its signing certificate only: Play installs split
APKs built for your phone, whose hashes never match the published APK. The release certificate's SHA-256 is
`7E:36:DD:B2:85:61:B7:85:6A:D0:B6:27:BF:15:65:39:F8:B5:7F:97:24:21:48:D5:65:09:0C:B0:AA:8E:DF:87`. Releases are built
and signed on the publisher's machine, never in CI ([RELEASING.md](RELEASING.md)).

## Design principle: sovereignty first

Removing trusted third parties from the wallet's data path comes before feature breadth. Two consequences you can verify in the code:

- **Sync never sends your addresses.** It runs BIP157/158 compact block filters exclusively. The bloom wire path (`filterload`/`filteradd`/`merkleblock`) was excised from the C core in v4.0.0 — the code that could leak your addresses to a peer no longer exists. One automatic disclosure outlived it: asset-holding lookups POSTed the whole address set to a backend. That was removed in v4.0.36, so no code path now discloses the address set without you explicitly asking for it. Some lookups do send transaction IDs without a tap: a transaction that is still unconfirmed is looked up by its ID, and DigiAsset checks name the transactions they check. [docs/network-destinations.md](docs/network-destinations.md) says what goes where.
- **Everything you see is computed on-device.** All transaction validity and balance computation happens locally from block headers and filters. The DGB balance is never taken from a server. What does come from one: DGB prices, DigiAsset details, the block of a transaction that is still unconfirmed, and, only if you ask for it while adding a wallet from its phrase, a quick-start balance that is labelled unverified and cannot be spent. (Chain reconcile against a node remains an explicitly-labeled recovery path, never a balance-display path.)

## What's in v4

### Core wallet
- **Full SPV, no server dependency** — connects directly to the DigiByte peer network. Your keys, your coins.
- **DigiByte Core 9.26-compatible** — current protocol, DNS seeds, and consensus rules including the Taproot and DigiDollar softforks.
- **Hardware-backed key custody** — seed sealed with AES-256-GCM via an Android Keystore key, hardware-backed where the device provides it (`KeyStoreManager.kt`). `loadSeed()` returns a `ByteArray` that is zeroed after use, so unlocking and signing never put the mnemonic in an immutable JVM string (creating a wallet and showing the phrase still do), and the raw seed is `static` to the JNI translation unit behind an accessor API.
- **Seed key bound to the screen lock, plus an app PIN**: where the device has a secure lock screen, the Keystore key that seals the seed needs device authentication (300-second window; bound from wallet creation since 4.1.4). The app also enforces its own PIN (Argon2id-hashed, PBKDF2 fallback, rate-limited). A device with no lock screen keeps an unbound key and says so.
- **One send at a time (v4.1.6)**: a new send starts only when the last one has three confirmations and the wallet's history is complete. One more send can be stored as a request; it is signed only when you approve it at its turn. "Cancel this send" replaces an unconfirmed send with a payment to yourself, where one of its coins allows it.
- **Coins from other wallet apps (v4.1.6)**: a restored wallet can also watch and spend the `m/44'/20'/0'` (`D…`) and `m/49'/20'/0'` (`S…`) addresses that Coinomi and others use, found on the phone by compact filters. What has been proven with real coins: [docs/RESTORE-VERIFICATION.md](docs/RESTORE-VERIFICATION.md).
- **Single fast fee** — DigiByte confirms in ~15 seconds with no fee market. One default fee (DigiByte min-relay), with an optional custom-fee override and below-minimum / zero-fee warnings.
- **Modern Android**: Kotlin 2.4, Jetpack Compose, Material 3, SDK 36, Hilt DI, Room + SQLCipher.
- **16 KB page-size ready** — native libs stored uncompressed and page-aligned, verified on Android 15 flagships.

### Sovereign sync (BIP157/158)
- **Compact-filters-only** — native GCS filter decoder plus `cfheaders`/`cfilter` wire handlers and a file-backed filter-header chain. A birth-height floor bounds the historical scan so a restored wallet doesn't rescan from genesis.
- **Capability-aware peer discovery** — a short list of hardcoded filter nodes is dialed first, with a capability-aware seeder (`api.digiscope.me/api/peers`) as fallback, then the DNS seeds. The list is in [docs/network-destinations.md](docs/network-destinations.md).
- **Own-node pairing** — pair your own DigiByte 9.26 node by QR (`dgbnode://`) for first-class, self-hosted compact-filter service — the sovereign endgame for sync.
- **Dynamic peer-cap (v4.0.23)** — hold the full peer set while catching up, then drop to a lean count once genuinely at the tip, so idle wallets stop pinning slots on the shared filter fleet.
- **Resilient loop** — watchdogs recover from header-tip stalls, orphan-tip landings, network blips, and background-freeze on aggressive OEM battery managers; the foreground service revives the sync loop on resume.
- **Restore that converges (v4.0.35)** — a deep restore resumes its scan across restarts instead of resetting to the birth floor; the recovery watchdog is liveness-gated so it never stands down its own recovery during a stall; and a delivered block must verify against the header's committed merkle root before a height counts as scanned — closing a path where a peer could have hidden an incoming payment.
- **Sync resumes where it left off (v4.0.40)** — a mid-session peer-manager rebuild (network drop, 0-peer recovery, a stalled filter chain) used to restart the chain from the wallet's birth height and re-scan more than a million blocks. The rebuild now reloads the near-tip window first, keeps the record of which ranges were already scanned, and flushes live progress to disk before tearing the manager down. Verified on-device: four rebuilds in under a minute, all resuming at the tip.
- **The filter chain can't lie below a checkpoint (v4.0.41)** — filter headers are pinned against a table of operator-attested checkpoints (`BRCompactFilterCheckpoints.h` in the core; refreshed with releases). A batch is validated *before* it is committed, so a peer whose chain diverges from a pin is rejected and banned instead of having its headers accepted and the mismatch merely logged. A checkpoint-confirmed chain also vetoes the re-anchor path, closing a hole where a single lying peer could pull the wallet onto its fork. If verification can't be satisfied at all — every peer disagreeing, an eclipse — the wallet parks at the last verified checkpoint and says so, rather than advancing on unverified data or wedging silently. Blocks above the last checkpoint remain trust-on-first-use plus quorum; tip trust is a separate piece of work.
- **One peer can't condemn your history (v4.0.43)** — v4.0.41 added a safeguard so the wallet never stops silently when it cannot verify the filter chain. It acted on a single disagreeing peer, and because its retry budget is spent gradually over a long session by ordinary chain churn, a wallet left running would eventually mark every block above the newest checkpoint permanently unverified — a "history gap" warning that no rescan can clear. The wallet still resumes from the trusted checkpoint, which is what the safeguard was for, but it now only declares history unverified when a majority of connected filter peers agree on the disagreement.
- **A history gap repairs itself (v4.0.44)** — when the wallet marked a range of blocks unverified, that marker could never be undone: the only cures were asking a server to re-check your addresses, or rebuilding the entire chain from your wallet's creation date. It now re-fetches just the block headers underneath the gap, a few thousand at a time, and retires the marker as it goes. Blocks are anchored to a checkpoint compiled into the app, so no third party is involved, and progress survives being interrupted.
- **…and a warning that could never be dismissed now clears (v4.0.46)** — a gap recorded while the wallet wasn't running has no known lower edge, and the check that retires it read that unknown as *the beginning of the chain* — something no wallet can ever disprove, so the warning was permanent. A gap cannot reach below the point the wallet started scanning from, so that point is now used as the lower edge. Where the lower edge **is** known it is still enforced strictly, because a wallet whose scan began above a gap has learned nothing about it.
- **A send can no longer report success when the network refused it (v4.0.42)** — the native bridge published transactions without a result callback, which was the only channel the core had for reporting a rejection. Worse, it made the publish invisible to the cleanup path that cancels failed sends. Because the transaction is registered with the wallet just before publishing, a send the network never accepted still marked its inputs spent, leaving the wallet holding outputs that existed nowhere else — and a later send built on one could never confirm. Failures are now reported, and **Clear stuck sends** can clear such a stranded transaction instead of requiring a full rebuild from chain.

### DigiDollar & Taproot
- **Taproot** — P2TR (`dgb1p…`) receive and BIP341 key-path signing, proven on mainnet; sighash paths are KAT-tested in the native host test suite.
- **DigiDollar** — send, receive, and balance for DigiByte's USD-denominated stable tokens (a Taproot softfork). DigiDollar amounts are USD-cents on-chain, so the DD balance needs no price feed. A dedicated `DD…` receive address is shown alongside the DGB address types.

### DigiAssets v2
- **Detect, decode, display, send, receive** — native OP_RETURN parser (issuance / transfer / burn, SFFC amount codec, FIXED/RANGE/BURN algorithms) with parent-provenance walking for transfer asset IDs.
- **Sovereign asset balances (v4.0.39)** — computed from the native watch-set, not a backend. A row counts only when the native wallet still holds that exact output; a row the wallet cannot confirm it holds is not counted on the strength of where it came from. Implicit change (the DigiAssets rule that sends the leftover of a partial transfer to the last output) is credited, and an abandoned send that was re-sent no longer counts its change twice.
- **UTXO protection** — asset-bearing UTXOs are segregated from DGB coin selection; you cannot accidentally spend an asset as a fee.
- **Trustless IPFS metadata** — asset metadata fetched from gateways with CID hash verification. No gateway trust, no on-device daemon.
- **In-app Market (DigiStamp)** — [assets.digistamp.co](https://assets.digistamp.co/) is housed in the wallet, origin-locked: only that host and the sign-in pages of DigiStamp's Digi-ID host (`id.digistamp.co`) render in-app, and everything else is handed to the system browser. There is **no JavaScript bridge** — page code cannot ask the wallet for a signature, an address, or a balance. The only channel from page to wallet is navigation, which opens a native screen the user reads before acting.

### Digi-ID
- **Real message signing** — Bitcoin-style compact signatures via `BRKeyCompactSign` in the C core.
- **Scan to authenticate**: scan a `digiid://` QR to log in to any Digi-ID-enabled site; the callback domain is validated against the URI host and HTTP (`u=1`) callbacks are blocked. Each site gets its own key; the shared key signs only for DigiScope's two hosts.
- **PIN or biometric gate**: every approval needs the app PIN or a biometric at the moment of signing.
- **Coinomi-compatible sign-in (v4.1.6)**: a phrase from Coinomi can sign in to sites with the identity Coinomi used. The restore asks where the phrase is from; Settings → Digi-ID changes it later.

### Community Hub
- **Real-time chat**: one chat room over WebSocket.
- **DigiRunner** — the built-in arcade game, with a leaderboard.
- **Enigma AI bot** and **pseudonymous handles** linked to a DGB address: no email, no phone.

### Privacy (opt-in)
- **Tor transport** — route the peer connections and the app's own HTTP requests through an embedded, no-exec Tor (SOCKS5). **Opt-in, default off** — enable in Settings → Network Info. Two limits: the in-app Market and links opened in your browser are not covered, and **if Tor fails, the wallet falls back to direct connections**, which show your IP address, and says so in a banner. There is no "Tor or nothing" mode.
- **Dandelion++ stem submission** — stem each broadcast to a single seeder-tagged Dandelion peer with an embargo→fluff fallback so delivery is never sacrificed for privacy ([DIP #15](https://github.com/DigiByte-Core/dips/pull/15)). **Opt-in, default off.**

### DigiRunner mini-game
A standalone endless-runner (zero dependency on `:core`/`:native`) launched from the **Hub → DigiRunner** tab, with a cross-platform leaderboard tied to DigiScope identity.

## Architecture

```
┌─────────────────────────────────────────────┐
│          Presentation (Kotlin/Compose)       │
│   Material 3 · MVVM · Jetpack Navigation     │
├─────────────────────────────────────────────┤
│          Application (ViewModels/DI)         │
│  Hilt · StateFlow · Coroutines               │
├─────────────────────────────────────────────┤
│            Domain (Kotlin)                   │
│  WalletManager · AssetManager · CoinSelector │
│  DigiIdManager · TorManager · IpfsClient     │
├─────────────────────────────────────────────┤
│           Native Core (C/JNI)                │
│  digibytewallet-core (patched 9.26)          │
│  SPV Peer Manager · BIP157/158 GCS filters   │
│  secp256k1 · Taproot/BIP341 · multi-algo PoW │
├─────────────────────────────────────────────┤
│         Platform (Android)                   │
│  Keystore · BiometricPrompt · Room+SQLCipher │
└─────────────────────────────────────────────┘
```

All cryptographic operations and peer-to-peer networking happen in the native C core. Raw keys never cross the JNI boundary during normal operation.

## Module structure

```
digibytewallet-android/
├── app/        — Android app (Compose UI, navigation, services, DI)
├── core/       — Business logic (wallet, assets, IPFS, Digi-ID, security, Hub client)
├── native/     — C core + JNI bridge (SPV, crypto, secp256k1)  [C core is a git submodule]
├── game/       — DigiRunner mini-game (standalone)
└── docker/     — Docker build environment
```

## Building

### Prerequisites
- JDK 17
- Android SDK 36
- NDK 27.0.12077973
- CMake 3.22.1

### Quick build
```bash
git clone --recursive https://github.com/JohnnyLawDGB/digibytewallet-android.git
cd digibytewallet-android
./gradlew :native:assembleMainnetDebug :app:assembleMainnetSideloadDebug
```

Install to a connected device:
```bash
adb install -r app/build/outputs/apk/mainnetSideload/debug/app-mainnet-sideload-debug.apk
```

### Build in Docker
See [VERIFICATION.md § Building from source](VERIFICATION.md#building-from-source).

## Testing

```bash
# Unit tests (JVM): core, and both app flavours
./gradlew :core:testMainnetDebugUnitTest :app:testMainnetPlayDebugUnitTest :app:testMainnetSideloadDebugUnitTest

# Native host KATs (C; "KAT" = known-answer test)
./scripts/run-host-kats.sh

# Security tests only
./gradlew :core:testMainnetDebugUnitTest --tests "*.security.*"

# Pre-publish suite across API 28/33/34/35
./scripts/pre-publish-test.sh
```

JVM unit tests (a security package among them) and native host KAT suites. [TESTING.md](TESTING.md) has one dated count; take current numbers from a test run. They cover:
- Native JNI bridge (mnemonic generation, address validation, asset detection)
- Seed handling (Keystore encrypt/decrypt, `ByteArray` zeroing, static-seed isolation)
- DigiAsset decoder (OP_RETURN parsing on real mainnet data)
- Taproot / DigiDollar (BIP341 sighash, address encoding — KAT vectors)
- Digi-ID (URI parsing, callback-domain validation)
- Coin selection (asset protection, dust avoidance)

Instrumented tests (device or emulator; no CI job runs them): Room migrations and DAOs, Keystore, PIN, the JNI bridge. See [TESTING.md](TESTING.md).

## Roadmap

`ROADMAP.md` is authoritative and sovereignty-first — removing trusted third parties from the data path comes before feature breadth.

| Phase | Theme | Status |
|-------|-------|--------|
| 0 | Legibility (`ARCHITECTURE` / `THREAT_MODEL` / `BIP_COMPLIANCE` / `PROCESS_FLOWS` docs) | ✅ Done |
| 1 | Sovereign data layer — BIP157/158 client, bloom removal, own-node pairing | ✅ Client shipped · 🚧 CF fleet reliability remainder |
| 1.5 | **v4.0.0** — bloom wire path fully excised, BIP157/158-only | ✅ Shipped |
| 2 | Key & trust hardening: PIN rate-limit, Keystore auth-binding, Digi-ID key isolation, Tor disposition | 🚧 PIN rate-limit, Keystore auth-binding, Digi-ID key isolation and Coinomi-compatible Digi-ID shipped |
| 3 | Feature velocity — PSBT, multisig, watch-only, coin control, RBF, WIF sweep, DigiAsset send | 🚧 In progress |
| 4 | Audit, distribution + hardware: third-party audit, F-Droid, Play Store, Coldcard QR, NFC | 🚧 In progress (Play: open testing; F-Droid and the third-party audit not started) |

## Security

- **Bug bounty (up to 100,000 DGB):** [BUG-BOUNTY.md](BUG-BOUNTY.md)
- **Responsible disclosure:** [SECURITY.md](SECURITY.md)
- **Threat model:** [THREAT_MODEL.md](THREAT_MODEL.md)
- **Crypto inventory:** [CRYPTO_INVENTORY.md](CRYPTO_INVENTORY.md)
- **Verifying your install:** [VERIFICATION.md](VERIFICATION.md)
- **Audit summary:** [security/AUDIT-SUMMARY.md](security/AUDIT-SUMMARY.md)

### Key security properties
- Seed encrypted at rest with an Android Keystore key, hardware-backed where the device provides it
- Raw seed zeroed after use and isolated to the JNI translation unit behind an accessor API
- Seed key bound to device authentication where the device has a secure lock screen
- App-enforced PIN, hashed with Argon2id (PBKDF2 fallback), with rate-limiting
- Database encrypted with SQLCipher (passphrase wrapped by a Keystore key)
- Sync never sends your addresses: bloom is gone, sync is compact-filters-only. Only a scan you start yourself does
- No analytics, no telemetry, no proprietary dependencies
- `FLAG_SECURE` on seed display; `FLAG_SECURE` and `filterTouchesWhenObscured` on send confirmation

## Related

- **DigiStamp Marketplace:** [assets.digistamp.co](https://assets.digistamp.co/) — the DigiAsset marketplace the wallet integrates with, and the site served in the in-app Market section
- **DigiScope:** [digiscope.me](https://digiscope.me) — DigiByte community platform
- **Dandelion++ DIP:** [DigiByte-Core/dips#15](https://github.com/DigiByte-Core/dips/pull/15) — SPV stem-phase privacy
- **Original wallet:** [DigiByte-Core/digibytewallet-android](https://github.com/DigiByte-Core/digibytewallet-android)

## Contributing

Open-source contributions welcome via pull requests. Fork, create a feature branch, submit a PR with tests. Releases are built and signed on the publisher's machine, never in CI; the procedure and its gates are in [RELEASING.md](RELEASING.md). How a PR is reviewed and merged: [docs/development-process.md](docs/development-process.md).

## License

MIT — see [LICENSE](LICENSE)
