# Threat Model

The short form, last checked against the code of 4.1.6 (2026-12-31). The detailed one, with adversaries, the network
layer and the numbered residual risks, is [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md).

## Assets Protected
- BIP39 seed phrase (master secret)
- Derived private keys
- Transaction history and UTXO set
- User's IP address linkage to transactions

## Threats Resisted

### Device Theft (locked device)
- Seed encrypted with AES-256-GCM via AndroidKeyStore, hardware-backed where the device provides it; `KeyInfo.isInsideSecureHardware` is probed and logged at key creation, not enforced (a software-only Keystore still gets a key)
- The key that seals the seed needs device authentication within the last 300 seconds, where the device has a secure lock screen (shipped v4.0.77; bound from wallet creation since 4.1.4). A device with no lock screen keeps an unbound key and the app warns about it. A record sealed before the bound key existed moves at a later unlock; Settings → Security, "Wallet key", shows whether it has. Spec: `docs/specs/keystore-auth-binding.md`
- PIN required (Argon2id hashed, 600k PBKDF2 iterations fallback); rate-limited (3 free attempts, then 1/5/30/60-minute cooldowns, backward-clock guard)
- Biometric unlock is a gate in the app's screens only: the prompt's result is not tied to a Keystore key. See "Biometric unlock" under "Threats NOT Resisted"
- Lock: immediate on background (`MainActivity.onStop()` → `lockUi()`), enforced by a reactive re-route to the PIN screen whenever the wallet state flips to Locked (`AppNavigation` + `LockGatePolicy`), plus an in-foreground inactivity timeout honouring the Security-settings value (as of the 2026-08-30 follow-ups). A DigiAsset's video or song that is playing counts as use (4.1.7, owner 2026-12-31): an untouched phone can then stay unlocked for 30 minutes plus that timeout. It shows balances and history; spending asks for the PIN or biometric as always
- Spend gate (as of the 2026-08-30 follow-ups): in-app PIN or biometric before DGB / DigiDollar / DigiAsset sends, cancelling a send, Digi-ID approve, foreign-seed sweeps, Hub quickLogin and own-node pairing — unlocking the app does not by itself authorise a spend
- Lost PIN (since 4.1.6): with a wallet stored and no PIN, a new PIN can be set only after a stored wallet's recovery phrase has been entered. A PIN store that cannot be read is treated as a PIN that is set, never as "no PIN". A first-run restore stores its PIN before it writes the wallet, so a stop part-way leaves no wallet without a PIN
- The seed key is NOT invalidated when a new biometric is enrolled: it is a time-window key that also accepts the device's PIN, pattern or password, and Android applies enrolment invalidation only to keys that need authentication on every use. Removing the device's lock screen does invalidate it; the wallet is then restored from its phrase

