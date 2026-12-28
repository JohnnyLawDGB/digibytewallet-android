# Threat Model

This document states, in prose a hostile reviewer can audit, the
threats this wallet's design considers and the residual risks that
remain. It is maintained alongside the code, not after it.

## Scope

In scope: the running Android application, the seed and keys it
manages, the data it exchanges with DigiByte peers and the author's
DigiScope infrastructure, and the Android device it runs on.

Out of scope: supply-chain attacks on the Android toolchain, coercion
of the DigiByte consensus layer itself, memory forensics on a running
device with root access (though we try not to make it trivial), and
attacks on components fully documented as trusted third parties
(DigiScope Hub for pseudonymous social features).

## Assets

What the attacker is trying to reach or manipulate:

- **A1 — BIP39 seed.** Master key for every private key the wallet
  derives. Stealing this compromises all funds permanently.
- **A2 — Private keys in memory.** Transient; derived from A1 when
  signing. Not at rest.
- **A3 — Wallet address set.** The set of addresses this wallet owns.
  Not fund-critical on its own but is the key to de-anonymizing every
  transaction the wallet has ever signed.
- **A4 — Transaction history.** Which blocks the wallet cares about,
  who the user has paid, and when.
- **A5 — Balance information.** Less sensitive than A3/A4 but still a
  meaningful privacy leak.
- **A6 — Device-level credentials** (Digi-ID login sessions, Hub JWT,
  stored service tokens). Lower-value than A1 but high-volume.

## Adversaries

Ordered roughly from lowest capability to highest:

- **T1 — Casual observer.** Sees the device screen, has no physical
  access.
- **T2 — Network observer** (ISP, Wi-Fi operator). Sees encrypted
  traffic metadata: destinations, timing, volume.
- **T3 — Peer on the DigiByte network.** Runs a DigiByte node and
  receives whatever the wallet chooses to tell it over the P2P
  protocol.
- **T4 — Malicious peer.** Serves crafted responses to attempt DoS,
  eclipse, or inject false chain data.
- **T5 — Compromised peer seeder** (api.digiscope.me). Serves the
  capability-tagged compact-filter peer list; can bias the wallet's
  peer selection toward hostile peers.
- **T6 — Compromised DigiScope backend.** Can lie about Hub state and
  Digi-ID sessions.
- **T7 — Attacker with unlocked device.** Physical access while the
  user has the app unlocked.
- **T8 — Attacker with locked device.** Physical access, device locked
  at OS level.
- **T9 — Attacker with locked device + PIN guesses.** Device seized,
  attacker has extensive time but limited guess attempts against
  wallet PIN.
- **T10 — Malicious app with sandbox bypass.** App running on the same
  device that escapes the Android sandbox.
- **T11 — Wallet author coercion.** Maintainer compelled to ship a
  malicious update or operate hostile infrastructure.

## Adversary × asset matrix

Each cell is the current mitigation (if any). `—` means no direct
exposure. Bold entries are known residual risks.

