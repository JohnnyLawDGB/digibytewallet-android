# KOMODO-PHRASE: Recover funds for a Komodo Wallet (AtomicDEX) phrase

Owner's decision of 2027-01-01, for 4.1.7. "Recover funds" finds and moves DGB that Komodo Wallet kept under its
recovery phrase. The second half (the split sweep) is for every profile: Komodo puts everything on one address, so
one address can hold thousands of coins.

Source read: `GLEECBTC/komodo-defi-framework` (formerly `KomodoPlatform/…`) at `9b3fd7026`,
`mm2src/crypto/src/privkey.rs`, and the coin list's `DGB` / `DGB-segwit` entries.

## What is derived

Komodo's standard ("iguana") mode does not use BIP39 or BIP32. The private key is:

    k = SHA-256(the phrase string, as UTF-8);  k[0] &= 248;  k[31] &= 127;  k[31] |= 64

with a compressed public key. `DGB` is that key as P2PKH (version 30, `D…`), `DGB-segwit` the same key as P2WPKH
(`dgb1q…`). One key: no chain code, no index, no change address, so nothing to widen. The clamped value is always a
valid secp256k1 key (the top byte is at most 0xF8, and bit 6 of the last byte is set).

Core: `BRPhraseKey.h` (`BRPhraseKeyFromPhrase`, `BRPhraseKeyProfile`). The profile is **not** a row of
`BRDerivationProfiles`: that table is BIP32 paths, both platforms iterate it, and a platform that has not adopted the
key would derive nonsense for the row. Android adds it in `DerivationProfile.RECOVERY = BUILT_INS + KOMODO`.

## Where the phrase string comes from

Komodo hashes the exact string, so one different byte is another key. Ours is normalised: lower case, words joined by
one space, no space at either end. That is how a generated phrase is normally written. Missed:
- a phrase typed into Komodo with a capital letter, two spaces, or a space or line break at an end;
- a Komodo **custom seed** (free text). Every phrase entry here accepts valid BIP39 phrases only. Not built; the
  phrase entry says so;
- a WIF or `0x…` private key used as Komodo's "seed";
- Komodo's **HD mode**: `m/44'/20'/account'` and `m/84'/20'/account'` of the ordinary BIP39 seed. Account 0 is
  already covered by the profiles "BIP44 DGB" and "BIP84 DGB"; other accounts are not looked at.

## One secret, one lifetime

Every step of a recovery (scan, asset moves, DigiDollar fee, sweep) is handed one byte array, derived when the step
starts and zeroed when it ends. It was the 64-byte BIP39 seed. It is now the **recovery secret**: the seed, and after
it the 32-byte phrase key (96 bytes), built in C by `BRRecoverySecretFromPhrase`. So the key is zeroed wherever the
seed is, and is never a String. Natives that derive BIP32 paths read the first 64 bytes; the phrase key is reached
only through `BRRecoveryInputKey`, and only for the profile's own marker (`BR_DERIVATION_HMAC_PHRASE`), which is never
used as an HMAC key. `derivePrivateKeyWIF` refuses the marker: it would return the key as a String.

## With a passphrase

Komodo has none, and its key does not depend on ours. Looking up the Komodo addresses beside a passphrase wallet's
would tell the server that the two belong together, and a passphrase user may keep a decoy on the bare phrase (the
reason the scan never repeats itself without the passphrase). So with a passphrase the secret is 64 bytes, the Komodo
format is **not looked up**, and the screen says it was not checked and how to check it.

## What is sent

The two addresses, in one more request to the same server, after the same tap on the same notice. The notice's text
("the addresses derived from the recovery phrase…") covers them. The phrase and the key are never sent.

## How the spend is signed

`buildAndSignLegacySweep`, `buildAndSignForeignAssetTransfer` and the DigiDollar fee inputs as for every profile; the
only difference is where an input's key comes from. Parent binding, the asset and DigiDollar hold-back, the fee rule,
the signed-spend gate and the destination rule are the same code. A DigiAsset on a Komodo address is moved as from
any other path. No DigiDollar can sit there: it needs a taproot key.

## Many coins on one address (all profiles)

- **Lookup.** The server answers every address in full or refuses: 413 above 20,000 coins on an address, 10,000
  parents or 28 MiB; 503 or 504 when it could not finish (`wallet-reconcile.js` up to `887efde9`, live since
  2026-12-27 by the owner's word). ElectrumX may refuse one address earlier by its own `MAX_SEND`; at a default of
  1 MB that would be somewhere near 7,000 coins. That figure is an estimate, **not measured**. The app never reads a
  refusal as "no funds", and a 413 is now said as "too large for the server", because trying again does not help.
- **The answer's size on the phone.** The client takes up to 32 MiB and waits 90 s for a read and 120 s for a call,
  above the server's 28 MiB and 80 s, so the phone is not what cuts an answer off. Reading and parsing one needs,
  over an empty program's 5 MiB, about **55 MiB of heap for 1,612 coins with 14 MiB of parents** and about 100 MiB at
  the server's own limit (smallest heap in which the same steps succeed, desktop JVM with the reference org.json,
  2027-01-01; **not measured on a phone**). The app asks for a large heap; running out of memory while parsing is
  already caught and read as "no answer". One address cannot be asked for in parts: the server has no paging.
  On a slow link (Tor) 14 MiB in 120 s needs about 1 Mbit/s; slower ends as "could not be checked".
