#!/usr/bin/env bash
# scripts/test-helpers/self-test.sh  (run as: ./scripts/pre-publish-test.sh --self-test)
#
# The suite's own red arm. No emulator, no adb server: the assertion helpers are fed canned
# UI dumps (self-test-dumps/, captured from the app and redacted; the two restore-date-*.xml,
# restore-source.xml and no-lock-notice-old.xml are written by hand from the screen's source, not
# captured) and a stub `adb`.
#
# Every helper is checked in BOTH directions: true on the screen it names, and false on a
# screen where the scenario's subject has failed. A helper that cannot say "no" would let its
# scenario pass on any screen, which is what the suite this replaced did.

set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$HERE/../.." && pwd)"
DUMPS="$HERE/self-test-dumps"
WORK="$(mktemp -d -t prepub-selftest-XXXXXX)"
trap 'rm -rf "$WORK"' EXIT

SERIAL="emulator-5554"
PACKAGE="app.aroundtheblock.wallet.debug"
SUITE_LOG="$WORK/suite.log"
# The self-test runs under an OPEN umask on purpose: the helpers that must keep a file private
# have to do so themselves, not lean on the caller's umask.
umask 022
source "$HERE/device.sh"
source "$HERE/emulator-setup.sh"
source "$HERE/report.sh"
UI_DUMP_DIR="$(ui_dump_dir_create)" || { echo "cannot create the UI dump directory"; exit 1; }
UI_DUMP_FILE="$UI_DUMP_DIR/ui.xml"
trap 'rm -rf "$WORK" "$UI_DUMP_DIR"' EXIT
source "$HERE/test-scenarios.sh"

CHECKS=0; FAILED=0
ok()  { CHECKS=$((CHECKS + 1)); printf '  ok    %s\n' "$1"; }
bad() { CHECKS=$((CHECKS + 1)); FAILED=$((FAILED + 1)); printf '  WRONG %s\n' "$1"; }

use() { cp "$DUMPS/$1.xml" "$UI_DUMP_FILE"; }
# variant <dump> <sed expression> — the same screen with one thing changed.
variant() { sed "$2" "$DUMPS/$1.xml" > "$UI_DUMP_FILE"; }

# yes <description> <helper...>: the helper must succeed.  no: it must fail.
yes() { local d="$1"; shift; if "$@" > /dev/null 2>&1; then ok "$d"; else bad "$d (expected true)"; fi; }
no()  { local d="$1"; shift; if "$@" > /dev/null 2>&1; then bad "$d (expected FAIL, the helper accepted it)"; else ok "$d"; fi; }
prints() { local d="$1" want="$2" got; shift 2; got="$("$@" 2>/dev/null)"; if [[ "$got" == "$want" ]]; then ok "$d"; else bad "$d (got '$got', want '$want')"; fi; }

echo "=== Pre-publish suite self-test (no emulator) ==="

echo "A: first onboarding screen"
use onboarding;   yes "onboarding screen is recognised" screen_is_onboarding
use unlock;       no  "unlock screen is not onboarding" screen_is_onboarding
use wallet-home;  no  "wallet screen is not onboarding" screen_is_onboarding
variant onboarding 's/Create New Wallet/Create Wallet/'
                  no  "onboarding without its 'Create New Wallet' button fails" screen_is_onboarding

echo "A/B: the Security screen's 'Wallet key' line"
use security-tied;     yes "tied key reads as bound" screen_wallet_key_bound
use security-not-tied; no  "untied key does NOT read as bound" screen_wallet_key_bound
use security-not-tied; yes "no-lock key reads as no-lock" screen_wallet_key_no_lock
use security-tied;     no  "tied key does NOT read as no-lock" screen_wallet_key_no_lock
use wallet-home;       no  "a screen with no 'Wallet key' line fails" screen_wallet_key_bound
variant security-tied 's/Tied to this phone’s screen lock/Not tied yet: it will be tied to your screen lock the next time the app starts and opens the wallet/'
                       no  "'Not tied yet' does NOT read as bound" screen_wallet_key_bound

echo "A: the no-screen-lock warning, and the notice an older build shows"
use no-lock-warning;    yes "the warning is recognised" screen_is_lock_warning
                        no  "the warning is not the older notice" screen_is_old_lock_notice
                        no  "the warning over the home is not the wallet screen" screen_is_wallet
use no-lock-notice-old; yes "the older notice is recognised" screen_is_old_lock_notice
                        no  "the older notice is NOT the warning" screen_is_lock_warning
use wallet-home;        no  "the wallet screen is not the warning" screen_is_lock_warning
variant no-lock-warning 's/text="Set a screen lock"/text=""/'
                        no  "the warning without its 'Set a screen lock' button fails" screen_is_lock_warning
variant no-lock-warning 's/text="Not now"/text=""/'
                        no  "the warning without its 'Not now' button fails" screen_is_lock_warning
# Which build is installed is read from its APK.
python3 - "$WORK" "$T_NOLOCK_WARN_TITLE" "$T_NOLOCK_OLD_TITLE" <<'PY'
import sys, zipfile
work, new, old = sys.argv[1:]
for name, table in (("warns.apk", (old + new).encode()), ("warns16.apk", new.encode("utf-16-le")), ("older.apk", old.encode())):
    with zipfile.ZipFile(f"{work}/{name}", "w") as z:
        z.writestr("resources.arsc", b"\x02\x00\x0c\x00" + table)
PY
yes "an APK with the warning's title is a build that warns" apk_warns_no_lock "$WORK/warns.apk"
yes "the same with a UTF-16 string table" apk_warns_no_lock "$WORK/warns16.apk"
no  "an APK with only the older notice is not" apk_warns_no_lock "$WORK/older.apk"
yes "an APK that cannot be read counts as one that warns (A then fails without it)" apk_warns_no_lock "$WORK/absent.apk"

