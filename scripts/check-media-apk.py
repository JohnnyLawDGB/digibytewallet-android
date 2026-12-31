#!/usr/bin/env python3
"""The media player that is in a built app is the small one, read from the APK or AAB itself.

The wallet plays a DigiAsset's video or song with Media3's ExoPlayer over one local file. Media3 also has code to
open addresses, ask licence servers, run downloads and parse a dozen more containers. None of it is named by the
wallet, and R8 then leaves it out. A source check cannot show that R8 did, and one careless constructor
(ExoPlayer.Builder(context)) brings all of it back. So this reads the classes the built app defines, puts their
names back with the build's R8 mapping, and fails if any class on FORBIDDEN is there.

It also fails if an APK asks for a permission not on PERMISSIONS: a dependency's manifest can add one with no line
of ours. (WAKE_LOCK is on it because WorkManager needs it, and has asked for it in every release. Media3 asks for
it too. The player never takes one: MediaSourceGateTest.)

Usage: scripts/check-media-apk.py [--expect-player] <apk-or-aab> <mapping.txt>
         --expect-player   fail if the player is not in the build, so that a pass says something
       scripts/check-media-apk.py --self-test
"""
import glob, os, re, struct, subprocess, sys, zipfile

M = "androidx.media3."
# A name ending in "." is a package and all under it. Any other is a class and what is nested in it.
FORBIDDEN = [M + n for n in (
    # Containers the wallet does not open. MP4, MP3 and WAV are the ones it does.
    "extractor.ts.", "extractor.flv.", "extractor.avi.", "extractor.amr.", "extractor.mkv.", "extractor.ogg.", "extractor.flac.",
    "extractor.jpeg.",
    "extractor.png.", "extractor.bmp.", "extractor.webp.", "extractor.heif.", "extractor.avif.",
    "extractor.DefaultExtractorsFactory",
    # Subtitles: only the interface its parsers are handed is there.
    "extractor.text.cea.", "extractor.text.dvb.", "extractor.text.pgs.", "extractor.text.ssa.", "extractor.text.subrip.",
    "extractor.text.ttml.", "extractor.text.tx3g.", "extractor.text.webvtt.", "extractor.text.DefaultSubtitleParserFactory",
    # Anything that opens more than the one file.
    "exoplayer.source.DefaultMediaSourceFactory", "datasource.DefaultHttpDataSource", "datasource.DefaultDataSource",
    "datasource.FileDataSource", "datasource.ContentDataSource", "datasource.AssetDataSource",
    "datasource.RawResourceDataSource", "datasource.UdpDataSource", "datasource.DataSchemeDataSource",
    "datasource.cache.", "datasource.okhttp.", "datasource.cronet.", "datasource.rtmp.",
    "exoplayer.dash.", "exoplayer.hls.", "exoplayer.smoothstreaming.", "exoplayer.rtsp.",
    # Licences, background downloads, sessions and screens.
    "exoplayer.drm.DefaultDrmSessionManager", "exoplayer.drm.HttpMediaDrmCallback", "exoplayer.drm.FrameworkMediaDrm",
    "exoplayer.offline.", "session.", "ui.", "cast.",
)]
OURS = "app.aroundtheblock.wallet.media.AssetMediaPlayer"
THEIRS = M + "exoplayer.ExoPlayer$Builder"

PERMISSIONS = {"android.permission." + n for n in (
    "INTERNET", "ACCESS_NETWORK_STATE", "CAMERA", "USE_BIOMETRIC", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_DATA_SYNC",
    "POST_NOTIFICATIONS", "HIDE_OVERLAY_WINDOWS",
    # WorkManager's, but for the one above that is ours as well.
    "WAKE_LOCK", "RECEIVE_BOOT_COMPLETED",
    # androidx.biometric's, for Android before 9.
    "USE_FINGERPRINT",
)}


