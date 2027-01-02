# CLAUDE.md — DigiByte Android Wallet

## Project Overview

Full Kotlin rewrite of the DigiByte Android SPV wallet. Jetpack Compose UI, C native core via JNI, hardware-backed security, DigiAssets v2 (detection), Digi-ID, Community Hub.

**Repo:** `JohnnyLawDGB/digibytewallet-android`
**Branch:** `develop`: the default branch, and since 2026-10-11 it builds **HoldFast Wallet (`app.aroundtheblock.wallet`)**, the product that ships (formerly "ATB Wallet for DigiByte" and "DigiByte Mobile": same package, same key; `README.md` has the name history). io.digibyte was retired at v4.0.87.2 and receives nothing. `phase1-modernization` is frozen at v3.9.2: do not work from it.

> **Releasing: read [`RELEASING.md`](RELEASING.md).** Releases are **not** tag-driven and never
> built in CI: `scripts/build-release.sh` builds and signs them on the owner's machine, because the
> release key is also Play's app-signing key. Until 2026-10-11 `develop` still built io.digibyte
> while the shipping app lived only on release branches; `RELEASING.md` §0 says how not to repeat it.

> **Merging and subagents: read [`docs/development-process.md`](docs/development-process.md).**
> Since 2026-10-26 an independent agent review plus green CI stand in for Mark's review of a PR
> into `develop` (core, Android, iOS). Releases, force-pushes, security decisions and private
> advisories stay his. That file is the one copy of the rule; do not restate it here.
**Version:** v4.1.6 (versionCode 40106)  _(source of truth: `app/build.gradle.kts` `versionName`/`versionCode` — bump there on release and mirror here)_
**Test devices:** Samsung SM-N950U (Galaxy Note 8, Android 9, API 28) and Moto G 5G: both take debug builds and are driven over adb. Galaxy S25 Ultra (Android 15, API 35) for 16 KB page-size / modern-API coverage: **release-signed builds only, never a debug build, never driven by an agent**

## Module Structure

```
app/     — Android app (Compose UI, navigation, services, DI)
core/    — Business logic (wallet, assets, IPFS, Digi-ID, security, Hub client)
native/  — C core + JNI bridge (SPV, crypto, secp256k1)
game/    — DigiRunner sync mini-game (standalone, no core dependency)
```

## Build & Deploy

```bash
# Build the debug APK (sideload flavour: the one the pre-publish suite and the test devices use)
./gradlew :app:assembleMainnetSideloadDebug

# Both distribution flavours, as CI does
./gradlew :app:assembleMainnetSideloadDebug :app:assembleMainnetPlayDebug

# Deploy to a connected test device
adb install -r app/build/outputs/apk/mainnetSideload/debug/app-mainnet-sideload-debug.apk

# Run all tests (name both app flavours: the root-level testMainnetDebugUnitTest skips :app)
./gradlew :core:testMainnetDebugUnitTest :app:testMainnetPlayDebugUnitTest :app:testMainnetSideloadDebugUnitTest

# Run security tests only
./gradlew :core:testMainnetDebugUnitTest --tests "*.security.*"

# Run pre-publish test suite (API 28/33/34/35)
./scripts/pre-publish-test.sh

# Run pre-publish on single API level
./scripts/pre-publish-test.sh 33 --skip-build

# Native rebuild (after C changes)
./gradlew :native:assembleMainnetDebug :app:assembleMainnetSideloadDebug
```

The app has two flavour dimensions since the Play/Sideload split (`app/build.gradle.kts`: `network` × `distribution`), so its variants are `mainnetSideloadDebug` and `mainnetPlayDebug`: there is no `:app:assembleMainnetDebug` and no `apk/mainnet/debug/` directory *(corrected 2026-12-02, CLAUDE-MD-BUILD-CMD; this section named both until then)*. `:native`, `:core` and `:game` have `network` only. Release outputs come from `scripts/build-release.sh`, never from here.

## Key Architecture Decisions

### Seed Security (CRITICAL-2/3 Remediated)
- Seed encrypted with AES-256-GCM via Android Keystore (hardware-backed)
- Per-wallet Keystore aliases: `dgb_wallet_master_<id>` (+ `_v2`); the legacy wallet's stay unsuffixed. Seed records are `dgb_wallet_seed_<id>` (legacy unsuffixed)
- **The seed key is bound to device authentication wherever the device allows it (shipped v4.0.77).** `KeyStoreManager` wraps the seed under a second, auth-bound key (alias suffix `_v2`): `setUserAuthenticationRequired(true)` with a `SEED_KEY_AUTH_WINDOW_SECS` = 300 s window — `setUserAuthenticationParameters(DEVICE_CREDENTIAL | BIOMETRIC_STRONG)` on API 30+, validity-duration on API 26–29. The whole policy is one pure function, `seedKeyBindingFor(apiLevel, deviceSecure)` in `SeedKeyBinding.kt`, because the first attempt crashed three ways (API 28 encrypt-before-auth, API 33 keygen with no lock screen, API 35 auth-state inconsistency). A device with **no secure lock screen** gets `SeedKeyBinding.NONE` and keeps the unbound key. Outside the window callers get `KeystoreUserAuthRequiredException` — prompt and retry, never a crash; removing the lock screen invalidates the key for good (`KeystoreKeyInvalidatedException` → restore from the phrase). The app's own PIN lock is enforced on top. Spec: `docs/specs/keystore-auth-binding.md`
- **KS-BIND: a new create or restore is bound from creation**, not only by the later unlock-time migration. The record-writing step (PIN setup, after the PIN, for a create and, since RESTORE-PIN-FIRST, a restore) hands `OnboardingViewModel` a prompt, and the ViewModel runs `prepareSeedKeyThenPrompt` (core, one copy) and the write in one `viewModelScope` coroutine: a probe of the `_v2` key, and ONE device-credential prompt only if the 300 s window has lapsed; anything else falls back to the legacy key, never blocking onboarding. The record is sealed before the native create/restore, right after the probe. Security settings shows a "Wallet key" status line (`seedKeyStatusFor`), which asks the KEY as well as the record, so a bound record whose key no longer opens reads LOCK_REMOVED, and one whose key cannot be asked shows nothing (UNCHECKED), never BOUND. A device with no lock screen is warned at setup and at every cold start until it has one (KS-LOCK-WARN: "Not now" lasts one process, "Set a screen lock" opens Android's settings and the open wallet's key is bound on return; warn, not require: owner decision 2026-12-24). Spec: the KS-BIND section of `docs/specs/keystore-auth-binding.md`
- **PIN-LAYER (4.1.7):** inside the Keystore's seal the seed is sealed again under a data key only the PIN opens (Argon2id). A fingerprint never opens a layered record, only the lock over a seed already open in the process (and, until the PIN is first entered after the update from 4.1.6, a plain record). A right PIN whose key step fails answers `KeyNotReady` ("try again"), never success and never "restore"; a key is proven (stored, read back, opened) before anything relies on it. States, several wallets, "Forgot PIN?" and the limits: `docs/specs/pin-layer-seed-encryption.md`; do not restate them here
- `loadSeed()` returns `ByteArray` (not String) — on the load/restore/sign path the mnemonic never becomes an immutable JVM heap object. Scope is that path only: generation (`generateMnemonic` returns a `jstring`), onboarding display and the seed-view screen still hold Strings — recorded as AUDIT-SUMMARY P2
- `createWalletFromBytes` / `recoverWalletFromBytes` JNI accept `jbyteArray` with `secure_zero()` on C stack
- `g_seed` is `static` to `jni_wallet.c` — accessor API (`seed_sign_transaction`, `seed_derive_key`) prevents direct access from other compilation units
- `ByteArray.fill(0)` in `finally` blocks on all seed paths
- Security tests under `core/src/test/java/app/aroundtheblock/wallet/core/security/` verify these properties (count from the test-results XML, not from here)
- **Lock + spend gate (2026-08-30 follow-ups):** `MainActivity.onStop()` locks immediately; `AppNavigation` re-routes to `unlock` whenever `LockGatePolicy.shouldRouteToUnlock` says the state is Locked with a PIN present (the warm-resume bypass fix); an in-foreground inactivity timer honours the Security-settings timeout. Separately, every spend-class action (DGB/DD/asset send, Digi-ID approve, sweep, Hub quickLogin, node pairing) requires the in-app PIN or biometric at the moment of action

