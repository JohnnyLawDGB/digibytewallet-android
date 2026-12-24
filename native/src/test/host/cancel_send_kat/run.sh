#!/usr/bin/env bash
# Host KAT: "Cancel this send" (TX-QUEUE, core part 3). See cancel_send_kat_main.c for the scenarios.
#
# ==== RED-BEFORE-GREEN =======================================================
# One binary per arm; every scenario runs on every arm, one process per scenario.
#   shipped   (no -D)   every scenario passes, under AddressSanitizer + UndefinedBehaviorSanitizer with the
#                       leak checker on. A sanitizer report is a failure whatever the exit code.
#   each comparison arm must FAIL exactly the scenarios listed for it in expect() below and PASS every other
#                       one. An arm that fails nothing proves nothing; an arm that fails a scenario it is not
#                       listed for means the scenario does not test what it says.
# The seams live in the core: BRWallet.c (the list is above _BRCancelWork), BRPeerManager.c and
# BRServerTxImport.h. A -D that names nothing would build the shipped code, so each macro must be present there.
# A 32-bit shipped arm runs every scenario too (AddressSanitizer; no leak checker on i386).
#
# NO_PURGE (the swap under the wallet lock alone, with no purge) and DIRECT_REMOVE (the server import's old
# removal) are red by AddressSanitizer: a read of a freed wallet record when a peer asks for the transaction.
# Every run is bounded by `timeout`, because a sanitizer report can hang instead of exit.
#
# Every arm is built with -DCANCEL_SEND_KAT_HOOK and -DSERVER_TX_IMPORT_KAT_HOOK: the hooks a scenario uses
# to act where another thread could, and to make the entry try an address it would never choose.
#
# Source gates (no scenario can show them):
#   1. The wallet's halves of the cancel (BRWalletCancelBuildSigned, BRWalletCancelSwap, BRWalletCancelDeliver)
#      have one caller each, in BRPeerManager.c, and their header is included by BRWallet.c and
#      BRPeerManager.c only.
#   2. Outside BRWallet.c, BRWalletRemoveTransaction is called only from BRPeerManager.c. In the bridge it may
#      be called from the one line that runs when no manager is paired; the bridge's server import still has a
#      second call, which the app's wiring PR (TX-QUEUE PR 4) routes through the manager. A third fails here.
#   3. No caller hands a publish entry an object it registered with the wallet: the core has no caller of the
#      publish entries of its own, and the bridge registers only a copy before it publishes.
#   4. Nothing in the cancel is keyed by key tree, and the cancel never makes the wallet's "transaction added"
#      call (it carries a pointer).
#   5. The cancel is inert: nothing in the bridge names its entry points.
set -uo pipefail   # NOT -e: a comparison arm's non-zero exit is captured

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
BRIDGE_DIR="$REPO_ROOT/native/src/main/jni/bridge"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

gate_fail() { echo "GATE FAILED: $*"; exit 1; }

[ -f "$CORE_DIR/BRCancelSend.h" ] || gate_fail "$CORE_DIR has no BRCancelSend.h (core pin too old? set CORE_DIR)"

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob
INC=(-I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include")

# arm -> its -D, and where its seam must be present
ARMS=(ASSET_INPUT TX_LOCAL LAST_OUTPUT LATER_APPROVAL FOREIGN_OUTPUT SECOND_CHECK NO_PURGE DIRECT_REMOVE)
arm_define() {
    case "$1" in
        DIRECT_REMOVE) echo SERVER_TX_IMPORT_RED_DIRECT_REMOVE ;;
        *) echo "CANCEL_SEND_RED_$1" ;;
    esac
}
seam_file() {
    case "$1" in
        NO_PURGE) echo BRPeerManager.c ;;
        DIRECT_REMOVE) echo BRServerTxImport.h ;;
        *) echo BRWallet.c ;;
    esac
}
for arm in "${ARMS[@]}"; do
    grep -q "ifn\?def $(arm_define "$arm")\$" "$CORE_DIR/$(seam_file "$arm")" ||
        gate_fail "$(arm_define "$arm") is not read in $(seam_file "$arm"): the -D would select nothing"
done
for hook in CANCEL_SEND_KAT_HOOK:BRWallet.c CANCEL_SEND_KAT_HOOK:BRPeerManager.c SERVER_TX_IMPORT_KAT_HOOK:BRServerTxImport.h; do
    grep -q "ifdef ${hook%%:*}\$" "$CORE_DIR/${hook##*:}" || gate_fail "${hook%%:*} is not read in ${hook##*:}"
done

