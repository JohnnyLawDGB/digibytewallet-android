#!/usr/bin/env bash
# check-pins-live.sh — the pins the app ships still fit what each host serves (4.1.3 row 2).
#
# A pin set goes stale silently: a renewal on a new key leaves the shipped leaf pin matching nothing, and
# pinning then rests on whatever pin is left (4.1.2 shipped Digistamp that way). For each host below this
# fetches the served chain and fails when
#   - a phone would reject it: the chain does not verify to ISRG Root X1 ALONE (the one root of this
#     issuer every supported Android trusts), or the host name or a date is wrong;
#   - it holds a key listed in CompromisedKeys.kt;
#   - a pin labelled "leaf" or "intermediate" is not in it ("backup" pins above it are not required);
#   - the host pins only roots ("root") and the chain holds none of them.
#
# A host that accepts a connection on port 443 and gives no certificate is up and wrong, so it fails too,
# on the list below or not.
#
# A host that cannot be reached is NOT CHECKED, never passed. One on EXPECTED_DOWN is known to be off:
# until the date beside it that does not fail the run, but the run does not read as a pass either (exit 3,
# and the daily workflow shows a warning). After that date a host that is down fails like any other. A
# listed host that answers fails too, until it is taken off the list, so the entry cannot outlive its reason.
#
# Exit 0 = every host was checked and fits; a release needs this (RELEASING.md, section 4). 1 = something
# is wrong. 2 = a host that should be up could not be reached. 3 = everything reached fits, and a host that
# is expected to be down was not checked.
#
# Arguments: what to check; none = everything. "X.kt" is a pins file; a host name is a host with no pins.
# --self-test   runs the rules against certificates it makes itself, with no network.
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PINDIR="$ROOT/core/src/main/java/app/aroundtheblock/wallet/core/network"
COMPROMISED="$PINDIR/CompromisedKeys.kt"
X1="$ROOT/core/src/test/resources/tls/letsencrypt/isrgrootx1.pem"
ALL=(DigistampPins.kt DigistampIdPins.kt DigiScopePins.kt digiscope.me)
# 2026-12-20: the DigiScope server is being replaced. host=last day it may be down, UTC. A later date is a
# decision, not a chore: ask why the server is still off before moving it.
EXPECTED_DOWN="api.digiscope.me=2027-01-31 digiscope.me=2027-01-31"
CHAIN_DIR=""            # --self-test: read <dir>/<host>.pem in place of connecting (no file = unreachable, empty = no chain)
PORT=443
NOW="$(date -u +%s)"    # --self-test moves it

pins_in() { grep -oE 'sha256/[A-Za-z0-9+/]{43}='; }

key_pin() {   # certificate file -> its key as a pin
    printf 'sha256/%s\n' "$(openssl x509 -in "$1" -pubkey -noout | openssl pkey -pubin -outform der |
        openssl dgst -sha256 -binary | openssl enc -base64)"
}

fetch_chain() {   # host, dir -> dir/c1.pem (the server's own), c2.pem, ...
    if [ -n "$CHAIN_DIR" ]; then cat "$CHAIN_DIR/$1.pem" 2>/dev/null
    else timeout 30 openssl s_client -connect "$1:$PORT" -servername "$1" -showcerts </dev/null 2>/dev/null
    fi | awk -v d="$2" '/-----BEGIN CERT/{n++; on=1} on{print > (d "/c" n ".pem")} /-----END CERT/{on=0}'
}

accepts_connection() {   # host -> 0 when something answers on the port at all
    if [ -n "$CHAIN_DIR" ]; then [ -e "$CHAIN_DIR/$1.pem" ]
    else timeout 15 bash -c 'exec 3<>"/dev/tcp/$1/$2"' _ "$1" "$PORT" 2>/dev/null; fi
}

down_until() {   # host -> its last allowed day, empty when it is not listed
    local e; for e in $EXPECTED_DOWN; do [ "${e%%=*}" = "$1" ] && echo "${e#*=}"; done
}