def classes_of_dex(d):
    """The classes one dex file defines, as a.b.C$D."""
    if d[:4] != b"dex\n":
        raise ValueError("not a dex file")
    u32 = lambda at: struct.unpack_from("<I", d, at)[0]
    strings, types, n, defs = u32(60), u32(68), u32(96), u32(100)
    out = []
    for i in range(n):
        at = u32(strings + 4 * u32(types + 4 * u32(defs + 32 * i)))
        while d[at] & 0x80:  # the length, LEB128
            at += 1
        out.append(d[at + 1:d.index(b"\0", at + 1)].decode("utf-8", "replace")[1:-1].replace("/", "."))
    return out


def original_names(mapping):
    """R8's new name -> the names in the source, the class's own first.

    A class has several when R8 merged others into it, or moved their code there. Those have no line of their own;
    they show only in front of a member's name: `3:9:int a.b.Merged.read(byte[]):12:18 -> c`.
    """
    out, here = {}, None
    for line in mapping:
        m = re.match(r"^(\S+) -> (\S+):\s*$", line)
        if m:
            here = out.setdefault(m.group(2), [])
            here.insert(0, m.group(1))
        elif here is not None:
            m = re.match(r"^\s+(?:\d+:\d+:)?\S+ ([\w.$]+)\.[\w$<>-]+(?:\(.*)? -> \S+$", line) or \
                re.match(r"^\s+(?:\d+:\d+:)?\S+ ([\w.$]+)\.[\w$<>-]+\(", line)
            if m and m.group(1) not in here:
                here.append(m.group(1))
    return out


def problems(defined, names, expect_player):
    """What is wrong with a build that defines these classes, renamed by `names`."""
    if not names:
        return ["the mapping names no class: this is not an R8 mapping.txt, and nothing was checked"]
    if not any(c in names and names[c][0] != c for c in defined):
        return ["no class of the build is renamed by this mapping: it is another build's, and nothing was checked"]
    there = {n for c in defined for n in names.get(c, [c])}
    out = []
    for f in FORBIDDEN:
        hits = sorted(c for c in there if (c.startswith(f) if f.endswith(".") else c == f or c.startswith(f + "$")))
        if hits:
            out.append(f"{f} is in the build: {', '.join(hits[:4])}{' ...' if len(hits) > 4 else ''}")
    if THEIRS in there and OURS not in there:
        out.append(f"Media3's player is in the build and the wallet's ({OURS}) is not: something else starts one")
    if expect_player and not (OURS in there and THEIRS in there):
        out.append(f"the player is not in this build ({OURS}), so the lines above show nothing")
    return out


def permission_problems(dump):
    asked = set(re.findall(r"^uses-permission(?:-sdk-\d+)?: name='([^']+)'", dump, re.M))
    own = re.search(r"^package: (\S+)", dump, re.M)
    if not own or not asked:
        return ["aapt2 printed no package or no permission; its format may have changed"]
    # AndroidX declares one of the app's own, named after its package.
    extra = sorted(p for p in asked if p not in PERMISSIONS and not p.startswith(own.group(1) + "."))
    return [f"asks for a permission not on the list: {', '.join(extra)}"] if extra else []


def aapt2():
    if os.environ.get("AAPT2"):
        return os.environ["AAPT2"]
    home = os.environ.get("ANDROID_HOME") or os.path.expanduser("~/Android/Sdk")
    found = glob.glob(home + "/build-tools/*/aapt2")
    if not found:
        sys.exit("FAIL: aapt2 not found; set AAPT2 or ANDROID_HOME")
    return max(found, key=lambda p: [int(n) for n in re.findall(r"\d+", p.split("/")[-2])])


def check(app, mapping, expect_player):
    with zipfile.ZipFile(app) as z:
        dexes = [n for n in z.namelist() if re.fullmatch(r"(?:[^/]+/dex/)?classes\d*\.dex", n)]
        defined = [c for n in dexes for c in classes_of_dex(z.read(n))]
    if not defined:
        sys.exit(f"FAIL: {app}: no class found in it")
    with open(mapping, encoding="utf-8") as m:
        bad = problems(defined, original_names(m), expect_player)
    if app.endswith(".apk"):
        bad += permission_problems(subprocess.run([aapt2(), "dump", "permissions", app], check=True, capture_output=True, text=True).stdout)
    for b in bad:
        print(f"FAIL: {b}")
    if not bad:
        print(f"ok: {app}: {len(defined)} classes, none of the player parts the wallet does not use")
    return not bad


