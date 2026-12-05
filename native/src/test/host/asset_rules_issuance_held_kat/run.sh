#!/usr/bin/env bash
# Host KAT: outputs of a DigiAsset issuance whose rules this wallet cannot read are held as asset
# outputs, never spent as plain DGB (INT-2026-12-04-A). See asset_rules_issuance_held_kat_main.c.
#
# Vectors: core vectors/rules-issuance-held/vectors.txt, shared with Android's
# RulesIssuanceHeldVectorsTest (Kotlin).
#
#   RED    -DASSET_RULES_ISSUANCE_UNFIXED -DASSET_TARGETS_UNFIXED=16384: both readers as they were
#          (an issuance with rules targets only what its instructions appear to name). Must FAIL the
#          checks listed below, and not by a sanitizer report.
#   GREEN  what ships: every check passes, ASan clean.
#
# Exit code 0 = every expectation held, 1 = otherwise (a build error is never evidence).
set -uo pipefail
# Here-strings, never pipes into an early-exit reader (harness_pipe_status_kat).

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

export ASAN_OPTIONS="abort_on_error=1:symbolize=0"
export RULES_HELD_VECTORS="$CORE_DIR/vectors/rules-issuance-held/vectors.txt"
[ -f "$RULES_HELD_VECTORS" ] || { echo "FAIL: $RULES_HELD_VECTORS not found"; exit 1; }

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

build() { # $1=output  $2..=extra flags
    local out="$1"; shift
    "${CC:-clang}" -w -include stdint.h -g -fsanitize=address,undefined -fno-omit-frame-pointer \
        "$@" \
        -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" \
        "$SCRIPT_DIR/asset_rules_issuance_held_kat_main.c" \
        "$CORE_DIR/BRWallet.c" \
        "$CORE_DIR/BRTransaction.c" \
        "$CORE_DIR/BRDigiDollar.c" \
        "$CORE_DIR/BRKey.c" \
        "$CORE_DIR/BRNetwork.c" \
        "$CORE_DIR/BRBIP32Sequence.c" \
        "$CORE_DIR/BRBIP39Mnemonic.c" \
        "$CORE_DIR/BRAddress.c" \
        "$CORE_DIR/BRSet.c" \
        "$CORE_DIR/BRDigiAsset.c" \
        "$CORE_DIR/BRCrypto.c" \
        "$CORE_DIR/BRBase58.c" \
        "$CORE_DIR/BRBech32.c" \
        "$CORE_DIR/crypto/groestl.c" \
        "$CORE_DIR/crypto/skein.c" \
        "$CORE_DIR/crypto/qubit.c" \
        "$CORE_DIR/crypto/odocrypt.c" \
        "${SHA3_SRCS[@]}" \
        -lm -o "$out"
}

echo "=== building RED (ASSET_RULES_ISSUANCE_UNFIXED, ASSET_TARGETS_UNFIXED=16384) ==="
build "$BUILD_DIR/red" -DASSET_RULES_ISSUANCE_UNFIXED -DASSET_TARGETS_UNFIXED=16384 \
    || { echo "FAIL: red arm did not build"; exit 1; }
echo "=== building GREEN ==="
build "$BUILD_DIR/green" || { echo "FAIL: green arm did not build"; exit 1; }

echo "--- RED: must fail the checks below ---"
out="$("$BUILD_DIR/red" 2>&1)"; rc=$?
echo "$out"
if [ $rc -eq 0 ]; then
    echo "FAIL: red arm did not fail (a test that cannot go red proves nothing)"; exit 1
fi
if grep -qE "ERROR: (AddressSanitizer|LeakSanitizer)|runtime error:" <<<"$out"; then
    echo "FAIL: red arm failed for the wrong reason (a sanitizer report, not the expected check)"; exit 1
fi
while IFS= read -r want; do
    [ -n "$want" ] || continue
    if ! grep -qF "FAIL: $want" <<<"$out"; then
        echo "FAIL: red arm did not fail the check it must: $want"; exit 1
    fi
done <<'CHECKS'
rules_op4_mid_output: the classifier holds output 2
rules_op4_mid_output: the decoder holds output 2
rules_op4_mid_output: the count-side carrier does not read output 2 as untargeted
rules_op3_mid_output: the classifier holds output 2
rules_op3_mid_output: the decoder holds output 2
rules_op4_six_outputs: the classifier holds output 4
rules_op4_six_outputs: the decoder holds output 4
rules_op4_no_instruction: the classifier holds output 2
rules_op4_no_instruction: the decoder holds output 2
the rules issuance's output 2 is an asset output
the rules issuance's output is not in the plain balance
a plain send that would need the rules issuance's output fails instead
CHECKS
# The control must still pass on the red arm: the arm breaks only the rule under test.
if grep -qF "FAIL: norules_op1_control" <<<"$out"; then
    echo "FAIL: red arm failed the no-rules control, so it breaks more than the rule under test"; exit 1
fi

echo "--- GREEN: must pass clean ---"
out="$("$BUILD_DIR/green" 2>&1)"; rc=$?
echo "$out"
if [ $rc -ne 0 ]; then echo "FAIL: green arm failed"; exit 1; fi
if grep -qE "ERROR: (AddressSanitizer|LeakSanitizer)|runtime error:" <<<"$out"; then
    echo "FAIL: green arm has a sanitizer report"; exit 1
fi
echo "asset_rules_issuance_held_kat: PASS"
exit 0