# advance_to_wallet against a scripted device. Each argument is one dump, the last repeats; the
# presses are the texts on the controls pressed. $PID is the app's process.
run_advance() (
    SEQ=("$@"); N=-1; PRESSED=""; : "${PID:=100}"
    sleep() { command sleep 0.05; }; focused_window() { echo "$PACKAGE/x"; }; app_pid() { echo "$PID"; }
    ui_dump() { [[ $((N + 1)) -lt ${#SEQ[@]} ]] && N=$((N + 1)); use "${SEQ[$N]}"; }
    ui_tap() { local last="${*: -1}"; ui_center "$@" > /dev/null || return 1; PRESSED+="[$last]"; }
    SEEN_NO_LOCK_WARNING=0; SEEN_OLD_LOCK_NOTICE=0
    "${STEP:-advance_to_wallet}" 5; rc=$?
    echo "rc=$rc pressed=$PRESSED warned=$SEEN_NO_LOCK_WARNING old=$SEEN_OLD_LOCK_NOTICE dumps=$((N + 1))"
)
advance_is() { local d="$1" want="$2" got; shift 2; got="$(run_advance "$@")"; if [[ "$got" == $want ]]; then ok "$d"; else bad "$d (got '$got')"; fi; }
DEVICE_LOCK_SET=0; NO_LOCK_WARNING_WAIT=2; NO_LOCK_WARNING_DONE_PID=""; APP_WARNS_NO_LOCK=1
advance_is "a home that shows before the warning is waited on; the warning gets 'Not now'" \
    "rc=0 pressed=\[Not now\] warned=1 old=0 dumps=5" wallet-home wallet-home wallet-home no-lock-warning wallet-home
advance_is "the warning at setup, before the home, is answered once and not waited for again" \
    "rc=0 pressed=\[Not now\] warned=1 old=0 dumps=2" no-lock-warning wallet-home
advance_is "a warning that never comes: the home is reached, and 'warned' stays 0" \
    "rc=0 pressed= warned=0 old=0 dumps=1" wallet-home
NO_LOCK_WARNING_DONE_PID=100
advance_is "a process already warned is not waited on" "rc=0 pressed= warned=0 old=0 dumps=1" wallet-home no-lock-warning
PID=200 advance_is "a new process owes the warning again" \
    "rc=0 pressed=\[Not now\] warned=1 old=0 dumps=3" wallet-home no-lock-warning wallet-home
PID=200 STEP=goto_wallet_home advance_is "goto_wallet_home does not return under a warning about to come" \
    "rc=0 pressed=\[Not now\] warned=1 *" wallet-home no-lock-warning wallet-home
NO_LOCK_WARNING_DONE_PID=""; DEVICE_LOCK_SET=1
advance_is "with a screen lock set the home is enough" "rc=0 pressed= warned=0 old=0 dumps=1" wallet-home no-lock-warning
DEVICE_LOCK_SET=0; APP_WARNS_NO_LOCK=0
advance_is "an older build's notice gets 'I understand', and nothing is waited for after it" \
    "rc=0 pressed=\[I understand\] warned=0 old=1 dumps=2" no-lock-notice-old wallet-home no-lock-warning
APP_WARNS_NO_LOCK=1; NO_LOCK_WARNING_WAIT=30

# The scenario's verdict, with the device steps stubbed. $1: seen at setup; $2: seen at the restart;
# $3: the build warns (1), or shows only the older notice (0), which $1 then stands for.
run_A() (
    SETUP="$1"; RESTART="$2"; WARNS="$3"; RELAUNCHED=0; APK_PATH=x
    fresh_install() { APP_WARNS_NO_LOCK="$WARNS"; }; launch_app() { :; }; app_unhealthy() { return 1; }
    ui_wait_for() { return 0; }; read_wallet_key_status() { echo "$T_SEC_KEY_NO_LOCK."; }
    create_wallet() { if [[ "$WARNS" == 1 ]]; then SEEN_NO_LOCK_WARNING="$SETUP"; else SEEN_OLD_LOCK_NOTICE="$SETUP"; fi; }
    relaunch_app() { RELAUNCHED=1; }; unlock_app() { [[ "$RESTART" == 1 ]] && SEEN_NO_LOCK_WARNING=1; return 0; }
    test_A; echo "restarted=$RELAUNCHED result=$RESULT reason=$REASON"
)
OUT="$(run_A 1 1 1)"
if [[ "$OUT" == "restarted=1 result=PASS reason=" ]]; then ok "A passes when the warning comes at setup and again after a cold restart"; else bad "test_A warned twice: $OUT"; fi
OUT="$(run_A 0 1 1)"
if [[ "$OUT" == *"result=FAIL reason=the no-screen-lock warning ('$T_NOLOCK_WARN_TITLE') was not shown at setup"* ]]; then ok "A FAILS when the warning is not shown at setup"; else bad "test_A not warned at setup: $OUT"; fi
OUT="$(run_A 1 0 1)"
if [[ "$OUT" == "restarted=1 result=FAIL reason="*"was not shown after a cold restart"* ]]; then ok "A FAILS when a cold restart does not warn again (a notice shown once)"; else bad "test_A not warned at the restart: $OUT"; fi
OUT="$(run_A 1 0 0)"
if [[ "$OUT" == *"result=FAIL reason=the no-screen-lock warning"*"was not shown at setup"* ]]; then ok "A FAILS on a build that shows only the older notice"; else bad "test_A on a build without the warning: $OUT"; fi

echo "C: after an upgrade"
use unlock;      yes "unlock screen is recognised" screen_is_unlock
use onboarding;  no  "onboarding (the wallet is gone) is not the unlock screen" screen_is_unlock

echo "D: wallet screen and receive address"
use wallet-home;          yes "wallet screen is recognised" screen_is_wallet
use wallet-home-syncing;  yes "wallet screen is recognised while connected" screen_is_wallet
use unlock;               no  "unlock screen is not the wallet screen" screen_is_wallet
use receive;              no  "Receive screen is not the wallet screen" screen_is_wallet
use send-refused-insufficient; no "the Send failure sheet is not the wallet screen" screen_is_wallet
use receive;              yes "Receive screen yields an address" screen_receive_address
use wallet-home;          no  "wallet screen yields no receive address" screen_receive_address
ADDR="$(use receive; screen_receive_address)"
variant receive "s/$ADDR/Address unavailable/"
                          no  "'Address unavailable' is not an address" screen_receive_address
variant receive "s/$ADDR/DsvYFDAyGDMbhs7ZVtvFSHwmRGAoyZLYPo/"
                          no  "a non-bech32 string is not accepted as the SegWit address" screen_receive_address
use verify-ok;            yes "verification success is recognised" screen_verify_passed
use verify-retry;         no  "'Let's try again' is not a verification success" screen_verify_passed

echo "E: restored address comparison"
EXPECTED="$(expected_restore_address)"
if [[ "$EXPECTED" =~ ^dgb1q[a-z0-9]{38}$ ]]; then ok "expected address is read from the committed KAT ($EXPECTED)"; else bad "no pinned address in $ADDRESS_VECTOR_FILE"; fi
variant receive "s/$ADDR/$EXPECTED/"
prints "the pinned address on screen compares equal" "$EXPECTED" screen_receive_address
use receive
if [[ "$(screen_receive_address)" != "$EXPECTED" ]]; then ok "another wallet's address does NOT equal the pinned one"; else bad "a different address compared equal"; fi

echo "E: the phrase-entry screen's word fields (a notice above the grid pushes two below the fold)"
use restore-phrase-entry
prints "the screen holds 12 word fields, on it or not" "12" phrase_field_count
yes "field 1 is found by its number label" phrase_field_xy 1
yes "field 10, the last one on screen, is found" phrase_field_xy 10
no  "field 11 is below the fold and is NOT reported as on screen" phrase_field_xy 11
no  "field 12 is below the fold and is NOT reported as on screen" phrase_field_xy 12
if [[ "$(phrase_field_xy 2)" != "$(phrase_field_xy 1)" && "$(phrase_field_xy 3)" != "$(phrase_field_xy 1)" ]]; then ok "fields 1, 2 and 3 are different places"; else bad "two different fields were reported at one place"; fi
use wallet-home; no "the wallet screen has no word field 1" phrase_field_xy 1

echo "E: the restore's question (Where is this phrase from?)"
use restore-source
yes "the question and its four answers are recognised" screen_is_phrase_source
yes "the app's own answer is found after the app's name" ui_center --contains "$T_RESTORE_SOURCE_OWN"
no  "the app's own answer is not the whole label" ui_center "$T_RESTORE_SOURCE_OWN"
variant restore-source 's/text="Where is this phrase from?"/text=""/'
no  "the four answers without the question's title are not the question" screen_is_phrase_source
variant restore-source 's/text="Not sure"/text=""/'
no  "a question with an answer missing fails" screen_is_phrase_source
variant restore-source 's/ or the DigiByte app//'
no  "a question without the app's own answer fails" screen_is_phrase_source
use restore-phrase-entry; no "the phrase-entry screen is not the question" screen_is_phrase_source
use restore-date-years;   no "the wallet-age screen is not the question" screen_is_phrase_source
# The answer step presses the app's own answer, then Continue; it refuses a screen that is not the question.
run_answer() (
    PRESSED=""; use "$1"
    sleep() { :; }; ui_scroll_to() { :; }
    ui_tap() { local last="${*: -1}"; ui_center "$@" > /dev/null || return 1; PRESSED+="[$last]"; }
    answer_phrase_source; echo "rc=$? pressed=$PRESSED err=$FLOW_ERROR"
)
OUT="$(run_answer restore-source)"
if [[ "$OUT" == "rc=0 pressed=[$T_RESTORE_SOURCE_OWN][$T_CONTINUE] err=" ]]; then ok "the question is answered as the app's own phrase, then Continue"; else bad "answer_phrase_source: $OUT"; fi
OUT="$(run_answer restore-date-years)"
if [[ "$OUT" == "rc=1 pressed= err=the question '$T_RESTORE_SOURCE' does not offer its four answers" ]]; then ok "the answer step FAILS on a screen that is not the question"; else bad "answer_phrase_source on another screen: $OUT"; fi

OUT="$(
    PRESSED=""; use restore-source
    sleep() { :; }; ui_scroll_to() { :; }
    ui_tap() { local last="${*: -1}"; ui_center "$@" > /dev/null || return 1; PRESSED+="[$last]"; }
    answer_phrase_source coinomi; echo "rc=$? pressed=$PRESSED err=$FLOW_ERROR"
)"
if [[ "$OUT" == "rc=0 pressed=[$T_RESTORE_SOURCE_COINOMI][$T_CONTINUE] err=" ]]; then ok "scenario I answers the question 'Coinomi', then Continue"; else bad "answer_phrase_source coinomi: $OUT"; fi
OUT="$(
    sleep() { :; }; ui_scroll_to() { :; }; ui_tap() { return 0; }; use restore-source
    answer_phrase_source holdfast; echo "rc=$? err=$FLOW_ERROR"
)"
if [[ "$OUT" == "rc=1 err=unknown answer 'holdfast'"* ]]; then ok "an answer the step does not know is refused, nothing pressed"; else bad "answer_phrase_source with an unknown answer: $OUT"; fi

echo "E: the wallet-age screen (a year, then a quarter of it)"
use restore-date-years
yes "the latest year is found" screen_latest_year
prints "the latest year is the newest card, not a range under one" "2026" screen_latest_year
no  "before a year is pressed no quarter is offered" screen_offers_quarters 2026
use restore-date-quarters
yes "the pressed year's whole-year choice and quarters are recognised" screen_offers_quarters 2026
prints "the latest quarter offered is the last one listed" "Oct – Dec 2026" screen_latest_quarter 2026
yes "a quarter row can be pressed" ui_center "Oct – Dec 2026"
no  "another year's quarters are NOT offered" screen_offers_quarters 2025
prints "the year card is still found with the quarters open" "2026" screen_latest_year
variant restore-date-quarters 's/Any time in 2026//'
no  "quarters without the whole-year choice fail" screen_offers_quarters 2026
variant restore-date-quarters 's/\(Jan – Mar\|Apr – Jun\|Jul – Sep\|Oct – Dec\) 2026//g'
no  "a year that opens no quarter fails" screen_offers_quarters 2026
use restore-phrase-entry
no  "the phrase-entry screen offers no year" screen_latest_year
# The restore itself presses the year, then the quarter. The steps before and after are stubbed.
run_restore() (
    PRESSED=""; SHOWN="${1:-restore-date-quarters}"
    sleep() { :; }; enter_phrase() { :; }; ui_wait() { :; }; ui_scroll_to() { :; }; ui_dump() { :; }
    # The wait for the question shows it; the one after its answer shows the wallet-age screen.
    QUESTION="${2:-restore-source}"
    ui_wait_any() {
        case "$*" in
            *"$T_RESTORE_SOURCE"*) use "$QUESTION"; printf '%s\n' "$T_RESTORE_SOURCE" ;;
            *) use restore-date-years; printf '%s\n' "$T_RESTORE_DATE" ;;
        esac
    }
    ui_wait_for() { shift; "$@"; }
    ui_tap() { local last="${*: -1}"; PRESSED+="[$last]"; [[ "$last" == 2026 ]] && use "$SHOWN"; return 0; }
    app_has_focus() { :; }; ui_has() { case "$*" in *"$T_PIN_SET"*) return 0;; *"$T_RESTORE_BAD_PHRASE"*) return 1;; esac; python3 "$UIDUMP" has "$UI_DUMP_FILE" "$@"; }
    set_app_pin() { :; }; advance_to_wallet() { :; }
    restore_wallet "x"; echo "rc=$? pressed=$PRESSED err=$FLOW_ERROR"
)
OUT="$(run_restore)"
if [[ "$OUT" == "rc=0 pressed="*"[$T_RESTORE_SOURCE_OWN][$T_CONTINUE][2026][Oct – Dec 2026][$T_RESTORE_START] err=" ]]; then ok "restore_wallet answers the question, then presses the year, its latest quarter, then Start"; else bad "restore_wallet: $OUT"; fi
OUT="$(run_restore restore-date-quarters restore-phrase-entry)"
if [[ "$OUT" == "rc=1 "*"err=the question '$T_RESTORE_SOURCE' does not offer its four answers" && "$OUT" != *"[2026]"* ]]; then ok "restore_wallet FAILS, pressing no date, when the question does not show its answers"; else bad "restore_wallet with no question: $OUT"; fi
OUT="$(run_restore restore-date-years)"
if [[ "$OUT" == "rc=1 "*"err=pressing 2026 offered no quarter of it" ]]; then ok "restore_wallet FAILS when the year opens no quarters"; else bad "restore_wallet with no quarters: $OUT"; fi

