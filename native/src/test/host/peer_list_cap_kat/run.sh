#!/usr/bin/env bash
# Host KAT runner for peer_list_cap_kat (PEER-LIST-CAP-ON-ADD): the manager's candidate list never holds more than
# BR_PEER_LIST_MAX_PEERS (BRPeerListCap.h), whichever way a peer comes in; at the limit a newer peer replaces the
# oldest one that is neither pinned nor in the canon, and an older one is refused. Compiles the REAL, live submodule
# BRPeer.c + BRPeerManager.c and the bridge's saved_peers_deserialize.h into the test (same link line as
# rescan_pinned_peer_kat), under ASan, four times:
#   shipped                           must pass every case;
#   -DPEER_LIST_CAP_UNFIXED           the add with no limit and no trim of a saved list (BRPeerManager.c): must fail
#                                     every [cap] section, and nothing else;
#   -DPEER_LIST_CANON_ANY_PORT_RED    the canon protected by address on any port (BRPeerListCap.h; core #119 at
#                                     37a0067): must fail every [port] section, and nothing else;
#   -DPEER_LIST_TRIM_UNPROTECTED_RED  the trims cut the pin and the canon like any old peer (BRPeerManager.c): must
#                                     fail every [trim] section, and nothing else.
#
# Compiler: clang, NOT gcc, and `-include stdint.h` -- same crypto/odocrypt.h reasons as bip340_kat.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

for seam in "BRPeerManager.c PEER_LIST_CAP_UNFIXED" "BRPeerListCap.h PEER_LIST_CANON_ANY_PORT_RED" \
            "BRPeerManager.c PEER_LIST_TRIM_UNPROTECTED_RED"; do
    set -- $seam
    if ! grep -q "$2" "$CORE_DIR/$1" 2>/dev/null; then
        echo "GATE FAILED: $CORE_DIR/$1 has no $2 seam; its red arm would be inert"
        exit 1
    fi
done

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
    "$SCRIPT_DIR/peer_list_cap_kat_main.c" \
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
build "$BUILD_DIR/red_cap" -DPEER_LIST_CAP_UNFIXED || { echo "GATE FAILED: the [cap] red arm did not compile"; exit 1; }
build "$BUILD_DIR/red_port" -DPEER_LIST_CANON_ANY_PORT_RED || { echo "GATE FAILED: the [port] red arm did not compile"; exit 1; }
build "$BUILD_DIR/red_trim" -DPEER_LIST_TRIM_UNPROTECTED_RED || { echo "GATE FAILED: the [trim] red arm did not compile"; exit 1; }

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

red_arm "$BUILD_DIR/red_cap" "[cap]" "-DPEER_LIST_CAP_UNFIXED"
red_arm "$BUILD_DIR/red_port" "[port]" "-DPEER_LIST_CANON_ANY_PORT_RED"
red_arm "$BUILD_DIR/red_trim" "[trim]" "-DPEER_LIST_TRIM_UNPROTECTED_RED"

echo
echo "GATE PASSED: the shipped build holds the list at the limit, protects the canon only on its port, and no trim drops the pin or the canon; each red arm fails exactly its sections"
