#!/usr/bin/env bash
# Host KAT runner: how deep a send may stand on the wallet's own unconfirmed coins (SELECT-DEPTH), and
# what re-publishing an unconfirmed send must publish first (REPUBLISH-ANCESTRY). See the _main.c header.
# BRWallet.c is #included by the main, so it is NOT on the clang line.
#
#   RED    one comparison arm per seam. Each arm's RED cases MUST fail and every other case pass:
#            -DSELECT_DEPTH_UNFIXED   the selection walk one generation too deep (25, as before the fix)
#            -DANCESTRY_WALK_UNFIXED  the re-publish before the rule: the send alone, no ancestors
#   GREEN  the shipped core: every case passes, ALL PASS, exit 0.
# Every arm under ASan + UBSan with the leak checker on; a sanitizer report fails the gate.
#
# CORE_DIR may be set to run against a core checkout other than the android submodule.
# Exit code 0 = gate held, 1 = it did not.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

CC="${CC:-clang}"
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0 detect_leaks=1"
SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'

DEPTH_RED=(depth_24_ancestors_not_listed depth_24_ancestors_outpoint_not_selectable
           depth_24_ancestors_no_spendable_maximum depth_24_ancestors_send_refused
           depth_confirmations_bring_the_coin_back)
DEPTH_GUARD=(depth_23_ancestors_selectable depth_24_ancestors_balance_still_counts_it
             depth_25_ancestors_not_selected depth_constant_is_24)
ANCESTRY_RED=(ancestry_train_parents_first ancestry_small_buffer_oldest_part
              ancestry_confirmed_ancestor_left_out ancestry_merge_each_once_parents_first
              ancestry_unconfirmed_receive_goes_first ancestry_train_of_25_whole
              ancestry_train_of_26_oldest_25 ancestry_walk_bounded_at_100_generations
              ancestry_visit_budget_spent_lists_nothing)
ANCESTRY_GUARD=(ancestry_confirmed_parent_send_alone ancestry_no_buffer_nothing ancestry_unknown_hash_nothing
                ancestry_confirmed_send_nothing ancestry_invalid_send_nothing)
ALL_CASES=("${DEPTH_RED[@]}" "${DEPTH_GUARD[@]}" "${ANCESTRY_RED[@]}" "${ANCESTRY_GUARD[@]}")

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

build() {
    local out="$1"; shift
    "$CC" -w -include stdint.h -g -fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-omit-frame-pointer "$@" \
        -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" \
        "$SCRIPT_DIR/unconfirmed_ancestry_kat_main.c" \
        "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRDigiDollar.c" "$CORE_DIR/BRDigiAsset.c" "$CORE_DIR/BRKey.c" \
        "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRAddress.c" "$CORE_DIR/BRSet.c" "$CORE_DIR/BRBase58.c" \
        "$CORE_DIR/BRBech32.c" "$CORE_DIR/BRCrypto.c" "$CORE_DIR/BRBIP32Sequence.c" "$CORE_DIR/BRBIP39Mnemonic.c" \
        "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" "$CORE_DIR/crypto/odocrypt.c" \
        "${SHA3_SRCS[@]}" -lpthread -lm -o "$out"
}

# A seam the core does not carry would make its -D inert and its arm a second green run.
for seam in SELECT_DEPTH_UNFIXED ANCESTRY_WALK_UNFIXED; do
    if ! grep -q "$seam" "$CORE_DIR/BRWallet.c" 2>/dev/null; then
        echo "GATE FAILURE: $CORE_DIR/BRWallet.c missing or has no $seam seam; -D would be inert."
        exit 1
    fi
done

FAIL=0
build "$BUILD_DIR/green" || { echo "GATE FAILURE: shipped arm did not compile."; exit 1; }
build "$BUILD_DIR/depth" -DSELECT_DEPTH_UNFIXED || { echo "GATE FAILURE: depth comparison arm did not compile."; exit 1; }
build "$BUILD_DIR/ancestry" -DANCESTRY_WALK_UNFIXED || { echo "GATE FAILURE: ancestry comparison arm did not compile."; exit 1; }

in_list() { local x="$1"; shift; local y; for y in "$@"; do [ "$x" = "$y" ] && return 0; done; return 1; }

# $1 = arm name, $2 = binary, the rest = the cases that MUST fail in it; every other case must pass.
red_arm() {
    local arm="$1" bin="$2"; shift 2
    local out rc c
    echo "--- COMPARISON ARM ($arm): its RED cases MUST fail, every other case pass ---"
    out="$("$bin" 2>&1)"; rc=$?
    <<<"$out" grep -Eq "$SAN_RE" && { echo "  [$arm] GATE FAILURE: sanitizer report"; FAIL=1; }
    <<<"$out" grep -q "^SETUP FAILED" && { echo "  [$arm] GATE FAILURE: setup failed"; <<<"$out" grep "^SETUP FAILED" | sed 's/^/      /'; FAIL=1; }
    [ $rc -eq 0 ] && { echo "  [$arm] GATE FAILURE: the comparison arm exited 0; it proves nothing"; FAIL=1; }
    for c in "${ALL_CASES[@]}"; do
        if in_list "$c" "$@"; then
            if <<<"$out" grep -q "^RESULT $c fail$"; then echo "  [$arm $c] failed, as it must"
            else echo "  [$arm $c] GATE FAILURE: did not fail in the comparison arm"; FAIL=1; fi
        else
            if <<<"$out" grep -q "^RESULT $c pass$"; then echo "  [$arm $c] held"
            else echo "  [$arm $c] GATE FAILURE: a case outside this seam did not pass"; FAIL=1; fi
        fi
    done
}

red_arm "-DSELECT_DEPTH_UNFIXED" "$BUILD_DIR/depth" "${DEPTH_RED[@]}"
red_arm "-DANCESTRY_WALK_UNFIXED" "$BUILD_DIR/ancestry" "${ANCESTRY_RED[@]}"

echo "--- SHIPPED ARM: every case MUST pass, ALL PASS, exit 0, no sanitizer report ---"
out="$("$BUILD_DIR/green" 2>&1)"; rc=$?
<<<"$out" grep -Eq "$SAN_RE" && { echo "  [green] GATE FAILURE: sanitizer report"; FAIL=1; }
if [ $rc -ne 0 ] || ! <<<"$out" grep -q "^ALL PASS$"; then
    echo "  [green] GATE FAILURE: shipped arm did not pass (rc=$rc)"
    <<<"$out" grep -E "^SETUP FAILED|^RESULT .* fail$" | sed 's/^/      /'; FAIL=1
fi
for c in "${ALL_CASES[@]}"; do
    <<<"$out" grep -q "^RESULT $c pass$" && echo "  [green $c] passed" || { echo "  [green $c] GATE FAILURE: not passed"; FAIL=1; }
done

[ $FAIL -eq 0 ] && echo "unconfirmed_ancestry_kat: GATE HELD (RED: a 26th transaction built, a send re-published without its parents; GREEN: 24 ancestors at most, parents first)"
exit $FAIL
