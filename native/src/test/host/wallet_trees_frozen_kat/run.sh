#!/usr/bin/env bash
# Host KAT runner for wallet_trees_frozen_kat: the answers of today's three-tree wallet, frozen in
# golden.txt (addresses in order, compact-filter elements, coin selection, signed bytes). See
# wallet_trees_frozen_kat_main.c for what is frozen, why, and what was found about determinism.
#
# golden.txt was generated at core c8befcb, before any change that adds key trees. This runner
# never writes it. To see what a build produces:  <binary> --generate
#
# Arms:
#   SHIPPED       built with AddressSanitizer and built again without it. Each binary is run twice.
#                 All four documents must be byte-identical, every case must pass against
#                 golden.txt, and there must be no sanitizer report.
#   COMPARISON    five builds, each with one deliberate change to the HARNESS (-DFROZEN_SABOTAGE_*;
#                 they show the comparison is live, not that a core defect is caught). In each, the
#                 cases named for it MUST fail against the same golden.txt and every other case
#                 must still pass, so a failure is that change and not a broken build.
#
#   ACCOUNTS ZERO (only on a core that has BRWalletOpenWithAccounts): the same wallets opened
#                 through BRWalletOpenWithAccounts with no account bit and both account keys
#                 passed (-DFROZEN_OPEN_THROUGH_ACCOUNTS_ZERO). Every case must pass against the
#                 same golden.txt. With the core's -DACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED added,
#                 the address-list and filter cases MUST fail: the golden file sees a wallet
#                 that installs account chains nobody asked for.
#
# CORE_DIR may be set to run this against another core checkout.
#
# Exit code 0 = gate held, 1 = it did not.
set -uo pipefail   # not -e: the comparison arms' nonzero exits are captured

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
GOLDEN="$SCRIPT_DIR/golden.txt"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

CC="${CC:-clang}"
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0"
SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'

SEEDS=(s0 s1 s2 s3)
KINDS=(addr_list.empty filter_elements.empty addr_list.loaded filter_elements.loaded signed_bytes selection
       live.steps live.addr_list live.filter_elements live.signed_bytes live.selection live.pregen)
ALL_CASES=(document_built signatures_repeat_in_process no_line_outside_a_section)
for s in "${SEEDS[@]}"; do for k in "${KINDS[@]}"; do ALL_CASES+=("$s.$k"); done; done

# The cases each comparison arm must turn red: "<kind> <kind> ..." per seed, plus whole-document cases.
red_cases_for() {   # $1 = arm; prints one case per line
    local kinds extra="" s k
    case "$1" in
        ADDR_ORDER)   kinds="addr_list.empty addr_list.loaded live.addr_list live.pregen" ;;
        EXTRA_CHAIN)  kinds="addr_list.empty addr_list.loaded filter_elements.empty filter_elements.loaded live.addr_list live.filter_elements live.pregen"
                      extra="no_line_outside_a_section" ;;
        SIGNED_BYTES) kinds="signed_bytes live.signed_bytes" ;;
        SELECTION)    kinds="selection live.selection" ;;
        LIVE_PROBE)   kinds="live.steps" ;;
        # the core-side arm: account chains nobody asked for. More addresses and elements, and the
        # live script's payments to the two account addresses are kept, so its steps and coins differ.
        OFF_INSTALLS) kinds="addr_list.empty addr_list.loaded filter_elements.empty filter_elements.loaded live.steps live.addr_list live.filter_elements live.selection live.pregen"
                      extra="no_line_outside_a_section" ;;
    esac
    for s in "${SEEDS[@]}"; do for k in $kinds; do echo "$s.$k"; done; done
    [ -n "$extra" ] && echo "$extra"
    return 0
}

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob

UNITS=(
    "$CORE_DIR/BRWallet.c"
    "$CORE_DIR/BRWalletFilterElements.c"
    "$CORE_DIR/BRMerkleBlock.c"
    "$CORE_DIR/BRCompactFilterChain.c"
    "$CORE_DIR/BRGCSFilter.c"
    "$CORE_DIR/BRCFScanLedger.c"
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
    # SCHNORR_AUX_RAND_UNFIXED: the shipped Schnorr signer mixes fresh aux_rand into every P2TR
    # signature, so P2TR signed bytes no longer repeat. This harness signs with zero aux so its P2TR
    # golden lines still freeze everything else in those transactions (selection, sighash, witness
    # layout). bip340_kat, bip341_sign_kat and bip341_signtx_kat hold the shipped signer.
    "$CC" -w -include stdint.h -g -fno-omit-frame-pointer -DSCHNORR_AUX_RAND_UNFIXED "$@" \
        -I "$CORE_DIR" \
        -I "$CORE_DIR/secp256k1/include" \
        "$SCRIPT_DIR/wallet_trees_frozen_kat_main.c" \
        "${UNITS[@]}" \
        -lpthread -lm \
        -o "$out"
}

