# Process Flows

Step-level flows for the operations that matter to sovereignty,
security, or incident response. Each step names the function or file
that executes it so a reviewer can trace the code path without
spelunking. Last checked against the code of 4.1.6 (2026-12-31).

Flows covered:
- [Create new wallet](#create-new-wallet)
- [Recover from seed](#recover-from-seed)
- [Send transaction](#send-transaction)
- [The next send, the waiting send, and cancel](#the-next-send-the-waiting-send-and-cancel)
- [Receive and confirm transaction](#receive-and-confirm-transaction)
- [App start with existing wallet (unlock → sync)](#app-start-with-existing-wallet)
- [Lost PIN](#lost-pin)
- [Upgrade between versions](#upgrade-between-versions)

## Create new wallet

Path from first launch through seed backup to a unlocked home screen.

1. **First launch — no wallet detected.**
   `WalletManager.walletState` starts in `NoWallet`. MainActivity
   navigates to the onboarding graph.
2. **User taps "Create New Wallet"** on the landing screen.
   They choose 12 or 24 words.
3. **Generate entropy.** `NativeBridge.generateMnemonic(entropyBits)`
   reads 128 or 256 bits from `/dev/urandom` in the C bridge
   (`jni_wallet.c`) and returns a BIP 39 mnemonic using the English
   wordlist in `native/…/BRBIP39WordsEn.h`.
4. **Display seed to user.** `SeedDisplayScreen.kt` renders the
   mnemonic; window flagged `FLAG_SECURE` to block screenshot capture
   and recent-apps thumbnails. User confirms they've written it down.
5. **Verify seed.** `SeedVerifyScreen.kt` quizzes 3 positions spread
   across the mnemonic. Failure to recall → back to step 4. Success →
   an optional passphrase (`PassphraseScreen.kt`), then step 6.
6. **PIN setup.** `PinSetupScreen.kt` collects a 6-digit PIN twice and stores it through
   `OnboardingPin.setFirstPin` (the setup screens' only way to the PIN). While a wallet record
   and a PIN are already stored, that call refuses: the flow asked for the current PIN on its
   first screen instead, this step shows no keypad, and the stored PIN stays (INT-2026-11-19-B:
   no onboarding path sets or replaces the app PIN while any wallet record exists). The PIN
   entered there is held for that stay in the foreground only (`ForegroundVisits`, counted in
   `MainActivity.onStop`): after the app has been left, the same step (`CurrentPinStep.kt`) asks
   again at the write, and the ViewModel refuses a write without it.
   `PinManager.setPin(pin)`:
   - Generates 32-byte salt (`SecureRandom`).
   - Hashes PIN with Argon2id (t=3, m=64 MiB, p=4). Falls back to
     PBKDF2-HMAC-SHA256 (600k iterations) if Argon2 unavailable.
   - Stores the method, salt and hash in
     `noBackupFilesDir/dgb_pin_store.bin`, sealed with AES-256-GCM under
     its own Keystore key (`FilePinStore.kt`).
7. **Seal the phrase and build the native wallet.** Runs in PIN setup,
   once the PIN has landed (`OnboardingViewModel.createWallet` →
   `WalletManager.createWallet`):
   - The seed key is probed. On a device with a secure lock screen the key
     is `dgb_wallet_master_v2`, usable only within 300 s of a device
     unlock; if that has lapsed there is one device-credential prompt. A
     device with no lock screen gets the unbound key and a warning.
   - The phrase (as bytes) is encrypted with it: `AES/GCM/NoPadding`,
     96-bit random IV, 128-bit auth tag.
   - `NativeBridge.createWalletFromBytes(phrase, passphrase)`: the C core
     derives the 64-byte seed (PBKDF2-HMAC-SHA512), the BIP 32 master keys
     and the wallet's trees (BIP 84, BIP 86, and the legacy `m/0'` tree it
     also watches), fills each up to the gap limit, and zeroes its copies.
   - The record is written to `SharedPreferences("dgb_wallet_seed")` in one
     commit: ciphertext, IV, fingerprints, creation time, and the wallet's
     properties. Local `ByteArray`s are zeroed in `finally`.
8. **Biometric offer.** If the device has a strong biometric enrolled, a
   screen offers "Enable" or "Skip for now". The answer is not stored:
   biometric unlock is available either way (public issue #217).
9. **Navigate to home.** `WalletManager.walletState` is `Unlocked`.
   `MainActivity.startSyncService()` fires; sync begins
   (see [App start](#app-start-with-existing-wallet)).

## Recover from seed

Path from landing screen through mnemonic input to a populated wallet
at the chain tip.

1. **User taps "Recover Existing Wallet"** on landing.
2. **Mnemonic entry.** `MnemonicInputScreen.kt` presents 12-word or
   24-word input, an optional passphrase, and a warning not to restore a
   phrase from the "DigiByte Wallet" app by Sigma Systems. Per-word fields
   with live autocomplete against the BIP 39 English wordlist.
3. **Normalize and validate.** Mnemonic normalized to lowercase,
   stripped of extra whitespace; each word must be in the wordlist and the
   BIP 39 checksum correct. Failure → inline error, user corrects.
4. **Where the phrase is from.** `PhraseSourceScreen.kt`: this app or the
   DigiByte app, Coinomi, another wallet, or not sure. The answer decides
   the wallet's Digi-ID identity, and for "Coinomi" and "Another wallet"
   also turns on the older account trees `m/44'/20'/0'` and
   `m/49'/20'/0'`. The trees cannot be turned off later. A restore without
   an answer is refused.
5. **Optional check.** `RecoveryScanScreen.kt` offers to look for coins on
   other address formats. It sends the addresses the phrase derives to
   DigiScope, says so first, and runs only on a tap.
6. **Recovery date.** `RecoveryDateScreen.kt` offers years,
   then the quarters of the chosen year (or any time in it), and "I don't
   remember", which scans from the start of the chain. The period's start is where the scan
   begins. "Start" writes nothing yet.
7. **PIN setup.** Same as create-new-wallet step 6. The PIN is stored
   before anything of the wallet is (since 4.1.6), so a stop at any point
   leaves no wallet, or a wallet behind its PIN.
8. **Seal and open.** `OnboardingViewModel.recoverWallet` refuses unless
   the flow holds the PIN, then does what create-new-wallet step 7 does
   through `NativeBridge.recoverWalletFromBytes(phrase, creationTimestamp,
   passphrase, accounts)`. The C core watches the BIP 84, BIP 86 and
   legacy trees (`m/0'`, HMAC key `"DigiByte seed"`; see
   `docs/derivation/LEGACY_DERIVATION.md`), plus the account trees when
   turned on. Coins on any of them are found by compact filters on the
   device.
9. **Sync.** Same as [App start](#app-start-with-existing-wallet), from
   the recovery date forward. No send starts until the wallet's history is
   complete.
10. **UI feedback.** Sync progress shown as percentage; transactions
    appear in the history list as the scan encounters them. If the wallet
    is still empty at the tip, a home card offers Recover funds.

## Send transaction

Path from "Send" button tap through broadcast to tx visible in history.

1. **Enter Send screen.** `SendScreen.kt`. Review & Send
   needs at least one connected peer and a synced wallet; with no peer a
   banner says so.
2. **Address input.** User types, scans QR, or pastes. If a
   `digibyte:` URI, `DigiByteUri.parse` extracts amount/label/message.
   `NativeBridge.isValidAddress(addr)` returns whether the address is a
   valid DigiByte address.
3. **Amount input.** DGB or fiat; `WalletViewModel.price` provides
   the conversion for display. Final amount is satoshis internally.
4. **Fee selection.**
   - Default: fixed tier at DigiByte's minimum relay fee (`DEFAULT_FEE_PER_KB`
     = 100 sat/byte). Confirms in ~15 s on mainnet.
   - Custom: user enters total fee in DGB; `SendViewModel` warns amber
     if below relay minimum, red if zero.
5. **User taps "Review & Send."** `SendViewModel.requestConfirm()` asks
   the send gate first (`SendGate`, the core's `BRSendGate.h`). If an
   earlier send of this wallet has fewer than 3 confirmations, or the
   wallet's history is not complete, no review opens and the screen says
   why (see the next section).
6. **Prepare.** `TransactionBuilder.prepareTransaction`: the C core picks
   the coins, builds the unsigned transaction and quotes its fee. DigiAsset
   outputs are never picked. → `SendState.Confirming`; the dialog shows the
   values of exactly those bytes.
7. **Biometric or PIN.** `SpendAuth`: a biometric prompt if the device has
   a strong one enrolled, with "Use PIN" as the way out; otherwise the PIN.
8. **Sign.** `NativeBridge.signPreparedTransaction` checks the prepared
   bytes against the approved address, amount and fee, asks the gate
   again, and signs each input with its own key (ECDSA for P2PKH, P2WPKH
   and P2SH-P2WPKH, Schnorr for Taproot).
9. **Save, then publish** (`SendOrder.send`), under the save lock:
   register the send in the wallet, write the wallet's transactions to
   disk, record it, then `BRPeerManagerPublishTx`. If the save does not
   land, the send is taken back and nothing is published. With Dandelion
   on, the publish goes to one stem peer first.
10. **UI feedback.** "Success" once a peer has taken the transaction, "Sent,
    not yet relayed" (`SendState.NotYetRelayed`) otherwise. The history list shows it at 0
    confirmations until a block containing it is found.
11. **If no peer relays it,** a sweep re-publishes it, with any unconfirmed
    transaction it is built on first.

DigiDollar and DigiAsset sends follow the same gate and the same order. An
asset send is also refused unless the indexer confirms what each input
holds and the asset's transfer rules are proven to allow it.

## The next send, the waiting send, and cancel

New in 4.1.6. Design and owner decisions:
`docs/superpowers/specs/2026-11-22-tx-queue-design.md`.

1. **One send in flight.** A new send starts only when every earlier send
   of the wallet has 3 confirmations.
2. **One waiting send.** Meanwhile the user can store one request ("Send
   when the last one has confirmed"). It holds what to pay and to whom:
   nothing is signed, no coin is reserved. When its turn comes the app
   notifies, and the user reviews and approves it like any send. It is
   never sent by itself. While one is stored, no other send starts.
3. **Cancel this send.** For an unconfirmed send the wallet can build a
   payment to itself that spends one of the same coins
   (`NativeBridge.cancelSend`, `BRCancelSend.h`), behind the PIN or
   biometric. Either the cancel or the original confirms, never both; the
   app says "cancelled" only once that is certain. Some sends offer no
   cancel (BUG-BOUNTY.md, known issues), and the screen says so.
4. **History not complete.** After a restore, a rebuild or a manual
   rescan, no send starts until the wallet has caught up.

## Receive and confirm transaction

Path from a sender broadcasting a tx to our address through to a
confirmed entry in history.

1. **Peer gossip.** Some peer on the network has the tx in its
   mempool and sends us `inv MSG_TX` during normal p2p chatter.
2. **Compact-filter match (current path).** As the CF sync layer
   works through block heights, the C core requests that block's
   compact filter (BIP157/158 `getcfilter`/`cfilter`, GCS-encoded) and
   matches it against the wallet's watched address/outpoint set — no
   filter is ever sent to the peer (no `filterload`), so the address
   set never leaves the device. On a match, the peer is asked for the
   full block (`getdata`) and the tx is delivered to the C core via
   `_peerRelayedTx`. A per-height CF scan ledger (see
   `docs/superpowers/specs/2026-07-25-cf-scan-ledger-design.md`) tracks
   which heights have been fully evaluated, so a dropped or
   misbehaving-peer filter can't silently leave a permanent gap in
   scan coverage.
3. **Wallet register.** `BRWalletRegisterTransaction` is called in
   the C core. The tx is added to `allTx`; `BRWalletBalance` updates
   on the next query.
4. **Callback to Kotlin.** `bridge_txStatusUpdate` callback fires;
   Kotlin `NativeCallback.onTransactionStatusUpdate` receives it.
5. **UI poll picks up the tx.** `WalletViewModel.pollNativeBalance`
   runs every 5 s; next cycle fetches `getBalance` and
   `getTransactionDetails`; new tx appears with 0 confirmations.
6. **Confirmation by depth.** The compact-filter match happens
   against a block whose header is already connected in the local
   header chain (headers sync ahead of filter content), so
   `BRWalletRegisterTransaction` sets the tx's blockHeight at
   detection time — there is no separate merkleblock message to wait
   for. Confirmations accrue as later blocks extend the chain past
   that height.
7. **Confirmation count updates.** `WalletViewModel` computes
   confirmations as `currentHeight - txHeight + 1` on each poll
   cycle. Compose UI recomposes the tx row.
8. **Persistence.** The bridge hands blocks, filter headers, the scan
   ledger and peers up through callbacks; Kotlin writes the first three to
   files in `filesDir` (`saved_blocks`, `saved_filter_headers`,
   `saved_cf_ledger`, each `.bin`), the wallet's transactions to
   `saved_transactions.bin`, and the peers to
   `SharedPreferences("dgb_sync_data")`.
9. **If the block is missed.** A transaction still unconfirmed is looked up
   by its ID at the lookup server, at most every 5 minutes
   (`SyncService.maybeRunConfirmationReconcile`).

## App start with existing wallet

Cold start through to data-flowing sync.

1. **Process start.** Android spawns the `app.aroundtheblock.wallet` process;
   `MainActivity.onCreate` runs.
2. **Hilt wiring.** `AppModule` provides
   `WalletManager`, `PinManager`, `KeyStoreManager`, `OkHttpClient`,
   `TorManager`, `WalletConfigDao`, etc.
3. **Room DB ready-check.** The SQLCipher-encrypted DB is opened through
   `DatabaseKeyProvisioner`. A database that cannot be opened is set
   aside under another name, never deleted, and a new one is made. A
   Keystore that cannot answer gives this run a temporary in-memory
   database. The seed record (`dgb_wallet_seed`) is not touched.
4. **Wallet state check.** `WalletManager.walletState` is `Locked`
   while the seed is sealed. `startDestinationFor` picks the unlock
   screen, or, with a wallet and no PIN, [Lost PIN](#lost-pin). A PIN
   store that cannot be read gets its own screen, never PIN setup.
5. **PIN or biometric.** With a strong biometric enrolled the prompt
   opens by itself, also while a wrong-PIN cooldown is running, and
   success resets the wrong-PIN count (public issue #217). For a PIN,
   `PinManager.verifyPin(pin)`:
   - Loads the method, salt and hash from the PIN store.
   - Recomputes hash with Argon2id or PBKDF2 as appropriate.
   - Constant-time compare against stored hash. After 3 wrong tries,
     cooldowns of 1, 5, 30 and 60 minutes.
6. **Seed unseal** (`WalletManager.restoreFromDisk`):
   - Reads ciphertext and IV from `dgb_wallet_seed` and decrypts with
     the seed key. If the device was last unlocked more than 300 s ago,
     Android's device-credential prompt comes first.
   - `NativeBridge.restoreWalletFromBytes(phrase, …)` builds the native
     wallet with the saved transactions. Buffers zeroed in `finally`.
   - `WalletManager.walletState` → `Unlocked`.
7. **UI renders wallet screen.** `AppNavigation` routes to the
   `Wallet` destination; `WalletScreen` collects
   `WalletViewModel.balance`, `.transactions`, `.peerCount`,
   `.syncState`.
8. **Sync service starts.** `MainActivity.startSyncService()`
   → `ContextCompat.startForegroundService(SyncService::class)`.
9. **Tor start (if enabled).** `SyncService.startSyncWithTor()`:
   - If Tor preference is enabled, `TorManager.start()` spins up
     kmp-tor (no-exec, in-process), waits up to 90s for bootstrap.
     On success, `NativeBridge.setSocksProxy("127.0.0.1", port)`.
   - On failure: `NativeBridge.clearSocksProxy()`, raise the "Tor
     unavailable" banner, and proceed on **direct connections**, for
     peers and for the app's HTTP requests. The same happens after 120 s
     at 0 peers, or if a running Tor stops working. See "What Tor covers"
     in [network-destinations.md](network-destinations.md).
10. **Peer injection.**
    - The cached seeder list is injected (`NativeBridge.injectPeerByIp`).
      If it is over an hour old, `https://api.digiscope.me/api/peers`
      (filter-tagged peers) is fetched in the background; the start never
      waits for it.
    - The user's own node, if paired, is pinned.
    - `startSync()` puts the hardcoded canon filter nodes first.
      Hardcoded DNS seeds from `BRChainParams.h` remain as fallback.
11. **Sync start.** `NativeBridge.startSync()` → C core
    `BRPeerManagerConnect`. Peers open TCP connections, exchange
    handshakes, begin block/header/tx exchange.
12. **Keepalive loop.** `SyncService` launches a 10s coroutine that
    checks `peerCount` and re-injects peers if it drops to zero.
    Wrapped in try/catch (v3.5.10+) so a transient exception doesn't
    silently kill the loop.
13. **MainActivity.onResume hook.** (v3.5.10+) On every foreground
    return, if wallet is unlocked and `peerCount == 0`, fire a
    `NativeBridge.startSync()` directly — escape hatch in case
    the SyncService's keepalive has stalled through Doze.
14. **Status reads are lock-free.** Every `peerCount` / block-height /
    CF-tip / sync-mode poll in steps 12–13 (and in the UI) reads a
    bridge-level `_Atomic` mirror — a pure `atomic_load`, no `PEER_GUARD`,
    no `g_peerManager` deref. The mirror is refreshed from the native
    accessors only at safe sites (peer-thread callbacks + guarded-mutator
    tails; `keepAlivePeers` is the ~10s heartbeat), so a status read is
    decoupled from `startSync`/teardown and can't block the poll loop or
    ANR the main thread. `NativeBridge.isStatusStale()` (bound
    `STATUS_STALE_MS`) is the separate freshness flag distinguishing a
    real "0 peers" from a frozen loop. Sync progress comes from the
    pushed `onSyncProgress` callback (cached), falling back to a Kotlin
    computation over the mirrored heights + a persisted `syncStart`
    anchor when no push has arrived yet.

## Lost PIN

A wallet is stored but no PIN is (since 4.1.6).

1. **Cold start** goes to `LostPinPhraseScreen.kt`, not to PIN setup.
2. **The user enters a stored wallet's recovery phrase** (and passphrase).
   `LostPinRecovery` compares it with the wallet records on the device.
3. **On a match** the wallet is opened and PIN setup stores a new PIN. The
   match is held in memory only: a restart asks for the phrase again.
4. **No match** changes nothing. Without the phrase the app cannot be
   opened again; it does not offer a new PIN.

## Upgrade between versions

Clean upgrade (old version → new version) from the user's
perspective.

1. **UpdateChecker asks once per launch.** Sideload builds only
   (`SelfUpdatePrompt.kt`); a Play install is updated by Play.
2. **GitHub `/releases/latest` query.** HTTP GET
   `https://api.github.com/repos/JohnnyLawDGB/aroundtheblock-wallet-releases/releases/latest`.
3. **Version compare.** `UpdateChecker.isNewer(remote, local)` parses
   semver; returns an `AppUpdate` if the remote is strictly newer.
4. **User sees UpdateDialog.** Clicks "Download"; launches a browser
   against the GitHub release APK URL.
5. **APK install.** User accepts the Android installer prompt.
   Android validates the APK signature against the installed app's
   signer. Every build of `app.aroundtheblock.wallet`, Play or sideload,
   has the same signer, so either can update the other. The retired
   `io.digibyte` app is a different app with a different key: it cannot
   update to this one, and its users move by restoring their phrase
   ([SIGNING.md](SIGNING.md)).
6. **App first-launch post-upgrade.** Android starts the new process.
   Seed prefs, sync data, PIN hash — all preserved. Wallet unlocks
   normally.
7. **After the first unlock.** Database migrations run in order. The
   post-upgrade reconcile looks up the wallet's own unconfirmed
   transactions by ID, once per version; it sends no address. An update
   can also schedule a one-time history rebuild
   (`HistoryRebuildOnUpgrade`), during which sends wait.
8. **Sync resumes.** Same as [App start](#app-start-with-existing-wallet)
   from step 8.

### What if the install fails

- **Signature mismatch.** The installed app is not this one, or the APK is
  not ours. Do not uninstall a wallet to force it; check the file first
  ([VERIFICATION.md](../VERIFICATION.md)).
- **Corrupt persisted state.** A database that cannot be opened is set
  aside and a new one made. After repeated crashes at start `BootGuard`
  clears the saved sync data; the seed is kept and the wallet syncs again.
- **Native crash on startup.** Seed remains sealed; the user waits for a
  fixed build, which installs over it, or restores from the seed phrase
  on a clean install. Android does not install an older version over a
  newer one.