| | A1 seed | A3 addresses | A4 tx history |
|--|---------|---------------|---------------|
| T1 casual observer | `FLAG_SECURE` on seed screens blocks screenshots | — | — |
| T2 network observer | TLS on all HTTP (connections to `api.digiscope.me` certificate-pinned); P2P traffic is encrypted-by-content only, not transport | TLS hides content, not the host: DNS and the TLS server name still name it unless Tor is on. Compact-filter sync sends no address data to peers, so P2P traffic no longer leaks the address set. With Tor on, app HTTP, P2P and reconcile calls go through Tor; **the in-app Market (a WebView) does not** — the wallet says so before it loads | **Block-request patterns leak tx interest** (to the serving peer; with Tor off, timing and volume also to the network) |
| T3 honest peer | — | Compact filters (BIP 157/158) are built by the peer and matched on-device; the wallet sends no address data, so the address set never leaves the device via sync | Wallet fetches full blocks on filter match (no merkleblock/bloom path); **which blocks it fetches still leaks tx interest to the serving peer** |
| T4 malicious peer | — | Same as T3 — no address data sent | Same as T3, plus **filter-header-source trust**: the CF filter-header chain is trust-on-first-use, checkpoint-anchored; with a single peer the wallet can TOFU-accept a divergent chain. v3.10.25 added an observe-and-log checkpoint cross-check (compiled-in mainnet checkpoints), not yet enforcing |
| T5 compromised peer seeder | — | Can bias peer selection / eclipse the wallet onto hostile peers (then T3/T4 apply, including filter-header TOFU adoption) | Same |
| T6 compromised DigiScope backend | — | Can correlate Digi-ID login events with IP address | — |
| T7 unlocked device | Seed in memory while app is alive, accessible to a sophisticated attacker | Same | Full access |
| T8 locked device | Sealed with Keystore-wrapped AES-GCM key; Keystore key is hardware-backed where supported | Same | Room DB encrypted with SQLCipher |
| T9 locked device + PIN guesses | PIN hashed with Argon2id (t=3, m=64MiB, p=4); rate-limited since v3.10.35 (3 free, then 1/5/30/60-minute cooldowns) | Same | Same |
| T10 sandboxed-bypass app | Keystore key is app-scoped; a full sandbox bypass reading `/data/data/io.digibyte/` can still lift the encrypted seed but not decrypt without the PIN | Same | Same |
| T11 author coercion | Signed releases + lineage means a forged APK can't trivially impersonate the existing install (Android refuses the update). Source is MIT-licensed and auditable | Same | Same |

## Mitigations by layer

### Seed layer

- Seed at rest: `AES/GCM/NoPadding`, 96-bit random IV per encryption,
  128-bit auth tag, key wrapped in Android Keystore. Code path:
  `core/…/security/KeyStoreManager.kt`.
- Seed in memory: `ByteArray` (not `String`, which would become an
  immutable interned object). Zeroed in a `finally` block after use.
- Seed on-screen: `FLAG_SECURE` flag set on seed display and verify
  activities; blocks screenshot capture and excludes from recent-apps
  thumbnail.
- Seed never leaves the device. No cloud backup, no analytics, no
  crash-report payload that could include it.

### Key derivation

- BIP39 → 64-byte seed → BIP32 master key with HMAC-SHA512.
- BIP84 derivation path `m/84'/20'/0'/0/0…` for new wallets.
- Dual-scan recovery: checks both BIP84 and the legacy
  breadwallet-inherited `m/0H/chain/index` path, handles mixed
  state via `hasLegacyKey` flag.

### App auth

- PIN: Argon2id (t=3, m=64MiB, p=4) or PBKDF2-HMAC-SHA256 600k fallback.
  Hash + salt stored in EncryptedSharedPreferences.
- Biometric: UI-gate only. Unlocks the app but does not unwrap the
  Keystore key; the PIN hash path is still the authoritative gate to
  seed access.

### Data layer

- **Compact filters (BIP 157/158) — the only sync path.** Filters are
  constructed by the peer and served to the wallet; the wallet matches
  them locally and requests full blocks on match, never sending wallet
  state to peers. The address set never leaves the device via sync.
- **Bloom (BIP 37) removed.** The bloom wire path was retired across
  v3.10.5–3.10.15 and the Sync Mode toggle deleted; `syncModeFor` is
  hardcoded to `COMPACT_FILTERS_ONLY` and the BIP158 watchdog no longer
  falls back to a bloom filterload on any code path (`fallbackToBloom`
  is unreferenced). The `BRBloomFilter.c` source remains compiled in but
  dormant, slated for deletion at the next major (X.0.0).
- **Residual — filter-header-source trust.** The filter-header chain is
  trust-on-first-use: with no persisted chain the wallet anchors at the
  wallet birth height and accepts the first peer's cfheaders, bounded by
  a continuity check and a K-distinct-disagreer re-anchor. A single
  peer's chain can still be TOFU-accepted. v3.10.25 added an observe-mode
  cross-check against compiled-in mainnet filter-header checkpoints
  (`BRMainNetCFCheckpoints`) that logs MATCH/MISMATCH but never rejects
  or bans; enforcement is Phase 2.

### Network layer

