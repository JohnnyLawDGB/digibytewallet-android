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
# PUBLISH_DEREF is red by AddressSanitizer (a read of a freed wallet record), not by a failed check. Every arm
# is built with -DSEND_GATE_KAT_REFUSAL_HOOK, the hook that scenario uses to act where another thread could.
#
# Source gates (no scenario can show them):
#   1. "history complete" is set and cleared by the platform only: no core source calls
#      BRWalletSetHistoryComplete, BRWalletClearHistoryComplete or BRWalletSeedVerifiedMark outside their
#      definitions in BRWallet.c.
#   2. The asset send (BRAssetSend.c) passes its signed transaction through BRSignedSpendGate, which asks
#      the gate (G1), before it hands the transaction out. No scenario here drives the asset builder.
#   3. The peer manager lowers the mark at each place it moves its tip back or leaves a branch outside the
#      reorg path: its start on a wallet object, BRPeerManagerRescan, and a fork adopted without its join point.
#      (The third has no scenario: it needs a block window pruned under a live fork.)
#   4. No production source calls BRWalletUpdateTransactionsUnproven: the gate's "a height is proven" rests on it.
#   5. The two publish refusals free by the gate's own answer and do not look the transaction up again.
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
GATE_INC=(-I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include")

# arm -> where its seam must be present
ARMS=(TWO_CONFIRMATIONS NO_GUARD UNCONFIRMED_RULE CURRENT_TIP HISTORY INVALID ANY_TX INERT_DEFAULT ALL_MODES
      REGISTER PROMOTE REORG MARK_PROVEN MARK_RANGE LOWER UNPROVEN SIGNER PUBLISH REQUESTED HASTX_LISTED HASTX_RECORD
      MANAGER_MARK PUBLISH_DEREF)
seam_file() {
    case "$1" in
        TWO_CONFIRMATIONS|NO_GUARD|UNCONFIRMED_RULE) echo BRSendGate.h ;;
        SIGNER) echo BRSpendGate.h ;;
        PUBLISH|REQUESTED|HASTX_LISTED|HASTX_RECORD|MANAGER_MARK|PUBLISH_DEREF) echo BRPeerManager.c ;;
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
# back (ALL_MODES) another device's conflicting send is refused in the scenarios that register one, and, since the
# gate is enforced from creation (TX-CORE-4), a wallet whose history is not stated yet cannot even take its coins.
expect() {
    case "$1" in
        TWO_CONFIRMATIONS) echo "closed_012_open_3 count_three reorg rescan stale_mark" ;;
        NO_GUARD)          echo "count_guard manager_rescan_lowers rescan" ;;
        UNCONFIRMED_RULE)  echo "twenty" ;;
        CURRENT_TIP)       echo "mark_range reload" ;;
        HISTORY)           echo "core_never_sets_history history unwired_closed unwired_closed_publish" ;;
        INVALID)           echo "invalid_open legacy_order" ;;
        ANY_TX)            echo "mark_range receive_open sweep_foreign" ;;
        INERT_DEFAULT)     echo "core_never_sets_history unwired_closed unwired_closed_publish" ;;
        ALL_MODES)         echo "build_order core_never_sets_history hastx_record_promoted history invalid_open legacy_order mark other_device publish_own_record_removed unwired_closed unwired_closed_publish" ;;
        REGISTER)          echo "g2_refuses hastx_listed_refused history publish_refused requested_refused rescan sweep_wallet_coin two_at_once unproven_height unwired_closed unwired_closed_publish" ;;
        PROMOTE)           echo "own_send_promote_refused" ;;
        REORG)             echo "reorg" ;;
        MARK_PROVEN)       echo "closed_012_open_3 manager_start_lowers mark mark_range server_then_p2p stale_mark" ;;
        MARK_RANGE)        echo "mark_range" ;;
        LOWER)             echo "manager_rescan_lowers manager_start_lowers rescan stale_mark" ;;
        UNPROVEN)          echo "unproven_height" ;;
        MANAGER_MARK)      echo "manager_rescan_lowers manager_start_lowers" ;;
        PUBLISH_DEREF)     echo "publish_own_record_removed" ;;
        SIGNER)            echo "history signer unwired_closed" ;;
        PUBLISH)           echo "publish_own_record_removed publish_refused unwired_closed_publish" ;;
        REQUESTED)         echo "requested_refused" ;;
        HASTX_LISTED)      echo "hastx_listed_refused unwired_closed_publish" ;;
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

