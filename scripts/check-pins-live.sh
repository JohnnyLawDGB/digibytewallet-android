#!/usr/bin/env bash
# check-pins-live.sh — the pins the app ships still fit what each host serves (4.1.3 row 2).
#
# A pin set goes stale silently: a renewal on a new key leaves the shipped leaf pin matching nothing, and
# pinning then rests on whatever pin is left (4.1.2 shipped Digistamp that way). For each pins file below
# this reads the PINS block, fetches the host's served chain, and fails when
#   - a pin labelled "leaf" or "intermediate" is not in the chain ("backup" pins above it are not required);
#   - the host pins only roots ("root") and the chain holds none of them;
#   - the host serves a key listed in CompromisedKeys.kt.
#
# A host that cannot be reached is NOT CHECKED, never passed. One listed in EXPECTED_DOWN is known to be
# off: it does not fail the run, but the run does not read as a pass either (exit 3, and the workflow
# shows a warning). It is checked like any other as soon as it answers; then take it off the list.
#
# Exit 0 = every host was checked and fits. 1 = something is wrong. 2 = a host that should be up could
# not be reached. 3 = everything reached fits, and a host that is expected to be down was not checked.
#
# Arguments: the pins files to check; none = all three.
# --self-test        runs the rules against canned chains, with no network.
# PINS_CHAIN_DIR     read <dir>/<host>.pem in place of connecting (a missing file = unreachable).
# PINS_DIR           read the pins files from another directory. Both are for --self-test.
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PINDIR="${PINS_DIR:-$ROOT/core/src/main/java/app/aroundtheblock/wallet/core/network}"
COMPROMISED="$ROOT/core/src/main/java/app/aroundtheblock/wallet/core/network/CompromisedKeys.kt"
# 2026-12-20: the DigiScope server is being replaced. Remove it here once the new one answers.
EXPECTED_DOWN="api.digiscope.me"

pins_in() { grep -oE 'sha256/[A-Za-z0-9+/]{43}='; }

served_pins() {   # host -> one sha256/... per served certificate, the server's own first
    local host="$1" dir i c; dir="$(mktemp -d)"
    if [ -n "${PINS_CHAIN_DIR:-}" ]; then cat "$PINS_CHAIN_DIR/$host.pem" 2>/dev/null
    else timeout 30 openssl s_client -connect "$host:443" -servername "$host" -showcerts </dev/null 2>/dev/null
    fi | awk -v d="$dir" '/BEGIN CERT/{n++} n{print > (d "/c" n ".pem")}'
    for ((i = 1; ; i++)); do
        c="$dir/c$i.pem"; [ -f "$c" ] || break
        printf 'sha256/%s\n' "$(openssl x509 -in "$c" -pubkey -noout | openssl pkey -pubin -outform der |
            openssl dgst -sha256 -binary | openssl enc -base64)"
    done
    rm -rf "$dir"
}

check_all() {   # pins files... -> the exit code above
    local f file host live block pin label n roots root_served fail=0 unreachable="" expected="" bad
    bad="$(pins_in <"$COMPROMISED" | sort -u)"
    [ -n "$bad" ] || { echo "GATE FAILURE: read no keys from $COMPROMISED"; return 1; }
    for f in "$@"; do
        file="$PINDIR/$f"
        host="$(grep -m1 -oE 'HOST = "[^"]+"' "$file" | cut -d'"' -f2)"
        [ -n "$host" ] || { echo "GATE FAILURE: no HOST in $f"; return 1; }
        # the PINS = listOf( ... ) block only, never RETIRED_PINS
        block="$(awk '/val PINS = listOf\(/{p=1; next} p && /^\s*\)/{exit} p' "$file")"
        [ -n "$(<<<"$block" pins_in)" ] || { echo "GATE FAILURE: read no pins from $f"; return 1; }
        live="$(served_pins "$host")"
        if [ -z "$live" ]; then
            case " $EXPECTED_DOWN " in
                *" $host "*) echo "NOT CHECKED: $host served no chain; it is listed as down for now"; expected="$expected $host" ;;
                *) echo "UNREACHABLE: $host served no chain"; unreachable="$unreachable $host" ;;
            esac
            continue
        fi
        case " $EXPECTED_DOWN " in *" $host "*) echo "  $host: answers again; take it off EXPECTED_DOWN" ;; esac
        while IFS= read -r pin; do
            if <<<"$bad" grep -qxF "$pin"; then echo "COMPROMISED: $host serves $pin, a key retired as compromised"; fail=1; fi
        done <<<"$live"
        n=0; roots=0; root_served=0
        while IFS= read -r line; do
            pin="$(<<<"$line" pins_in)" || continue
            label="$(<<<"$line" sed -n 's#.*// *##p')"
            case "$label" in
                *backup*) echo "  $host: backup pin not required to be served ($label)"; continue ;;
                *root*) roots=$((roots + 1)); <<<"$live" grep -qxF "$pin" && { root_served=$((root_served + 1)); echo "  $host: live      $pin ($label)"; }; continue ;;
            esac
            n=$((n + 1))
            if <<<"$live" grep -qxF "$pin"; then echo "  $host: live      $pin ($label)"
            else echo "STALE: $host no longer serves $pin ($label)"; fail=1; fi
        done <<<"$block"
        if [ "$roots" -gt 0 ] && [ "$root_served" -eq 0 ]; then
            echo "NOT COVERED: the chain $host serves holds none of its $roots pinned roots"; fail=1
        fi
        [ $((n + roots)) -gt 0 ] || { echo "GATE FAILURE: $f has only backup pins, so nothing was checked"; return 1; }
    done
    [ "$fail" -eq 0 ] || { echo "FAIL: see the lines above -- rotate a stale pin (move it to RETIRED_PINS, add the served value)"; return 1; }
    [ -z "$unreachable" ] || { echo "FAIL: not reached, so not checked:$unreachable"; return 2; }
    [ -z "$expected" ] || { echo "INCOMPLETE: every host reached fits its pins. NOT checked, expected to be down:$expected"; return 3; }
    echo "PASS: every host was checked and serves what its pins expect"
}