- **Asset check.** It used to fetch every parent a second time, one request each. It now reads the bytes the scan's
  answer carried, once their own computed txid is the one asked for, and fetches only what is missing. Bytes bound to
  a txid are that transaction, whoever sent them, so the decision cannot differ.
- **Split.** A transaction holds at most 624 inputs at the sweep's rate (100,000 bytes, 0.1 DGB of fee). The core's
  `BRLegacySweepPlan` decides which coin goes in which transaction:
  - if all coins fit in one transaction the signer accepts, there is one, as before, **byte for byte**;
  - otherwise coins worth no more than the fee of their own input are left; the rest go largest first, 624 at a time,
    so a stop half way has moved the value; a later transaction whose fee would be 5% or more of
    its coins (the signer's own limit) exchanges its smallest coin for one of the first transaction's; where that does
    not help, nothing is exchanged, its smallest coins are left, and it is the last one. No coin that is left is larger
    than a coin that is moved.
- **Sending.** One transaction at a time through the order of every send. The first that does not go out stops the
  rest. Each has its own result card; those not tried say so. An error while one is made or sent is that one's
  outcome: what went out before it is still shown, and a send whose end is not known reads as not known, never as
  "not sent". A wallet that has not finished syncing signs nothing, and says that.
- **Again.** The transactions share no input, and a later run scans again. Two things keep that scan true:
  - the scan service remembers its last answer for the life of the process. A recovery drops it before coins move and
    after, however it ends (`forgetAnswers`), and before each poll for a fee split. A tap on Scan drops it too, so
    coins that arrived since the last scan are found;
  - coins that a transaction of this wallet already spends are taken out before anything is shown or planned, so a
    server that still lists them cannot make them count twice. That is asked with `BRWalletSpentOutpoints`
    (`NativeBridge.spentOutpoints`). `classifyOutpoints` cannot answer it: the wallet does not hold the transactions
    another wallet's coins came from, so it says NOT_HELD before it looks at what is spent.
- **Not known whether it went out.** A recovery transaction can end in an error, or be stopped and still go out, or
  pay an address this wallet does not hold (an outside sweep or DigiAsset move, and the split that gives each
  DigiAsset its fee). This wallet then cannot say what it spent, and a second transaction on the same coins could kill
  the first. `UnsureSends` notes the coins before each of the four kinds of send is handed over (DigiAsset move, fee
  split, DigiDollar, sweep) and frees them only when it is certain that nothing went out. Every later step of the run
  leaves them alone, and every scan of the session: the screen says how many, and DigiDollar reads as not checked. In
  memory only; after a restart the lookup server's answer decides, which is why the result of an outside sweep says to
  wait for the confirmation.
- **DigiDollar.** Once its transfer has chosen its coins, they stay out of the sweep whatever happens to it. An error
  before that leaves the sweep out altogether, because the sweep could take the DGB its fee needs; the screen says so.
  This wallet giving no DigiDollar key or no address is such an error, not "no dollars". A lookup that failed with no
  dollars known holds nothing: the screen says "could not be checked".
- **The split for the DigiAssets' fees.** If it certainly did not go out (it could not be signed, there was no wallet or
  peer manager to send it, or it was taken back), the sweep is left out in the same way, or the assets would stay
  without fee money. A split that may have gone out does not hold the sweep (its coins are noted), nor does a refusal by
  the send gate, which the sweep meets too. The card about the split says that the DGB was moved only when a sweep
  transaction has a txid.
- **Review.** Before the sweep: the number of transactions, the total fee, the total arriving, and the coins left
  for being too small.

## What can go wrong

| Case | What happens |
|---|---|
| Phrase differs from what Komodo hashed | nothing found; the entry names the custom-seed limit |
| Passphrase entered | Komodo format not checked, said on screen |
| A parent missing from the answer | fetched for the asset check; an input with no parent in the answer is held and counted |
| Answer too large | "too large for the server", never "no funds" |
| A transaction fails | earlier ones are reported as sent, the rest as not sent |
| A coin under-reported by the server | refused: amounts come from the parent transaction |

## The trial on mainnet

`scripts/komodo-trial.py` makes a throwaway phrase, its two addresses and a transaction that pays many small coins to
them, for a node's wallet to fund. It refuses more than about 1,880 coins: the transaction is handed to `digibyte-cli`
as one shell argument, which Linux limits to 131,072 bytes. In a **debug build only**, `adb shell setprop
debug.holdfast.fail_sweep 2` makes the second transaction of a split sweep fail as if no peer were there
(`SweepTrial`; `BuildConfig.DEBUG` is false in every release and the property is not read there). Its coins stay
reserved for 60 seconds, so wait a minute before the second run. Set the property to 0 for that run.
