#!/usr/bin/env bash
#
# asset_send_dgb_change_kat -- a DigiAsset send's DGB change pays the wallet's BIP84 internal chain, and its asset
# change (the LAST output, where DigiAsset puts every unit the instructions do not assign) still pays the source
# script, at the same sats, with every unit accounted for (BRAssetSend.h, THE TRANSACTION and check 8a). See the
# header of asset_send_dgb_change_kat_main.c for the cases.
#
#   GATES    the seam is read by VALUE in BRAssetSend.c, given a default of 0, and tested exactly once.
#   GREEN    every case passes under AddressSanitizer, UndefinedBehaviorSanitizer and (where it exists)
#            LeakSanitizer; no sanitizer report.
#   RED 2    BR_ASSET_SEND_OWN_CHANGE_FEE_UNFIXED=1, a fee coin's parent read by its data output alone: it must fail
#            exactly two_sends_in_a_row (the second send has no fee coin) and fee_parent_vectors.
#   RED 3    BR_ASSET_SEND_FEE_PARENT_ANY_OP_UNFIXED=1, any classified carrier (an issuance too) may vouch for a fee
#            coin: it must fail exactly fee_parent_vectors. (issuance_parent_never_pays_fee no longer fails here:
#            its parent is an issuance with rules, whose every output BRAssetTargetsOutput itself holds since
#            INT-2026-12-04-A, so the fact stays YES with this arm on; asset_rules_issuance_held_kat covers that.)
#   VECTORS  fee_parent_vectors.txt: the parent fact's answers, which the Kotlin (FeeCoinParentVectorsTest) answers too.
#   RED      BR_ASSET_SEND_DGB_CHANGE_UNFIXED=1, the layout before 2026-12-04 (the DGB change to the source): it must
#            fail exactly the cases with a DGB change and pass no_dgb_change, with no sanitizer report.
#
# CORE_DIR may be set to run against a core checkout other than the android submodule.
# MACRO CONVENTION: VALUE of -DBR_ASSET_SEND_DGB_CHANGE_UNFIXED (=0 shipped, =1 the comparison arm).
set -uo pipefail   # NOT -e: the comparison arm's non-zero exit is captured
# Here-strings and files, never pipes into an early-exit reader (harness_pipe_status_kat).

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
CORE_DIR="$(cd "$CORE_DIR" 2>/dev/null && pwd)" || { echo "GATE FAILURE: no core directory"; exit 1; }
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT
CC="${CC:-clang}"

gate_fail() { echo "GATE FAILURE: $*"; exit 1; }

# ---- the seam -------------------------------------------------------------------------------------------------
[ -f "$CORE_DIR/BRAssetSend.c" ] || gate_fail "$CORE_DIR has no BRAssetSend.c (core pin too old? set CORE_DIR)"
SRC="$(cat "$CORE_DIR/BRAssetSend.c")"
grep -Eq "^[[:space:]]*#[[:space:]]*ifndef[[:space:]]+BR_ASSET_SEND_DGB_CHANGE_UNFIXED" <<<"$SRC" ||
    gate_fail "BRAssetSend.c gives BR_ASSET_SEND_DGB_CHANGE_UNFIXED no default of 0"
if grep -Eq "^[[:space:]]*#[[:space:]]*(ifdef[[:space:]]+|if[[:space:]]+.*defined[[:space:]]*\(?[[:space:]]*)BR_ASSET_SEND_DGB_CHANGE_UNFIXED" <<<"$SRC"; then
    gate_fail "BRAssetSend.c selects the arm by the macro's PRESENCE"
