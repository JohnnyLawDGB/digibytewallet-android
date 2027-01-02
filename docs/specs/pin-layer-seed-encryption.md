# PIN layer in the seed encryption (PIN-LAYER)

Status: **built for 4.1.7 on PR #345; not merged.** The owner's decisions are of 2026-12-28, 12-29,
12-31 and 2027-01-01. The first independent review (2026-12-31) found the failure paths wrong; "When a
step fails" below is what replaced them. It is a security change, so it is merged only when the owner says so
(`docs/development-process.md`). The runs on phones are still owed (end of this file).

## Why

Today the seed record is sealed by one Android Keystore key (`dgb_wallet_master`, or the
auth-bound `_v2` key under KS-BIND). The app PIN is a gate in front of that: `PinManager`
checks an Argon2id hash and, if it matches, the app asks the Keystore to open the seed.
The PIN never takes part in the encryption.

That leaves one attack the PIN does nothing against: anyone who can run code as the app
(a patched APK on a rooted phone, an instrumentation hook, a debugger) can skip the gate
and ask the Keystore directly. The auth-bound key narrows this to "while the phone is
unlocked", but the PIN itself adds nothing.

With the PIN in the encryption, the seed needs both the Keystore key and a key stretched
from the PIN. Skipping the gate gets the attacker an inner ciphertext they still can't open.

## Key hierarchy

```
PIN ──Argon2id(salt)──▶ KEK ──AES-256-GCM──▶ wraps DK          (DK blob, in the PIN store)
                                            DK ──AES-256-GCM──▶ inner seed envelope
                         Keystore key (unchanged) ──AES-256-GCM──▶ outer record (as today)
```

- **KDF**: the same `Argon2idHash` the PIN store already uses (Signal's argon2, Argon2id,
  t=3, 64 MiB, p=4, 32-byte output). No new library and no homemade primitives; only
  `javax.crypto` AES-GCM and that existing binding.
- **DK** (data key): 32 random bytes, made once. A PIN change re-wraps the DK; it never
  re-encrypts seeds, so a crash mid-change can't leave a seed sealed under a half-written key.
- **DK blob**: `format(1) ‖ salt(32) ‖ iv(12) ‖ ct(32) ‖ tag(16)` = 93 bytes, AAD
  `holdfast/pin-layer/dk/v1 ‖ format`. A fresh salt on every wrap.
- **Inner envelope**: `0x00 ‖ format(1) ‖ iv(12) ‖ ct ‖ tag(16)`, AAD
  `holdfast/pin-layer/seed/v1 ‖ format ‖ wallet context`. The leading `0x00` can never start
  an NFKD BIP39 mnemonic, so a layered record is never mistaken for a plain one (tested
  across several wordlists). The wallet context binds each envelope to its own wallet, so
  one wallet's envelope can't be swapped into another's slot.
- **Outer layer**: the existing Keystore seal, unchanged. Migration, the API 28/33/35
  fallbacks and KS-BIND keep working as they do now.

`unwrapDataKey` never throws and keeps three failures apart: `WrongPin`, `Malformed`, and
`KdfUnavailable`. A broken native KDF must never be shown to the user as a wrong PIN, and
must never count against the rate limiter.

## The honest limit: a short PIN stays brute-forceable offline

A 6 digit PIN has a million values. Anyone who already has the Keystore key
(code running as the app on an unlocked phone, which is exactly the attacker this layer is
for) can copy the DK blob and try every PIN offline. At Argon2id's cost on a phone that is
hours to days, not years. The app's rate limiter does not apply offline.

It is also worth knowing that the PIN store's Argon2id verifier hash is already an offline
oracle for the PIN today. So the layer does not open a new hole; what it buys is:

1. The "patch around the gate" attack stops working on its own. The attacker has to brute
   force, and pay Argon2id's cost per guess.
2. With a long PIN or passphrase, the brute force stops being practical.

Things that would actually raise the bar, for the owner to weigh:

- Allow (or nudge toward) a longer PIN or an alphanumeric passphrase. The layer already takes
  any number of digits from 6 up (see the decisions below); each extra digit multiplies the
  offline work by 10.
- Keep the attempt counter inside secure hardware (StrongBox / a Keystore key with
  `setUserAuthenticationRequired` plus a lockout), so guesses can't be made offline at all.
  This is a bigger change and device support varies.

