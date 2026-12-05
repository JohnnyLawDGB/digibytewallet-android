#!/usr/bin/env bash
#
# seed_read_lock_kat — no signing path reads the wallet's seed while a lock may be clearing it.
# See the header of seed_read_lock_kat_main.c.
#
#   RED    -DSEED_READ_LOCK_UNFIXED (g_seedLock compiled out) under ThreadSanitizer, `window <reader>`, one
#          process per reader: the reader answers with a key derived from the CLEARED seed (neither its
#          golden answer nor a refusal), and TSan reports a data race on g_seed. Every reader, every run.
#   GREEN  golden + window + stress, under ThreadSanitizer and again under AddressSanitizer/UBSan: every
#          answer byte-identical to the pre-fix vectors, every window INTACT (the lock waits for the
#          sign), every locked call refused, nothing else under contention; sanitizer clean.
#   RUNS=N runs each arm N times from one build (default 1). Every arm runs under bounded() (an ASan/TSan
#          report can wedge instead of exiting); a run stopped at the limit fails with its own message.
#   GATES  in the bridge, only seed_snapshot / seed_install / seed_zero / seed_is_valid name g_seed or
#          g_seedValid, and only in jni_wallet.c; between SEED_LOCK() and SEED_UNLOCK() nothing is called
#          but memcpy, secure_zero and the KAT seam (the lock is a leaf: no lock-order cycle can form);
#          no app build defines SEED_READ_LOCK_UNFIXED or SEED_LOCK_SEAM.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
BRIDGE_DIR="$REPO_ROOT/native/src/main/jni/bridge"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT
FAIL=0
gate_fail() { echo "GATE FAILURE: $*"; FAIL=1; }

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

GATE_OUT="$(python3 - "$BRIDGE_DIR" <<'PY'
import re, glob, sys, os
d = sys.argv[1]
src = {os.path.basename(f): open(f).read() for f in glob.glob(os.path.join(d, '*.c'))}
hdr = {os.path.basename(f): open(f).read() for f in glob.glob(os.path.join(d, '*.h'))}
def strip(s):   # comments out, so prose naming g_seed does not count
    s = re.sub(r'/\*.*?\*/', ' ', s, flags=re.S)
    return re.sub(r'//[^\n]*', ' ', s)
def bodies(s):
    for m in re.finditer(r'\n(?:static\s+)?[\w\s\*]+?\b(\w+)\(([^;{]*?)\)\s*\{', s):
        b = s.index('{', m.end() - 1); depth = 0; i = b
        while True:
            if s[i] == '{': depth += 1
            elif s[i] == '}':
                depth -= 1
                if depth == 0: break
            i += 1
        yield m.group(1), s[b:i]
SEED = re.compile(r'\bg_seed(Valid)?\b')
allowed = {'seed_snapshot', 'seed_install', 'seed_zero', 'seed_is_valid'}
readers = []
for f, s in src.items():
    c = strip(s)
    for n, b in bodies(c):
        if SEED.search(b) and not (f == 'jni_wallet.c' and n in allowed): readers.append(f + ':' + n)
for f, s in hdr.items():   # no header may reach the seed either (an inline reader, an extern)
    if SEED.search(strip(s)): readers.append(f)
