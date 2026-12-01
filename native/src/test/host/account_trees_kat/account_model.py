#!/usr/bin/env python3
"""An independent model of the wallet's account-tree addresses, for account_trees_kat (run.sh).

BIP39 phrase -> seed (PBKDF2-HMAC-SHA512) -> BIP32 master key under "Bitcoin seed" ->
m/purpose'/20'/0'/chain/index -> the address:
    purpose 44   P2PKH           Base58Check(version || hash160(pubkey))
    purpose 49   P2SH-P2WPKH     Base58Check(version || hash160(0x00 0x14 hash160(pubkey)))
DigiByte mainnet versions: P2PKH 0x1e, P2SH 0x3f.

Python's standard library only, and of hashlib only SHA-256, SHA-512 and PBKDF2 (RIPEMD-160 is written
out below: an OpenSSL without its legacy provider gives hashlib none). It shares no code with the core,
with bip_utils, or with the other models in this repository: the curve arithmetic, BIP32, RIPEMD-160
and Base58Check are written here. It reads no file and holds no expected answer; whoever runs it
compares what it prints with literals kept elsewhere (account_trees_kat_main.c, MODEL[]).

Usage:  python3 -I account_model.py
Output: one line per address, "MODEL <purpose> <chain> <index> <address>", for the first receive
(chain 0) and the first change (chain 1) address of each account of the public BIP39 test phrase
"abandon ... about" with no passphrase.
"""
import hashlib
import hmac
import sys
import unicodedata

FIELD = 2**256 - 2**32 - 977
ORDER = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
GEN = (0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798,
       0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8)
HARD = 0x80000000


def ec_add(p, q):
    if p is None:
        return q
    if q is None:
        return p
    (x1, y1), (x2, y2) = p, q
    if x1 == x2:
        if (y1 + y2) % FIELD == 0:
            return None
        lam = 3 * x1 * x1 * pow(2 * y1, FIELD - 2, FIELD)
    else:
        lam = (y2 - y1) * pow(x2 - x1, FIELD - 2, FIELD)
    lam %= FIELD
    x3 = (lam * lam - x1 - x2) % FIELD
    return x3, (lam * (x1 - x3) - y1) % FIELD


def ec_mul(scalar):
    acc, addend = None, GEN
    while scalar:
        if scalar & 1:
            acc = ec_add(acc, addend)
        addend = ec_add(addend, addend)
        scalar >>= 1
    return acc


def compressed(secret):
    x, y = ec_mul(secret)
    return bytes([2 + (y & 1)]) + x.to_bytes(32, 'big')


def child(secret, chain_code, index):
    if index & HARD:
        data = b'\x00' + secret.to_bytes(32, 'big')
    else:
        data = compressed(secret)
    mac = hmac.new(chain_code, data + index.to_bytes(4, 'big'), hashlib.sha512).digest()
    tweak = int.from_bytes(mac[:32], 'big')
    assert tweak < ORDER
    out = (tweak + secret) % ORDER
    assert out != 0
    return out, mac[32:]


def secret_at(seed, path):
    mac = hmac.new(b'Bitcoin seed', seed, hashlib.sha512).digest()
    secret, chain_code = int.from_bytes(mac[:32], 'big'), mac[32:]
    for index in path:
        secret, chain_code = child(secret, chain_code, index)
    return secret


# ---- RIPEMD-160, from its specification ---------------------------------------------------------
_RL = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
       7, 4, 13, 1, 10, 6, 15, 3, 12, 0, 9, 5, 2, 14, 11, 8,
       3, 10, 14, 4, 9, 15, 8, 1, 2, 7, 0, 6, 13, 11, 5, 12,
       1, 9, 11, 10, 0, 8, 12, 4, 13, 3, 7, 15, 14, 5, 6, 2,
       4, 0, 5, 9, 7, 12, 2, 10, 14, 1, 3, 8, 11, 6, 15, 13]
_RR = [5, 14, 7, 0, 9, 2, 11, 4, 13, 6, 15, 8, 1, 10, 3, 12,
       6, 11, 3, 7, 0, 13, 5, 10, 14, 15, 8, 12, 4, 9, 1, 2,
       15, 5, 1, 3, 7, 14, 6, 9, 11, 8, 12, 2, 10, 0, 4, 13,
       8, 6, 4, 1, 3, 11, 15, 0, 5, 12, 2, 13, 9, 7, 10, 14,
       12, 15, 10, 4, 1, 5, 8, 7, 6, 2, 13, 14, 0, 3, 9, 11]