echo "F: peers and block height"
use wallet-home-syncing
prints "peer count is read from the status line" "8" screen_peer_count
prints "block height is read from the status line" "24602838" screen_block_height
variant wallet-home-syncing 's/Connected · 8 peers · Block 24,602,838[^"]*/Connecting…/'
no "a status line with no peers yields no peer count" screen_peer_count
no "a status line with no block yields no height" screen_block_height
variant wallet-home-syncing 's/Connected · 8 peers · Block 24,602,838[^"]*/Disconnected · 0 peers/'
prints "0 peers is read as 0, which F fails on" "0" screen_peer_count
use unlock; no "the lock screen yields no peer count" screen_peer_count

echo "G: when Review may be pressed"
use send-form-ready; yes "the filled form with no notice above the button is ready" screen_review_settled
for notice in "$T_SEND_WAIT_HISTORY. You can send when it has finished." "$T_SEND_WAIT_SYNC: your full balance is still being recovered." "$T_SEND_NO_PEERS yet"; do
    variant send-form-ready "s/text=\"Confirms in ~15 seconds\"/text=\"$notice\"/"
    no "with '${notice%%.*}' above it the button is about to move" screen_review_settled
done
use wallet-home; no "a screen without the button is not ready" screen_review_settled
echo "G: what kept the send shut"
gate="text=\"$T_SEND_WAIT_HISTORY.\""
variant send-form-ready "s/text=\"Confirms in ~15 seconds\"/$gate/"
yes "the gate's notice alone: the sync is over, the gate is what refuses" screen_send_shut_by_gate_only
for banner in "$T_SEND_WAIT_SYNC: your full balance is still being recovered." "$T_SEND_NO_PEERS yet"; do
    variant send-form-ready "s/text=\"Confirms in ~15 seconds\"/$gate/; s/text=\"$T_SEND_TITLE\"/text=\"$banner\"/"
    no "with '${banner%%:*}' too, the sync is not over" screen_send_shut_by_gate_only
done
echo "G: the insufficient-funds refusal"
use send-refused-insufficient; yes "the insufficient-funds refusal is recognised" screen_send_refused_insufficient
use wallet-home;               no  "the wallet screen is not a refusal" screen_send_refused_insufficient
variant send-refused-insufficient 's/Your balance has to cover the network fee as well as the amount[^"]*/Your wallet could not reach any peers to publish this. Wait a moment and try again./'
                               no  "a refusal for another reason (broadcast) is NOT the insufficient-funds refusal" screen_send_refused_insufficient