if [ ! -s "$GOLDEN" ]; then
    echo "GATE FAILURE: $GOLDEN is missing or empty."
    exit 1
fi
# The sabotage macros must exist in the source, or -D would be inert and the arm would prove nothing.
for arm in ADDR_ORDER EXTRA_CHAIN SIGNED_BYTES SELECTION LIVE_PROBE; do
    if [ "$(grep -c "^#ifdef FROZEN_SABOTAGE_$arm\$" "$SCRIPT_DIR/wallet_trees_frozen_kat_main.c")" -ne 1 ]; then
        echo "GATE FAILURE: wallet_trees_frozen_kat_main.c does not test FROZEN_SABOTAGE_$arm exactly once."
        exit 1
    fi
done

FAIL=0

if ! build "$BUILD_DIR/green_asan" -fsanitize=address; then
    echo "GATE FAILURE: the shipped arm (sanitizer) did not compile."; exit 1
fi
if ! build "$BUILD_DIR/green_plain"; then
    echo "GATE FAILURE: the shipped arm (no sanitizer) did not compile."; exit 1
fi

echo "--- SHIPPED ARM: four runs give one document; every case passes against golden.txt ---"
for b in green_asan green_plain; do
    for run in 1 2; do
        if ! "$BUILD_DIR/$b" --generate > "$BUILD_DIR/$b.$run.doc" 2> "$BUILD_DIR/$b.$run.err"; then
            echo "  [$b run $run] GATE FAILURE: --generate failed: $(head -3 "$BUILD_DIR/$b.$run.err")"; FAIL=1
        fi
        if grep -Eq "$SAN_RE" "$BUILD_DIR/$b.$run.err"; then
            echo "  [$b run $run] GATE FAILURE: sanitizer report"; FAIL=1
        fi
    done
done
for d in green_asan.2 green_plain.1 green_plain.2; do
    if cmp -s "$BUILD_DIR/green_asan.1.doc" "$BUILD_DIR/$d.doc"; then
        echo "  [repeat $d] identical to the first run"
    else
        echo "  [repeat $d] GATE FAILURE: the document differs from the first run (not deterministic)"; FAIL=1
    fi
done
# The generated document IS the golden file, byte for byte (comment header included).
if cmp -s "$BUILD_DIR/green_asan.1.doc" "$GOLDEN"; then
    echo "  [bytes] --generate reproduces golden.txt byte for byte"
else
    echo "  [bytes] GATE FAILURE: --generate does not reproduce golden.txt"
    diff "$GOLDEN" "$BUILD_DIR/green_asan.1.doc" | head -6 | sed 's/^/      /'; FAIL=1
fi

for b in green_asan green_plain; do
    out="$("$BUILD_DIR/$b" "$GOLDEN" 2>&1)"; rc=$?
    if <<<"$out" grep -Eq "$SAN_RE"; then
        echo "  [$b] GATE FAILURE: sanitizer report (rc=$rc)"
        <<<"$out" grep -E "$SAN_RE" | head -3 | sed 's/^/      /'; FAIL=1
    fi
    if [ $rc -ne 0 ] || ! <<<"$out" grep -q "^ALL PASS$"; then
        echo "  [$b] GATE FAILURE: did not pass (rc=$rc)"
        <<<"$out" grep "^FAIL:" | head -8 | sed 's/^/      /'; FAIL=1
    fi
    npass=0
    for c in "${ALL_CASES[@]}"; do
        if <<<"$out" grep -q "^RESULT $c pass$"; then npass=$((npass + 1))
        else echo "  [$b $c] GATE FAILURE: not passed"; FAIL=1; fi
    done
    echo "  [$b] $npass of ${#ALL_CASES[@]} cases passed"
done

for arm in ADDR_ORDER EXTRA_CHAIN SIGNED_BYTES SELECTION LIVE_PROBE; do
    echo "--- COMPARISON ARM (-DFROZEN_SABOTAGE_$arm): its cases MUST fail, every other case pass ---"
    if ! build "$BUILD_DIR/red_$arm" -fsanitize=address "-DFROZEN_SABOTAGE_$arm"; then
        echo "GATE FAILURE: the comparison arm $arm did not compile (a build error is not evidence)."
        exit 1
    fi
    out="$("$BUILD_DIR/red_$arm" "$GOLDEN" 2>&1)"; rc=$?
    if <<<"$out" grep -Eq "$SAN_RE"; then
        echo "  [$arm] GATE FAILURE: sanitizer report (rc=$rc)"; FAIL=1
    fi
    if [ $rc -eq 0 ]; then
        echo "  [$arm] GATE FAILURE: the comparison arm exited 0; it proves nothing"; FAIL=1
    fi
    RED="$(red_cases_for "$arm")"
    nred=0; nguard=0
    for c in "${ALL_CASES[@]}"; do
        if <<<"$RED" grep -qx "$c"; then
            if <<<"$out" grep -q "^RESULT $c fail$"; then nred=$((nred + 1))
            else echo "  [$arm $c] GATE FAILURE: did not fail in the comparison arm"; FAIL=1; fi
        else
            if <<<"$out" grep -q "^RESULT $c pass$"; then nguard=$((nguard + 1))
            else
                echo "  [$arm $c] GATE FAILURE: a case this arm does not touch did not pass"
                <<<"$out" grep "^FAIL: $c" | sed 's/^/      /'; FAIL=1
            fi
        fi
    done
    echo "  [$arm] $nred cases failed as they must ($(<<<"$out" grep "^FAIL:" | head -1 | cut -c1-150)); $nguard others held"
done

# ---- the account-tree entry point with no account bit ---------------------------------------------
ACCOUNTS_NOTE="no BRWalletOpenWithAccounts in this core: the accounts-zero arms were skipped"
if grep -q "BRWalletOpenWithAccounts" "$CORE_DIR/BRWalletOpen.h"; then
    if [ "$(grep -c '^#ifdef ACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED$' "$CORE_DIR/BRWalletOpen.h")" -ne 1 ]; then
        echo "GATE FAILURE: BRWalletOpen.h does not test ACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED exactly once; -D would be inert."
        exit 1
    fi
    echo "--- ACCOUNTS ZERO (-DFROZEN_OPEN_THROUGH_ACCOUNTS_ZERO): BRWalletOpenWithAccounts with no bit gives golden.txt ---"
    if ! build "$BUILD_DIR/zero" -fsanitize=address -DFROZEN_OPEN_THROUGH_ACCOUNTS_ZERO; then
        echo "GATE FAILURE: the accounts-zero arm did not compile."; exit 1
    fi
    if ! build "$BUILD_DIR/zero_red" -fsanitize=address -DFROZEN_OPEN_THROUGH_ACCOUNTS_ZERO -DACCOUNT_OFF_INSTALLS_CHAINS_UNFIXED; then
        echo "GATE FAILURE: the accounts-zero comparison arm did not compile (a build error is not evidence)."; exit 1
    fi
    out="$("$BUILD_DIR/zero" "$GOLDEN" 2>&1)"; rc=$?
    if <<<"$out" grep -Eq "$SAN_RE"; then echo "  [zero] GATE FAILURE: sanitizer report (rc=$rc)"; FAIL=1; fi
    if [ $rc -ne 0 ] || ! <<<"$out" grep -q "^ALL PASS$"; then
        echo "  [zero] GATE FAILURE: did not pass (rc=$rc)"
        <<<"$out" grep "^FAIL:" | head -8 | sed 's/^/      /'; FAIL=1
    fi
    npass=0
    for c in "${ALL_CASES[@]}"; do
        if <<<"$out" grep -q "^RESULT $c pass$"; then npass=$((npass + 1))
        else echo "  [zero $c] GATE FAILURE: not passed"; FAIL=1; fi
    done
    echo "  [zero] $npass of ${#ALL_CASES[@]} cases passed"

    out="$("$BUILD_DIR/zero_red" "$GOLDEN" 2>&1)"; rc=$?
    if <<<"$out" grep -Eq "$SAN_RE"; then echo "  [zero OFF_INSTALLS_CHAINS] GATE FAILURE: sanitizer report (rc=$rc)"; FAIL=1; fi
    if [ $rc -eq 0 ]; then echo "  [zero OFF_INSTALLS_CHAINS] GATE FAILURE: the comparison arm exited 0; it proves nothing"; FAIL=1; fi
    RED="$(red_cases_for OFF_INSTALLS)"
    nred=0; nguard=0
    for c in "${ALL_CASES[@]}"; do
        if <<<"$RED" grep -qx "$c"; then
            if <<<"$out" grep -q "^RESULT $c fail$"; then nred=$((nred + 1))
            else echo "  [zero OFF_INSTALLS_CHAINS $c] GATE FAILURE: did not fail in the comparison arm"; FAIL=1; fi
        else
            if <<<"$out" grep -q "^RESULT $c pass$"; then nguard=$((nguard + 1))
            else
                echo "  [zero OFF_INSTALLS_CHAINS $c] GATE FAILURE: a case this arm does not touch did not pass"
                <<<"$out" grep "^FAIL: $c" | sed 's/^/      /'; FAIL=1
            fi
        fi
    done
    echo "  [zero OFF_INSTALLS_CHAINS] $nred cases failed as they must ($(<<<"$out" grep "^FAIL:" | head -1 | cut -c1-150)); $nguard others held"
    ACCOUNTS_NOTE="BRWalletOpenWithAccounts with no bit reproduced it too"
else
    echo "--- ACCOUNTS ZERO: skipped, $CORE_DIR/BRWalletOpen.h has no BRWalletOpenWithAccounts ---"
fi

if [ $FAIL -eq 0 ]; then
    echo "wallet_trees_frozen_kat: GATE HELD (golden.txt reproduced; each comparison arm seen; $ACCOUNTS_NOTE)"
fi
exit $FAIL
