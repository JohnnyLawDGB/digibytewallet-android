#!/usr/bin/env python3
"""A throwaway Komodo Wallet phrase and the coins to fund it, for a trial of Recover funds (KOMODO-PHRASE).

Offline: no network, no files read but this repo's word list and test vectors. NEVER give it, or type into the trial,
the phrase of a real wallet: it makes its own, for coins that are to be swept and nothing else.

  new   makes a 24-word phrase, prints its two Komodo addresses (the key is a hash of the phrase, as Komodo makes it)
        and writes a folder (mode 0700):
          phrase.txt    the phrase. Delete it when the trial is over.
          funding.tsv   one coin a line: number, address, DGB
          outputs.hex   a transaction with those outputs and no input, for a DigiByte Core wallet to fund and sign.
                        (createrawtransaction takes an address once, so it cannot make many coins on one address.)
  --self-test           checks the key and the addresses against vectors/phrase-key, and the transaction's own bytes

How many coins: a sweep takes up to 624 in one transaction. 640 give two transactions, 1,300 give three. More than
about 1,880 are refused: the commands below hand the transaction over as one shell argument, which Linux limits to
131,072 bytes. For a larger trial make two of them. They need not
be worth much: 0.005 to 0.02 DGB each, and two larger ones that must go out first.

  python3 -I scripts/komodo-trial.py new --coins 1300 --out /somewhere/private/trial
  H=$(cat /somewhere/private/trial/outputs.hex)
  F=$(digibyte-cli fundrawtransaction "$H" '{"fee_rate":110}' false | jq -r .hex)     # false: no witness in it yet
  S=$(digibyte-cli signrawtransactionwithwallet "$F" | jq -r .hex)
  digibyte-cli testmempoolaccept "[\\"$S\\"]"                                           # look before sending
  digibyte-cli sendrawtransaction "$S"
"""

import argparse
import hashlib
import importlib.util
import os
import secrets
import sys

sys.dont_write_bytecode = True
CORE = os.environ.get("CORE_DIR") or os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "native", "src", "main", "jni", "digibytewallet-core")
SATS = 100_000_000
MAX_ARG = 131_072      # Linux, MAX_ARG_STRLEN: one argument, with its closing zero byte
FUNDING_ROOM = 3_000   # hex characters the node's wallet adds before the last command: about 9 signed inputs and the change


def load(*path):
    spec = importlib.util.spec_from_file_location(path[-1][:-3] + "_" + path[-2].replace("-", "_"), os.path.join(CORE, *path))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


curve = load("vectors", "recovery-derivation", "independent.py")
komodo = load("vectors", "phrase-key", "independent.py")


def words():
    src = open(os.path.join(CORE, "BRBIP39WordsEn.h"), encoding="utf-8").read()
    found = [w for w in src[src.index("{"):].split('"')[1::2] if w.isalpha()]
    assert len(found) == 2048 and found == sorted(found) and (found[0], found[-1]) == ("abandon", "zoo"), "the word list"
    return found


def mnemonic(entropy):
    bits = int.from_bytes(entropy + hashlib.sha256(entropy).digest()[:1], "big")
    return " ".join(words()[bits >> 11 * (23 - i) & 2047] for i in range(24))


def addresses(phrase):
    point = curve.mul(int.from_bytes(komodo.phrase_key(phrase), "big"))
    return curve.address(point, 0), curve.address(point, 1), curve.h160(curve.ser(point))


