# Keystore auth-binding — the seed key requires a recent device unlock

**Status:** In progress (branch `feat/keystore-auth-binding`)
**Provenance:** Audit CRITICAL-1 open half → THREAT_MODEL known-limitation #4 →
ROADMAP Phase 2 ("Keystore auth-binding", next after Digi-ID key isolation, shipped PR #66).

## Problem

The AES-256-GCM Keystore key wrapping the seed (`dgb_wallet_master`) is created with no
`setUserAuthenticationRequired` — any code that reaches `keyStoreManager.decrypt()` can
decrypt the seed with the device locked. The app-level PIN is bypassable by a compromised
app process. Binding was tried once (10s window, v3.0.x) and removed in `256522c2` after
real crashes: API 28 `UserNotAuthenticatedException` on encrypt-before-auth, API 33
keygen `InvalidAlgorithmParameterException` with no lock screen, API 35 auth-state
inconsistency. The roadmap's ask: revisit **with per-API-level probing** — never crash.

## Design

### Binding policy (pure function, unit-tested)

`seedKeyBindingFor(apiLevel, deviceSecure)`:
| Condition | Binding |
|---|---|
| `!deviceSecure` (no PIN/pattern/password on the DEVICE) | `NONE` — keygen would throw (the API 33 crash); unbound key, exactly today's behavior |
| API 30+ | `setUserAuthenticationParameters(300, DEVICE_CREDENTIAL \| BIOMETRIC_STRONG)` |
| API 26–29 | `setUserAuthenticationRequired(true)` + `setUserAuthenticationValidityDurationSeconds(300)` |

300s window: every seed decrypt in the app is a foreground flow (UnlockScreen post-PIN,
lost-PIN restore, SeedView, recovery/sweep — verified; the background-capable Keystore
user is the SQLCipher DB key `dgb_db_passphrase`, a different alias, deliberately
untouched), and the user has nearly always unlocked the device within 5 minutes of
reaching them. When they haven't, the typed-exception path below prompts instead of
crashing — the API 28 failure was the *absence* of that path, not the binding.

### New key + blob, migration by re-wrap (never in place)

- New alias `<alias>_v2`, new prefs keys `encrypted_seed_v2`/`encrypted_seed_iv_v2`
  (+ `encrypted_pass_v2`/iv for the stored BIP39 passphrase — same door as the mnemonic).
- **New wallets** (create/recover): try the auth-bound key first; if keygen or the first
  encrypt fails for ANY reason, fall back to the legacy unbound path — onboarding must
  never crash or block (the API 28 lesson).
- **Existing wallets** migrate inside `restoreFromDisk()` — post-PIN foreground, mnemonic
  just decrypted anyway: create v2 key → encrypt → **verify round-trip decrypt equals** →
  re-wrap passphrase blob if present → commit v2 prefs → only then delete the legacy
  blob + legacy Keystore key. Any failure aborts quietly and retries next unlock; the
  wallet is never left between states (v2 written atomically before legacy removal;
  a crash between the two leaves both blobs and v2 wins on next load).

### Typed failure instead of a crash

`KeyStoreManager` wraps auth-bound ops: `UserNotAuthenticatedException` →
`KeystoreUserAuthRequiredException`; `KeyPermanentlyInvalidatedException` →
`KeystoreKeyInvalidatedException`. `loadSeed()` propagates them (today it swallows to
null → "unlock failed", indistinguishable from corruption). UnlockScreen catches the
auth-required case, runs a `BiometricPrompt` with
`DEVICE_CREDENTIAL | BIOMETRIC_STRONG` (no negative button — required by the API when
DEVICE_CREDENTIAL is allowed; this is also what refreshes a timeout-bound key's window),
and retries the restore once. The lost-PIN path does the same.

### The honest trade-off (recorded, not hidden)

A timeout-bound key is **permanently invalidated when the user removes their device lock
screen**. From then the v2 blob is undecryptable and the wallet must be restored from
the written recovery phrase. This is the standard price of auth binding (the recovery
phrase is the recovery); the invalidated case surfaces as its own message ("device lock
was removed — restore from your recovery phrase"), never as a generic unlock failure.
Devices with no lock screen never migrate (policy `NONE`), so nobody is moved onto a key
they could invalidate without ever having chosen a lock screen.

## Deliverables

1. `SeedKeyBinding` policy (pure) + unit tests; source-gate test that `createAuthBoundKey`
   probes and binds (same pattern as `KeyStoreHygieneSourceGateTest`).
2. `KeyStoreManager`: `createAuthBoundKey/encryptAuthBound/decryptAuthBound/hasAuthBoundKey`,
   typed exceptions, `deleteKey()` clears both aliases.
3. `WalletManager`: v2-aware `persistSeed`/`loadSeed`/`loadPassphrase`, migration in
   `restoreFromDisk`, public `decryptStoredMnemonic/decryptStoredPassphrase` (SeedView
   stops reading prefs raw).
4. `BiometricAuth.authenticateDeviceCredential`; UnlockScreen + lost-PIN retry paths.
5. `KeyStoreManagerTest` additions (auth-bound round-trip under `assumeTrue(deviceSecure)`).
6. THREAT_MODEL #4 + ROADMAP updated in-PR. Device test on the Note 8 (API 28 — the
   historically crashy level) including the live migration of a real wallet.

## KS-BIND — bound from creation (owner security decision)

**Invariant.** When the device has a secure lock screen at wallet creation or restore, the seed
is wrapped under the auth-bound `_v2` key when the record is first written, not only after a later
unlock migrates it. When the device has no secure lock screen, the app says so: a notice at setup,
and a status line in Security settings ("Wallet key") showing whether the seed key is tied to the
device lock.

**What the `_v2` window allows.** The key opens for `SEED_KEY_AUTH_WINDOW_SECS` (300 s) after *any*
device authentication: the keyguard unlock that opened the phone counts, and so does a
`DEVICE_CREDENTIAL` prompt. `sealRecord` already tried the bound key first, but a create or restore
that reaches its record write more than 300 s after the phone was unlocked (writing 24 words down
takes longer than that) got `UserNotAuthenticatedException` on the first encrypt and fell back to
the legacy key without saying anything. The wallet then stayed unbound until the next unlock.

**Design.** `WalletManager.prepareSeedKeyForNewRecord()` probes the bound key with a throwaway
encryption just before the record write and answers a `SeedKeyReadiness`
(`seedKeyReadinessFor(deviceSecure, probe)`, pure):

| Probe | Readiness | The step does |
|---|---|---|
| device not secure | `NO_LOCK_SCREEN` | no keygen at all (the API 33 crash); legacy key; notice at the end of setup |
| `READY` (window open) | `READY` | writes with no prompt: the usual case |
| `AUTH_REQUIRED` (window lapsed; the API 28 encrypt-before-auth case) | `NEEDS_DEVICE_CREDENTIAL` | ONE device-credential prompt, then writes |
| `UNAVAILABLE` / `INVALIDATED` (keygen refused, the API 35 inconsistency, vendor quirks) | `UNAVAILABLE` | no prompt, since it would not help; legacy fallback |

The prompt sits **at the step that writes the record**: PIN setup, after the PIN is confirmed, for a
create (before `createWallet`) and, since RESTORE-PIN-FIRST (4.1.6), for a first-run restore (before
`recoverWallet`). A restore used to write its record at its start button, before PIN setup, and
asked there. In both cases no
wallet is open yet, so the prompt's `onStop` locks nothing. Nothing here blocks onboarding: a
declined prompt, no activity or any error lets the write go ahead, `sealRecord` falls back exactly
as before, and the existing migration still moves the wallet the next time the app opens the
wallet's key. On API 28–29 the
prompt allows `BIOMETRIC_WEAK`, and a weak-biometric success opens no Keystore window, so that case
also falls back without crashing.

The probe writes nothing to the wallet record and reads no secret. **Existing wallets are
unchanged**: no new migration is added, and the unlock-time migration is untouched. An invalidated
`_v2` key that no record uses (a lock screen removed during an abandoned onboarding) is *not*
deleted by the probe, because nothing deletes a key outside the user's wipe. New creates then fall
back to the legacy key until a wipe. This is recorded as an owner decision.

The decision is one function, `prepareSeedKeyThenPrompt(prepare, prompt)` in core
(`SeedKeyPreparation.kt`): it runs the probe off the main thread and, on `NEEDS_DEVICE_CREDENTIAL`
only, runs the prompt once and awaits it (bounded at `SEED_KEY_PROMPT_TIMEOUT_MS`, 180 s, so a
prompt whose answer never arrives cannot hold the write back; a prompt that throws is contained). It
runs in `OnboardingViewModel.createWallet(seedKeyPrompt, …)` / `recoverWallet(seedKeyPrompt, …)`, in
the SAME `viewModelScope` coroutine as the write: a screen that leaves composition while the prompt
is up (activity recreated, navigated away) cancels nothing, so a saved PIN is never left without its
record. The app's `seedKeyPromptFor` only builds the prompt (it needs an activity); the core tests
call `prepareSeedKeyThenPrompt` with a fake prompt. The PIN keypad takes no input while the wallet is
being created, so a second create or restore cannot start in the gap the probe and prompt open.

**Probe to seal.** `createWallet` / `recoverWallet` seal the record (`sealForNewRecord`) BEFORE the
native create or restore, then store it after. Sealed after, a derivation that ran past the end of
the window left a READY probe's record on the legacy key without a prompt. What remains between a
READY probe and the seal is a dispatcher hop (milliseconds); a window that lapses inside it still
falls back to the legacy key silently. The Keystore does not say how much of a window is left, so a
"READY but nearly out" probe cannot be told apart; this residual is part of option (a) below.

Keystore auth failures are recognised anywhere in the cause chain (`keystoreAuthFailureOf`), since
some vendor Keystores raise not-authenticated at `doFinal`, wrapped as an `IllegalBlockSizeException`
whose cause is a `KeyStoreException`. Read only at the top level, that probe answered `UNAVAILABLE`
and the create fell back without a prompt.

**Status line.** `WalletManager.seedKeyStatus()` →
`seedKeyStatusFor(hasWallet, recordBound, boundKey, deviceSecure)` (pure). The record alone is not
evidence: removing the device lock invalidates the `_v2` key for good (API 31+ deletes it), and a
lock set again later does not bring it back. So the key is asked too (`BoundKeyState`: a throwaway
ENCRYPT that succeeds or refuses with not-authenticated is `USABLE`; absent or permanently
invalidated is not; a Keystore that cannot be asked, or an encrypt that fails in a way not mapped
to either, is `UNKNOWN`, which is read neither as a removed lock nor as a key that opens). States:
`BOUND` (bound record, key `USABLE`, device has a lock), `UNCHECKED` (bound record, key `UNKNOWN`:
no claim is made, and Security settings hides the line for that visit), `LOCK_REMOVED` (bound record
whose key no longer opens, or no lock now: the text tells the user to check the phrase or move funds
while the wallet is still open, since the next cold start needs the phrase), `PENDING` (legacy key
on a secure device; moved the next time the app starts and opens the wallet's key: the warm unlock
does not decrypt the seed, so it does not migrate), `CANNOT_BIND` (legacy record beside an
invalidated leftover `_v2` key: the move can never happen on this install, so `PENDING` would be a
false promise; a wipe and restore binds it), `NO_LOCK_SCREEN`, `NO_WALLET`. The row is not
clickable.

**No-lock notice.** *Superseded by KS-LOCK-WARN below (2026-12-18).* It was shown once per install,
marked due by PIN setup, so a wallet that never passed through PIN setup on this build saw nothing.

**Owner decision (flagged, not built).** Binding at creation is best effort. A declined or cancelled
prompt, a weak-biometric success on API 28–29, a missing activity, a refused keygen or an
invalidated leftover `_v2` key all land the new record on the legacy key, and setup says nothing
(the status line reads `PENDING`, or `CANNOT_BIND` for the leftover key). Options: (a) accept the
silent fallback (built); (b) show a short "not tied yet" notice whenever the readiness was
`NEEDS_DEVICE_CREDENTIAL` and the record still landed legacy; (c) delete an invalidated `_v2` key
that no stored record references (it wraps nothing), so new creates can bind. (c) touches the rule
that nothing deletes a key outside the user's wipe, so it is the owner's. Two more cases sit under
(a): the millisecond probe-to-seal residual above, and `PENDING` on a secure device whose keygen is
always refused (the API 35 inconsistency, vendor quirks): it says the key "will be tied" at the next
start, which on that device never happens. A `PENDING` variant for "keygen refused" would need the
refusal recorded at seal time; not built.

Tests: `SeedKeyBindingTest` (literal rows for API 26–37 × secure/insecure, readiness, and every
record × key × lock status combination), `KeystoreAuthErrorMappingTest` (wrapped forms),
`SeedKeyBindAtCreationTest` (through `prepareSeedKeyThenPrompt`: create and restore with the window
open or lapsed, a declined prompt, no activity, a throwing probe, no lock screen, refused keygen, an
invalidated key, an existing wallet left unchanged, and the status line against a deleted,
invalidated, lapsed or unaskable key), the app's `SeedKeyBindingStepTest` (the shipped prompt
decision through the real `OnboardingViewModel`, including a screen scope cancelled while the
prompt is up) and `SeedKeyBindAtCreationWiringTest` (both screens hand the prompt to the ViewModel
and launch nothing of their own around the write; the ViewModel prepares before each write in one
coroutine; notice flags and the bounded, due-first wait in `MainActivity`; keypad guard; the status
row). `SeedKeyBindAtCreationTest` also covers a create and a restore whose native step outlasts the
window (sealed bound), and a key that throws an unmapped error (`UNCHECKED`, not `BOUND`).


## KS-LOCK-WARN — warn hard while the phone has no screen lock (2026-12-18; owner decision 2026-12-24: warn, ships in 4.1.6)

**Why.** KS-BIND binds the seed key only where the phone has a secure lock screen. On a phone with
none, the seed key stays the unbound legacy key and the app PIN is the only gate, and the once-per-
install notice was easy to wave away and never reached wallets set up on earlier builds.

**What changes.**
- The warning (`NoScreenLockNotice`) is shown at setup, as before, and **at every cold start** once
  the wallet is unlocked behind its PIN, for every wallet, existing ones included, while
  `KeyguardManager.isDeviceSecure` is false. Nothing about it is stored: "Not now" quiets it for the
  rest of this process only (`NoScreenLockNoticeFlags.dismissedThisProcess`), and the next start of
  the app warns again. One pure rule: `noScreenLockWarningOwed(deviceSecure, dismissedThisProcess, onScreen)`.
- The warning has a **"Set a screen lock"** button that opens Android's own screen for it
  (`DevicePolicyManager.ACTION_SET_NEW_PASSWORD`, falling back to `Settings.ACTION_SECURITY_SETTINGS`;
  any `RuntimeException` moves to the next, `startFirst`). When neither opens, a short message says
  where to go (`ksb_warn_no_settings`).
- **What the texts promise.** The warning and the `PENDING` status line say the same: the key is tied
  when the user comes back, or the next time they open the app soon after unlocking the phone. That is
  the 300 s window measured below; neither text promises more.
- **Bind on return.** Leaving for settings locks the UI as any stop does. When the user comes back and
  unlocks with a lock now set, MainActivity calls `WalletManager.bindSeedKeyNowIfPending()` once: it
  decrypts the legacy record, which runs the existing verified re-wrap (`migrateSeedKeyIfNeeded`), and
  zeroes the bytes. Best effort: if the auth-bound key's 300 s window is not open, it changes nothing and
  the unchanged migration runs at the next cold start (the status line reads `PENDING` meanwhile).
  It covers the wallet that is open; other wallets move when they are next opened, as before.
  Measured on emulators (2026-12-24): on API 35 setting the lock opens the window, so the bind on
  return lands; on API 28 (validity-duration key) it does not, so the bind defers (status `PENDING`,
  `KeystoreUserAuthRequiredException`, no crash) and the seed moves at the first cold start that
  follows an unlock of the phone itself. A cold start with no phone unlock in between still defers.
- **One migration at a time.** The bind on return can meet an unlock's or a signer's legacy decrypt.
  `migrateSeedKeyIfNeeded` runs under a lock per seed record (`SEED_MIGRATION_LOCKS`, process-wide,
  whichever `WalletManager` asks) and checks for a v2 record again inside it, and
  `KeyStoreManager.createAuthBoundKey` is synchronized: without both, two migrations could each
  generate a bound key, the second replacing the first, and a v2 sealed under the first would land with
  the legacy key deleted. A leaf lock: held only around synchronous Keystore and prefs calls, never
  across a prompt or another lock. Gate: `SeedKeyMigrationConcurrencyTest` (red without the lock: the
  seed no longer decrypts). `BindSeedKeyNowTest` covers the bind on return itself.
- **One copy at a time.** A create or a first-run restore runs MainActivity's check and PIN setup's together, and
  MainActivity's could decide before setup's copy was up, then show a second copy after "Not now"
  (seen on the API 28 emulator). The flags are snapshot state and MainActivity decides again as it
  draws: its copy yields to setup's, never outlives a "Not now", and never draws over a locked wallet.
  PIN setup marks its copy on screen only from the dialog's own `DisposableEffect`, so a setup screen
  that leaves composition before drawing it cannot quiet the warning for the rest of the process.
- The once-per-install flags (`ksb_no_lock_notice_due` / `_ack` in `dgb_settings`) are no longer read
  or written. Values left on disk by earlier builds are ignored.

**Warn, not require (owner decision, 2026-12-24).** Mark decided that KS-LOCK-WARN ships in 4.1.6
as a warning, not a requirement. The app does not refuse to run without a lock screen:
- for an **existing** wallet a hard requirement would lock a user out of funds the day their lock is
  removed, which this design must never do;
- for a **new** wallet, requiring a lock at setup is possible (refuse to finish PIN setup while
  `isDeviceSecure` is false). It is not built: it would block onboarding on phones whose Keystore
  refuses bound keys anyway (the API 33/35 history), where the lock buys nothing for the seed key.
  It stays unbuilt under the 2026-12-24 decision. Were it ever wanted, it is one gate in
  `PinSetupScreen` ahead of both writes, `viewModel.createWallet` and `viewModel.recoverWallet`.

Tests: `SeedKeyBindAtCreationWiringTest` (the KS-LOCK-WARN cases: the pure rule, the per-process flags,
setup and cold-start wiring, the bind on return gated on a trip to settings, nothing stored).