## Owner decisions

Mark answered 1 and 3 on 2026-12-28 ("Go with your suggestions") and 2 on 2026-12-29 ("Yes").

1. **Fingerprint after a restart: PIN once after a restart, then fingerprint.** A fingerprint never
   opens a layered record stored on disk. It only lifts the screen lock over a seed this
   process has already opened with the PIN (`fingerprintMayUnlock`, `WalletManager.isWalletReady()`).
   - So the first unlock of every process takes the PIN: after a reboot, and also after Android ends the
     app in the background. The release notes say so. The one exception is decision 9 below.
   - No copy of the DK is kept under a biometric-bound Keystore key. That would be a second way in that
     skips the PIN, so the layer would only be as strong as the fingerprint key.
2. **Forgotten PIN: the recovery words are the only way back.** A layered record
   can't be opened without the PIN, so a forgotten PIN is answered by restoring from the
   recovery words, with a clear warning first; any other way back in would weaken the layer.
   The flow reuses LOST-PIN-PHRASE-FIRST: the user types the words first, the wallet is rebuilt
   from them, a new 6+ digit PIN is set, and a fresh DK is wrapped under it. The PIN setup
   screen says, before the PIN is chosen, that the PIN also locks the wallet's keys, that only
   the recovery phrase brings the wallet back if it is forgotten, and that losing both means
   the funds can't be reached (`pin_layer_warning`).
3. **PIN length: 6 or more digits.** `PinSeedLayer.PIN_MIN_DIGITS = 6`, digits only (`pinMeetsRule`),
   checked before the KDF runs. A PIN change to a shorter one is refused over a stored key, with the old
   PIN and key as they were. Every PIN screen has taken exactly 6 digits since onboarding was written, so
   no wallet made by this app should have a shorter PIN; one that does opens as before the layer and is
   layered after a change to a PIN that meets the rule. Taking more than 6 digits needs the PIN screens
   to change from a fixed 6 boxes and is not built.

Answered 2026-12-31 (Mark):

