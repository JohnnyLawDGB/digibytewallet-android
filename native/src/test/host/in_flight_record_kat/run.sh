#!/usr/bin/env bash
# Host KAT: TX-QUEUE D7, the in-flight record of a wallet above the checkpoint limit. See
# in_flight_record_kat_main.c for the scenarios.
#
# ==== RED-BEFORE-GREEN =======================================================
#   shipped                                  every scenario passes, under AddressSanitizer + UBSan with the
#                                            leak checker on, and a 32-bit build (ASan) too.
#   -DIN_FLIGHT_KAT_RED_REGISTER_AFTER       the fifth revision's order (the checkpoint alone, the send
#                                            registered after the build) MUST fail appended_held and pass
#                                            the others. An arm that fails nothing proves nothing.
#   -DWALLET_HOLDS_OWN_UNFIXED=1             the bridge's test of "placed" before review 9 (any record of the hash,
#                                            BRWalletTransactionForHash) MUST fail placed_answer and pass the others.
#   -DWALLET_SPEND_NOT_TAKEN_UNFIXED=1       registerSend before the PR 343 final review (a send of the wallet's
#                                            coin it did not take answered 2) MUST fail register_not_taken and
#                                            pass the others.
# The wallet is built the way restoreWalletFromBytes builds it: the bridge's reader
# (saved_transactions_deserialize.h) and the production constructor (BRWalletOpenWithKeys, BRWalletOpen.h).
set -uo pipefail   # NOT -e: the comparison arm's non-zero exit is captured

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
BRIDGE_DIR="$REPO_ROOT/native/src/main/jni/bridge"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0"
export UBSAN_OPTIONS="halt_on_error=1 print_stacktrace=1"
SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'

gate_fail() { echo "GATE FAILED: $*"; exit 1; }
[ -f "$BRIDGE_DIR/saved_transactions_deserialize.h" ] || gate_fail "the bridge's reader moved: this KAT would build the wallet some other way"
[ -f "$CORE_DIR/BRWalletOpen.h" ] || gate_fail "$CORE_DIR has no BRWalletOpen.h (core pin too old? set CORE_DIR)"
grep -q 'BRWalletOpenWithKeys' "$BRIDGE_DIR/jni_wallet.c" "$BRIDGE_DIR"/*.c 2>/dev/null ||
    gate_fail "the bridge no longer builds the wallet with BRWalletOpenWithKeys: re-anchor this KAT on what it uses"

SCENARIOS=(appended_held placed_later placed_answer register_not_taken)
RED_FAILS=(appended_held)              # -DIN_FLIGHT_KAT_RED_REGISTER_AFTER
UNFIXED_FAILS=(placed_answer)          # -DWALLET_HOLDS_OWN_UNFIXED=1
NOT_TAKEN_FAILS=(register_not_taken)   # -DWALLET_SPEND_NOT_TAKEN_UNFIXED=1

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob
SRCS=("$SCRIPT_DIR/in_flight_record_kat_main.c" "$CORE_DIR/BRWallet.c" "$CORE_DIR/BRCoinReservation.c"
      "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRMerkleBlock.c" "$CORE_DIR/BRCompactFilterChain.c" "$CORE_DIR/BRGCSFilter.c"
      "$CORE_DIR/BRWalletFilterElements.c" "$CORE_DIR/BRCFScanLedger.c" "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRDigiDollar.c"
      "$CORE_DIR/BRDigiAsset.c" "$CORE_DIR/BRKey.c" "$CORE_DIR/BRAddress.c" "$CORE_DIR/BRSet.c" "$CORE_DIR/BRBase58.c"
      "$CORE_DIR/BRBech32.c" "$CORE_DIR/BRCrypto.c" "$CORE_DIR/BRBIP32Sequence.c" "$CORE_DIR/BRBIP39Mnemonic.c"
      "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" "$CORE_DIR/crypto/odocrypt.c"
      "${SHA3_SRCS[@]}")
INC=(-I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" -I "$BRIDGE_DIR")

build() {   # $1 out, $2 = 64 | 32, rest: -D
    local out="$1" bits="$2" san; shift 2
    if [ "$bits" = 32 ]; then san="-m32 -fsanitize=address"; else san="-fsanitize=address,undefined -fno-sanitize-recover=undefined"; fi
    # shellcheck disable=SC2086
    clang -w -include stdint.h $san -O1 -fno-omit-frame-pointer -g "$@" "${INC[@]}" "${SRCS[@]}" -lm -lpthread -o "$out"
}

build "$BUILD_DIR/shipped" 64 > "$BUILD_DIR/b1.log" 2>&1 || { cat "$BUILD_DIR/b1.log"; gate_fail "the shipped arm did not build"; }
build "$BUILD_DIR/red" 64 -DIN_FLIGHT_KAT_RED_REGISTER_AFTER > "$BUILD_DIR/b2.log" 2>&1 || { cat "$BUILD_DIR/b2.log"; gate_fail "the comparison arm did not build"; }
build "$BUILD_DIR/unfixed" 64 -DWALLET_HOLDS_OWN_UNFIXED=1 > "$BUILD_DIR/b4.log" 2>&1 || { cat "$BUILD_DIR/b4.log"; gate_fail "the unfixed arm did not build"; }
build "$BUILD_DIR/nottaken" 64 -DWALLET_SPEND_NOT_TAKEN_UNFIXED=1 > "$BUILD_DIR/b5.log" 2>&1 || { cat "$BUILD_DIR/b5.log"; gate_fail "the not-taken arm did not build"; }
build "$BUILD_DIR/shipped32" 32 > "$BUILD_DIR/b3.log" 2>&1 || { cat "$BUILD_DIR/b3.log"; gate_fail "the 32-bit shipped arm did not build (gcc-multilib?)"; }

FAIL=0
run() {   # $1 bin, $2 scenario -> prints pass | fail | san
    local out rc
    out="$(timeout 120 "$1" "$2" 2>&1)"; rc=$?
    if grep -Eq "$SAN_RE" <<<"$out"; then echo san; grep -E "$SAN_RE" <<<"$out" | head -3 >&2; return; fi
    if [ $rc -eq 0 ] && grep -q "^RESULT $2 pass$" <<<"$out"; then echo pass; else echo fail; grep "FAIL:" <<<"$out" >&2; fi
}
for s in "${SCENARIOS[@]}"; do
    for arm in shipped shipped32; do
        r="$(run "$BUILD_DIR/$arm" "$s")"
        [ "$r" = pass ] && echo "  [$arm $s] pass" || { echo "  [$arm $s] GATE FAILURE: $r"; FAIL=1; }
    done
    for arm in red unfixed nottaken; do
        case "$arm" in
            red) fails=" ${RED_FAILS[*]} " ;;
            unfixed) fails=" ${UNFIXED_FAILS[*]} " ;;
            *) fails=" ${NOT_TAKEN_FAILS[*]} " ;;
        esac
        r="$(run "$BUILD_DIR/$arm" "$s" 2>/dev/null)"
        if [[ "$fails" == *" $s "* ]]; then
            [ "$r" = fail ] && echo "  [$arm $s] failed, as it must" || { echo "  [$arm $s] GATE FAILURE: expected fail, got $r"; FAIL=1; }
        else
            [ "$r" = pass ] && echo "  [$arm $s] passed, as it must" || { echo "  [$arm $s] GATE FAILURE: expected pass, got $r"; FAIL=1; }
        fi
    done
done

[ $FAIL -eq 0 ] && echo "ALL PASS: in_flight_record_kat" && exit 0
echo "FAIL: in_flight_record_kat"; exit 1
