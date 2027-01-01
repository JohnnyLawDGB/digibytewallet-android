#!/usr/bin/env python3
"""Independent check of signed sweep transactions (Python standard library only; shares no code with the core).

Reads a KAT's output on stdin:
    DEST <scriptPubKey hex>                         what every sweep must pay (none: an asset transfer, outputs listed)
    COIN <txid> <vout> <sats> <scriptPubKey hex>    a coin that exists
    TX <name> <expected fee, or -> <hex>            a signed transaction spending some of them
For each TX: it parses whole; spends only listed coins, each once over ALL of the transactions; every input's
signature is strict DER, low-S, SIGHASH_ALL and valid for the coin's own script (legacy digest for P2PKH, BIP143 with
the coin's amount for P2WPKH), under a compressed public key that hashes to the script; a sweep has one output, to
DEST; the fee is the expected one and at least 100 sat/vB; the size is within the 100,000 vB standard limit.
Prints one OK line per transaction, and the number of coins spent and the satoshis that arrive; exits 1 on a failure.

Usage: python3 -I verify_sweep.py < kat-output
"""

import hashlib
import sys

P = 2**256 - 2**32 - 977
N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
G = (0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798,
     0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8)


def jdbl(p):
    x, y, z = p
    if not y:
        return (0, 1, 0)
    s = 4 * x * y * y % P
    m = 3 * x * x % P
    nx = (m * m - 2 * s) % P
    return (nx, (m * (s - nx) - 8 * pow(y, 4, P)) % P, 2 * y * z % P)


def jadd(p, q):
    if not p[2]:
        return q
    if not q[2]:
        return p
    z1, z2 = p[2] * p[2] % P, q[2] * q[2] % P
    u1, u2 = p[0] * z2 % P, q[0] * z1 % P
    s1, s2 = p[1] * z2 * q[2] % P, q[1] * z1 * p[2] % P
    if u1 == u2:
        return jdbl(p) if s1 == s2 else (0, 1, 0)
    h, r = (u2 - u1) % P, (s2 - s1) % P
    h2 = h * h % P
    h3, v = h * h2 % P, u1 * h2 % P
    x = (r * r - h3 - 2 * v) % P
    return (x, (r * (v - x) - s1 * h3) % P, h * p[2] * q[2] % P)


def double_mul(a, b, q):
    """a*G + b*q, affine x, or None at infinity."""
    g, k = (G[0], G[1], 1), (q[0], q[1], 1)
    both, r = jadd(g, k), (0, 1, 0)
    for i in range(255, -1, -1):
        r = jdbl(r)
        bits = (a >> i & 1, b >> i & 1)
        if bits == (1, 1):
            r = jadd(r, both)
        elif bits[0]:
            r = jadd(r, g)
        elif bits[1]:
            r = jadd(r, k)
    return None if not r[2] else r[0] * pow(r[2] * r[2], -1, P) % P


def sha256d(b):
    return hashlib.sha256(hashlib.sha256(b).digest()).digest()


def h160(b):
    return hashlib.new("ripemd160", hashlib.sha256(b).digest()).digest()