4. **A notice, once.** After the first unlock that makes the key, on the wallet screen: "Your PIN now also
   locks your wallet's keys. If you forget it, only your recovery phrase brings the wallet back.", with
   **View phrase** (Security settings' own "View recovery phrase" step, so the phrase still takes that
   step's warning, the PIN and the fingerprint) and **I have it**. Owed from the commit that stores the
   proven key (`pin_layer_notice`), answered by **I have it**, or by the phrase being on the screen: **View
   phrase** alone is no answer, so someone who cancels on the way sees the notice again, as after a kill. A PIN chosen in PIN setup never owes it: that screen says the same.
5. **"Forgot PIN?" on the unlock screen.** The phrase of a wallet on this phone, then a new PIN; the
   same check as the lost-PIN screen (mainnet first). It answers Q4 of the lost-PIN design, which had
   left it out. How a wrong phrase counts is decision 10. A right one does not clear the counts; the new
   PIN does. A testnet wallet's phrase while a mainnet wallet is on the phone has its own words: Q1 of
   the lost-PIN design still refuses it, and it is never counted. Any other refused phrase gets one
   answer, which also says to check the passphrase; nothing is stored that could tell right words from
   wrong ones. The screen says that every other wallet will ask for its own phrase, and that one whose
   phrase the user does not have can't be opened. Until the PIN is first entered after the update
   (decision 9) nothing is sealed yet, and the screen says instead that every wallet on the phone opens
   with the new PIN. The new PIN always gets a new data key, also when the old one is still in memory,
   so one wallet's phrase never opens another wallet.
6. **A fingerprint during a wrong-PIN cooldown: no.** It neither unlocks nor approves a send, and it
   never resets the wrong-PIN count. Only the right PIN does (`PinManager.fingerprintAllowed`, asked
   before the prompt and again after it). Changed for the state of decision 9 only, by decision 11: there a
   fingerprint outside a cooldown clears the counts.
7. **The BIP39 passphrase stays outside the layer, for now** (see the limits).

Answered 2027-01-01 (Mark, "yes" to all three):

8. **The old wrapped key is kept aside.** When another data key replaces the stored one (a forgotten
   PIN, a lost key after a repair), the stored one goes into `pin_layer_dk_kept` in the same commit,
   labelled with its key ID and still wrapped under the PIN it had. That PIN is needed to open it, and
   it opens only the records that already needed it, so it weakens nothing. Several can be held, 16 at
   most (one for every wallet slot on both networks, so a needed one is never pushed out). Each goes
   once no record names its ID: looked at after a repair and at each unlock that opens the key; all go
   with the PIN store at a wipe. A PIN change re-wraps the same key and touches none of them. 4.1.6 does
   not know the entry and leaves it alone; a PIN changed there leaves the wrapped key under the PIN
   before it, which reads as lost and is kept aside at the repair like any other. **4.1.7 has no screen
   for the earlier PIN**: nothing opens a kept key yet. When it cannot be told what the records need,
   every kept key stays: the directory does not list, or a seed file on disk, or a listed wallet, shows
   no seed (a preferences file the system could not read opens as an empty one). Should more than 16
   pile up that way, those no readable record names go first. Making a key does not ask that, or a file
   left empty would hold up every unlock.
9. **Until the PIN is first entered after the update from 4.1.6, a fingerprint opens the wallet as it
   did.** Someone who always used it may not know the PIN any more, and would otherwise be locked out of
   funds they could reach yesterday. Only when all of this holds (`PinManager.awaitingFirstPin`,
   `fingerprintMayUnlock`): the fingerprint was on in 4.1.6 and its switch has not been touched since;
   no wrapped key is stored and no right PIN was entered since the update; no record on the phone is
   layered, so with wallets in mixed states it is over for all of them; and no cooldown or owed wipe. At
   each such unlock the wallet screen asks for the PIN once ("Enter PIN" / "Not now"), which never
   blocks and names the way out for someone who has lost the PIN (decision 11). The first right PIN
   whose key step finished ends it for good (`pin_layer_pin_typed`, or the key itself); one answered
   `KeyNotReady` does not. In this state only, switching the fingerprint off asks for the PIN first,
   since it would leave nothing else to get in with.
10. **A wrong phrase never counts toward the wipe.** Wrong PINs and wrong phrases (a typed wrong passphrase
    included) have a count each. The cooldown, which both share, goes by the sum, so trying phrases gives
    no extra PIN tries, and while it runs neither is looked at. Wipe-after-N goes by wrong PINs alone: ten
    phrase mistakes and one wrong PIN wipe nothing. The right PIN, or a new one, clears both counts.

Answered 2027-01-01 (Mark, "yes" to the fingerprint questions for the state of decision 9), each one constant
in `FirstPinPolicy`, all on:

11. **Before the first PIN the fingerprint counts for as much as it did in 4.1.6, and is a way to a new PIN.**
    - A fingerprint that opens the wallet clears both wrong-entry counts, as 4.1.6 did
      (`FINGERPRINT_CLEARS_COUNT`). The prompt invites a guess at each unlock, and ten guesses on ten days
      must not wipe the wallets of someone with no phrase. It still does nothing during a cooldown.
    - Adding a wallet takes the fingerprint or the PIN (`ADD_WALLET_BY_FINGERPRINT`).
    - To someone who no longer knows the PIN the prompt says: add a wallet, write down its phrase, use it
      under "Forgot PIN?" to choose a new PIN (`OFFER_NEW_WALLET`). Every wallet on the phone then opens
      with that PIN, and nothing has to be sent. With no free wallet slot, or on testnet beside a mainnet
      wallet (whose phrase "Forgot PIN?" asks for), it says instead to send the DigiByte, DigiDollar and
      assets of each wallet to one whose phrase they have, DigiByte last because the others need it for fees.

    **What this means, plainly.** Until the PIN is first entered, whoever has a finger enrolled on the phone
    can open every wallet and spend from it, as in 4.1.6. They can also do what 4.1.6 did not allow: choose a
    new PIN by the way above, and with it see the recovery phrases and shut out whoever knew the old PIN.
    That is the price of letting an owner who lost the PIN back in, since the app cannot tell the two
    apart. **All of it ends with the first right PIN**: from then on a fingerprint opens nothing from disk, adds
    no wallet and clears no count, for good.

## Who may add a wallet

"Forgot PIN?" takes the phrase of any wallet on the phone, so whoever could add a wallet of their own could
replace the PIN. An open app is therefore not enough (third review, 2027-01-01; `AddWalletGate`):

- Adding a wallet, new or restored, asks for the **PIN** before a phrase is shown or typed. A fingerprint is no
  substitute: the added wallet could then replace the PIN by fingerprint. Only until the PIN is first
  entered after the update (decision 9) does either do, since the fingerprint still opens and spends
  everything there.
- What was entered is good for that stay in the app. Left, it is asked for again at the write; a wallet
  locked while the device-lock prompt was up adds nothing; and a fingerprint accepted earlier no longer
  counts once the PIN was entered.
- `WalletProvisioner.add`, the only writer of a wallet beside others, refuses without it whatever a screen
  did. The two other writers of a seed record, the first-run create and restore, write only for a flow that
  holds the PIN: the first one it set itself, or the stored one it asked for (INT-2026-11-19-B), also when
  the selected network has no wallet yet. No link, intent or unlock-screen exit writes a record.
- A wallet added in 4.1.5 or 4.1.6, which asked for nothing, still counts as proof: it cannot be told from
  one its owner added, and refusing it could lock that owner out.

## The key step at an unlock

`PinManager.verifyPin`, once the PIN's own record matched. "Layered record" means any wallet's on this phone,
of either network, by the plain `pin_layer_key_id` its record carries.

| wrapped key stored | KDF | opens with this PIN | a layered record exists | result |
|---|---|---|---|---|
| key already held | - | - | - | `Success` |
| yes | runs | yes | any | `Success`, key held |
| any | fails (no memory, library, store or Keystore error) | - | any | `KeyNotReady` (*) |
| yes | runs, twice | no, or malformed | yes | `KeyLost`, nothing written |
| none | - | - | yes | `KeyLost`, nothing written |
| none, or one that does not open | runs | - | no, or a phrase was proven since | a new key is made: proven, stored, held, `Success` |

(*) Two cases answer `Success` with no key held, and the wallets open as before the layer: a PIN under 6
digits, and a phone where Argon2id did not run for the PIN's own record either (a PBKDF2 record). Both
only while no record is sealed under a key; with one, they answer `KeyLost`. A directory of records that
cannot be listed is a failed step (`KeyNotReady`), never "no other wallets".

What each result does with the wallet in use:

| result | record plain | record under the held key | record under another key |
|---|---|---|---|
| `Success` | opens, is layered at that read | opens | says it needs its own phrase |
| `KeyLost` | opens, stays plain | - | says it needs its own phrase |
| `KeyNotReady` | not tried: "try again" | not tried | not tried |

## When a step fails

- **Proven before it is relied on.** A new or re-wrapped key is stored under a second name
  (`pin_layer_dk_next`), read back from the file, and opened with the PIN to the same 32 bytes. Only then one
  commit puts it in `pin_layer_dk`'s place (with the new PIN's record, at a PIN change), and only after
  that commit landed is it held, so no seed is ever sealed under a key the store cannot give back. Until
  the commit the old PIN and the old wrapped key are what the store holds. A leftover second name is
  never read.
