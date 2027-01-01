#!/usr/bin/env bash
#
# phrase_key_kat — the Komodo Wallet (AtomicDEX) phrase key (KOMODO-PHRASE): what it is, where it may be used, and
# that the recovery signers sign with it. See phrase_key_kat_main.c for the cases.
#
#   VECTORS  the core's vectors/phrase-key/independent.txt is what independent.py prints, and independent.py stops
#            unless its keys match what Komodo's own tests state for the same phrases.
#   GREEN    every case passes (ASan + UBSan), and every signed transaction passes verify_sweep.py, which shares no
#            code with the core.
#   RED      -DPHRASE_KEY_UNFIXED=<bit>: each arm must fail exactly the cases named for it below.
#   SOURCE   the phrase, its copies and the key are wiped in the core and in the bridge, and nothing logs them.
#
# CORE_DIR may be set to run against another core checkout. Exit code 0 = gate held, 1 = it did not.
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="${CORE_DIR:-$REPO_ROOT/native/src/main/jni/digibytewallet-core}"
BRIDGE_DIR="$REPO_ROOT/native/src/main/jni/bridge"
HOST_JNI="$SCRIPT_DIR/../derivation_profiles_kat/host_jni"
BUILD_DIR="$(mktemp -d)"; trap 'rm -rf "$BUILD_DIR"' EXIT
FAIL=0; gate_fail() { echo "GATE FAILURE: $*"; FAIL=1; }
CC="${CC:-clang}"
export ASAN_OPTIONS="halt_on_error=1 abort_on_error=1 symbolize=0" UBSAN_OPTIONS="halt_on_error=1"
VEC="$CORE_DIR/vectors/phrase-key"
for f in "$CORE_DIR/BRPhraseKey.h" "$VEC/independent.py" "$VEC/independent.txt"; do
    [ -s "$f" ] || { echo "GATE FAILURE: $f is missing"; exit 1; }
done

echo "--- VECTORS ---"
if python3 -I "$VEC/independent.py" > "$BUILD_DIR/v.txt" && cmp -s "$BUILD_DIR/v.txt" "$VEC/independent.txt"; then
    echo "  independent.txt is current and agrees with Komodo's published values"
else gate_fail "independent.py does not reproduce independent.txt (or Komodo's values)"; fi

# The mainnet trial's phrase and address maker, against the same vectors.
CORE_DIR="$CORE_DIR" python3 -I "$REPO_ROOT/scripts/komodo-trial.py" --self-test || gate_fail "scripts/komodo-trial.py --self-test"