variant send-refused-insufficient 's/Transaction not sent/Confirm Transaction/'
                               no  "a confirmation dialog is NOT a refusal" screen_send_refused_insufficient

echo "I: Coinomi-compatible sign-in (nothing is signed: both approval screens are denied)"
COINOMI_ADDR="$(expected_coinomi_digiscope_address)"; SHARED_ADDR="$(expected_shared_digiscope_address)"
prints "Coinomi's DigiScope address is read from digiid_core_kat" "DSsC7WWi7mgr4t7xEw9kmcZqgQq6YJjdri" expected_coinomi_digiscope_address
prints "the shared identity's address is read from digiid_core_kat" "DGAf4MmtdP6D6QY1KREaznT3DZwxeAkWyn" expected_shared_digiscope_address
use digiid-approval-coinomi
yes "the approval screen is recognised" screen_is_digiid_approval
prints "the approval screen's address is read from under 'Signs in as'" "$COINOMI_ADDR" screen_digiid_address
yes "a wallet restored as Coinomi shows Coinomi's address" screen_digiid_address_is "$COINOMI_ADDR"
no  "Coinomi's address is NOT the shared one" screen_digiid_address_is "$SHARED_ADDR"
use digiid-approval-shared
prints "with the switch off the shared address is read" "$SHARED_ADDR" screen_digiid_address
no  "the shared address is NOT Coinomi's (the wrong address FAILS)" screen_digiid_address_is "$COINOMI_ADDR"
variant digiid-approval-coinomi "s/$COINOMI_ADDR/Unlock the wallet to see the address/"
no  "the locked placeholder is not an address" screen_digiid_address
variant digiid-approval-coinomi "s/$COINOMI_ADDR/dgb1qcr8te4kr609gcawutmrza0j4xv80jy8zmfp6l0/"
no  "a bech32 address is not the P2PKH sign-in address" screen_digiid_address
variant digiid-approval-coinomi 's/text="Deny"/text=""/'
no  "an approval screen without Deny is not the approval screen" screen_is_digiid_approval
use wallet-home; no "the wallet screen is not the approval screen" screen_is_digiid_approval
use digiid-settings-on;  prints "the switch reads on" "on" screen_coinomi_switch
use digiid-settings-off; prints "the switch reads off" "off" screen_coinomi_switch
no  "an off switch does not read as on" screen_coinomi_switch_is on
variant digiid-settings-on 's/checkable="true"/checkable="false"/g'
no  "a row with no switch yields no state" screen_coinomi_switch
use wallet-home; no "the wallet screen has no Coinomi switch" screen_coinomi_switch
# The scenario's verdict, with the device steps stubbed and the canned approval screens shown.
run_I() (
    FIRST="$1"; SECOND="$2"; ANSWERED=""; PRESSED=""; APK_PATH=x
    sleep() { :; }; fresh_install() { :; }; launch_app() { :; }; app_unhealthy() { return 1; }
    restore_wallet() { ANSWERED="$2"; return 0; }
    open_digiid_request() { :; }; goto_wallet_home() { :; }; ui_dump() { :; }; ui_wait_gone() { :; }
    ui_wait_for() { shift; "$@"; }
    ui_tap() { local last="${*: -1}"; PRESSED+="[$last]"; }
    coinomi_signin_off() { use "$SECOND"; }
    use "$FIRST"
    test_I; echo "answered=$ANSWERED pressed=$PRESSED result=$RESULT reason=$REASON"
)
OUT="$(run_I digiid-approval-coinomi digiid-approval-shared)"
if [[ "$OUT" == "answered=coinomi pressed=[$T_DID_DENY][$T_DID_DENY] result=PASS reason=" ]]; then ok "I passes on Coinomi's address, then the shared one, pressing Deny both times and never Approve"; else bad "test_I on the right screens: $OUT"; fi
OUT="$(run_I digiid-approval-shared digiid-approval-shared)"
if [[ "$OUT" == *"result=FAIL reason=restored as 'coinomi', DigiScope's request signs in as $SHARED_ADDR, expected Coinomi's $COINOMI_ADDR" ]]; then ok "I FAILS when the Coinomi-restored wallet shows the wrong address"; else bad "test_I with the wrong first address: $OUT"; fi
OUT="$(run_I digiid-approval-coinomi digiid-approval-coinomi)"
if [[ "$OUT" == *"result=FAIL reason=with Coinomi-compatible sign-in off, DigiScope's request signs in as $COINOMI_ADDR"* ]]; then ok "I FAILS when turning the switch off leaves Coinomi's address"; else bad "test_I with the wrong second address: $OUT"; fi
OUT="$(PREPUB_SABOTAGE=I run_I digiid-approval-shared digiid-approval-shared)"
if [[ "$OUT" == "answered=own "*"result=FAIL"* ]]; then ok "PREPUB_SABOTAGE=I restores as this app's own phrase, and I then FAILS"; else bad "test_I sabotaged: $OUT"; fi
# Any tap or press that names Approve, by its variable or its text, in any helper form (#361 review).
if grep -v -E '^[[:space:]]*#' "$HERE/test-scenarios.sh" | grep -q -E '(ui_tap|ui_press[a-z_]*|input (tap|swipe))[^#]*(T_DID_APPROVE|[Aa]pprove)'; then bad "a scenario presses Approve on a Digi-ID request"; else ok "no scenario presses Approve on a Digi-ID request"; fi