- **Compact-filters-only sync (`NativeBridge.SyncMode`, `syncModeFor` in `CustomNode.kt`):** the wallet ALWAYS runs BIP157/158 compact filters. `syncModeFor(...)` unconditionally returns `COMPACT_FILTERS_ONLY` and ignores the stored `dgb_settings/sync_mode` pref; the old Sync Mode toggle/screen (`SyncModeScreen.kt`) is removed. Bloom (BIP37) is gone as a data path — no `filterload` ever goes on the wire, so the wallet's address set never leaves the device. **Bloom (BIP37) was fully EXCISED in v4.0.0 — BIP157/158 compact filters are the ONLY sync path.** `BRBloomFilter.c/.h`, the filterload/filteradd/merkleblock-message handlers, the bloom filter loader, and the `fallbackToBloom` path are all deleted; the `SyncMode` enum keeps its 3 values as an ABI constant but `COMPACT_FILTERS_ONLY` is the only reachable mode. The address set can never leave the device under any condition. The sovereign fallback is the user's own node (own-node CF pairing), not bloom.
- **BIP157/158 compact filters (shipped v3.5.39):** native GCS decoder + `cfheaders`/`cfilter` wire handlers + filter-header chain persistence. `cf_birth_height` (`dgb_settings`) bounds the scan.
- **BIP158 watchdog (`SyncService.startBip158Watchdog`, `BIP158_FALLBACK_TIMEOUT_MS = 120s`):** if the cfheaders chain stalls, its only recovery is a one-time chain re-anchor at the block floor (`reanchorCompactFilterChainAtFloor`) — it NEVER degrades to bloom (every former bloom-fallback branch now stays on filters). Testnet26 and a configured own-node likewise force CF-only.
- **Peer discovery:** the 10 hardcoded compact-filter peers (`MAINNET_PRIORITY_PEER_IPS`, `native/src/main/jni/bridge/jni_peer.c`; the DigiScope server's address was removed 2026-12-20, when that server was replaced; `162.141.142.246` and `216.36.5.43` were added 2026-12-24, and six that had stopped answering were removed 2026-12-26; `peer_canon_kat` holds it equal to the core's `BRPeerCanon.h`) are added on sync start, then the cached answer of the capability-aware seeder `api.digiscope.me/api/peers`. Two caches: `dgb_filter_peers` (the validated filter list) and `dgb_bloom_peers` (the general pool; a name from before BIP158, and every peer in it is dialled as a compact-filter peer). **SEEDER-PEER-CAP (#315, 2026-11-29):** three limits bound what a seeder can add: the peers one answer contributes (`BR_SEEDER_MAX_PEERS`), the peers a cached pool holds (`BR_SEEDER_POOL_MAX_PEERS`, `SeederPools.merged`) and the saved peers (`SAVED_PEERS_MAX_COUNT`, `bridge/saved_peers_deserialize.h`). The values are the constants'; the seeder ones are the core's `BRSeederPeers.h`. They are not repeated here. Gates: `seeder_peers_kat`, `SeederPoolsTest`. Native `PEER_MAX_CONNECTIONS = 8`. The peer count the wallet shows is the handshaken one (`NativeBridge.getHandshakedPeerCount`, PEER-COUNT-HANDSHAKED, #306; `ShownPeerCountSourceGateTest`); `getPeerCount` also counts peers still dialling.
- **Dandelion++ (opt-in, default OFF):** stem submission to a seeder-tagged peer with Kotlin embargo→fluff fallback. Toggle in Settings → Network Info (`Broadcaster` + `SyncService.injectDandelionPeers`).
- **Tor transport (opt-in, default OFF):** no-exec/dlopen kmp-tor, SOCKS5 into the C core (routing fixed v3.7.5, `SafeSocks=0`). Advanced toggle in Settings → Network Info.
- Rescan (`BRPeerManagerRescan`: `NativeBridge.rescan`, and once after the first sync in `bridge_syncStopped`) moves the tip back (to the manager's start block, or to a checkpoint at least a week older than the wallet's first key) if it still holds that block (a wallet that has scanned to the tip has pruned it: then nothing is fetched) and picks a **new download peer**. It does **not** pin a peer: `BRPeerManagerSetFixedPeer` has no production caller, and `jni_peer.c` says not to use it. The pin production does use is another API, `NativeBridge.setPinnedPeer` (`BRPeerManagerSetPinnedPeer`): own-node pairing, and the tip-stall and BIP158 watchdogs, which pin a filter peer from the seeder's list on a stall. No rescan path calls it. *(Corrected 2026-11-19: this line used to say rescan locks to the priority peer.)*
- `isWalletLoaded()` JNI prevents wallet double-free on unlock; `hasReachedSynced` initialized from persisted `has_synced` flag.
- **Service lifecycle:** SyncService drops the foreground notification after sync; peers stay connected while the app is open. WorkManager SyncWorker does 30-second catch-ups every 15 min when backgrounded.

### Peer discovery + sync-loop lifecycle (CANONICAL infra design — do NOT re-derive)
The wallet keeps re-hitting the same "won't sync / no confirms for days" class. The intended design and the failure modes, pinned so they persist:
- **Peer tiering (the canon):** the wallet's ONLY good CF peers are, in order: (1) the **10 hardcoded CF oracle nodes** in `MAINNET_PRIORITY_PEER_IPS` (`native/src/main/jni/bridge/jni_peer.c`, `MAINNET_PRIORITY_PEER_SERVICES` requires COMPACT_FILTERS): the **CANON**; (2) the capability-aware **seeder crawler** `api.digiscope.me/api/peers` (returns filter-validated `/9.26.4/` peers, uptime/composite-scored): the **FALLBACK only when the canon fails**. The general DHT/addr-relayed pool is **JUNK** (old `/7.17//8.22/` nodes tens-of-thousands of blocks behind → rejected `node isn't synced`; non-SPV `/8.26/` → `doesn't support SPV mode`). **The wallet must PREFER/PIN the canon and NOT roam the junk pool.** Today it injects the canon + seeder but ALSO dials the junk pool and roams without pinning: the gap behind fragile real-time sync. *(Corrected 2026-11-19: rescan does not pin. `BRPeerManagerSetFixedPeer` has no production caller. What a rescan does is move the tip back and swap the download peer, so "rescan is robust because it pins" has not been the mechanism since v3.0.3 (`ee73cdcef` removed that pin). The watchdogs do pin a filter peer on a stall (`setPinnedPeer`), so "roams without pinning" above is stale too.)*
- **Sync-loop lifecycle:** the SPV loop runs in `SyncService` `serviceScope`. It MUST survive OS background-freeze (**Doze / Samsung One UI / Pixel aggressive battery mgmt**) and **REVIVE on foreground/screen-on**. A foreground `SyncService` whose loop DIED (`dumpsys` shows `isForeground=true` but `lastActivity` minutes stale, 0 peers, `bread` silent) = the **0-peer dead wedge**. Device-specific by design: aggressive-OS devices (Ultra One UI, Pixel 7 Android 17) freeze hardest; "stable on other devices" just means those don't freeze.
- **Three wedge classes**, all presenting as "stuck sync": **(a) peer-quality roaming** — no filter peer held because the canon isn't pinned; **(b) dead-branch/orphan tip** — a multi-algo (~15s) reorg lands the tip on an abandoned fork; the wallet then rejects canonical peers as `node isn't synced` (its dead-tip height ≥ theirs). Recovery is REACTIVE (v4.0.5 orphan re-anchor + v4.0.14 tip-stall watchdog); **(c) 0-peer dead loop** — OS freeze kills the loop, the foreground service doesn't revive it. **Rescan cures (a)+(b)** (the mechanism is known for (b) only: the tip moves back to a floor and the chain is fetched again. For (a) none is established; it was attributed to a pin that does not exist, see the correction above); **force-stop cures (c)**. The durable fixes: pin-the-canon peer selection (a), resume-time loop revival (c).

- **Recreate must resume near tip (FIXED v4.0.40 — do NOT reintroduce).** Every recovery path used to call `forceReconnect()` + `startSync()`, which rebuilds the manager from the **stale cold-start `g_savedBlocks`** — loaded once at launch, never refreshed — flooring `manager->lastBlock` to the birth checkpoint and re-arming auto-fetch at `cf_birth_height`. Measured: 24,052,509 → 22,650,000 and ~6h to climb back. The fix is ordering plus retention, and all three parts are load-bearing: **(1)** refresh the near-tip window BEFORE the rebuild consumes it and restore the CF ledger AFTER the new manager exists (`core/sync/RecreateSequence`); **(2)** routine recovery keeps the scan ledger — only `FILTER_CHAIN_CORRUPT` / `SCAN_LEDGER_CORRUPT` / `WALLET_RESET` may drop it (`core/sync/CfRecoveryPolicy`); **(3)** flush the live block window and ledger to disk BEFORE the teardown, since both restore steps read the last *persisted* snapshot (`flushLiveStateBeforeRecreate`). Parts 1+2 alone leave a one-save-interval give-back charged on every recovery. Any new recovery path must go through `recreatePeerManagerResumingNearTip()`.
- **The saved block window is held at the filter scan (CATCHUP-KILLED-RESCAN).** It is the newest 32,768 headers, unless the scan is too far behind for those to reach it: then it is the 32,768 from just under the scan, and the headers above are fetched again after a restart. A window that does not reach the scan costs a rebuild from birth at the next start (`HEADER_WINDOW_MISSING`) and an abandoned band at a recreate. The header lead can outgrow the convoy's 30,000 because the tip-stall re-request is not paced. Core: `_BRPeerManagerSaveWindowTopLocked`; gate: `cf_catchup_window_kat`.

### Restoring a phrase from another wallet app (shipped in 4.1.6)
- **RESTORE-PIN-FIRST (#363):** a first-run restore stores the app PIN before it writes the seed record, so no stop leaves a record without its PIN. Start on the date screen writes nothing; PIN setup runs the restore after the PIN, and `OnboardingViewModel.recoverWallet` refuses unless the flow holds the PIN. The restore clears no PIN and sets no lost-PIN mark. Note, crash table and the owner's questions: `docs/superpowers/specs/2026-12-24-restore-pin-first-note.md`.
- **RESTORE-WARN-SIGMA (#310, compact since #318):** every phrase-entry screen shows a warning above the word fields not to restore a phrase from the "DigiByte Wallet" app by Sigma Systems. The title is always visible; the body opens on a tap. `CompromisedSourceWarning` in `MnemonicInputScreen.kt`; gate `RestoreSourceWarningTest`.
- **SECURUS-MIGRATION (owner 2026-11-30; #319):** a wallet made by a restore that has synced and is empty gets a dismissible home card, "Restored, but no funds found?", which leads to Recover funds. The rule is one pure function, `RestoreNudge.of` (`app/.../ui/wallet/RestoreNudge.kt`); the stored answer is `dgb_restore_nudge` (see SharedPreferences Keys). **The card only offers.** The lookup stays opt-in; RF-SCAN-NOTICE (#329, 4.1.6) names the server and waits for a tap before the query runs. #319 also made the restore screen's text about other wallets (`restore_other_body`) name Securus.
- **KOMODO-PHRASE (4.1.7):** Komodo Wallet's one key is a hash of the phrase string, not a derivation path. Recover funds hands every step one **recovery secret** (BIP39 seed + phrase key, 96 bytes; 64 with a passphrase, and Komodo is then not looked up, and said so). The key is reached only through the core's `BRRecoveryInputKey`, never as a String. A sweep of more than 624 coins is split by the core's `BRLegacySweepPlan`, for every profile; one that fits is byte for byte as before. Design: `docs/superpowers/specs/2027-01-01-komodo-phrase-design.md`. Gates: `phrase_key_kat`, `sweep_plan_kat`.
- **Account trees (NATIVE-FOREIGN-FAMILIES; core #107 and #108, app #324, #326, #330, #331; shipped in 4.1.6):** a wallet made by a restore can carry two OPTIONAL key trees, `m/44'/20'/0'` (P2PKH, `D…`) and `m/49'/20'/0'` (P2SH-P2WPKH, `S…`), both under the `"Bitcoin seed"` root (`BRWalletOpenWithAccounts`, the `BR_WALLET_ACCOUNT_*` bits). The invariant: **with `watched_accounts` empty the wallet derives, watches, selects and signs exactly as 4.1.5 did** (`wallet_trees_frozen_kat`, next line); with it set, the trees' coins are credited, watched by compact filters and spent in place, change still goes to the wallet's own BIP84 chain and `BRWalletReceiveAddress` never returns an account address. The setting is add-only (no "off"), never set for a created wallet, and turned on only by the restore question's "Coinomi" or "Another wallet" or by Settings' row "Also look for coins from another wallet app"; no send starts while the trees' scan is owed (`AccountScan.sendWait`). Runs N1 to N9: `docs/RESTORE-VERIFICATION.md`. Design (with the owner's six decisions of 2026-12-01) and plan: `docs/superpowers/specs/2026-12-01-native-foreign-families-design.md` and `docs/superpowers/plans/2026-12-01-native-foreign-families-plan.md`. Do not restate them here. iOS: `docs/ios-port/native-foreign-families-handoff.md`.
- **`wallet_trees_frozen_kat` (#323): a diff to its `golden.txt` is a review stop, not a regeneration.** The file holds what a three-tree wallet derives, watches, selects and signs, generated at core `c8befcb` before any tree was added. A core change meant to be inert for a wallet opened the old way must leave the suite green with `golden.txt` unedited. Its ACCOUNTS ZERO arm opens the same wallets through `BRWalletOpenWithAccounts` with no bit set and must match the same file. The trees themselves are covered by `account_trees_kat` (#324).

### Localisation (every supported language — NOT optional per-change)
Any user-facing string ships in **every language in `AppLocale.SUPPORTED` in the same commit** — 13 today (en, hi, zh, ja, pt-BR, es, id, vi, tr, ru, de, fr, fil; French joined in v4.0.68). Count the list, not this sentence. English-first means broken in all the others until a user reports it screen by screen, which is exactly how the onboarding gaps were found.
- Keys live in `app/src/main/res/values*/strings_wallet.xml`, deliberately separate from the dead bread-wallet `strings.xml`.
- Locale dirs use **Android qualifiers, not BCP-47**: `values-b+pt+BR`, `values-b+fil`. The BCP-47 spelling compiles, ships, and never loads.
- Three places must agree: `AppLocale.SUPPORTED`, `xml/locales_config.xml`, `values-xx/`.
- Two gates in `app/src/test/java/app/aroundtheblock/wallet/ui/locale/`: `LocaleResourceParityTest` (a key missing from a language) and `OnboardingHardcodedStringTest` (a string never extracted — parity cannot see these, as there is no key to be missing). **Add each screen to `COVERED` as it is localised**; the gate only sees files listed there.
- Language picker: Settings → Appearance, and a `LanguageChip` on onboarding. The onboarding one is load-bearing — Settings sits behind wallet creation.
- Translations are machine-assisted and unreviewed; the picker says so. Seed-phrase and wallet-wipe warnings need a native speaker before they can be called done.

### Fee Structure
- Single default fee: `DEFAULT_FEE_PER_KB` (100 sat/byte) — DigiByte min relay fee
- Confirms in ~15 seconds (no fee market on DGB)
- Optional custom fee toggle — user enters total fee in DGB
- Warning system: amber for below relay minimum, red for zero fee

### Send gate and unconfirmed depth (TX-QUEUE, shipped in 4.1.6)
Design, owner decisions and the "As built" notes: `docs/superpowers/specs/2026-11-22-tx-queue-design.md`. Do not restate it here. In 4.1.6:
- **The send gate is LIVE (core #105; wired by app PR 4, #343).** `BRSendGate.h`: no new send starts while a send of this wallet has fewer than `BR_SEND_GATE_CONFIRMATIONS` (3) confirmations, or while the wallet's history is not complete. The bridge states a wallet's history (`BRWalletSetHistoryComplete` in `jni_peer.c`; `send_history_complete`, see SharedPreferences Keys). Gate: `send_gate_kat`.
- **LIVE: 24 generations (core #106, pinned by #321).** `BR_WALLET_MAX_UNCONFIRMED_ANCESTORS = 24` (`BRWallet.h`; it was a literal 25) is a DEPTH, not a count. Re-publishing an unconfirmed send publishes its unconfirmed ancestors first (`BRStrandedSend.h`: the ancestors-first plan, `BRStrandedPlanAddGroup`, called through `strandedSendGroup`; and the refusal hold, `jni_stranded_refusal.c`). Gate: `unconfirmed_ancestry_kat`.
- **All ten PRs shipped in 4.1.6**; the design's status table has the numbers.

### Defensive Startup
- The database opens through `core/db/DatabaseKeyProvisioner` (`WalletDatabaseOpener`). **Nothing deletes a database or a key outside the user's wipe:** a database that cannot be opened is set aside (`wallet.db.aside-<reason>-<time>`, companions alongside), a missing key, a temporary Keystore error, a wrong password and a corrupt file are told apart, and the database password is re-wrapped and verified under its own key (`dgb_db_passphrase`) before any older key is deleted. A Keystore that cannot answer gives that session a temporary in-memory database. The wipe removes every database file of every network, set-aside copies included. A verified wipe leaves no prefs file that a wipe made, this run or an earlier one that could not finish (WIPE-WRITES-NOTHING): no step commits to a store that holds nothing; a file a step did make is deleted and read back gone before the verdict; and the file of every store the wipe emptied is deleted and read back gone, whoever made it (the wipe keeps no list of what it made, it decides by what a store holds). One that will not go keeps the wipe unverified and the PIN in place, and never says the seed is still there. The Hub revoke reads the stored token where it is and does not build the Hub client (`StoredHubSessionRevoke`; `HubRevokeWiringGateTest`). The prefs files a verified wipe has written and left are exactly these: `dgb_price<net>` (gains the display currency when legacy's sync data held one, owner decision 2026-11-12); `dgb_settings` (device settings: one key is removed and the file kept); legacy's `dgb_hub_session`, only when it was already on the device (the token is removed, the keyset kept; the wipe never makes it); and the app module's two marks, `dgb_web_session_owner` (set to `wiped` by `IdentitySessionEraser`) and `dgb_erasure_owed` (written before the wipe starts, emptied when it verifies). Every other prefs store the wipe opens has no file afterwards. Files that are not prefs (the PIN store, the databases, WebView data) are outside this rule. The one list is the `WalletDataEraser` KDoc; `WipeWritesNothingTest` lists the data directory before and after. Wallet seed always preserved.
- Verbose logging at every init step: `adb logcat | grep AppModule`
- `fallbackToDestructiveMigration()` is still set on Room: it drops data on a downgrade or a missing migration (all steps 1→13 are registered today) — never ship a schema change without its migration

### Digi-ID
- Real BRKeyCompactSign signing (Bitcoin message signing protocol)
- Callback domain validated against URI host before POST
- HTTP (u=1) callbacks blocked entirely
- Certificate pinning enabled for api.digiscope.me: the issuer's roots only (`DigiScopePins`). Keys the old server used are refused by key on every client (`CompromisedKeys`, the shared client's hostname verifier; OkHttp runs no network interceptor for a WebSocket)
- An HTTP 503 to a sign-in reads "temporarily unavailable" at every site, and never ends a session; only a 401 does
- Response body and wallet address redacted from logs
- **Which key signs (Q4 A, 2026-11-10; #268; since COINOMI-DIGIID-APP A3 the core's choice):** the C core decides, in `BRDigiIdChooseIdentity` (`BRDigiId.h`), the one copy of the DigiScope list (`digiscope.me`, `api.digiscope.me`, matched exactly). The app passes each request's host and callback, from the one parse, and the wallet's two properties (`digiid_site_key_root`, `digiid_digiscope_identity` in its seed record), and the natives choose and sign in one call. A wallet on the upgrade row (every wallet today: `DIGIBYTE` + `SHARED`) signs DigiScope with the shared `m/0'/0/0` identity and every other host with its per-site SLIP-0013 identity, byte for byte as 4.1.5 did (`bridge_golden.txt`). This phone's login history decides nothing. One Kotlin file calls the Digi-ID natives, `core/…/digiid/DigiIdSigner.kt` (`IdentitySigningSitesGateTest`); DigiScope's request-less signatures (Hub quick login, chat posts, the chat's own address) go through `DigiScopeIdentity`, so a QR login and the Hub token are one account's. A Digi-ID property this build cannot read signs nothing and says so; an unreadable `watched_accounts` does not stop signing (`WalletIdentityStore.readSignIn`).
- **Coinomi-compatible sign-in:** designed in `docs/superpowers/specs/2026-11-17-coinomi-digiid-design.md`; the app build plan is `docs/superpowers/plans/2026-11-22-coinomi-digiid-steps2-3.md` (pieces A1 to A3, U1 to U3, T1). Done: step 1 in the core (`BRDigiIdRoot`), A0 (#305: `slip13_model.py`, `bridge_golden.txt` in `native/src/test/host/digiid_core_kat/`), and, merged (#337 to #339), A1 (the properties in the seed record), A2 (the choice-driven natives `digiIdSign`, `digiIdAddress`, `digiIdIdentityKind`, `isDigiScopeHost`) and A3 (every signer on them; `signMessage`, `signIdentityMessage`, `identityAddress` and the bridge's own SLIP-0013 code removed). What a user sees is merged (#346 to #348): U1 (the restore asks where the phrase is from and writes the row), U2 (Settings → Digi-ID, next line) and U3 (the approval screen's address row). Since U1 and U2 a restore answer or the Settings screen can set the properties; nothing else moves a wallet's identity. T1 (pre-publish scenario I) is built; the mule check against DigiScope (a quick login with the public test phrase restored as Coinomi) is pending DigiScope sign-in. iOS hand-off: `docs/handoffs/2026-12-24-coinomi-steps-2-3.md`. A 4.1.6 item.
- **Settings → Digi-ID (U2, gated):** per wallet, the switch "Coinomi-compatible sign-in" and the row "Site sign-in keys" (the app's own keys, named as the restore question names them, or Standard: the way back from a wrong restore answer; only while the switch is off, since the design names no `DIGIBYTE` + `SITE` pair). Each opens a dialog, then the spend gate's PIN or biometric, then one action that fails closed at each step (`core/digiid/CoinomiSignInChange`), where each sign-out runs exactly when the identity it was opened with changes: (1) only when the DigiScope identity changes (the switch always, the row never): this wallet's Hub session ended: socket closed, the token erased and read back, cached chat messages deleted, and from here the Hub client stores no token from any login; (2) only when the site-key root changes (the row always): the Market web session cleared and read back for both DigiStamp hosts (`MarketSessionEnd`); (3) the ONE commit (`WalletManager.setCoinomiSignIn` / `setSiteKeyRoot`); (4) when (1) ran and the commit landed, the Hub session is ended once more, as a second line only; (5) when (1) ran, the hold on logins is lifted, whatever happened. Every sign-out that decides anything comes before the commit; never reorder them. **The token erase never takes the store's in-memory view for the file** (`HubTokenStore.eraseLanded`, under `DigiScopeClient.logoutConfirmed`): whenever a store's file is on the device it writes a mark and then removes the token and the mark, two real changes that must each land, so a removal an earlier failed write left only in the view (an ordinary logout, a 401, another instance of the store) is still taken out of the file; a store with no file and no token is not written. A failed erase also stays owed until one lands, as a second line only. The wipe's `clear` / `clearConfirmed` are different functions on purpose: they write no mark, and remove one a failed erase left, in the same edit as the token. A property that cannot be read disables both controls and is never overwritten; `watched_accounts` is never touched.

### Market (DigiStamp, in a retained WebView)
- **No JavaScript bridge, ever** (`scripts/check-no-js-bridge.sh`, CI). The only channel from a page to the wallet is a navigation, decided by `DigistampNavigationPolicy` and turned into a native screen.
- **In-app origin = two exact hosts** (`DigistampUris.isInAppOrigin`): `assets.digistamp.co` (any path) and the sign-in pages of `id.digistamp.co` (`/`, `/account`, `/id…`, `/auth/…` only). HTTPS, default port, no user info; everything else opens in the browser. Both pinned in OkHttp (`DigistampPins`, `DigistampIdPins`) and in `network_security_config.xml`; each has its own pin list and its own retired list, though since 2026-12-06 both serve one `*.digistamp.co` certificate.
- **Sign-in happens on `id.digistamp.co` (MARKET-SIGNIN-ID-HOST, 2026-11-21).** The page asks its own server for the Digi-ID request (bound to the view's cookie jar) and offers it as a `digiid:` link; the wallet's approval screen names `id.digistamp.co`, and the page then redirects back to the marketplace, where the session cookie is set. The wallet fetches no challenge itself. **A sign-in page is never reloaded on return** (`reloadsOnReturn`): its pending request lives in the page's memory.
- **A Tor change starts the Market over (MARKET-WEBVIEW-TOR, 4.1.6).** On or off, the retained view, the session (cookies, storage, HTTP cache) and the notice's Continue go, and the Market opens only once that is confirmed (`MarketTorChange`, following `TorManager.settingChanges`; gate `MarketTorChangeGateTest`). The user signs in to the Market again. Design: `docs/superpowers/specs/2026-12-24-market-webview-tor-design.md`.
- The per-site Digi-ID key is derived from the callback URL, so a wallet's identity at `id.digistamp.co` is not the one it had at `assets.digistamp.co`.

### Community Hub
- Backend: `/opt/digiscope-backend/` on `digiscope.me` (PM2 id=5, port 3001)
- REST at `/api/hub/*`, WebSocket at `/api/hub/ws`
- Hub tabs: Chat and DigiRunner only (Forum and Profile removed; Hub sign-in, handle, logout and the Play-required delete-account link live in the Chat tab: `HubAccountStrip` / `HubAccountMenu` in `ProfileView.kt`)
- One chat room, `HubWebSocket.CHAT_CHANNEL_ID` (1); the server closed the other channels (website migration 141). The server delivers nothing to a socket until it sends `join`, so `HubWebSocket.onOpen` joins on every open (connect and reconnect). No channel chooser and no in-chat tipping (`POST /hub/tip` answers 501)

### DigiRunner Game
- 4 files: GameState.kt, GamePhysics.kt, GameRenderer.kt, DigiRunnerGame.kt
- Game module has ZERO dependency on `:core` or `:native`
- Launches from the Hub → DigiRunner tab (v3.10.28+). Removed from the sync overlay: rendering it during a fresh full sync could exhaust process memory on long-history wallets.

### DigiAsset balance accounting (settled v4.0.39 — do NOT re-derive)
The counting rule is one line: **a row counts if and only if the native wallet still holds
that exact output.** Nothing counts because of where its record came from — the earlier
"provenance rescue" is what let phantom rows survive, and removing it is the fix.

Two accounting rules the parser must apply, both fund-safety-critical:
- **Implicit change.** DigiAssets returns the leftover of a partial transfer to the **LAST
  output**. Missing this under-counts in Kotlin and, in native, lets a plain-DGB spend
  destroy an asset. `AssetTxQuantity.implicitChange()`.
- **CONFLICTED state.** An abandoned broadcast that was re-sent still reads as HELD —
  nothing spends the change of an attempt that never confirmed — so it double-counts.
  `AssetSpentState.CONFLICTED`.

**Process rule earned the hard way:** four releases were spent inferring the bug from
balance *totals*. It was found in minutes once the per-row COUNT/drop decision was logged.
When an asset count is wrong, **log the rows first** — do not reason from the total.

**Transfer-rule gate (2026-09-07 — do NOT loosen):** only `TransferRuleState.NONE` may move an
asset. NONE requires a chain-proven **LOCKED** issuance with opcode **1/2/5** and **no** proxy
`rules` object; opcode **3/4** or a proxy rules object is RULE_BOUND; anything else — including
an issuance the walk has not reached — is UNKNOWN, and both RULE_BOUND and UNKNOWN refuse. Both
`AssetManager.sendAsset` and the recovery move (`ForeignAssetTransferService`) are gated. The
asymmetry is the whole point: DigiAsset Core clears **every output** of a rule-breaking transfer,
so a wrong NONE destroys the entire input holding — silently, on a DigiByte transaction that is
itself valid and confirms — while a wrong RULE_BOUND merely leaves an asset where it already sits.
`core/asset/rules/AssetTransferRuleGate`.

**Scale gate (ASSET-SEND-SCALE):** an asset send goes out only at the decimals its approval was shown at, and only
when those are the ones the issuance fixes (`AssetManager.provenDecimals`, never the metadata row, which can still
read 0). `sendAsset` takes `approvedDecimals` with no default and refuses anything else before it plans or signs.

**Media is classified by MIME type, not by file name (#308).** The files an asset's metadata
declares are stored in `asset_metadata.mediaJson` (`MIGRATION_12_13` in `Migration_12_13.kt`, Room schema 13). The media
player is a 4.1.7 item (owner, 2026-12-31): a tap on the asset's detail screen (`ui/asset/AssetMediaCard.kt`, `AssetMediaPlayback.kt`)
downloads the file once (`core/media/`, `AssetMediaDownloads`) and plays it (`app/.../media/`, `AssetMediaPlayer`: Media3 ExoPlayer over
one local file; only that package may name Media3). Nothing is asked for before the tap, and a tap is refused until
`BootGuard.settled`. While a file plays, and only then, the screen is held on and the auto-lock waits, 30 minutes after the last
touch at most (`PlaybackActivity`). Android 10 and later; 9 is off by one constant (`ANDROID_9_MEASURED`). `scripts/check-media-apk.py` reads what of Media3 is left in a minified APK (CI, `build-release.sh`). The files live in `cacheDir/asset_media<suffix>`, per wallet and network (`WalletStores.WALLET_AND_NETWORK_CACHE_DIRS`), only
as long as the process, and go with a removed wallet and with the wipe. Design, whose sections 12 to 15 are as built:
`docs/superpowers/specs/2026-11-22-asset-media-player-design.md`.

### The handoff specs (`docs/specs/`)
The 2026-08-16 handoff and its three specs live here, each with a **disposition banner**
recording what shipped and which premises the code refuted. All three were
investigation-first, and in each case investigation overturned something load-bearing — so
treat them as history plus decisions, not as instructions:
- `digiasset-balance-accounting.md` — ✅ shipped; the "history-replay drift" mechanism was wrong
- `compact-filter-peer-retention.md` — 🟡 premises refuted; "sticky 2 + standby" deliberately NOT built
- `restore-flow-asset-aware.md` — 🟡 privacy hole closed; the filter-rescan mechanism cannot work (`credit iff derived`)

## Important Patterns

### One copy of each thing (2026-10-11)

The package move did not break the code. It broke **where things live**, and every failure
found on 2026-10-11 was a second copy that drifted from the first, or a thing that existed in
only one place nobody looked:

- `develop` — the branch every PR, tool and reader defaults to — still built the retired app,
  while the shipping product and its release machinery lived only on a release branch;
- two `CAMPAIGN.md` files, 25 lines apart; two 4.0.90 scope lists, already disagreeing;
- `check-submodule-pin.sh` fixed on `develop` while twelve open PRs ran their own old copy;
- a finished gate, its CI hook and the lesson below on a branch that had never been pushed;
- one of two official report channels — GitHub Security Advisories — that nobody watched:
  sixteen reports sat untriaged for up to nine days;
- a private records repo with nothing committed for twenty days, through three releases and
  every bounty payout;
- a bounty write-up in this public repo (`security/reports/bounty/`), whose side finding
  (now INT-2026-10-11-A) then sat for a month with nobody acting on it.

**So:** every concern has one owner. The release procedure is `RELEASING.md`. A release's
scope is one private file per version. Finding detail lives only in the private repo; here a
finding is named by ID and described by its invariant. Every intake channel `SECURITY.md` names
is read at every triage. When you change something that exists in more than one place, change
every copy or delete all but one. When you finish work, push it. And before declaring something
missing, check **the thing itself, not its container**.

**An intake starts where the last one stopped (2026-11-08).** Each intake's search window opens at
the previous intake's cut timestamp, not at a remembered date, and an intake is complete only
when every thread and advisory in that window is matched against the private records by ID. The
2026-11-01 intake took two reports and skipped the threads before them; some sat unanswered for
over a week.

### Re-derive an inherited value before you use it (2026-10-10)

The recurring defect on this project is not a wrong value, it is a **borrowed** one: a number,
build flag or severity carried over from an adjacent context because it looked consistent there.
Four instances in one day:

- `$100,000` became `100,000 DGB` in a commit titled "correct rewards to DGB" — the unit changed
  and the digits did not, cutting the bounty programme 279x by find-and-replace.
- `orphan_set_limits_kat` carried `-DDGB_HEADER_DIFF_CHECK=1` because its two sibling suites
  needed it. Measured: it passes at the shipped level on both release lines, so the pin only
  lowered coverage. `scripts/check-kat-level-pins.sh` now makes every such pin prove itself.
- "Asset misattribution" was scored **High** straight from the bounty tier table, which lists it
  beside "funds at rest". DigiAssets carry no market value, so a forged credit costs a user
  nothing: it is display integrity, Low. Severity follows the value at risk, not the subsystem's
  name.
- `release.yml`'s `VER_RE` read three version parts, because every release had three until
  v4.0.87.1 had four. Tagging the next release would have rewritten the live download page to
  "v4.0.87.2.1" and frozen the download button beside a new checksum.

Each looked like local consistency. Severity tables, build flags and version regexes all describe
a context, and the context moves while the value stays.

**So:** when a value comes from a sibling test, an adjacent release line, a tier table or a
previous version, re-derive it here. Where measuring is cheap, measure — running that KAT at the
shipped level took 53 seconds and overturned the assumption. Where it is a judgement, state the
assumption out loud so it can be refuted; that is how the DigiAsset scoring got corrected.

### Guardrails (run these; they exist because each one already bit us)

```bash
./scripts/check-submodule-pin.sh          # is the shipped pin durable?  (also in CI)
ln -sf ../../scripts/check-worktree-target.sh .git/hooks/pre-commit   # once per clone
```

- **`check-submodule-pin.sh`** — asks the FORK whether the submodule pin is reachable from a
  durable branch (`develop`/`master`). A pin that resolves locally proves nothing: the object
  is already in your checkout. Two real incidents: a pin that had never been pushed at all
  (surviving only in two local worktrees — a `git worktree prune` would have destroyed it),
  and four shipped releases whose pins existed only on deletable feature branches. **Push
  core to `develop`, not just a feature branch.** Wired into CI.
- **`check-worktree-target.sh`** — refuses a commit in the MAIN checkout while worktrees
  exist. The shell's cwd can reset between commands, and a `git add -A` intended for a
  worktree then lands on whatever branch main is on, over an unrelated base, sweeping up
  whatever was already dirty. Override with `ALLOW_MAIN_COMMIT=1` for deliberate
  merge/release work.
- **`check-kat-level-pins.sh`** — a suite that names its own `DGB_HEADER_*_CHECK` level is built
  at a level no app ships, so it must prove the pin is load-bearing by failing at the shipped
  level. Three suites once carried the same pin and only two needed it. Slow (it re-runs each
  pinned suite), so it rides the weekly schedule, not every push.
- **`check-play-device-reach.sh`** (PLAY-DEVICE-REACH, #299): reads a built APK or AAB and fails
  if the manifest requires anything the app can run without (required features, OpenGL ES
  version, ABIs), because Play hides the app from every device model that lacks it. The APK
  packages only the ABIs named in `wallet.nativeAbis` (`gradle.properties`). CI runs it and its
  `--self-test` on the debug APKs; `build-release.sh` runs it on the signed APK and the AAB.
- **Prefer `git add <explicit paths>` over `git add -A`** when a worktree is in play.

### CI (`.github/workflows/ci.yml`)

A push or pull-request run is four kinds of job. **`build` is the one to wait on.**

- `app`: the Gradle side (guard scripts, unit tests, debug APKs, `check-play-device-reach.sh`; the `debug-apk` artifact). Core unit tests run with a 1536m heap (`core/build.gradle.kts`, #312).
- `kat-plan`: lists the host KAT suites and splits them into `KAT_SHARDS` (12) lists.
- `kat-shard N`: one job per list, in parallel. Each suite still runs through
  `scripts/run-host-kats.sh <name>`, one at a time, with the 32-bit toolchain and LeakSanitizer.
- `build`: the gate. Fails unless all of the above succeeded and the suites that passed are
  exactly the planned list (`.github/kat-shards/check.sh`).

What to know when touching it:

- **A new suite needs no list edit.** `plan.py` takes every `*_kat` directory; one with no line
  in `.github/kat-shards/timings.txt` is planned at 60 seconds and runs all the same. The plan
  is compared with `scripts/run-host-kats.sh --list`, so the planner and the runner cannot
  disagree about what a suite is without failing `kat-plan`.
- **Timings only balance the shards.** To refresh them, replace the lines of `timings.txt` with
  the `kat-timings` artifact of a green run's `build` job. Its summary lists the slowest suites.
- **The scripts in `.github/kat-shards/` are copies of the core repo's**, which runs these
  suites against a core change. `plan.py` says how the two are kept in step.
- **Before a release the gate is still the whole sweep in one go** (`RELEASING.md` §4), and the
  Monday scheduled run does the same, followed by `check-kat-level-pins.sh`.

### Submodule (digibytewallet-core)
The C core is a git submodule. Use explicit GIT_DIR for submodule commits:
```bash
GIT_DIR=.git/modules/native/src/main/jni/digibytewallet-core \
GIT_WORK_TREE=native/src/main/jni/digibytewallet-core \
git <command>
```

### JNI Naming Convention
C bodies are named `NativeBridge_<methodName>` and bound with `RegisterNatives` (`jni_registry.c`, table generated into `jni_registry_gen.h` by `scripts/gen-jni-registry.py`; CI runs it with `--check`). No `Java_<package>_…` symbol is exported. C names the Kotlin package only in `jni_class_paths.h`, and `scripts/gen-jni-registry.py` names the Kotlin files' paths; a package move edits both. Before merging a PR that touches the table, follow `docs/development-process.md` rule 6.

### SharedPreferences Keys
- **This section is not the list.** The one list of per-wallet and per-network stores is `core/wallets/WalletStores` (name resolution and the eraser both read it); what a wipe does to each is the `WalletDataEraser` KDoc. Lines here exist only where a store has a rule worth stating. A new store goes on the `WalletStores` list first.
- `dgb_wallet_seed` — encrypted mnemonic + IV + seed fingerprint. Also each wallet's properties, written in the record's one commit and kept by every rewrite of the same wallet: `watched_accounts` (NATIVE-FOREIGN-FAMILIES, `WatchedAccounts`: a string set of `coinomi_bip44`, `coinomi_bip49`; add-only; absent is none, never written for a created wallet) and the Digi-ID keys `digiid_site_key_root` (`digibyte`|`standard`), `digiid_digiscope_identity` (`shared`|`site`), `digiid_previous_site_key_root` (COINOMI-DIGIID-APP A1, `WalletIdentityStore`). Absent reads as `digibyte`+`shared`+none; a value that cannot be read is Unreadable, never a default
- **Multi-wallet naming (step 1, 2026-11-16):** every chain- or wallet-specific store resolves through `core/wallets/WalletStores` + `storageSuffix`; a per-wallet name is the old name plus `_<id>` BEFORE the network part (`dgb_sync_data_<id>_testnet`). The wallet that existed before multi-wallet is `legacy` and keeps every 4.1.4 name unchanged. Spec and decisions: `docs/superpowers/specs/2026-11-16-multi-wallet-design.md` (read its step-1 banner); do not restate them here.
- `dgb_history_rebuild` — the one-time history rebuild's state (`HistoryRebuildOnUpgrade`), per wallet and network. Also `accounts_covered` (NATIVE-FOREIGN-FAMILIES): the account trees this network's history was scanned with from a floor, with `accounts_scan_floor`, `accounts_scan_date` and `accounts_covered_floor`. A watched tree not in `accounts_covered` refuses sends (`AccountScan`); a rebuild's clears keep the set, lowering the floor or opening the wallet without its trees takes it back
- `dgb_wallets` — the wallet registry (ids, names, order, active id, per-network state; `interruptedAdd`, new in 4.1.7: an add that was cut short and not yet told); shared, never suffixed
- **Reserved for multi-wallet step 2, written by no build yet, erased by the full wipe (WIPE-RESERVED-NAMES, 2026-11-20):** prefs `dgb_wallet_keys` / `dgb_wallet_keys_<id>` (a wallet's key record: on the per-wallet list, so removing a wallet erases its own too), the Keystore alias `dgb_wallet_keys_wrap` (not a seed key: deleted in the wipe's store phase, never with the seed keys), and legacy's own band stores on both networks: `saved_filter_headers_legacy<net>.bin`, `saved_cf_ledger_legacy<net>.bin`, `saved_blocks_legacy<net>.bin` (each with `.bin.tmp`) and prefs `dgb_sync_data_legacy<net>`. `_legacy` is a band spelling only (`WalletStores.bandFileName` / `bandPrefsName`, refused for every other store); the legacy wallet's own stores keep their 4.1.4 names. The one list is task A1 of `docs/superpowers/plans/2026-11-17-multi-wallet-step2.md`
- `dgb_quickstart` — per-wallet quick-start state for a restored wallet (suffixed `_<id>`; absent in 4.1.4)
- `dgb_restore_nudge` — per-wallet `closed` flag of the wallet screen's "Restored, but no funds found?" card (`RestoreNudgeStore`, `RestoreNudge.of`; per wallet and network: `dgb_restore_nudge_<id><net>`; absent in 4.1.4). The card only offers the other-formats check, which sends derived addresses to the lookup service: nothing may start that check but the user's tap. "Made by a restore" is not stored here: it is the seed record's `wallet_origin` (`WalletManager.wasRestored`)
- `dgb_wipe_owed` — the ids of wallets whose stores a full wipe could not clear (`core/wallets/WipeOwedStores`, INT-2026-11-19-A); shared, never suffixed. Written before the wipe's store phase, read by the next launch's wipe, and deleted by a verified wipe; absent on a device that never had a second wallet
- `dgb_web_session_owner` — which wallet's WebView session is live (`WebSessionIsolation`); shared. A launch where it differs from the active wallet clears WebView data first The value can also be `wiped` or `tor-changed`, which no wallet id equals, so the next launch clears (`WebSessionIsolation`).
- `dgb_sync_data` — saved peers (hex), has_synced flag, last_balance, transactions_checkpointed + saved_transactions_count. NOTE: the compact-filter header chain moved OUT of this prefs blob to a plain file `filesDir/saved_filter_headers<net>.bin` in v3.10.29 (`core/…/sync/FilterHeaderStore.kt`) — a hex String here was pinned in the SharedPreferences in-memory map and re-grown on every cfheaders batch (a 512MB heap leak that OOM-looped long-history wallets so they never fully synced). The transaction checkpoint (`saved_transactions`) moved OUT too, to `filesDir/saved_transactions<net>.bin` (`core/…/sync/SavedTransactionsStore.kt`, TX-CKPT-CAP) — at the 100,000-record limit its hex reached ~50 MB pinned in the same map; the legacy key is migrated once and removed only after the file lands, and `saved_transactions_count` beside `transactions_checkpointed` lets a restore tell a lost file from an empty wallet.
- **TX-QUEUE stores (PR 4, new in 4.1.6).** Each resolves through `WalletStores`, so each is per wallet, and per network where its file is. The design's table of every store against every clearing path is `docs/superpowers/specs/2026-11-22-tx-queue-design.md` section 7; this is the short form:
  - `send_history_complete` (boolean in `dgb_sync_data`, `SendHistory.KEY`): the wallet's history was complete when the send gate was last opened at the tip. Written at the tip (place 2) and once at the first start after the update for a wallet that had synced; never for a wallet above the checkpoint limit. Goes with the file (create, restore, the crash-loop breaker, `clearSyncData`, the wipe), with the rebuild's clear, and at a start that finds the transaction checkpoint short or missing (`sendHistoryLoadInputs`).
  - `rolled_back_sends` (string set in `dgb_sync_data`, `RolledBackSends.KEY`): txids of sends taken back because their save did not land. Written before the take-back. A mark goes only when a checkpoint is written while the wallet certainly does not hold the send (`HeldTx.NOT_HELD`), or with the file; `RolledBackSends.clearSyncFile` keeps the marks while the checkpoint is still on disk.
  - `<txid>.intent` (long in `dgb_outgoing_tx`, per wallet, not per network): a send the order is about to save and publish, holding the writing process's session number (`OutgoingTxStore.noteIntent`). Dropped by a take-back, removed when the sweep settles the send, erased with the file (`WalletDataEraser.eraseOutgoingTx`).
  - `in_flight_send<suffix>.bin` (+ `.bin.tmp`) in `filesDir`, per wallet and network (`WalletStores.WALLET_AND_NETWORK_FILES`, `InFlightSend`): the one send in flight of a wallet above the 100,000-record checkpoint limit. Deleted at 3 confirmations by the gate's verified mark, when the wallet certainly no longer holds the send, at the tip when the wallet never takes it, by a take-back, wherever the saved transactions are cleared (`SavedTransactionsStore.delete` / `deleteAllNetworks`), with a removed wallet and by the wipe. Its placement in the wallet object is in memory only (`InFlightSend.placements`, forgotten whenever `WalletManager` builds a wallet object).
  - `dgb_waiting_send` (prefs, per wallet and network, `WalletStores.WALLET_AND_NETWORK_PREFS`, `WaitingSendStore`; PR 6, absent in 4.1.5): the one waiting send, a request (payee, amount, when asked, the send it waits behind; once approved, its signed txid). No key, no signature, no transaction. Carries the seed record's v2 fingerprint: another wallet's file is deleted unread, one whose owner cannot be told is neither shown nor deleted, and no send starts over it. Cleared by the wipe and a removed wallet (the list, legacy by name on both networks), and by name by a create or a restore of another phrase; kept, with the "history was rebuilt" mark, by the rebuild from chain, the one-time rebuild, the crash-loop breaker and a restore of the same wallet (design 7.2).
  - `tx_checkpoint_refused` and `tx_checkpoint_refused_testnet` (boolean in `dgb_diag`, per wallet; the file has no network part, so the key carries it): the checkpoint writer's refusal of a set above the limit is the current state on that network (`SavedTransactionsCheckpoint.refusedKey`), with `last_tx_checkpoint_refused_count` and `last_tx_checkpoint_refused_at_ms` (same suffix). Set when a refusal begins, false when a checkpoint lands on that network. `SendHistory.overCheckpointLimit` reads it. Cleared with `dgb_diag` by the wipe.
- **TX-QUEUE stores (PR 5, new in 4.1.6).**
  - `dgb_send_marks` (per wallet and network, `SendMarks`): sends the wallet let go of that could still confirm (`removed.<txid>`, written before the removal), sends in flight when the user rebuilt from the chain (`note.<txid>`, written before the clears; not written stops the rebuild), `restored`, the cards the user cleared, and (PR 8) the cancels the user asked for with the sends each took out of the wallet. A removal that did not finish is resolved at the load (`SendRemoval.resolveAtLoad`). Every write is a `commit()`. It carries the wallet's v2 fingerprint: another wallet's file is never shown and is deleted. **A restore of the same phrase, the rebuild, the one-time rebuild and the crash-loop breaker keep it**, with `dgb_outgoing_tx`, because it is the only evidence of a payment that may still confirm; a create, a restore of another phrase, removing a wallet and the wipe erase it. A send is removed from the wallet only through `SendRemoval.remove`.
  - `WipeGuard` (memory only): once a wipe has begun, no writer of the checkpoint, the in-flight record, the marks or the records writes, until the process ends or a new wallet is made in it. A new writer asks it, under the save lock. A test that wipes calls `WipeGuard.resetForTest()`.
  - `<txid>.asset`, `<txid>.was` (an earlier missing send of the same bytes, put back by a take-back) and `owner` (the v2 fingerprint of the wallet the records belong to, on every write; records of a known other owner are given to no reader), in `dgb_outgoing_tx`.
  - `<txid>.missing` and `<txid>.testnet` (in `dgb_outgoing_tx`): the wallet's complete history does not have the send (marked only at the tip, never settled for being absent: `StrandedSendSelector`), and the network it was made on.
- **TX-QUEUE marks of PR 10, new in 4.1.6:** no new store. `ready_told` (in `dgb_waiting_send`, beside the request) and `told.late.<txid>` / `told.lost.<txid>` (in `dgb_send_marks`): Ints, how many times a notification about that send was shown (`Told`, `SendNotifications`). Written before it is shown; negative once what it said is known to be untrue, so it may be said again, three times in all.
- `user_records<suffix>.bin` (+ `.bin.tmp`) in `filesDir`, per wallet and network (`UserRecordsStore`; 4.1.7, absent in 4.1.6): payment notes, and names for addresses (contacts). **The only copy there is.** A name is looked up from an address to be shown beside it, never the other way round: nothing that builds, holds, approves or signs a send may see a contact (`ContactsTest` names the files that may), and the full address stands on every approval. Sealed under a Keystore key of its own (`dgb_user_records_key<suffix>`, not a seed key), the owner's v2 fingerprint in an authenticated clear header. A file that cannot be read is never written over and never deleted by a read. Kept by every rebuild, the crash-loop breaker and a restore of the same phrase; deleted by a create, a restore of another phrase, a removal and the wipe, the last two with its key. Design: `docs/superpowers/specs/2026-12-31-address-book-notes-export-design.md`; do not restate it here
- **The CSV export (4.1.7, `ui/export/HistoryExport`)** streams to the document the user chose, never through a file of the app's. Its one store is `dgb_unfinished_export` (`UnfinishedExport`; one for the device): the name of a file that is not finished, for the next start to say, erased by the wipe. `AppRestart` and the start of a wipe end an export first, two seconds at most. It is a process singleton and its picker is `MainActivity`'s, because the system's dialog locks the wallet and takes the screen away. Its rows are the activity list's (`ActivityRowReads`, one copy). Columns and rules: the same design, section "CSV"
- `dgb_settings`: `sync_mode` (legacy key, now ignored: sync is always compact-filters-only; see `syncModeFor`), `cf_birth_height` (compact-filter scan floor), `dgb_network_testnet` (the network switch)
- `dgb_digiscope`: the OLD plain Hub token store (`HubTokenStore.LEGACY_PREFS_NAME`); the live one is `dgb_hub_session` (EncryptedSharedPreferences, key `dgb_jwt`)
- `dgb_db_key` — encrypted DB passphrase
- `dgb_bloom_peers`: the general seeder peer pool. A name from before BIP158: its peers are dialled as compact-filter peers. Bounded since SEEDER-PEER-CAP (#315; `BR_SEEDER_POOL_MAX_PEERS`)
- `dgb_filter_peers`: the seeder's validated filter-peer list
- `dgb_dandelion` — `enabled` flag for Dandelion++ stem submission (default off / opt-in)
- `dgb_dandelion_peers` — cached Dandelion-capable peer list from seeder
- `dgb_tor` — `tor_enabled`, `upgrade_prompt_shown`: Tor routing for the whole install (`TorManager`). Never decided from a wallet database (#269: a missing `wallet_config` row in a newly added wallet used to switch it off). Not cleared by a wipe
- `dgb_auto_lock` — `timeout_ms`: the app-wide auto-lock timeout (`AutoLockPrefs`; one PIN and one lock policy cover every wallet). Moved once from the legacy wallet's `wallet_config` (`legacy_wallet_config_moved`). Cleared by the wipe
- `dgb_pin_store` — the OLD EncryptedSharedPreferences PIN store (androidx.security-crypto alpha); since PIN-STORE it is read once, migrated into `noBackupFilesDir/dgb_pin_store.bin` (AES-256-GCM under Keystore alias `dgb_pin_store_key`, `PinStoreMigration` in `core/security/FilePinStore.kt`) and deleted. The Hub JWT (`dgb_hub_session`, `HubTokenStore`) still uses EncryptedSharedPreferences
- `dgb_price` — `price_fetch_enabled`, Settings → Display → Show prices (default on; off: no price request, no fiat figure, cached price dropped). Survives a wipe or restore, like the own node and the balance mask (owner decision 2026-11-09); the wipe drops only the cached price (Room)
- `dgb_price<net>` — also `display_currency` (the `DisplayCurrency` enum name), moved out of `dgb_sync_data` so a wipe, a restore and the crash-loop breaker keep it (owner decision 2026-11-12, same on iOS). `core/settings/DisplayCurrencyPrefs` moves an old value before any path clears the sync blob

### Versioning Policy
- `4.X.Y`: current line (the shipped version is the **Version** line at the top). `Y` = patch (every publish bumps at least the patch); `X` = minor (feature batches). A fourth part has been used for a re-cut (v4.0.87.1, v4.0.87.2), so nothing may assume three parts.
- `X.0.0` — major: reserved for a wire-protocol change or removal of the legacy bloom path. **v4.0.0 = the bloom-path removal** (BIP37 excised, BIP157/158-only) — the fresh trigger that earned the major after the retired "4.0.0 = BIP158 lands" trigger. Gates were oracle-bootstrap (v3.10.33) + own-node pairing, both shipped. The next major needs its own fresh trigger.
- Pre-publish test suite must pass before any release
- Never reuse version numbers

## VPS (digiscope.me)
- **SSH:** `ssh -i ~/.ssh/DigitalOcean root@digiscope.me`
- **DGB Node:** v8.26.0, port 12024, `peerbloomfilters=1`, maxconnections=60
- **Backend restart:** `pm2 restart digiscope-backend --update-env`
- **DB:** `/opt/digiscope-backend/data/digibyte.db` (NOT digiscope.db)
- **Bloom seeder:** PM2 `bloom-seeder`, port 8025, `/opt/dgb-bloom-seeder`
- **Downloads:** `/var/www/digiscope-downloads/` (symlinked from `/var/www/digiscope/downloads/`)
- **CRITICAL:** Frontend deploys wipe `/var/www/digiscope/downloads/` — symlinks must be recreated

## Security Audit
- Security tests live in `core/src/test/java/app/aroundtheblock/wallet/core/security/` (run `./gradlew :core:testMainnetDebugUnitTest --tests "*.security.*"` for the current count)
- MobSF scorecards at `security/reports/mobsf-scorecard-v<version>.json` (the newest on 2026-12-02 is v4.0.76)
- Audit summary at `security/AUDIT-SUMMARY.md`
- **Bounty and audit findings: detail lives only in the private repo** (`~/dgb-wallet-private/audit/`). Never write a report, its mechanism or a reporter's details into this repo — `security/reports/bounty/` takes no new files (see the README there). Here, name a finding by ID and state the invariant.
- CRITICAL-1: Both halves CLOSED. PIN rate-limit: v3.10.35 (`PinManager`; see security/AUDIT-LOG.md). Keystore user-auth binding: v4.0.77 (`SeedKeyBinding`, 300 s window — see Seed Security above). RESIDUAL: a device with no secure lock screen keeps the unbound key (`SeedKeyBinding.NONE`), and inside the auth window a compromised app process can still decrypt the seed. Hardware backing is probed and logged (`KeyInfo.isInsideSecureHardware`) at key creation, not enforced.
- CRITICAL-2: Resolved (g_seed static, accessor API)
- CRITICAL-3: Resolved (ByteArray path, zeroed after use)
- CRITICAL-4: Resolved (Digi-ID callback domain validation). RESIDUAL (ROADMAP Phase 2): the shared `m/0'/0/0` identity. **Corrected 2026-08-19 — the old text here was wrong twice.** The path is `m/0'/0/0` (the legacy bread-wallet tree), not `m/44'/20'/0'/0/0`: `signMessage`'s second arg is the address FORMAT, and the JNI hardcodes `seed_derive_key(&key, 0, 0)`. And the residual is **linkability, not key exposure** — signing emits a signature not a key, the `\x19DigiByte Signed Message:\n` prefix blocks sighash confusion, `m/0'` is hardened so it cannot be correlated to the BIP84/BIP86 trees, and `m/0'` is only watched for bread-wallet compat (`BRWalletReceiveAddress` hands out BIP84/86 only), so for an app-created wallet that address holds nothing. What remains (updated 2026-11-22): per-site identities shipped, and since Q4 A (#268; shipped in 4.1.5) only `digiscope.me` and `api.digiscope.me` are signed with the shared address, so the linkability is limited to those two hosts, which one operator runs. A restored bread-wallet seed could still have funded that address.

## Pre-Publish Test Suite
- `./scripts/pre-publish-test.sh [API] [--skip-build] [--test X]`: 11 scenarios (A to K) on emulators, API 28/33/34/35. The script header is the one description of what each scenario asserts; do not restate it here.
- It drives the real UI: controls are found by their text in a `uiautomator dump` (the recovery-phrase fields by their number label; a control below the fold is scrolled to first with `ui_scroll_to`, #320) and pressed with `input swipe X Y X Y 120` (the Compose UI ignores `input tap`). Each scenario ends in PASS, FAIL (reason) or SKIP (reason); a scenario cannot pass on "no crash" alone.
- `--self-test` (no emulator) feeds the assertion helpers canned screens and must see each one say FAIL on the wrong screen. `PREPUB_SABOTAGE=<letter>` breaks one scenario's subject on a real emulator, and that scenario must then FAIL. Run both after changing the suite.
- What it is NOT: it runs the **debug** build on **emulators**, it **sends no coins** (G asserts the insufficient-funds refusal on an empty wallet), and C upgrades an empty wallet from one fixture version. Release-signed builds, physical devices and a real spend are outside it, and the funded upgrade test is its own gate (`RELEASING.md` §4).
- Emulators only: every adb call goes through `scripts/test-helpers/device.sh`, which carries `-s emulator-<port>` and a `timeout`, and refuses any other serial.
- Scenario C needs `test-fixtures/previous-release.apk` (not in git; the script header says how to build it). Without it C is SKIP, not PASS.
- A SKIP is not a pass in the summary either: a run with a skipped scenario ends `Overall: INCOMPLETE` and exits 2 (FAIL exits 1), unless the caller accepted that scenario by name in `PREPUB_ALLOW_SKIP`. A release run sets nothing and needs `Overall: PASS`.
- Must pass before any release. Results in `test-results/<timestamp>.txt`; failure evidence (screen + logcat, recovery phrase redacted) in `test-results/<timestamp>/`.

## Testing Notes
- `./gradlew :game:compileMainnetDebugKotlin` — fast check for game-only changes
- Device tests need USB connected: `adb devices` should show one of the debug test devices (the Note 8, SM-N950U, or the Moto G 5G)
- After native C changes, must rebuild native module before app
- Emulator AVDs: `dgb-test-api28`, `dgb-test-api33`, `dgb-test-api34`, `dgb-test-api35`

## Roadmap
`ROADMAP.md` is authoritative and **sovereignty-first** (removing trusted third parties from the data path comes before feature breadth). Its first two sections, "Where we are" and "Next", are the current state; `docs/roadmap/HISTORY.md` holds the older banners and is never a plan. The list below is a pointer only: do **not** maintain a second copy here.

**Working next (2026-12-31):** 4.1.7. Its scope was set on 2026-12-31; the public items are the table under "Next: 4.1.7" in `ROADMAP.md`. The private scope file (one per version, `RELEASE-<version>-SCOPE.md` in the private repo) is the full list, and the security rows stay private. Multi-wallet step 2 follows as its own release. The **duress PIN is cancelled**: do not resurrect it or build against it.

- Phase 0: Legibility (ARCHITECTURE / THREAT_MODEL / BIP-compliance docs)
- Phase 1: Sovereign data layer — BIP157/158 (**client shipped & default since v3.5.39**; remaining: peer diversity beyond author infra)
- Phase 2: Key & trust hardening (mostly shipped; open: PIN-LAYER #345, fingerprint opt-in #217)
- Phase 3: Feature velocity on the sovereign layer (PSBT, multisig, watch-only, coin control, RBF, WIF sweep, DigiAsset send)
- Phase 4: Distribution + hardware (Play Store, F-Droid, Coldcard QR, NFC)

The older feature-ordered "Phase 1 = Infrastructure / Phase 3 = Privacy" plan is **superseded** (see ROADMAP.md). Do not sequence work from it.