- Tor (optional, opt-in): kmp-tor in no-exec mode, loaded in-process
  (the earlier exec mode's separate process is gone). When enabled,
  P2P traffic goes through its SOCKS5 proxy, and so does every request
  made on the app's shared HTTP client: seeder, prices, update check,
  Hub REST and WebSocket, Digi-ID callbacks, asset metadata and IPFS,
  images, and the reconcile calls ("Scan for missing funds", the
  post-upgrade and pending-confirmation reconciles). While Tor is
  enabled but not yet connected those requests wait and then fail;
  they are not sent direct. Name lookups stay off the device's
  resolver while Tor is on: HTTP host names are resolved by Tor, the
  native core skips its DNS-seed lookup while a SOCKS proxy is set,
  and an own-node host name is refused (an IPv4 address is needed
  while Tor is on). If Tor fails, the wallet falls back to clearnet
  only after raising the "Tor unavailable" banner (risk 5).
  **Not covered:** the in-app Market is a WebView whose network stack
  ignores the app's proxy; while Tor is on the wallet says so and
  loads it only if the user continues.
- Certificate pinning on `api.digiscope.me` (the issuer's root keys,
  one pin set) on the app's shared HTTP client, so every connection
  to that host is pinned whichever component makes it: Hub REST and
  WebSocket, seeder, Digi-ID callback, asset metadata, the first IPFS
  gateway, reconcile. Other hosts use ordinary TLS validation against
  the system CAs (user-added CAs are not trusted).
- Server keys retired as compromised (`CompromisedKeys`) are refused on
  that same client for every host, right after the TLS handshake and
  before anything is sent, because Android does not check revocation.
  **Not covered:** pages opened in the phone's own browser.

### Update integrity

- APK signed with the DigiByte Wallet release key.
- v3.5.9+ uses APK Scheme v3 signing lineage so existing debug-key
  installs can rotate to the release key without uninstalling.
- In-app UpdateChecker verifies via `github.com/.../releases/latest`
  (GitHub's cert chain; no custom trust anchor).

## Known residual risks

Named explicitly so they don't go unfixed by being unspoken.

1. **Filter-header-source trust (compact-filter data layer).** The old
   bloom address leak is closed — bloom is removed and compact-filter
   sync sends no address data, so the address set can no longer leave
   the device via sync. The residual is trust in the filter-header
   source: the CF filter-header chain is trust-on-first-use,
   checkpoint-anchored, and a single peer can be TOFU-accepted.
   v3.10.25 added an observe-and-log checkpoint cross-check (compiled-in
   mainnet checkpoints, logs MATCH/MISMATCH only); enforcing it
   (reject + ban on mismatch, gate single-peer re-anchor) is Phase 2.
2. **Peer seeder as soft trusted third party.** `api.digiscope.me` is
   operated by the wallet author and supplies the capability-tagged
   compact-filter peer list. Compromise or coercion could eclipse users
   onto hostile peers (which then feed a divergent filter-header chain —
   see risk 1). Scope is narrow: the seeder serves only peer addresses,
   not chain data. Reducing this to one of several optional bootstrap
   sources (oracle-node bootstrap, own-node fallback) is roadmapped.
3. **PIN rate-limit — SHIPPED v3.10.35** (`PinManager`: 3 free
   attempts, then 1/5/30/60-minute cooldowns, backward-clock guard).
   Kept as a numbered item so the CRITICAL-1 split stays legible: this
   half is closed, item 4 (auth-binding) is the open half. An offline
   attacker with the encrypted blob is still bounded only by Argon2id.
4. **Seed key is auth-bound where the device allows it**
   (docs/specs/keystore-auth-binding.md). On devices with a secure lock
   screen the seed migrates onto a Keystore key requiring a device
   unlock within the last 300s (`setUserAuthenticationParameters` on
   API 30+, validity-duration on 26–29); a lapsed window surfaces a
   DEVICE_CREDENTIAL|BIOMETRIC_STRONG prompt-and-retry instead of the
   crashes that killed the first attempt. Residuals: a device with no
   lock screen keeps the unbound key (binding would throw at keygen);
   a compromised app process on an UNLOCKED-within-5-min device can
   still decrypt; and removing the device lock screen permanently
   invalidates the bound key — the wallet is then recoverable only
   from the written phrase, and says so explicitly.
5. **Tor fallback is loud, not silent** (shipped v3.5.42–v3.6.6; retry
   completed on `feat/tor-loud-fallback`). A user-enabled Tor that fails
   bootstrap, or whose daemon dies mid-session (dead-SOCKS watchdog),
   degrades to clearnet with an amber wallet-screen banner naming the IP
   exposure, plus a "Retry now" action; recovery re-wires the proxy and
   drops the clearnet peers so already-open direct connections cannot
   keep leaking. The app's HTTP traffic follows the same rule: while
   Tor is enabled it goes direct only once the banner is up (until
   then it waits for Tor and fails), and returns to Tor when Tor
   reconnects. Residual: the fallback is still clearnet by design —
   a "Tor or nothing" mode does not exist.
6. **Digi-ID identity: per-site since the key-isolation change**
   (docs/specs/digiid-key-isolation.md). Every site gets an unlinkable
   SLIP-0013 identity (`m/13'/A'/B'/C'/D'` from the site's canonical
   callback URI) except the two DigiScope hosts, `digiscope.me` and
   `api.digiscope.me`, which keep the legacy shared `m/0'/0/0` key (the
   Hub account is bound to it). That list is fixed and the same on every
   device (owner decision Q4 A, 2026-11-10). A site's earlier shared-key
   login in this phone's history no longer keeps it on that key, and a
   restored wallet, or one set up before 4.1.2, is no longer offered
   that key for a site it has not logged in to here (4.1.2 to 4.1.4
   offered it). Either way, a site that knows the user by the shared
   address sees a new user. Residuals: the two DigiScope hosts share one
   identity, and shared-key signatures already published (io.digibyte
   <= 4.0.76 used that key everywhere) stay linkable and cannot be
   unpublished. Not key exposure: the
   `\x19DigiByte Signed Message:\n` prefix blocks sighash confusion,
   and an app-created wallet never funds `m/0'` or `m/13'`.
7. **Block-request correlation.** In compact-filter mode (the only
   sync path) the wallet still fetches full blocks on filter match. A
   surveillant
   peer observing the wallet's block requests over time can infer
   which filters matched even without seeing the filter contents.
   Mitigated by wallet-birthday scoping (only request filters for
   the birthday range) and by Tor. Residual risk documented but not
   further mitigated.

## Explicitly out of scope

- **Pre-install supply-chain attacks.** A malicious APK served by a
  compromised app-store channel is out of scope. Users can check an
  install against the one release key: a sideload APK by its
  SHA-256 in the release's `SHA256SUMS` plus its signing
  certificate; a Google Play install (split APKs, whose hashes never
  match `SHA256SUMS`) by its signing certificate only. See
  [VERIFICATION.md](../VERIFICATION.md).
- **OS-level persistence malware.** An attacker with root on the
  device can do anything; we treat the Android sandbox as part of
  the trusted base.
- **Hardware side channels.** TEE/StrongBox side channels during key
  use. We trust the hardware to the extent Android does.
- **DigiByte consensus itself.** We assume the DigiByte chain follows
  its rules; a 51% attack or consensus fork is out of scope.

## Change log

- 2026-04-13 — initial version, documents pre-Phase-1 state.
- 2026-07-13 (v3.10.27 true-up) — bloom removed as a data path; compact
  filters are the only sync path, closing the sync-path address leak
  (old residual risk 1). New residual is filter-header-source trust;
  v3.10.25 shipped an observe-mode checkpoint cross-check ahead of
  Phase 2 enforcement. Peer/observer matrix rows and the seeder row
  updated.
- v4.0.86 — network layer true-up: one DigiScope pin set on the shared
  HTTP client (Hub WebSocket, Digi-ID callback and IPFS gateway
  included); reconcile calls through Tor; while Tor is enabled and not
  connected, HTTP waits instead of going direct, and goes direct only
  after the fallback banner; no DNS-seed or own-node name lookup while
  Tor is on; the Market WebView's Tor gap is stated before it loads.
- (Phase 2) — closes residual risks 3, 4, 5, 6; enforces filter-header
  checkpoints (risk 1).
