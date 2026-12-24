# RESTORE-PIN-FIRST: design note (RPF-NOTE)

Status 2026-12-24: **note written; built on `feat/restore-pin-first` beside it; the questions in
§6 are open.** Gated ([R8]): it changes when the app PIN is stored relative to the seed record.

The basis is the owner's answer to Q2 of
`docs/superpowers/specs/2026-11-19-lost-pin-phrase-first-design.md` (2026-11-19): "the restore
becomes PIN-first, as its own small owner-gated change after this one". Its companion,
LOST-PIN-PHRASE-FIRST, is merged (#342): a wallet record with no PIN asks for a phrase before a new
PIN can be set. Plan row: `docs/superpowers/plans/2026-12-02-4.1.6-completion-roadmap.md` §3.4.

Invariant: **a first-run restore never leaves a seed record on the device without the app PIN.**
The PIN is stored before the record is written, so a stop at any point leaves either no wallet, or
a wallet behind its PIN. The lost-PIN phrase screen is then reached only after a fault (cause (c)
of the design: the PIN store file lost while the record stays), never by a stopped restore.

Code read at `develop` 2f5af3f3f.

## 1. The restore today, as the code runs it

A first run (`OnboardingMode.FIRST_RUN`), on a device with no wallet record:

1. `mnemonic_input` → `restore_source` → `recovery_date` (screens only; the phrase, passphrase, the
   answer and the date are in `OnboardingViewModel` memory).
2. **Start Recovery** (`RecoveryDateScreen.kt:152-184`) calls `viewModel.recoverWallet(prompt)`:
   1. `refusedWithoutCurrentPin` (only bites when another wallet and its PIN are stored);
   2. KS-BIND: `prepareSeedKeyThenPrompt` (`OnboardingViewModel.kt:563-565`): a probe of the `_v2`
      key and, when the 300 s window has lapsed, ONE device-credential prompt;
   3. `onboardingPin.clearStalePin()` (`:587`): with no record on the device, the PIN store is
      cleared;
   4. `walletManager.recoverWallet` (`WalletManager.kt:394-`): the seed is sealed in memory, then
      - with no account trees: the native restore, then the record write
        (`recoverNative` && `storeSeedRecord`, `:427-429`);
      - with account trees (Coinomi / another wallet): the record write, then the native open
        (`recordThenOpen`, `:495-527`; a failed open takes the record back);
   5. on success the LOST-PIN process mark is set for the record (`LostPinMark.set`, `:432`), the
      state is `Unlocked`.
3. Then `pin_setup` (`popUpTo(ONBOARDING_ROUTE)`). The user types the PIN twice; `setPin`
   (`OnboardingPin.setFirstPin`) is let through by the process mark; `pinSetupCreatesWallet()` is
   false (a record is stored), so the screen only checks `isWalletReady()` and goes on.

So the order is **phrase → (seed-key prompt) → PIN cleared → record (before or after native) →
PIN**. Between the record write and the PIN landing, a kill, crash, reboot or a refused PIN write
leaves a record with no PIN: cause (a)/(b) of the lost-PIN design.

## 2. The new order

**phrase → source → date → PIN set → (seed-key prompt) → record + native restore → wallet.**

- **Start Recovery** stores the date and goes to `pin_setup`. It writes nothing, and the
  onboarding entry stays on the back stack (it holds the ViewModel with the phrase).
- `pin_setup`: the PIN is typed twice and stored (`setPin`, the same call as the create). Only
  then, in the same step that writes the create's record today (`createThenGoOn` under
  `pinSetupCreatesWallet()`), the restore runs: `viewModel.recoverWallet(seedKeyPromptFor(…))`.
- The ViewModel's restore **refuses to write unless this flow holds the PIN** (it stored the first
  PIN, or the current one was entered, in this stay in the foreground: `holdsPin()`, the
  INT-2026-11-19-B mark). A restore asked for before the PIN (the old order, or any new caller)
  writes nothing.
- `clearStalePin` goes: with the PIN stored first it would erase the PIN just set (no record exists
  yet). A PIN left by an earlier install is replaced by `setFirstPin`, as the create does.
- `recoverWallet` no longer sets the process mark. The mark existed so the PIN that followed a
  restore could be set without the phrase (Q5 "accepted until Q2 removes the case"); with the PIN
  first nothing needs it. `LostPinRecovery.accept` stays its only setter.
