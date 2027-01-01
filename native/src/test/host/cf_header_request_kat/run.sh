#!/usr/bin/env bash
# Host KAT runner: CF-UNSOLICITED (a cfheaders batch enters the chain only as the answer to our own request) and
# CF-WINDOW-RESCAN (heights scanned on replaced headers are scanned again). See cf_header_request_kat_main.c.
#
# The live submodule sources, AddressSanitizer + UndefinedBehaviorSanitizer, 64- and 32-bit. The main file #includes
# BRPeer.c and BRPeerManager.c. Each red arm restores one earlier shape and must fail EXACTLY its cases; every other
# case must pass in it:
#   -DCF_UNSOLICITED_UNFIXED     any peer's batch that continues the chain is appended
#   -DCF_WINDOW_RESCAN_UNFIXED   a rebuild resumes at the scan frontier
#   -DCF_RESCAN_BOUND_UNFIXED    a rebuild always goes back, however often
#   -DCF_RESTORE_ABOVE_CHAIN_UNFIXED  a restored ledger keeps its claims above the restored filter headers
# never_less prints one line per random script; every payment the CF_WINDOW_RESCAN_UNFIXED build finds, green must
# find. It runs in those two builds only (it is slow).
# Green has no -D. No arm may give a sanitizer report. A build error is never evidence.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0"
export UBSAN_OPTIONS="print_stacktrace=0"
SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'

declare -A RED=(
    [CF_UNSOLICITED_UNFIXED]="unrequested_batch_dropped other_peer_dropped first_anchor_dropped short_answer_dropped_and_rotated answer_counts_once source_is_who_answered old_requests_forgotten"
    [CF_WINDOW_RESCAN_UNFIXED]="quorum_rebuild_rescans corroborated_rebuild_rescans lone_hatch_rescans backed_heights_not_rescanned below_floor_stays_scanned bound_counts_below_the_window rescan_stays_inside_the_stored_window lone_rounds_go_by_the_corroborated_claim spent_bound_keeps_disputed_window backing_ends_at_a_fork backing_ends_with_the_chain pin_backs_what_is_below_it rescans_are_bounded bound_forgets_what_was_replaced"
    [CF_RESCAN_BOUND_UNFIXED]="rescans_are_bounded"
    [CF_RESTORE_ABOVE_CHAIN_UNFIXED]="restored_ledger_ends_at_the_chain"
)
ARMS=(CF_UNSOLICITED_UNFIXED CF_WINDOW_RESCAN_UNFIXED CF_RESCAN_BOUND_UNFIXED CF_RESTORE_ABOVE_CHAIN_UNFIXED)

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob
UNITS=()
for u in BRWallet BRTransaction BRMerkleBlock BRCompactFilterChain BRGCSFilter BRWalletFilterElements BRCFScanLedger \
         BRNetwork BRDigiDollar BRDigiAsset BRKey BRAddress BRSet BRBase58 BRBech32 BRCrypto BRBIP32Sequence \
         BRBIP39Mnemonic crypto/groestl crypto/skein crypto/qubit crypto/odocrypt; do UNITS+=("$CORE_DIR/$u.c"); done

