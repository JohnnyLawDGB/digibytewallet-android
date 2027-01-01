# Address book, payment notes and CSV export (4.1.7)

**Status: design approved by the owner, 2026-12-31**, with a separate address book for each wallet.
All three parts are built (branches `feat/payment-notes`, `feat/address-book`, `feat/csv-export`).
Marked "(lead)" below: settled by the lead session, not put to the owner one by one. Marked "(as built)": settled while
building, where the code said otherwise or the design said nothing.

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
   use; at most 40 characters. (lead) The same for a note, which may keep line breaks. Both keep joining characters (as built, below).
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

### What the code asked for (as built)

- **One key for each file, not one for all:** `dgb_user_records_key<suffix>`, the file's own suffix (`WalletStores.userRecordsAlias`).
  With one shared key a removal could not delete it, since the other wallets' files need it. Now the removal takes the
  removed wallet's key, and the wipe deletes every alias of that name, also that of a wallet nothing else names.
- **The owner is in a clear header** ("DGBR", version, fingerprint), authenticated with the contents. "Deletes it unread" needs the
  owner to be known without the key. The same fingerprint is in clear in the seed record already. The header keeps this layout
  in every later version.
- **`FilePinStore` makes a key whenever it finds none.** Here that could replace the key of a file that is still on disk. A key is
  made only when there is no file; with one, a missing key fails the save.
- **A read deletes nothing.** Another wallet's file is deleted at a create, a restore and an unlock (a restore may have stopped before
  its delete); until then it reads as "cannot be read". A file whose header is damaged stays at an unlock and at a restore of the
  same phrase, and goes at a create and a restore of another. A create or restore that made no wallet deletes nothing.
- **No v2 fingerprint** (a wallet from before it, not yet unlocked; a seed that could not be derived): nothing is shown or saved. The
  next unlock writes the fingerprint.
- **A `.tmp` is never recovered:** its save was never reported as done. The next save replaces it.
- **Writes hold the wallet's save lock**, which a wipe waits for (3 s), and ask `WipeGuard` before and after sealing. A key made by a
  first save that a wipe overtook is deleted again, with what was written under it.
- **An empty note is a deletion**, and the last record's deletion deletes the file. At the bound a new note is refused and said so.
- **"First save" is "nothing is saved in this wallet yet"**, so nothing is stored to remember it, and it is said again after the last
  note is deleted.
- **The loss is also said where wipe-after-N is turned on:** that wipe asks nothing when it comes.
- **Wallet or network switch with the detail screen open:** a switch ends the process, so an open screen always belongs to the wallet it
  saves to. What is typed and not saved is kept in memory only, and is lost when the app locks: accepted (lead).
  A save that does not land keeps the editor open with the text and the reason, until the user cancels or a save lands.
- A session on the temporary in-memory database reads and saves notes as usual: they do not depend on it.
- **A note is the user's own text** (lead): what joins or shapes characters is kept (U+200C, U+200D and the emoji selectors U+FE0E and
  U+FE0F), so joined emoji and Hindi and other spellings come back exactly. Everything else the asset-name rule removes still goes.
  Contact names (part 2) follow the note rule too, since the full address is always shown (lead). The asset-name rule is unchanged.
- The limit of 200 counts code points and never cuts inside what the user sees as one character.

### Contacts (as built, part 2)

- **Kind and address.** The kind is read from the address by the two native checks Send makes, inside the store, so no screen can save
  one that was not checked. Bech32 in capitals is the same address: it is kept and compared in small letters. Base58 is compared
  as it is. A second name for an address is refused, never an overwrite.
- **The two spellings of an old script address** (`S…` and `3…`) are two addresses here, as they are to the user.
- **The picker lies over the send form**, not on a route of its own: what was typed stays, and nothing is passed through the saved
  state. It is the Contacts screen; there a tap picks, and adding, editing and deleting work as from Settings.
- **Another kind than the form sends:** Send asks first, and on yes empties the amount (a DGB amount's dollar figure would otherwise
  become the DigiDollar amount). An asset send says that it cannot go there.
- **Names on the review** are looked up from the approved address, in a row above it. Nothing that builds, holds, approves or signs a
  send can see a contact: `ContactsTest` names the files that may. The waiting send's sheet shows the name too.
- **Where a past payment has an address:** the wallet records and shows one only for a DGB or asset send. A received payment and a
  DigiDollar send show none today, so there is no name and no "Save to contacts" on them.
- **By hand means typed or pasted.** A payment link is refused as an address, so its label cannot come in with it.
- **A name cannot read as an address:** one that Send's check takes, the start of a bech32 address, or a run of 26 or more letters
  and digits is refused and said so. On an approval it stands quoted, in italics, under "Your name for this address".
- **What a scan fills in is used once.** Coming back from the scanner without a code used to put the first scan's address back over a
  typed or chosen one. A new scan opens a form of its own. No contact is chosen while a review is being built.
- Saving is not offered while the file cannot be read; the picker says so, and that sending still works.
- The texts about loss (first save, wipe, wipe-after-N, removal) name contacts and notes together.

### Approaches

| Way | For | Against |
|---|---|---|
| Tables in the wallet's Room database | encrypted, wiped already | **that database is a cache.** The crash-loop breaker and an unreadable key set it aside, and a downgrade drops its tables: the only copy of a note would go with it |
| A second Room database per wallet | queries, migrations | a second opener, key and set-aside rule, for a few kilobytes |
| **One encrypted file per wallet (chosen, lead)** | the list of stores erases it; no schema step; small | read and written whole: bounded at 5,000 notes and 1,000 contacts (lead) |

## CSV

UTF-8 with a byte order mark, comma, RFC 4180 quoting, header in English in every language so that tools can rely on it. (lead)