# The scenarios each arm must fail: exactly these, no others.
expect() {
    case "$1" in
        ASSET_INPUT)    echo "asset_input_refused unclassified_refused" ;;
        TX_LOCAL)       echo "dd_send implicit_change" ;;
        LAST_OUTPUT)    echo "implicit_change_plain" ;;
        LATER_APPROVAL) echo "later_not_approved" ;;
        FOREIGN_OUTPUT) echo "foreign_output" ;;
        SECOND_CHECK)   echo "child_before_swap confirmed_before_swap not_oldest_before_swap removed_before_swap two_cancels" ;;
        NO_PURGE)       echo "mem_own_copy mem_train mem_wallet_record" ;;
        DIRECT_REMOVE)  echo "server_import" ;;
    esac
}
# The arms that must be red by a sanitizer report (a read of freed memory), in the scenario named.
asan_red() {
    case "$1" in
        NO_PURGE)      echo "mem_wallet_record mem_train" ;;
        DIRECT_REMOVE) echo "server_import" ;;
    esac
}

# A use of $1 in the files given, outside comments.
uses_of() {
    local fn="$1"; shift
    grep -n "$fn *(" "$@" 2>/dev/null | grep -Ev ":[0-9]+: *(//|\*|/\*)" | grep -Ev "//[^\"]*$fn *\(" || true
}

# ---- source gate 1: the wallet's halves have one caller each, in BRPeerManager.c ----
for fn in BRWalletCancelBuildSigned BRWalletCancelSwap BRWalletCancelDeliver; do
    grep -q "^[A-Za-z].* $fn(" "$CORE_DIR/BRWallet.c" || gate_fail "$fn is not defined in BRWallet.c. Re-anchor the gate."
    grep -q "$fn(" "$CORE_DIR/BRWalletCancelSwap.h" || gate_fail "$fn is not declared in BRWalletCancelSwap.h. Re-anchor the gate."
    calls="$(uses_of "$fn" "$CORE_DIR"/*.c "$CORE_DIR"/*.h "$BRIDGE_DIR"/*.c "$BRIDGE_DIR"/*.h |
             grep -v "^$CORE_DIR/BRWalletCancelSwap.h:" | grep -Ev "^$CORE_DIR/BRWallet.c:[0-9]+:[A-Za-z].* $fn\(")"
    n="$(printf '%s\n' "$calls" | grep -c . || true)"
    if [ "$n" -ne 1 ] || ! <<<"$calls" grep -q "^$CORE_DIR/BRPeerManager.c:"; then
        printf '%s\n' "$calls" | sed 's/^/   | /'
        gate_fail "$fn must have exactly one caller, in BRPeerManager.c (found $n)."
    fi
done
INCLUDERS="$(grep -l '"BRWalletCancelSwap.h"' "$CORE_DIR"/*.c "$CORE_DIR"/*.h "$BRIDGE_DIR"/*.c "$BRIDGE_DIR"/*.h 2>/dev/null | sort | tr '\n' ' ')"
[ "$INCLUDERS" = "$CORE_DIR/BRPeerManager.c $CORE_DIR/BRWallet.c " ] ||
    gate_fail "BRWalletCancelSwap.h is for BRWallet.c and BRPeerManager.c only; included by: $INCLUDERS"
echo "  [gate] the wallet's halves of the cancel have one caller each, in BRPeerManager.c"

# ---- source gate 2: who removes a wallet transaction under the wallet lock alone ----
# what a production build of the import header compiles to: the declaration is the only mention
printf '#include "BRServerTxImport.h"\n' > "$BUILD_DIR/import.c"
clang -E -w -include stdint.h "${INC[@]}" "$BUILD_DIR/import.c" > "$BUILD_DIR/import.i" 2>/dev/null || gate_fail "BRServerTxImport.h did not preprocess"
grep -q "BRPeerManagerRemoveTransaction(manager, txHash);" "$BUILD_DIR/import.i" ||
    gate_fail "the server import no longer removes an unprovable import through the manager."
if grep -n "BRWalletRemoveTransaction *(" "$BUILD_DIR/import.i" | grep -v ":void BRWalletRemoveTransaction("; then
    gate_fail "a production build of BRServerTxImport.h calls BRWalletRemoveTransaction."
fi
DIRECT="$(uses_of BRWalletRemoveTransaction "$CORE_DIR"/*.c "$CORE_DIR"/*.h |
          grep -v "^$CORE_DIR/BRWallet\.[ch]:" | grep -v "^$CORE_DIR/BRPeerManager.c:" | grep -v "^$CORE_DIR/test.c:" || true)"
# the one line left is the comparison arm's, inside its #ifdef (shown absent from a production build above)
if [ "$(printf '%s\n' "$DIRECT" | grep -c .)" -ne 1 ] || ! <<<"$DIRECT" grep -q "^$CORE_DIR/BRServerTxImport.h:.*comparison arm only"; then
    printf '%s\n' "$DIRECT" | sed 's/^/   | /'
    gate_fail "outside BRWallet.c, BRWalletRemoveTransaction may be called only from BRPeerManager.c."