fi
n="$(grep -Ec "^[[:space:]]*#[[:space:]]*if[[:space:]]+BR_ASSET_SEND_DGB_CHANGE_UNFIXED[[:space:]]*$" <<<"$SRC")"
[ "$n" -eq 1 ] || gate_fail "BRAssetSend.c tests BR_ASSET_SEND_DGB_CHANGE_UNFIXED by value $n times, want exactly 1"
n="$(cat "$CORE_DIR"/*.c "$CORE_DIR"/*.h | grep -c "BR_ASSET_SEND_DGB_CHANGE_UNFIXED")"
[ "$n" -ge 3 ] || gate_fail "the seam is named $n times in the core, want its default, its test and its documentation"

# ---- the build --------------------------------------------------------------------------------------------------
shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob
UNITS=("$CORE_DIR/BRWallet.c" "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRMerkleBlock.c" "$CORE_DIR/BRWalletFilterElements.c"
       "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRDigiDollar.c" "$CORE_DIR/BRDigiAsset.c" "$CORE_DIR/BRKey.c" "$CORE_DIR/BRAddress.c"
       "$CORE_DIR/BRSet.c" "$CORE_DIR/BRBase58.c" "$CORE_DIR/BRBech32.c" "$CORE_DIR/BRCrypto.c" "$CORE_DIR/BRBIP32Sequence.c"
       "$CORE_DIR/BRBIP39Mnemonic.c" "$CORE_DIR/BRCoinReservation.c"
       "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" "$CORE_DIR/crypto/odocrypt.c"
       "${SHA3_SRCS[@]}")