`date_utc,type,amount_dgb,fee_dgb,wallet_change_dgb,digidollar,asset_id,asset_amount,address,name,note,txid,confirmations`

- Date `2026-12-31T14:05:00Z`; amounts with a dot and no grouping; sent is negative; an unconfirmed row has 0 confirmations.
- **A text cell that starts with `=`, `+`, `-`, `@`, tab or CR gets a leading `'`**, so a spreadsheet does not run a note or an
  asset's text as a formula. The numeric columns are ours and are left alone.
- Oldest first, one network, the active wallet. The offered name is `holdfast-history-YYYY-MM-DD.csv`: no wallet name in it.

### The export (as built, part 3)

- **All payments, not the newest 100.** The activity list reads its newest 100 rows; the file takes every row of the same core list, in
  exactly the reverse order. Kind, DigiDollar event, asset amount and confirmations are read by one copy for both (`ActivityRowReads`).
- **`type`** is one of `sent`, `received`, `asset_sent`, `asset_received`, `digidollar_minted`, `digidollar_sent`, `digidollar_received`,
  `digidollar_to_self`, `digidollar_redeemed`, or `digidollar` when what it did cannot be told. iOS uses the same words.
- **`amount_dgb` is the list's figure and cannot be added up:** a send leaves its fee out, every other row has a fee the wallet paid in it.
  **`wallet_change_dgb` can** (lead): the core's received minus sent for the transaction, on every kind of row, `unknown` when a figure is
  past what can be subtracted.
- **It is also `unknown` when the wallet spent in the transaction and the fee is unknown** (lead): a send to somebody, and any row with some of
  the wallet's coins known as spent. The wallet then lacks a transaction whose coins were spent, as after a restore with too late a date, and
  the core's sent leaves them out: a send of 100 with 40 change would read +40. Such a row drops out of the sum, which is then no balance.
- **Not told from the row, and still read as a gain:** a Taproot key-path send with a missing parent, which the transaction itself does not
  show; a payment to oneself with every parent missing, which the core knows (`ownsInput`) and the bridge does not pass on; and a
  DigiDollar transaction with every parent missing. Of these a mint can be recognised by its event, also with an unknown fee; the column
  does not use that.
- **Add up confirmed rows only.** An unconfirmed row reads like any other, with 0 confirmations. One that lost its coins to another
  transaction, as a cancelled send does to its cancel, can still be in the list and would count twice; one the wallet has let go of is not
  in the file. The sum also has the DGB that lies in asset outputs and in mined coins not yet mature, which the balance leaves out.
- **`digidollar` and `asset_amount`** are signed by which way they moved, which for a mint or a redemption is not the way its DGB moved.
  They carry no unit sign. `amount_dgb` is on every row, also on those the list shows in dollars or units.
- **`unknown`** is a figure the payment has and the wallet does not know: the fee, the dollars, the asset's id or amount. An empty cell is one
  the payment does not have, or that the app shows nowhere (the address of a received payment and of a DigiDollar send).
- **An asset amount whose decimals are not certain is `unknown`.** The list shows it at none, 100 times too much for an asset with two.
- **A transaction seen to move several assets has an empty `asset_id` and `unknown` as `asset_amount`** (lead). The list shows their combined
  count under one of their names. Seen from the ids of the wallet's own outputs it makes and spends; a send that kept nothing of its
  second asset can still read as one.
- **A payment that is not confirmed has the date the list shows**, which can be the time of the export; its 0 confirmations say so.
- **Formula characters:** also the full-width `＝`, `＋`, `－`, `＠`.
- **They are defused inside a text cell too (lead).** Our quotes mean nothing to a reader that splits on semicolons (Excel in many languages)
  or tabs: there a `;`, a tab or a line break in a note starts a new cell. A formula character after one of these, whatever spaces and
  quotes lie between, gets a `'` right before it. The rule holds for every text cell, and is tested with a comma, a semicolon and a tab
  reader. Such a reader still shows the columns wrongly: the separator is the comma.
- **The export belongs to the process, not to its screen.** The dialog is another app: opening it locks the wallet and takes the screen away.
  The dialog is therefore the activity's, and the answer waits for the unlock, which reopens the screen. A lock in the middle stops the
  writing where it is; the unlock goes on with it. A wipe or another wallet ends it.
- **Not finished means deleted**, or named as incomplete when the provider cannot delete it. A document that was never opened is deleted only
  if it is certainly empty: the dialog also lets the user choose a file that was there before.
- **Before this process ends itself the export ends** (lead): a wallet or network switch and the start of a wipe stop the writer and wait for its
  file to be deleted, two seconds at most, then go on. The file's name is stored (`dgb_unfinished_export`, one for the device) from before the
  first byte until the file is whole or gone, so whatever ends the process, the next unlocked start names the file
  and says that it may have been left: a slow provider can still have deleted it. Nothing deletes a
  file by that mark.
- **The wipe erases the mark** like its other stores. If the file is not known to be deleted, the start after a wipe the user
  confirmed says that one may have been left, without its name. After a wipe that wrong PINs caused nothing is said: the reader may not be the
  owner (lead). For the first, that fact travels in memory and in the restart's own launch, never on the disk.
- **An empty file can still stay** when Android ends the process while the dialog is open.
- **"May be incomplete"** is said on the screen and again with the result, when any of these does not hold: the scan is at the tip, "history
  complete" is set, no account search is owed, no gap is open or waiting to be checked again, no rebuild is put off, and the session has its
  own database. Without a connection the first cannot be told, so it is said then too. A restore date set too late is not detected; the screen
  says that payments from before that date may be missing.
- **Memory:** the core's list is one string (about 13 MB at 100,000 payments) for the time of the export. The file is written in parts of
  about 32 KB and is never in memory or in the app's storage.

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