def coins(n, segwit):
    """(segwit?, sats): two larger ones, the rest 0.005 to 0.02 DGB, none worth another's amount by design."""
    small = [500_000 + secrets.randbelow(1_500_000) for _ in range(n - 2)]
    small.insert(n // 3, 50_000_000)
    small.insert(n // 2, 30_000_000)
    return [(i >= n - segwit, sats) for i, sats in enumerate(small)]


def varint(n):
    return bytes([n]) if n < 0xFD else b"\xfd" + n.to_bytes(2, "little")


def outputs_hex(pkh, coin_list):
    """Version 2, no input, the outputs, no lock time."""
    outs = b""
    for segwit, sats in coin_list:
        script = b"\x00\x14" + pkh if segwit else b"\x76\xa9\x14" + pkh + b"\x88\xac"
        outs += sats.to_bytes(8, "little") + varint(len(script)) + script
    return (b"\2\0\0\0" + varint(0) + varint(len(coin_list)) + outs + b"\0\0\0\0").hex()


def too_long(n, segwit):
    """Whether n coins, funded and signed, no longer fit in the one argument the last commands pass: '["<hex>"]'."""
    size = len(outputs_hex(bytes(20), [(i < segwit, 1) for i in range(n)]))
    return size + FUNDING_ROOM + len('[""]') + 1 > MAX_ARG


def most_coins(segwit):
    n = 3
    while not too_long(n + 1, segwit):
        n += 1
    return n


def new(args):
    if args.coins < 3 or not 0 <= args.segwit < args.coins - 2:
        sys.exit("--coins is 3 or more, and --segwit at least 3 fewer than that")
    if too_long(args.coins, args.segwit):
        sys.exit("%d coins make a transaction too long for one shell argument (%d bytes), so digibyte-cli could not be "
                 "given it. Nothing was written. Use --coins %d or fewer, or make two trials."
                 % (args.coins, MAX_ARG, most_coins(args.segwit)))
    phrase = mnemonic(secrets.token_bytes(32))
    legacy, segwit, pkh = addresses(phrase)
    todo = coins(args.coins, args.segwit)
    os.makedirs(args.out, mode=0o700)   # never into a folder that is there
    for name, text in (("phrase.txt", phrase + "\n"),
                       ("funding.tsv", "".join("%d\t%s\t%d.%08d\n" % (i + 1, segwit if s else legacy, v // SATS, v % SATS)
                                               for i, (s, v) in enumerate(todo))),
                       ("outputs.hex", outputs_hex(pkh, todo) + "\n")):
        with os.fdopen(os.open(os.path.join(args.out, name), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as f:
            f.write(text)
    total = sum(v for _, v in todo)
    txs = (len(todo) - 1) // 624 + 1
    fee = txs * 4_400 + len(todo) * 16_000
    print("Komodo addresses: %s  %s" % (legacy, segwit))
    print("Coins: %d (%d on dgb1q), %.8f DGB in all, plus the funding fee" % (len(todo), args.segwit, total / SATS))
    print("Recover funds should then say: %d transaction(s), fee %.8f DGB, arriving %.8f DGB" % (txs, fee / SATS, (total - fee) / SATS))
    print("Written to %s: phrase.txt, funding.tsv, outputs.hex" % args.out)


def self_test():
    n = 0
    for line in open(os.path.join(CORE, "vectors", "phrase-key", "independent.txt"), encoding="utf-8"):
        if line.startswith("key "):
            _, key, _, legacy, segwit, phrase = line.rstrip("\n").split(" ", 5)
            assert komodo.phrase_key(phrase).hex() == key and addresses(phrase)[:2] == (legacy, segwit), phrase
            n += 1
    assert n == 6
    assert mnemonic(bytes(32)) == "abandon " * 23 + "art"                       # BIP39's own 24-word vectors
    assert mnemonic(b"\xff" * 32) == "zoo " * 23 + "vote"
    todo = coins(1300, 3)
    assert len(todo) == 1300 and sum(s for s, _ in todo) == 3 and sorted(v for _, v in todo)[-2:] == [30_000_000, 50_000_000]
    raw = bytes.fromhex(outputs_hex(b"\x11" * 20, todo))
    assert raw[:8] == b"\2\0\0\0\0\xfd" + (1300).to_bytes(2, "little") and len(raw) == 12 + 1297 * 34 + 3 * 31
    most = most_coins(3)
    assert 1_850 < most < 1_900 and too_long(most + 1, 3) and not too_long(1300, 3)
    assert len('["%s"]' % outputs_hex(b"\x11" * 20, coins(most, 3))) + FUNDING_ROOM < MAX_ARG
    assert len('["%s"]' % outputs_hex(b"\x11" * 20, coins(1_930, 3))) >= MAX_ARG     # what no shell would take
    print("PASS: komodo-trial self-test")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--self-test", action="store_true")
    sub = p.add_subparsers(dest="command")
    make = sub.add_parser("new")
    make.add_argument("--coins", type=int, default=640)
    make.add_argument("--segwit", type=int, default=3, help="how many of them go to the dgb1q address")
    make.add_argument("--out", required=True)
    a = p.parse_args()
    if a.self_test:
        self_test()
    elif a.command == "new":
        new(a)
    else:
        p.print_help()