self_test() {
    local res="$ROOT/core/src/test/resources/tls" tmp failed=0; tmp="$(mktemp -d)"
    mkdir "$tmp/pins" "$tmp/chains"; cp "$PINDIR"/DigiScopePins.kt "$tmp/pins/"
    printf 'const val HOST = "up.example"\nval PINS = listOf(\n"%s", // leaf\n)\n' \
        "sha256/brzvtCELCIZUo4sD/qPX0ccRtPsd3DY6RfmxpOU9oB4=" >"$tmp/pins/Leaf.kt"   # int-ye1 stands in for a leaf
    local PINDIR="$tmp/pins" PINS_CHAIN_DIR="$tmp/chains" api="$tmp/chains/api.digiscope.me.pem" up="$tmp/chains/up.example.pem"
    expect() {   # wanted exit, wanted text, name, pins files...
        local want="$1" text="$2" name="$3" out rc; shift 3
        out="$(check_all "$@")"; rc=$?
        if [ "$rc" -eq "$want" ] && <<<"$out" grep -qF "$text"; then echo "ok: $name (exit $rc)"
        else echo "SELF-TEST FAILED: $name: exit $rc, wanted $want with '$text'"; <<<"$out" sed 's/^/    /'; failed=1; fi
    }
    local le="$res/letsencrypt"
    cat "$le/int-ye1.pem" >"$up"
    expect 3 "NOT checked, expected to be down: api.digiscope.me" "a host known to be down is not a pass and not a failure" DigiScopePins.kt Leaf.kt
    # int-ye3 stands in for the new server's certificate, which does not exist yet.
    cat "$le/int-ye3.pem" "$le/int-ye2.pem" "$le/root-ye-by-x2.pem" "$le/root-x2-by-x1.pem" >"$api"
    expect 0 "PASS:" "an ECDSA chain of the issuer" DigiScopePins.kt Leaf.kt
    cat "$le/int-yr3.pem" "$le/int-yr1.pem" "$le/root-yr-by-x1.pem" >"$api"
    expect 0 "PASS:" "an RSA chain of the issuer" DigiScopePins.kt Leaf.kt
    cat "$res/digiscope-ct/api-2026-11-22.pem" "$le/int-ye1.pem" "$le/root-ye-by-x2.pem" >"$api"
    expect 1 "COMPROMISED: api.digiscope.me" "the old server's key" DigiScopePins.kt Leaf.kt
    cat "$le/int-ye3.pem" "$le/int-ye2.pem" >"$api"
    expect 1 "NOT COVERED: the chain api.digiscope.me" "a chain with no pinned root" DigiScopePins.kt Leaf.kt
    rm "$api"; cat "$le/int-ye2.pem" >"$up"
    expect 1 "STALE: up.example" "a stale leaf, with the other host down" DigiScopePins.kt Leaf.kt
    rm "$up"
    expect 2 "not reached, so not checked: up.example" "a host that should be up is not reached" DigiScopePins.kt Leaf.kt
    rm -rf "$tmp"
    [ "$failed" -eq 0 ] && echo "SELF-TEST PASS"
    return "$failed"
}

if [ "${1:-}" = "--self-test" ]; then self_test; exit $?; fi
[ $# -gt 0 ] || set -- DigistampPins.kt DigistampIdPins.kt DigiScopePins.kt
check_all "$@"
