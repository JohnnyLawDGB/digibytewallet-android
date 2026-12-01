#!/usr/bin/env bash
# Host KAT runner for the wallet's account trees: m/44'/20'/0' (P2PKH) and m/49'/20'/0'
# (P2SH-P2WPKH) as optional derived chains of the core wallet. See account_trees_kat_main.c for
# what each case shows and where the address vectors come from.
#
# Sections:
#   [1] the seams: each ACCOUNT_*_UNFIXED macro is tested exactly once in the core's sources, or
#       its -D would be inert (and -w would hide it);
#   [2] the model: account_model.py (standard library only) prints the first receive and change
#       address of each account, and each line must be a literal of account_trees_kat_main.c;
#       the vectors file must be what make_bip_utils_vectors.py's header says it is;
#   [3] SHIPPED ARM: every case passes, ALL PASS, exit 0, no sanitizer report;
#   [4] COMPARISON ARMS: one build per seam. Every RED case of the arm MUST fail and every other
#       case MUST pass, so a failure is the defect under test and not a broken build.
#       ACCOUNT_COLLECT_TEN_SLOTS_UNFIXED is different: its defect is a write past two stack
#       arrays, so the arm is the sanitizer's report on the collector case, and its guard is the
#       plain-wallet case run on its own.
#
# Every arm builds with AddressSanitizer (and LeakSanitizer where the platform has it).
# CORE_DIR may be set to run this against another core checkout.
#
# Exit code 0 = gate held, 1 = it did not.
set -uo pipefail   # not -e: the comparison arms' nonzero exits are captured
# Under pipefail nothing here pipes into a reader that can exit early: here-strings and files only.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
VECTORS="$SCRIPT_DIR/bip_utils_vectors.txt"
INDEPENDENT="$CORE_DIR/vectors/recovery-derivation/independent.txt"
MAIN_C="$SCRIPT_DIR/account_trees_kat_main.c"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

CC="${CC:-clang}"
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0"
SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'

ARMS=(KEYS_DIGIBYTE_ROOT P2SH_MAINNET_ONLY SIGN_KEYS_MISSING CHAINS_NOT_IN_ALLADDRS
      KEYS_NO_ADDRGEN_BUMP WINDOW_NOT_EXTENDED OFF_INSTALLS_CHAINS RECEIVE_UNCLAMPED)
SAN_ARM=COLLECT_TEN_SLOTS

# The cases each arm must turn red. Every case not listed for an arm is a guard in that arm.
red_cases_for() {
    case "$1" in
        # the wrong root: every address differs from all three sources
        KEYS_DIGIBYTE_ROOT)     echo "addresses_match_independent_vectors addresses_match_python_model testnet_addresses_match_independent_vectors" ;;
        # version 63 on testnet: the chain address is not the one an output is read as
        P2SH_MAINNET_ONLY)      echo "testnet_addresses_match_independent_vectors testnet_p2sh_form_matches_output_address" ;;
        # credited and selected, but the wallet's signer has no key for it
        SIGN_KEYS_MISSING)      echo "coin_on_44_credited_selected_signed_verified coin_on_49_credited_selected_signed_verified coin_on_44_change_chain_signed_verified coin_on_49_change_chain_signed_verified mixed_tree_transaction_signs_in_one_call" ;;
        # the account chains drop out of the address set the first time an account array moves.
        # payment_60_past_window_is_seen is red here too: reaching 60 past the window moves the array.
        # So is pinned_account_address_listed_once: its last step pins another wallet's address, the
        # resolve grows every chain looking for it, and the account addresses pinned before it then
        # read as not derived.
        CHAINS_NOT_IN_ALLADDRS) echo "chain_grown_past_first_allocation_still_credited saved_account_txs_credited_at_open payment_60_past_window_is_seen pinned_account_address_listed_once" ;;
        KEYS_NO_ADDRGEN_BUMP)   echo "append_bumps_addr_gen" ;;
        WINDOW_NOT_EXTENDED)    echo "payment_60_past_window_is_seen" ;;
        OFF_INSTALLS_CHAINS)    echo "accounts_off_equals_open_with_keys" ;;
        # Receive asked for script type 3 or 4 hands out a D... or S... account address
        RECEIVE_UNCLAMPED)      echo "receive_is_never_an_account_address" ;;
    esac
}

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

UNITS=(
    "$CORE_DIR/BRWallet.c"
    "$CORE_DIR/BRWalletFilterElements.c"
    "$CORE_DIR/BRTransaction.c"
    "$CORE_DIR/BRDigiDollar.c"
    "$CORE_DIR/BRKey.c"
    "$CORE_DIR/BRNetwork.c"
    "$CORE_DIR/BRBIP32Sequence.c"
    "$CORE_DIR/BRBIP39Mnemonic.c"
    "$CORE_DIR/BRAddress.c"
    "$CORE_DIR/BRSet.c"
    "$CORE_DIR/BRDigiAsset.c"
    "$CORE_DIR/BRCrypto.c"
    "$CORE_DIR/BRBase58.c"
    "$CORE_DIR/BRBech32.c"
    "$CORE_DIR/crypto/groestl.c"
    "$CORE_DIR/crypto/skein.c"
    "$CORE_DIR/crypto/qubit.c"
    "$CORE_DIR/crypto/odocrypt.c"
    "${SHA3_SRCS[@]}"
)