print('READERS', ' '.join(sorted(readers)))
w = strip(src['jni_wallet.c'])
held = re.findall(r'SEED_LOCK\(\);(.*?)SEED_UNLOCK\(\);', w, flags=re.S)
calls = set()
for h in held: calls |= set(re.findall(r'\b(\w+)\s*\(', h))
print('CALLS', ' '.join(sorted(calls - {'memcpy', 'secure_zero', 'SEED_SEAM', 'sizeof', 'if'})))
print('HELD', len(held))
PY
)"
READERS="$(<<<"$GATE_OUT" sed -n 's/^READERS //p')"; CALLS="$(<<<"$GATE_OUT" sed -n 's/^CALLS //p')"
HELD="$(<<<"$GATE_OUT" sed -n 's/^HELD //p')"
[ -z "$READERS" ] || gate_fail "g_seed / g_seedValid read outside seed_snapshot/seed_install/seed_zero/seed_is_valid: $READERS"
[ -z "$CALLS" ] || gate_fail "g_seedLock is held across a call (it must stay a leaf lock): $CALLS"
[ "${HELD:-0}" -ge 4 ] || gate_fail "expected the lock in seed_snapshot, seed_install, seed_zero and seed_is_valid; found $HELD regions"
if grep -rnE 'SEED_READ_LOCK_UNFIXED|SEED_LOCK_SEAM' "$REPO_ROOT/native" --include='*.kts' --include='*.txt' --include='*.mk' \
     --include='*.cmake' --exclude-dir=test >/dev/null 2>&1; then
    gate_fail "an app build defines SEED_READ_LOCK_UNFIXED or SEED_LOCK_SEAM"
fi

build() {   # <out> <sanitizer flags> <extra -D...>
    local out="$1" san="$2"; shift 2
    # shellcheck disable=SC2086
    clang -w -include stdint.h "$@" -DSEED_LOCK_SEAM $san -fno-omit-frame-pointer -g -O1 \
        -I "$SCRIPT_DIR/../identity_sign_bytes_kat/host_jni" -I "$BRIDGE_DIR" -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" \
        "$SCRIPT_DIR/seed_read_lock_kat_main.c" \
        "$BRIDGE_DIR/jni_wallet_sign.c" "$BRIDGE_DIR/jni_transaction_persist.c" "$BRIDGE_DIR/jni_wallet.c" \
        "$BRIDGE_DIR/coin_reservation.c" "$BRIDGE_DIR/slip13.c" \
        "$CORE_DIR/BRWallet.c" "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRMerkleBlock.c" "$CORE_DIR/BRWalletFilterElements.c" \
        "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRDigiDollar.c" "$CORE_DIR/BRDigiAsset.c" "$CORE_DIR/BRKey.c" "$CORE_DIR/BRAddress.c" \
        "$CORE_DIR/BRSet.c" "$CORE_DIR/BRBase58.c" "$CORE_DIR/BRBech32.c" "$CORE_DIR/BRCrypto.c" "$CORE_DIR/BRBIP32Sequence.c" \
        "$CORE_DIR/BRBIP39Mnemonic.c" "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" \
        "$CORE_DIR/crypto/odocrypt.c" "${SHA3_SRCS[@]}" -lm -lpthread -o "$out"
}
export TSAN_OPTIONS="halt_on_error=0 exitcode=66 report_signal_unsafe=0 suppress_equal_addresses=0"
export ASAN_OPTIONS="detect_leaks=0 abort_on_error=0"   # the host env keeps what it hands out; leaks are not the subject
export UBSAN_OPTIONS="halt_on_error=1 print_stacktrace=1"
RUNS="${RUNS:-1}"
LIMIT_S="${LIMIT_S:-300}"
export SEED_READ_LOCK_ALARM_S=$(( LIMIT_S > 30 ? LIMIT_S - 15 : (LIMIT_S > 1 ? LIMIT_S - 1 : 1) ))
ALARM_MARK="[watchdog] stopped by the in-process alarm"
READERS=(signMessage signIdentityMessage identityAddressSite identityAddressShared
         getDigiDollarReceiveAddress getDigiDollarTaprootKeyHex)

