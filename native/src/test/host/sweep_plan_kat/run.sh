#!/usr/bin/env bash
#
# sweep_plan_kat — a sweep of more coins than one transaction takes is split by the core's BRLegacySweepPlan.h, and
# one that fits is left as it always was. The stress case signs 1,612 synthetic coins of one Komodo phrase key
# through the bridge; phrase_key_kat/verify_sweep.py (no shared code) checks every signature, the fees, the sizes and
# that no coin is spent twice. See sweep_plan_kat_main.c for the cases.
#
#   GREEN  every case passes (ASan + UBSan) and the transactions verify.
#   RED    -DLEGACY_SWEEP_PLAN_UNFIXED=<bit>: each arm must fail the cases named for it, and pass the others.
#
# CORE_DIR may be set to run against another core checkout. Exit code 0 = gate held, 1 = it did not.
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
BRIDGE_DIR="$REPO_ROOT/native/src/main/jni/bridge"
HOST_JNI="$SCRIPT_DIR/../derivation_profiles_kat/host_jni"
BUILD_DIR="$(mktemp -d)"; trap 'rm -rf "$BUILD_DIR"' EXIT
FAIL=0; gate_fail() { echo "GATE FAILURE: $*"; FAIL=1; }
CC="${CC:-clang}"
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0" UBSAN_OPTIONS="halt_on_error=1"
[ -s "$CORE_DIR/BRLegacySweepPlan.h" ] || { echo "GATE FAILURE: no BRLegacySweepPlan.h in $CORE_DIR"; exit 1; }

