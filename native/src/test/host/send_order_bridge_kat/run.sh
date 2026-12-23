#!/usr/bin/env bash
# Host KAT: the answers of the bridge's send natives (TX-QUEUE PR 4, PR 343 final review), through the natives
# themselves. See send_order_bridge_kat_main.c for the scenarios.
#
# send_gate_bridge_kat READS the bridge; in_flight_record_kat and send_gate_kat drive the CORE. Neither runs
# NativeBridge_registerSend, the publish entries or NativeBridge_heldTransactionHeight, so an answer Kotlin reads
# as "refused" or "not held" could change with every suite green. This one compiles the bridge's own
# jni_transaction.c and jni_peer.c (with jni_wallet.c, jni_asset.c and the core) over the host stand-in for
# <jni.h> that callback_handler_swap_kat keeps, and calls the natives.
#
# ==== RED-BEFORE-GREEN =======================================================
#   shipped        every scenario passes, 64-bit (ASan + UBSan, leak checker on) and 32-bit (ASan).
#   one arm per answer, each built from a copy of the bridge with ONE change (or one -D seam). Each MUST fail
#   exactly the scenarios listed for it below and pass every other: an arm that fails nothing proves nothing,
#   and one that fails more than its own has lost its meaning. A change that no longer applies to the source
#   (it moved) is a gate failure, never a silent pass.
set -uo pipefail   # NOT -e: the comparison arms' non-zero exits are captured

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
BRIDGE_DIR="$REPO_ROOT/native/src/main/jni/bridge"
HOST_JNI="$SCRIPT_DIR/../callback_handler_swap_kat/host_jni"
BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT
export UBSAN_OPTIONS="halt_on_error=1 print_stacktrace=1"
SAN_RE='ERROR: AddressSanitizer|ERROR: LeakSanitizer|runtime error:'

gate_fail() { echo "GATE FAILED: $*"; exit 1; }
[ -f "$HOST_JNI/jni.h" ] || gate_fail "the host stand-in for <jni.h> moved ($HOST_JNI)"
for f in jni_transaction.c jni_peer.c jni_wallet.c jni_asset.c send_answers.h wallet_holds_own.h; do
    [ -f "$BRIDGE_DIR/$f" ] || gate_fail "$BRIDGE_DIR/$f not found: moved or renamed, and this KAT would drive something else"
done

SCENARIOS=(register_answers register_not_taken register_reservation stale_refusal
           stale_refusal_flood stale_refusal_stem delivered_verdict held_height
           publish_gate_refused publish_core_refused publish_sent publish_foreign_sweep republish_history_off
           stranded_group stranded_long rescan_tip rescan_tip_swap swap_download_peer recheck_answers history_flag)

