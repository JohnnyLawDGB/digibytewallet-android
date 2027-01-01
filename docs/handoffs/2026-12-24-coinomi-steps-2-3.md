# Hand-off: Coinomi-compatible sign-in on Android (Coinomi Digi-ID, steps 2 and 3)

Written 2026-12-24 by the Android session, for the iOS session. Design:
`docs/superpowers/specs/2026-11-17-coinomi-digiid-design.md`. Build plan, with the owner's answers:
`docs/superpowers/plans/2026-11-22-coinomi-digiid-steps2-3.md`. Step 1 (the core's per-site root) was
handed off in `docs/handoffs/2026-11-17-digiid-site-key-root.md`.

**Status (2026-12-24):** steps 2 and 3 are merged on Android `develop` for 4.1.6: A1 #337, A2 #338,
A3 #339, U3 #346, U1 #347, U2 #348, and pre-publish scenario I (T1) in the PR that adds this file.
4.1.6 is not released yet. Still open on Android: the release-gate check on the Note 8 mule, a quick
login on DigiScope with the public test phrase restored as Coinomi (plan, task T1). Everything below
was read from the merged code, not from the plan; where the two differ, the code is what is described.

## 1. The four seed-record keys

Every property is stored in the wallet's own seed-record prefs file (`dgb_wallet_seed`, or
`dgb_wallet_seed_<id>` for a wallet added after the first), written in the record's one commit. No new
store: every shipped wipe and wallet removal already erase that file. Values are stored as **names**,
never as the core's numbers; the numbers exist only at the bridge call.

| Key | Values | Absent reads as | Owner |
|---|---|---|---|
| `digiid_site_key_root` | `digibyte` \| `standard` | `digibyte` | `WalletIdentityStore` |
| `digiid_digiscope_identity` | `shared` \| `site` | `shared` | `WalletIdentityStore` |
| `digiid_previous_site_key_root` | `digibyte` \| `standard` | none | `WalletIdentityStore` |
| `watched_accounts` | string set of `coinomi_bip44`, `coinomi_bip49` | empty | `WatchedAccounts` (NATIVE-FOREIGN-FAMILIES) |

- `digibyte` is `BR_DIGIID_ROOT_DIGIBYTE` (1), the `"DigiByte seed"` constant every HoldFast wallet has
  signed per-site logins with. `standard` is `BR_DIGIID_ROOT_STANDARD` (2), `"Bitcoin seed"`, as Coinomi
  signs.
- `shared` is `BR_DIGIID_SCOPE_SHARED` (1): DigiScope is signed with the shared `m/0'/0/0` identity.
  `site` is `BR_DIGIID_SCOPE_SITE` (2): DigiScope is signed with the per-site identity of
  `BR_DIGIID_DIGISCOPE_LOGIN_URI` under the wallet's root.
- `digiid_previous_site_key_root` is set only while Coinomi-compatible sign-in is on: the root to go back
  to when it is turned off.
- `coinomi_bip44` is `m/44'/20'/0'` (bit `0x1`, `BR_WALLET_ACCOUNT_COINOMI_44`); `coinomi_bip49` is
  `m/49'/20'/0'` (bit `0x2`, `BR_WALLET_ACCOUNT_COINOMI_49`). Add-only: nothing removes an account, and
  the sign-in switch never touches this key.
- **A record with none of the keys is the upgrade row** (`digibyte` + `shared` + nothing watched): every
  wallet from 4.1.5 and before, so an old record never changes identity.
- **A value that is there and cannot be read is never taken for a default.** If either of the two sign-in
  keys is unreadable the wallet signs nothing and says so (`did_identity_unreadable`), and no writer
  overwrites it. An unreadable `watched_accounts` or previous root does not stop signing, because neither
  decides which key signs (`WalletIdentityStore.readSignIn` reads only the two).

"Coinomi-compatible sign-in" is exactly the pair `standard` + `site`. No other pair is called that, and
nothing builds `digibyte` + `site`.

## 2. The identity table

What the restore question's answer writes (`WalletIdentityProperties.forRestored`); a wallet created on
the device gets the upgrade row:

| Made by | `digiid_site_key_root` | `digiid_digiscope_identity` | `watched_accounts` |
|---|---|---|---|
| Created on this device | `digibyte` | `shared` | none |
| Restore: this app or the DigiByte app | `digibyte` | `shared` | none |
| Restore: Not sure | `digibyte` | `shared` | none |
| Restore: Coinomi | `standard` | `site` | both |
| Restore: Another wallet | `standard` | `shared` | both |

