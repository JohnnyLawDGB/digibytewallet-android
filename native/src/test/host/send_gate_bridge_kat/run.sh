#!/usr/bin/env bash
# Host KAT: the Android bridge's layers of the send gate (TX-QUEUE PR 4, design 5.2 "Where the gate is
# enforced"). send_gate_kat checks the core; nothing there can see whether the bridge asks it. This reads
# the bridge source, as tx_publish_ownership_kat does, and fails when a layer is missing:
#
#   G2  _registerWalletCopy registers in the own-send mode (BR_WALLET_REGISTER_OWN_SEND), and only in it.
#       In the trusted mode the gate does not see the send at all.
#   G2  _ownSendGateRefused reads the core's verdict (BRWalletSendGateForTx) and answers from it.
#   G2  every function of the bridge that hands a transaction to the publisher (BRPeerManagerPublishTx,
#       BRPeerManagerStemPublishTx) registers it, then asks _ownSendGateRefused, then publishes; the
#       refusal block records the refusal for Kotlin (EPERM), frees the transaction and returns. There are
#       exactly two such functions (publishTransaction, publishTransactionStem); a third must be added here.
#       registerSend (the send order's register step) asks the same verdict after the same registration, and
#       publishes nothing; a send of the wallet's coin that the wallet did not take is refused there
#       (REGISTER_SEND_NOT_DONE, wallet_spend_not_taken), never answered REGISTER_SEND_NOT_OWN ("not own:
#       publish") -- PR 343 final review. Its answers are the names of send_answers.h, never bare numbers, and
#       "taken now" is told from "held already" by the registration's own answer (g_registerTookOwn).
#   G3  each publish entry also asks _corePublishRefuses after _ownSendGateRefused and before the publish, and
#       reports that refusal the same way (EPERM, tx released, NULL, STEM_GATE_REFUSED from the stem entry): a
#       send the wallet holds as invalid passes the bridge's own test and is refused by the core's publish,
#       which used to come back as a txid and as "stemmed" (PR 343 final review). send_order_bridge_kat drives
#       the natives for all of these answers; this suite holds the shape.
#   5.6 the DigiDollar signer (signApprovedDigiDollar) signs and nothing else: it neither registers nor
#       publishes, so its bytes take the send order like every other send (saved before they are published).
#       It signs through seed_sign_transaction (G1, seed_snapshot) and reads the seed no other way. Until
#       this was split, sendApprovedDigiDollar registered and published in one call, before any save.
#   D7  placeInFlightSend (the load of an over-limit wallet's in-flight record, design 5.6 rule 3) registers in
#       the trusted mode and only in it: it is a load of a send this wallet signed, not a new send, and the gate
#       would refuse it (the history is off at every start of that wallet). It publishes nothing and reads no seed.
#   G1  seed_sign_transaction refuses before it reads the seed: no wallet, or the gate's signer check says no.
#   G1  the recovery signers' gate (signed_spend_gate.h, production branch) asks the signer check before it
#       claims a coin, and wallet_signed_spend_gate refuses with no wallet loaded (signed_spend_gate skips
#       the wallet's checks for NULL, which the host tests of the claim use).
#
# ==== RED-BEFORE-GREEN =======================================================
# The checks run first on the real sources (must PASS), then on one mutated copy per layer (each MUST
# FAIL, and must fail on the layer it removes): a check that passes a reverted layer is blind. The
# mutations are the reverts measured in the review of PR 4 (register mode back to TRUSTED, the verdict
# always "not refused", G1 removed from both signer exits) and the ones that review found next to them
# (G1 failing open with no wallet, the refusal reported as a bare null).
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
BRIDGE="${SEND_GATE_BRIDGE_DIR:-$REPO_ROOT/native/src/main/jni/bridge}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
export LC_ALL=C

for f in jni_transaction.c jni_wallet.c signed_spend_gate.h; do
    [ -f "$BRIDGE/$f" ] || { echo "GATE FAILED: $BRIDGE/$f not found: moved or renamed, and this check would observe nothing"; exit 1; }
done

ID='[A-Za-z_][A-Za-z0-9_]*'
SP='[[:space:]]*'