fi
[ "$(uses_of BRWalletRemoveTransaction "$CORE_DIR/BRPeerManager.c" | grep -c .)" -eq 2 ] ||
    gate_fail "BRPeerManager.c calls BRWalletRemoveTransaction in a number of places this gate does not know (2: its own clean-up and BRPeerManagerRemoveTransaction). Each must sit between the snapshot and the purge."
[ "$(grep -B2 "BRWalletRemoveTransaction(manager->wallet, " "$CORE_DIR/BRPeerManager.c" | grep -c "_BRPeerManagerSnapshotHeld(manager, held);")" -eq 2 ] ||
    gate_fail "a removal in BRPeerManager.c is not preceded by the snapshot."
[ "$(grep -A2 "BRWalletRemoveTransaction(manager->wallet, " "$CORE_DIR/BRPeerManager.c" | grep -c "_BRPeerManagerPurgeReleasedRecords(manager, held);")" -eq 2 ] ||
    gate_fail "a removal in BRPeerManager.c is not followed by the purge."
# (here-strings, not pipes into grep -q: under pipefail a reader that exits early fails the writer)
SWAP_BEFORE="$(grep -B4 "r = BRWalletCancelSwap(manager->wallet, " "$CORE_DIR/BRPeerManager.c")"
SWAP_AFTER="$(grep -A8 "r = BRWalletCancelSwap(manager->wallet, " "$CORE_DIR/BRPeerManager.c")"
<<<"$SWAP_BEFORE" grep -q "_BRPeerManagerSnapshotHeld(manager, held);" || gate_fail "the cancel's swap is not preceded by the snapshot."
<<<"$SWAP_AFTER" grep -q "_BRPeerManagerPurgeReleasedRecords(manager, held);" || gate_fail "the cancel's swap is not followed by the purge."
[ "$(grep -c "BRWalletCancelSwap(manager->wallet, " "$CORE_DIR/BRPeerManager.c")" -eq 1 ] || gate_fail "the swap is called in more than one place."
if [ -d "$BRIDGE_DIR" ]; then
    BR_DIRECT="$(uses_of BRWalletRemoveTransaction "$BRIDGE_DIR"/*.c "$BRIDGE_DIR"/*.h)"
    BR_N="$(printf '%s\n' "$BR_DIRECT" | grep -c . || true)"
    <<<"$BR_DIRECT" grep -q "BRWalletRemoveTransaction(g_wallet, h);" ||
        gate_fail "the bridge's removeTransaction no longer has its no-manager-paired line. Re-anchor the gate."
    BR_GUARD="$(grep -B3 "BRWalletRemoveTransaction(g_wallet, h);" "$BRIDGE_DIR/jni_transaction.c")"
    <<<"$BR_GUARD" grep -q "if (g_peerManager && !g_walletSwapped) {" ||
        gate_fail "the bridge's direct removal no longer sits behind \"no manager is paired\"."
    if [ "$BR_N" -gt 2 ] || { [ "$BR_N" -eq 2 ] && ! <<<"$BR_DIRECT" grep -q "BRWalletRemoveTransaction(g_wallet, txHash);"; }; then
        printf '%s\n' "$BR_DIRECT" | sed 's/^/   | /'
        gate_fail "the bridge calls BRWalletRemoveTransaction somewhere this gate does not know."
    fi
    # TX-QUEUE PR 4: the server import's removal goes through the manager when one is paired, as removeTransaction does.
    if [ "$BR_N" -eq 2 ]; then
        IMP_GUARD="$(grep -B3 "BRWalletRemoveTransaction(g_wallet, txHash);" "$BRIDGE_DIR/jni_transaction.c")"
        <<<"$IMP_GUARD" grep -q "if (g_peerManager && !g_walletSwapped) {" && <<<"$IMP_GUARD" grep -q "BRPeerManagerRemoveTransaction(g_peerManager, txHash);" ||
            gate_fail "the server import's direct removal must sit behind \"no manager is paired\" (TX-QUEUE PR 4)"
        echo "  [gate] the bridge's server import removes through the manager when one is paired"
    fi
fi
echo "  [gate] outside BRWallet.c, BRWalletRemoveTransaction is called only from BRPeerManager.c, between the snapshot and the purge"

# ---- source gate 3: no caller hands a publish entry an object it registered with the wallet ----
PUB="$( { uses_of BRPeerManagerPublishTx "$CORE_DIR"/*.c "$CORE_DIR"/*.h; uses_of BRPeerManagerStemPublishTx "$CORE_DIR"/*.c "$CORE_DIR"/*.h; } |
        grep -v "^$CORE_DIR/BRPeerManager\.[ch]:" | grep -v "^$CORE_DIR/test.c:" || true)"
if [ -n "$PUB" ]; then
    printf '%s\n' "$PUB" | sed 's/^/   | /'
    gate_fail "a core source other than the manager calls a publish entry: check what it hands over."
fi
if [ -d "$BRIDGE_DIR" ]; then
    BR_PUB="$( { uses_of BRPeerManagerPublishTx "$BRIDGE_DIR"/*.c; uses_of BRPeerManagerStemPublishTx "$BRIDGE_DIR"/*.c; } | grep -v "^$BRIDGE_DIR/jni_transaction.c:" || true)"
    [ -z "$BR_PUB" ] || { printf '%s\n' "$BR_PUB" | sed 's/^/   | /'; gate_fail "a bridge file other than jni_transaction.c publishes."; }
    # every registration in the bridge takes a copy made for the wallet, or is the server import's (never published),
    # or is the D7 in-flight record's placement (placeInFlightSend, trusted, never published: send_gate_bridge_kat [place])
    BR_REG="$(grep -n "BRWalletRegisterTransaction[A-Za-z]* *(\|BRWalletRegisterOwnSend *(" "$BRIDGE_DIR"/*.c | grep -Ev ":[0-9]+: *(//|\*|/\*)" || true)"
    BAD="$(printf '%s\n' "$BR_REG" | grep . | grep -v "(g_wallet, walletCopy, " | grep -v "(g_wallet, tx, BR_WALLET_REGISTER_UNPROVEN, " |
           grep -v "(g_wallet, tx, BR_WALLET_REGISTER_TRUSTED, " || true)"
    [ "$(printf '%s\n' "$BR_REG" | grep -c "(g_wallet, tx, BR_WALLET_REGISTER_TRUSTED, ")" -le 1 ] ||
        gate_fail "more than one bridge registration of a parsed transaction in the trusted mode: only placeInFlightSend may"
    PLACE="$(awk '/^NativeBridge_placeInFlightSend[[:space:]]*[(]/ { f = 1 } f { print } f && /^}/ { exit }' "$BRIDGE_DIR/jni_transaction.c")"
    if <<<"$BR_REG" grep -q "(g_wallet, tx, BR_WALLET_REGISTER_TRUSTED, "; then
        <<<"$PLACE" grep -q "BR_WALLET_REGISTER_TRUSTED" || gate_fail "a trusted registration of a parsed transaction outside placeInFlightSend"
        ! <<<"$PLACE" grep -q "PublishTx" || gate_fail "placeInFlightSend publishes what it registered"
    fi
    [ -z "$BAD" ] || { printf '%s\n' "$BAD" | sed 's/^/   | /'; gate_fail "the bridge registers an object this gate does not know: is it the one it publishes?"; }
    grep -q "BRTransaction \*walletCopy = BRTransactionCopy(tx);" "$BRIDGE_DIR/jni_transaction.c" ||
        gate_fail "the bridge's wallet copy is no longer a copy."
fi
echo "  [gate] no caller the gate can see hands a publish entry an object it registered with the wallet"

# ---- source gate 4: the cancel is not keyed by key tree and never makes the "transaction added" call ----
CANCEL_SRC="$(awk '/^\/\/ ---- "Cancel this send" \(BRCancelSend.h\)/{f=1} /^\/\/ returns the amount received by the wallet from the transaction/{f=0} f' "$CORE_DIR/BRWallet.c")"
[ "$(printf '%s\n' "$CANCEL_SRC" | wc -l)" -gt 200 ] || gate_fail "the cancel's part of BRWallet.c was not found. Re-anchor the gate."
<<<"$CANCEL_SRC" grep -q "^BRCancelSendResult BRWalletCancelSwap(" || gate_fail "the cancel's part of BRWallet.c does not hold the swap. Re-anchor the gate."
if <<<"$CANCEL_SRC" grep -n "account44\|account49\|BR_WALLET_ACCOUNT\|accounts\b\|hasLegacyKey\|hasTaprootKey\|legacy[A-Z]\|taproot[A-Z]\|BIP44_PURPOSE\|BIP49_PURPOSE"; then
    gate_fail "the cancel reads a key tree (above). Nothing in it may be keyed by tree."
fi
if <<<"$CANCEL_SRC" grep -n "txAdded *("; then gate_fail "the cancel makes the wallet's \"transaction added\" call, which carries a pointer."; fi
PM_CANCEL="$(awk '/^BRCancelSendResult BRPeerManagerCancelSend\(/{f=1} f{print} f&&/^}/{exit}' "$CORE_DIR/BRPeerManager.c")"
[ "$(printf '%s\n' "$PM_CANCEL" | wc -l)" -gt 40 ] || gate_fail "BRPeerManagerCancelSend was not found. Re-anchor the gate."
if <<<"$PM_CANCEL" grep -n "BRSignedSpendGate\|BRSpendGuardInputsUnspent\|BRWalletRegister\|BRCoinReservation"; then
    gate_fail "the cancel entry names a guard, a registration or a reservation table of its own (above)."
fi
echo "  [gate] the cancel is not keyed by key tree, registers nothing and never makes the \"transaction added\" call"

# ---- source gate 5: the bridge's cancel (TX-QUEUE PR 4, conflict C2 option (a)) ----
# Since PR 4 the bridge carries the cancel's natives (PR 8 wires them). Only these may name it:
#   - BRPeerManagerCancelSend: NativeBridge_cancelSend alone (jni_cancel_send.c), which takes PEER_GUARD first
#     and reaches it only through seed_cancel_send, and seed_cancel_send's declaration (jni_bridge.h);
#   - seed_cancel_send (jni_wallet.c): reads the seed through seed_snapshot alone, zeroes it, and calls the
#     entry it was handed; NativeBridge_cancelSend is its one caller, and hands it BRPeerManagerCancelSend;
#   - BRWalletCancelPlan: the two read-only natives (jni_transaction.c).
if [ -d "$BRIDGE_DIR" ]; then
    fnb() { awk -v start="$2" '$0 ~ start {on=1} on {print} on && /^\}/ {exit}' "$1" | tr -s '[:space:]' ' '; }
    USES="$(grep -n "BRPeerManagerCancelSend" "$BRIDGE_DIR"/*.c "$BRIDGE_DIR"/*.h | grep -Ev ":[0-9]+: *(/\*|\*|//)" || true)"
    [ "$(<<<"$USES" grep -c .)" -eq 1 ] && <<<"$USES" grep -q "jni_cancel_send.c:.*seed_cancel_send(BRPeerManagerCancelSend, g_peerManager," ||
        { echo "$USES" | sed 's/^/   | /'; gate_fail "BRPeerManagerCancelSend is named in the bridge other than as NativeBridge_cancelSend's entry to seed_cancel_send"; }
    CALLS="$(grep -n "seed_cancel_send *(" "$BRIDGE_DIR"/*.c | grep -Ev ":[0-9]+: *(/\*|\*|//)" | grep -v "^$BRIDGE_DIR/jni_wallet.c:[0-9]*:BRCancelSendResult seed_cancel_send(" || true)"
    [ "$(<<<"$CALLS" grep -c .)" -eq 1 ] && <<<"$CALLS" grep -q "^$BRIDGE_DIR/jni_cancel_send.c:" ||
        { echo "$CALLS" | sed 's/^/   | /'; gate_fail "seed_cancel_send must have exactly one caller, in jni_cancel_send.c"; }
    NATIVE="$(fnb "$BRIDGE_DIR/jni_cancel_send.c" '^NativeBridge_cancelSend[(]')"
    [ -n "$NATIVE" ] || gate_fail "NativeBridge_cancelSend was not found in jni_cancel_send.c. Re-anchor the gate."
    <<<"$NATIVE" grep -qE '^NativeBridge_cancelSend\([^{]*\) \{ \(void\)thiz; PEER_GUARD\(\);' ||
        gate_fail "NativeBridge_cancelSend must take PEER_GUARD before anything else"
    <<<"$NATIVE" grep -q "seed_snapshot\|g_seed" && gate_fail "NativeBridge_cancelSend reads the seed itself"
    <<<"$NATIVE" grep -qF "g_walletSwapped" || gate_fail "NativeBridge_cancelSend must refuse while the manager stands for another wallet"
    # TX-QUEUE PR 8 review (L2): once the entry has answered OK the send is replaced, so the answer is never changed
    # after it (a cancel that cannot be handed back is OK with no bytes, never NO_MEMORY, which reads "nothing changed").
    AFTER="${NATIVE#*seed_cancel_send(BRPeerManagerCancelSend}"
    AFTER="${AFTER%%done:*}"
    [ "$AFTER" != "$NATIVE" ] || gate_fail "the entry's call was not found in NativeBridge_cancelSend. Re-anchor the gate."
    <<<"$AFTER" grep -qE "result *= *BR_" && gate_fail "NativeBridge_cancelSend changes the entry's answer after it returned"
    <<<"$AFTER" grep -qF "if (result != BR_CANCEL_OK) goto done;" || gate_fail "NativeBridge_cancelSend must stop only on the entry's refusal"
    # (L3): no JNI call with an exception pending. Every allocating JNI call is checked at once, and the answer is
    # written only after any pending exception was cleared.
    for call in NewByteArray NewStringUTF SetByteArrayRegion SetObjectArrayElement; do
        n="$(<<<"$NATIVE" grep -o "$call(env," | wc -l)"
        k="$(<<<"$NATIVE" grep -oE "$call\(env,[^;]*\); *(if \()?_jniFailed\(env\)" | wc -l)"
        [ "$n" -ge 1 ] && [ "$n" -eq "$k" ] || gate_fail "NativeBridge_cancelSend: each $call must be followed at once by _jniFailed(env) ($k of $n)"
    done
    <<<"$NATIVE" grep -qF "_jniFailed(env); /* a failed read of the arguments left one pending: the answer is still written */ (*env)->SetIntArrayRegion(env, resultOut, 0, 1, &result);" ||
        gate_fail "NativeBridge_cancelSend must clear a pending exception before it writes its answer"
    SEEDFN="$(fnb "$BRIDGE_DIR/jni_wallet.c" '^BRCancelSendResult seed_cancel_send[(]')"
    [ -n "$SEEDFN" ] || gate_fail "seed_cancel_send was not found in jni_wallet.c. Re-anchor the gate."
    <<<"$SEEDFN" grep -qF "uint8_t seed[64]; if (!entry || !seed_snapshot(seed)) return BR_CANCEL_SIGN_FAILED;" ||
        gate_fail "seed_cancel_send must read the seed through seed_snapshot into a local"
    <<<"$SEEDFN" grep -qF "secure_zero(seed, sizeof(seed)); return r; }" ||
        gate_fail "seed_cancel_send must zero its copy before it returns"
    [ "$(<<<"$SEEDFN" grep -o "return" | wc -l)" -eq 2 ] || gate_fail "seed_cancel_send has a return the gate does not know"
    PLANS="$(grep -n "BRWalletCancelPlan *(" "$BRIDGE_DIR"/*.c | grep -Ev ":[0-9]+: *(/\*|\*|//)" | grep -v "^$BRIDGE_DIR/jni_transaction.c:" || true)"
    [ -z "$PLANS" ] || { echo "$PLANS" | sed 's/^/   | /'; gate_fail "BRWalletCancelPlan is asked outside the read-only natives"; }
    if grep -n "BRWalletCancelSwap\|BRWalletCancelBuild" "$BRIDGE_DIR"/*.c "$BRIDGE_DIR"/*.h; then
        gate_fail "the bridge names the wallet's halves of the cancel (above): only BRPeerManagerCancelSend may"
    fi
fi
echo "  [gate] the bridge cancels only through NativeBridge_cancelSend under PEER_GUARD, with the seed read by seed_cancel_send"

# Two kinds of source. The seams are read only by cancel_send_kat_main.c (which #includes BRPeer.c,
# BRPeerManager.c and BRServerTxImport.h) and by BRWallet.c, so those two are compiled per arm. Everything
# else is the same in every arm and is compiled once per word size, with -O1: every wallet here derives the
# windows of five key trees, and unoptimised key derivation under the sanitizers takes minutes.
PER_ARM=("$SCRIPT_DIR/cancel_send_kat_main.c" "$CORE_DIR/BRWallet.c")
COMMON=("$CORE_DIR/BRCoinReservation.c" "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRMerkleBlock.c"
        "$CORE_DIR/BRCompactFilterChain.c" "$CORE_DIR/BRGCSFilter.c" "$CORE_DIR/BRWalletFilterElements.c"
        "$CORE_DIR/BRCFScanLedger.c" "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRDigiDollar.c" "$CORE_DIR/BRDigiAsset.c"
        "$CORE_DIR/BRKey.c" "$CORE_DIR/BRAddress.c" "$CORE_DIR/BRSet.c" "$CORE_DIR/BRBase58.c" "$CORE_DIR/BRBech32.c"
        "$CORE_DIR/BRCrypto.c" "$CORE_DIR/BRBIP32Sequence.c" "$CORE_DIR/BRBIP39Mnemonic.c"
        "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" "$CORE_DIR/crypto/odocrypt.c"
        "${SHA3_SRCS[@]}")
# None of the common sources may read a seam: one compiled without the -D would silently be the shipped code.
if grep -l "CANCEL_SEND_RED_\|SERVER_TX_IMPORT_RED_\|CANCEL_SEND_KAT_HOOK\|SERVER_TX_IMPORT_KAT_HOOK" "${COMMON[@]}" 2>/dev/null; then
    gate_fail "a source compiled once for all arms reads a seam (listed above): move it to PER_ARM"
fi
for f in BRPeer.c BRPeerManager.c BRServerTxImport.h; do
    grep -q "\"$f\"" "$SCRIPT_DIR/cancel_send_kat_main.c" || gate_fail "cancel_send_kat_main.c no longer #includes $f, so its seams are not compiled per arm"
done

flags() {   # $1 = 64 | 32: the sanitizer flags
    if [ "$1" = 32 ]; then echo "-m32 -fsanitize=address"; else echo "-fsanitize=address,undefined -fno-sanitize-recover=undefined"; fi
}

# $1 = 64 | 32. Compiles the common sources into $BUILD_DIR/common$1/, several at a time.
build_common() {
    local bits="$1" src obj n=0 fail=0
    mkdir -p "$BUILD_DIR/common$bits"
    for src in "${COMMON[@]}"; do
        obj="$BUILD_DIR/common$bits/$(basename "$(dirname "$src")")_$(basename "${src%.c}").o"
        # shellcheck disable=SC2046
        ( clang -w -include stdint.h $(flags "$bits") -O1 -fno-omit-frame-pointer -g "${INC[@]}" -c "$src" -o "$obj" \
              > "$obj.log" 2>&1 || touch "$obj.failed" ) &
        n=$((n + 1)); [ $((n % JOBS)) -eq 0 ] && wait
    done
    wait
    for obj in "$BUILD_DIR/common$bits"/*.failed; do [ -e "$obj" ] && { cat "${obj%.failed}.log"; fail=1; }; done
    return $fail
}

# $1 out, $2 = 64 | 32, rest: the arm's -D. Needs build_common for that word size first (gcc-multilib for 32).
build() {
    local out="$1" bits="$2"; shift 2
    # shellcheck disable=SC2046
    clang -w -include stdint.h $(flags "$bits") "$@" -DCANCEL_SEND_KAT_HOOK -DSERVER_TX_IMPORT_KAT_HOOK -O1 -fno-omit-frame-pointer -g "${INC[@]}" \
        "${PER_ARM[@]}" "$BUILD_DIR/common$bits"/*.o -lm -lpthread -o "$out"
}

JOBS="${KAT_JOBS:-4}"
echo "=== building 1 shipped arm, ${#ARMS[@]} comparison arms and the 32-bit shipped arm ($JOBS at a time) ==="
shopt -s nullglob
build_common 64 || gate_fail "the common sources did not build"
build_common 32 || gate_fail "the common sources did not build -m32 (gcc-multilib?)"
shopt -u nullglob
pids=()
launch() {   # $1 name, $2 bits, rest flags
    local name="$1" bits="$2"; shift 2
    ( build "$BUILD_DIR/$name" "$bits" "$@" > "$BUILD_DIR/$name.build.log" 2>&1 || touch "$BUILD_DIR/$name.build.failed" ) &
    pids+=($!)
    if [ "${#pids[@]}" -ge "$JOBS" ]; then wait "${pids[0]}"; pids=("${pids[@]:1}"); fi
}
launch shipped 64
launch shipped32 32
for arm in "${ARMS[@]}"; do launch "red_$arm" 64 "-D$(arm_define "$arm")"; done
wait
for name in shipped shipped32 "${ARMS[@]/#/red_}"; do
    if [ -e "$BUILD_DIR/$name.build.failed" ] || [ ! -x "$BUILD_DIR/$name" ]; then
        sed 's/^/   | /' "$BUILD_DIR/$name.build.log"
        gate_fail "arm $name did not build"
    fi
done

SCENARIOS=()
while IFS= read -r s; do SCENARIOS+=("$s"); done < <("$BUILD_DIR/shipped" --list)
[ "${#SCENARIOS[@]}" -ge 25 ] || gate_fail "the shipped arm lists ${#SCENARIOS[@]} scenarios"
ONLY="${CANCEL_KAT_ONLY:-}"   # a debugging aid: one scenario, shipped arm only; never a pass

ASAN_LEAK="halt_on_error=1 abort_on_error=0 detect_leaks=1 symbolize=0"
ASAN_OFF="halt_on_error=1 abort_on_error=0 detect_leaks=0 symbolize=0"
export UBSAN_OPTIONS="halt_on_error=1 print_stacktrace=0"
export LSAN_OPTIONS="exitcode=23"
BANNER="ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:"

# Runs scenario $2 of binary $1 with ASAN_OPTIONS $3, bounded; log in $4. Prints pass | fail | broken.
#   pass    exit 0, "ALL PASS", no sanitizer report
#   fail    non-zero exit with a FAIL line or a sanitizer report
#   broken  anything else (a timeout, a crash with neither): never counts as red or as green
run_one() {
    local bin="$1" scenario="$2" opts="$3" log="$4" ex
    ASAN_OPTIONS="$opts" timeout 300 "$bin" "$scenario" > "$log" 2>&1
    ex=$?
    if [ "$ex" -eq 0 ] && grep -q "ALL PASS" "$log" && ! grep -Eq "$BANNER" "$log"; then echo pass; return; fi
    if [ "$ex" -ne 0 ] && [ "$ex" -ne 124 ] && grep -Eq "^   FAIL:|$BANNER" "$log"; then echo fail; return; fi
    echo broken
}

if [ -n "$ONLY" ]; then
    ASAN_OPTIONS="$ASAN_LEAK symbolize=1" timeout 300 "$BUILD_DIR/shipped" "$ONLY"
    echo "exit $? (CANCEL_KAT_ONLY: not a run of the suite)"
    exit 3
fi

echo
echo "---- [SHIPPED] every scenario passes, leak checker on ----"
checks=0
for s in "${SCENARIOS[@]}"; do
    v="$(run_one "$BUILD_DIR/shipped" "$s" "$ASAN_LEAK" "$BUILD_DIR/shipped.$s.log")"
    if [ "$v" != pass ]; then
        sed 's/^/   | /' "$BUILD_DIR/shipped.$s.log"
        gate_fail "the shipped arm did not pass scenario=$s ($v)"
    fi
    n="$(grep -c '^   PASS:' "$BUILD_DIR/shipped.$s.log")"
    checks=$((checks + n))
    echo "   shipped: $s ($n checks)"
done

echo
echo "---- [32-BIT] every scenario passes on the shipped arm built -m32 ----"
for s in "${SCENARIOS[@]}"; do
    v="$(run_one "$BUILD_DIR/shipped32" "$s" "$ASAN_OFF" "$BUILD_DIR/shipped32.$s.log")"
    if [ "$v" != pass ]; then
        sed 's/^/   | /' "$BUILD_DIR/shipped32.$s.log"
        gate_fail "the 32-bit shipped arm did not pass scenario=$s ($v)"
    fi
done
echo "   32-bit clean: ${#SCENARIOS[@]} scenarios"

echo
echo "---- [RED-THEN-GREEN] each comparison arm fails exactly its own scenarios ----"
# One arm: every scenario, leak checker off (an arm that skips a check may leave the fixture's own objects
# behind). Writes $BUILD_DIR/red_<arm>.verdict: "ok" and its red lines, or the reason it is not ok.
check_arm() {
    local arm="$1" s v got want failed=() def
    def="$(arm_define "$arm")"
    {
        for s in "${SCENARIOS[@]}"; do
            v="$(run_one "$BUILD_DIR/red_$arm" "$s" "$ASAN_OFF" "$BUILD_DIR/red_$arm.$s.log")"
            case "$v" in
                pass) ;;
                fail) failed+=("$s") ;;
                *) sed 's/^/   | /' "$BUILD_DIR/red_$arm.$s.log"
                   echo "NOT OK: arm $def stopped on scenario=$s without failing a check (timeout or crash)"
                   return ;;
            esac
        done
        got="$(printf '%s\n' ${failed[@]+"${failed[@]}"} | sort | tr '\n' ' ' | sed 's/ $//')"
        want="$(expect "$arm")"
        if [ "$got" != "$want" ]; then
            echo "   $def failed:   ${got:-(nothing)}"
            echo "   expected exactly:           $want"
            for s in ${failed[@]+"${failed[@]}"}; do grep -m3 "^   FAIL:\|ERROR:" "$BUILD_DIR/red_$arm.$s.log" | sed "s/^/   | $s: /"; done
            echo "NOT OK: arm $def does not fail exactly its own scenarios"
            return
        fi
        for s in $(asan_red "$arm"); do
            if ! grep -q "ERROR: AddressSanitizer: heap-use-after-free" "$BUILD_DIR/red_$arm.$s.log"; then
                grep -m3 "^   FAIL:\|ERROR:" "$BUILD_DIR/red_$arm.$s.log" | sed "s/^/   | $s: /"
                echo "NOT OK: arm $def must be red in $s by a read of freed memory, and was not"
                return
            fi
        done
        for s in "${failed[@]}"; do
            echo "   $def: $s -> $(grep -m1 -E "^   FAIL:|$BANNER" "$BUILD_DIR/red_$arm.$s.log" | sed 's/^ *//' | cut -c1-150)"
        done
        echo "ok"
    } > "$BUILD_DIR/red_$arm.verdict" 2>&1
}
pids=()
for arm in "${ARMS[@]}"; do
    check_arm "$arm" &
    pids+=($!)
    if [ "${#pids[@]}" -ge "$JOBS" ]; then wait "${pids[0]}"; pids=("${pids[@]:1}"); fi
done
wait
reds=0; bad=0
for arm in "${ARMS[@]}"; do
    grep -v '^ok$' "$BUILD_DIR/red_$arm.verdict"
    if [ "$(tail -1 "$BUILD_DIR/red_$arm.verdict")" != ok ]; then bad=1; continue; fi
    reds=$((reds + $(grep -c "^   $(arm_define "$arm"): " "$BUILD_DIR/red_$arm.verdict")))
done
[ "$bad" -eq 0 ] || gate_fail "a comparison arm did not fail exactly its own scenarios (see above)"

echo
echo "cancel_send_kat: RED-BEFORE-GREEN OK (${#ARMS[@]} comparison arms, $reds red scenario runs, each arm failing exactly its own), shipped OK (${#SCENARIOS[@]} scenarios, $checks checks, leak checker on), 32-bit pass OK, source gates OK"
exit 0