_SL = [11, 14, 15, 12, 5, 8, 7, 9, 11, 13, 14, 15, 6, 7, 9, 8,
       7, 6, 8, 13, 11, 9, 7, 15, 7, 12, 15, 9, 11, 7, 13, 12,
       11, 13, 6, 7, 14, 9, 13, 15, 14, 8, 13, 6, 5, 12, 7, 5,
       11, 12, 14, 15, 14, 15, 9, 8, 9, 14, 5, 6, 8, 6, 5, 12,
       9, 15, 5, 11, 6, 8, 13, 12, 5, 12, 13, 14, 11, 8, 5, 6]
_SR = [8, 9, 9, 11, 13, 15, 15, 5, 7, 7, 8, 11, 14, 14, 12, 6,
       9, 13, 15, 7, 12, 8, 9, 11, 7, 7, 12, 7, 6, 15, 13, 11,
       9, 7, 15, 11, 8, 6, 6, 14, 12, 13, 5, 14, 13, 13, 7, 5,
       15, 5, 8, 11, 14, 14, 6, 14, 6, 9, 12, 9, 12, 5, 15, 8,
       8, 5, 12, 9, 12, 5, 14, 6, 8, 13, 6, 5, 15, 13, 11, 11]
_KL = [0x00000000, 0x5A827999, 0x6ED9EBA1, 0x8F1BBCDC, 0xA953FD4E]
_KR = [0x50A28BE6, 0x5C4DD124, 0x6D703EF3, 0x7A6D76E9, 0x00000000]
M32 = 0xFFFFFFFF


def _rotl(v, n):
    return ((v << n) | (v >> (32 - n))) & M32


def _mix(rnd, b, c, d):
    if rnd == 0:
        return b ^ c ^ d
    if rnd == 1:
        return (b & c) | (~b & M32 & d)
    if rnd == 2:
        return (b | (~c & M32)) ^ d
    if rnd == 3:
        return (b & d) | (c & (~d & M32))
    return b ^ (c | (~d & M32))


def ripemd160(message):
    state = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0]
    padded = message + b'\x80' + b'\x00' * ((55 - len(message)) % 64) + (8 * len(message)).to_bytes(8, 'little')
    for off in range(0, len(padded), 64):
        words = [int.from_bytes(padded[off + 4 * i:off + 4 * i + 4], 'little') for i in range(16)]
        al, bl, cl, dl, el = state
        ar, br, cr, dr, er = state
        for j in range(80):
            rnd = j // 16
            t = (_rotl((al + _mix(rnd, bl, cl, dl) + words[_RL[j]] + _KL[rnd]) & M32, _SL[j]) + el) & M32
            al, el, dl, cl, bl = el, dl, _rotl(cl, 10), bl, t
            t = (_rotl((ar + _mix(4 - rnd, br, cr, dr) + words[_RR[j]] + _KR[rnd]) & M32, _SR[j]) + er) & M32
            ar, er, dr, cr, br = er, dr, _rotl(cr, 10), br, t
        t = (state[1] + cl + dr) & M32
        state[1] = (state[2] + dl + er) & M32
        state[2] = (state[3] + el + ar) & M32
        state[3] = (state[4] + al + br) & M32
        state[4] = (state[0] + bl + cr) & M32
        state[0] = t
    return b''.join(v.to_bytes(4, 'little') for v in state)


def hash160(data):
    return ripemd160(hashlib.sha256(data).digest())


ALPHABET = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'


def base58check(payload):
    full = payload + hashlib.sha256(hashlib.sha256(payload).digest()).digest()[:4]
    number, text = int.from_bytes(full, 'big'), ''
    while number:
        number, rem = divmod(number, 58)
        text = ALPHABET[rem] + text
    return '1' * (len(full) - len(full.lstrip(b'\x00'))) + text


def account_address(seed, purpose, chain, index):
    pub = compressed(secret_at(seed, [purpose | HARD, 20 | HARD, 0 | HARD, chain, index]))
    if purpose == 44:
        return base58check(b'\x1e' + hash160(pub))
    if purpose == 49:
        return base58check(b'\x3f' + hash160(b'\x00\x14' + hash160(pub)))
    raise ValueError(purpose)


def main():
    assert ripemd160(b'abc').hex() == '8eb208f7e05d987a9b044a8e98c6b087f15a0bfc'   # the specification's vector
    phrase = ' '.join(['abandon'] * 11 + ['about'])
    seed = hashlib.pbkdf2_hmac('sha512', unicodedata.normalize('NFKD', phrase).encode(),
                               'mnemonic'.encode(), 2048, 64)
    for purpose in (44, 49):
        for chain in (0, 1):
            print('MODEL %d %d 0 %s' % (purpose, chain, account_address(seed, purpose, chain, 0)))
    return 0


if __name__ == '__main__':
    sys.exit(main())
