#!/usr/bin/env bash
#
# native_log_txid_kat — no bridge log line prints a full txid (4.1.2 row 7, K1).
#
# LOGD/LOGI/LOGW/LOGE are __android_log_print in every build, release included, so a txid printed whole
# ties the device's logcat to the user's on-chain transactions. Since 4.1.3 (review R7) the bridge prints a
# keyed tag instead (BRLogTxTagHex; log_tag_kat holds no prefix either), as the Kotlin side does (LogTag). This gate reads every bridge source: a log
# call whose format names a txid or hash must not format it with a bare %s.
#   RED   the committed 4.1.1-line jni_transaction.c (checked by the gate itself below, when git is present).
#   GREEN no such line.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../../.." && pwd)"
BRIDGE_DIR="$REPO_ROOT/native/src/main/jni/bridge"
check() {   # $1: directory -> prints offending lines: a txid formatted whole (txid=%s, dropped %s, %s is still held)
    grep -nE 'LOG[DIWE]\(.*(txid=%s|dropped %s|%s is still held)' "$1"/*.c | grep -v 'BRLogTxTag' || true
}
BAD="$(check "$BRIDGE_DIR")"
if [ -n "$BAD" ]; then echo "GATE FAILURE: a bridge log line prints a full txid:"; echo "$BAD"; echo "FAIL: native_log_txid_kat"; exit 1; fi
# The core's own log lines (peer_log / _peer_log, in every build): a txid argument is printed as %.12s.
CORE_DIR="$REPO_ROOT/native/src/main/jni/digibytewallet-core"
CORE_BAD="$(python3 - "$CORE_DIR" <<'PY'
import re, sys, os
bad = []
for f in ("BRPeer.c", "BRPeerManager.c"):
    src = open(os.path.join(sys.argv[1], f)).read()
    for m in re.finditer(r'\b_?peer_log\((.*?)\);', src, re.S):
        call = " ".join(m.group(1).split())
        if re.search(r'(u256hex|log_u256_hex_encode)\((tx->txHash|txHash)\)', call) and re.search(r'(tx|txid)[^"]*?%s', call):
            bad.append(f + ": " + call[:120])
    # A transaction is logged by its keyed tag and nothing else: every "tx: %s" takes a BR_LOG_TX. (Until 4.1.7 one
    # such line printed the whole transaction, under a name the rule above does not know.)
    red = src
    red = re.sub(r'#ifdef GETDATA_TX_LOG_UNFIXED.*?#else', '', red, flags=re.S)
    for m in re.finditer(r'\b_?peer_log\((.*?)\);', red, re.S):
        call = " ".join(m.group(1).split())
        if re.search(r'\b(tx|txid|transaction): %s', call) and "BR_LOG_TX(" not in call:
            bad.append(f + ": " + call[:120])
    # Nor bytes turned to hex by hand: that is how a transaction, and one of the wallet's own scripts, got in.
    for m in re.finditer(r'\bs?n?printf\([^;]*%0?2(?:hh)?[xX][^;]*;', red):
        bad.append(f + ": " + " ".join(m.group(0).split())[:120])
print("\n".join(bad))
PY
)"
if [ -n "$CORE_BAD" ]; then echo "GATE FAILURE: a core log line prints a txid, a transaction or an address:"; echo "$CORE_BAD"; echo "FAIL: native_log_txid_kat"; exit 1; fi

# The gate must see the shape it is written for.
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
printf '%s\n' '    LOGD("publishTransaction: submitted txid=%s", txidHex);' > "$T/probe.c"
[ -n "$(check "$T")" ] || { echo "GATE FAILURE: the gate does not see a full-txid log line"; exit 1; }
if git -C "$REPO_ROOT" rev-parse --verify -q v4.1.1 >/dev/null 2>&1 || git -C "$REPO_ROOT" rev-parse --verify -q 8c2a63ce8 >/dev/null 2>&1; then
    REF=$(git -C "$REPO_ROOT" rev-parse --verify -q v4.1.1 || echo 8c2a63ce8)
    mkdir -p "$T/old"; git -C "$REPO_ROOT" show "$REF:native/src/main/jni/bridge/jni_transaction.c" > "$T/old/jni_transaction.c"
    [ -n "$(check "$T/old")" ] || { echo "GATE FAILURE: the gate finds nothing in the 4.1.1 bridge, which printed full txids"; exit 1; }
fi
echo "PASS: native_log_txid_kat (no bridge log line prints a full txid; the gate sees the 4.1.1 shape)"