# ---- source gate 3: the three places the peer manager lowers the mark ----
PM="$CORE_DIR/BRPeerManager.c"
[ "$(grep -c "BRWalletLowerVerifiedMark(manager->wallet, " "$PM")" -eq 3 ] ||
    gate_fail "BRPeerManager.c must lower the mark at exactly three places (start, rescan, a fork without its join point)."
grep -A6 "BRWalletSetBlockHeight(manager->wallet, manager->lastBlock->height);   // the initial verified tip" "$PM" |
    grep -F "BRWalletLowerVerifiedMark(manager->wallet, manager->lastBlock->height);" > /dev/null ||
    gate_fail "the manager's start no longer lowers the mark to its start block."
grep -A6 "BRWalletSetBlockHeight(manager->wallet, manager->lastBlock->height);   // the tip moved back; the wallet follows" "$PM" |
    grep -F "BRWalletLowerVerifiedMark(manager->wallet, manager->lastBlock->height);" > /dev/null ||
    gate_fail "BRPeerManagerRescan no longer lowers the mark with the tip."
grep -A6 "without a confirmation roll-back\", block->height);" "$PM" |
    grep -F "BRWalletLowerVerifiedMark(manager->wallet, block->height);" > /dev/null ||
    gate_fail "the fork adopted without its join point no longer lowers the mark."
# every place the manager's tip is moved to a block that is not the one just verified must be one of those
MOVES="$(grep -c "manager->lastBlock = manager->startSyncFrom;\|manager->lastBlock = temp;\|manager->lastBlock = startSyncFrom;" "$PM")"
[ "$MOVES" -eq 4 ] || gate_fail "BRPeerManager.c moves its tip to a start block or a checkpoint in $MOVES places, not the 4 this gate knows (2 at start, 2 in the rescan). A new one must lower the mark too."
echo "  [gate] the peer manager lowers the mark at its start, in a rescan and for a fork adopted without its join point"

# ---- source gate 4: nothing in a production build calls the unproven height update ----
UNP="BRWalletUpdateTransactionsUnproven *("
if clang -E -w -include stdint.h "${GATE_INC[@]}" "$PM" 2>/dev/null > "$BUILD_DIR/pm.i"; then :; else gate_fail "BRPeerManager.c did not preprocess"; fi
[ -s "$BUILD_DIR/pm.i" ] || gate_fail "the preprocessed BRPeerManager.c is empty"
grep -q "BRWalletUpdateTransactions *(" "$BUILD_DIR/pm.i" || gate_fail "the preprocessed BRPeerManager.c has no proven update either: the gate would see nothing"
grep -q "^void BRWalletUpdateTransactionsUnproven(" "$BUILD_DIR/pm.i" || gate_fail "the preprocessed BRPeerManager.c lacks the declaration this gate sets aside. Re-anchor the gate."
# the declaration (from BRWallet.h) is the one mention a production build may keep
if grep -n "$UNP" "$BUILD_DIR/pm.i" | grep -v ":void BRWalletUpdateTransactionsUnproven("; then
    gate_fail "a production build of BRPeerManager.c calls BRWalletUpdateTransactionsUnproven (it may only be reached in a comparison arm)."
fi
grep -q "$UNP" "$PM" || gate_fail "BRPeerManager.c no longer names the unproven update at all. Re-anchor the gate."
OTHERS="$(grep -ln "$UNP" "$CORE_DIR"/*.c "$CORE_DIR"/*.h "$REPO_ROOT"/native/src/main/jni/bridge/*.c "$REPO_ROOT"/native/src/main/jni/bridge/*.h 2>/dev/null |
          grep -v "^$CORE_DIR/BRWallet\.[ch]\$" | grep -v "^$PM\$" || true)"
if [ -n "$OTHERS" ]; then
    echo "$OTHERS" | sed 's/^/   | /'
    gate_fail "a core or bridge source other than BRWallet.c and BRPeerManager.c names BRWalletUpdateTransactionsUnproven."
fi
echo "  [gate] no production source calls BRWalletUpdateTransactionsUnproven"

# ---- source gate 5: a refused publish frees by the gate's answer ----
[ "$(grep -c "BRWalletSendGatePublishAllows(manager->wallet, tx, &gateOwn)" "$PM")" -eq 2 ] ||
    gate_fail "both publish entries must take the gate's own answer on who owns tx."
[ "$(grep -c "^        if (! gateOwn) BRTransactionFree(tx);\$" "$PM")" -eq 2 ] ||
    gate_fail "both publish refusals must free by the gate's answer alone."
echo "  [gate] both publish refusals free by the gate's own answer"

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
    clang -w -include stdint.h $(flags "$bits") "$@" -DSEND_GATE_KAT_REFUSAL_HOOK -fno-omit-frame-pointer -g "${INC[@]}" \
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
