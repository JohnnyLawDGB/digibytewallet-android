# Threat Model

This document states, in prose a hostile reviewer can audit, the
threats this wallet's design considers and the residual risks that
remain. It is maintained alongside the code, not after it.

## Scope

In scope: the running Android application, the seed and keys it
manages, the data it exchanges with DigiByte peers and the author's
DigiScope infrastructure, and the Android device it runs on. Last checked
against the code of 4.1.6 (2026-12-31); the change log is at the end.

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
- **T6 — Compromised DigiScope backend.** Can lie about Hub state,
  Digi-ID sessions and the answers to lookups, and sees what those
  lookups send (risk 8).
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
| T2 network observer | TLS on all HTTP (connections to `api.digiscope.me` certificate-pinned); P2P traffic is encrypted-by-content only, not transport | TLS hides content, not the host: DNS and the TLS server name still name it unless Tor is on. Compact-filter sync sends no address data to peers, so P2P traffic no longer leaks the address set. With Tor on and connected, app HTTP, P2P and reconcile calls go through Tor (if Tor fails they go direct: risk 5); **the in-app Market (a WebView) does not** — the wallet says so before it loads | **Block-request patterns leak tx interest** (to the serving peer; with Tor off, timing and volume also to the network) |
| T3 honest peer | — | Compact filters (BIP 157/158) are built by the peer and matched on-device; the wallet sends no address data, so the address set never leaves the device via sync | Wallet fetches full blocks on filter match (no merkleblock/bloom path); **which blocks it fetches still leaks tx interest to the serving peer** |
| T4 malicious peer | — | Same as T3 — no address data sent | Same as T3, plus **filter-header-source trust**: a batch that disagrees with a compiled-in checkpoint is rejected and the peer banned (since v4.0.41). Above the newest checkpoint the chain is trust-on-first-use plus agreement between peers (risk 1) |
| T5 compromised peer seeder | — | Can bias peer selection / eclipse the wallet onto hostile peers (then T3/T4 apply, including filter-header TOFU adoption) | Same |
| T6 compromised DigiScope backend | — | Can correlate Digi-ID login events with IP address. **Receives the wallet's addresses when the user starts a scan** (risk 8) | **Receives transaction IDs from automatic lookups** (risk 8) |
| T7 unlocked device | Seed in memory while app is alive, accessible to a sophisticated attacker | Same | Full access |
| T8 locked device | Sealed with Keystore-wrapped AES-GCM key; Keystore key is hardware-backed where supported | Same | Room DB encrypted with SQLCipher |
| T9 locked device + PIN guesses | PIN hashed with Argon2id (t=3, m=64MiB, p=4); rate-limited since v3.10.35 (3 free, then 1/5/30/60-minute cooldowns). A biometric is not held back by the cooldown (risk 9) | Same | Same |
| T10 sandboxed-bypass app | Keystore key is app-scoped; a full sandbox bypass reading `/data/data/app.aroundtheblock.wallet/` can still lift the encrypted seed but not decrypt it elsewhere, because the key stays in the Android Keystore | Same | Same |
| T11 author coercion | One release key signs every build, so a forged APK can't trivially impersonate the existing install (Android refuses the update). Source is MIT-licensed and auditable | Same | Same |

## Mitigations by layer

### Seed layer

- Seed at rest: `AES/GCM/NoPadding`, 96-bit random IV per encryption,
  128-bit auth tag, key wrapped in Android Keystore. Code path:
  `core/…/security/KeyStoreManager.kt`.
- Seed in memory: `ByteArray` (not `String`, which would become an
  immutable interned object). Zeroed in a `finally` block after use.
- Seed on-screen: `FLAG_SECURE` flag set on the seed display, verify
  and phrase-entry screens; blocks screenshot capture and excludes from recent-apps
  thumbnail.
- Seed never leaves the device. No cloud backup, no analytics, no
  crash-report payload that could include it.

### Key derivation

- BIP39 → 64-byte seed → BIP32 master key with HMAC-SHA512.
- BIP84 derivation path `m/84'/20'/0'/0/0…` for new wallets, BIP86
  `m/86'/20'/0'` for Taproot and DigiDollar.
- A wallet also watches the legacy breadwallet-inherited
  `m/0H/chain/index` tree. A restored wallet can, in addition, watch
  the BIP44 and BIP49 trees other wallet apps use (since 4.1.6). All
  of them are matched on the device.

### App auth