echo "J: coins from another wallet app (the account trees; nothing is sent)"
T_WATCH_ON_SUB_EXAMPLE="0 DGB still on older addresses. Coins there move to this wallet's own addresses as you spend."
T_WATCH_LOOKING_SUB="The search is running. You can send when it finishes."
T_WATCH_OWED_SUB="The search for older coins has not run on this network. You cannot send until it has. Tap to run it."
# The canned screen is Settings scrolled to its Recovery rows, captured from a wallet restored as
# this app's own (the trees off: the row offers them). The other states are that screen with the
# row's two lines changed, as WatchAccountsSettingsRow draws them.
watch_variant() { variant settings-watch-offer "s|text=\"$T_WATCH_OFFER\"|text=\"$1\"|; s|text=\"$T_WATCH_OFFER_SUB\"|text=\"$2\"|"; }
use settings-watch-offer
prints "trees off: the row offers them" "offer" screen_watch_accounts_row
watch_variant "$T_WATCH_ON" "$T_WATCH_ON_SUB_EXAMPLE"
prints "trees on and searched: the row reads on" "on" screen_watch_accounts_row
watch_variant "$T_ACCOUNTS_SEARCH" "$T_WATCH_LOOKING_SUB"
prints "trees on, the search running: the row reads looking" "looking" screen_watch_accounts_row
watch_variant "$T_WATCH_OFFER" "$T_WATCH_OWED_SUB"
prints "the offer title over a warning is a warning, not the offer" "warn: $T_WATCH_OWED_SUB" screen_watch_accounts_row
variant settings-watch-offer "s|text=\"$T_WATCH_OFFER\"|text=\"\"|"
no  "Settings without the row (a created wallet) yields no row" screen_watch_accounts_row
yes "and that screen shows the '$T_SET_CAT_INFO' section, where the search for the row stops" ui_has "$T_SET_CAT_INFO"
use settings-watch-offer; yes "Settings scrolled to its Recovery rows is still Settings" screen_is_settings
use wallet-home; no "the wallet home is not Settings" screen_is_settings
use receive; no "the Receive screen is not Settings" screen_is_settings
use wallet-home; no "the wallet home is not the Settings row" screen_watch_accounts_row
variant wallet-home "s|text=\"DGB / USD\"|text=\"$T_ACCOUNTS_SEARCH\"|"
yes "(the wallet home with the search notice is still the wallet home)" screen_is_wallet
no  "the wallet home's search notice is NOT read as the Settings row" screen_watch_accounts_row
use receive
prints "Receive yields its address, whatever its type" "$ADDR" screen_receive_any_address
# The scenario's verdict, with the device steps stubbed: Receive and Settings are the canned screens.
run_J() (
    ROW="$1"; RECV="$2"; ANSWERED=""; APK_PATH=x; ACCOUNTS_TIMEOUT="${3:-$ACCOUNTS_TIMEOUT}"
    sleep() { :; }; fresh_install() { :; }; launch_app() { :; }; app_unhealthy() { return 1; }
    network_reachable() { return 0; }; goto_wallet_home() { :; }; ui_dump() { :; }; ui_key() { :; }
    ui_scroll_down() { :; }; ui_scroll_up() { :; }; ui_wait() { return 0; }; ui_wait_for() { shift; "$@"; }; log() { :; }
    restore_wallet() { ANSWERED="$2"; return 0; }
    ui_tap() {
        case "${*: -1}" in
            "$T_WALLET_RECEIVE") eval "$RECV" ;;
            "$T_NAV_SETTINGS") eval "$ROW" ;;
        esac
    }
    use wallet-home
    test_J; echo "answered=$ANSWERED result=$RESULT reason=$REASON"
)
# (%q: the line under the row holds an apostrophe.)
# The receive screen with the address the KAT pins for the test phrase (#366 review: J compares it, as E does).
PINNED_RECV="variant receive 's/$ADDR/$EXPECTED/'"
ON_ROW="watch_variant $(printf '%q %q' "$T_WATCH_ON" "$T_WATCH_ON_SUB_EXAMPLE")"
OUT="$(run_J "$ON_ROW" "$PINNED_RECV")"
if [[ "$OUT" == "answered=other result=PASS reason=" ]]; then ok "J passes on 'Another wallet', a dgb1 receive address and the row on"; else bad "test_J on the right screens: $OUT"; fi
OUT="$(run_J "$ON_ROW" "variant receive 's/$ADDR/DsvYFDAyGDMbhs7ZVtvFSHwmRGAoyZLYPo/'")"
if [[ "$OUT" == *"result=FAIL reason=restored as 'other', the Receive screen shows 'DsvYFDAyGDMbhs7ZVtvFSHwmRGAoyZLYPo', not the wallet's own dgb1… address" ]]; then ok "J FAILS when Receive shows a D… address"; else bad "test_J with a D… receive address: $OUT"; fi
OUT="$(run_J "$ON_ROW" "variant receive 's/$ADDR/SXbRMLqLgu9vFLh3zrLzC6bpKfiwXXyVnB/'")"
if [[ "$OUT" == *"result=FAIL reason="*"shows 'SXbRMLqLgu9vFLh3zrLzC6bpKfiwXXyVnB'"* ]]; then ok "J FAILS when Receive shows an S… address"; else bad "test_J with an S… receive address: $OUT"; fi
OUT="$(run_J "variant settings-watch-offer 's|text=\"$T_WATCH_OFFER\"|text=\"\"|'" "$PINNED_RECV")"
if [[ "$OUT" == *"result=FAIL reason=restored as 'other', Settings has no row about coins from another wallet app (no '$T_WATCH_ON')" ]]; then ok "J FAILS when the Settings row is absent"; else bad "test_J with no row: $OUT"; fi
OUT="$(run_J "use settings-watch-offer" "$PINNED_RECV")"
if [[ "$OUT" == *"result=FAIL reason=restored as 'other', Settings offers '$T_WATCH_OFFER': the account trees are off" ]]; then ok "J FAILS when the row offers the trees (they are off)"; else bad "test_J with the offer row: $OUT"; fi
OUT="$(run_J "watch_variant $(printf '%q %q' "$T_ACCOUNTS_SEARCH" "$T_WATCH_LOOKING_SUB")" "$PINNED_RECV" 0)"
if [[ "$OUT" == *"result=FAIL reason=the row did not read '$T_WATCH_ON' within 0 s of the restore (last: 'looking')" ]]; then ok "J FAILS when the search never reaches the tip in time"; else bad "test_J with the search still running: $OUT"; fi
OUT="$(PREPUB_SABOTAGE=J run_J "use settings-watch-offer" "$PINNED_RECV")"
if [[ "$OUT" == "answered=own result=FAIL"* ]]; then ok "PREPUB_SABOTAGE=J restores as this app's own phrase, and J then FAILS"; else bad "test_J sabotaged: $OUT"; fi

OUT="$(run_J "$ON_ROW" "use receive")"
if [[ "$OUT" == *"result=FAIL reason=restored as 'other', the Receive screen shows '$ADDR', not the pinned $EXPECTED" ]]; then ok "J FAILS when Receive shows another wallet's dgb1 address (not the pinned one)"; else bad "test_J with another dgb1 address: $OUT"; fi

echo "K: a restore with a screen lock"
# The scenario's verdict, with the device steps stubbed. $1: device-credential prompts answered
# during the restore; $2: the Receive screen; $3: the Security screen; $4: the restore's own error.
run_K() (
    PROMPTS="$1"; RECV="$2"; SEC="$3"; ERR="${4:-}"; ORDER=""; APK_PATH=x; DEVICE_LOCK_SET=0
    sleep() { :; }; log() { :; }; fresh_install() { :; }; launch_app() { ORDER+=" launch"; }; app_unhealthy() { return 1; }
    device_lock_set() { DEVICE_LOCK_SET=1; ORDER+=" lock"; }
    wait_auth_window_lapsed() { ORDER+=" lapse"; AUTH_WINDOW=300; }
    restore_wallet() {
        ORDER+=" restore"; [[ "$1" == "$TEST_MNEMONIC" ]] || ORDER+="(another phrase)"
        [[ -z "$ERR" ]] || { FLOW_ERROR="$ERR"; return 1; }
        [[ "$DEVICE_LOCK_SET" == 1 ]] && SEEN_CREDENTIAL_PROMPTS="$PROMPTS"; return 0
    }
    ui_wait_for() { return 0; }; credential_prompt_showing() { return 1; }
    read_receive_address() { eval "$RECV"; screen_receive_address; }
    read_wallet_key_status() { use "$SEC"; screen_wallet_key_status; }
    test_K; echo "order=$ORDER result=$RESULT reason=$REASON"
)
OUT="$(run_K 1 "$PINNED_RECV" security-tied)"
if [[ "$OUT" == "order= lock lapse launch restore result=PASS reason=" ]]; then ok "K passes on one prompt, the pinned address and a tied key, the window lapsed before the launch"; else bad "test_K on the right screens: $OUT"; fi
OUT="$(run_K 0 "$PINNED_RECV" security-tied)"
if [[ "$OUT" == *"result=FAIL reason=the restore showed 0 device-credential prompts"* ]]; then ok "K FAILS when no prompt came"; else bad "test_K with no prompt: $OUT"; fi
OUT="$(run_K 2 "$PINNED_RECV" security-tied)"
if [[ "$OUT" == *"result=FAIL reason=the restore showed 2 device-credential prompts"* ]]; then ok "K FAILS when the prompt came twice"; else bad "test_K with two prompts: $OUT"; fi
OUT="$(run_K 1 "use receive" security-tied)"
if [[ "$OUT" == *"result=FAIL reason=restored wallet's receive address is $ADDR, the KAT pins $EXPECTED" ]]; then ok "K FAILS when the wallet opens at another address"; else bad "test_K at another address: $OUT"; fi
OUT="$(run_K 1 "$PINNED_RECV" security-not-tied)"
if [[ "$OUT" == *"result=FAIL reason='$T_SEC_KEY' reads '$T_SEC_KEY_NO_LOCK"* ]]; then ok "K FAILS when Security says the key is not tied"; else bad "test_K with an untied key: $OUT"; fi
OUT="$(run_K 1 "$PINNED_RECV" security-tied "the device-credential prompt came before PIN setup")"
if [[ "$OUT" == *"result=FAIL reason="*"the device-credential prompt came before PIN setup" ]]; then ok "K FAILS when the restore itself fails"; else bad "test_K with a failed restore: $OUT"; fi
OUT="$(PREPUB_SABOTAGE=K run_K 1 "$PINNED_RECV" security-not-tied)"
if [[ "$OUT" == "order= launch restore result=FAIL"* ]]; then ok "PREPUB_SABOTAGE=K sets no screen lock, and K then FAILS"; else bad "test_K sabotaged: $OUT"; fi
# The order itself is restore_wallet's to see: after Start, a credential window before the PIN screen.
run_pin_order() (
    LOCKED="$1"; WINDOW="$2"; PINSCREEN="$3"; DEVICE_LOCK_SET="$LOCKED"
    sleep() { :; }; enter_phrase() { :; }; ui_wait() { :; }; ui_scroll_to() { :; }; ui_dump() { :; }; ui_tap() { :; }
    ui_wait_any() { case "$*" in *"$T_RESTORE_SOURCE"*) echo "$T_RESTORE_SOURCE" ;; *) echo "$T_RESTORE_DATE" ;; esac; }
    answer_phrase_source() { :; }; screen_latest_year() { echo 2026; }; screen_latest_quarter() { echo q; }; ui_wait_for() { :; }
    focused_window() { echo "$WINDOW"; }
    ui_has() { [[ "$*" == "$T_PIN_SET" && "$PINSCREEN" == 1 ]]; }
    set_app_pin() { echo -n "pin "; }; advance_to_wallet() { :; }
    restore_wallet x; echo "rc=$? err=$FLOW_ERROR"
)
OUT="$(run_pin_order 1 com.android.systemui/BiometricPrompt 0)"
if [[ "$OUT" == "rc=1 err=the device-credential prompt came before PIN setup"* ]]; then ok "a device-credential prompt before the PIN screen FAILS the restore"; else bad "restore_wallet with the prompt first: $OUT"; fi
OUT="$(run_pin_order 1 "$PACKAGE/x" 1)"
if [[ "$OUT" == "pin rc=0 err=" ]]; then ok "the PIN screen first is accepted"; else bad "restore_wallet with the PIN first: $OUT"; fi
echo "H: after the soak"
use wallet-home; yes "wallet screen passes the end-of-soak check" screen_is_wallet
use onboarding
if screen_is_wallet || screen_is_unlock; then bad "onboarding passed the end-of-soak check"; else ok "onboarding (a wiped wallet) fails the end-of-soak check"; fi