shopt -s nullglob
SRCS=("$CORE_DIR"/BR{BIP32Sequence,BIP39Mnemonic,Key,Address,Base58,Bech32,Crypto,Network,Set,Transaction,DigiDollar,DigiAsset,Wallet,WalletFilterElements}.c
      "$CORE_DIR"/crypto/{groestl,skein,qubit,odocrypt}.c "$CORE_DIR"/crypto/sha3/*.c)
SAN=(-O1 -g -fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-omit-frame-pointer)
INC=(-I "$HOST_JNI" -I "$BRIDGE_DIR" -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include")
OBJS=()
for s in "${SRCS[@]}"; do
    o="$BUILD_DIR/$(echo "${s#"$CORE_DIR"/}" | tr '/' '_').o"; OBJS+=("$o")
    "$CC" -w -include stdint.h "${SAN[@]}" "${INC[@]}" -c "$s" -o "$o" || { echo "GATE FAILURE: $s did not compile"; exit 1; }
done
ALL=(one_as_ever at_625 largest_first uneconomic trimmed ties exchange_smallest exchange_not_largest exchange_keeps_first
     exchange_undone last_one model nothing_worth undecidable sizes bridge stress)
# $1 name, $2 cases that must fail ("" = none), rest: defines
arm() {
    local name="$1" red="$2" out rc c; shift 2
    "$CC" -w -include stdint.h "${SAN[@]}" "$@" "${INC[@]}" "$SCRIPT_DIR/sweep_plan_kat_main.c" "$BRIDGE_DIR/jni_derive.c" "$BRIDGE_DIR/coin_reservation.c" \
        "${OBJS[@]}" -lm -lpthread -o "$BUILD_DIR/$name" || { echo "GATE FAILURE: $name did not compile"; exit 1; }
    out="$(timeout -k 5 600 "$BUILD_DIR/$name" 2>&1)"; rc=$?
    <<<"$out" grep -Eq 'AddressSanitizer|LeakSanitizer|runtime error:' && { gate_fail "[$name] sanitizer report"; <<<"$out" grep -E 'Sanitizer|runtime error' | head -3; }
    for c in "${ALL[@]}"; do
        if [[ " $red " == *" $c "* ]]; then <<<"$out" grep -q "^RESULT $c fail$" || gate_fail "[$name] $c did not fail"
        else <<<"$out" grep -q "^RESULT $c pass$" || { gate_fail "[$name] $c did not pass"; <<<"$out" grep "^FAIL: $c" | head -3; }; fi
    done
    if [ -z "$red" ]; then
        [ $rc -eq 0 ] || gate_fail "[$name] exit $rc"
        <<<"$out" grep '^NOTE' | sed 's/^/  /'
        <<<"$out" grep -E '^(DEST|COIN|TX) ' | python3 -I "$SCRIPT_DIR/../phrase_key_kat/verify_sweep.py" > "$BUILD_DIR/verify" || gate_fail "[$name] the independent verifier refused a transaction"
        cat "$BUILD_DIR/verify"
        grep -q '^VERIFIED 3 transactions, 1612 of 1612 coins' "$BUILD_DIR/verify" || gate_fail "[$name] not all 1,612 coins are in three verified transactions"
    else [ $rc -ne 0 ] || gate_fail "[$name] exited 0"; echo "  [$name] failed exactly: $red"; fi
}
# A mutant of the header: $1 name, $2 the text it changes (there once), $3 what it becomes, $4 the cases that must fail.
mutant() {
    mkdir "$BUILD_DIR/$1.h"
    python3 -I - "$CORE_DIR/BRLegacySweepPlan.h" "$BUILD_DIR/$1.h/BRLegacySweepPlan.h" "$2" "$3" <<'PY' || { gate_fail "[$1] its text is not in the header exactly once"; return; }
import sys
src = open(sys.argv[1]).read()
if src.count(sys.argv[3]) != 1:
    sys.exit(1)
open(sys.argv[2], "w").write(src.replace(sys.argv[3], sys.argv[4]))
PY
    arm "$1" "$4" -I "$BUILD_DIR/$1.h"
}
echo "--- COMPARISON ARMS ---"
arm red_smallest_first "at_625 largest_first uneconomic trimmed exchange_smallest exchange_not_largest exchange_keeps_first exchange_undone last_one model sizes" -DLEGACY_SWEEP_PLAN_UNFIXED=1
arm red_uneconomic "uneconomic model" -DLEGACY_SWEEP_PLAN_UNFIXED=2
arm red_one_more "at_625 largest_first uneconomic trimmed ties exchange_smallest last_one model sizes stress" -DLEGACY_SWEEP_PLAN_UNFIXED=4
arm red_no_trim "trimmed exchange_not_largest exchange_keeps_first exchange_undone last_one model" -DLEGACY_SWEEP_PLAN_UNFIXED=8
arm red_never_as_ever "one_as_ever model" -DLEGACY_SWEEP_PLAN_UNFIXED=16
arm red_no_exchange "at_625 exchange_smallest model sizes" -DLEGACY_SWEEP_PLAN_UNFIXED=32
echo "--- MUTANTS OF THE HEADER ---"
mutant mut_tie_order '    return a < b;' '    return a > b;' "ties last_one model"
mutant mut_first_unchecked 'if (! _BRLegacySweepPlanSigns(first - given + least, max, feePerKb)) return 0;' '' "exchange_keeps_first model"
mutant mut_any_donor 'for (size_t d = max; d-- > 1; )' 'for (size_t d = 1; d < max; d++)' "exchange_smallest model"
mutant mut_largest_given 'for (size_t d = max; d-- > 1; )' 'for (size_t d = max; d-- > 0; )' "exchange_not_largest model"
mutant mut_exchange_anyway 'if (given <= least || ! _BRLegacySweepPlanSigns(total - least + given, take, feePerKb)) continue;' 'if (given <= least) continue;' "at_625 trimmed exchange_smallest exchange_not_largest exchange_keeps_first exchange_undone last_one model sizes"
mutant mut_goes_on 'if (take < full) break;' '' "last_one model"
echo "--- SHIPPED ---"
arm green ""
[ $FAIL -eq 0 ] && { echo "PASS: sweep_plan_kat"; exit 0; }
echo "FAIL: sweep_plan_kat"; exit 1