def point(pub):
    assert len(pub) == 33 and pub[0] in (2, 3), "the public key is not compressed"
    x = int.from_bytes(pub[1:], "big")
    y = pow(x * x * x + 7, (P + 1) // 4, P)
    assert y * y % P == (x * x * x + 7) % P, "the public key is not on the curve"
    return (x, y if y & 1 == pub[0] & 1 else P - y)


def der(sig):
    assert sig[-1] == 1, "not SIGHASH_ALL"
    b = sig[:-1]
    assert b[0] == 0x30 and b[1] == len(b) - 2 and b[2] == 2, "bad DER"
    rl = b[3]
    r, rest = b[4:4 + rl], b[4 + rl:]
    assert rest[0] == 2 and rest[1] == len(rest) - 2, "bad DER"
    s = rest[2:]
    for v in (r, s):
        assert v and not v[0] & 0x80 and not (len(v) > 1 and v[0] == 0 and not v[1] & 0x80), "not strict DER"
    r, s = int.from_bytes(r, "big"), int.from_bytes(s, "big")
    assert 0 < r < N and 0 < s <= N // 2, "r or s out of range, or not low-S"
    return r, s


def ecdsa_ok(pub, sig, digest):
    r, s = der(sig)
    w = pow(s, -1, N)
    x = double_mul(int.from_bytes(digest, "big") * w % N, r * w % N, point(pub))
    return x is not None and x % N == r


class Reader:
    def __init__(self, b):
        self.b, self.i = b, 0

    def take(self, n):
        assert self.i + n <= len(self.b), "truncated"
        v = self.b[self.i:self.i + n]
        self.i += n
        return v

    def num(self, n):
        return int.from_bytes(self.take(n), "little")

    def var(self):
        n = self.num(1)
        return n if n < 0xFD else self.num({0xFD: 2, 0xFE: 4, 0xFF: 8}[n])

    def blob(self):
        return self.take(self.var())


def varint(n):
    return bytes([n]) if n < 0xFD else b"\xfd" + n.to_bytes(2, "little") if n < 0x10000 else b"\xfe" + n.to_bytes(4, "little")


def parse(raw):
    r = Reader(raw)
    version = r.take(4)
    segwit = raw[4:6] == b"\0\1"
    if segwit:
        r.take(2)
    ins = [[r.take(36), r.blob(), r.take(4), []] for _ in range(r.var())]
    outs = [(r.num(8), r.blob()) for _ in range(r.var())]
    if segwit:
        for i in ins:
            i[3] = [r.blob() for _ in range(r.var())]
    lock = r.take(4)
    assert r.i == len(raw), "trailing bytes"
    return version, ins, outs, lock


def outs_bytes(outs):
    return b"".join(v.to_bytes(8, "little") + varint(len(s)) + s for v, s in outs)


def check(name, want_fee, raw, coins, spent, dest):
    version, ins, outs, lock = parse(raw)
    total = 0
    prevouts, seqs = b"".join(i[0] for i in ins), b"".join(i[2] for i in ins)
    hp, hs, ho = sha256d(prevouts), sha256d(seqs), sha256d(outs_bytes(outs))
    kinds = {"P2PKH": 0, "P2WPKH": 0}
    for n, (op, script, seq, witness) in enumerate(ins):
        assert op in coins, "input %d spends a coin that does not exist" % n
        assert op not in spent, "input %d: the coin is spent twice" % n
        sats, spk = coins[op]
        spent.add(op)
        total += sats
        if len(spk) == 25 and spk[:3] == b"\x76\xa9\x14" and spk[23:] == b"\x88\xac":
            r = Reader(script)
            sig, pub = r.take(r.num(1)), r.take(r.num(1))
            assert r.i == len(script) and not witness and h160(pub) == spk[3:23], "input %d: wrong key" % n
            pre = bytearray(version + varint(len(ins)))
            pre += b"".join(i[0] + (varint(25) + spk if k == n else b"\0") + i[2] for k, i in enumerate(ins))
            digest = sha256d(bytes(pre) + varint(len(outs)) + outs_bytes(outs) + lock + b"\1\0\0\0")
            kinds["P2PKH"] += 1
        elif len(spk) == 22 and spk[:2] == b"\0\x14":
            assert not script and len(witness) == 2, "input %d: witness shape" % n
            sig, pub = witness
            assert h160(pub) == spk[2:], "input %d: wrong key" % n
            code = b"\x19\x76\xa9\x14" + spk[2:] + b"\x88\xac"
            digest = sha256d(version + hp + hs + op + code + sats.to_bytes(8, "little") + seq + ho + lock + b"\1\0\0\0")
            kinds["P2WPKH"] += 1
        else:
            raise AssertionError("input %d: a script this check does not know" % n)
        assert ecdsa_ok(pub, sig, digest), "input %d: the signature does not verify" % n
    out = sum(v for v, _ in outs)
    fee = total - out
    if dest is not None:
        assert len(outs) == 1 and outs[0][1] == dest, "it does not pay the destination alone"
    if want_fee != "-":
        assert fee == int(want_fee), "fee %d, planned %s" % (fee, want_fee)
    base = len(version) + len(varint(len(ins))) + sum(36 + len(varint(len(i[1]))) + len(i[1]) + 4 for i in ins) + \
        len(varint(len(outs))) + len(outs_bytes(outs)) + 4
    vsize = (base * 3 + len(raw) + 3) // 4
    assert vsize <= 100000, "%d vB is over the standard limit" % vsize
    assert fee * 1000 >= vsize * 100000, "fee %d is under the relay rate for %d vB" % (fee, vsize)
    print("   OK %s: %d P2PKH + %d P2WPKH inputs verified, %d vB" % (name, kinds["P2PKH"], kinds["P2WPKH"], vsize))
    return out


def main():
    coins, spent, dest, arriving, seen, bad = {}, set(), None, 0, 0, 0
    for line in sys.stdin:
        f = line.split()
        if not f:
            continue
        if f[0] == "DEST":
            dest = bytes.fromhex(f[1]) if f[1] != "-" else None
        elif f[0] == "COIN":
            coins[bytes.fromhex(f[1])[::-1] + int(f[2]).to_bytes(4, "little")] = (int(f[3]), bytes.fromhex(f[4]))
        elif f[0] == "TX":
            seen += 1
            try:
                arriving += check(f[1], f[2], bytes.fromhex(f[3]), coins, spent, dest)
            except (AssertionError, KeyError, IndexError, ValueError) as e:
                bad += 1
                print("   BAD %s: %s" % (f[1], e))
    print("VERIFIED %d transactions, %d of %d coins, arriving %d, bad %d" % (seen, len(spent), len(coins), arriving, bad))
    sys.exit(1 if bad or not seen else 0)


if __name__ == "__main__":
    main()