def self_test():
    """Each wrong build must be called wrong, and the right one right."""
    def dex(*names):
        # The parts classes_of_dex reads: header, string offsets, type ids, class definitions, strings.
        n, strings = len(names), 112
        types, defs = strings + 4 * n, strings + 8 * n
        at, data = defs + 32 * n, b""
        head = bytearray(b"dex\n035\0".ljust(112, b"\0"))
        for place, value in ((60, strings), (68, types), (96, n), (100, defs)):
            struct.pack_into("<I", head, place, value)
        offsets = []
        for name in names:
            offsets.append(at + len(data))
            text = ("L" + name.replace(".", "/") + ";").encode()
            data += bytes([len(text)]) + text + b"\0"
        return bytes(head) + struct.pack(f"<{n}I", *offsets) + struct.pack(f"<{n}I", *range(n)) + \
            b"".join(struct.pack("<I", i) + bytes(28) for i in range(n)) + data

    lines = [f"{OURS} -> a.a:\n", "    int x -> a\n", f"{THEIRS} -> a.b:\n", f"{M}extractor.mp4.Mp4Extractor -> a.c:\n",
             f"{M}extractor.ts.TsExtractor -> a.d:\n", f"{M}datasource.DefaultHttpDataSource$Factory -> a.e:\n",
             f"{M}datasource.DefaultDataSourceX -> a.f:\n", "# comment\n",
             "x.Y -> a.g:\n", f"    1:4:int {M}extractor.flv.FlvExtractor.read(int,x.Z):10:13 -> a\n",
             "x.W -> a.h:\n", f"    1:4:{M}extractor.flv.FlvExtractor read({M}extractor.flv.FlvExtractor):10:13 -> a\n"]
    names = original_names(lines)
    good = classes_of_dex(dex("a.a", "a.b", "a.c", "a.f"))
    cases = [
        ("the wallet's player", problems(good, names, True), None),
        ("no player, none expected", problems(["a.c"], names, False), None),
        ("no player, one expected", problems(["a.c"], names, True), "not in this build"),
        ("a transport stream parser", problems(good + ["a.d"], names, True), "extractor.ts."),
        ("a class nested in a forbidden one", problems(good + ["a.e"], names, True), "DefaultHttpDataSource"),
        ("a class merged into another", problems(good + ["a.g"], names, True), "extractor.flv."),
        ("a class only spoken of", problems(good + ["a.h"], names, True), None),
        ("one that kept its name", problems(good + [M + "session.MediaSession"], names, True), "session."),
        ("a player somebody else starts", problems(["a.b"], names, False), "something else"),
        ("another build's mapping", problems(["z.z"], names, False), "another build's"),
        ("no mapping", problems(good, {}, False), "not an R8 mapping"),
        ("the listed permissions", permission_problems("package: a.b\nuses-permission: name='android.permission.CAMERA'\nuses-permission: name='a.b.X'\n"), None),
        ("a new permission", permission_problems("package: a.b\nuses-permission: name='android.permission.RECORD_AUDIO'\n"), "RECORD_AUDIO"),
        ("no output", permission_problems(""), "format"),
    ]
    ok = True
    for what, bad, want in cases:
        right = (not bad) if want is None else any(want in b for b in bad)
        ok &= right
        print(f"{'ok' if right else 'WRONG'}: {what}: {bad or 'passes'}")
    return ok


if __name__ == "__main__":
    args = sys.argv[1:]
    if args == ["--self-test"]:
        sys.exit(0 if self_test() else 1)
    expect = "--expect-player" in args
    args = [a for a in args if a != "--expect-player"]
    if len(args) != 2:
        sys.exit(__doc__)
    sys.exit(0 if check(args[0], args[1], expect) else 1)
