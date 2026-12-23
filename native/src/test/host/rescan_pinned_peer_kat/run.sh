#!/usr/bin/env bash
# Host KAT runner for rescan_pinned_peer_kat: BRPeerManagerRescan keeps a pinned download peer connected, a candidate
# and the download peer, and still moves the tip back (see the header of rescan_pinned_peer_kat_main.c). Compiles the
# REAL, live submodule BRPeer.c + BRPeerManager.c into the test (same link line as download_peer_promote_kat), under
# ASan, twice:
#   shipped               must pass every case;
#   -DRESCAN_PIN_UNFIXED  the old drop of a pinned download peer: must fail, and on the pinned cases' checks.
#
# Compiler: clang, NOT gcc, and `-include stdint.h` -- same crypto/odocrypt.h reasons as bip340_kat.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

build() {   # $1 out, rest: -D flags
    local out="$1"; shift
    clang -w -include stdint.h "$@" \
    -fsanitize=address -fno-omit-frame-pointer -g \
    -I "$CORE_DIR" \
    -I "$CORE_DIR/secp256k1/include" \
    "$SCRIPT_DIR/rescan_pinned_peer_kat_main.c" \
    "$CORE_DIR/BRWallet.c" \
    "$CORE_DIR/BRTransaction.c" \
    "$CORE_DIR/BRMerkleBlock.c" \
    "$CORE_DIR/BRCompactFilterChain.c" \
    "$CORE_DIR/BRGCSFilter.c" \
    "$CORE_DIR/BRWalletFilterElements.c" \
    "$CORE_DIR/BRCFScanLedger.c" \
    "$CORE_DIR/BRNetwork.c" \
    "$CORE_DIR/BRDigiDollar.c" \
    "$CORE_DIR/BRDigiAsset.c" \
    "$CORE_DIR/BRKey.c" \
    "$CORE_DIR/BRAddress.c" \
    "$CORE_DIR/BRSet.c" \
    "$CORE_DIR/BRBase58.c" \
    "$CORE_DIR/BRBech32.c" \
    "$CORE_DIR/BRCrypto.c" \
    "$CORE_DIR/BRBIP32Sequence.c" \
    "$CORE_DIR/BRBIP39Mnemonic.c" \
    "$CORE_DIR/crypto/groestl.c" \
    "$CORE_DIR/crypto/skein.c" \
    "$CORE_DIR/crypto/qubit.c" \
    "$CORE_DIR/crypto/odocrypt.c" \
    "${SHA3_SRCS[@]}" \
    -lm -lpthread \
    -o "$out"
}

build "$BUILD_DIR/shipped" || { echo "GATE FAILED: the shipped build did not compile"; exit 1; }
build "$BUILD_DIR/unfixed" -DRESCAN_PIN_UNFIXED || { echo "GATE FAILED: the red arm did not compile"; exit 1; }

echo "== shipped core (must pass) =="
timeout 120 "$BUILD_DIR/shipped"
rc=$?
if [ "$rc" -ne 0 ]; then echo "GATE FAILED: the shipped core failed (rc=$rc)"; exit 1; fi

echo
echo "== red arm -DRESCAN_PIN_UNFIXED (must fail on the pinned cases) =="
# The red arm is judged on its checks only, not on LeakSanitizer.
red="$(ASAN_OPTIONS=detect_leaks=0 timeout 120 "$BUILD_DIR/unfixed" 2>&1)"
rc=$?
printf '%s\n' "$red"
if [ "$rc" -eq 0 ]; then echo "GATE FAILED: the red arm passed, so the KAT does not see the old drop"; exit 1; fi
if [ "$rc" -eq 124 ]; then echo "GATE FAILED: the red arm timed out"; exit 1; fi
# It must fail for the right reason: in both pinned cases the pinned peer left the candidates, and no check failed in
# the other cases (their behaviour is the old one in both builds).
pinned_fail="$(grep -c 'FAIL: the pinned peer stays a candidate' <<<"$red")"
other_fail="$(awk '/^-- /{pinned = /a pinned download peer/} /FAIL:/ && !pinned {n++} END{print n+0}' <<<"$red")"
if [ "$pinned_fail" -ne 2 ]; then
    echo "GATE FAILED: the red arm did not fail the pinned-candidate check in both pinned cases ($pinned_fail of 2)"; exit 1
fi
if [ "$other_fail" -ne 0 ]; then
    echo "GATE FAILED: the red arm failed $other_fail check(s) outside the pinned cases"; exit 1
fi
echo
echo "GATE PASSED: the shipped core keeps a pinned download peer; the red arm loses it in both pinned cases"