# Drops /* */ and // comments; keeps the quotes of string and character literals, not their contents.
strip_c() {
    awk 'BEGIN { st = 0 }
    {
        line = $0; out = ""; n = length(line); i = 1
        while (i <= n) {
            c = substr(line, i, 1); d = substr(line, i, 2)
            if (st == 1) { if (d == "*/") { st = 0; out = out " "; i += 2 } else i++; continue }
            if (st == 2 || st == 3) {
                if (c == "\\") { i += 2; continue }
                if ((st == 2 && c == "\"") || (st == 3 && c == "\047")) { st = 0; out = out c }
                i++; continue
            }
            if (d == "/*") { st = 1; i += 2; continue }
            if (d == "//") break
            if (c == "\"") st = 2; else if (c == "\047") st = 3
            out = out c; i++
        }
        if (st != 1) st = 0
        print out
    }'
}
flatten() { tr '\n\t' '  ' | sed -E 's/ +/ /g'; }
count()   { grep -oE -- "$1" <<<"$2" | wc -l | tr -d ' '; }
first()   { grep -obE -- "$1" <<<"$2" | head -n 1 | cut -d: -f1; }
# $1 = stripped file text, $2 = awk regex of the definition line. Prints through the column-0 close.
fn_of()   { awk -v re="$2" '! f && $0 ~ re && $0 !~ /;[[:space:]]*$/ { f = 1 } f { print } f && /^}/ { exit }' <<<"$1"; }
# The text of the block that opens at the first "{" at or after byte offset $2 of $1, through its "}".
block_at() {
    awk -v off="$2" '{ d = 0; s = 0
        for (i = off + 1; i <= length($0); i++) { c = substr($0, i, 1)
            if (c == "{") { if (!s) s = i; d++ } else if (c == "}") { d--; if (s && d == 0) { print substr($0, s, i - s + 1); exit } } } }' <<<"$1"
}

