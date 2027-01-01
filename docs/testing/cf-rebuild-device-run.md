# Device run: a filter-header rebuild, a refused checkpoint, a kill

CF-WINDOW-RESCAN. What the host tests cannot show: the real files, the real process deaths. **Debug build
only**, on the Note 8 or the Moto G. Two adb hooks; neither exists in a release build:

| Property | Effect |
|---|---|
| `debug.digibyte.ckpt_shut 1` | The transaction checkpoint is refused, as for a wallet above its limit (`DebugSyncHooks`, behind `BuildConfig.DEBUG`). `0` ends it. |
| `debug.digibyte.cf_rebuild H.N` | Once per new value, replaces the filter-header chain as if `H` hosts disagreed with it. `N` only makes the value new. Acted on within about 10 s (keep-alive). The value found at the app's first look is ignored. (`WALLET_DEBUG_HOOKS`, `jni_peer.c`.) |

Both are gone after a reboot. Use a synced wallet whose balance and history you have written down.

```bash
D="adb -s <serial>"; P=app.aroundtheblock.wallet.debug
A=$P/app.aroundtheblock.wallet.MainActivity
./gradlew :app:assembleMainnetSideloadDebug
$D install -r app/build/outputs/apk/mainnetSideload/debug/app-mainnet-sideload-debug.apk
$D shell setprop debug.digibyte.ckpt_shut 0
$D logcat -c
$D logcat -v time | grep -E "cf-debug|cf-rescan|cf-ledger: restored|cursor snap|CF restore preflight|cfheaders: re-anchoring" &

# The stored ledger: start, scanned, requested, abandoned, holes (six little-endian words after the magic and version)
led() { $D exec-out run-as $P sh -c 'cat files/saved_cf_ledger*.bin' | od -An -tu4 -j8 -N20; }
ls_() { $D shell run-as $P ls -l files | grep -E "saved_(cf_ledger|filter_headers|blocks)"; }
```

`led` names the legacy wallet's file when there is one wallet; with several, give the file's full name.

**1. A rebuild, saves working.** Open the app, wait for the tip and 30 s more.

```bash
led; ls_
$D shell setprop debug.digibyte.cf_rebuild 2.1
sleep 40; led; ls_
```

Expect `cf-debug: filter-header chain replaced as if by 2 host(s): the scan resumed at X, now at Y`, with Y
at least 1,000 blocks back unless less was scanned; the scan back at the tip within minutes; balance and history unchanged.

**2. A rebuild with the checkpoint refused, then a kill.**

```bash
$D shell setprop debug.digibyte.ckpt_shut 1
sleep 25; led
$D shell setprop debug.digibyte.cf_rebuild 2.2
sleep 40; led                       # scanned = requested, holes 0, both below Y of the log line
ls_                                 # saved_filter_headers is newer than before: headers are not held back
$D shell am force-stop $P
$D shell am start -n $A
```

Expect `cf-ledger: restored` and the scan to resume at or below Y, **no** `CF restore preflight requires`.

**3. Kills at random moments.** With the app open (unlock it after each start):

```bash
$D shell setprop debug.digibyte.ckpt_shut 0
for i in $(seq 3 12); do
  $D shell setprop debug.digibyte.cf_rebuild 2.$i
  sleep $((RANDOM % 40 + 5)); $D shell am force-stop $P; sleep 2
  $D shell am start -n $A; sleep 60
done
```

Expect no `CF restore preflight requires`, the tip reached at the end, and balance and history as written down.

**Afterwards:** `$D shell setprop debug.digibyte.ckpt_shut 0; $D shell setprop debug.digibyte.cf_rebuild ''`
