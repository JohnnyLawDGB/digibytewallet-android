#!/usr/bin/env bash
#
# getdata_tx_log_kat — serving our own transaction logs none of it, and builds it off the stack. See the _main.c.
#
#   RED   -DGETDATA_TX_LOG_UNFIXED: cases C and F must FAIL, with A, B and E still passing;
#         case D must die on its 128 KiB stack.
#   GREEN every case passes; no sanitizer report.
# Case D's builds carry no AddressSanitizer: its report of an overflow on a small stack can hang. They carry
# -fstack-clash-protection, so a frame larger than the guard page always faults instead of stepping over it.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

if ! grep -q GETDATA_TX_LOG_UNFIXED "$CORE_DIR/BRPeer.c"; then
    echo "GATE FAILURE: BRPeer.c is missing a GETDATA_TX_LOG_UNFIXED seam; the red arm would be inert."; exit 1
fi

build() {
    local out="$1"; shift
    clang -w -include stdint.h -g -fno-omit-frame-pointer -DDEBUG "$@" \
        -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" -I "$CORE_DIR/secp256k1" \
        "$SCRIPT_DIR/getdata_tx_log_kat_main.c" \
        "$CORE_DIR/BRMerkleBlock.c" "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRDigiDollar.c" "$CORE_DIR/BRDigiAsset.c" \
        "$CORE_DIR/BRKey.c" "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRAddress.c" "$CORE_DIR/BRSet.c" "$CORE_DIR/BRCrypto.c" \
        "$CORE_DIR/BRBase58.c" "$CORE_DIR/BRBech32.c" \
        "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" "$CORE_DIR/crypto/odocrypt.c" \
        "${SHA3_SRCS[@]}" -lpthread -lm -o "$out"
}
ASAN=(-fsanitize=address,undefined -fno-sanitize=alignment)
build "$BUILD_DIR/red" "${ASAN[@]}" -DGETDATA_TX_LOG_UNFIXED & P1=$!
build "$BUILD_DIR/green" "${ASAN[@]}" & P2=$!
build "$BUILD_DIR/red_big" -fstack-clash-protection -DGETDATA_TX_LOG_UNFIXED & P3=$!
build "$BUILD_DIR/green_big" -fstack-clash-protection & P4=$!
for p in $P1 $P2 $P3 $P4; do wait "$p" || { echo "GATE FAILURE: an arm did not compile"; exit 1; }; done

SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'
FAIL=0
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1"
run() { set +e; OUT="$(timeout 60 "$BUILD_DIR/$1" "$BUILD_DIR/$1.log" ${2:-} 2>&1)"; RC=$?; set -e; }

run red
if [ "$RC" -eq 1 ] && ! <<<"$OUT" grep -Eq "$SAN_RE" && [ "$(<<<"$OUT" grep -c '  FAIL ')" -eq 2 ] && \
   <<<"$OUT" grep -q "  FAIL three known lines for each" && <<<"$OUT" tail -3 | grep -q "  FAIL answered with notfound"; then
    echo "  [red] cases C and F failed, and only they, as required"
else echo "GATE FAILURE: the red arm did not fail exactly cases C and F (rc=$RC)"; echo "$OUT" | tail -15; FAIL=1; fi

run red_big big
if [ "$RC" -eq 139 ] || [ "$RC" -eq 138 ]; then echo "  [red] case D overflowed its stack, as required (rc=$RC)"
else echo "GATE FAILURE: the red arm did not overflow in case D (rc=$RC)"; echo "$OUT" | tail -8; FAIL=1; fi

run green;         G="$OUT"; [ "$RC" -eq 0 ] || FAIL=1
run green_big big; G="$G"$'\n'"$OUT"; [ "$RC" -eq 0 ] || FAIL=1
echo "$G"
if <<<"$G" grep -Eq "$SAN_RE" || [ "$(<<<"$G" grep -c '^PASS')" -ne 2 ]; then FAIL=1; fi

if [ "$FAIL" -ne 0 ]; then echo "FAIL: getdata_tx_log_kat"; exit 1; fi
echo "PASS: getdata_tx_log_kat"
