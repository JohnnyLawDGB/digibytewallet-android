# HoldFast Wallet — Test Suite

**Branch:** `develop` (the integration branch). The app version is in `app/build.gradle.kts`.
**Counts below were taken on 2026-12-02 at `develop` `5fa52a8f9` (4.1.5).** They drift. Re-derive them (`find … -name '*Test.kt'`, `grep -c '@Test'`, `./scripts/run-host-kats.sh --list`) before quoting them.
**Test devices:** Samsung SM-N950U (Galaxy Note 8, Android 9, API 28) and Moto G 5G take debug builds. Galaxy S25 Ultra (Android 15, API 35, 16 KB page size) takes release-signed builds only. The pre-publish suite runs on emulators only (AVDs `dgb-test-api28/33/34/35`).

This document says what tests exist and how to run them. It is not a pass/fail report for any build. A "KAT" is a known-answer test: a small C program that checks the real core sources against fixed answers.

## Test tiers at a glance

| Tier | Location | Files | `@Test` methods | Runs on |
|------|----------|-------|-----------------|---------|
| JVM unit tests | `app/src/test`, `core/src/test` | 485 | 3,921 | Host JVM; CI |
| Security subset of the above | `core/src/test/.../core/security` | 20 | 223 | Host JVM; CI |
| Instrumented tests | `core/src/androidTest`, `native/src/androidTest` | 32 | 151 | Device or emulator. **No CI job runs these** (CI only compiles `core`'s) |
| Native host KATs | `native/src/test/host` | 253 suites | C, exit 0 or 1 | Host with clang; CI in 8 shards |
| Pre-publish suite | `scripts/pre-publish-test.sh` | 8 scenarios (A to H) | UI on an emulator | Emulators, API 28/33/34/35 |

## JVM unit tests (host, no device)

```bash
# core, and both app flavours (the root-level testMainnetDebugUnitTest skips :app)
./gradlew :core:testMainnetDebugUnitTest :app:testMainnetPlayDebugUnitTest :app:testMainnetSideloadDebugUnitTest
```

485 test files, 3,921 `@Test` methods: `app/src/test` (177 files, 1,128) and `core/src/test` (308 files, 2,793). Areas include:

- **DigiAsset v2**: decoder, encoder, decoder fuzz, asset rules, coin selector, history backfill
- **IPFS and metadata**: CID verifier, IPFS client, metadata sanitising
- **Recovery and sweep**: derivation vectors, foreign-seed sweep selection, sweep destination, outcome and inputs
- **Wallet core**: BIP84 derivation, coin selection, price provider, reconciler, wallet stores and the wipe
- **Sync and network policy**: sync frontier, BIP158 watchdog policy, peer policy, seeder pools, custom node, Dandelion, Tor
- **UI logic and gates**: DigiDollar format and send validation, the locale gates (`ui/locale/`), the Market navigation policy, the restore nudge
- **Security**: see below

The list is not complete. List the directories for the rest.

## Security suite (a subset of the unit tests)

```bash
./gradlew :core:testMainnetDebugUnitTest --tests "*.security.*"
```

It lives in `core/src/test/java/app/aroundtheblock/wallet/core/security/` (20 files on 2026-12-02). Five of them, as examples:

| Test class | Coverage |
|------------|---------|
| `NativeMemorySecurityTest` | C `secure_zero`, `BRKeyClean`, `g_seed` encapsulation |
| `SeedIsolationTest` | No JNI method returns seed or key material |
| `ManifestSecurityTest` | `allowBackup=false`, no exported components, minimal permissions |
| `NetworkLeakTest` | No seed reference in HTTP, WebSocket or JSON code paths |
| `PinRateLimitTest` | PIN attempt counter and lockout schedule |

Others cover seed-key binding, the PIN store and its migration, log redaction and the Hub token store.

## Instrumented tests (device or emulator)

They need a connected device or emulator (`adb devices`). 32 files, 151 `@Test` methods. No CI job runs them; CI only compiles `core`'s (`:core:compileMainnetDebugAndroidTestKotlin`).

- `core/src/androidTest` (16 files, 105 methods): Room migrations, DAOs, `KeyStoreManager`, `PinManager` and more
- `native/src/androidTest` (16 files, 46 methods): the JNI bridge, legacy sweep, Taproot, Universal Restore, peer

## Native host KATs (C, on the host with clang)

Each suite is a directory under `native/src/test/host/` that compiles the real submodule C sources and exits `0` on all-pass.

```bash
./scripts/run-host-kats.sh              # every suite
./scripts/run-host-kats.sh bip340_kat   # one suite by name
./scripts/run-host-kats.sh --list       # the list
```

CI runs every suite in 8 parallel shards (`.github/kat-shards/`). The `build` job fails unless the suites that passed are exactly the planned list. `CLAUDE.md` ("CI") says how the shards are planned.

**253 suites on 2026-12-02.** A sample by area:

- **Address and bech32**: `bech32m_kat`, `taproot_addr_kat`
- **Taproot, BIP-340/341**: `bip340_kat`, `bip341_sighash_kat`, `bip341_sign_kat`, `bip341_signtx_kat`
- **BIP-86 key derivation**: `bip86_derivation_kat`, `bip86_privkey_kat`
- **Compact filters (BIP157/158)**: `cf_confirm_kat`, `cf_gate_kat`, `gcs_match_kat`
- **Peer and network**: `peer_keepalive_kat`, `peer_penalty_kat`, `network_switch_kat`, `watched_addr_kat`, `seeder_peers_kat`
- **DigiDollar**: `digidollar_addr_encode_kat`, `digidollar_decode_kat`, `digidollar_send_kat`, `digidollar_realtx_kat`, `digidollar_wallet_kat`
- **Added for 4.1.6 so far**: `send_gate_kat`, `unconfirmed_ancestry_kat`, `wallet_trees_frozen_kat`, `account_trees_kat`

## Pre-publish suite (emulators, API 28/33/34/35)

```bash
./scripts/pre-publish-test.sh              # all API levels
./scripts/pre-publish-test.sh 33           # only API 33
./scripts/pre-publish-test.sh 33 --skip-build
./scripts/pre-publish-test.sh --test D     # single scenario
```

Results are written to `test-results/<timestamp>.txt`. Each scenario ends PASS, FAIL or SKIP with a reason. `Overall: PASS` exits 0, `INCOMPLETE` (a skipped scenario) exits 2, `FAIL` exits 1. `--self-test` and `PREPUB_SABOTAGE=<letter>` check that the suite itself can fail.

| Scenario | Title |
|----------|-------|
| A | Fresh install, no lock screen |
| B | Fresh install, with lock screen |
| C | Upgrade from previous version (`test-fixtures/previous-release.apk`) |
| D | Wallet creation flow |
| E | Wallet recovery flow |
| F | Sync without ANR (compact-filter sync) |
| G | Send transaction: no coins are sent; an empty, synced wallet is refused |
| H | 60-second soak: same process, still the foreground window |

What each scenario asserts is in the header of `scripts/pre-publish-test.sh`. That header is the one description.

The suite must pass before any release. It runs the debug build on emulators and sends no coins. The funded upgrade test and the release-signed build are separate gates ([RELEASING.md](RELEASING.md) §4). Two more scenarios are planned for 4.1.6 and not written yet: I (Coinomi-compatible sign-in) and J (the older key trees).

## Static analysis (MobSF)

MobSF scorecards: `security/reports/mobsf-scorecard-v<version>.json` (the newest on 2026-12-02 is v4.0.76).

Baseline expectations: 0 trackers; the secrets flagged are only secp256k1 curve constants and localisation strings; backup disabled; cleartext traffic disabled.

## Security audit

The authoritative audit is **`security/AUDIT-SUMMARY.md`**. `CLAUDE.md` ("Security Audit") carries the current one-line disposition of each CRITICAL finding. Do not keep another copy of the finding statuses here. In short, on 2026-12-02:

- **CRITICAL-1**: both halves closed. PIN rate-limit: v3.10.35. Keystore user-auth binding: v4.0.77 (`SeedKeyBinding`, 300-second window), bound from wallet creation since 4.1.4. Residual: a device with no secure lock screen keeps the unbound key, and inside the window a compromised app process can still decrypt the seed.
- **CRITICAL-2**: resolved (`g_seed` is `static` to `jni_wallet.c`, behind an accessor API).
- **CRITICAL-3**: resolved (`loadSeed()` returns a `ByteArray` that is zeroed after use).
- **CRITICAL-4**: resolved (callback domain validation). Residual: the shared `m/0'/0/0` identity signs only for `digiscope.me` and `api.digiscope.me` since 4.1.5, and every other site has its own key. The residual is linkability across those two hosts, not key exposure.

A bug bounty programme (up to 100,000 DGB) covers the one target version named at the top of [BUG-BOUNTY.md](BUG-BOUNTY.md). Report to `security@aroundtheblock.us`.