SAN=(-fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-omit-frame-pointer -g)
INC=(-I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include")
mkdir -p "$BUILD_DIR/lib"
LIBO=()
for src in "${UNITS[@]}"; do
    o="$BUILD_DIR/lib/${#LIBO[@]}_$(basename "$src" .c).o"   # numbered: crypto/ and crypto/sha3/ share basenames
    "$CC" -w -include stdint.h "${SAN[@]}" "${INC[@]}" -c "$src" -o "$o" || gate_fail "$src did not compile"
    LIBO+=("$o")
done
"$CC" -w -include stdint.h "${SAN[@]}" "${INC[@]}" -c "$SCRIPT_DIR/asset_send_dgb_change_kat_main.c" -o "$BUILD_DIR/main.o" ||
    gate_fail "asset_send_dgb_change_kat_main.c did not compile"

build() {   # $1 out, rest: extra flags for BRAssetSend.c
    local out="$1"; shift
    "$CC" -w -include stdint.h "${SAN[@]}" "${INC[@]}" "$@" -c "$CORE_DIR/BRAssetSend.c" -o "$out.core.o" || return 1
    "$CC" "${SAN[@]}" "$BUILD_DIR/main.o" "$out.core.o" "${LIBO[@]}" -lm -lpthread -o "$out"
}

SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 detect_stack_use_after_return=0"
export UBSAN_OPTIONS="halt_on_error=1 print_stacktrace=1"
FAIL=0

# LeakSanitizer where it exists (Linux CI); said so where it does not.
printf 'int main(void){return 0;}\n' > "$BUILD_DIR/probe.c"
leak_note="LeakSanitizer not available here"
if "$CC" -fsanitize=address "$BUILD_DIR/probe.c" -o "$BUILD_DIR/probe" 2>/dev/null &&
   ( ASAN_OPTIONS="detect_leaks=1" "$BUILD_DIR/probe" ) >/dev/null 2>&1; then
    export ASAN_OPTIONS="$ASAN_OPTIONS detect_leaks=1"
    leak_note="leak-clean"
else
    export ASAN_OPTIONS="$ASAN_OPTIONS detect_leaks=0"
fi

export FEE_PARENT_VECTORS="$SCRIPT_DIR/fee_parent_vectors.txt"
[ -f "$FEE_PARENT_VECTORS" ] || gate_fail "no fee_parent_vectors.txt"
build "$BUILD_DIR/green" || gate_fail "the green arm did not build"
KNOWN="$("$BUILD_DIR/green" list | sort)"

# ---- GREEN ------------------------------------------------------------------------------------------------------
OUT="$(timeout 600 "$BUILD_DIR/green" 2>&1)"; RC=$?
if [ "$RC" -eq 0 ] && ! grep -Eq "$SAN_RE" <<<"$OUT" && grep -q "^PASS: asset_send_dgb_change_kat" <<<"$OUT" \
   && ! grep -q "^CASE-FAIL" <<<"$OUT"; then
    echo "  [green] $(grep -c '^CASE-PASS' <<<"$OUT") cases: the DGB change on the BIP84 internal chain, the asset change unchanged, every unit accounted for"
else
    echo "GATE FAILURE: the green arm (rc=$RC)"; grep -E "FAIL|$SAN_RE" <<<"$OUT" | head -30; FAIL=1
fi

# ---- RED: one arm per seam, each failing exactly its cases --------------------------------------------------------
red() {   # $1 seam, $2 description, $3 the cases it must fail (space-separated)
    local seam="$1" what="$2" want
    want="$(tr ' ' '\n' <<<"$3" | sed '/^$/d' | sort)"
    grep -Eq "^[[:space:]]*#[[:space:]]*ifndef[[:space:]]+$seam" <<<"$SRC" || gate_fail "BRAssetSend.c gives $seam no default of 0"
    n="$(grep -Ec "^[[:space:]]*#[[:space:]]*if[[:space:]]+!?[[:space:]]*$seam[[:space:]]*$" <<<"$SRC")"
    [ "$n" -eq 1 ] || gate_fail "BRAssetSend.c tests $seam by value $n times, want exactly 1"
    if grep -Eq "^[[:space:]]*#[[:space:]]*(ifdef[[:space:]]+|if[[:space:]]+.*defined[[:space:]]*\(?[[:space:]]*)$seam" <<<"$SRC"; then
        gate_fail "BRAssetSend.c selects $seam by the macro's PRESENCE"
    fi
    for c in $want; do grep -qx "$c" <<<"$KNOWN" || { echo "GATE FAILURE: $seam lists $c, which the binary does not run"; FAIL=1; }; done
    build "$BUILD_DIR/red_$seam" "-D$seam=1" || gate_fail "the $seam arm did not build"
    OUT="$(timeout 600 "$BUILD_DIR/red_$seam" 2>&1)"; RC=$?
    FAILED="$(sed -n 's/^CASE-FAIL: //p' <<<"$OUT" | sort)"
    if grep -Eq "$SAN_RE" <<<"$OUT"; then
        echo "GATE FAILURE: the $seam arm faulted (a fault is not the failure it must show)"; grep -Em3 "$SAN_RE" <<<"$OUT"; FAIL=1
    elif [ "$RC" -ne 1 ] || [ "$FAILED" != "$want" ]; then
        echo "GATE FAILURE: the $seam arm (rc=$RC) failed [$(echo $FAILED)], required exactly [$(echo $want)]"; FAIL=1
    else
        echo "  [red $what] failed exactly: $(echo $FAILED)"
        grep -m1 "FAIL \[" <<<"$OUT" | sed 's/^ */      /'
    fi
}

red BR_ASSET_SEND_DGB_CHANGE_UNFIXED "DGB change to the source" \
    "$(grep -vxE 'no_dgb_change|issuance_parent_never_pays_fee|fee_parent_vectors' <<<"$KNOWN" | tr '\n' ' ')"
red BR_ASSET_SEND_OWN_CHANGE_FEE_UNFIXED "fee coin by data output alone" "two_sends_in_a_row fee_parent_vectors"
red BR_ASSET_SEND_FEE_PARENT_ANY_OP_UNFIXED "any carrier vouches for a fee coin" "fee_parent_vectors"

if [ "$FAIL" -eq 0 ]; then
    echo "PASS: asset_send_dgb_change_kat (green; each red arm red on exactly its cases; ASan+UBSan; leaks: $leak_note)"
    exit 0
fi
echo "FAIL: asset_send_dgb_change_kat"
exit 1
