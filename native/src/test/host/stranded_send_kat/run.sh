#!/usr/bin/env bash
# Host KAT runner for BRStrandedSend.h -- the stranded-send sweep's decision (republish,
# hold or settle), carrying Android's StrandedSendSelectorTest.kt case for case, and the
# ancestors-first publish plan (TX-QUEUE).
#
# Header-only: includes BRStrandedSend.h and links nothing but libc.
#
#   RED    -DSTRANDED_SEND_UNFIXED re-publishes anything not listed at a confirmed height,
#          without bound (the sweep before the rule). Every RED case MUST fail; every GUARD
#          case pass.
#   RED    -DSTRANDED_PLAN_FIT_UNFIXED answers a group left out for room like one already in the
#          plan, so its attempt is counted. Every FIT_RED case MUST fail; every other case pass.
#   RED    -DSTRANDED_ANCESTORS_UNFIXED publishes each send alone, in the order the sweep takes
#          them (txid order), with a wait each (the sweep before ancestors-first). Every
#          ANCESTOR_RED case MUST fail; every other case pass.
#   GREEN  the shipped rule: every case passes, ALL PASS, exit 0. Both arms under ASan + UBSan.
#
# The cases use Kotlin's literal constants (StrandedSendSelector.kt: window 100, 3 attempts,
# 1 h hold), not the header's BR_STRANDED_* macros, so a changed macro fails here.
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
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0"
SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'

RED_CASES=(absent_from_full_window_aged_out absent_from_full_window_aged_out_after_attempts absent_tried_then_given_up unconfirmed_held_then_retried
           unreadable_height_tried_then_held all_unconfirmed_window_not_full
           one_confirmed_row_anchors_full hold_edges)
GUARD_CASES=(conflicted_only_when_held_and_invalid heights_classify confirmed_listed_settles sentinel_listed_republishes window_bound)
# The ancestors-first plan (TX-QUEUE). ANCESTOR_RED fail under -DSTRANDED_ANCESTORS_UNFIXED; they and
# ANCESTOR_GUARD are GUARD cases of the older seam, which does not touch the plan.
# plan_parent_on_its_hourly_hold_still_goes_first reads the hold from BRStrandedSendDecide, so it is
# RED under both seams: the older one has no hold at all (ANCESTOR_RED_BOTH).
ANCESTOR_RED_BOTH=(plan_parent_on_its_hourly_hold_still_goes_first)
ANCESTOR_RED=(plan_parent_before_child_whatever_the_txid_order
              plan_one_wait_for_the_group plan_shared_parent_published_once
              plan_incomplete_ancestry_published_as_given plan_group_that_does_not_fit_adds_nothing
              plan_duplicate_in_a_group_published_once)
ANCESTOR_GUARD=(plan_group_max_is_25 plan_nothing_to_add_leaves_the_plan plan_taken_and_already_there_count_the_attempt)
# "Did not fit" has an answer of its own. FIT_RED fail under -DSTRANDED_PLAN_FIT_UNFIXED (the answer
# of a group already in the plan, so the attempt is counted) and pass in every other arm: both use a
# plan with no room at all, which the older comparison arms also leave alone.
FIT_RED=(plan_group_that_does_not_fit_is_reported_and_not_counted
         plan_smaller_than_a_group_did_not_fit_not_already_there)

build() {
    local out="$1"; shift
    "$CC" -w -std=c99 -include stdint.h -g -fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-omit-frame-pointer "$@" \
        -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" \
        "$SCRIPT_DIR/stranded_send_kat_main.c" -o "$out"
}

for seam in STRANDED_SEND_UNFIXED STRANDED_ANCESTORS_UNFIXED STRANDED_PLAN_FIT_UNFIXED; do
    if ! grep -q "$seam" "$CORE_DIR/BRStrandedSend.h" 2>/dev/null; then
        echo "GATE FAILURE: $CORE_DIR/BRStrandedSend.h missing or has no $seam seam; -D would be inert."
        exit 1
    fi
done

FAIL=0
build "$BUILD_DIR/red" -DSTRANDED_SEND_UNFIXED || { echo "GATE FAILURE: comparison arm did not compile."; exit 1; }
build "$BUILD_DIR/red_ancestors" -DSTRANDED_ANCESTORS_UNFIXED || { echo "GATE FAILURE: ancestors comparison arm did not compile."; exit 1; }
build "$BUILD_DIR/red_fit" -DSTRANDED_PLAN_FIT_UNFIXED || { echo "GATE FAILURE: fit comparison arm did not compile."; exit 1; }
build "$BUILD_DIR/green" || { echo "GATE FAILURE: shipped arm did not compile."; exit 1; }

