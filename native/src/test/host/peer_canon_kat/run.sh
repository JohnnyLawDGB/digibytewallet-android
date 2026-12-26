#!/usr/bin/env bash
# The built-in peer lists: the core's (BRPeerCanon.h) and the Android bridge's (jni_peer.c) are one list. The bridge's
# is read from its source here, and anything but a plain list (a macro, an #if, a missing comma) is refused, since the compiler
# would then see another list. The arms that must fail prove the comparison looks: a hostname in the core's list, a
# bridge list with an entry missing, changed or added, a changed testnet entry, and the three unreadable forms.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
BRIDGE="$REPO_ROOT/native/src/main/jni/bridge/jni_peer.c"
BUILD_DIR="$(mktemp -d)"; trap 'rm -rf "$BUILD_DIR"' EXIT

cat > "$BUILD_DIR/lists.py" <<'PY'
import os, re, sys
src, out = open(sys.argv[1]).read(), sys.argv[2]
def read(name, src=src):
    found = re.findall(r'static const char \*%s\[\] = \{(.*?)\};' % name, src, re.S)
    if len(found) != 1: sys.exit("FAIL: %d definitions of %s in jni_peer.c" % (len(found), name))
    body = re.sub(r'/\*.*?\*/|//[^\n]*', '', found[0], flags=re.S)
    ips = re.findall(r'"([^"]*)"', body)
    if not ips: sys.exit("FAIL: %s is empty" % name)
    # Entry, comma, entry: two entries with no comma between them are one string to the compiler.
    if not re.fullmatch(r'\s*("[^"]*"\s*,\s*)*("[^"]*"\s*)?', body):
        sys.exit("FAIL: %s is not a plain list of quoted entries: %s" % (name, " ".join(body.split())))
    return ips
main, test = read("MAINNET_PRIORITY_PEER_IPS"), read("TESTNET_PRIORITY_PEER_IPS")
def write(arm, m, test=test):
    os.makedirs(os.path.join(out, arm))
    with open(os.path.join(out, arm, "bridge_lists.inc"), "w") as f:
        for n, l in (("bridgeMainnet", m), ("bridgeTestnet", test)):
            f.write("static const char *const %s[] = { %s };\n" % (n, ", ".join('"%s"' % i for i in l)))
write("shipped", main)
write("missing", main[:-1])
write("changed", main[:-1] + ["192.0.2.1"])
write("added", main + ["192.0.2.1"])
write("testnet", main, test[:-1] + ["192.0.2.1"])
PY
python3 "$BUILD_DIR/lists.py" "$BRIDGE" "$BUILD_DIR"
# A list the compiler reads differently from this script is refused, not compared.
for form in 's/^\(static const char \*MAINNET_PRIORITY_PEER_IPS\[\] = {\)$/\1 EXTRA_PEER,/' \
            's/^\(static const char \*MAINNET_PRIORITY_PEER_IPS\[\] = {\)$/\1\n#if 0/' \
            's/^\(    "[0-9.]*"\),$/\1/'; do
    sed "$form" "$BRIDGE" > "$BUILD_DIR/odd.c"
    cmp -s "$BRIDGE" "$BUILD_DIR/odd.c" && { echo "FAIL: the unreadable form was not made"; exit 1; }
    if said="$(python3 "$BUILD_DIR/lists.py" "$BUILD_DIR/odd.c" "$BUILD_DIR/odd" 2>&1)"; then
        echo "FAIL: a list the compiler reads differently was read as if it were plain"; exit 1; fi
    grep -qF "is not a plain list" <<<"$said" || { echo "FAIL: refused for another reason: $said"; exit 1; }
    echo "red as it must be: ${said:0:110}"
done

run() { # arm, clang flags...: prints the output, returns the suite's exit code
    local arm="$1"; shift
    clang -Wall -Wno-unused-function -include stdint.h -I "$BUILD_DIR/$arm" -I "$CORE_DIR" "$@" \
        "$SCRIPT_DIR/peer_canon_kat_main.c" -o "$BUILD_DIR/$arm/kat" || { echo "FAIL: the $arm arm does not build"; exit 1; }
    "$BUILD_DIR/$arm/kat" > "$BUILD_DIR/$arm/out" 2>&1
}
must_fail() { # name, expected text, arm, clang flags...
    local name="$1" want="$2"; shift 2
    if run "$@"; then echo "FAIL: '$name' passed: the suite does not see it"; exit 1; fi
    grep -qF "$want" "$BUILD_DIR/$1/out" || { echo "FAIL: '$name' failed for another reason:"; cat "$BUILD_DIR/$1/out"; exit 1; }
    echo "red as it must be: $name"
}

run shipped || { cat "$BUILD_DIR/shipped/out"; exit 1; }
cat "$BUILD_DIR/shipped/out"
must_fail "an entry missing in the bridge" "the bridge" missing
must_fail "an entry changed in the bridge" "192.0.2.1 in the bridge" changed
must_fail "an entry only in the bridge" "the bridge" added
must_fail "a testnet entry changed in the bridge" "192.0.2.1 in the bridge" testnet
must_fail "a hostname in the core" "is not an IPv4 literal" shipped -DPEER_CANON_HOSTNAME_UNFIXED
