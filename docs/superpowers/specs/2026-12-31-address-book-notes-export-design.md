# Address book, payment notes and CSV export (4.1.7)

**Status: design approved by the owner, 2026-12-31**, with a separate address book for each wallet. Not built.
Marked "(lead)" below: settled by the lead session, not put to the owner one by one.

## Why

People pay the same addresses again and need to know later what a payment was for, and some need the history for
their books. None of the three exists in 4.1.6. They must not cost privacy: nothing here talks to a server.

## What the user gets

- **Payment note.** One short text on a payment, sent or received, written and edited on the payment's detail screen and
  shown in the activity row (lead: one line, cut with an ellipsis; at most 200 characters).
- **Address book.** A name for an address. Added from the Send screen, from a past payment's detail screen, or by hand.
  Send gets "Choose from contacts". A saved name is shown in the detail screen and the activity row beside the address.
- **CSV export.** Settings → Export history. The system's "save file" dialog picks the place; no storage permission.

## Rules

1. **The address is never replaced by the name on a screen that approves a payment.** The review shows the name and the
   full address. The payment is made to the address in the review, never looked up again from the name.
2. **Nothing is saved by itself**, and nothing is suggested from past payments. Look-alike addresses must not get in.
3. **An address is checked before it is saved**, by the same rule Send uses for its kind (DGB, DigiDollar) and network. (lead)
   Two entries cannot hold one address; two may hold one name, and then the list shows the addresses.
4. **A name is plain text**: control, format and direction-changing characters are removed, by the rule asset names already
   use; at most 40 characters. (lead) The same for a note, which may keep line breaks.
5. **Per wallet and per network.** Another wallet never shows, offers or exports them.
6. **They cannot come back from the recovery phrase.** Said where the first name or note is saved, and in the wipe's and the
   removal's confirmation text.
7. **The CSV leaves the wallet's protection.** Before the dialog the app says that the file is not encrypted and that a
   wipe does not delete it. No price is asked for or written.
8. **No DGB amount is computed for the export.** It takes the rows the activity list shows, with their fee, or "unknown"
   where the wallet does not know it.
9. Nothing of them is logged, and `FLAG_SECURE` is as on the screen they appear on.

## Where it is kept

One file per wallet and network, `user_records<suffix>.bin` in `filesDir`, on `WalletStores.WALLET_AND_NETWORK_FILES`, so the
wipe and the removal of a wallet erase it as they do the others (and its `.tmp`).

- **Contents:** a version number, the owner's v2 fingerprint, notes by txid, contacts. AES-256-GCM under a Keystore key of its
  own (`dgb_user_records_key`), written whole to `.tmp`, synced, then renamed. The pattern is `FilePinStore`.
- **Lifetime:** kept by a rebuild from the chain, the one-time rebuild, the crash-loop breaker and a restore of the same
  phrase; a create or a restore of another phrase deletes it unread (fingerprint). `WipeGuard` is asked before every write.
  The wipe also deletes the key.
- **Failure:** a file that cannot be read is never overwritten or deleted by itself. The screens say that names and notes cannot
  be read now, and saving is off until it can be. A payment never depends on this file.

### Approaches

| Way | For | Against |
|---|---|---|
| Tables in the wallet's Room database | encrypted, wiped already | **that database is a cache.** The crash-loop breaker and an unreadable key set it aside, and a downgrade drops its tables: the only copy of a note would go with it |
| A second Room database per wallet | queries, migrations | a second opener, key and set-aside rule, for a few kilobytes |
| **One encrypted file per wallet (chosen, lead)** | the list of stores erases it; no schema step; small | read and written whole: bounded at 5,000 notes and 1,000 contacts (lead) |

## CSV

UTF-8 with a byte order mark, comma, RFC 4180 quoting, header in English in every language so that tools can rely on it. (lead)

`date_utc,type,amount_dgb,fee_dgb,digidollar,asset_id,asset_amount,address,name,note,txid,confirmations`

- Date `2026-12-31T14:05:00Z`; amounts with a dot and no grouping; sent is negative; an unconfirmed row has 0 confirmations.
- **A text cell that starts with `=`, `+`, `-`, `@`, tab or CR gets a leading `'`**, so a spreadsheet does not run a note or an
  asset's text as a formula. The numeric columns are ours and are left alone.
- Oldest first, one network, the active wallet. The offered name is `holdfast-history-YYYY-MM-DD.csv`: no wallet name in it.

## Not in this

Sync or backup of names, contact pictures, notes on addresses or coins, prices in the export, contacts copied between wallets,
import. iOS decides for itself; the CSV columns are the shared contract.

## Build order

| Part | What | Merge |
|---|---|---|
| 1 | The store, its place in the wipe, and payment notes | the owner's: it adds to what the wipe erases |
| 2 | Address book, Send's "Choose from contacts", names on the review | the owner's: Send screen |
| 3 | CSV export | review and green CI |

Every string in all of `AppLocale.SUPPORTED`, in the same commit.

## Tests that must exist

Store: round trip; torn write; wrong key; another wallet's file; the wipe and the removal leave neither file, `.tmp` nor key
(`WipeLeavesNoWalletNamesTest`, `WipeWritesNothingTest`); no write after `WipeGuard`; each of the four "kept by" cases.
Send: the signed address is the reviewed one when the contact is edited or deleted in between. CSV: quoting, line breaks, each
formula character, 13 locales' digits, fee unknown, a row of each kind. Gates: no contact or note text in any log call.