bounded() {   # <outfile> <cmd...>: the command's exit code, or 124 if it was killed at the limit
    local outfile="$1"; shift
    local stopped="$outfile.stopped"
    rm -f "$stopped"
    "$@" >"$outfile" 2>&1 &
    local pid=$!
    ( trap - EXIT; sleep "$LIMIT_S"; : >"$stopped"; kill -9 "$pid" 2>/dev/null ) >/dev/null 2>&1 &
    local watchdog=$!
    wait "$pid" 2>/dev/null; local rc=$?
    kill -9 "$watchdog" 2>/dev/null; wait "$watchdog" 2>/dev/null
    [ -e "$stopped" ] && return 124
    return $rc
}
stopped_by() {   # <rc> <outfile>
    if [ "$1" -eq 124 ]; then STOPPED_BY="stopped by the watchdog at ${LIMIT_S}s"; return 0; fi
    if [ "$1" -eq 142 ] || grep -qF "$ALARM_MARK" "$2"; then
        STOPPED_BY="stopped by the in-process alarm at ${SEED_READ_LOCK_ALARM_S}s, rc=$1"; return 0
    fi
    return 1
}
# TSan reports on g_seed itself (not some other word the step touched).
seed_races() {   # <outfile>
    awk '/WARNING: ThreadSanitizer: data race/ { rep = 1; hit = 0; next }
         rep && index($0, "Location is global '\''g_seed'\''") { hit = 1 }
         rep && index($0, "SUMMARY: ThreadSanitizer: data race") == 1 { if (hit) n++; rep = 0 }
         END { print n + 0 }' "$1"
}

red_ok=0
build "$BUILD_DIR/red" "-fsanitize=thread" -DSEED_READ_LOCK_UNFIXED || { echo "GATE FAILURE: the red arm did not compile"; exit 1; }
for ((r = 1; r <= RUNS; r++)); do
    missing=""
    for f in "${READERS[@]}"; do
        out="$BUILD_DIR/red.$r.$f.out"
        bounded "$out" "$BUILD_DIR/red" window "$f"; rc=$?
        if stopped_by "$rc" "$out"; then
            echo "GATE FAILURE: red run $r ($f) wedged ($STOPPED_BY)"; tail -3 "$out"; missing="$missing $f"; continue
        fi
        if [ "$rc" -ne 66 ] || [ "$(seed_races "$out")" -lt 1 ] || ! grep -q "\[window\] $f: CLEARED-SEED" "$out"; then
            echo "GATE FAILURE: red run $r ($f, rc=$rc) did not show the reader signing from a cleared seed with a race on g_seed"
            grep -m2 "\[window\]" "$out"; missing="$missing $f"
        fi
    done
    if [ -z "$missing" ]; then red_ok=$((red_ok + 1)); else FAIL=1; fi
done
echo "  [red] $red_ok/$RUNS runs: every reader (${READERS[*]}) answered from a cleared seed, TSan race on g_seed"

green_arm() {   # <name> <sanitizer flags> <clean-check regex>
    local name="$1" san="$2" dirty="$3" ok=0
    build "$BUILD_DIR/$name" "$san" || { echo "GATE FAILURE: the $name arm did not compile"; FAIL=1; return; }
    for ((r = 1; r <= RUNS; r++)); do
        local out="$BUILD_DIR/$name.$r.out"
        bounded "$out" "$BUILD_DIR/$name" all; local rc=$?
        local intact; intact="$(grep -c '\[window\] .*: INTACT$' "$out")"
        if [ "$rc" -eq 0 ] && ! grep -qE "$dirty" "$out" && [ "$intact" -eq "${#READERS[@]}" ] \
           && grep -q "seed_read_lock_kat: all phases finished" "$out"; then
            ok=$((ok + 1))
        else
            stopped_by "$rc" "$out" && echo "GATE FAILURE: $name run $r wedged ($STOPPED_BY)"
            echo "GATE FAILURE: $name run $r (rc=$rc, $intact/${#READERS[@]} windows intact)"
            grep -m4 -E "$dirty|FAIL|\[window\]" "$out"; FAIL=1
        fi
    done
    echo "  [$name] $ok/$RUNS runs clean: $(grep -ho '[0-9]* locks against .*' "$BUILD_DIR"/$name.*.out | head -1)"
}
green_arm green-tsan "-fsanitize=thread" "ThreadSanitizer"
green_arm green-asan "-fsanitize=address,undefined -fno-sanitize-recover=undefined" "AddressSanitizer|runtime error"

if [ "$FAIL" -eq 0 ]; then echo "PASS: seed_read_lock_kat (red-then-green under TSan, green under ASan/UBSan, source gates)"; exit 0; fi
echo "FAIL: seed_read_lock_kat"; exit 1