build() {   # $1 = output, rest = extra flags
    local out="$1"; shift
    "$CC" -w -include stdint.h -g -fsanitize=address -fno-omit-frame-pointer "$@" \
        -I "$CORE_DIR" \
        -I "$CORE_DIR/secp256k1/include" \
        "$MAIN_C" \
        "${UNITS[@]}" \
        -lpthread -lm \
        -o "$out"
}

FAIL=0

# ---- [1] the seams -------------------------------------------------------------------------------
if [ ! -f "$INDEPENDENT" ]; then
    echo "GATE FAILURE: $INDEPENDENT is missing."; exit 1
fi
CORE_SRCS=("$CORE_DIR"/*.c "$CORE_DIR"/*.h)
for arm in "${ARMS[@]}" "$SAN_ARM"; do
    n="$(cat "${CORE_SRCS[@]}" | grep -c "^#if.*ACCOUNT_${arm}_UNFIXED")"
    if [ "$n" -ne 1 ]; then
        echo "GATE FAILURE: ACCOUNT_${arm}_UNFIXED is tested $n times in the core's sources, exactly 1 expected; -D would be inert or ambiguous."
        exit 1
    fi
done
echo "[1] every seam is tested exactly once in the core"

# ---- [2] the model and the vectors ---------------------------------------------------------------
if ! MODEL_OUT="$(python3 -I "$SCRIPT_DIR/account_model.py" 2>&1)"; then
    echo "GATE FAILURE: account_model.py failed: $MODEL_OUT"; exit 1
fi
nmodel=0
while read -r tag purpose chain index addr; do
    [ "$tag" = MODEL ] || continue
    nmodel=$((nmodel + 1))
    if ! grep -qF "{ $purpose, $chain, \"$addr\" }," "$MAIN_C"; then
        echo "  [model] GATE FAILURE: the model's m/$purpose'/20'/0'/$chain/$index = $addr is not the KAT's literal"; FAIL=1
    fi
    # and the bip_utils file agrees with the model on the same address
    if ! grep -qx "acct 0 $purpose main $chain $index $addr" "$VECTORS"; then
        echo "  [model] GATE FAILURE: bip_utils_vectors.txt disagrees with the model on m/$purpose'/20'/0'/$chain/$index"; FAIL=1
    fi
done <<<"$MODEL_OUT"
if [ "$nmodel" -ne 4 ]; then
    echo "  [model] GATE FAILURE: account_model.py printed $nmodel addresses, 4 expected"; FAIL=1
fi
nvec="$(grep -c '^acct ' "$VECTORS")"
if [ "$nvec" -ne 800 ]; then
    echo "  [vectors] GATE FAILURE: bip_utils_vectors.txt has $nvec lines, 800 expected (4 seeds x 160 mainnet + 160 testnet)"; FAIL=1
fi
[ $FAIL -eq 0 ] && echo "[2] account_model.py reproduces the KAT's 4 literals; bip_utils_vectors.txt agrees and has $nvec lines"

# ---- builds --------------------------------------------------------------------------------------
if ! build "$BUILD_DIR/green"; then
    echo "GATE FAILURE: the shipped arm did not compile."; exit 1
fi
for arm in "${ARMS[@]}" "$SAN_ARM"; do
    if ! build "$BUILD_DIR/red_$arm" "-DACCOUNT_${arm}_UNFIXED"; then
        echo "GATE FAILURE: the comparison arm $arm did not compile (a build error is not evidence)."; exit 1
    fi
done

ALL_CASES=()
while IFS= read -r c; do ALL_CASES+=("$c"); done < <("$BUILD_DIR/green" --list)
if [ "${#ALL_CASES[@]}" -lt 20 ]; then
    echo "GATE FAILURE: the binary lists ${#ALL_CASES[@]} cases."; exit 1
fi

# ---- [3] shipped arm -----------------------------------------------------------------------------
echo "[3] SHIPPED ARM: every case MUST pass, ALL PASS, exit 0, no sanitizer report"
out="$("$BUILD_DIR/green" "$VECTORS" "$INDEPENDENT" 2>&1)"; rc=$?
if <<<"$out" grep -Eq "$SAN_RE"; then
    echo "  [green] GATE FAILURE: sanitizer report (rc=$rc)"
    <<<"$out" grep -E "$SAN_RE" | head -3 | sed 's/^/      /'; FAIL=1
fi
if [ $rc -ne 0 ] || ! <<<"$out" grep -q "^ALL PASS$"; then
    echo "  [green] GATE FAILURE: did not pass (rc=$rc)"
    <<<"$out" grep "^FAIL:" | sed 's/^/      /'; FAIL=1
fi
for c in "${ALL_CASES[@]}"; do
    if <<<"$out" grep -q "^RESULT $c pass$"; then echo "  [green $c] passed"
    else echo "  [green $c] GATE FAILURE: not passed"; FAIL=1; fi
done

# ---- [4] comparison arms -------------------------------------------------------------------------
for arm in "${ARMS[@]}"; do
    echo "[4] COMPARISON ARM (-DACCOUNT_${arm}_UNFIXED): its cases MUST fail, every other case pass"
    RED=" $(red_cases_for "$arm") "
    out="$("$BUILD_DIR/red_$arm" "$VECTORS" "$INDEPENDENT" 2>&1)"; rc=$?
    if <<<"$out" grep -Eq "$SAN_RE"; then
        echo "  [$arm] GATE FAILURE: sanitizer report (rc=$rc)"
        <<<"$out" grep -E "$SAN_RE" | head -3 | sed 's/^/      /'; FAIL=1
    fi
    if [ $rc -eq 0 ]; then
        echo "  [$arm] GATE FAILURE: the comparison arm exited 0; it proves nothing"; FAIL=1
    fi
    nguard=0; nred=0
    for c in "${ALL_CASES[@]}"; do
        if [[ "$RED" == *" $c "* ]]; then
            if <<<"$out" grep -q "^RESULT $c fail$"; then
                echo "  [$arm $c] failed, as it must: $(<<<"$out" grep "^FAIL: $c" | head -1 | cut -c1-220)"
                nred=$((nred + 1))
            else
                echo "  [$arm $c] GATE FAILURE: did not fail in the comparison arm"; FAIL=1
            fi
        else
            if <<<"$out" grep -q "^RESULT $c pass$"; then nguard=$((nguard + 1))
            else
                echo "  [$arm $c] GATE FAILURE: a case this arm does not touch did not pass"
                <<<"$out" grep "^FAIL: $c" | sed 's/^/      /'; FAIL=1
            fi
        fi
    done
    nexpected=0; for c in $RED; do nexpected=$((nexpected + 1)); done
    if [ "$nred" -ne "$nexpected" ]; then
        echo "  [$arm] GATE FAILURE: $nred of the arm's $nexpected RED cases failed (a listed case the binary does not have?)"; FAIL=1
    fi
    echo "  [$arm] $nguard other cases held"
done

echo "[4] COMPARISON ARM (-DACCOUNT_${SAN_ARM}_UNFIXED): the sanitizer MUST report the collector; the plain wallet passes"
out="$("$BUILD_DIR/red_$SAN_ARM" "$VECTORS" "$INDEPENDENT" --case collector_lists_fourteen_chains 2>&1)"; rc=$?
if [ $rc -ne 0 ] && <<<"$out" grep -q "ERROR: AddressSanitizer: stack-buffer-overflow"; then
    echo "  [$SAN_ARM collector_lists_fourteen_chains] reported, as it must: $(<<<"$out" grep "ERROR: AddressSanitizer" | head -1 | cut -c1-90)"
else
    echo "  [$SAN_ARM collector_lists_fourteen_chains] GATE FAILURE: no stack-buffer-overflow report with ten slots (rc=$rc)"; FAIL=1
fi
out="$("$BUILD_DIR/red_$SAN_ARM" "$VECTORS" "$INDEPENDENT" --case accounts_off_lists_no_account_chain 2>&1)"; rc=$?
if [ $rc -eq 0 ] && <<<"$out" grep -q "^RESULT accounts_off_lists_no_account_chain pass$" && ! <<<"$out" grep -Eq "$SAN_RE"; then
    echo "  [$SAN_ARM accounts_off_lists_no_account_chain] GUARD held: a wallet with no account tree lists ten chains"
else
    echo "  [$SAN_ARM accounts_off_lists_no_account_chain] GATE FAILURE: the plain wallet did not pass with ten slots (rc=$rc)"; FAIL=1
fi
# and the same collector case passes, with no report, in the shipped build run on its own
out="$("$BUILD_DIR/green" "$VECTORS" "$INDEPENDENT" --case collector_lists_fourteen_chains 2>&1)"; rc=$?
if [ $rc -ne 0 ] || <<<"$out" grep -Eq "$SAN_RE"; then
    echo "  [green collector_lists_fourteen_chains] GATE FAILURE: the shipped build reports or fails on its own (rc=$rc)"; FAIL=1
fi

if [ $FAIL -eq 0 ]; then
    echo "account_trees_kat: GATE HELD (${#ALL_CASES[@]} cases green; ${#ARMS[@]} comparison arms red on their cases; the ten-slot arm reported)"
fi
exit $FAIL