- **A Keystore key is never made over what an older one sealed.** On Android 11 and below a Keystore that
  fails can answer "no such key". The PIN store makes its key only while it has no file
  (`PinStoreCipher.seal`), and a stored seed record is sealed anew only under keys it already has; otherwise
  the write fails and is tried again.
- **Try again is not restore.** Text that speaks of the recovery phrase is shown only for a record that is
  still closed after a finished key step. `KeyNotReady` says the PIN is right, nothing was changed, and
  to close other apps and try again.
- **Memory.** Argon2id asks for 64 MiB. `OutOfMemoryError` is caught at the call. All runs are off the main
  thread (`PinCheck`), one at a time in the process, and a keypad takes no second PIN while one is checked.
  Runs per action: an unlock 2 (1 when the key is held), the unlock that makes the key 3, a PIN change 3.
- **A lost key is never replaced silently.** It is left as it is until a wallet's phrase was typed and
  accepted; then the next right PIN makes a new one (`pin_layer_new_key_allowed`).

## Several wallets

One data key serves every wallet on the phone; each envelope is bound to its own record by the AAD.

- **Coverage.** An unlock by PIN, and a new PIN, layer every wallet's record on both networks, not only the
  one opened (`PinLayerWallets.layerEvery`). A record whose Keystore key wants the device lock at that
  moment stays plain and is tried at the next PIN unlock. Until then that one wallet is protected as in
  4.1.6.
