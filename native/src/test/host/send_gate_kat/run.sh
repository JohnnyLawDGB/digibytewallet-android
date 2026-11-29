#!/usr/bin/env bash
# Host KAT: the send gate (TX-QUEUE, core part). See send_gate_kat_main.c for the rule and the scenarios.
#
# ==== RED-BEFORE-GREEN =======================================================
# One binary per arm; every scenario runs on every arm, one process per scenario.
#   shipped        (no -D)  every scenario passes, under AddressSanitizer + UndefinedBehaviorSanitizer with
#                           the leak checker on. A sanitizer report is a failure whatever the exit code.
#   each -DSEND_GATE_RED_...  must FAIL exactly the scenarios listed for it in expect() below and PASS every
#                           other one. An arm that fails nothing proves nothing; an arm that fails a scenario
#                           it is not listed for means the scenario does not test what it says.
# The seams live in the core: BRSendGate.h, BRWallet.c (the list is above _BRWalletSendGate), BRSpendGate.h,
# BRPeerManager.c. A -D that names nothing would build the shipped code, so each macro must be present there.
# A 32-bit shipped arm runs every scenario too (AddressSanitizer; no leak checker on i386).
#
# Source gates (no scenario can show them):
#   1. "history complete" is set and cleared by the platform only: no core source calls
#      BRWalletSetHistoryComplete, BRWalletClearHistoryComplete or BRWalletSeedVerifiedMark outside their
#      definitions in BRWallet.c.
#   2. The asset send (BRAssetSend.c) passes its signed transaction through BRSignedSpendGate, which asks
#      the gate (G1), before it hands the transaction out. No scenario here drives the asset builder.
set -uo pipefail   # NOT -e: a comparison arm's non-zero exit is captured

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

gate_fail() { echo "GATE FAILED: $*"; exit 1; }

[ -f "$CORE_DIR/BRSendGate.h" ] || gate_fail "$CORE_DIR has no BRSendGate.h (core pin too old? set CORE_DIR)"

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

# arm -> where its seam must be present
ARMS=(TWO_CONFIRMATIONS NO_GUARD UNCONFIRMED_RULE CURRENT_TIP HISTORY INVALID ANY_TX ALWAYS_ENFORCED ALL_MODES
      REGISTER PROMOTE REORG MARK_PROVEN SIGNER PUBLISH REQUESTED HASTX_LISTED HASTX_RECORD)
seam_file() {
    case "$1" in
        TWO_CONFIRMATIONS|NO_GUARD|UNCONFIRMED_RULE) echo BRSendGate.h ;;
        SIGNER) echo BRSpendGate.h ;;
        PUBLISH|REQUESTED|HASTX_LISTED|HASTX_RECORD) echo BRPeerManager.c ;;
        *) echo BRWallet.c ;;
    esac
}
for arm in "${ARMS[@]}"; do
    grep -q "SEND_GATE_RED_$arm" "$CORE_DIR/$(seam_file "$arm")" ||
        gate_fail "SEND_GATE_RED_$arm is not present in $(seam_file "$arm"): the -D would select nothing"
done

# The scenarios each arm must fail: exactly these, no others. Where an arm fails a scenario that is not named
# after it, that is the rule showing through a second door: with the registration check gone (REGISTER) the two
# peer handlers let a listed send in, because the registration is what refuses it there; with every mode held
# back (ALL_MODES) another device's conflicting send is refused in the scenarios that register one.
expect() {
    case "$1" in
        TWO_CONFIRMATIONS) echo "closed_012_open_3 count_three reorg" ;;
        NO_GUARD)          echo "count_guard" ;;
        UNCONFIRMED_RULE)  echo "twenty" ;;
        CURRENT_TIP)       echo "reload rescan" ;;
        HISTORY)           echo "core_never_sets_history history unarmed_inert" ;;
        INVALID)           echo "invalid_open legacy_order" ;;
        ANY_TX)            echo "receive_open sweep_foreign" ;;
        ALWAYS_ENFORCED)   echo "unarmed_inert unarmed_inert_publish" ;;
        ALL_MODES)         echo "hastx_record_promoted invalid_open legacy_order other_device" ;;
        REGISTER)          echo "g2_refuses hastx_listed_refused history publish_refused requested_refused sweep_wallet_coin two_at_once" ;;
        PROMOTE)           echo "own_send_promote_refused" ;;
        REORG)             echo "reorg" ;;
        MARK_PROVEN)       echo "closed_012_open_3 mark server_then_p2p" ;;
        SIGNER)            echo "history signer" ;;
        PUBLISH)           echo "publish_refused" ;;
        REQUESTED)         echo "requested_refused" ;;
        HASTX_LISTED)      echo "hastx_listed_refused" ;;
        HASTX_RECORD)      echo "hastx_record_promoted" ;;
    esac
}