### Man-in-the-Middle
- TLS 1.2+ enforced (cleartext blocked via network security config)
- Certificate pinning (the issuer's roots) for `api.digiscope.me` and for DigiStamp's two hosts, `assets.digistamp.co` and `id.digistamp.co`. Other hosts get ordinary TLS validation
- SPV peer connections are protocol-level (no TLS, but transaction integrity is cryptographic)

### Malicious Peers / Eclipse Attack
- At most 8 peers (`PEER_MAX_CONNECTIONS`): a short built-in list first, then the seeder's list and the DNS seeds. The lists are in [docs/network-destinations.md](docs/network-destinations.md)
- No address data is sent to peers: compact filters (BIP157/158) only, bloom filters were removed in v4.0.0
- The filter-header chain is checked against checkpoints compiled into the app, and a batch that disagrees with one is rejected; above the newest checkpoint it is cross-checked between peers
- Every block fetched is checked against its header's merkle root (CVE-2012-2459 protected)
- Choosing between competing chains by accumulated work is not done yet ("Chain trust" in [BUG-BOUNTY.md](BUG-BOUNTY.md), known issues)

### Supply Chain Attack
- One release key signs every build (Play and sideload); installs are verified by its
  signing certificate SHA-256, and sideload APKs also by the release's `SHA256SUMS`
  (Play installs are split APKs, checked by certificate only) — see [VERIFICATION.md](VERIFICATION.md)
- No third-party build attestations are published; a source build cannot reproduce the published APK
- Release builds are R8-minified and obfuscated; each release keeps its `mapping.txt` (RELEASING.md)
- Pinned dependencies with hash verification
- No proprietary dependencies (no Play Services, Firebase, Crashlytics)

### Key Extraction via App
- Raw keys never cross JNI boundary during normal operation (the recovery phrase does, as bytes, when a wallet is opened)
- C core zeros key material after use (secure_zero)
- FLAG_SECURE on seed display screens
- No clipboard for seed phrases
- No analytics, telemetry, or crash reporting that could leak keys

## Threats NOT Resisted

### Compromised OS Kernel
A compromised Android OS can read any process memory including the C core's key storage.

### Nation-State Physical Access (Unlocked Device)
If an attacker has physical access to an unlocked device, they can extract keys.

### Compromised Build Environment
If Docker itself or the base Ubuntu image is compromised, builds are compromised. Not mitigated by attestation: none is published. Releases are built and signed on the publisher's machine ([RELEASING.md](RELEASING.md)), and users verify the signing certificate ([VERIFICATION.md](VERIFICATION.md)).

### Malicious IME / accessibility service during phrase entry
A user-installed keyboard or accessibility service can observe the recovery phrase and passphrase as they are typed. Bounded, not eliminated: `FLAG_SECURE` on the entry screens (no screenshots/screen-share) and a password-type IME (no learning, no suggestions) as of the 2026-08-30 follow-ups. Only a system keyboard the user trusts closes this fully; the app cannot pick the keyboard for them.

### Biometric unlock (public issue #217)
Since 4.1.7 the choice made at setup is stored and honoured, and the switch in Security settings works. A biometric does nothing during a wrong-PIN cooldown, clears no count, and only lifts the lock over a wallet the PIN has already opened since the app started. Anyone whose fingerprint or face is enrolled on the device, later enrolments included, can still do that and approve a send; the unlock rests on the prompt's answer, not on a key.

One exception: after the update from 4.1.6, **until the PIN is first entered**, a biometric that was on opens the wallet as it did in 4.1.6, and can also be used to choose a new PIN. It ends for good with the first right PIN ([spec](docs/specs/pin-layer-seed-encryption.md), decisions 9 and 11). In 4.1.6 and earlier the choice at setup was not stored, the switch could not be turned off, a biometric worked during a cooldown and a successful one cleared the count. Status: [issue #217](https://github.com/JohnnyLawDGB/digibytewallet-android/issues/217).

### Tor failing
Tor is optional and off by default. **If Tor is on and fails, the wallet falls back to direct connections**, for peers and for its own web requests, after raising a "Tor unavailable" banner. Peers and servers then see the device's IP address. There is no setting that keeps the wallet offline instead. The in-app Market and links opened in the browser never go through Tor.

### Lost-PIN branch (accepted residual, 2026-08-30; closed in 4.1.6)
History. Since 4.1.6 this state asks for a stored wallet's recovery phrase first, and a PIN store that cannot be read no longer counts as "no PIN". What follows describes the versions before that.

If no PIN hash is on disk the app routes to PIN setup over the existing seed rather than demanding the seed phrase. An attacker reaches that state only by deleting `dgb_pin_store`, which on release builds needs root: `isDebuggable=false` kills `run-as`, `allowBackup=false` kills `adb backup`, and `dataExtractionRules` exclude the store from cloud backup and device transfer. Root already defeats every control above. The same branch is also reachable without an attacker: `AppNavigation` treats any exception from `pinManager.hasPin()` as "no PIN" (`AppNavigation.kt` `hasPin` try/catch), so a Keystore eviction of the `dgb_pin_store` master key (OEM keystore reset) while the seed alias survives routes to PIN setup over the live seed — a device-fault availability path, not an attacker-reachable one. Both are recorded rather than closed.

### Compromised app process
Code running inside the app's process can decrypt the seed without the app's PIN: at any time on a device with no secure lock screen or while the record has not moved to the bound key yet, and otherwise within 300 seconds of a device unlock. The app's PIN and biometric are checks in the app, not part of the key.

## Trust Boundaries

| Boundary | Trusted | Untrusted |
|----------|---------|-----------|
| Cryptography | C core (secp256k1, BIP32/39), Android Keystore | Managed-code crypto |
| Network | None — all peers untrusted | SPV peers, DNS seeds, IPFS gateways |
| Storage | SQLCipher-encrypted Room DB, Keystore-backed keys | Cleartext files |
| Backend | DigiScope API for the Hub, the peer list and lookups (cert-pinned). Its answers never sign or move coins, but a lookup shows it transaction IDs or addresses | Third-party price APIs |