- **A lost or forgotten PIN.** The wallet whose phrase was typed is written again from it before a PIN can
  be set, whichever wallet it is and on whichever network, and is sealed under the new key as soon as the
  PIN lands. If the wallet in use is another one that is now closed, the app sets the PIN and restarts into
  the proven wallet.
- **A wallet that needs its own phrase** says so in the switcher, in Manage wallets and on the unlock
  screen. Opened, it offers "Enter its recovery phrase" and a list of every other wallet, of both
  networks, those that open first. Its phrase writes its record again under the held key; the PIN stays.
- **A downgrade to 4.1.6 and back.** 4.1.6 cannot open a layered wallet. For one with a passphrase it also
  rewrites the plain fingerprint and clears the sync data before it gives up. A layered record therefore
  carries its identity a second time (`pin_layer_identity`), under a name 4.1.6 leaves alone: the wallet's own
  phrase is still recognised, and the next PIN unlock writes the fingerprint back and syncs again. What
  4.1.6 erased beside it (the records of sends in flight) does not come back.

## What the unlock screen shows

- **Everything that matters without scrolling** on the usual sizes, in every language: the PIN dots, the message
  or the countdown, the fingerprint (in the keypad's free corner) and the way on. The logo gives way first.
  Only on a small screen with large text does the upper part scroll; an arrow then says so, and a new message
  is brought into view (`UnlockScreenLayoutTest` drives the real screen through every state).
- **"Forgot PIN?" is not offered where the PIN was right and a phrase would not help there**: a wallet that
  needs its own phrase has that button instead, and one whose key went with the phone's screen lock has the
  steps in words. Such a key cannot be made again over the stored record, so the phrase is used by a restore:
  after removing the wallet from another one that opens, or, when none opens, after clearing the app's storage.
  "Forgot PIN?" typed before the PIN ends, in that state, on a page with the same words and a way back.
- **The erase steps are only for a key proven gone** (`KeystoreKeyInvalidatedException.proven`): the Keystore said
  "permanently invalidated", or it holds no such key and the system says the phone has no screen lock. "No
  such key" on a phone that has its lock is no proof, since a Keystore that fails on Android 11 and below says that
  too: the text is then "try again, or restart the phone" (`KeyGone.NOT_FOUND`) and never speaks of erasing. That holds
  also for a lock that was removed and set again on Android 12 and later, where the key really is gone: the text
  says that only the recovery phrase can bring the wallet back, and names no steps.
- **What the erase steps cost is named**: every other wallet, payment notes and contacts, and that each wallet
  needs its phrase and its passphrase. The text for a single wallet is used only when it is known to be the only one.
- **The ways out of a closed wallet go with the next answer.** A wrong PIN after a right one shows none of them.

**An add that was cut short is said after the next unlock.** On Android 9 and 10 the system's lock prompt is a
screen of its own, so the app locks under it and the add writes nothing (`AddWalletGate`). The registry notes it
(`interruptedAdd` in `dgb_wallets`: how the wallet was to be made and its reservation's id, no name and no phrase), also for an add a
kill stopped and for a lock while the new phrase was on the screen. The wallet screen then says that the wallet was
not added and that the phrase written down for it is not in use, until that was read. It must never be read as being
about a wallet that is there, whose phrase would then be thrown away: a wallet that is added clears the note in the
same commit, none is written for a reservation that became a wallet or is older than one added since, and both texts
say to keep the phrase of a wallet that is in the list.

## Where things are kept

- PIN store: `pin_layer_dk` (the wrapped key) with `pin_layer_dk_id`, `pin_layer_dk_next`,
  `pin_layer_dk_kept`, `pin_layer_new_key_allowed`, `pin_layer_notice`, `pin_layer_pin_typed`,
  `pin_phrase_fail_count`, and `pin_fingerprint` (#217: the user's choice; absent on a PIN from 4.1.6 or before,
  where it reads "on", as those versions behaved; "off" from every PIN setup until a prompt succeeded).
  All of it goes with the PIN store at a wipe.
- Seed record, on a layered record only: `pin_layer_key_id` (a hash naming the data key; it gives nothing of
  it away) and `pin_layer_identity`.
- Memory only: the data key (`PinLayerKey`), from the PIN that opened it until the process ends.

## Limits

- **The BIP39 passphrase is outside the layer** (owner, 2026-12-31: not now). It is sealed by the
  Keystore key alone, as in 4.1.6. Whoever gets past the gate with the Keystore key learns the passphrase,
  not the words.
- **The PIN's own check is the cheaper way to guess it.** The verifier beside the wrapped key is an offline
  oracle too, and where Argon2id could not run when the PIN was set it is PBKDF2. The layer does not make
  guessing the PIN slower than that check does.
- **After a forgotten PIN, a wallet whose phrase the user does not have cannot be opened in 4.1.7**, also if
  the old PIN is remembered later: its key is kept (decision 8), but there is no screen for it yet.
- **Until the PIN is first entered after the update, a wallet is protected by the fingerprint and the
  Keystore alone**, and a finger enrolled on the phone can also replace the PIN (decisions 9 and 11).
- **A PIN check that is killed counts as a wrong PIN, also when the PIN was right.** The count is written before
  the PIN is compared (review item 2 of PIN-STORE) and taken back after, so a kill in between leaves it: four in a
  row start the first cooldown, and with wipe-after-N on they count toward it (the kill itself never wipes: that
  takes a wrong PIN). Only the PIN's own derivation is exposed: the count is cleared before the key step begins. The next right PIN clears it. It cannot be avoided safely: a stopped check looks the same after
  a restart whether the system, the user or someone guessing stopped it, and whoever can keep the verdict of a wrong
  PIN from being written (a kill at the right moment, a full disk) would guess for free. Forgiving a fixed number of
  them would be exactly that many extra guesses, a change of the limit and not a repair.
- **The fingerprints in the record are plain prefs.** For a layered record the phrase path can compare nothing
  else. Someone able to rewrite the app's private files could make the rebuild accept their own phrase,
  which replaces the wallet with theirs; they learn nothing of the original, and the same access can
  already delete it.
- **Fingerprint unlock is still a prompt's answer, not a key** (#217 item 3, open). It can only lift the lock
  over a seed already in memory.

### Release note (4.1.7)

> Your PIN now also locks your wallet's keys on this phone. If you updated from an earlier version, this
> starts the first time you enter your PIN. Until then your fingerprint opens the wallet as before, and the
> app asks for the PIN each time; please enter it once.
>
> From then on, the app asks for your PIN after a restart, and sometimes when Android has closed it in the
> background, before your fingerprint works again.
>
> If you forget your PIN, only a recovery phrase brings a wallet back, and each wallet needs its own. Keep
> them safe. If you already no longer know your PIN, do this before anything else: open the app with your
> fingerprint, add a wallet, write down its recovery phrase, and use it under "Forgot PIN?" on the lock
> screen to choose a new PIN. Your other wallets then open with the new PIN too.
>
> Adding a wallet now asks for your PIN.

## Tests

- `PinSeedLayerTest`: the format (round trip, tampering, context, IVs, no mnemonic taken for an envelope),
  the 6-digit rule, a KDF failure never read as a wrong PIN, the fingerprint rule, and a gate that only the
  PIN store and the seed record reach the layer.
- `PinLayerFaultSweepTest`: each flow that moves a key or a seed, stopped or failed at each of its steps, over
  the PIN store in memory and over the real sealed file, with a passphrase wallet among them.
- `PinManagerDataKeyTest`, `PinLayerFailurePathTest`: the tables above, the proof before the swap, the
  notice, the fingerprint choice.
- `PinLayerWalletsTest`: several wallets on both networks over real records: a lost PIN, a forgotten one, a
  lost key, the repair, the way back, coverage.
- `SeedRecordPinLayerTest`: the record: layering, what stops it, the rebuild, the repair after 4.1.6.
- `LostPinPhraseCheckTest`, `LostPinRecoveryTest`: the phrase check itself.
- App: `UnlockScreenLayoutTest` (the unlock screen as it is laid out, state by state), `UnlockWalletsViewModelTest` and `PhraseFlowTest` (what each answer leads to, driven),
  `PinLayerWiringTest` (what is left in the screens, read from the source), `WalletSwitcherTest`,
  `LockGatePolicyTest`.

Owed before a release, on phones: Android 9 and 13 or later, release-signed; a funded 4.1.6 wallet updated;
three wallets, one with a passphrase and one on testnet; a kill during the first unlock; the device-lock
window lapsed; low memory.
