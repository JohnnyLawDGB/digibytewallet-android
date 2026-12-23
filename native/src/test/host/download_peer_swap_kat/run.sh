#!/usr/bin/env bash
# Host KAT runner for download_peer_swap_kat: BRPeerManagerSwapDownloadPeer drops the download peer and leaves the
# tip where it is (see the header of download_peer_swap_kat_main.c). Built twice: the shipped core, which must pass,
# the red arm -DDOWNLOAD_PEER_SWAP_UNFIXED (the old way, a rescan), and the red arm -DDOWNLOAD_PEER_SWAP_PIN_UNFIXED
# (the first swap, which dropped a pinned own node), which must each fail.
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
    "$SCRIPT_DIR/download_peer_swap_kat_main.c" \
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
build "$BUILD_DIR/red" -DDOWNLOAD_PEER_SWAP_UNFIXED || { echo "GATE FAILED: the red arm did not compile"; exit 1; }
build "$BUILD_DIR/redpin" -DDOWNLOAD_PEER_SWAP_PIN_UNFIXED || { echo "GATE FAILED: the pin red arm did not compile"; exit 1; }

# LeakSanitizer stays on where the platform has it (Linux): every case drains its peers' pending
# callbacks and frees its manager and wallet.
echo "=== shipped: must pass ==="
timeout 120 "$BUILD_DIR/shipped" || { echo "FAIL: download_peer_swap_kat (shipped)"; exit 1; }
echo "=== red arm (the swap is a rescan, which moves the tip back): must fail ==="
OUT="$(ASAN_OPTIONS=detect_leaks=0 timeout 120 "$BUILD_DIR/red" 2>&1)"; RC=$?
echo "$OUT" | grep FAIL || true
if [ $RC -eq 0 ] || ! grep -q "FAIL: the tip did not move" <<<"$OUT"; then echo "GATE FAILED: the red arm (rc=$RC) did not fail on the tip"; exit 1; fi
echo "=== pin red arm (the first swap, which dropped a pinned download peer): must fail, on both pins ==="
OUT="$(ASAN_OPTIONS=detect_leaks=0 timeout 120 "$BUILD_DIR/redpin" 2>&1)"; RC=$?
echo "$OUT" | grep FAIL || true
if [ $RC -eq 0 ] || [ "$(grep -c "FAIL: the pinned download peer is not swapped" <<<"$OUT")" -ne 2 ]; then
    echo "GATE FAILED: the pin red arm (rc=$RC) did not fail on both pins"; exit 1
fi
echo "ALL PASS: download_peer_swap_kat"