Which identity signs, for each pair (the core's choice, section 4):

| Request host | `shared` | `site` |
|---|---|---|
| `digiscope.me`, `api.digiscope.me` (exactly) | `m/0'/0/0` | per-site identity of `BR_DIGIID_DIGISCOPE_LOGIN_URI` under the root |
| every other host | per-site identity of the request's callback under the root | the same |

For the public test phrase (`abandon` ×11 `about`, no passphrase), DigiScope signs in as
`DGAf4MmtdP6D6QY1KREaznT3DZwxeAkWyn` with `shared` and as `DSsC7WWi7mgr4t7xEw9kmcZqgQq6YJjdri` with
`standard` + `site`, the address Coinomi signed DigiScope's login with (measured 2026-11-17). Both are
pinned in `native/src/test/host/digiid_core_kat/digiid_core_kat_main.c` (`SHARED_ADDRESS`,
`DIGISCOPE_LOGIN_STANDARD_ADDRESS`), and pre-publish scenario I reads them from there.

## 3. The switch and the row (Settings → Digi-ID)

Per wallet, in the Security group of Settings. Two controls (`WalletIdentityProperties.withCoinomiSignIn`
and `withSiteKeyRoot`):

**"Coinomi-compatible sign-in"** (switch):

| From | Action | To |
|---|---|---|
| `R` + `shared` (R = either root) | on | `standard` + `site`, previous root = `R` |
| `standard` + `site`, previous root `P` | off | `P` + `shared`, previous root cleared |
| `standard` + `site`, no previous root (restored as Coinomi) | off | `standard` + `shared` |
| on | on | nothing changes |
| off | off | only a stray previous root is dropped |

So a wallet restored as Coinomi and then switched off signs DigiScope with the shared identity and every
other site still with Coinomi's `standard` keys, until the row below is changed.

**"Site sign-in keys"** (row; "<app name> or the DigiByte app" / "Standard"): moves the root alone, only
while DigiScope is `shared` (that is, while the switch is off). DigiScope's identity does not move; any
previous root is dropped. While the switch is on the row is locked (`digiid_site_keys_locked`). This is the
way back from a wrong restore answer (owner, Q5).

Each change: a dialog, then the spend gate's PIN or biometric, then `core/digiid/CoinomiSignInChange`,
which fails closed at each step and in this order (never reorder it):

1. only when the DigiScope identity changes (the switch always, the row never): this wallet's Hub session
   ends, its socket closes, the token is erased and read back, cached chat messages are deleted, and from
   here on the Hub client stores no token from any login;
2. only when the change moves the root (the row always; the switch when it does, as turning it on from
   `digibyte` or off back to a saved `digibyte`): the Market web session is cleared and read back for
   both DigiStamp hosts (`MarketSessionEnd`), and the dialog says so (`digiid_change_market_note`);
3. the one commit (`WalletManager.setCoinomiSignIn` / `setSiteKeyRoot`), the three `digiid_*` keys
   together, read back, put back if it does not land; `watched_accounts` is never touched;
4. when (1) ran and the commit landed, the Hub session is ended once more, as a second line only;
5. when (1) ran, the hold on logins is lifted, whatever happened.

The dialog's body is `digiid_change_all_sites` exactly when the root changes, otherwise
`digiid_change_scope_only`. A property that cannot be read disables both controls.

## 4. The native call shape: the core chooses

Android has no Digi-ID host list and no key choice of its own any more. The one copy of the DigiScope list
and of the choice is `BRDigiId.h`:

```c
BRDigiIdStatus BRDigiIdChooseIdentity(BRDigiIdChoice *out,
                                      const char *host, size_t hostLen,          // the request's PARSED domain
                                      const char *callbackUri, size_t callbackLen,
                                      BRDigiIdScopeIdentity scope,               // the wallet's digiScopeIdentity
                                      BRDigiIdRoot siteKeyRoot);                 // the wallet's root
// out->kind: BR_DIGIID_IDENTITY_SHARED -> BRDigiIdSignShared(...)
//            BR_DIGIID_IDENTITY_SITE   -> BRDigiIdSignSite(..., out->root, ..., out->uri, out->uriLen, 0, ...)
```

- The host compared is the callback's host as the app's one parse reads it (lower-cased); the list is
  matched byte for byte, nothing trimmed or folded (`BRDigiIdIsDigiScopeHost`).
- Both properties are checked on every call; 0 (`_NONE`) and unknown values are refused, so a zeroed
  property chooses nothing.
- For a host off the list, `out->uri` is the caller's own pointer. A Swift caller makes the choice **and**
  signs inside one `withUnsafeBufferPointer` / `withCString` (the header says why).

Android's bridge wraps it in four natives (`NativeBridge.kt`, `jni_wallet_sign.c`), each taking the
request's host, its callback (scheme://host/path, no query; null for DigiScope with no request) and the
two properties as wire numbers (`DigiIdWire`: root 1/2, scope 1/2):

```kotlin
external fun digiIdSign(message: String, host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String?
external fun digiIdAddress(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): String?
external fun digiIdIdentityKind(host: String, callbackUri: String?, digiScopeIdentity: Int, siteKeyRoot: Int): Int
external fun isDigiScopeHost(host: String): Boolean
```

`digiIdSign` chooses and signs in one call and answers `address|base64signature`, or null (locked, an
unknown property, no host, or a callback whose authority is not the host). One Kotlin file calls them,
`core/digiid/DigiIdSigner.kt`, which reads the two properties on every call, so a change in Settings takes
effect with no restart. The three 4.1.5 natives that signed with a key Kotlin picked (`signMessage`,
`signIdentityMessage`, `identityAddress`) were removed in A3. The approval screen refuses a login whose
signing address differs from the one it showed (`did_address_changed`, Q14). The shared identity still
signs through the bridge's own `sign_with_key`, not `BRDigiIdSignShared` (Q11); `bridge_golden.txt` holds
the two equal.

Note: the header's rules still say "Neither app calls it yet" and name `IdentityKeyPolicy.kt`. For Android
that is stale since A3 (plan task C-doc, a comment-only core PR, not done yet).

## 5. The restore question (U1)

Shown after the phrase is accepted, before the wallet-age screen. Nothing is preselected and Continue
stays disabled until one answer is chosen; "Not sure" is an explicit answer (Q8). A restore with no answer
is refused (`restore_source_unanswered`). The English text (`strings_wallet.xml`, in all 13 languages):

- Title: **Where is this phrase from?**
- Body: This decides which accounts you sign in to with Digi-ID, and whether this wallet also looks for
  coins that other wallet apps keep on older address types.
- **%1$s or the DigiByte app** (the app's own name, passed as an argument): Signs in to sites as this app
  always has.
- **Coinomi**: Signs in to sites, DigiScope included, as Coinomi did. Also counts the coins Coinomi kept on
  older address types.
- **Another wallet**: Signs in to sites with the standard Digi-ID key. Also counts coins kept on older
  address types.
- **Not sure**: Signs in as this app always has. You can turn on Coinomi-compatible sign-in later in
  Settings. If coins are missing, open “%1$s” in Settings (the watch-accounts setting's name).
- Under Coinomi and Another wallet, a note: Coinomi, Ledger, Trezor, Securus and others keep coins on
  older address types. This wallet will also look for those coins, and will count and spend them. That
  search cannot be turned off later. It runs on this phone. A DigiAsset it finds is looked up at DigiStamp
  and DigiScope, like any other this wallet holds. Stop using the phrase in the other app. *(Reworded in 4.1.7: until then
  it said that the search "sends nothing to a server", which the asset lookup makes untrue.)*
- Button: **Continue**.

"Coinomi", "DigiScope" and "Digi-ID" are names and stay untranslated. The restore options and the two
identity warnings are on the native-speaker review list.

## 6. Until iOS carries the properties, a Coinomi phrase signs differently there

Android shipped first, on purpose (Q10). iOS keeps no `digiid_*` properties yet, so every iOS wallet signs
as the upgrade row does: DigiScope with the shared `m/0'/0/0` identity and every other site with per-site
keys under `"DigiByte seed"`, from its own host list (`DigiIdIdentityPolicy.sharedIdentityHosts`, which
nothing in this repo can read). The same Coinomi phrase therefore reaches Coinomi's accounts on Android
(restored as Coinomi) and different accounts on iOS: for the test phrase, `DSsC7WWi…` on Android against
`DGAf4Mmt…` on iOS at DigiScope, and a different per-site address at every other site. Nothing tells an
iOS user. To match, iOS needs the four keys (same names, same values, same absent and unreadable rules),
the restore question, the switch and the row, and its signer moved onto `BRDigiIdChooseIdentity` with its
own host list deleted. `digiid_core_kat` and `bridge_golden.txt` are the vectors to hold it to.