- The first PIN starts clean (review finding, 2026-12-24): `OnboardingPin.setFirstPin` stores it
  through `PinManager.setFirstPin`, which in the same one write drops an owed wipe
  (`pin_wipe_pending`) and the wipe-after-N setting an earlier install or wallet left in the store,
  so the wallet about to be written inherits neither. `setPin` (Settings' `changePin`) keeps them.
- A restore that fails returns to the date screen, which shows the error exactly as today. The PIN
  stays stored with no record, as after a failed create (see §6 Q2).

The screens the user sees, and their order, do not change; only where the "restoring" wait happens
does (after the PIN confirm, on the PIN screen's spinner, as for a create).

## 3. A stop at each point

What is on disk after a kill at each point, and where the next start goes
(`startDestinationFor`, with `anyRecord` = any wallet's record on either network). "Old" is today's
order, "new" this change.

| # | Point (new order) | On disk | Next start | Old order, same moment |
|---|---|---|---|---|
| R1 | before Start, or on `pin_setup` before the PIN lands | no record; no PIN (or an earlier install's) | onboarding | — |
| R2 | PIN stored; seed-key probe or its prompt up | PIN; no record | onboarding (no record: the PIN is not kept, `mustKeepPin` false; the next setup replaces it) | old R2 is "record, PIN cleared, before the PIN screen": **lost-PIN phrase screen** |
| R3 | no account trees: native restore done, record not yet written | PIN; no record | onboarding | old: PIN cleared; onboarding |
| R4 | account trees: record written, native open not finished | PIN + record | unlock; `restoreFromDisk` opens it from the record | old: record, no PIN: **lost-PIN phrase screen** |
| R5 | `recoverWallet` returned; before the biometric offer / wallet | PIN + record | unlock | old: record, no PIN: **lost-PIN phrase screen** (or, warm, `pin_setup` under the mark) |
| R6 | PIN write refused (`PinStoreWriteException`) | nothing new | stays on PIN entry; no record is written | old: record, no PIN: cause (b) |

So no point of the new order is the lost-PIN state, and the LOST-PIN-PHRASE-FIRST rule needs no
change: should the state still arise (the PIN store file lost, cause (c)), the next start asks for
the phrase, as it does today. A start with a PIN and no record (R2, R3) is ordinary onboarding:
with no record a stored PIN guards nothing and is replaced (`OnboardingPin.setFirstPin`).

## 4. KS-BIND's one prompt

One device-credential prompt at most per restore, as today: `prepareSeedKeyThenPrompt` runs once,
inside `recoverWallet`, in the ViewModel's coroutine with the write. It moves from the date
screen's Start to the PIN step, behind the PIN, which is the create's place already
(`PinSetupScreen` hands both writes the same `seedKeyPromptFor`). Nothing new prompts: `setPin`
uses the PIN store's own key (`dgb_pin_store_key`), which is not auth-bound. The biometric opt-in
that follows a new PIN is a separate, optional step, as after a create. The prompt takes the app
out of the foreground; the PIN-held mark is read when the restore is asked for, before the prompt,
so the restore is not refused by its own prompt (the same rule as the create,
`OnboardingKeepsPinTest`). A screen recreated while the prompt is up starts the restore again and
the first run is cancelled before its write, as today (`RestoreRun`).

## 5. Several wallets

- **Adding a wallet (`OnboardingMode.ADD`)** sets no PIN and never calls `recoverWallet`
  (`commitAdd`): unchanged.
- **A first run while another network's wallet and the PIN are stored (INT-2026-11-19-B)**: no new
  PIN. The flow asks for the current PIN on its first screen; `pin_setup` shows no keypad
  (`keepsPin`), asks for the PIN again only if the app has left the foreground since, and then runs
  the restore. The write moves from the date screen to that step; the PIN is never replaced
  (`setFirstPin` refuses, `PinKeptException`).

## 6. Questions for the owner

- **Q1. Where the PIN goes in the restore.** (a) After the date screen, just before the write (this
  build): the screens and their order stay as they are, and the PIN is set once the user has
  committed to a restore. (b) Before the phrase, as iOS (D-5) does. **Recommended: (a).** The
  invariant only needs the PIN before the record; (b) moves a screen and changes the pre-publish
  flow, for nothing the invariant needs. The platforms then differ in screen order, not in what a
  stop leaves.
- **Q2. A restore that fails after its PIN is stored** leaves the PIN with no wallet (as a failed
  create does today). (a) keep it: with no record it guards nothing, the next setup replaces it;
  (b) clear it on failure. **Recommended: (a)**: (b) adds a PIN clear to onboarding, the thing
  `OnboardingPin` exists to keep out, for a PIN no screen asks for.
- **Q3. `clearStalePin` is removed** (its one caller was the restore). A stale PIN from an earlier
  install now stays until the new one lands (between Start and the PIN confirm), where it guards
  nothing because no record exists. (a) remove it (this build); (b) keep it and call it before the
  PIN screen. **Recommended: (a).**
- **Q4. The create gets the same refusal?** The create is already PIN-first by its screen, but its
  ViewModel would still write without the PIN if a new caller asked. (a) leave it (this build:
  restore only, as scoped); (b) add the same `holdsPin()` refusal to `createWallet`.
  **Recommended: (b), as its own small follow-up.**
- **Q5. Pre-publish.** The restore helper now fails a run whose device-credential prompt comes
  before the PIN screen (the old order). (a) keep that assertion; (b) only accept either order.
  **Recommended: (a).**

## 7. Tests

- `RestorePinFirstTest` (app): the real `OnboardingViewModel` and `OnboardingPin` over a fake disk
  (a PIN slot and a record slot). Each row of §3 is a test: the disk after the stop, and
  `startDestinationFor` on it. The order mutation: the restore asked for before the PIN writes
  nothing (old order: a record with no PIN), and the PIN set first survives the restore (old: it
  was cleared).
- Source gates: the date screen writes nothing; `PinSetupScreen` runs the restore after `setPin`,
  under the same stored-wallet answer as the create; `recoverWallet` names no `clearStalePin` and
  no `LostPinMark.set`.
- Updated: `SeedKeyBindAtCreationWiringTest` (the restore's prompt is handed over at `pin_setup`),
  `PinSetupCreateGateTest`, `AddModeGateTest`, `LostPinPhraseCheckTest` (one mark setter),
  `OnboardingPinTest` (no stale-PIN clear).