# ---- source gate 1: the platform alone sets and clears "history complete", and seeds the mark ----
for fn in BRWalletSetHistoryComplete BRWalletClearHistoryComplete BRWalletSeedVerifiedMark; do
    # every use in a core source that is not the definition in BRWallet.c, the declaration in BRWallet.h, or a comment
    uses="$(grep -n "$fn *(" "$CORE_DIR"/*.c "$CORE_DIR"/*.h | grep -v "^$CORE_DIR/BRWallet.h:" |
            grep -Ev ":[0-9]+: *(//|\*|/\*)" | grep -Ev "^$CORE_DIR/BRWallet.c:[0-9]+:void $fn\(" |
            grep -Ev "//.*$fn *\(" || true)"
    if [ -n "$uses" ]; then
        echo "$uses" | sed 's/^/   | /'
        gate_fail "$fn is called from the core. Only the platform may call it: the peer manager reports sync at the header tip."
    fi
    grep -q "^void $fn(" "$CORE_DIR/BRWallet.c" || gate_fail "$fn is not defined in BRWallet.c. Re-anchor the gate."
done
if grep -n "HistoryComplete *(\|SeedVerifiedMark *(" "$CORE_DIR/BRPeerManager.c" "$CORE_DIR/BRPeer.c" | grep -v "BRWalletHistoryComplete *("; then
    gate_fail "BRPeerManager.c or BRPeer.c names a history-complete or mark setter."
fi
echo "  [gate] no core source calls BRWalletSetHistoryComplete, BRWalletClearHistoryComplete or BRWalletSeedVerifiedMark"

# ---- source gate 2: the asset send hands out nothing that did not pass the signer gate ----
ASSET_FN="$(tr -s '[:space:]' ' ' < "$CORE_DIR/BRAssetSend.c")"
POST="${ASSET_FN#*BRWalletSignTransaction(wallet, tx, 0, seed, seedLen)}"
[ "$POST" != "$ASSET_FN" ] || gate_fail "BRAssetSend.c's signing call was not found. Re-anchor the gate."
GATED="${POST%%\*txOut = tx;*}"
[ "$GATED" != "$POST" ] || gate_fail "BRAssetSend.c's hand-out of the signed transaction was not found. Re-anchor the gate."
<<<"$GATED" grep -qF "if (! BRSignedSpendGate(wallet, tx, now)) { r = BR_ASSET_TRANSFER_GATE_REFUSED; goto out; }" ||
    gate_fail "BRAssetSend.c must pass the signed transaction through BRSignedSpendGate before it hands it out."
grep -qF "if (wallet && ! BRWalletSendGateSignerAllows(wallet, tx)) return 0;" "$CORE_DIR/BRSpendGate.h" ||
    gate_fail "BRSignedSpendGate no longer asks BRWalletSendGateSignerAllows."
echo "  [gate] the asset send passes its signed transaction through BRSignedSpendGate, which asks the gate"

# Two kinds of source. The seams are read only by send_gate_kat_main.c (which #includes BRPeer.c,
# BRPeerManager.c, BRSpendGate.h and BRWalletSend.h) and by BRWallet.c, so those two are compiled per arm.
# Everything else is the same in every arm and is compiled once per word size, with -O1: the fixtures derive
# several hundred addresses per scenario, and unoptimised key derivation under the sanitizers takes minutes.
PER_ARM=("$SCRIPT_DIR/send_gate_kat_main.c" "$CORE_DIR/BRWallet.c")
COMMON=("$CORE_DIR/BRCoinReservation.c" "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRMerkleBlock.c"
        "$CORE_DIR/BRCompactFilterChain.c" "$CORE_DIR/BRGCSFilter.c" "$CORE_DIR/BRWalletFilterElements.c"
        "$CORE_DIR/BRCFScanLedger.c" "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRDigiDollar.c" "$CORE_DIR/BRDigiAsset.c"
        "$CORE_DIR/BRKey.c" "$CORE_DIR/BRAddress.c" "$CORE_DIR/BRSet.c" "$CORE_DIR/BRBase58.c" "$CORE_DIR/BRBech32.c"
        "$CORE_DIR/BRCrypto.c" "$CORE_DIR/BRBIP32Sequence.c" "$CORE_DIR/BRBIP39Mnemonic.c"
        "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" "$CORE_DIR/crypto/odocrypt.c"
        "${SHA3_SRCS[@]}")
# None of the common sources may read a seam: one compiled without the -D would silently be the shipped code.
if grep -l "SEND_GATE_RED_" "${COMMON[@]}" 2>/dev/null; then
    gate_fail "a source compiled once for all arms reads a SEND_GATE_RED_ seam (listed above): move it to PER_ARM"