echo "Finding controls by text"
use onboarding
yes "a control on screen has a centre" ui_center "Recover Existing Wallet"
no  "a control not on screen has none" ui_center "Send"
no  "exact match does not accept a substring" ui_center "Recover"
yes "--contains accepts a substring" ui_center --contains "Recover"
variant onboarding 's/\(text="Create New Wallet"[^>]*bounds="\)[^"]*"/\1[0,0][0,0]"/'
no  "a zero-sized (off-screen) control cannot be pressed" ui_center "Create New Wallet"
: > "$UI_DUMP_FILE"
no  "an empty dump finds nothing" ui_has "Secure your DGB"

echo "Recovery phrase: read, and never written"
SEED_XML="$WORK/seed.xml"
{
    echo '<?xml version="1.0"?><hierarchy rotation="0"><node text="Your Recovery Phrase" class="android.widget.TextView" content-desc="" bounds="[0,0][100,50]">'
    i=0
    for wd in $TEST_MNEMONIC; do
        i=$((i + 1))
        echo "<node text=\"$i\" class=\"android.widget.TextView\" content-desc=\"\" bounds=\"[0,$((i * 60))][50,$((i * 60 + 20))]\"/><node text=\"$wd\" class=\"android.widget.TextView\" content-desc=\"\" bounds=\"[0,$((i * 60 + 20))][50,$((i * 60 + 50))]\"/>"
    done
    echo '<node text="about" class="android.widget.EditText" content-desc="" password="true" bounds="[0,900][100,950]"/>'
    echo '</node></hierarchy>'
} > "$SEED_XML"
prints "12 numbered words are read in order" "$TEST_MNEMONIC" python3 "$UIDUMP" seed-words "$SEED_XML"
sed 's/<node text="12"[^>]*\/><node text="about"[^>]*\/>//' "$SEED_XML" > "$WORK/seed11.xml"
no "11 words is not a phrase" python3 "$UIDUMP" seed-words "$WORK/seed11.xml"
no "a screen with no phrase yields none" python3 "$UIDUMP" seed-words "$DUMPS/wallet-home.xml"
python3 "$UIDUMP" redact "$SEED_XML" "$WORK/seed-redacted.xml"
if grep -q -E 'abandon|about' "$WORK/seed-redacted.xml"; then bad "a redacted dump still holds phrase words"; else ok "a redacted dump holds no phrase word (grid cells and the text field)"; fi
if grep -q 'Your Recovery Phrase' "$WORK/seed-redacted.xml"; then ok "redaction keeps the screen's other text"; else bad "redaction removed ordinary text"; fi
OUT="$(python3 "$UIDUMP" redact-log 3 3< <(printf '%s' "zebra quantum ladder") <<< "D Foo: saved zebra and quantum, not zebras")"
if [[ "$OUT" == "D Foo: saved [redacted] and [redacted], not zebras" ]]; then ok "saved logcat has the run's phrase words removed (words passed on a pipe)"; else bad "logcat redaction: '$OUT'"; fi
PW="zebra quantum ladder mango"
pil() { python3 "$UIDUMP" phrase-in-log 3 3< <(printf '%s' "$PW"); }
P='11-21 10:00:00.000  100  200 I Tag     : '
yes "a phrase logged as plain words is found" pil <<< "${P}words: zebra quantum ladder mango"
yes "a phrase logged as a list is found" pil <<< "${P}[zebra, quantum, ladder]"
yes "a phrase logged with quotes and other case is found" pil <<< "${P}\"Quantum\",\"LADDER\",\"mango\""
yes "a phrase logged one word per log call is found" pil <<< "${P}zebra"$'\n'"${P}quantum"$'\n'"${P}ladder"
no "two phrase words in a row are not a phrase" pil <<< "${P}zebra quantum and then a mango ladder"
no "the same words out of order are not a phrase" pil <<< "${P}ladder quantum zebra"
no "a log with none of the words is clean" pil <<< "${P}Connected to 8 peers"
OUT="$(GENERATED_WORDS="zebra quantum" python3 "$UIDUMP" redact-log GENERATED_WORDS <<< "x" 2>/dev/null)"; rc=$?
if [[ $rc -ne 0 ]]; then ok "redact-log no longer reads the words from the environment"; else bad "redact-log accepted an environment variable name"; fi
GENERATED_WORDS="zebra quantum ladder"
if env | grep -q '^GENERATED_WORDS='; then bad "the phrase variable is exported: every child process has it in its environment"; else ok "the phrase variable is not in the environment of child processes"; fi
GENERATED_WORDS=""
if grep -n -E '<<< *"?\$\{?GENERATED_WORDS' "$HERE"/*.sh | grep -v -F 'self-test.sh' | grep -q .; then bad "a helper feeds the phrase through a here-string (bash may back it with a temp file)"; else ok "no helper feeds the phrase through a here-string"; fi
for f in "$DUMPS"/*.xml; do
    if python3 "$UIDUMP" texts "$f" | grep -q -x -E '[a-z]{3,8}'; then bad "committed dump $(basename "$f") holds a bare lowercase word"; fi
done
ok "no committed dump holds a phrase-shaped word"

echo "Devices: emulators only, every call bounded"
yes "emulator-5554 is accepted" require_emulator_serial emulator-5554
no  "a phone's serial is refused" require_emulator_serial R58M12ABCDE
no  "an empty serial is refused" require_emulator_serial ""
no  "a host:port serial is refused" require_emulator_serial 192.168.1.20:5555
# A stub adb: records its arguments; `install` and `shell hang` never return in time.
mkdir -p "$WORK/bin"
cat > "$WORK/bin/adb" <<EOF
#!/usr/bin/env bash
echo "\$*" >> "$WORK/adb-calls"
case "\$*" in
    *install*|*hang*) sleep 30 ;;
    # The screen as a sequence: dump 1 is seq/1.xml, dump 2 is seq/2.xml ...; the last repeats.
    *uiautomator*)
        n=\$(( \$(cat "$WORK/seq-n" 2>/dev/null || echo 0) + 1 )); echo \$n > "$WORK/seq-n"
        [[ -f "$WORK/seq/\$n.xml" ]] || n=\$(ls "$WORK/seq" | wc -l)
        cat "$WORK/seq/\$n.xml" ;;
    *) echo stub ;;
esac
EOF
# screens <dump file>... — what the stub device shows, one file per successive dump.
screens() { rm -rf "$WORK/seq" "$WORK/seq-n"; mkdir -p "$WORK/seq"; local i=0 f; for f in "$@"; do i=$((i + 1)); cp "$f" "$WORK/seq/$i.xml"; done; }
chmod +x "$WORK/bin/adb"
OLD_PATH="$PATH"; PATH="$WORK/bin:$PATH"
: > "$WORK/adb-calls"
SERIAL="R58M12ABCDE" adbx shell echo hi > /dev/null 2>&1; rc=$?
if [[ $rc -eq 125 && ! -s "$WORK/adb-calls" ]]; then ok "adbx sends NOTHING to a non-emulator serial"; else bad "adbx reached adb for a phone serial (rc=$rc)"; fi
adbx shell echo hi > /dev/null 2>&1
if grep -q -x -- "-s emulator-5554 shell echo hi" "$WORK/adb-calls"; then ok "adbx always passes -s <serial>"; else bad "adbx did not pass -s: $(cat "$WORK/adb-calls")"; fi
t0=$(date +%s); ADB_TIMEOUT=2 adbx shell hang > /dev/null 2>&1; rc=$?; dt=$(( $(date +%s) - t0 ))
if [[ $rc -eq 124 && $dt -lt 10 ]]; then ok "a call that does not return is cut off (status 124 after ${dt}s)"; else bad "a hung adb call was not bounded (rc=$rc after ${dt}s)"; fi
: > "$WORK/adb-calls"
t0=$(date +%s); ADB_INSTALL_TIMEOUT=2 adb_install /nonexistent.apk > /dev/null 2>&1; rc=$?; dt=$(( $(date +%s) - t0 ))
n="$(grep -c install "$WORK/adb-calls")"
if [[ $rc -ne 0 && $n -eq 2 && $dt -lt 20 ]]; then ok "a hung install fails after exactly one retry (${dt}s), it does not hang"; else bad "install: rc=$rc attempts=$n after ${dt}s"; fi

echo "The raw UI dump is private (it can hold a recovery phrase)"
screens "$SEED_XML"
ui_dump
MODE="$(stat -c '%a' "$UI_DUMP_FILE")"
if [[ "$MODE" == "600" ]]; then ok "a dump written under umask 022 is mode 600"; else bad "the dump file is mode $MODE under umask 022: readable by others"; fi
MODE="$(stat -c '%a' "$UI_DUMP_DIR")"
if [[ "$MODE" == "700" ]]; then ok "the dump directory is mode 700"; else bad "the dump directory is mode $MODE"; fi
if [[ -d "${XDG_RUNTIME_DIR:-/nonexistent}" || -d /dev/shm ]]; then
    FS="$(stat -f -c '%T' "$UI_DUMP_DIR")"
    if [[ "$FS" == "tmpfs" || "$FS" == "ramfs" ]]; then ok "the dump directory is in memory ($FS), not on a disk"; else bad "the dump directory is on $FS although a tmpfs is available"; fi
fi
if python3 "$UIDUMP" seed-words "$UI_DUMP_FILE" > /dev/null; then ok "(the dump under test does hold a phrase)"; else bad "the seed dump did not reach the dump file"; fi
ui_dump_scrub
if [[ ! -s "$UI_DUMP_FILE" && "$(stat -c '%a' "$UI_DUMP_FILE")" == "600" ]]; then ok "ui_dump_scrub leaves the file empty and private"; else bad "ui_dump_scrub left $(wc -c < "$UI_DUMP_FILE") bytes"; fi
if ls "$UI_DUMP_DIR" | grep -q -v -x 'ui.xml'; then bad "ui_dump left another file behind: $(ls "$UI_DUMP_DIR" | tr '\n' ' ')"; else ok "ui_dump leaves no second copy (.tmp) behind"; fi
( UI_DUMP_FILE=""; ui_dump ) > /dev/null 2>&1 && bad "ui_dump wrote somewhere with no dump file set" || ok "ui_dump refuses to run with no dump file set (there is no default location)"

echo "Waiting for a whole screen, not for its title"
HALF="$WORK/onboarding-half.xml"
sed 's/text="Create New Wallet"/text=""/; s/text="Recover Existing Wallet"/text=""/' "$DUMPS/onboarding.xml" > "$HALF"
cp "$HALF" "$UI_DUMP_FILE"
yes "(the half-drawn screen has the title)" ui_has "$T_ONB_TITLE"
no  "a screen with its title but not yet its buttons is not onboarding" screen_is_onboarding
screens "$HALF" "$HALF" "$DUMPS/onboarding.xml"
yes "ui_wait_for keeps polling past a half-drawn screen until the whole predicate holds" ui_wait_for 10 screen_is_onboarding
screens "$HALF"
t0=$(date +%s); ui_wait_for 3 screen_is_onboarding > /dev/null 2>&1; rc=$?; dt=$(( $(date +%s) - t0 ))
if [[ $rc -ne 0 && $dt -le 8 ]]; then ok "ui_wait_for FAILS at its deadline on a screen that never completes (${dt}s)"; else bad "ui_wait_for on a screen that never completes: rc=$rc after ${dt}s"; fi
screens "$DUMPS/unlock.xml"
no  "ui_wait_for fails on the wrong screen" ui_wait_for 2 screen_is_onboarding
if grep -n -E 'ui_dump; *screen_is_|ui_wait [0-9]+ "\$T_ONB_TITLE" *\|\| *! *screen_is' "$HERE/test-scenarios.sh" | grep -q .; then bad "a scenario still tests a screen on a single snapshot"; else ok "no scenario tests a whole screen on a single snapshot"; fi

echo "F and H: a wallet that cannot be reached is a failure, not replaced"
OUT="$(
    goto_wallet_home() { FLOW_ERROR="could not get back to the wallet screen"; return 1; }
    app_unhealthy() { return 1; }
    fresh_install() { echo REINSTALLED; }; launch_app() { :; }; create_wallet() { echo CREATED; WALLET_STATE=created; }
    WALLET_STATE=restored; APK_PATH=x
    ensure_wallet; echo "rc=$? state=$WALLET_STATE err=$FLOW_ERROR"
)"
if [[ "$OUT" == "rc=1 state=restored err=the restored wallet from the previous scenario could not be reached"* ]]; then ok "an unreachable restored wallet fails ensure_wallet and is left in place"; else bad "ensure_wallet replaced or accepted an unreachable wallet: $OUT"; fi
OUT="$(
    goto_wallet_home() { FLOW_ERROR="could not get back to the wallet screen"; return 1; }
    app_unhealthy() { HEALTH_REASON="crash: java.lang.IllegalStateException"; return 0; }
    fresh_install() { echo REINSTALLED; }; launch_app() { :; }; create_wallet() { echo CREATED; }
    WALLET_STATE=restored; APK_PATH=x
    ensure_wallet; echo "$FLOW_ERROR"
)"
if [[ "$OUT" == *"crash: java.lang.IllegalStateException"* && "$OUT" != *REINSTALLED* ]]; then ok "the failure names the crash that made the wallet unreachable"; else bad "ensure_wallet lost the crash: $OUT"; fi
OUT="$(
    goto_wallet_home() { echo SHOULD-NOT-BE-ASKED; return 1; }
    fresh_install() { echo REINSTALLED; }; launch_app() { :; }; create_wallet() { echo CREATED; WALLET_STATE=created; }
    WALLET_STATE=none; APK_PATH=x
    ensure_wallet; echo "rc=$?"
)"
if [[ "$OUT" == $'REINSTALLED\nCREATED\nrc=0' ]]; then ok "with no wallet yet (--test F / --test H) one is created"; else bad "ensure_wallet with no wallet: $OUT"; fi
OUT="$(
    goto_wallet_home() { return 0; }
    fresh_install() { echo REINSTALLED; }; create_wallet() { echo CREATED; }
    WALLET_STATE=restored; ensure_wallet; echo "rc=$?"
)"
if [[ "$OUT" == "rc=0" ]]; then ok "a reachable wallet is reused as it is"; else bad "ensure_wallet with a reachable wallet: $OUT"; fi

echo "kill_emulator is bounded"
( trap '' TERM; exec sleep 300 ) &
EMULATOR_PID=$!; STUBBORN=$EMULATOR_PID
( sleep 45; kill -9 "$STUBBORN" 2>/dev/null ) & WATCHDOG=$!
t0=$(date +%s); kill_emulator > /dev/null 2>&1; dt=$(( $(date +%s) - t0 ))
kill "$WATCHDOG" 2>/dev/null; wait "$WATCHDOG" 2>/dev/null
if [[ $dt -lt 30 ]] && ! kill -0 "$STUBBORN" 2>/dev/null; then ok "an emulator that ignores SIGTERM is killed and kill_emulator returns (${dt}s)"; else bad "kill_emulator took ${dt}s on a process that ignores SIGTERM (the watchdog fires at 45 s)"; fi
if [[ -z "$EMULATOR_PID" ]]; then ok "kill_emulator forgets the pid it killed"; else bad "EMULATOR_PID still set"; fi
PATH="$OLD_PATH"

echo "A SKIP is not a pass"
prints "all passed, none skipped: PASS" "PASS (8/8)" level_summary 8 8 0 "" ""
prints "a skipped scenario makes the level INCOMPLETE" "INCOMPLETE (7/8, 1 SKIP: C)" level_summary 7 8 0 "C" ""
prints "the only scenario skipped (--test C, no fixture) is INCOMPLETE, not PASS (0/1)" "INCOMPLETE (0/1, 1 SKIP: C)" level_summary 0 1 0 "C" ""
prints "a skip the caller accepted by name passes, and says so" "PASS (7/8, 1 SKIP accepted: C)" level_summary 7 8 0 "C" "C"
prints "accepting C does not accept F" "INCOMPLETE (5/8, 3 SKIP: C F G)" level_summary 5 8 0 "C F G" "C"
prints "PREPUB_ALLOW_SKIP takes commas" "PASS (5/8, 3 SKIP accepted: C F G)" level_summary 5 8 0 "C F G" "C,F,G"
prints "a failure is a FAIL whatever was skipped" "FAIL (1 failures)" level_summary 6 8 1 "C" "C"
prints "overall: all levels PASS" "PASS" overall_verdict "PASS (8/8)" "PASS (8/8)"
prints "overall: one INCOMPLETE level makes the run INCOMPLETE" "INCOMPLETE" overall_verdict "PASS (8/8)" "INCOMPLETE (7/8, 1 SKIP: C)"
prints "overall: accepted skips still pass" "PASS" overall_verdict "PASS (7/8, 1 SKIP accepted: C)"
prints "overall: a FAIL outranks INCOMPLETE" "FAIL" overall_verdict "INCOMPLETE (7/8, 1 SKIP: C)" "FAIL (1 failures)"
prints "overall: a level that did not boot is a FAIL" "FAIL" overall_verdict "PASS (8/8)" "BOOT FAILED"
prints "overall: a level that did not run is a FAIL" "FAIL" overall_verdict "NOT RUN"
prints "overall: no level at all is a FAIL" "FAIL" overall_verdict

echo "Run names"
RES="$WORK/results"
for i in 1 2 3 4 5 6; do ( claim_run_name "$RES" "2026-01-01-000000" > "$WORK/claim-$i" ) & done; wait
N="$(cat "$WORK"/claim-* | sort -u | wc -l)"; D="$(find "$RES" -mindepth 1 -maxdepth 1 -type d | wc -l)"
if [[ $N -eq 6 && $D -eq 6 ]]; then ok "six runs started in the same second get six different result names"; else bad "six runs in one second got $N names and $D directories"; fi
if grep -q -x "2026-01-01-000000" "$WORK"/claim-*; then ok "the first of them keeps the plain timestamp"; else bad "no run kept the plain timestamp"; fi

echo "Command line"
MAIN="$PROJECT_DIR/scripts/pre-publish-test.sh"
timeout 10 "$MAIN" --test > /dev/null 2>&1; rc=$?
if [[ $rc -eq 1 ]]; then ok "--test with no letter is refused"; else bad "--test with no letter: status $rc (124 = it hung)"; fi
# (The message is checked, not only the status: with no APK built the script exits 1 anyway.)
for arg in 29 33x 5554; do
    OUT="$(timeout 10 "$MAIN" "$arg" --skip-build 2>&1)"; rc=$?
    if [[ $rc -eq 1 && "$OUT" == "Unknown API level: $arg"* ]]; then ok "API level '$arg' is refused before anything is started"; else bad "API level '$arg': status $rc, said '${OUT%%$'\n'*}'"; fi
done
OUT="$(PREPUB_ALLOW_SKIP="Z" timeout 10 "$MAIN" 33 --skip-build 2>&1)"; rc=$?
if [[ $rc -eq 1 && "$OUT" == "PREPUB_ALLOW_SKIP must be"* ]]; then ok "PREPUB_ALLOW_SKIP with something that is not a scenario letter is refused"; else bad "PREPUB_ALLOW_SKIP=Z: status $rc, said '${OUT%%$'\n'*}'"; fi
for v in "C" "C,F" "C F G"; do
    OUT="$(PREPUB_ALLOW_SKIP="$v" timeout 10 "$MAIN" 29 --skip-build 2>&1)"
    if [[ "$OUT" == "Unknown API level: 29"* ]]; then ok "PREPUB_ALLOW_SKIP='$v' is accepted"; else bad "PREPUB_ALLOW_SKIP='$v' was refused: '${OUT%%$'\n'*}'"; fi
done

echo "Result lines"
LINE="$(result_line D "Wallet creation flow" FAIL 12 "(seed verification rejected the answers)")"
if [[ "$LINE" == "  [D] Wallet creation flow"*"FAIL  (12s)  (seed verification rejected the answers)" ]]; then ok "a FAIL line carries its reason"; else bad "result line: '$LINE'"; fi

echo ""
if [[ $FAILED -eq 0 ]]; then
    echo "Self-test: PASS ($CHECKS checks)"
else
    echo "Self-test: FAIL ($FAILED of $CHECKS checks wrong)"
    exit 1
fi
