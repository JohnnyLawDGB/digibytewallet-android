#!/usr/bin/env python3
"""Read THE DIGISCOPE LIST out of BRDigiId.h, for digiid_core_kat's SOURCE GATE.

The list is written once in shipped code, in the core's BRDigiId.h (BRDigiIdIsDigiScopeHost): since
Coinomi step 2 (task A3) Android reads it from the core, and the Kotlin copy (IdentityKeyPolicy.kt)
and this script's Kotlin reader are gone. run.sh holds the header's list to the hosts
digiid_core_kat_main.c names.

  header <preprocessed C>
      the string literals in the body of BRDigiIdIsDigiScopeHost, in the compiler's own
      preprocessing of BRDigiId.h (cc -E -P -DDIGIID_UNFIXED=0): comments are gone there, and of
      the test seams only the shipped lines are left

It prints one host per line, in source order. The reading is strict on purpose: whatever the
script does not follow stops it with a message, so a change it cannot read fails the gate
instead of being read wrong.

Usage: python3 -I digiscope_hosts.py header <file>
"""

import re
import sys


def fail(msg):
    sys.stderr.write("%s\n" % msg)
    sys.exit(1)


def plain_host(text, where):
    """A literal this script can print on a line of its own and compare byte for byte."""
    if not text or re.search(r'[^\x21-\x7e]|[\\$"]', text):
        fail("%s holds a literal that is not plain printable ASCII (%r): cannot read it" % (where, text))
    return text


def header_hosts(path):
    src = open(path, encoding="utf-8", errors="replace").read()
    name = "BRDigiIdIsDigiScopeHost"
    found = [m for m in re.finditer(r"\b%s\s*\([^()]*\)\s*\{" % name, src)]
    if len(found) != 1:
        fail("%s is defined %d times in the preprocessed header" % (name, len(found)))
    i, depth, hosts, after_string = found[0].end(), 1, [], False
    while depth:
        if i >= len(src):
            fail("%s's body is not closed" % name)
        ch = src[i]
        if ch == '"':
            m = re.compile(r'"((?:[^"\\\n]|\\.)*)"').match(src, i)
            if not m:
                fail("a string in %s's body is not closed" % name)
            if after_string:
                fail("%s's body holds two string literals side by side (a concatenation): cannot read it" % name)
            hosts.append(plain_host(m.group(1), "%s's body" % name))
            after_string, i = True, m.end()
            continue
        if ch == "'":
            m = re.compile(r"'(?:[^'\\\n]|\\.)+'").match(src, i)
            if not m:
                fail("a character constant in %s's body is not closed" % name)
            after_string, i = False, m.end()
            continue
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
        if not ch.isspace():
            after_string = False
        i += 1
    if not hosts:
        fail("%s's body holds no string literal: the list is no longer written there" % name)
    return hosts


def main(argv):
    if len(argv) != 3 or argv[1] != "header":
        fail("usage: python3 -I digiscope_hosts.py header <file>")
    hosts = header_hosts(argv[2])
    if len(set(hosts)) != len(hosts):
        fail("a host is written twice: %s" % " ".join(hosts))
    for host in hosts:
        print(host)


main(sys.argv)
