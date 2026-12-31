# Architecture

Kotlin + Jetpack Compose front end, a small Kotlin business-logic core,
and a C submodule inherited from the breadwallet-core lineage, bridged
into Kotlin via JNI. No explorer REST backend, no central server in the
transaction data path. Last checked against the code of 4.1.6
(2026-12-31). Step-by-step flows are in [PROCESS_FLOWS.md](PROCESS_FLOWS.md).

## Module layout

Four top-level Gradle modules. The separation is load-bearing: the
native submodule must not depend on Android APIs, the core must not
depend on Compose, and the game module must not depend on either core
or native.

| Module | Purpose | Depends on |
|--------|---------|-----------|
| `app/` | Compose UI, navigation, Hilt wiring, Android services, onboarding flows | `core`, `native`, `game` |
| `core/` | Wallet manager, transaction building and the send order, Digi-ID, DigiAsset detection and sends, recovery from other wallets, Tor client, Hub client, security primitives, price provider, Room persistence | `native` |
| `native/` | C core (breadwallet-core fork at `native/src/main/jni/digibytewallet-core/`, which carries secp256k1) + JNI bridge (`native/src/main/jni/bridge/`) | none (pure JNI → Kotlin) |
| `game/` | DigiRunner mini-game — standalone Compose + physics, opened from the Hub tab | none |

### `app/` highlights

- `MainActivity.kt` — entry point, PIN gate, Digi-ID deep-link capture,
  foreground reconnect hook.
- `ui/navigation/AppNavigation.kt` — Compose navigation graph, bottom
  nav bar, wallet-unlock state observation.
- `ui/wallet/` — WalletScreen (home), SendScreen, ReceiveScreen,
  TransactionDetailScreen, plus their ViewModels.
- `ui/onboarding/` — SeedDisplayScreen, SeedVerifyScreen,
  MnemonicInputScreen, PhraseSourceScreen, RecoveryDateScreen,
  PinSetupScreen, UnlockScreen, LostPinPhraseScreen, plus
  OnboardingViewModel.
- `ui/settings/` — AboutScreen, SecuritySettingsScreen, NetworkInfoScreen
  (Tor, Dandelion, own node), DigiIdSettingsScreen, WatchAccountsScreen,
  ReconcileScreen ("Scan for missing funds").
- `ui/digistamp/` — the Market, a WebView locked to DigiStamp's two hosts.
- `service/SyncService.kt` — foreground service that runs SPV sync,
  keepalive loop, Tor wiring; also `SyncWorker.kt` for WorkManager
  background catch-ups.
- `di/AppModule.kt` — Hilt bindings (Room DB, PinManager, TorManager,
  KeyStoreManager, WalletManager, etc.); `di/NetworkModule.kt` — the one
  shared OkHttp client, with the Tor routing and the certificate pins.

### `core/` highlights

- `WalletManager.kt` — wallet lifecycle (create, load, lock/unlock,
  wipe), sync state propagation, BIP84 upgrade orchestration.
- `UtxoManager.kt` — the Room rows of the wallet's outputs (coins are
  chosen in the C core).
- `TransactionBuilder.kt` — prepares, signs and sends DGB and DigiDollar
  payments via the native bridge.
- `send/` — one send at a time: the gate (`SendGate`), the order of save
  and publish (`SendOrder`), the waiting send (`WaitingSend*`), cancel
  (`CancelSend`), the marks of sends that left the wallet (`SendMarks`).
- `wallets/` — the wallet registry and the names of every per-wallet
  store (`WalletStores`).
- `recovery/`, `reconcile/` — Recover funds and the lookup-server client.
- `bridge/NativeBridge.kt` — the single Kotlin ↔ C surface. Every
  native interaction goes through this object's `external fun`s.
- `security/KeyStoreManager.kt` — Android Keystore wrapper for the
  AES-GCM keys that seal the recovery phrase on disk; the current one
  needs a recent device unlock (`SeedKeyBinding.kt`).
- `security/PinManager.kt` — PIN hashing (Argon2id preferred, PBKDF2
  fallback), verification and rate limit; stored through
  `FilePinStore.kt`.
- `security/LostPinRecovery.kt` — the recovery-phrase check before a lost
  PIN is replaced.
- `security/BiometricAuth.kt` — biometric prompt wrapper; UI-gate only,
  its result is not bound to a Keystore key.
- `digiid/DigiIdManager.kt` — Digi-ID challenge/response;
  `digiid/DigiIdSigner.kt` is the one caller of the signing natives.
