# Releasing HoldFast Wallet

The one written procedure for shipping a release. Before 2026-10-11 there was none: the steps
lived in a private evidence file, in session memory and in people's heads, and that is how a
package move turned into lost fixes, a stranded gate and a release machine nobody could find.
If this file and anything else disagree, this file wins — then fix the other one.

---

## 0. Read first: which branch builds which product

| Product | Package | Status |
|---|---|---|
| **HoldFast Wallet** (named DigiByte Mobile, then ATB Wallet, before 4.1.1) | `app.aroundtheblock.wallet` | **Ships.** Play (open testing) and sideload. |
| DigiByte Wallet | `io.digibyte` | **Retired at v4.0.87.2 (2026-10-10).** Receives nothing, not even security fixes. |

> **`develop` builds HoldFast Wallet** (`app.aroundtheblock.wallet`, then named DigiByte Mobile) since 2026-10-11. Before that it still built
> `io.digibyte`, while the shipping product and all of its release machinery lived only on
> `release/digibyte-mobile-*` branches — so a PR merged to `develop` never reached the product.
> The develop/mobile merge (mobile line as the base) ended that. If you ever find the default
> branch building a different `applicationId` from the one that ships, stop: that is the
> failure this section exists to prevent.

`release-please` is gone: its workflow and its two configuration files were deleted on this line
(4.0.90). It only ever ran on the retired `phase1-modernization` branch, which is why
`CHANGELOG.md` stops at 3.3.0. Release notes are written by hand (§7). The io.digibyte
`release.yml` was deleted on this line too; io.digibyte releases, if one were ever needed, come
from its own `release/io-digibyte-*` branches.

**Four repositories, four jobs.** Keep them straight:

| Repository | Holds |
|---|---|
| `JohnnyLawDGB/digibytewallet-android` | app source (this repo) |
| `JohnnyLawDGB/digibytewallet-core` | the C core, a submodule at `native/src/main/jni/digibytewallet-core` |
| `JohnnyLawDGB/aroundtheblock-wallet-releases` | sideload APKs and checksums — **releases only, no source** |
| `~/dgb-wallet-private` (local, never pushed) | finding detail, triage, the bounty ledger, **the release scope list** |

---

## 1. Scope: one list, private, by ID

The scope of release `X.Y.Z` is the file
`~/dgb-wallet-private/audit/bounty/RELEASE-X.Y.Z-SCOPE.md`, and nothing else. Not a wave
index, not the payout ledger, not memory, not a PR description. When 4.0.90 was planned its
items were found spread over five places, two of which had already drifted apart.

- One row per item: **ID**, the **invariant** being established, the source, the award.
- Mechanism and attack detail stay in that private repo. Here, in commits, KAT names and PR
  text, a finding is named by ID and described by the invariant it establishes.
- **Freeze at branch cut.** A finding that arrives after `release/digibyte-mobile-X.Y.Z` is
  cut goes into the next version's scope file, never back into a cut release.
- **A release can be held open.** The owner may hold a release until its scope is complete
  (4.1.6: decided 2026-12-01). The scope file still freezes at the branch cut. Until the cut,
  the "Next" section of `ROADMAP.md` carries the public state.
- **An outside scanner reads the code before the cut** (owner, 2026-12-31). The owner runs OpenAI's Daybreak Blue on
  `develop` once the last scope item has merged and saves its export; each finding is checked against the code and
  matched to the records like a report, in the private repo. It is one more reader: it replaces neither the review of
  each PR nor the outside audit that DigiDollar vaults wait for.

## 2. Branch

