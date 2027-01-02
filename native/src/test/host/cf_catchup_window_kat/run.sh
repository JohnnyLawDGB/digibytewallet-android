#!/usr/bin/env bash
# Host KAT runner, CATCHUP-KILLED-RESCAN: the saved block window reaches the filter scan, so a wallet
# killed while it catches up resumes. See cf_catchup_window_kat_main.c for the invariant and the cases.
#
# Compiles the REAL, live submodule sources with AddressSanitizer, 64-bit and 32-bit. The main file
# #includes BRPeer.c and BRPeerManager.c, so neither is a separate unit.
#
# ARMS. Green is no -D at all, as a shipped build. -DSAVE_WINDOW_AT_TIP_UNFIXED restores the earlier
# shape (always the newest 32,768 headers): the RED cases must FAIL there on the named line, never in
# setup; the guards must PASS there. -DSAVE_WINDOW_PRUNED_UNFIXED lets a held window that misses the scan
# replace the file: only PRUNED_RED fails there, every other case passes. No sanitizer report anywhere. A build error is never evidence.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT
SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0"

ARM=SAVE_WINDOW_AT_TIP_UNFIXED
ARM2=SAVE_WINDOW_PRUNED_UNFIXED
PRUNED_RED=lead_past_the_retention_span_keeps_the_file
declare -A INV=(
    [killed_catchup_resumes_at_the_scan]="kill: the next start resumes, no rebuild from birth"
    [repeated_kills_make_progress]="repeated: this kill resumes where the scan was"
    [boundary_is_exact]="boundary: the top is the tip, then follows the scan block by block"
    [scan_below_resident_headers_keeps_the_file]="no window that cannot serve the scan replaces the file"
    [$PRUNED_RED]="span: a window that misses the scan did not replace the file, the next start resumes"
    [random_kills_never_rebuild]="random: no kill ends in a rebuild from birth"
    [window_follows_the_lowest_needed_height]="needed: the floor is the margin under the lowest needed height"
)
GUARDS=(scan_past_the_held_top_resumes normal_lead_saves_the_newest_headers unarmed_scan_saves_the_newest_headers)

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob
UNITS=(
    "$CORE_DIR/BRWallet.c" "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRMerkleBlock.c"
    "$CORE_DIR/BRCompactFilterChain.c" "$CORE_DIR/BRGCSFilter.c" "$CORE_DIR/BRWalletFilterElements.c"
    "$CORE_DIR/BRCFScanLedger.c" "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRDigiDollar.c" "$CORE_DIR/BRDigiAsset.c"
    "$CORE_DIR/BRKey.c" "$CORE_DIR/BRAddress.c" "$CORE_DIR/BRSet.c" "$CORE_DIR/BRBase58.c" "$CORE_DIR/BRBech32.c"
    "$CORE_DIR/BRCrypto.c" "$CORE_DIR/BRBIP32Sequence.c" "$CORE_DIR/BRBIP39Mnemonic.c"
    "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" "$CORE_DIR/crypto/odocrypt.c"
    "${SHA3_SRCS[@]}"
)
build() {   # build <out> <bits> [flags]; header check levels: the shipped ones (run-host-kats.sh appends them)
    local out="$1" bits="$2"; shift 2
    local m=(); [ "$bits" = 32 ] && m=(-m32)
    "${CC:-clang}" -w -include stdint.h -g -O1 -fsanitize=address -fno-omit-frame-pointer "${m[@]}" "$@" \
        -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" -I "$CORE_DIR/secp256k1" \
        "$SCRIPT_DIR/cf_catchup_window_kat_main.c" "${UNITS[@]}" -lm -lpthread -o "$out"
}
for a in $ARM $ARM2; do
    grep -q "$a" "$CORE_DIR/BRPeerManager.c" || { echo "GATE FAILURE: BRPeerManager.c has no $a seam; -D would be inert."; exit 1; }
done

FAIL=0
run_case() { OUT="$("$1" "$2" 2>&1)"; RC=$?; }
san() { <<<"$OUT" grep -Eq "$SAN_RE"; }
passes() {   # passes <label> <bin> <case>
    run_case "$2" "$3"
    if ! san && [ $RC -eq 0 ] && <<<"$OUT" grep -q "RESULT $3 PASS"; then echo "  [$1 $3] PASS"
    else echo "  [$1 $3] GATE FAILURE: did not pass (rc=$RC)"; <<<"$OUT" grep -E "FAIL|$SAN_RE" | head -8 | sed 's/^/      /'; FAIL=1; fi
}

fails() {   # fails <label> <bin> <case>: on its invariant line, never in setup
    run_case "$2" "$3"
    if ! san && [ $RC -ne 0 ] && <<<"$OUT" grep -qF "  FAIL ${INV[$3]}" && ! <<<"$OUT" grep -q '  FAIL setup:'; then
        echo "  [$1 $3] failed on its invariant, as required"
    else echo "  [$1 $3] GATE FAILURE: did not fail on \"${INV[$3]}\" (rc=$RC)"; <<<"$OUT" grep FAIL | head -8 | sed 's/^/      /'; FAIL=1; fi
}

for bits in 64 32; do
    echo "=== ${bits}-bit ==="
    build "$BUILD_DIR/green$bits" $bits && build "$BUILD_DIR/red$bits" $bits "-D$ARM" &&
        build "$BUILD_DIR/pruned$bits" $bits "-D$ARM2" ||
        { echo "GATE FAILURE: ${bits}-bit build"; exit 1; }
    known="$("$BUILD_DIR/green$bits" | sort)"
    listed="$(printf '%s\n' "${!INV[@]}" "${GUARDS[@]}" | sort)"
    [ "$known" = "$listed" ] || { echo "GATE FAILURE: run.sh and the binary list different cases"; FAIL=1; }
    for c in $known; do passes "$bits green" "$BUILD_DIR/green$bits" "$c"; done
    for c in "${!INV[@]}"; do fails "$bits red" "$BUILD_DIR/red$bits" "$c"; done
    for c in "${GUARDS[@]}"; do passes "$bits red guard" "$BUILD_DIR/red$bits" "$c"; done
    for c in $known; do
        if [ "$c" = "$PRUNED_RED" ]; then fails "$bits pruned" "$BUILD_DIR/pruned$bits" "$c"
        else passes "$bits pruned guard" "$BUILD_DIR/pruned$bits" "$c"; fi
    done
done
[ $FAIL -eq 0 ] || { echo "cf_catchup_window_kat: GATE FAILED"; exit 1; }
echo "cf_catchup_window_kat: ALL PASS (each red case fails on its invariant without the fix; 64-bit and 32-bit)"
