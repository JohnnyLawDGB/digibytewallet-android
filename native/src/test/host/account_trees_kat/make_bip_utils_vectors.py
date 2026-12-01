#!/usr/bin/env python3
"""Writes account_trees_kat's bip_utils_vectors.txt to stdout.

    python3 make_bip_utils_vectors.py > bip_utils_vectors.txt

Needs the third-party package bip_utils (the committed file was made with 2.12.1). It is NOT run by
run.sh or by CI, which only read the committed file: it is here so the file's origin can be checked
and the file made again. bip_utils does the BIP39 seed, the BIP32 derivation and the encodings; it
shares no code with the core or with account_model.py. Both phrases are published BIP39 test vectors.
"""
import bip_utils
from bip_utils import Base58Encoder, Bip39SeedGenerator, Bip32Slip10Secp256k1, P2PKHAddrEncoder, Hash160

SEEDS = [
    ("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", ""),
    ("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", "TREZOR"),
    ("legal winner thank year wave sausage worth useful legal winner thank yellow", ""),
    ("legal winner thank year wave sausage worth useful legal winner thank yellow", "TREZOR"),
]
def p2sh_p2wpkh(pub, ver):
    redeem = b"\x00\x14" + Hash160.QuickDigest(pub)
    return Base58Encoder.CheckEncode(ver + Hash160.QuickDigest(redeem))
print("# Account-tree address vectors from bip_utils %s (python), an implementation that shares no code" % bip_utils.__version__)
print("# with the core or with account_model.py. Paths m/44'/20'/0'/c/i (P2PKH) and m/49'/20'/0'/c/i")
print("# (P2SH-P2WPKH), BIP32 under \"Bitcoin seed\". Versions: mainnet P2PKH 0x1e, P2SH 0x3f; testnet")
print("# P2PKH 0x6f, P2SH 0xc4. Seeds: the four of derivation_profiles_kat, in its order.")
print("# acct <seed> <purpose> <net> <chain> <index> <address>     (50 receive, 30 change)")
for si, (phrase, pw) in enumerate(SEEDS):
    seed = Bip39SeedGenerator(phrase).Generate(pw)
    root = Bip32Slip10Secp256k1.FromSeed(seed)
    for purpose in (44, 49):
        acct = root.DerivePath("m/%d'/20'/0'" % purpose)
        for net, pkh, sh in (("main", b"\x1e", b"\x3f"), ("test", b"\x6f", b"\xc4")):
            for chain, n in ((0, 50), (1, 30)):
                if net == "test" and (si != 0): continue
                for i in range(n):
                    pub = acct.ChildKey(chain).ChildKey(i).PublicKey().RawCompressed().ToBytes()
                    a = P2PKHAddrEncoder.EncodeKey(pub, net_ver=pkh) if purpose == 44 else p2sh_p2wpkh(pub, sh)
                    print("acct %d %d %s %d %d %s" % (si, purpose, net, chain, i, a))