echo "--- COMPARISON ARM (-DSTRANDED_SEND_UNFIXED): every RED case MUST fail, every GUARD case pass ---"
out="$("$BUILD_DIR/red" 2>&1)"; rc=$?
<<<"$out" grep -Eq "$SAN_RE" && { echo "  [red] GATE FAILURE: sanitizer report"; FAIL=1; }
[ $rc -eq 0 ] && { echo "  [red] GATE FAILURE: the comparison arm exited 0; it proves nothing"; FAIL=1; }
for c in "${RED_CASES[@]}" "${ANCESTOR_RED_BOTH[@]}"; do
    if <<<"$out" grep -q "^RESULT $c fail$"; then echo "  [red $c] failed, as it must"
    else echo "  [red $c] GATE FAILURE: did not fail in the comparison arm"; FAIL=1; fi
done
for c in "${GUARD_CASES[@]}" "${ANCESTOR_RED[@]}" "${ANCESTOR_GUARD[@]}" "${FIT_RED[@]}"; do
    if <<<"$out" grep -q "^RESULT $c pass$"; then echo "  [red $c] GUARD held"
    else echo "  [red $c] GATE FAILURE: GUARD case did not hold"; <<<"$out" grep "^FAIL: $c" | sed 's/^/      /'; FAIL=1; fi
done

echo "--- COMPARISON ARM (-DSTRANDED_ANCESTORS_UNFIXED): every ANCESTOR_RED case MUST fail, every other case pass ---"
out="$("$BUILD_DIR/red_ancestors" 2>&1)"; rc=$?
<<<"$out" grep -Eq "$SAN_RE" && { echo "  [red-ancestors] GATE FAILURE: sanitizer report"; FAIL=1; }
[ $rc -eq 0 ] && { echo "  [red-ancestors] GATE FAILURE: the comparison arm exited 0; it proves nothing"; FAIL=1; }
for c in "${ANCESTOR_RED[@]}" "${ANCESTOR_RED_BOTH[@]}"; do
    if <<<"$out" grep -q "^RESULT $c fail$"; then echo "  [red-ancestors $c] failed, as it must"
    else echo "  [red-ancestors $c] GATE FAILURE: did not fail in the comparison arm"; FAIL=1; fi
done
for c in "${RED_CASES[@]}" "${GUARD_CASES[@]}" "${ANCESTOR_GUARD[@]}" "${FIT_RED[@]}"; do
    if <<<"$out" grep -q "^RESULT $c pass$"; then echo "  [red-ancestors $c] held"
    else echo "  [red-ancestors $c] GATE FAILURE: a case outside this seam did not pass"; <<<"$out" grep "^FAIL: $c" | sed 's/^/      /'; FAIL=1; fi
done

echo "--- COMPARISON ARM (-DSTRANDED_PLAN_FIT_UNFIXED): every FIT_RED case MUST fail, every other case pass ---"
out="$("$BUILD_DIR/red_fit" 2>&1)"; rc=$?
<<<"$out" grep -Eq "$SAN_RE" && { echo "  [red-fit] GATE FAILURE: sanitizer report"; FAIL=1; }
[ $rc -eq 0 ] && { echo "  [red-fit] GATE FAILURE: the comparison arm exited 0; it proves nothing"; FAIL=1; }
for c in "${FIT_RED[@]}"; do
    if <<<"$out" grep -q "^RESULT $c fail$"; then echo "  [red-fit $c] failed, as it must"
    else echo "  [red-fit $c] GATE FAILURE: did not fail in the comparison arm"; FAIL=1; fi
done
for c in "${RED_CASES[@]}" "${GUARD_CASES[@]}" "${ANCESTOR_RED[@]}" "${ANCESTOR_RED_BOTH[@]}" "${ANCESTOR_GUARD[@]}"; do
    if <<<"$out" grep -q "^RESULT $c pass$"; then echo "  [red-fit $c] held"
    else echo "  [red-fit $c] GATE FAILURE: a case outside this seam did not pass"; <<<"$out" grep "^FAIL: $c" | sed 's/^/      /'; FAIL=1; fi
done

echo "--- SHIPPED ARM: every case MUST pass, ALL PASS, exit 0, no sanitizer report ---"
out="$("$BUILD_DIR/green" 2>&1)"; rc=$?
<<<"$out" grep -Eq "$SAN_RE" && { echo "  [green] GATE FAILURE: sanitizer report"; FAIL=1; }
if [ $rc -ne 0 ] || ! <<<"$out" grep -q "^ALL PASS$"; then
    echo "  [green] GATE FAILURE: shipped arm did not pass (rc=$rc)"; <<<"$out" grep "^FAIL:" | sed 's/^/      /'; FAIL=1
fi
for c in "${RED_CASES[@]}" "${GUARD_CASES[@]}" "${ANCESTOR_RED[@]}" "${ANCESTOR_RED_BOTH[@]}" "${ANCESTOR_GUARD[@]}" "${FIT_RED[@]}"; do
    <<<"$out" grep -q "^RESULT $c pass$" && echo "  [green $c] passed" || { echo "  [green $c] GATE FAILURE: not passed"; FAIL=1; }
done

[ $FAIL -eq 0 ] && echo "stranded_send_kat: GATE HELD (RED re-published without bound, and a child before its parent; GREEN settled, held, gave up, and published parents first)"
exit $FAIL