shopt -s nullglob
SHA3_SRCS=("$CORE_DIR"/crypto/sha3/*.c)
shopt -u nullglob
# Everything but the one translation unit that holds the bridge's natives (the _main.c #includes those).
LIB_SRCS=("$BRIDGE_DIR/jni_wallet.c" "$BRIDGE_DIR/jni_transaction_persist.c" "$BRIDGE_DIR/coin_reservation.c"
          "$BRIDGE_DIR/jni_asset.c"
          "$CORE_DIR/BRWallet.c" "$CORE_DIR/BRTransaction.c" "$CORE_DIR/BRMerkleBlock.c"
          "$CORE_DIR/BRCompactFilterChain.c" "$CORE_DIR/BRGCSFilter.c" "$CORE_DIR/BRWalletFilterElements.c"
          "$CORE_DIR/BRCFScanLedger.c" "$CORE_DIR/BRNetwork.c" "$CORE_DIR/BRDigiDollar.c" "$CORE_DIR/BRDigiAsset.c"
          "$CORE_DIR/BRKey.c" "$CORE_DIR/BRAddress.c" "$CORE_DIR/BRSet.c" "$CORE_DIR/BRBase58.c" "$CORE_DIR/BRBech32.c"
          "$CORE_DIR/BRCrypto.c" "$CORE_DIR/BRBIP32Sequence.c" "$CORE_DIR/BRBIP39Mnemonic.c"
          "$CORE_DIR/crypto/groestl.c" "$CORE_DIR/crypto/skein.c" "$CORE_DIR/crypto/qubit.c" "$CORE_DIR/crypto/odocrypt.c"
          "${SHA3_SRCS[@]}")

JOBS="$(nproc 2>/dev/null || echo 2)"
[ "$JOBS" -gt 8 ] && JOBS=8

san_flags() {   # $1 = 64 | 32
    if [ "$1" = 32 ]; then echo "-m32 -fsanitize=address"; else echo "-fsanitize=address,undefined -fno-sanitize-recover=undefined"; fi
}

# The objects every arm of one width links: compiled once. Numbered, since two sources share a base name.
lib_objects() {   # $1 = 64 | 32
    local dir="$BUILD_DIR/lib$1" i=0 f
    mkdir -p "$dir"
    for f in "${LIB_SRCS[@]}"; do
        i=$((i + 1))
        while [ "$(jobs -rp | wc -l)" -ge "$JOBS" ]; do wait -n 2>/dev/null || true; done
        # shellcheck disable=SC2046
        clang -w -include stdint.h $(san_flags "$1") -O1 -fno-omit-frame-pointer -g \
            -I "$HOST_JNI" -I "$BRIDGE_DIR" -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" \
            -c "$f" -o "$dir/$i.o" &
    done
    wait
    [ "$(find "$dir" -name '*.o' | wc -l)" -eq "${#LIB_SRCS[@]}" ]
}

# $1 out, $2 = 64 | 32, $3 = the directory jni_transaction.c and jni_peer.c are taken from, rest: -D
build() {
    local out="$1" bits="$2" bridge="$3"; shift 3
    # shellcheck disable=SC2046
    clang -w -include stdint.h $(san_flags "$bits") -O1 -fno-omit-frame-pointer -g "$@" \
        -I "$HOST_JNI" -I "$bridge" -I "$BRIDGE_DIR" -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include" \
        "$SCRIPT_DIR/send_order_bridge_kat_main.c" "$BUILD_DIR/lib$bits"/*.o -lm -lpthread -o "$out"
}

# The arms are built side by side, at most JOBS at a time: each is one large translation unit. A build writes
# its log and, on success, its binary; the wait below turns a missing binary into a gate failure.
PENDING=()   # "name|log"
build_bg() {   # $1 name, rest: build's arguments after the output path
    local name="$1"; shift
    while [ "$(jobs -rp | wc -l)" -ge "$JOBS" ]; do wait -n 2>/dev/null || true; done
    build "$BUILD_DIR/$name" "$@" > "$BUILD_DIR/b.$name.log" 2>&1 &
    PENDING+=("$name")
}
wait_builds() {
    local name
    wait
    for name in "${PENDING[@]}"; do
        [ -x "$BUILD_DIR/$name" ] || { cat "$BUILD_DIR/b.$name.log"; gate_fail "arm $name did not build"; }
    done
    PENDING=()
}

echo "=== building: the objects once, then the shipped bridge (64- and 32-bit) and one arm per answer ==="
lib_objects 64 > "$BUILD_DIR/lib64.log" 2>&1 || { cat "$BUILD_DIR/lib64.log"; gate_fail "the 64-bit objects did not build"; }
lib_objects 32 > "$BUILD_DIR/lib32.log" 2>&1 || { cat "$BUILD_DIR/lib32.log"; gate_fail "the 32-bit objects did not build (gcc-multilib?)"; }
build_bg shipped 64 "$BRIDGE_DIR"
build_bg shipped32 32 "$BRIDGE_DIR"

# ---- the comparison arms ----
# arm <name> <"scenarios that must fail"> <file | -> <perl substitution | -Dflag>
# A scenario written "!name" must be stopped by the sanitizer, and "~name" by its leak check; a plain one must fail
# its own checks.
ARMS=()
ARM_FAILS=()
arm() {
    local name="$1" fails="$2" file="$3" change="$4" d="$BUILD_DIR/src.$1"
    ARMS+=("$name"); ARM_FAILS+=(" $fails ")
    if [ "$file" = "-" ]; then build_bg "$name" 64 "$BRIDGE_DIR" "$change"; return; fi
    mkdir -p "$d"; cp "$BRIDGE_DIR"/*.h "$BRIDGE_DIR/jni_transaction.c" "$BRIDGE_DIR/jni_peer.c" "$d"/
    perl -0pi -e "$change" "$d/$file"
    cmp -s "$BRIDGE_DIR/$file" "$d/$file" && gate_fail "arm $name: the change no longer applies to $file (the source moved): the arm would prove nothing"
    build_bg "$name" 64 "$d"
}

# The five answers the final review changed with every suite green, then the ones fixed with them.
arm publish-refusal-txid   "publish_gate_refused" jni_transaction.c \
    's/(LOGW\("publishTransaction: the send gate refused[^\n]*\n[^\n]*\n\s*BRTransactionFree\(tx\);\n\s*)return NULL;/$1return (*env)->NewStringUTF(env, txidHex);/'
arm register-refused-taken "register_answers stale_refusal" jni_transaction.c \
    's/answer = REGISTER_SEND_GATE_REFUSED;/answer = REGISTER_SEND_TAKEN;/'
arm stem-flag-zero         "publish_gate_refused" send_answers.h \
    's/#define STEM_GATE_REFUSED \(-1\)/#define STEM_GATE_REFUSED 0/'
arm set-during-rescan      "history_flag" jni_peer.c \
    's/if \(g_isRescanning\) \{\n(\s*LOGW\("setSendHistoryComplete)/if (0) {\n$1/'
arm clear-noop             "history_flag" jni_transaction.c \
    's/if \(g_wallet\) BRWalletClearHistoryComplete\(g_wallet\);/(void)0;/'
arm held-invalid-as-valid  "held_height" jni_transaction.c \
    's/if \(a\.held && a\.heldValid\) r = /if (a.held) r = /'
arm no-wallet-as-not-held  "held_height" jni_transaction.c \
    's/if \(!g_wallet \|\| !jtxid\) return HELD_HEIGHT_UNKNOWN;/if (!g_wallet || !jtxid) return HELD_HEIGHT_NOT_HELD;/'
arm held-already-as-taken  "register_answers" jni_transaction.c \
    's/answer = tookOwn \? REGISTER_SEND_TAKEN : REGISTER_SEND_HELD_ALREADY;/answer = REGISTER_SEND_TAKEN;/'
arm reservation-kept       "register_reservation" jni_transaction.c \
    's/(their coins are not left reserved[^\n]*\n)\s*coin_reservation_release\(tx->txHash\);\n/$1/'
arm refusal-left-standing  "stale_refusal" jni_transaction.c \
    's/_publishResultForgetRefusal\(txidHex\);(\s*\/\* an earlier try)/(void)0;$1/'
# The publish entries' own clearing of a stale refusal (the comment after each call tells the two apart from
# registerSend's, and the next comment tells them from each other), and the verdicts it must leave alone.
arm flood-refusal-standing "stale_refusal_flood" jni_transaction.c \
    's/_publishResultForgetRefusal\(txidHex\);([^\n]*\n\n    \/\* Publish )/(void)0;$1/'
arm stem-refusal-standing  "stale_refusal_stem" jni_transaction.c \
    's/_publishResultForgetRefusal\(txidHex\);([^\n]*\n\n    \/\* Heap ctx)/(void)0;$1/'
arm forget-any-verdict     "delivered_verdict" jni_transaction.c \
    's/(strncmp\(g_publishResults\[i\]\.txid, txid, 64\) == 0) && g_publishResults\[i\]\.error == EPERM/$1/'
# _corePublishRefuses refusing more than the core does: everything not held as valid (every scenario that publishes
# a sweep to an external address), and everything while the history is off.
arm refuse-not-held-valid  "stale_refusal_flood stale_refusal_stem publish_foreign_sweep" jni_transaction.c \
    's/return !BRWalletSendGatePublishAllows\(g_wallet, tx, NULL\);/return !BRWalletSendGateForTx(g_wallet, tx).heldValid;/'
arm refuse-history-off     "republish_history_off" jni_transaction.c \
    's/return !BRWalletSendGatePublishAllows\(g_wallet, tx, NULL\);/return !BRWalletSendGatePublishAllows(g_wallet, tx, NULL) || !BRWalletHistoryComplete(g_wallet);/'
arm core-refusal-as-txid   "publish_core_refused" - -DPUBLISH_CORE_REFUSAL_UNFIXED=1
arm not-taken-as-not-own   "register_not_taken"   - -DWALLET_SPEND_NOT_TAKEN_UNFIXED=1
# PR 7, parents first: the core's own "each send alone" (the sweep before the rule), a chain nobody could list sent
# alone, what this pass published already, a send the wallet holds only as invalid, the group's wait, and no wallet.
arm group-send-alone       "stranded_group stranded_long" - -DSTRANDED_ANCESTORS_UNFIXED
arm group-unlisted-alone   "stranded_long" jni_transaction.c \
    's/(unlisted = t && [^\n]*heldValid;)/$1 if (unlisted) { chain[chainCount++] = h; unlisted = 0; }/'
arm group-planned-ignored  "stranded_group" jni_transaction.c \
    's/(return NULL; \}\n\s*)planCount\+\+;/$1(void)0;/'
arm group-invalid-taken    "stranded_group" jni_transaction.c \
    's/(unlisted = t && t->blockHeight == TX_UNCONFIRMED) && BRWalletSendGateForTx\(g_wallet, t\)\.heldValid;/$1;/'
arm group-wait-lost        "stranded_group" jni_transaction.c \
    's/plan\[i - 1\]\.waitAfter \? 1 : 0/0/'
arm group-no-wallet        "stranded_group" jni_transaction.c \
    's/if \(!g_wallet \|\| UInt256IsZero\(h\) \|\| before < 0/if (UInt256IsZero(h) || before < 0/'
arm group-plan-too-small   "!stranded_long" jni_transaction.c \
    's/size_t cap = \(size_t\)before \+ BR_STRANDED_GROUP_MAX/size_t cap = BR_STRANDED_GROUP_MAX/'
arm group-plan-leaked      "~stranded_group ~stranded_long" jni_transaction.c \
    's/    free\(plan\);\n    return arr;/    return arr;/'
# The tip after a rescan: the manager's cache read as it is, and the correction kept after there is news.
arm rescan-tip-cached      "rescan_tip rescan_tip_swap" jni_peer.c \
    's/if \(real < cached\) \{/if (0) {/'
arm rescan-tip-kept        "rescan_tip" jni_peer.c \
    's/if \(stale\) atomic_store_explicit\(&g_tipStale, 0, memory_order_relaxed\);/(void)0;/'
arm rescan-tip-no-mark      "rescan_tip rescan_tip_swap" jni_peer.c \
    's/if \(g_wallet\) mark = BRWalletVerifiedMark\(g_wallet\);/(void)0;/'
arm rescan-tip-unguarded    "!rescan_tip_swap" jni_peer.c \
    's/if \(WALLET_TRY_READ\(\)\) \{\n(.*?)pthread_rwlock_unlock\(&g_walletRwLock\);/if (1) {\n$1/s'
arm swap-does-nothing     "swap_download_peer" jni_peer.c \
    's/jboolean dropped = \(g_peerManager && BRPeerManagerSwapDownloadPeer\(g_peerManager\)\) \? JNI_TRUE : JNI_FALSE;/jboolean dropped = JNI_FALSE;/'
arm recheck-always-asked   "recheck_answers" jni_transaction.c \
    's/return \(jint\)_applyServerHeight\(h, blockHeight, 0, "recheckServerHeight"\);/(void)_applyServerHeight(h, blockHeight, 0, "recheckServerHeight"); return SERVER_HEIGHT_RECHECKING;/'
wait_builds

FAIL=0
run() {   # $1 bin, $2 scenario, $3 leak checking (0/1) -> prints pass | fail | san
    local out rc
    out="$(ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0 detect_leaks=$3" timeout 120 "$1" "$2" 2>&1)"; rc=$?
    if grep -Eq "$SAN_RE" <<<"$out"; then echo san; grep -E "$SAN_RE" <<<"$out" | head -3 >&2; return; fi
    if [ $rc -eq 0 ] && grep -q "^RESULT $2 pass$" <<<"$out"; then echo pass; else echo fail; grep "FAIL:" <<<"$out" >&2; fi
}

echo "=== the shipped bridge: every scenario passes ==="
for s in "${SCENARIOS[@]}"; do
    r="$(run "$BUILD_DIR/shipped" "$s" 1)"
    [ "$r" = pass ] && echo "  [shipped $s] pass" || { echo "  [shipped $s] GATE FAILURE: $r"; FAIL=1; }
    r="$(run "$BUILD_DIR/shipped32" "$s" 0)"
    [ "$r" = pass ] && echo "  [shipped32 $s] pass" || { echo "  [shipped32 $s] GATE FAILURE: $r"; FAIL=1; }
done

echo "=== red-before-green: each arm fails exactly its scenarios ==="
for i in "${!ARMS[@]}"; do
    name="${ARMS[$i]}"; fails="${ARM_FAILS[$i]}"; red=0
    for s in "${SCENARIOS[@]}"; do
        leaks=0; [[ "$fails" == *" ~$s "* ]] && leaks=1
        r="$(run "$BUILD_DIR/$name" "$s" "$leaks" 2>/dev/null)"
        if [[ "$fails" == *" !$s "* || "$fails" == *" ~$s "* ]]; then
            if [ "$r" = san ]; then red=$((red + 1)); else echo "  [$name $s] GATE FAILURE: expected the sanitizer, got $r"; FAIL=1; fi
        elif [[ "$fails" == *" $s "* ]]; then
            if [ "$r" = fail ]; then red=$((red + 1)); else echo "  [$name $s] GATE FAILURE: expected fail, got $r"; FAIL=1; fi
        elif [ "$r" != pass ]; then
            echo "  [$name $s] GATE FAILURE: expected pass, got $r"; FAIL=1
        fi
    done
    echo "  [$name] failed $red scenario(s) (${fails# }), passed the rest"
done

[ $FAIL -eq 0 ] && echo "ALL PASS: send_order_bridge_kat" && exit 0
echo "FAIL: send_order_bridge_kat"; exit 1