- `tor/TorManager.kt` — kmp-tor client (no-exec, in-process), StateFlow
  lifecycle; `tor/TorRoute.kt` decides Tor, direct or wait.
- `hub/HubWebSocket.kt` — pseudonymous chat client
  (`wss://api.digiscope.me/api/hub/ws`).
- `asset/AssetManager.kt` — DigiAssets v2 detection, balances and sends.
- `ipfs/IpfsClient.kt` — IPFS gateway client for DigiAsset metadata,
  with CID verification; DigiScope's pin proxy first, then three public
  gateways.
- `PriceProvider.kt` — CoinGecko + Binance price aggregation.
- `db/` — Room entities and DAOs (WalletConfig, Transaction, Utxo,
  AssetMetadata, etc.); `db/DatabaseKeyProvisioner.kt` opens the database.

### `native/` highlights

- `native/src/main/jni/digibytewallet-core/` — the C core submodule.
  Forked from breadwallet-core, with DigiByte-specific constants
  (`BRChainParams.h`), protocol version, and checkpoints.
  Submodule URL: `https://github.com/JohnnyLawDGB/digibytewallet-core.git`
  (branch `develop`).
- `native/src/main/jni/bridge/jni_wallet.c` — wallet JNI functions
  (create, recover, getBalance, getDerivationPath, etc.);
  `jni_wallet_sign.c`, `jni_transaction.c`, `jni_asset_send.c`,
  `jni_cancel_send.c` and others beside it hold the rest.
- `native/src/main/jni/bridge/jni_peer.c` — peer/sync JNI functions
  (startSync, stopSync, getPeerCount, priority peer injection).
- `native/src/main/jni/digibytewallet-core/secp256k1/` — the vendored
  bitcoin-core/secp256k1.

## Data flow

### SPV sync

```
Android foreground service (SyncService.kt)
    └─ starts Tor (if enabled) and wires SOCKS5 into C core
    └─ injects the cached peer list from api.digiscope.me/api/peers
       (filter-tagged; refreshed in the background when over an hour old)
    └─ calls NativeBridge.startSync()
          └─ JNI → jni_peer.c startSync
                └─ puts the hardcoded canon filter nodes first
                   (MAINNET_PRIORITY_PEER_IPS, jni_peer.c)
                └─ BRPeerManagerConnect()
                      └─ opens TCP sockets to peers
                      └─ sends getcfheaders/getcfilters (BIP 157/158) — no
                         filterload is ever sent; the wallet's address set
                         never leaves the device
                      └─ decodes each block's GCS filter and matches it
                         against the wallet's watched addresses/outpoints
                      └─ on a match, fetches the full block and calls
                         BRWalletRegisterTransaction for our txs
          └─ callbacks back to Kotlin via bridge_txStatusUpdate,
             bridge_saveBlocks, bridge_savePeers, bridge_syncStopped
```

The current — and only — SPV path is BIP 157/158 compact filters.
Bloom (BIP 37) was fully excised in v4.0.0: `BRBloomFilter.c/.h`, the
filterload/filteradd/merkleblock handlers, and the bloom filter loader
are all deleted, so there is no bloom fallback.

**Lock-free status reads.** The UI and the sync watchdogs poll status
scalars — peer count, last/estimated block height, CF chain tip, sync
mode — constantly. Those reads are served from bridge-level `_Atomic`
mirrors in `jni_peer.c` (a pure `atomic_load`), NOT by dereferencing
`g_peerManager` under `PEER_GUARD`. The mirrors are refreshed from
`BRPeerManager`'s own lock-free accessors at safe sites only (the
peer-thread callbacks and the tails of `PEER_GUARD`-holding mutators;
`keepAlivePeers` at ~10s is the idle heartbeat). Because a status read
never touches the freeable manager pointer, it is decoupled from
`PEER_GUARD`/teardown — it can't block behind (or use-after-free
against) a `startSync`/`BRPeerManagerFree` rebuild, which removes the
`Dispatchers.Default` starvation and the PIN-screen ANR the guarded
reads caused. A companion `isStatusStale()` boolean (staleness bound
`STATUS_STALE_MS`) is the sole freshness channel — never an in-band
sentinel — so a consumer can distinguish a real fresh "0 peers" from a
frozen loop whose mirror stopped updating. Sync progress is likewise no
longer a native pull: the native `onSyncProgress` callback pushes an
internally-consistent float that Kotlin caches, with a Kotlin-side
cold-poll fallback computed from the mirrored heights + a persisted
`syncStart` anchor. The ledger getters (`getCfScanLedgerCounts`,
`getCfScanLedgerHoleRanges`) keep `PEER_GUARD` — they walk
`g_peerManager`-owned structures and have no scalar mirror.

