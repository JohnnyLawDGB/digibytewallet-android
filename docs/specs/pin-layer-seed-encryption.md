# PIN layer in the seed encryption (PIN-LAYER)

Status: **wired, for 4.1.7, awaiting the owner's review.** All three owner decisions are made
(1 and 3 on 2026-12-28, 2 on 2026-12-29), and the layer is wired into unlock, PIN change, wipe
and the forgotten-PIN restore (see "As built"). It is a security change, so it is merged only
when the owner says so (`docs/development-process.md`).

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

1. **Fingerprint after a restart: decided, PIN once after a restart, then fingerprint.**
   `biometricMayUnlock(seedLoadedInProcess, recordLayered)`:
   - A fingerprint never opens anything stored on disk. It only works when this process has
     already opened the seed with the PIN (`WalletManager.isWalletReady()`), and then it just
     lifts the screen lock over a seed already in memory (`unlockFromUi()`), as it does today.
   - When the process is fresh, the PIN is required for a layered record. That is after a
     reboot, and also after Android ends the app in the background, so users will sometimes
     see the PIN without having restarted the phone. The release notes should say so.
   - No copy of the DK is kept under a biometric-bound Keystore key (option (b) from the
     draft). That would be a second way in that skips the PIN, so the PIN layer would only be
     as strong as the fingerprint key. Not doing it is what keeps the layer whole.
   - A plain record (layer not applied yet) keeps today's behaviour, so this changes nothing
     while the layer is off.
2. **Forgotten PIN: decided, the recovery words are the only way back.** A layered record
   can't be opened without the PIN, so a forgotten PIN is answered by restoring from the
   recovery words, with a clear warning first; any other way back in would weaken the layer.
   The flow reuses LOST-PIN-PHRASE-FIRST: the user types the words first, the wallet is rebuilt
   from them, a new 6+ digit PIN is set, and a fresh DK is wrapped under it. The PIN setup
   screen says, before the PIN is chosen, that the PIN also locks the wallet's keys, that only
   the recovery phrase brings the wallet back if it is forgotten, and that losing both means
   the funds can't be reached (`pin_layer_warning`).
3. **PIN length: decided, 6 or more digits.** `PinSeedLayer.PIN_MIN_DIGITS = 6`, digits only
   (`pinMeetsRule`). `wrapDataKey` refuses a shorter PIN before the KDF runs, and
   `rewrapDataKey` returns `NewPinTooShort` for a shorter new PIN and leaves the old blob as it
   was.
   - **Existing wallets with a 4 or 5 digit PIN.** Every PIN screen in the app
     (`PinSetupScreen`, `UnlockScreen`, `SecuritySettingsScreen`) has taken exactly 6 digits
     since onboarding was written, so no wallet made by this app should have one. In case one
     does (an old import or a future change), the migration has a row for it:
     `ASK_FOR_LONGER_PIN`. The record opens exactly as today and the user is asked for a new
     PIN of 6 or more digits. It is layered at that PIN change, never under the short PIN.
     Nobody is locked out.
   - Taking PINs longer than 6 needs the PIN screens to change from a fixed 6 boxes to a
     variable entry with a confirm key. That is part of the 4.1.7 wiring, not a new question.

## Wiring plan

- **Where the DK blob lives**: in the PIN store (FilePinStore), next to the verifier hash.
  It gets the same atomic durable write, and a wipe clears both together.
- **Fingerprint**: `UnlockScreen` asks `biometricMayUnlock(isWalletReady(), recordLayered)`
  before offering the fingerprint; when it says no, it shows the PIN pad only.
- **Unlock**: after the PIN check passes, `unwrapDataKey` with the same PIN, open the outer
  Keystore layer as today, then `openInner` if `isInnerEnvelope`. One extra Argon2id run
  per cold unlock.
- **PIN change**: `changePin(oldPin, newPin)` calls `rewrapDataKey` and writes the new DK blob
  and the new verifier in the same PIN-store commit. Seed records are not touched.