fi
for f in BRPeer.c BRPeerManager.c BRSpendGate.h BRWalletSend.h BRSendGate.h; do
    grep -q "\"$f\"" "$SCRIPT_DIR/send_gate_kat_main.c" || gate_fail "send_gate_kat_main.c no longer #includes $f, so its seams are not compiled per arm"
done

flags() {   # $1 = 64 | 32: the sanitizer and include flags
    if [ "$1" = 32 ]; then echo "-m32 -fsanitize=address"; else echo "-fsanitize=address,undefined -fno-sanitize-recover=undefined"; fi
}
INC=(-I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include")

# $1 = 64 | 32. Compiles the common sources into $BUILD_DIR/common$1/, several at a time.
build_common() {
    local bits="$1" src obj n=0 fail=0
    mkdir -p "$BUILD_DIR/common$bits"
    for src in "${COMMON[@]}"; do
        obj="$BUILD_DIR/common$bits/$(basename "$(dirname "$src")")_$(basename "${src%.c}").o"
        # shellcheck disable=SC2046
        ( clang -w -include stdint.h $(flags "$bits") -O1 -fno-omit-frame-pointer -g "${INC[@]}" -c "$src" -o "$obj" \
              > "$obj.log" 2>&1 || touch "$obj.failed" ) &
        n=$((n + 1)); [ $((n % JOBS)) -eq 0 ] && wait
    done
    wait
    for obj in "$BUILD_DIR/common$bits"/*.failed; do [ -e "$obj" ] && { cat "${obj%.failed}.log"; fail=1; }; done
    return $fail
}

# $1 out, $2 = 64 | 32, rest: the arm's -D. Needs build_common for that word size first (gcc-multilib for 32).
build() {
    local out="$1" bits="$2"; shift 2
    # shellcheck disable=SC2046
    clang -w -include stdint.h $(flags "$bits") "$@" -fno-omit-frame-pointer -g "${INC[@]}" \
        "${PER_ARM[@]}" "$BUILD_DIR/common$bits"/*.o -lm -lpthread -o "$out"
}

JOBS="${KAT_JOBS:-4}"
echo "=== building 1 shipped arm, ${#ARMS[@]} comparison arms and the 32-bit shipped arm ($JOBS at a time) ==="
shopt -s nullglob
build_common 64 || gate_fail "the common sources did not build"
build_common 32 || gate_fail "the common sources did not build -m32 (gcc-multilib?)"
shopt -u nullglob
pids=()
launch() {   # $1 name, $2 bits, rest flags
    local name="$1" bits="$2"; shift 2
    ( build "$BUILD_DIR/$name" "$bits" "$@" > "$BUILD_DIR/$name.build.log" 2>&1 || touch "$BUILD_DIR/$name.build.failed" ) &
    pids+=($!)
    if [ "${#pids[@]}" -ge "$JOBS" ]; then wait "${pids[0]}"; pids=("${pids[@]:1}"); fi
}
launch shipped 64
launch shipped32 32
for arm in "${ARMS[@]}"; do launch "red_$arm" 64 "-DSEND_GATE_RED_$arm"; done
wait
for name in shipped shipped32 "${ARMS[@]/#/red_}"; do
    if [ -e "$BUILD_DIR/$name.build.failed" ] || [ ! -x "$BUILD_DIR/$name" ]; then
        sed 's/^/   | /' "$BUILD_DIR/$name.build.log"
        gate_fail "arm $name did not build"
    fi
done

SCENARIOS=()
while IFS= read -r s; do SCENARIOS+=("$s"); done < <("$BUILD_DIR/shipped" --list)
[ "${#SCENARIOS[@]}" -ge 20 ] || gate_fail "the shipped arm lists ${#SCENARIOS[@]} scenarios"

ASAN_LEAK="halt_on_error=1 abort_on_error=0 detect_leaks=1 symbolize=0"
ASAN_OFF="halt_on_error=1 abort_on_error=0 detect_leaks=0 symbolize=0"
export UBSAN_OPTIONS="halt_on_error=1 print_stacktrace=0"
export LSAN_OPTIONS="exitcode=23"
BANNER="ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:"

# Runs scenario $2 of binary $1 with ASAN_OPTIONS $3, bounded; log in $4. Prints pass | fail | broken.
#   pass    exit 0, "ALL PASS", no sanitizer report
#   fail    non-zero exit with a FAIL line or a sanitizer report
#   broken  anything else (a timeout, a crash with neither): never counts as red or as green
run_one() {
    local bin="$1" scenario="$2" opts="$3" log="$4" ex
    ASAN_OPTIONS="$opts" timeout 120 "$bin" "$scenario" > "$log" 2>&1
    ex=$?
    if [ "$ex" -eq 0 ] && grep -q "ALL PASS" "$log" && ! grep -Eq "$BANNER" "$log"; then echo pass; return; fi
    if [ "$ex" -ne 0 ] && [ "$ex" -ne 124 ] && grep -Eq "^   FAIL:|$BANNER" "$log"; then echo fail; return; fi
    echo broken
}

echo
echo "---- [SHIPPED] every scenario passes, leak checker on ----"
for s in "${SCENARIOS[@]}"; do
    v="$(run_one "$BUILD_DIR/shipped" "$s" "$ASAN_LEAK" "$BUILD_DIR/shipped.$s.log")"
    if [ "$v" != pass ]; then
        sed 's/^/   | /' "$BUILD_DIR/shipped.$s.log"
        gate_fail "the shipped arm did not pass scenario=$s ($v)"
    fi
    echo "   shipped: $s ($(grep -c '^   PASS:' "$BUILD_DIR/shipped.$s.log") checks)"
done

echo
echo "---- [32-BIT] every scenario passes on the shipped arm built -m32 ----"
for s in "${SCENARIOS[@]}"; do
    v="$(run_one "$BUILD_DIR/shipped32" "$s" "$ASAN_OFF" "$BUILD_DIR/shipped32.$s.log")"
    if [ "$v" != pass ]; then
        sed 's/^/   | /' "$BUILD_DIR/shipped32.$s.log"
        gate_fail "the 32-bit shipped arm did not pass scenario=$s ($v)"
    fi
done
echo "   32-bit clean: ${#SCENARIOS[@]} scenarios"

echo
echo "---- [RED-THEN-GREEN] each comparison arm fails exactly its own scenarios ----"
# One arm: every scenario, leak checker off (an arm that skips a refusal may leave the fixture's own objects
# behind). Writes $BUILD_DIR/red_<arm>.verdict: "ok" and its red lines, or the reason it is not ok.
check_arm() {
    local arm="$1" s v got want failed=()
    {
        for s in "${SCENARIOS[@]}"; do
            v="$(run_one "$BUILD_DIR/red_$arm" "$s" "$ASAN_OFF" "$BUILD_DIR/red_$arm.$s.log")"
            case "$v" in
                pass) ;;
                fail) failed+=("$s") ;;
                *) sed 's/^/   | /' "$BUILD_DIR/red_$arm.$s.log"
                   echo "NOT OK: arm SEND_GATE_RED_$arm stopped on scenario=$s without failing a check (timeout or crash)"
                   return ;;
            esac
        done
        got="$(printf '%s\n' ${failed[@]+"${failed[@]}"} | sort | tr '\n' ' ' | sed 's/ $//')"
        want="$(expect "$arm")"
        if [ "$got" != "$want" ]; then
            echo "   SEND_GATE_RED_$arm failed:   ${got:-(nothing)}"
            echo "   expected exactly:           $want"
            for s in ${failed[@]+"${failed[@]}"}; do grep -m3 "^   FAIL:\|ERROR:" "$BUILD_DIR/red_$arm.$s.log" | sed "s/^/   | $s: /"; done
            echo "NOT OK: arm SEND_GATE_RED_$arm does not fail exactly its own scenarios"
            return
        fi
        for s in "${failed[@]}"; do
            echo "   SEND_GATE_RED_$arm: $s -> $(grep -m1 -E "^   FAIL:|$BANNER" "$BUILD_DIR/red_$arm.$s.log" | sed 's/^ *//')"
        done
        echo "ok"
    } > "$BUILD_DIR/red_$arm.verdict" 2>&1
}
pids=()
for arm in "${ARMS[@]}"; do
    check_arm "$arm" &
    pids+=($!)
    if [ "${#pids[@]}" -ge "$JOBS" ]; then wait "${pids[0]}"; pids=("${pids[@]:1}"); fi
done
wait
reds=0; bad=0
for arm in "${ARMS[@]}"; do
    grep -v '^ok$' "$BUILD_DIR/red_$arm.verdict"
    if [ "$(tail -1 "$BUILD_DIR/red_$arm.verdict")" != ok ]; then bad=1; continue; fi
    reds=$((reds + $(grep -c "^   SEND_GATE_RED_$arm: " "$BUILD_DIR/red_$arm.verdict")))
done
[ "$bad" -eq 0 ] || gate_fail "a comparison arm did not fail exactly its own scenarios (see above)"

echo
echo "send_gate_kat: RED-BEFORE-GREEN OK (${#ARMS[@]} comparison arms, $reds red scenario runs, each arm failing exactly its own), shipped OK (${#SCENARIOS[@]} scenarios, leak checker on), 32-bit pass OK, source gates OK"
exit 0
