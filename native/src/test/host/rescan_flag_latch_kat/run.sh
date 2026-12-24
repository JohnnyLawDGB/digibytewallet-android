#!/usr/bin/env bash
# Host KAT: the bridge's "rescanning" flag is on only while a rescan is fetching (see the header of
# rescan_flag_latch_kat_main.c). Compiles the REAL jni_peer.c and core, under ASan, 64- and 32-bit.
#
# ==== RED-BEFORE-GREEN =======================================================
# The other arms are built from a copy of jni_peer.c with one thing changed (each change must apply exactly
# once, or the gate fails), so the shipped source carries no test switch:
#   latch-first   the first-sync rescan never clears the flag (the code before the fix)
#                    RED: first-nothing-to-fetch, first-not-connected
#   latch-user    the user's rescan never clears the flag (the code before the fix)
#                    RED: user-cancels-the-rescan, user-connects-meanwhile
#   always-clear  a rescan is always said to have started nothing: the gate would open while headers are fetched
#                    RED: first-fetches, user-fetches
#   user-blind    the user's rescan clears without asking whether the manager was connected
#                    RED: user-not-connected
#   user-one-look the user's rescan asks for the connection only before the rescan
#                    RED: user-connects-meanwhile
# Every arm must be GREEN on every other scenario. A red counts only as failed checks (exit 1), never a crash,
# a sanitizer report, a broken fixture (exit 2) or a timeout.
#
# Compiler: clang, NOT gcc, and `-include stdint.h` -- same crypto/odocrypt.h reasons as bip340_kat.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
BRIDGE_DIR="$REPO_ROOT/native/src/main/jni/bridge"
JNI_STUB="$SCRIPT_DIR/../callback_handler_swap_kat/host_jni"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

gate_fail() { echo "GATE FAILED: $*"; exit 1; }
[ -f "$JNI_STUB/jni.h" ] || gate_fail "$JNI_STUB/jni.h not found (callback_handler_swap_kat moved?)"

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

ARMS="shipped latch-first latch-user always-clear user-blind user-one-look"
for arm in $ARMS; do mkdir "$BUILD_DIR/$arm"; done
cp "$BRIDGE_DIR/jni_peer.c" "$BUILD_DIR/shipped/jni_peer.c"

mutate() {   # $1 arm, $2 perl substitution: must apply exactly once
    SUBST="$2" perl -0777 -ne '
        my $n = eval $ENV{SUBST}; die $@ if $@;
        print STDERR "applied ", ($n || 0), " time(s)\n"; print; exit(($n || 0) == 1 ? 0 : 1)
    ' "$BRIDGE_DIR/jni_peer.c" > "$BUILD_DIR/$1/jni_peer.c" || gate_fail "the $1 change does not apply exactly once to jni_peer.c"
}
mutate latch-first  's/if \(!_rescanAndNoteTip\(g_peerManager\)\) \{/if (!_rescanAndNoteTip(g_peerManager) && 0) {/g'
mutate latch-user   's/if \(!_rescanAndNoteTip\(g_peerManager\) && \(connected \|\| _managerConnected\(g_peerManager\)\)\) g_isRescanning = 0;/_rescanAndNoteTip(g_peerManager);/g'
mutate always-clear 's/    return started;\n/    return 0;\n/g'
mutate user-blind   's/ && \(connected \|\| _managerConnected\(g_peerManager\)\)\)/)/g'
mutate user-one-look 's/\(connected \|\| _managerConnected\(g_peerManager\)\)/connected/g'

FLAGS=(-w -include stdint.h -fsanitize=address -fno-omit-frame-pointer -g
    -I "$JNI_STUB" -I "$BRIDGE_DIR" -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include")
# What no arm changes is compiled once per width. (BRPeer.c, BRPeerManager.c and jni_peer.c are in the main.)
SHARED=("$BRIDGE_DIR"/{jni_wallet,jni_transaction_persist,coin_reservation}.c
    "$CORE_DIR"/BR{Wallet,Transaction,MerkleBlock,CompactFilterChain,GCSFilter,WalletFilterElements,CFScanLedger}.c
    "$CORE_DIR"/BR{Network,DigiDollar,DigiAsset,Key,Address,Set,Base58,Bech32,Crypto,BIP32Sequence,BIP39Mnemonic}.c
    "$CORE_DIR"/crypto/{groestl,skein,qubit,odocrypt}.c)

build_shared() {   # $1 bits. crypto/sha3 repeats file names of crypto/, so it has its own directory.
    local d="$BUILD_DIR/obj$1"
    mkdir -p "$d/sha3" && (cd "$d" && clang "-m$1" "${FLAGS[@]}" -c "${SHARED[@]}") &&
        (cd "$d/sha3" && clang "-m$1" "${FLAGS[@]}" -c "${SHA3_SRCS[@]}")
}
build() {   # $1 arm, $2 bits
    # The arm's directory comes first: the main's #include "jni_peer.c" takes that copy.
    clang "-m$2" -I "$BUILD_DIR/$1" "${FLAGS[@]}" "$SCRIPT_DIR/rescan_flag_latch_kat_main.c" "$BUILD_DIR/obj$2"/*.o "$BUILD_DIR/obj$2"/sha3/*.o \
        -lm -lpthread -o "$BUILD_DIR/$1/kat$2"
}

SCENARIOS="first-nothing-to-fetch first-not-connected first-fetches user-cancels-the-rescan user-fetches user-not-connected user-connects-meanwhile user-alone"
reds() {   # the scenarios this arm must fail
    case "$1" in
        latch-first)  echo "first-nothing-to-fetch first-not-connected" ;;
        latch-user)   echo "user-cancels-the-rescan user-connects-meanwhile" ;;
        always-clear) echo "first-fetches user-fetches" ;;
        user-blind)   echo "user-not-connected" ;;
        user-one-look) echo "user-connects-meanwhile" ;;
    esac
}

fails=0
for bits in 64 32; do
    build_shared "$bits" || gate_fail "the ${bits}-bit bridge and core did not build (gcc-multilib for 32-bit?)"
    for arm in $ARMS; do
        build "$arm" "$bits" || gate_fail "the ${bits}-bit $arm arm did not build"
        want_red=" $(reds "$arm") "
        for s in $SCENARIOS; do
            out="$BUILD_DIR/$arm/$s.$bits.txt"
            # The fixture is not torn down (one scenario per process), so leaks are not judged.
            ASAN_OPTIONS=detect_leaks=0:abort_on_error=0 timeout 60 "$BUILD_DIR/$arm/kat$bits" "$s" > "$out" 2>&1
            rc=$?
            verdict=BAD
            if ! grep -q "Sanitizer\|FIXTURE" "$out"; then
                if [ "$rc" -eq 0 ] && grep -q "^ALL PASS$" "$out" && ! grep -q "FAIL:" "$out"; then verdict=GREEN; fi
                if [ "$rc" -eq 1 ] && grep -q "FAIL:" "$out" && grep -q "FAILED$" "$out"; then verdict=RED; fi
            fi
            want=GREEN; [[ "$want_red" == *" $s "* ]] && want=RED
            if [ "$verdict" = "$want" ]; then echo "  [$bits] $arm $s: $verdict"
            else echo "  [$bits] $arm $s: $verdict, expected $want (exit $rc)"; sed 's/^/      | /' "$out"; fails=$((fails + 1)); fi
        done
    done
done

if [ "$fails" -ne 0 ]; then echo "rescan_flag_latch_kat: $fails failure(s)"; exit 1; fi
echo "ALL PASS: rescan_flag_latch_kat"