- **Migration** (`pinLayerStepFor(recordLayered, dkBlobStored, pinInHand, pinMeetsRule)`):

  | record layered | DK blob stored | PIN in hand | PIN 6+ digits | step |
  |---|---|---|---|---|
  | yes | yes | yes | any | `OPEN_WITH_PIN` (a short PIN is just a wrong PIN) |
  | yes | yes | no | any | `NEEDS_PIN` |
  | yes | no | any | any | `RESTORE_FROM_PHRASE` |
  | no | yes | yes | yes | `WRAP_WITH_STORED_DK` |
  | no | no | yes | yes | `CREATE_DK_THEN_WRAP` |
  | no | any | yes | no | `ASK_FOR_LONGER_PIN` |
  | no | any | no | any | `OPEN_AS_TODAY` |

  A record that isn't layered yet always opens exactly as today; it is only re-sealed after a
  successful PIN unlock, written to a new record, read back and verified, and only then is
  the old one replaced (the same verify-before-destroy rule as KS-BIND's migration).
- **Multi-wallet**: one DK for all wallets; each envelope is bound to its wallet by the AAD
  context.
- **Wipe**: clearing the PIN store clears the DK blob, which makes every layered record
  unreadable. That is the intended effect of a wipe.

## As built (2026-12-29)

- **Data key** (`PinManager`): wrapped under the PIN in the PIN store as `pin_layer_dk`, in the
  same commit as the PIN's verifier. `verifyPin` opens it after a match into `PinLayerKey`, the
  process's one holder; a stored PIN with no wrapped key (an install from before the layer) makes
  and wraps one at that unlock (`CREATE_DK_THEN_WRAP`). `setPin`/`changePin` re-wrap the key held
  (the Settings change has just verified the old PIN), refuse when a wrapped key and a PIN are
  stored but no key is held (a new key would lock every layered record out), and make a new key
  when no PIN is stored (first PIN, or the forgotten-PIN path after the phrase). A PIN under 6
  digits wraps nothing and is refused over a wrapped key. A KDF that cannot run sets the PIN
  without the layer when no key is stored, and is refused over one. `clearPin` drops the held key.
- **Seed record** (`WalletManager`): with the key held, `sealRecord` seals the mnemonic in the
  inner envelope (AAD: the record's prefs name) and the Keystore seals the envelope. `loadSeed`
  opens the outer seal as before; an envelope needs the held key, and without one (or with a key
  that is not this record's) throws `PinLayerLockedException` and changes nothing. A plain record
  read while the key is held is layered (`layerRecordIfKeyHeld`), under the seed-migration lock,
  verified before destructive: the new seal must open, outer and inner, to the same words; the
  record must keep its identity; a record bound to the device lock is never rewritten onto the
  unbound key. A failure leaves the plain record as it was. The passphrase envelope stays under
  the Keystore alone. The legacy-to-bound Keystore migration re-seals the outer plaintext as is,
  so an envelope survives it.
- **Fingerprint** (`UnlockScreen`): offered only when `biometricMayUnlock(isWalletReady() ||
  PinLayerKey.held(), pinManager.dataKeyKnownToExist())`. A wrapped key in the PIN store counts as
  layered, so a record not re-sealed yet also needs the PIN after a restart; nothing is opened
  with less than today.
- **Forgotten PIN** (`LostPinRecovery`): `sealedIdentityIs` answers `LAYERED` for an envelope with
  no key, which matches on the record's stored fingerprint (`Matched.rebuild`). `prove` then calls
  `rebuildLayeredRecordFromPhrase`, which writes the record again, plain, from the typed words only
  when they derive the identity the record stores, keeping its creation time, origin and
  properties; then the wallet opens as before and the new PIN's key layers it at its next read.
  A layered record with no fingerprint can't be compared and reads as "could not be checked".
- **Unlock message**: a record that the PIN on this phone doesn't open shows
  `unlock_pin_layer_locked` ("Restore it with its own recovery phrase").

Known limits, for the owner's review:

- **Several wallets and a forgotten PIN.** One data key serves every wallet. The forgotten-PIN
  restore rebuilds the active wallet only; every other layered wallet on the phone was sealed under
  the old key, so each needs its own recovery phrase later. Opening one shows
  `unlock_pin_layer_locked`. Keeping them would need a second way to the old key, which decision 2
  rules out.
- **The stored fingerprint is plain prefs.** For a layered record the forgotten-PIN path can compare
  nothing else. Someone able to rewrite the app's private files could make the rebuild accept their
  own phrase, which replaces the wallet with theirs; they learn nothing of the original, and the same
  access can already delete it.
- **One more Argon2id at each PIN unlock.** `verifyPin` already runs one for the verifier; opening
  the data key adds a second (64 MiB, t=3). The unlock screen calls `verifyPin` as it did.
- **Existing users see no PIN setup screen**, so they don't see the warning. Their wallet is
  layered at their first PIN unlock in 4.1.7; the release note is how they learn of it.

### Release note (4.1.7)

> Your PIN now also locks your wallet's keys on this phone. After a restart, and sometimes when
> Android closes the app in the background, you'll be asked for your PIN before your fingerprint
> works again. If you forget your PIN, only your recovery phrase can bring the wallet back, so keep
> it safe.

## Tests

`PinSeedLayerTest` (pure JVM, stand-in KDF, since the Signal binding is native): round trip,
wrong PIN, KDF failure never read as a wrong PIN, malformed and every-byte-tampered blobs,
re-wrap with old and new PIN, context binding across wallets, tampered envelope, IV
non-reuse, mnemonics never taken for an envelope, every row of the migration table including
`ASK_FOR_LONGER_PIN`, no plain record ever locked out, the 6+ digit rule (wrap refused before
the KDF runs, a PIN change to a short PIN refused with the old PIN still working), the
fingerprint rule after a restart, and a gate that only the PIN store and the seed record reach
the layer.

`PinManagerDataKeyTest`: the key wrapped and held at a PIN set; after a restart only the right PIN
opens the same key; a PIN change keeps it; a change with the key not open is refused and writes
nothing; short PINs; the upgrade from a PIN store with no key; a KDF that cannot run; clearPin; the
lost-PIN path making a new key.

`SeedRecordPinLayerTest`: a new record layered with the key held (bound and unbound key); no key or
the wrong key opens nothing and changes nothing; the passphrase still reads; a plain record layered
at its first read with the key, keeping identity, creation time, origin and passphrase; a layering
that does not verify keeps the plain record; the rebuild takes only the wallet's own words and
refuses a record the key opens and a plain one.

`LostPinPhraseCheckTest`: a layered record matches on its fingerprint and asks for the rebuild; one
with no fingerprint can't be matched; the rebuild comes before the open and the mark; a refused
rebuild or a record still closed sets no mark; a wrong phrase never reaches the rebuild.