- Cut `release/digibyte-mobile-X.Y.Z` from `develop` (the branch name keeps the product's old name).
- Bump `versionName` and `versionCode` in `app/build.gradle.kts`, and the version lines in
  `README.md` and `CLAUDE.md` (`scripts/check-doc-version.sh` fails the build until they match). `versionCode` must exceed
  the last HoldFast Wallet release's (40106 for 4.1.6): Play rejects anything else. It is per package, so
  io.digibyte's numbers do not constrain it.
- Refresh the block checkpoints. A stale checkpoint is a recurring release chore, not a
  one-off. `checkpoint_staleness_kat` warns when the newest checkpoint is 14 days old and fails
  CI when it is more than 28 days old (`CKPT_WARN_STALE_DAYS`, `CKPT_MAX_STALE_DAYS`).
  The age is measured from the newest checkpoint's block time, not from the day the table was
  generated. `scripts/gen_block_checkpoints.sh` and `scripts/gen_cf_checkpoints.sh` regenerate
  the tables.

## 3. Core changes land by merge, and the pin must be contained

- Core work lands on core `develop` by **merge — never cherry-pick.** A cherry-pick creates
  new commits, so every app branch pinned to the originals is left pinning commits that are
  on no durable branch.
- The pin rule is **containment**: the app's submodule pin must equal, or be an ancestor of,
  the tip of core `develop` or `master`. Check it with `scripts/check-submodule-pin.sh`.
- **A fix to a script CI runs does not reach open PRs.** CI runs each PR branch's *own copy*
  of the script. After changing `check-submodule-pin.sh` (or any CI-invoked script), merge the
  base into every open PR before deciding the fix worked. (On 2026-10-11, twelve PRs kept
  failing a check that had been fixed on `develop` the day before, for exactly this reason.)

### Landing a fix for a finding that is not yet public

Such a fix is built in the private clone, never pushed to a public branch first, and its tests
travel with it — a KAT's red arm reproduces the bug (see the private `CAMPAIGN.md` §1). It
reaches `develop` through **"Merge pull requests" on its draft security advisory**, from the
advisory's temporary private fork.

- The app repo's **"Base" ruleset blocks that merge.** For the 4.0.86 landing it had to be
  disabled, the advisory PR merged, and the ruleset re-enabled at once. That is an owner action;
  re-enable it in the same sitting.
- **Do not publish an umbrella advisory to "finish" a landing** — publishing deletes its temp
  fork. Publish the per-finding advisories (§8) once the fix has shipped.
- **Land ONE commit per fork (4.1.4).** "Merge commit from fork" copies every commit message of
  the PR into one merge commit. A 100-commit PR (about 89 KB of messages) timed out in the web UI
  every time; the 4.1.2 and 4.1.3 landings were one commit each and merged at once. Before opening
  the advisory PR, build a single commit on top of the fork's `develop` whose tree is the verified
  tree (`git commit-tree <verified>^{tree} -p <public develop tip>`) and check
  `git diff --quiet <verified> <that commit>`.
- **Sync first, and freeze public `develop` until landing.** Public `develop` moves while the
  gates run; each move is another sync merge and another full KAT sweep (4.1.4 needed three:
  #89/#90, #254/#255, then #256). Ask for a merge freeze on both repos when the landing sync starts.
- **If the build predates the landing,** the tag still goes on the built commit (§7.0). After a
  single-commit landing that commit is on no public branch: fetch it from the private clone into
  the public checkout and push the tag, which publishes it and its history. Fetch only `develop`
  there, never `--tags`: one stale local tag makes `git fetch --tags` fail.

## 4. Gates — all of them, at the release commit

Run every gate against the exact commit you will build. A gate run on a neighbouring commit
proves nothing about this one.

1. **Host KATs:** `scripts/run-host-kats.sh`: every suite, zero failures.
   (`scripts/run-host-kats.sh --list` is the list and the count. CI runs the same suites in 12
   shards on every PR; the release gate is still the whole sweep in one go.) Every arm that is expected to fault must run under a time limit (`bounded()`); an
   AddressSanitizer stack-overflow report can deadlock instead of aborting, and one unbounded
   arm stalls the whole sweep.
2. **Unit tests:** core, app (play flavour), app (sideload flavour):
   `./gradlew :core:testMainnetDebugUnitTest :app:testMainnetPlayDebugUnitTest :app:testMainnetSideloadDebugUnitTest --continue`.
3. **JNI registry:** `python3 scripts/gen-jni-registry.py --check`.
4. **Submodule pin:** `scripts/check-submodule-pin.sh`.
5. **Certificate pins:** `scripts/check-pins-live.sh` exits 0, run on the day of the build. A pin that
   went stale after the last release ships stale in this one. Exit 1 and exit 2 stop the release.
   **Exit 3 (INCOMPLETE) means a host on the script's `EXPECTED_DOWN` list was not checked. Only the
   owner may accept it:** for this one release, naming the host, recorded in the private scope file.
   Every other host must pass. What is then unproven is that the app can connect to that host's new
   server at all. The list is part of the script, so the release commit must already carry the right
   one (a host that is back taken off, a date still ahead): every gate runs on the exact commit that
   is built.
6. **Upgrade test on an emulator** holding the previous release with a funded test wallet:
   install over it; saved data loads, sync completes, balance and history are unchanged, the
   missing-funds scan is clean.
7. **Pre-publish UI suite:** `scripts/pre-publish-test.sh`: eleven scenarios on emulators at
   API 28, 33, 34 and 35; `Overall: PASS`, with `PREPUB_ALLOW_SKIP` unset. A skipped scenario
   makes the run `Overall: INCOMPLETE` (exit 2), which is not a pass. It drives the real UI
   and each scenario can fail (first run, wallet creation with and without a screen lock,
   the wallet key tied to the lock, upgrade, restore to a pinned address, peers and height,
   the insufficient-funds refusal, a 60 s soak, Coinomi-compatible sign-in's two DigiScope
   addresses, a restore with the account trees on, a restore with a screen lock); the script header lists the assertions.
   Know what it does not cover: it runs the **debug** build, on **emulators**, and **sends no
   coins**. Its upgrade scenario installs over a wallet that is empty, so it does not replace
   gate 6, and nothing here exercises the release-signed build, a physical device or a
   real spend.
   The upgrade scenario needs the previous release as a debug APK of the same package at
   `test-fixtures/previous-release.apk`. It is not in git; build it at the previous
   release's tag with the same debug key and copy it there:
   `./gradlew :native:assembleMainnetDebug :app:assembleMainnetSideloadDebug`, output
   `app/build/outputs/apk/mainnetSideload/debug/app-mainnet-sideload-debug.apk`. Without the
   fixture the scenario reports SKIP, which is not a pass: a release needs it run.

## 5. Build — on the owner's machine, never in CI

**The release key never goes to CI** (owner decision 2026-10-05). It is also the app-signing
key Google Play holds, so a stolen CI secret would sign a malicious update for every Play and
sideload user.

In your own terminal — not through a Claude session, so the password never enters a transcript:

```bash
export ATB_SIGNING_STORE_FILE=<path to the .p12>
read -rs ATB_SIGNING_STORE_PASSWORD && export ATB_SIGNING_STORE_PASSWORD
scripts/build-release.sh
```

The script refuses a dirty tree, an artifact signed by anything but the release key, more than
one signer, and the wrong package. It then runs `scripts/check-play-device-reach.sh` on the signed
APK and on the AAB, and refuses either one if it requires a hardware feature or an OpenGL ES
version outside that script's lists, restricts screens, or carries an ABI directory other than
`wallet.nativeAbis` (or one without `libcore-lib.so`). `scripts/check-media-apk.py` then reads both
with their R8 mappings, and refuses parts of the media library that open addresses, licences or other
containers, and in the APK a permission that is not on its list. Any refusal exits non-zero before `dist/`
is written. Output, under `dist/vX.Y.Z/`:

| File | Goes to |
|---|---|
| `app-mainnet-play-release.aab` | Play Console |
| `aroundtheblock-wallet-vX.Y.Z.apk` | the sideload release |
| `mapping-play/`, `mapping-sideload/` | **keep forever** — a crash report is unreadable without them |
| `SHA256SUMS` | the sideload release |

## 6. Verify before publishing

- Both artifacts are signed by the release certificate, SHA-256
  `7E:36:DD:B2:85:61:B7:85:6A:D0:B6:27:BF:15:65:39:F8:B5:7F:97:24:21:48:D5:65:09:0C:B0:AA:8E:DF:87`
  (public; it is in `scripts/build-release.sh`).
- `SHA256SUMS` is generated from the files on disk, **never edited by hand**.

## 7. Publish

0. **Tag the source commit** in this repository: `git tag -a vX.Y.Z <the commit you built>`
   and push the tag. DigiByte Mobile 4.0.88 was never tagged; placing which fixes it contained
   took a search of its release notes for a reworded commit hash.
1. **Sideload:** a release on `JohnnyLawDGB/aroundtheblock-wallet-releases`, tag `vX.Y.Z`,
   with the APK and `SHA256SUMS` attached, and the APK's SHA-256 and the signing certificate's
   SHA-256 **in the release notes** (VERIFICATION.md tells users to check the APK against
   `SHA256SUMS`, so it must be there). Then download the published APK and hash
   it — the number on the page must be the number of the file people actually get. Users check
   it as [VERIFICATION.md](VERIFICATION.md) says; keep that file in step if the names or the
   published files change. The hash covers the sideload APK only: a Play install is split APKs
   and is checked by its certificate, never by `SHA256SUMS`. Release
   notes written by hand, **with reporter credits as they are written** (§8).
   Then a **pointer release on this repo** for the same tag, marked Latest, with no assets: title
   "HoldFast Wallet X.Y.Z (source tag — downloads are in the releases repo)", linking the signed
   APK, Play and digiscope.me, with the APK and certificate SHA-256. GitHub shows this repo's
   newest release on its front page; 4.1.0 to 4.1.3 skipped it, and visitors were shown 4.0.89.
2. **Play:** the AAB to open testing, with that release's "what's new" text.
3. **digiscope.me downloads page:** link the new release. Every version field moves together, or
   the page sells one version under another's name (4.1.3 shipped with the 4.1.2 badge, summary
   and "What's new" link): the version badge (`class="ver"`, version and date), the summary
   paragraph's first sentences, the "What's new" link and its text, the APK file name and both
   download links, the SHA-256, and the source tag and commit. Then check the live page names the
   previous release nowhere: `curl -s https://digiscope.me/downloads/ | grep -cF 'v4.1.2'` (the
   version being replaced, written out) must print 0.
   Also copy the APK next to the page (it links to it by a relative path), and move HoldFast's
   own manifest, `digibyte-mobile.json` with `digibyte-mobile-latest.apk`, to this release:
   the site's assistant reads its version from there. The app does not read either file.
   **Never repoint `digibyte-wallet-latest.apk` or `latest.json`.** The retired io.digibyte
   app's in-app updater polls them; they must keep pointing at io.digibyte 4.0.87.2.
4. If the privacy policy changed, update its effective date where it is published.
5. **No rollback across the PIN-STORE migration.** The first release carrying PIN-STORE moves
   the PIN hash, salt and rate-limit counters out of `dgb_pin_store` into
   `noBackupFilesDir/dgb_pin_store.bin` and deletes the old store. A build from before it finds
   no PIN, so a staged rollback or a halted rollout re-served to a migrated user drops their PIN
   and its rate limit. Once that release is out, fix forward; never roll a user back past it.
   If it happens anyway, re-upgrading takes the PIN store the older build wrote (it is the newer
   copy: `PinStoreMigration` migrates an old store that changed since the migration again, and
   deletes one that did not), so the user keeps the PIN they set there, with that build's counters.

## 8. Bounty obligations that ship with the release

- **Credit** every reporter whose finding the release fixes, under the name they gave
  permission for (Hall of Fame list in the private repo). Nobody is credited without
  permission; nobody with permission is left out.
- **Move the bounty target** in `BUG-BOUNTY.md` to this release. The previous target stays in
  scope for 14 days.
- **Advisories.** For every finding this release fixes, publish its GitHub security advisory
  or record in the scope file why not. Reporters are told to keep details private "until the
  fix is publicly disclosed"; shipping the fix without ever publishing the advisory leaves them
  waiting on an event that does not come.
  GitHub publishes only an advisory that is a **draft** (a reported one in `triage` must be
  accepted first) with an **affected product** (ecosystem `other`, package
  `app.aroundtheblock.wallet`, vulnerable `<= previous`, patched `this release`), a description and
  a severity. Post the reporter's comment first, since a published advisory takes no comments, and
  use **Comment**, not the **Close with comment** button beside it, which closes the report.
- **Tell each reporter** the fix has shipped and in which version.

## 9. After the release

- Mark the scope file shipped and open `RELEASE-<next>-SCOPE.md`.
- **Rewrite the first two sections of `ROADMAP.md`** ("Where we are", "Next") and its dates table. Do not stack
  a banner on top: by 4.1.6 the page opened with 370 lines of old ones. A record worth keeping goes to
  `docs/roadmap/HISTORY.md`.
- Commit the private repo (its pre-commit hook refuses recovery phrases and keys) and refresh
  its offline bundles.
- Merge the release branch back into the development line, so nothing fixed on the release
  branch is lost from the next one.
- **Push every branch you want to keep.** A branch that exists on one machine is one disk
  failure from gone. (On 2026-10-11 a finished gate, its CI hook and a lesson about lost work
  were found on a branch that had never been pushed.)

---

## Checklist

```
[ ] 1  RELEASE-X.Y.Z-SCOPE.md complete; outside scanner run on develop and its findings settled; frozen at cut
[ ] 2  release/digibyte-mobile-X.Y.Z cut; version + versionCode bumped (README.md and CLAUDE.md lines too); checkpoints refreshed
[ ] 3  core landed by merge; check-submodule-pin.sh OK
[ ] 4  KATs all green · unit tests ×3 · JNI registry · check-pins-live.sh exit 0 (exit 3 only if the owner accepted it by host name in the scope file) · upgrade test PASS · pre-publish suite `Overall: PASS` (no SKIP; INCOMPLETE is not a pass) — at the release commit
[ ] 5  build-release.sh in the owner's terminal (it also runs check-play-device-reach.sh and check-media-apk.py on the APK and the AAB)
[ ] 6  signer = release cert on both artifacts · SHA256SUMS from disk
[ ] 7  source commit tagged · releases repo (hashes in notes, re-hash the live APK) · Play · digiscope.me link (latest.json untouched)
[ ] 8  credits · bounty target moved · advisories published or justified · reporters told
[ ] 9  scope closed, next opened · ROADMAP.md "Where we are" and "Next" rewritten · private repo committed + bundled · release merged back · branches pushed
```