- PIN: Argon2id (t=3, m=64MiB, p=4) or PBKDF2-HMAC-SHA256 600k fallback.
  Hash + salt stored in a file sealed by its own Keystore key
  (`FilePinStore.kt`; an older EncryptedSharedPreferences store is
  migrated once).
- Biometric: UI-gate only. A successful prompt unlocks the app and
  passes the spend gate in place of the PIN, but it is not tied to a
  Keystore key (risk 9). The seed key's own condition is a recent
  device unlock (risk 4). Showing the recovery phrase needs the PIN,
  and a biometric too where the device has one.
- Lost PIN: a new PIN over a stored wallet needs that wallet's
  recovery phrase first (since 4.1.6).

### Data layer

- **Compact filters (BIP 157/158) — the only sync path.** Filters are
  constructed by the peer and served to the wallet; the wallet matches
  them locally and requests full blocks on match, never sending wallet
  state to peers. The address set never leaves the device via sync.
- **Bloom (BIP 37) removed.** The bloom wire path was retired across
  v3.10.5–3.10.15 and the Sync Mode toggle deleted; `syncModeFor` is
  hardcoded to `COMPACT_FILTERS_ONLY` and the BIP158 watchdog no longer
  falls back to a bloom filterload on any code path. The bloom source
  itself was deleted in v4.0.0.
- **Residual — filter-header-source trust.** The filter-header chain is
  trust-on-first-use above the newest compiled-in checkpoint: with no
  persisted chain the wallet anchors at the wallet birth height and
  accepts the first peer's cfheaders, bounded by a continuity check and
  a re-anchor that needs an agreeing majority of filter peers. A lone
  peer cannot cause one there, unless it is the user's own node in
  exclusive mode. Up to the newest
  checkpoint (`BRMainNetCFCheckpoints`) a batch that disagrees is
  rejected before it is committed and the peer is banned (enforced since
  v4.0.41). Above it, the wallet also compares its chain with what other
  connected filter peers report as the tip advances (since 4.1.4).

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
  while Tor is on). **If Tor fails, the wallet falls back to direct
  connections**, for peers and for its own HTTP requests, after raising
  the "Tor unavailable" banner (risk 5), and, since 4.1.7, a notification
  when the app is locked or not on screen. The Tor setting says so
  before Tor is turned on.
  **Not covered:** the in-app Market is a WebView whose network stack
  ignores the app's proxy; while Tor is on the wallet says so and
  loads it only if the user continues. Turning Tor on or off ends the
  Market session, so one session never spans both (since 4.1.6). Pages
  opened in the phone's own browser are not covered either.
- Certificate pinning on `api.digiscope.me` (the issuer's root keys,
  one pin set) on the app's shared HTTP client, so every connection
  to that host is pinned whichever component makes it: Hub REST and
  WebSocket, seeder, Digi-ID callback, asset metadata, the first IPFS
  gateway, reconcile. DigiStamp's two hosts have pins of their own, in
  the app's client and for the Market's WebView. Other hosts use
  ordinary TLS validation against
  the system CAs (user-added CAs are not trusted).
- Server keys retired as compromised (`CompromisedKeys`) are refused on
  that same client for every host, right after the TLS handshake and
  before anything is sent, because Android does not check revocation.
  **Not covered:** pages opened in the phone's own browser.

### Update integrity

- APK signed with one release key and no signing lineage
  ([SIGNING.md](SIGNING.md)). The lineage from a debug key belonged to
  the retired io.digibyte app.