### Send transaction

```
SendScreen (Compose)
    └─ user enters address + amount + optional custom fee
    └─ SendViewModel.requestConfirm()
          └─ the send gate is asked (SendGate.read): while an earlier send
             has fewer than 3 confirmations, the user may store ONE waiting
             request instead; while the wallet's history is not complete,
             nothing starts
          └─ TransactionBuilder.prepareTransaction → the C core picks coins,
             builds the unsigned tx and quotes the fee
    └─ user reviews exactly those bytes, then PIN or biometric (SpendAuth)
    └─ TransactionBuilder.sendPrepared
          └─ NativeBridge.signPreparedTransaction: signs only what was
             approved (address, amount, fee), and the gate is checked again
          └─ SendOrder.send, under the save lock:
                register in the wallet → save to disk → record → publish
             A send that cannot be saved is taken back and never published
    └─ WalletViewModel.transactions flow refreshed on next poll
```

### Receive transaction

```
Peer gossips inv(MSG_TX or MSG_BLOCK); C core requests/evaluates the
block's compact filter (BIP 157/158) and matches the decoded GCS set
against the wallet's watched addresses/outpoints
    └─ on a match, fetches the full block and calls
       BRWalletRegisterTransaction for our txs
    └─ bridge_txStatusUpdate callback fires
          └─ Kotlin NativeCallback.onTransactionStatusUpdate
          └─ WalletViewModel poll picks up the new tx next cycle
          └─ Compose UI recomposes balance + history
```

### Startup (unlocked wallet)

```
MainActivity.onCreate
    └─ Hilt injects dependencies
    └─ WalletManager.walletState observed
    └─ if state == Locked → unlock screen (PIN, or a biometric)
          (a wallet with no PIN stored → the recovery phrase is asked first)
    └─ on success → WalletManager.restoreFromDisk
          └─ KeyStoreManager.decryptAuthBound (AES-GCM; asks for the device
             lock if it was last used more than 300 s ago)
          └─ NativeBridge.restoreWalletFromBytes(phrase, …)
                └─ C core derives the seed and builds the HD wallet trees
          └─ WalletManager.walletState → Unlocked
    └─ AppNavigation renders wallet UI
    └─ SyncService.startForegroundService (kicks off data flow above)
    └─ MainActivity.onResume checks peerCount, kicks startSync if 0
```

## Persistence layers

