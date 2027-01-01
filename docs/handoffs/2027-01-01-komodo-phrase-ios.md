# Hand-off to the iOS and core session: Komodo phrases and the split sweep (KOMODO-PHRASE)

Android 4.1.7. Design and reasons: `docs/superpowers/specs/2027-01-01-komodo-phrase-design.md`. Core branch
`feat/komodo-phrase-key`, from `3a431bc`.

## What moving the pin does by itself

Nothing a user sees. `BRDerivationProfiles` still has its 7 rows. Every function given a 64-byte seed answers as
before; lengths other than 1 to 64 and 96 are refused as before. Held by `derivation_profiles_kat`,
`legacy_sweep_kat`, `digidollar_fee_keys_core_kat` and `wallet_trees_frozen_kat`, whose `golden.txt` is unedited.

## To find and move Komodo coins

1. **Secret.** Make it with `BRRecoverySecretFromPhrase` instead of `BRRecoveryMnemonicToSeed`, in Recover funds only.
   96 bytes without a passphrase, 64 with one, 0 refused. Normalise the phrase first (lower case, single spaces): the
   key is a hash of the exact string. Keep one buffer and wipe all of it.
2. **Profile.** Add `BRPhraseKeyProfile()` after the table's rows. `BRRecoveryDeriveAddresses` takes the 96-byte secret
   for every profile. For this one, ask for 1 receive and 0 change addresses in each of its two formats.
3. **Window.** It has none. Do not ask `BRRecoveryScanRoundStep` about it and leave it out of the round bound: an
   answered lookup is finished, an unanswered one is unreachable.
4. **With a passphrase** it derives nothing. `BRRecoveryScanIncomplete` would read that as a failed derivation, so keep
   the profile out of the results and say on screen that Komodo was not checked. Do not look its addresses up beside
   a passphrase wallet's: that links the two at the server.
5. **Signing.** `BRLegacySweepBuildAndSign` and `BRDigiDollarFeeInputKeys` take the 96-byte secret and the profile's
   `hmacKey`. Any other signer must get its keys from `BRRecoveryInputKey`.
6. Never use `BR_DERIVATION_HMAC_PHRASE` as an HMAC key, and never turn the phrase key into a WIF or a string.

## The split sweep, for every profile

`BRLegacySweepPlan` (`BRLegacySweepPlan.h`) says which coin goes in which transaction, and each one's fee. Sign and
send them in order; stop at the first that does not go out; report each. Coins it leaves are too small for their fee:
count them on screen. Before planning, drop the coins a transaction of this wallet already spends, or a second run
counts them twice and the signer refuses. Ask `BRWalletSpentOutpoints` (`BROutpointClassify.h`), **not** the
classifier's SPENT code: this wallet does not hold the transactions another wallet's coins came from, so
`BRWalletClassifyOutpoints` answers NOT_HELD for them, spent or not. (An earlier version of this note said otherwise.)

When a recovery send ends in an error, or is stopped but may still go out, its coins must be in no later transaction
of the run and in no later scan of the session: two transactions in conflict could cost the DigiDollar or the asset.
The same holds for sends this wallet does not hold: the split for the assets' fees, and a sweep or a DigiAsset move to
an outside address. Android: `UnsureSends.kt`.

If the app remembers a scan's answer, drop it before a sweep starts and when it ends, however it ends, and when the
user starts a scan, or coins that arrived since stay unseen. Report each transaction on its own, also when a later one
throws. A sweep to an outside address is not in the wallet's history.

Leave the sweep out, and say so, when a step before it ended before anything was sent and still needs DGB for its fee:
DigiDollar that could not be planned (also when this wallet gives no key or address for it), and a fee split for the
DigiAssets that certainly did not go out. Say "your DGB was moved" only when a sweep transaction has a txid. Write the
record of a send to an outside address and its "settled" mark in one commit.

Also worth checking on iOS: whether the asset check fetches every parent again although the lookup already sent it, and
whether a 413 from `/wallet/reconcile` is told apart from a network fault.

## Tests

`phrase_key_kat` (Komodo's own published vectors, in the core's `vectors/phrase-key/`) and `sweep_plan_kat` (1,612
synthetic coins) are in the Android repo, with an independent verifier, `phrase_key_kat/verify_sweep.py`. Texts:
`values*/strings_wallet.xml`, the block marked KOMODO-PHRASE. They are machine-assisted outside English.