# Runs every check over the sources in directory $1. Prints one line per failure; returns the count.
check_sources() {
    local dir="$1" fails=0 TX WL HDR F at reg gate pub blk n name entries core
    fail() { echo "    FAIL [$1] $2"; fails=$((fails + 1)); }
    TX="$(strip_c < "$dir/jni_transaction.c")"
    WL="$(strip_c < "$dir/jni_wallet.c")"
    HDR="$(strip_c < "$dir/signed_spend_gate.h")"

    # [register-mode] the one registration of a send is the own-send mode.
    F="$(fn_of "$TX" '^static void _registerWalletCopy[[:space:]]*[(]' | flatten)"
    if [ -z "$F" ]; then fail register-mode "_registerWalletCopy not found: the scanner is blind"
    else
        [ "$(count 'BRWalletRegisterTransaction' "$F")" = 1 ] ||
            fail register-mode "_registerWalletCopy must make exactly one registration"
        grep -Eq -- "BRWalletRegisterTransactionOutcome$SP\($SP""g_wallet$SP,$SP$ID$SP,$SP""BR_WALLET_REGISTER_OWN_SEND$SP," <<<"$F" ||
            fail register-mode "_registerWalletCopy does not register in BR_WALLET_REGISTER_OWN_SEND (the gate would not see the send)"
        ! grep -Eq 'BR_WALLET_REGISTER_(TRUSTED|CHECKED|UNPROVEN)' <<<"$F" ||
            fail register-mode "_registerWalletCopy names another registration mode"
        # "taken by this call" is the outcome of this call's registration, and off on every earlier return.
        grep -Eq -- "\{${SP}g_registerTookOwn$SP=${SP}0$SP;" <<<"$F" ||
            fail register-mode "_registerWalletCopy does not start with g_registerTookOwn = 0"
        grep -Eq -- "g_registerTookOwn$SP=$SP\($SP$ID$SP==${SP}BR_WALLET_REGISTER_KEPT$SP\)$SP;" <<<"$F" ||
            fail register-mode "_registerWalletCopy does not set g_registerTookOwn from the registration's outcome (BR_WALLET_REGISTER_KEPT)"
    fi

    # [verdict] _ownSendGateRefused answers from the core's verdict, and from nothing else.
    F="$(fn_of "$TX" '^static int _ownSendGateRefused[[:space:]]*[(]' | flatten)"
    if [ -z "$F" ]; then fail verdict "_ownSendGateRefused not found: the scanner is blind"
    else
        grep -Eq -- "($ID)$SP=$SP""BRWalletSendGateForTx$SP\($SP""g_wallet$SP,$SP$ID$SP\)$SP;" <<<"$F" ||
            fail verdict "_ownSendGateRefused does not ask BRWalletSendGateForTx(g_wallet, tx)"
        [ "$(count '\<return\>' "$F")" = 1 ] || fail verdict "_ownSendGateRefused must have one return"
        grep -Eq -- "return$SP!$SP$ID$SP\\.${SP}held$SP&&$SP$ID$SP\\.${SP}verdict$SP!=$SP""BR_SEND_GATE_TX_MAY_START$SP;" <<<"$F" ||
            fail verdict "_ownSendGateRefused must return !a.held && a.verdict != BR_SEND_GATE_TX_MAY_START"
    fi

    # [publish] every function that hands a transaction to the publisher: register, ask, then publish.
    entries=""
    for name in $(grep -oE "^([A-Za-z_][A-Za-z0-9_ *]*[[:space:]*])?$ID[[:space:]]*[(]" <<<"$TX" | sed -E "s/[[:space:]]*[(]\$//; s/.*[[:space:]*]//" | sort -u); do
        F="$(fn_of "$TX" "^([A-Za-z_][A-Za-z0-9_ *]*[[:space:]*])?$name[[:space:]]*[(]" | flatten)"
        grep -Eq 'BRPeerManager(Stem)?PublishTx' <<<"$F" || continue
        entries="$entries $name"
        reg="$(first "_registerWalletCopy$SP\($SP$ID$SP\)$SP;" "$F")"
        gate="$(first "if$SP\($SP""_ownSendGateRefused$SP\($SP$ID$SP\)$SP\)$SP\{" "$F")"
        pub="$(first 'BRPeerManager(Stem)?PublishTx' "$F")"
        if [ -z "$reg" ] || [ -z "$gate" ]; then
            fail publish "$name publishes without registering and then asking _ownSendGateRefused"; continue
        fi
        [ "$(count '_ownSendGateRefused' "$F")" = 1 ] || fail publish "$name must ask _ownSendGateRefused exactly once"
        [ "$reg" -lt "$gate" ] && [ "$gate" -lt "$pub" ] ||
            fail publish "$name must register, then ask the verdict, then publish (offsets $reg, $gate, $pub)"
        blk="$(block_at "$F" "$gate")"
        grep -Eq '\<return\>' <<<"$blk" || fail publish "$name's refusal does not return (it would go on to publish)"
        grep -Eq 'BRTransactionFree' <<<"$blk" || fail publish "$name's refusal does not free the transaction"
        grep -Eq -- "_publishResultRecord$SP\($SP$ID$SP,$SP""EPERM$SP\)" <<<"$blk" ||
            fail publish "$name's refusal is not reported to Kotlin (no EPERM record): a bare null reads as any failure"
        if grep -Eq 'stemmedOut' <<<"$F"; then
            grep -Eq 'STEM_GATE_REFUSED' <<<"$blk" ||
                fail publish "$name's refusal does not say so in stemmedOut: the caller would flood it"
        fi
        # G3: the core's own refusal (a send held as invalid) is asked here too, and reported the same way.
        core="$(first "if$SP\($SP""_corePublishRefuses$SP\($SP$ID$SP\)$SP\)$SP\{" "$F")"
        if [ -z "$core" ]; then
            fail core-refusal "$name does not ask _corePublishRefuses: the core's refusal would come back as a txid"; continue
        fi
        [ "$(count '_corePublishRefuses' "$F")" = 1 ] || fail core-refusal "$name must ask _corePublishRefuses exactly once"
        [ "$gate" -lt "$core" ] && [ "$core" -lt "$pub" ] ||
            fail core-refusal "$name must ask _ownSendGateRefused, then _corePublishRefuses, then publish (offsets $gate, $core, $pub)"
        blk="$(block_at "$F" "$core")"
        grep -Eq '\<return\>' <<<"$blk" || fail core-refusal "$name's core refusal does not return (it would go on to publish)"
        grep -Eq 'BRTransactionFree' <<<"$blk" || fail core-refusal "$name's core refusal does not free the transaction"
        grep -Eq -- "_publishResultRecord$SP\($SP$ID$SP,$SP""EPERM$SP\)" <<<"$blk" ||
            fail core-refusal "$name's core refusal is not recorded for Kotlin (no EPERM)"
        if grep -Eq 'stemmedOut' <<<"$F"; then
            grep -Eq 'STEM_GATE_REFUSED' <<<"$blk" ||
                fail core-refusal "$name's core refusal does not say so in stemmedOut: Kotlin would read \"stemmed\" and arm an embargo"
        fi
    done
    # [core-refusal] the helper asks the core's own rule, and nothing else, in the shipped branch.
    F="$(fn_of "$TX" '^static int _corePublishRefuses[[:space:]]*[(]' | flatten)"
    if [ -z "$F" ]; then fail core-refusal "_corePublishRefuses not found: the scanner is blind"
    else
        grep -Eq -- "#else return$SP!$SP""BRWalletSendGatePublishAllows$SP\($SP""g_wallet$SP,$SP""tx$SP,$SP""NULL$SP\)$SP;" <<<"$F" ||
            fail core-refusal "_corePublishRefuses does not answer !BRWalletSendGatePublishAllows(g_wallet, tx, NULL)"
    fi
    n="$(wc -w <<<"$entries")"
    [ "$n" = 2 ] || fail publish "expected 2 publish entry points, found $n ($entries): a new one must be listed in this KAT"
    for f in "$dir"/*.c; do
        case "$(basename "$f")" in jni_transaction.c) continue ;; esac
        ! <<<"$(strip_c < "$f")" grep -Eq 'BRPeerManager(Stem)?PublishTx' ||
            fail publish "$(basename "$f") hands a transaction to the publisher; only jni_transaction.c may"
    done

    # [register-send] the send order's register step asks the same verdict, and publishes nothing.
    F="$(fn_of "$TX" '^NativeBridge_registerSend[[:space:]]*[(]' | flatten)"
    if [ -z "$F" ]; then fail register-send "NativeBridge_registerSend not found"
    else
        reg="$(first "_registerWalletCopy$SP\($SP$ID$SP\)$SP;" "$F")"
        gate="$(first "if$SP\($SP""_ownSendGateRefused$SP\($SP$ID$SP\)$SP\)" "$F")"
        [ -n "$reg" ] && [ -n "$gate" ] && [ "$reg" -lt "$gate" ] ||
            fail register-send "registerSend must register and then ask _ownSendGateRefused"
        ! grep -Eq 'BRPeerManager(Stem)?PublishTx' <<<"$F" || fail register-send "registerSend must not publish"
        # review 9: "held" is held as one of the wallet's OWN (wallet_holds_own.h); a kept non-wallet record is answer 2
        ! grep -Eq 'BRWalletTransactionForHash' <<<"$F" ||
            fail register-send "registerSend reads \"held\" from BRWalletTransactionForHash (a kept non-wallet record would answer HELD)"
        grep -Eq "wallet_holds_own$SP\($SP""g_wallet$SP,$SP""tx$SP\)" <<<"$F" ||
            fail register-send "registerSend does not answer \"held\" from wallet_holds_own"
        # PR 343 final review: a send of the wallet's coin the wallet did not take is refused (NOT_DONE), never
        # answered NOT_OWN (published with nothing of it saved). Asked after "held?", before the NOT_OWN answer.
        at="$(first "else${SP}if$SP\($SP""wallet_spend_not_taken$SP\($SP""g_wallet$SP,$SP""tx$SP\)$SP\)$SP\{" "$F")"
        n="$(first "wallet_holds_own$SP\(" "$F")"
        gate="$(first "answer$SP=${SP}REGISTER_SEND_NOT_OWN$SP;" "$F")"
        if [ -z "$at" ]; then fail register-send "registerSend does not refuse a send of the wallet's coin it did not take (wallet_spend_not_taken): it would answer 2, publish unsaved"
        elif [ -z "$n" ] || [ -z "$gate" ] || [ "$n" -gt "$at" ] || [ "$at" -gt "$gate" ]; then
            fail register-send "registerSend must ask wallet_spend_not_taken after wallet_holds_own and before answering REGISTER_SEND_NOT_OWN"
        else
            blk="$(block_at "$F" "$at")"
            grep -Eq -- "answer$SP=${SP}REGISTER_SEND_NOT_DONE$SP;" <<<"$blk" ||
                fail register-send "registerSend's not-taken branch does not answer REGISTER_SEND_NOT_DONE (refused, nothing published)"
            [ "$(count "answer$SP=" "$blk")" = 1 ] || fail register-send "registerSend's not-taken branch must set one answer"
        fi
        # "taken now" or "held already" is the registration's own answer, read right after it (never a later lookup).
        grep -Eq -- "_registerWalletCopy$SP\($SP""tx$SP\)$SP;${SP}coin_reservation_release$SP\($SP""tx$SP->${SP}txHash$SP\)$SP;${SP}int tookOwn$SP=${SP}g_registerTookOwn$SP;" <<<"$F" ||
            fail register-send "registerSend does not read g_registerTookOwn right after its registration"
        grep -Eq -- "answer$SP=${SP}tookOwn$SP\?${SP}REGISTER_SEND_TAKEN$SP:${SP}REGISTER_SEND_HELD_ALREADY$SP;" <<<"$F" ||
            fail register-send "registerSend does not tell \"taken now\" from \"held already\" (a caller would take back a send it did not put there)"
        ! grep -Eq "(answer$SP=|return)$SP-?[0-9]+$SP;" <<<"$F" ||
            fail register-send "registerSend answers a bare number: its answers are the names of send_answers.h"
    fi

    # [dd-sign-only] the DigiDollar signer signs and returns the bytes: no registration, no publish.
    F="$(fn_of "$TX" '^NativeBridge_signApprovedDigiDollar[[:space:]]*[(]' | flatten)"
    if [ -z "$F" ]; then fail dd-sign-only "NativeBridge_signApprovedDigiDollar not found: the scanner is blind"
    else
        [ "$(count "seed_sign_transaction$SP\(" "$F")" = 1 ] ||
            fail dd-sign-only "signApprovedDigiDollar must sign exactly once, through seed_sign_transaction (G1)"
        ! grep -Eq 'seed_snapshot|g_seed|BRWalletSignTransaction' <<<"$F" ||
            fail dd-sign-only "signApprovedDigiDollar reads the seed or signs past seed_sign_transaction"
        ! grep -Eq '_registerWalletCopy|BRWalletRegisterTransaction' <<<"$F" ||
            fail dd-sign-only "signApprovedDigiDollar registers the transfer: it would be held before the send order saves"
        ! grep -Eq 'BRPeerManager(Stem)?PublishTx|g_peerManager' <<<"$F" ||
            fail dd-sign-only "signApprovedDigiDollar publishes or reaches the peer manager: only the send order publishes"
        grep -Eq 'NewByteArray' <<<"$F" || fail dd-sign-only "signApprovedDigiDollar does not hand the signed bytes back"
    fi
    ! grep -Eq "^[^;]*\<NativeBridge_sendApprovedDigiDollar$SP\(" <<<"$TX" ||
        fail dd-sign-only "NativeBridge_sendApprovedDigiDollar (sign and publish in one call) is back"

    # [place] D7: the in-flight record is placed by a plain (trusted) registration, never published.
    F="$(fn_of "$TX" '^NativeBridge_placeInFlightSend[[:space:]]*[(]' | flatten)"
    if [ -z "$F" ]; then fail place "NativeBridge_placeInFlightSend not found: the scanner is blind"
    else
        [ "$(count 'BRWalletRegisterTransaction' "$F")" = 1 ] || fail place "placeInFlightSend must make exactly one registration"
        grep -Eq -- "BRWalletRegisterTransactionOutcome$SP\($SP""g_wallet$SP,$SP$ID$SP,$SP""BR_WALLET_REGISTER_TRUSTED$SP," <<<"$F" ||
            fail place "placeInFlightSend does not register in BR_WALLET_REGISTER_TRUSTED"
        ! grep -Eq '_registerWalletCopy|BR_WALLET_REGISTER_(OWN_SEND|CHECKED|UNPROVEN)' <<<"$F" ||
            fail place "placeInFlightSend registers in another mode (the own-send mode would be refused: the history is off)"
        ! grep -Eq 'BRPeerManager(Stem)?PublishTx|seed_' <<<"$F" || fail place "placeInFlightSend publishes or reads the seed"
        grep -Eq -- "if$SP\($SP!$SP""BRWalletRegisterOutcomeHeld$SP\($SP$ID$SP\)$SP\)$SP""BRTransactionFree" <<<"$F" ||
            fail place "placeInFlightSend does not release the transaction exactly when the wallet did not take it"
        # review 9: "placed" is held as one of the wallet's OWN (wallet_holds_own.h), before and after the registration
        ! grep -Eq 'BRWalletTransactionForHash' <<<"$F" ||
            fail place "placeInFlightSend reads \"placed\" from BRWalletTransactionForHash (a kept non-wallet record would read as placed)"
        [ "$(count "wallet_holds_own$SP\(" "$F")" = 2 ] ||
            fail place "placeInFlightSend must ask wallet_holds_own twice (placed already? placed now?)"
        grep -Eq "jint${SP}answer$SP=${SP}wallet_holds_own$SP\(" <<<"$F" ||
            fail place "placeInFlightSend's answer is not wallet_holds_own's"
    fi

    # [signer] G1 in seed_sign_transaction, before the seed is read; no wallet refuses.
    F="$(fn_of "$WL" '^int seed_sign_transaction[[:space:]]*[(]' | flatten)"
    if [ -z "$F" ]; then fail signer "seed_sign_transaction not found: the scanner is blind"
    else
        at="$(first "if$SP\($SP!$SP""wallet$SP\\|\\|$SP!$SP""BRWalletSendGateSignerAllows$SP\($SP""wallet$SP,$SP""tx$SP\)$SP\)" "$F")"
        n="$(first 'seed_snapshot' "$F")"
        if [ -z "$at" ]; then fail signer "seed_sign_transaction does not refuse on (!wallet || !BRWalletSendGateSignerAllows(wallet, tx))"
        elif [ -z "$n" ] || [ "$at" -gt "$n" ]; then fail signer "seed_sign_transaction reads the seed before G1"
        else
            grep -Eq "return${SP}0$SP;" <<<"$(block_at "$F" "$at")" || fail signer "seed_sign_transaction's G1 does not return 0"
        fi
    fi

    # [recovery] G1 in the recovery signers' gate, before the claim; no wallet refuses in the wrapper.
    F="$(fn_of "$HDR" '^static inline int signed_spend_gate[[:space:]]*[(]')"
    F="$(awk '/^#[[:space:]]*else/ { f = 1; next } /^#[[:space:]]*endif/ { f = 0 } f' <<<"$F" | flatten)"
    at="$(first "!$SP""BRWalletSendGateSignerAllows$SP\($SP""wallet$SP,$SP""tx$SP\)$SP\)$SP""return${SP}0$SP;" "$F")"
    n="$(first 'coin_reservation_claim' "$F")"
    if [ -z "$at" ]; then fail recovery "signed_spend_gate's production branch does not refuse on !BRWalletSendGateSignerAllows(wallet, tx)"
    elif [ -z "$n" ] || [ "$at" -gt "$n" ]; then fail recovery "signed_spend_gate claims a coin before G1"
    fi
    F="$(fn_of "$WL" '^int wallet_signed_spend_gate[[:space:]]*[(]' | flatten)"
    at="$(first "if$SP\($SP!$SP""g_wallet$SP\)$SP\{" "$F")"
    n="$(first "signed_spend_gate$SP\($SP""g_wallet" "$F")"
    if [ -z "$at" ] || [ -z "$n" ] || [ "$at" -gt "$n" ]; then
        fail recovery "wallet_signed_spend_gate does not refuse with no wallet before signed_spend_gate(g_wallet, ...)"
    else
        grep -Eq "return${SP}0$SP;" <<<"$(block_at "$F" "$at")" || fail recovery "wallet_signed_spend_gate's no-wallet check does not return 0"
    fi
    return "$fails"
}

echo "=== [1] the bridge as it is: every layer present ==="
out="$(check_sources "$BRIDGE")"; rc=$?
if [ "$rc" -ne 0 ]; then echo "GATE FAILED: the shipped bridge lacks a layer of the send gate:"; echo "$out"; exit 1; fi
echo "  PASS"

# ---- red-before-green: one mutated copy per layer ----
# mutate <label> <expected check> <file> <perl substitution>. The copy must fail, on the expected check.
red_fail=0
mutate() {
    local label="$1" expect="$2" file="$3" expr="$4" d="$WORK/$1"
    mkdir -p "$d"; cp "$BRIDGE"/*.c "$BRIDGE"/*.h "$d"/
    perl -0pi -e "$expr" "$d/$file"
    if cmp -s "$BRIDGE/$file" "$d/$file"; then
        echo "  RED $label: the mutation changed nothing in $file (the source moved): this arm proves nothing"; red_fail=1; return
    fi
    local o; o="$(check_sources "$d")"
    if [ $? -eq 0 ]; then
        echo "  RED $label: PASSED on the reverted layer: the check is blind to it"; red_fail=1
    elif ! grep -q "FAIL \[$expect\]" <<<"$o"; then
        echo "  RED $label: failed, but not on [$expect]:"; echo "$o"; red_fail=1
    else
        echo "  RED $label: fails as it must: $(grep "FAIL \[$expect\]" <<<"$o" | head -n 1 | sed 's/^ *//')"
    fi
}
echo "=== [2] red-before-green: each layer reverted must fail ==="
mutate trusted-mode     register-mode jni_transaction.c 's/BR_WALLET_REGISTER_OWN_SEND, &held/BR_WALLET_REGISTER_TRUSTED, &held/'
mutate verdict-off      verdict       jni_transaction.c 's/return !a\.held && a\.verdict != BR_SEND_GATE_TX_MAY_START;/return 0;/'
mutate publish-no-ask   publish       jni_transaction.c 's/if \(_ownSendGateRefused\(tx\)\) \{\n        LOGW\("publishTransaction: /if (0) {\n        LOGW("publishTransaction: /'
mutate stem-no-ask      publish       jni_transaction.c 's/if \(_ownSendGateRefused\(tx\)\) \{\n        LOGW\("publishTransactionStem: /if (0) {\n        LOGW("publishTransactionStem: /'
mutate dd-registers     dd-sign-only  jni_transaction.c 's/(NativeBridge_signApprovedDigiDollar\(JNIEnv[^\0]*?)(    size_t signedLen = BRTransactionSerialize)/$1    _registerWalletCopy(tx);\n$2/'
mutate dd-publishes     dd-sign-only  jni_transaction.c 's/(NativeBridge_signApprovedDigiDollar\(JNIEnv[^\0]*?)(    size_t signedLen = BRTransactionSerialize)/$1    BRPeerManagerPublishTx(g_peerManager, BRTransactionCopy(tx), NULL, NULL);\n$2/'
mutate dd-own-seed      dd-sign-only  jni_transaction.c 's/(NativeBridge_signApprovedDigiDollar\(JNIEnv[^\0]*?)int signedOk = seed_sign_transaction\(g_wallet, tx, 0\);/$1uint8_t s[64]; seed_snapshot(s); int signedOk = seed_sign_transaction(g_wallet, tx, 0);/'
mutate bare-null        publish       jni_transaction.c 's/(LOGW\("publishTransaction: the send gate refused[^\n]*\n)\s*_publishResultRecord\(txidHex, EPERM\);[^\n]*\n/$1/'
mutate stem-floods      publish       jni_transaction.c 's/jint refusedFlag = STEM_GATE_REFUSED;\n(\s*\/\*[^\n]*\n)?\s*\(\*env\)->SetIntArrayRegion\(env, stemmedOut, 0, 1, &refusedFlag\);\n//'
mutate register-no-ask  register-send jni_transaction.c 's/(registerSend[^\0]*?)if \(_ownSendGateRefused\(tx\)\)/$1if (0)/'
mutate place-own-send   place         jni_transaction.c 's/BRWalletRegisterTransactionOutcome\(g_wallet, tx, BR_WALLET_REGISTER_TRUSTED, &held\);/BRWalletRegisterTransactionOutcome(g_wallet, tx, BR_WALLET_REGISTER_OWN_SEND, &held);/'
mutate place-publishes  place         jni_transaction.c 's/(NativeBridge_placeInFlightSend\(JNIEnv[^\0]*?)(    jint answer = )/$1    BRPeerManagerPublishTx(g_peerManager, BRTransactionCopy(tx), NULL, NULL);\n$2/'
mutate place-for-hash   place         jni_transaction.c 's/jint answer = wallet_holds_own\(g_wallet, probe\) \? 0 : 1;/jint answer = BRWalletTransactionForHash(g_wallet, probe->txHash) ? 0 : 1;/'
mutate place-early-hash place         jni_transaction.c 's/if \(wallet_holds_own\(g_wallet, tx\)\) \{ BRTransactionFree\(tx\); return 0; \}/if (BRWalletTransactionForHash(g_wallet, tx->txHash)) { BRTransactionFree(tx); return 0; }/'
mutate not-taken-publish register-send jni_transaction.c 's/\} else if \(wallet_spend_not_taken\(g_wallet, tx\)\) \{/} else if (0) {/'
mutate not-taken-answer2  register-send jni_transaction.c 's/(the wallet did not take it; refused, not published",\n[^\n]*\n\s*)answer = REGISTER_SEND_NOT_DONE;/$1answer = REGISTER_SEND_NOT_OWN;/'
mutate held-already-taken register-send jni_transaction.c 's/answer = tookOwn \? REGISTER_SEND_TAKEN : REGISTER_SEND_HELD_ALREADY;/answer = REGISTER_SEND_TAKEN;/'
mutate took-by-lookup     register-mode jni_transaction.c 's/g_registerTookOwn = \(held == BR_WALLET_REGISTER_KEPT\);/g_registerTookOwn = 1;/'
mutate core-no-ask        core-refusal  jni_transaction.c 's/if \(_corePublishRefuses\(tx\)\) \{   \/\* held, but the core.s publish would refuse it \(G3\): say so/if (0) {   \/* held, but the core would refuse it: say so/'
mutate core-stem-no-ask   core-refusal  jni_transaction.c 's/if \(_corePublishRefuses\(tx\)\) \{   \/\* held, but the core.s stem would refuse it/if (0) {   \/* held, but the core would refuse it/'
mutate core-stem-stemmed  core-refusal  jni_transaction.c 's/jint coreRefusedFlag = STEM_GATE_REFUSED;/jint coreRefusedFlag = 1;/'
mutate core-always-allows core-refusal  jni_transaction.c 's/return !BRWalletSendGatePublishAllows\(g_wallet, tx, NULL\);/return 0;/'
mutate register-for-hash register-send jni_transaction.c 's/\} else if \(wallet_holds_own\(g_wallet, tx\)\) \{/} else if (BRWalletTransactionForHash(g_wallet, tx->txHash)) {/'
mutate signer-no-g1     signer        jni_wallet.c      's/if \(!wallet \|\| !BRWalletSendGateSignerAllows\(wallet, tx\)\)/if (0)/'
mutate signer-fail-open signer        jni_wallet.c      's/if \(!wallet \|\| !BRWalletSendGateSignerAllows\(wallet, tx\)\)/if (wallet \&\& !BRWalletSendGateSignerAllows(wallet, tx))/'
mutate recovery-no-g1   recovery      signed_spend_gate.h 's/\n[^\n]*BRWalletSendGateSignerAllows[^\n]*return 0;//'
mutate recovery-null    recovery      jni_wallet.c      's/(int wallet_signed_spend_gate[^\0]*?)if \(!g_wallet\) \{/$1if (0) {/'
if [ "$red_fail" -ne 0 ]; then echo "GATE FAILED: a reverted layer was not caught (see above)"; exit 1; fi

echo "ALL PASS: send_gate_bridge_kat"