phone_accepts() {   # host, dir -> openssl's reason on stdout when it does not
    local out; : >"$2/rest.pem"
    local i; for ((i = 2; ; i++)); do [ -f "$2/c$i.pem" ] || break; cat "$2/c$i.pem" >>"$2/rest.pem"; done
    out="$(openssl verify -no-CApath -no-CAstore -CAfile "$X1" -untrusted "$2/rest.pem" -purpose sslserver \
        -verify_hostname "$1" -attime "$NOW" "$2/c1.pem" 2>&1)" && return 0
    <<<"$out" grep -m1 'error' || echo "$out"
    return 1
}

check_host() {   # host, dir with its chain, the PINS block ("" = the host has no pins) -> 1 when something is wrong
    local host="$1" dir="$2" block="$3" live="" i pin label line n=0 roots=0 root_served=0 fail=0 why
    for ((i = 1; ; i++)); do [ -f "$dir/c$i.pem" ] || break; live="$live$(key_pin "$dir/c$i.pem")"$'\n'; done
    if why="$(phone_accepts "$host" "$dir")"; then echo "  $host: the chain verifies to ISRG Root X1 for this name and date"
    else echo "REJECTED: a phone would refuse the chain $host serves: $why"; fail=1; fi
    while IFS= read -r pin; do
        [ -n "$pin" ] && <<<"$BAD" grep -qxF "$pin" && { echo "COMPROMISED: $host serves $pin, a key retired as compromised"; fail=1; }
    done <<<"$live"
    while IFS= read -r line; do
        pin="$(<<<"$line" pins_in)" || continue
        label="$(<<<"$line" sed -n 's#.*// *##p')"
        case "$label" in
            *backup*) echo "  $host: backup pin not required to be served ($label)"; continue ;;
            *root*) roots=$((roots + 1))
                <<<"$live" grep -qxF "$pin" && { root_served=$((root_served + 1)); echo "  $host: live      $pin ($label)"; }
                continue ;;
        esac
        n=$((n + 1))
        if <<<"$live" grep -qxF "$pin"; then echo "  $host: live      $pin ($label)"
        else echo "STALE: $host no longer serves $pin ($label)"; fail=1; fi
    done <<<"$block"
    if [ "$roots" -gt 0 ] && [ "$root_served" -eq 0 ]; then
        echo "NOT COVERED: the chain $host serves holds none of its $roots pinned roots"; fail=1
    fi
    if [ -n "$block" ] && [ $((n + roots)) -eq 0 ]; then
        echo "GATE FAILURE: $host has only backup pins, so its pins were not checked"; fail=1
    fi
    return "$fail"
}