- Sideload builds only: the in-app UpdateChecker asks
  `api.github.com` for the latest release of the releases repository
  (GitHub's cert chain; no custom trust anchor) and opens the download
  in the browser. Android checks the signer at install. The Play build
  makes no update request.

## Known residual risks

Named explicitly so they don't go unfixed by being unspoken.

1. **Filter-header-source trust (compact-filter data layer).** The old
   bloom address leak is closed — bloom is removed and compact-filter
   sync sends no address data, so the address set can no longer leave
   the device via sync. The residual is trust in the filter-header
   source above the newest compiled-in checkpoint. Up to that checkpoint
   a mismatch is rejected and the peer banned, and a chain a checkpoint
   confirms cannot be re-anchored away by a lying peer (since v4.0.41).
   Above it the chain is trust-on-first-use plus agreement between
   connected peers, and a wallet with a single filter peer has nobody to
   compare with.
2. **Peer seeder as soft trusted third party.** `api.digiscope.me` is
   operated by the wallet author and supplies the capability-tagged
   compact-filter peer list. Compromise or coercion could eclipse users
   onto hostile peers (which then feed a divergent filter-header chain —
   see risk 1). Scope is narrow: the seeder serves only peer addresses,
   not chain data. It is one of several sources: a built-in list of
   filter nodes is dialled first, the DNS seeds come last, and a user can
   pair their own node. One seeder answer and the cached pool are capped
   (`BRSeederPeers.h`).
3. **PIN rate-limit — SHIPPED v3.10.35** (`PinManager`: 3 free
   attempts, then 1/5/30/60-minute cooldowns, backward-clock guard).
   Kept as a numbered item so the CRITICAL-1 split stays legible: this
   half is closed, item 4 (auth-binding) is the open half. An offline
   attacker with the encrypted blob is still bounded only by Argon2id.
4. **Seed key is auth-bound where the device allows it** (shipped
   v4.0.77; from wallet creation since 4.1.4)
   (docs/specs/keystore-auth-binding.md). On devices with a secure lock
   screen the seed migrates onto a Keystore key requiring a device
   unlock within the last 300s (`setUserAuthenticationParameters` on
   API 30+, validity-duration on 26–29); a lapsed window surfaces a
   DEVICE_CREDENTIAL|BIOMETRIC_STRONG prompt-and-retry instead of the
   crashes that killed the first attempt. Residuals: a device with no
   lock screen keeps the unbound key (binding would throw at keygen)
   and is warned about it;
   a compromised app process on an UNLOCKED-within-5-min device can
   still decrypt; and removing the device lock screen permanently
   invalidates the bound key — the wallet is then recoverable only
   from the written phrase, and says so explicitly.
5. **If Tor fails, the wallet connects directly.** The fallback is loud,
   not silent (shipped v3.5.42–v3.6.6). A user-enabled Tor that fails
   bootstrap, that leaves the wallet at 0 peers for two minutes, or whose
   daemon dies mid-session (dead-SOCKS watchdog),
   degrades to clearnet with an amber wallet-screen banner naming the IP
   exposure, plus a "Retry now" action; recovery re-wires the proxy and
   drops the clearnet peers so already-open direct connections cannot
   keep leaking. The app's HTTP traffic follows the same rule: while
   Tor is enabled a new connection goes direct only once the banner is up
   (until then it waits for Tor and fails), and through Tor again when
   Tor reconnects. Residual: the fallback is still clearnet by design. Once
   the banner is up, peers and the servers the app asks see the
   device's IP address. A "Tor or nothing"
   mode does not exist. The background worker is stricter: with Tor on
   it dials peers only through a running Tor, and otherwise not at all.
6. **Digi-ID identity: per-site since the key-isolation change**
   (docs/specs/digiid-key-isolation.md). What follows is the default. A
   wallet restored from a Coinomi or other wallet's phrase, or changed in
   Settings → Digi-ID, derives its site keys from the standard root, and
   with Coinomi-compatible sign-in on uses a per-site key for DigiScope
   too (since 4.1.6). Every site gets an unlinkable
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
8. **Lookups show a server what they ask about.** Without a tap, the
   wallet asks the lookup server (`api.digiscope.me`, or the endpoint the
   user set in "Scan for missing funds") about its own unconfirmed
   transactions by transaction ID, and asks the asset indexers about
   DigiAsset transactions, outputs and asset IDs. No address is sent
   automatically. On the user's tap only, "Scan for missing funds",
   "Recover funds", the restore's optional check and the quick start send
   addresses, which links them to each other and, without Tor, to an IP
   address. The full list is in
   [network-destinations.md](network-destinations.md).
9. **Biometric unlock is always on where a strong biometric is enrolled**
   (public issue #217). The setup choice is not stored, the Security
   settings switch is display only, a newly enrolled fingerprint or face
   is accepted, and the prompt's result is not bound to a Keystore key. A
   biometric works during a wrong-PIN cooldown and resets the wrong-PIN
   count. Removing biometrics from the device is the only way to turn it
   off today.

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
- 2026-12-31 (4.1.6 true-up): checkpoint enforcement, auth-binding, the
  PIN store, the lost-PIN rule, the update check and the signing key
  stated as they ship; the direct fallback when Tor fails stated plainly;
  risks 8 (lookups) and 9 (biometrics) added. Of the risks an earlier
  line here expected "Phase 2" to close: 3 is closed; 1, 4, 5 and 6 are
  reduced to the residuals above.