FLAGS=(-w -include stdint.h -g -fsanitize=address,undefined -fno-sanitize=alignment -fno-omit-frame-pointer
       -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" -I "$CORE_DIR/secp256k1")
units() {   # units <bits>: the sources no seam here touches, compiled once per word size
    local m=() u n=0; [ "$1" = 32 ] && m=(-m32)
    mkdir -p "$BUILD_DIR/o$1"
    for u in "${UNITS[@]}" "${SHA3_SRCS[@]}"; do
        "${CC:-clang}" "${FLAGS[@]}" "${m[@]}" -c "$u" -o "$BUILD_DIR/o$1/$((n++)).o" || return 1   # numbered: two units share a base name
    done
}
build() {   # build <out> <bits> [-D...]
    local out="$1" bits="$2"; shift 2
    local m=(); [ "$bits" = 32 ] && m=(-m32)
    "${CC:-clang}" "${FLAGS[@]}" "${m[@]}" "$@" "$SCRIPT_DIR/cf_header_request_kat_main.c" "$BUILD_DIR/o$bits"/*.o \
        -lm -lpthread -o "$out"
}

FAIL=0
for a in "${ARMS[@]}"; do
    grep -q "$a" "$CORE_DIR/BRPeerManager.c" || { echo "GATE FAILURE: no $a seam; -D would be inert."; exit 1; }
done

run_arm() {   # run_arm <bits> <arm|green>
    local bits="$1" arm="$2" bin="$BUILD_DIR/$2.$1" red="" flags=() c out rc
    [ "$arm" != green ] && { flags=("-D$arm"); red=" ${RED[$arm]} "; }
    if ! build "$bin" "$bits" "${flags[@]}"; then echo "GATE FAILURE: [$bits $arm] did not compile."; FAIL=1; return; fi
    for c in $("$bin"); do
        [ "$c" = never_less ] && [ "$arm" != green ] && [ "$arm" != CF_WINDOW_RESCAN_UNFIXED ] && continue
        out="$("$bin" "$c" 2>&1)"; rc=$?
        [ "$c" = never_less ] && <<<"$out" grep '^SCRIPT ' > "$BUILD_DIR/scripts.$arm.$bits"
        if <<<"$out" grep -Eq "$SAN_RE"; then
            echo "  [$bits $arm $c] GATE FAILURE: sanitizer report"; <<<"$out" grep -E "$SAN_RE" | head -3; FAIL=1
        elif [ "${red/ $c /}" != "$red" ]; then
            if [ $rc -ne 0 ] && <<<"$out" grep -q "RESULT $c FAIL" && ! <<<"$out" grep -q "FAIL setup"; then
                echo "  [$bits $arm $c] failed, as required: $(<<<"$out" grep -m1 '  FAIL' | sed 's/^ *FAIL *//')"
            else echo "  [$bits $arm $c] GATE FAILURE: did not fail as required (rc=$rc)"; <<<"$out" grep FAIL; FAIL=1; fi
        elif [ $rc -eq 0 ] && <<<"$out" grep -q "RESULT $c PASS"; then echo "  [$bits $arm $c] PASS"
        else echo "  [$bits $arm $c] GATE FAILURE: did not pass (rc=$rc)"; <<<"$out" grep FAIL | sed 's/^/      /'; FAIL=1; fi
    done
}
for bits in 64 32; do
    units "$bits" || { echo "GATE FAILURE: the $bits-bit units did not compile."; exit 1; }
    for arm in green "${ARMS[@]}"; do echo "=== $bits-bit $arm ==="; run_arm "$bits" "$arm"; done
    old="$BUILD_DIR/scripts.CF_WINDOW_RESCAN_UNFIXED.$bits"; new="$BUILD_DIR/scripts.green.$bits"
    lost="$(comm -23 <(grep found "$old" | sort) <(grep found "$new" | sort))"
    n="$(grep -c . "$new")"; a="$(grep -c found "$old")"; b="$(grep -c found "$new")"
    if [ "$n" -eq 0 ] || [ "$n" != "$(grep -c . "$old")" ] || [ -n "$lost" ]; then
        echo "  [$bits never_less] GATE FAILURE: found by the frontier-resume build and not here: ${lost:-(no scripts ran)}"; FAIL=1
    else echo "  [$bits never_less] $n scripts: $a payments found resuming at the frontier, $b here, none lost"; fi
done

echo
if [ "$FAIL" -eq 0 ]; then echo "PASS: cf_header_request_kat (each red arm failed exactly its cases; green clean; 64- and 32-bit)"; exit 0; fi
echo "FAIL: cf_header_request_kat"; exit 1