check_all() {   # pins files and host names... -> the exit code above
    local what file host block dir until today fail=0 unreachable="" expected=""
    today="$(date -u -d "@$NOW" +%F)"
    BAD="$(pins_in <"$COMPROMISED" | sort -u)"
    [ -n "$BAD" ] || { echo "GATE FAILURE: read no keys from $COMPROMISED"; return 1; }
    for what in "$@"; do
        host="$what"; block=""
        if [ "${what%.kt}" != "$what" ]; then
            file="$PINDIR/$what"
            host="$(grep -m1 -oE 'HOST = "[^"]+"' "$file" | cut -d'"' -f2)"
            [ -n "$host" ] || { echo "GATE FAILURE: no HOST in $what"; return 1; }
            # the PINS = listOf( ... ) block only, never RETIRED_PINS
            block="$(awk '/val PINS = listOf\(/{p=1; next} p && /^\s*\)/{exit} p' "$file")"
            [ -n "$(<<<"$block" pins_in)" ] || { echo "GATE FAILURE: read no pins from $what"; return 1; }
        fi
        until="$(down_until "$host")"
        dir="$(mktemp -d)"; fetch_chain "$host" "$dir"
        if [ ! -f "$dir/c1.pem" ]; then
            if accepts_connection "$host"; then
                echo "NO CERTIFICATE: $host accepts a connection on port $PORT and gives no certificate chain"; fail=1
            elif [ -z "$until" ]; then echo "UNREACHABLE: $host accepts no connection"; unreachable="$unreachable $host"
            elif [[ "$today" > "$until" ]]; then
                echo "STILL DOWN: $host accepts no connection, and it was expected back by $until"; unreachable="$unreachable $host"
            else echo "NOT CHECKED: $host accepts no connection; it may be down until $until"; expected="$expected $host"; fi
        else
            check_host "$host" "$dir" "$block" || fail=1
            [ -z "$until" ] || { echo "ANSWERS AGAIN: $host is up; take it off EXPECTED_DOWN"; fail=1; }
        fi
        rm -rf "$dir"
    done
    [ "$fail" -eq 0 ] || { echo "FAIL: see the lines above -- for a stale pin, move it to RETIRED_PINS and add the served value"; return 1; }
    [ -z "$unreachable" ] || { echo "FAIL: not reached, so not checked:$unreachable"; return 2; }
    [ -z "$expected" ] || { echo "INCOMPLETE: every host reached fits. NOT checked, expected to be down:$expected"; return 3; }
    echo "PASS: every host was checked, and serves a chain phones accept and its pins expect"
}

# ── the rules, against certificates made here ─────────────────────────────────────────────────────────

self_test() {
    local t failed=0; t="$(mktemp -d)"; mkdir "$t/pins" "$t/chains"
    key() { openssl ecparam -genkey -name prime256v1 -noout -out "$t/$1.key" 2>/dev/null; }
    # name, subject CN, issuer ("self" = a root), issuer's certificate file, extensions, days. Re-uses an existing key.
    cert() {
        local n="$1" cn="$2" by="$3" ca="$4" ext="$5" days="$6" k="${7:-$1}"
        [ -f "$t/$k.key" ] || key "$k"
        openssl req -new -key "$t/$k.key" -subj "/CN=$cn" -out "$t/$n.csr" 2>/dev/null
        if [ "$by" = self ]; then
            openssl x509 -req -in "$t/$n.csr" -signkey "$t/$k.key" -days "$days" -extfile <(echo "$ext") -out "$t/$n.pem" 2>/dev/null
        else
            openssl x509 -req -in "$t/$n.csr" -CA "$t/$ca.pem" -CAkey "$t/$by.key" -CAcreateserial -days "$days" \
                -extfile <(echo "$ext") -out "$t/$n.pem" 2>/dev/null
        fi || { echo "SELF-TEST FAILED: could not make $n"; failed=1; }
    }
    local CA="basicConstraints=critical,CA:TRUE" API="subjectAltName=DNS:api.digiscope.me"
    cert x1 "Test X1" self "" "$CA" 3000
    cert ye "Test YE" self "" "$CA" 3000                      # the new root, as no phone trusts it yet
    cert ye-by-x1 "Test YE" x1 x1 "$CA" 3000 ye               # the same root, signed by the old one
    cert int "Test INT" ye ye "$CA" 3000
    cert other "Other CA" self "" "$CA" 3000
    cert api api.digiscope.me int int "$API" 90
    cert old api.digiscope.me int int "$API" 90               # a certificate on a retired key
    cert wrong wrong.example int int "subjectAltName=DNS:wrong.example" 90
    cert foreign api.digiscope.me other other "$API" 90
    cert up up.example int int "subjectAltName=DNS:up.example" 90
    cert up2 up.example int int "subjectAltName=DNS:up.example" 90
    cert client api.digiscope.me int int "$API"$'\n'"extendedKeyUsage=clientAuth" 90
    cert apex digiscope.me int int "subjectAltName=DNS:digiscope.me" 90
    cert apex-old digiscope.me int int "subjectAltName=DNS:digiscope.me" 90 old

    local PINDIR="$t/pins" COMPROMISED="$t/pins/Bad.kt" X1="$t/x1.pem" CHAIN_DIR="$t/chains" NOW BAD
    NOW="$(date -u +%s)"
    local EXPECTED_DOWN="" day=86400 le="$ROOT/core/src/test/resources/tls"
    # What this machine trusts must not matter. Its store is made to trust the other authority and the real
    # X2, so a verification that reads it accepts chains it must refuse.
    mkdir "$t/store"; cp "$t/other.pem" "$le/letsencrypt/isrg-root-x2.pem" "$t/store/"
    openssl rehash "$t/store" || { echo "SELF-TEST FAILED: could not make the machine's store"; failed=1; }
    local -x SSL_CERT_DIR="$t/store" SSL_CERT_FILE="$t/other.pem"
    printf 'setOf(\n"%s", // old\n)\n' "$(key_pin "$t/old.pem")" >"$COMPROMISED"
    printf 'const val HOST = "api.digiscope.me"\nval PINS = listOf(\n"%s", // root, YE\n"%s", // root, X1\n)\nval RETIRED_PINS = listOf(\n"%s", // leaf\n)\n' \
        "$(key_pin "$t/ye.pem")" "$(key_pin "$t/x1.pem")" "$(key_pin "$t/old.pem")" >"$t/pins/Roots.kt"
    printf 'const val HOST = "up.example"\nval PINS = listOf(\n"%s", // leaf\n"%s", // intermediate\n"%s", // backup, YE\n)\n' \
        "$(key_pin "$t/up.pem")" "$(key_pin "$t/int.pem")" "$(key_pin "$t/ye.pem")" >"$t/pins/Leaf.kt"

    serve() { local h="$1" c; shift; : >"$t/chains/$h.pem"; for c in "$@"; do cat "$t/$c.pem" >>"$t/chains/$h.pem"; done; }
    down() { rm -f "$t/chains/$1.pem"; }
    expect() {   # wanted exit, wanted text, name, what to check...
        local want="$1" text="$2" name="$3" out rc; shift 3
        out="$(check_all "$@")"; rc=$?
        if [ "$rc" -eq "$want" ] && <<<"$out" grep -qF "$text"; then echo "ok: $name (exit $rc)"
        else echo "SELF-TEST FAILED: $name: exit $rc, wanted $want with '$text'"; <<<"$out" sed 's/^/    /'; failed=1; fi
    }

    serve up.example up int ye-by-x1
    serve digiscope.me apex int ye-by-x1
    serve api.digiscope.me api int ye-by-x1
    expect 0 "PASS:" "three good chains" Roots.kt Leaf.kt digiscope.me
    # The pinned root is in both of these chains, so the pins alone are satisfied; a phone still refuses them.
    serve api.digiscope.me api int ye
    expect 1 "REJECTED: a phone would refuse the chain api.digiscope.me" "a chain that ends at the new root, which phones do not trust yet" Roots.kt
    serve api.digiscope.me foreign int ye-by-x1
    expect 1 "REJECTED: a phone would refuse the chain api.digiscope.me" "another authority's certificate with the real chain behind it" Roots.kt
    serve api.digiscope.me wrong int ye-by-x1
    expect 1 "REJECTED: a phone would refuse the chain api.digiscope.me" "a certificate for another name" Roots.kt
    serve api.digiscope.me api int ye-by-x1
    NOW=$((NOW + 91 * day)) expect 1 "REJECTED: a phone would refuse the chain api.digiscope.me" "an expired certificate" Roots.kt
    serve api.digiscope.me client int ye-by-x1
    expect 1 "REJECTED: a phone would refuse the chain api.digiscope.me" "a certificate that is not for a server" Roots.kt
    serve api.digiscope.me api int
    X1="$t/ye-by-x1.pem" expect 1 "REJECTED: a phone would refuse the chain api.digiscope.me" "an anchor that is not a root" Roots.kt
    # Real certificates, on a day they were valid: the issuer's alternate chain ends at X2, its default at X1.
    local ct="$le/digiscope-ct/api-2026-11-22.pem" real="$le/letsencrypt" then; then="$(date -u -d 2026-12-20 +%s)"
    cat "$ct" "$real/int-ye1.pem" "$real/root-ye-by-x2.pem" "$real/isrg-root-x2.pem" >"$t/chains/api.digiscope.me.pem"
    X1="$real/isrgrootx1.pem" NOW="$then" expect 1 "REJECTED: a phone would refuse the chain api.digiscope.me" "the issuer's real chain that ends at X2" api.digiscope.me
    cat "$ct" "$real/int-ye1.pem" "$real/root-ye-by-x2.pem" "$real/root-x2-by-x1.pem" >"$t/chains/api.digiscope.me.pem"
    X1="$real/isrgrootx1.pem" NOW="$then" expect 0 "PASS:" "the issuer's real chain that ends at X1" api.digiscope.me
    serve api.digiscope.me api
    expect 1 "NOT COVERED: the chain api.digiscope.me" "a chain with no pinned root" Roots.kt
    serve api.digiscope.me old int ye-by-x1
    expect 1 "COMPROMISED: api.digiscope.me" "a retired key on a pinned host" Roots.kt
    serve digiscope.me apex-old int ye-by-x1
    expect 1 "COMPROMISED: digiscope.me" "a retired key on the host that has no pins" digiscope.me
    serve up.example up2 int ye-by-x1
    expect 1 "STALE: up.example" "a renewed leaf" Leaf.kt
    serve up.example up int ye-by-x1
    down api.digiscope.me
    expect 2 "not reached, so not checked: api.digiscope.me" "a host that should be up is down" Roots.kt Leaf.kt
    local until; until="$(date -u -d "@$((NOW + 5 * day))" +%F)"
    EXPECTED_DOWN="api.digiscope.me=$until"
    expect 3 "NOT checked, expected to be down: api.digiscope.me" "a host known to be down is neither a pass nor a failure" Roots.kt Leaf.kt
    : >"$t/chains/api.digiscope.me.pem"
    expect 1 "NO CERTIFICATE: api.digiscope.me" "a listed host that accepts a connection and gives no certificate" Roots.kt Leaf.kt
    down api.digiscope.me
    NOW=$((NOW + 5 * day)) expect 3 "INCOMPLETE" "its last allowed day" Roots.kt Leaf.kt
    NOW=$((NOW + 6 * day)) expect 2 "STILL DOWN: api.digiscope.me" "the day after" Roots.kt Leaf.kt
    serve up.example up2 int ye-by-x1
    expect 1 "STALE: up.example" "a stale leaf is not hidden by a host that is down" Roots.kt Leaf.kt
    serve api.digiscope.me api int ye-by-x1; serve up.example up int ye-by-x1
    expect 1 "ANSWERS AGAIN: api.digiscope.me" "a host on the list that answers" Roots.kt Leaf.kt
    # The same two answers from a real socket, on this machine: one that says nothing, then nothing at all.
    local port listener; : >"$t/port"
    python3 -I -c 'import socket, sys
s = socket.create_server(("127.0.0.1", 0)); open(sys.argv[1], "w").write(str(s.getsockname()[1]))
while True: s.accept()[0].close()' "$t/port" & listener=$!
    for _ in $(seq 50); do [ -s "$t/port" ] && break; sleep 0.1; done; port="$(cat "$t/port")"
    CHAIN_DIR="" PORT="$port" expect 1 "NO CERTIFICATE: 127.0.0.1" "a real socket that accepts and hangs up" 127.0.0.1
    kill "$listener"; wait "$listener" 2>/dev/null
    CHAIN_DIR="" PORT="$port" expect 2 "UNREACHABLE: 127.0.0.1" "a real port nothing listens on" 127.0.0.1
    rm -rf "$t"
    [ "$failed" -eq 0 ] && echo "SELF-TEST PASS"
    return "$failed"
}

if [ "${1:-}" = "--self-test" ]; then self_test; exit $?; fi
[ $# -gt 0 ] || set -- "${ALL[@]}"
check_all "$@"