| Layer | Holds | Key/Path | Encryption |
|-------|-------|----------|-----------|
| Android Keystore | The AES-256 keys below; none leaves the Keystore | `dgb_wallet_master_v2` (seed, bound to a recent device unlock) or `dgb_wallet_master` (seed, on a device with no lock screen), `_<id>` added for a further wallet; `dgb_pin_store_key`; `dgb_user_records_key<suffix>`; `dgb_db_passphrase` | Hardware-backed where available, logged at creation, not enforced |
| Private file | PIN hash (Argon2id + salt), method, rate-limit counters | `noBackupFilesDir/dgb_pin_store.bin` | AES-256-GCM under `dgb_pin_store_key` |
| Private file, per wallet and network | Payment notes (and contacts, 4.1.7 part 2) | `filesDir/user_records<suffix>.bin` | AES-256-GCM under `dgb_user_records_key<suffix>` |
| SharedPreferences | Encrypted recovery phrase and passphrase, IVs, fingerprints, the wallet's properties | `dgb_wallet_seed` | AES-256-GCM under the seed key (96-bit IV, 128-bit tag) |
| Private files | Saved blocks, filter-header chain, scan ledger, saved transactions | `filesDir/saved_*.bin` | Plaintext (public chain data, but it shows which transactions are the wallet's) |
| Cache files, per wallet and network | Media files of assets the user played, deleted at the next start (4.1.7; no screen writes them yet) | `cacheDir/asset_media<suffix>/` | Plaintext (public files, but they show what was played) |
| SharedPreferences | Saved peers, `has_synced`, last balance, "history complete" | `dgb_sync_data` | Plaintext |
| SharedPreferences | The waiting send, records of the wallet's sends and of sends it let go | `dgb_waiting_send`, `dgb_outgoing_tx`, `dgb_send_marks` | Plaintext; no key and no unpublished signature |
| EncryptedSharedPreferences | DigiScope Hub JWT | `dgb_hub_session` | AES-256-GCM, Keystore master key |
| SharedPreferences | Cached seeder peer lists (every entry is dialed as a CF peer; bounded) | `dgb_filter_peers`, `dgb_bloom_peers` (a name from before compact filters) | Plaintext |
| SharedPreferences | Room DB passphrase (encrypted) | `dgb_db_key` | Wrapped by `dgb_db_passphrase`, fed to SQLCipher |
| Room / SQLCipher | WalletConfig, transaction metadata, DigiAsset cache, Digi-ID history, cached chat messages, cached price | `wallet.db` | SQLCipher page-level encryption |

The one list of every store, and which are per wallet and per network, is
`core/wallets/WalletStores.kt`; what a wipe does to each is the KDoc of
`WalletDataEraser.kt`.

### What the seed goes through on persist

1. BIP39 mnemonic generated (or accepted from recovery input).
2. The app PIN is stored first, for a create and (since 4.1.6) for a
   restore.
3. The phrase itself (not the 64-byte seed) is sealed with AES-GCM
   (96-bit random IV, 128-bit tag) under the seed's Keystore entry. An optional
   passphrase is sealed the same way.
4. The C core derives the 64-byte PBKDF2-HMAC-SHA512 seed and builds the
   wallet.
5. Ciphertext, IV, fingerprints and the wallet's properties are written to
   `dgb_wallet_seed` in one commit.
6. In-memory `ByteArray` is zeroed in a `finally` block once the native
   wallet has been built.

On load, the reverse: decrypt via Keystore, pass as `jbyteArray` to
`restoreWalletFromBytes`, zero the local buffer.

## C core ↔ Kotlin boundary

Single Kotlin object — `core.bridge.NativeBridge` — owns every JNI
entry point. All native calls are `external fun` on this object.
Callbacks from C code into Kotlin go through a registered
`NativeCallback` interface (set via `NativeBridge.setCallbackHandler`);
`JNI_OnLoad` is in `jni_wallet.c`, and the natives are bound with
`RegisterNatives` (`jni_registry.c`).

Ownership boundaries:

- **C core owns** the wallet tree, UTXO set, tx registry, peer manager,
  merkle proof validation, address derivation, signing. Persistence of
  blocks/peers/txs is driven from the C side via callbacks that hand
  opaque byte arrays up to Kotlin for storage.
- **Kotlin owns** the seed blob at rest, the Android lifecycle, the UI
  state, the Room DB for display/metadata, network I/O for non-P2P
  services (Hub, price feeds, IPFS, seeder).

The native surface has grown to well over a hundred `external fun`s,
because rules shared with iOS live in the C core and Kotlin asks it.
The table that binds them is generated (`scripts/gen-jni-registry.py`)
and checked in CI.

## Build flavors

`app/build.gradle.kts` declares two flavor dimensions, `network` and
`distribution` (`play`, `sideload`: only the sideload build has the
update check). `network`:

- `mainnet` — production. Points native build at the mainnet chain
  params. Default for all releases.
- `digiTestnet` — testnet. Application ID suffix `.testnet` so both can
  coexist on a device. Points native build at testnet params.

CMake flags flow through as compile-time constants; the C core inspects
them to select between `BRMainNetParams` and `BRTestNetParams`.

No regtest flavor currently; considered low-priority, tracked in the
roadmap.

## External network dependencies

The one list of every destination, what is sent to it, whether Tor covers
it and what happens when it is unreachable is
[network-destinations.md](network-destinations.md), which a unit test
checks against the code. In short:

| Kind | Trust model |
|------|-------------|
| DigiByte P2P peers | The only required connection. SPV: blocks are checked against headers, the filter-header chain against compiled-in checkpoints |
| `api.digiscope.me` | Run by the wallet's author, certificate-pinned. Peer list, Hub, asset index, and the lookup server for scans. Scans send addresses only when the user starts them; unconfirmed transactions are looked up by ID automatically |
| DigiStamp (`assets.digistamp.co`, `id.digistamp.co`) | Certificate-pinned. Asset index and the Market WebView, which Tor does not cover |
| Price APIs, IPFS gateways, GitHub (sideload update check) | Display only; IPFS content is checked against its CID |
| Tor (optional) | kmp-tor, no-exec, in-process. If it fails, the app falls back to direct connections and says so |

Anything not in that list is out of bounds — see `ROADMAP.md`
"Anti-patterns we will not ship" for the lines we don't cross.
