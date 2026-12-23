#!/usr/bin/env bash
# Host KAT runner for rescan_pinned_peer_kat: a rescan keeps the own node's pinned download peer (connected, a
# candidate, the download peer, asked for headers again), releases any other pin first (bridge/rescan_pin_policy.h),
# and still moves the tip back (see the header of rescan_pinned_peer_kat_main.c). Compiles the REAL, live submodule
# BRPeer.c + BRPeerManager.c and the real bridge header into the test (same link line as download_peer_promote_kat),
# under ASan, three times:
#   shipped                      must pass every case;
#   -DRESCAN_PIN_UNFIXED         the core's old drop of a pinned download peer: must fail every [pin] section, and
#                                nothing else;
#   -DRESCAN_PIN_POLICY_UNFIXED  a bridge that never releases a pin: must fail every [bridge] section, and nothing else;
#   -DRESCAN_PIN_RACE_UNFIXED    the pin lock taken by nobody (bridge_pin_state.h): must fail every [race] section, and
#                                nothing else.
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
    -I "$REPO_ROOT/native/src/main/jni/bridge" \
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
build "$BUILD_DIR/core_red" -DRESCAN_PIN_UNFIXED || { echo "GATE FAILED: the core red arm did not compile"; exit 1; }
build "$BUILD_DIR/bridge_red" -DRESCAN_PIN_POLICY_UNFIXED || { echo "GATE FAILED: the bridge red arm did not compile"; exit 1; }
build "$BUILD_DIR/race_red" -DRESCAN_PIN_RACE_UNFIXED || { echo "GATE FAILED: the race red arm did not compile"; exit 1; }

echo "== shipped (must pass) =="
timeout 120 "$BUILD_DIR/shipped"
rc=$?
if [ "$rc" -ne 0 ]; then echo "GATE FAILED: the shipped build failed (rc=$rc)"; exit 1; fi

# red_arm <binary> <tag> <name>: must exit non-zero, fail at least one check in every section tagged <tag>, and fail
# none outside them. The red arms are judged on their checks only, not on LeakSanitizer.
red_arm() {
    local bin="$1" tag="$2" name="$3" out rc verdict
    echo
    echo "== red arm $name (must fail every $tag section, and only those) =="
    out="$(ASAN_OPTIONS=detect_leaks=0 timeout 120 "$bin" 2>&1)"
    rc=$?
    printf '%s\n' "$out"
    if [ "$rc" -eq 0 ]; then echo "GATE FAILED: $name passed, so the KAT does not see it"; exit 1; fi
    if [ "$rc" -eq 124 ]; then echo "GATE FAILED: $name timed out"; exit 1; fi
    grep -q '^PASSED\|^FAILED' <<<"$out" || { echo "GATE FAILED: $name did not reach its verdict (rc=$rc)"; exit 1; }
    verdict="$(awk -v tag="$tag" '
        /^-- /    { if (sec != "" && tagged && fails[sec] == 0) missed++; sec = $0; tagged = index($0, tag) > 0; fails[sec] = 0 }
        /FAIL:/   { fails[sec]++; if (! tagged) stray++ }
        END       { if (sec != "" && tagged && fails[sec] == 0) missed++; print missed + 0, stray + 0 }' <<<"$out")"
    read -r missed stray <<<"$verdict"
    if [ "$missed" -ne 0 ]; then echo "GATE FAILED: $name passed $missed $tag section(s)"; exit 1; fi
    if [ "$stray" -ne 0 ]; then echo "GATE FAILED: $name failed $stray check(s) outside the $tag sections"; exit 1; fi
}

red_arm "$BUILD_DIR/core_red" "[pin]" "-DRESCAN_PIN_UNFIXED"
red_arm "$BUILD_DIR/bridge_red" "[bridge]" "-DRESCAN_PIN_POLICY_UNFIXED"
red_arm "$BUILD_DIR/race_red" "[race]" "-DRESCAN_PIN_RACE_UNFIXED"

echo
echo "GATE PASSED: the shipped build keeps the own node, releases a watchdog's pin, and the pin lock holds; each red arm fails its sections"