shopt -s nullglob
SRCS=("$CORE_DIR"/BR{BIP32Sequence,BIP39Mnemonic,Key,Address,Base58,Bech32,Crypto,Network,Set,Transaction,DigiDollar,DigiAsset,Wallet,WalletFilterElements}.c
      "$CORE_DIR"/crypto/{groestl,skein,qubit,odocrypt}.c "$CORE_DIR"/crypto/sha3/*.c)
SAN=(-g -fsanitize=address,undefined -fno-sanitize-recover=undefined -fno-omit-frame-pointer)
INC=(-I "$HOST_JNI" -I "$BRIDGE_DIR" -I "$CORE_DIR" -I "$CORE_DIR/secp256k1/include")
OBJS=()
for s in "${SRCS[@]}"; do
    o="$BUILD_DIR/$(echo "${s#"$CORE_DIR"/}" | tr '/' '_').o"; OBJS+=("$o")
    "$CC" -w -include stdint.h "${SAN[@]}" "${INC[@]}" -c "$s" -o "$o" || { echo "GATE FAILURE: $s did not compile"; exit 1; }
done
build() { "$CC" -w -include stdint.h "${SAN[@]}" "${@:2}" "${INC[@]}" "$SCRIPT_DIR/phrase_key_kat_main.c" "$BRIDGE_DIR/jni_derive.c" \
              "${OBJS[@]}" -lm -lpthread -o "$1" || { echo "GATE FAILURE: $1 did not compile"; exit 1; }; }

ALL=(key public_key addr_d addr_dgb1 exact_string refusals secret seed_paths no_wif caller_bytes dd_fee_keys
     sign_p2pkh sign_p2wpkh sign_mixed sign_asset)
# $1 name, $2 cases that must fail ("" = none), rest: defines
arm() {
    local name="$1" red="$2" out rc c; shift 2
    build "$BUILD_DIR/$name" "$@"
    out="$(timeout -k 5 300 "$BUILD_DIR/$name" "$VEC/independent.txt" 2>&1)"; rc=$?
    <<<"$out" grep -Eq 'AddressSanitizer|LeakSanitizer|runtime error:' && { gate_fail "[$name] sanitizer report"; <<<"$out" grep -E 'Sanitizer|runtime error' | head -3; }
    for c in "${ALL[@]}"; do
        if [[ " $red " == *" $c "* ]]; then <<<"$out" grep -q "^RESULT $c fail$" || gate_fail "[$name] $c did not fail"
        else <<<"$out" grep -q "^RESULT $c pass$" || { gate_fail "[$name] $c did not pass"; <<<"$out" grep "^FAIL: $c" | head -3; }; fi
    done
    if [ -z "$red" ]; then
        [ $rc -eq 0 ] || gate_fail "[$name] exit $rc"
        <<<"$out" grep -E '^(DEST|COIN|TX) ' | python3 -I "$SCRIPT_DIR/verify_sweep.py" || gate_fail "[$name] the independent verifier refused a transaction"
        [ "$(<<<"$out" grep -c '^TX ')" -eq 4 ] || gate_fail "[$name] not four signed transactions"
    else [ $rc -ne 0 ] || gate_fail "[$name] exited 0"; echo "  [$name] failed exactly: $red"; fi
}
KEYED="public_key addr_d addr_dgb1 sign_p2pkh sign_p2wpkh sign_mixed sign_asset"
echo "--- COMPARISON ARMS ---"
arm red_head "key $KEYED" -DPHRASE_KEY_UNFIXED=1
arm red_tail "key $KEYED" -DPHRASE_KEY_UNFIXED=2
arm red_order "key $KEYED" -DPHRASE_KEY_UNFIXED=4
arm red_uncompressed "$KEYED" -DPHRASE_KEY_UNFIXED=8
arm red_formats "addr_dgb1" -DPHRASE_KEY_UNFIXED=16
echo "--- SHIPPED ---"
arm green ""

echo "--- SOURCE ---"
body() { awk -v f="$2" '$0 ~ "(^|[ _*])" f "\\(" && !/;[ ]*$/ && !/^[ ]*(\/\/|\*)/ {on=1} on {print} on && /^}/ {exit}' "$1"; }
need() { local b; b="$(body "$1" "$2")"; [ -n "$b" ] || { gate_fail "$2 not found in $1"; return; }
         <<<"$b" grep -qF -- "$3" || gate_fail "$2 no longer does: $3"; }
need "$CORE_DIR/BRPhraseKey.h" BRPhraseKeyFromPhrase 'mem_clean(md, sizeof(md))'
need "$CORE_DIR/BRPhraseKey.h" BRRecoveryInputKey 'mem_clean(&s, sizeof(s))'
for w in 'secure_zero(phrase, sizeof(phrase))' 'secure_zero(pass, sizeof(pass))' 'secure_zero(secret, sizeof(secret))'; do
    need "$BRIDGE_DIR/jni_derive.c" NativeBridge_recoverySecretFromPhrase "$w"
done
need "$BRIDGE_DIR/jni_seed_buffer.h" seed_buffer_release 'seed_buffer_wipe(sb->bytes, SEED_BUFFER_SECRET_LEN)'
MAKER="$(body "$BRIDGE_DIR/jni_derive.c" NativeBridge_recoverySecretFromPhrase)"
<<<"$MAKER" grep -Eq 'LOG[A-Z]\(|printf' && gate_fail "recoverySecretFromPhrase logs"
grep -Eq 'printf|_log|LOG[A-Z]\(' "$CORE_DIR/BRPhraseKey.h" && gate_fail "BRPhraseKey.h logs"
[ $FAIL -eq 0 ] && { echo "PASS: phrase_key_kat"; exit 0; }
echo "FAIL: phrase_key_kat"; exit 1
