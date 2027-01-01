#!/usr/bin/env python3
"""The media player that is in a built app is the small one, read from the APK or AAB itself.

The wallet plays a DigiAsset's video or song with Media3's ExoPlayer over one local file. Media3 also has code to
open addresses, ask licence servers, run downloads and parse a dozen more containers. None of it is named by the
wallet, and R8 then leaves it out. A source check cannot show that R8 did, and one careless constructor
(ExoPlayer.Builder(context)) brings all of it back. So this reads the classes the built app defines, puts their
names back with the build's R8 mapping, and fails if any class on FORBIDDEN is there.

It also fails if the manifest asks for a permission not on PERMISSIONS, or declares a service, receiver, provider or
activity not on COMPONENTS: a dependency's manifest can add either with no line of ours. (WAKE_LOCK is on it because WorkManager needs it, and has asked for it in every release. Media3 asks for
it too. The player never takes one: MediaSourceGateTest.)

The mapping must be the build's own: R8 writes one id into both, and they are compared. Short names such as a.b are
in every mapping, so another build's would rename some classes and pass.

Usage: scripts/check-media-apk.py [--expect-player] <apk-or-aab> <mapping.txt>
         --expect-player   fail if the player is not in the build, all the way from the tap to the parsers and the
                           decoder, so that a pass says something
       scripts/check-media-apk.py --self-test
"""
import glob, os, re, struct, subprocess, sys, tempfile, zipfile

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
    "exoplayer.source.DefaultMediaSourceFactory", "exoplayer.dash.", "exoplayer.hls.", "exoplayer.smoothstreaming.", "exoplayer.rtsp.",
    # Licences, background downloads, sessions and screens.
    "exoplayer.drm.DefaultDrmSessionManager", "exoplayer.drm.HttpMediaDrmCallback", "exoplayer.drm.FrameworkMediaDrm",
    "exoplayer.offline.", "session.", "ui.", "cast.",
    # Text, metadata and picture renderers.
    "exoplayer.DefaultRenderersFactory", "exoplayer.text.", "exoplayer.metadata.", "exoplayer.image.",
)]
# Of the package whose classes open things, the interfaces and the request are all there may be. By what is allowed,
# because a new version can bring a new way to open an address.
SOURCES = M + "datasource."
SOURCES_ALLOWED = {SOURCES + n for n in ("DataSource", "DataSourceException", "DataSourceUtil", "DataSpec", "StatsDataSource", "TransferListener")}
OURS = "app.aroundtheblock.wallet.media.AssetMediaPlayer"
THEIRS = M + "exoplayer.ExoPlayer$Builder"
# Methods on the way from the tap to the sound. R8 cuts whatever cannot run, and a player nothing can start keeps its
# outer classes and little else: then the list above is clean because there is nothing to find.
PATH = ["app.aroundtheblock.wallet.media." + n for n in ("HeldOutput.seekMap", "TrackRules.refusal")] + [M + n for n in (
    "exoplayer.source.ProgressiveMediaPeriod$ExtractingLoadable.load", "extractor.mp4.Mp4Extractor.read",
    "extractor.mp4.FragmentedMp4Extractor.read", "extractor.mp3.Mp3Extractor.read", "extractor.wav.WavExtractor.read",
    "exoplayer.mediacodec.MediaCodecRenderer.render",
)]

PERMISSIONS = {"android.permission." + n for n in (
    "INTERNET", "ACCESS_NETWORK_STATE", "CAMERA", "USE_BIOMETRIC", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_DATA_SYNC",
    "POST_NOTIFICATIONS", "HIDE_OVERLAY_WINDOWS",
    # WorkManager's, but for the one above that is ours as well.
    "WAKE_LOCK", "RECEIVE_BOOT_COMPLETED",
    # androidx.biometric's, for Android before 9.
    "USE_FINGERPRINT",
)}

COMPONENTS = {
    "app.aroundtheblock.wallet.MainActivity", "app.aroundtheblock.wallet.service.SyncService",
    "com.journeyapps.barcodescanner.CaptureActivity",
    "androidx.startup.InitializationProvider", "androidx.camera.core.impl.MetadataHolderService",
    "androidx.room.MultiInstanceInvalidationService", "androidx.profileinstaller.ProfileInstallReceiver",
} | {"androidx.work.impl." + n for n in (
    "background.systemalarm.SystemAlarmService", "background.systemjob.SystemJobService", "foreground.SystemForegroundService",
    "utils.ForceStopRunnable$BroadcastReceiver", "background.systemalarm.ConstraintProxy$BatteryChargingProxy",
    "background.systemalarm.ConstraintProxy$BatteryNotLowProxy", "background.systemalarm.ConstraintProxy$StorageNotLowProxy",
    "background.systemalarm.ConstraintProxy$NetworkStateProxy", "background.systemalarm.RescheduleReceiver",
    "background.systemalarm.ConstraintProxyUpdateReceiver", "diagnostics.DiagnosticsReceiver",
)}


def map_ids(dexes):
    """The ids of the mappings R8 wrote with these dex files, from the marker it leaves in them."""
    return {m.decode() for d in dexes for m in re.findall(rb'~~R8\{[^}]*"pg-map-id":"([0-9a-f]+)"', d)}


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


def original_names(mapping, methods=None):
    """R8's new name -> the names in the source, the class's own first. Fills `methods` with each a.b.Class.method met.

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
            if methods is not None:
                m = re.match(r"^\s+(?:\d+:\d+:)?\S+ ([\w.$<>-]+)\(", line)
                if m:
                    methods.add(m.group(1) if "." in m.group(1) else here[0] + "." + m.group(1))
            m = re.match(r"^\s+(?:\d+:\d+:)?\S+ ([\w.$]+)\.[\w$<>-]+(?:\(.*)? -> \S+$", line) or \
                re.match(r"^\s+(?:\d+:\d+:)?\S+ ([\w.$]+)\.[\w$<>-]+\(", line)
            if m and m.group(1) not in here:
                here.append(m.group(1))
    return out


def problems(defined, names, expect_player, methods=()):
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
    others = sorted(c for c in there if c.startswith(SOURCES) and c.split("$")[0] not in SOURCES_ALLOWED)
    if others:
        out.append(f"{SOURCES} has more than its interfaces: {', '.join(others[:4])}")
    if THEIRS in there and OURS not in there:
        out.append(f"Media3's player is in the build and the wallet's ({OURS}) is not: something else starts one")
    if expect_player and not (OURS in there and THEIRS in there):
        out.append(f"the player is not in this build ({OURS}), so the lines above show nothing")
    elif expect_player and [m for m in PATH if m not in methods]:
        out.append(f"R8 cut the player short: {', '.join(m for m in PATH if m not in methods)}. Nothing can start it, so the lines above show little")
    return out


def component_problems(tree):
    """From aapt2's dump of the manifest as a tree: the name of each component that is not on the list."""
    found, inside = [], False
    for line in tree.splitlines():
        if re.match(r"\s*E: ", line):
            inside = re.match(r"\s*E: (?:service|receiver|provider|activity|activity-alias) ", line) is not None
        m = re.match(r'\s*A: \S*:name\(0x01010003\)="([^"]+)"', line)
        if m and inside:
            found.append(m.group(1))
            inside = False
    if not found:
        return ["aapt2 printed no component; its format may have changed"]
    extra = sorted(set(found) - COMPONENTS)
    return [f"declares a component not on the list: {', '.join(extra)}"] if extra else []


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


def dump(app, what, *more):
    """aapt2 on the manifest. A bundle keeps it, and the resources, one directory down and in another form, which aapt2
    reads when they sit where an APK has them."""
    with tempfile.TemporaryDirectory() as scratch:
        if app.endswith(".aab"):
            moved = os.path.join(scratch, "manifest.apk")
            with zipfile.ZipFile(app) as bundle, zipfile.ZipFile(moved, "w") as out:
                out.writestr("AndroidManifest.xml", bundle.read("base/manifest/AndroidManifest.xml"))
                out.writestr("resources.pb", bundle.read("base/resources.pb"))
            app = moved
        return subprocess.run([aapt2(), "dump", what, *more, app], check=True, capture_output=True, text=True).stdout


def check(app, mapping, expect_player):
    with zipfile.ZipFile(app) as z:
        dexes = [z.read(n) for n in z.namelist() if re.fullmatch(r"(?:[^/]+/dex/)?classes\d*\.dex", n)]
    defined = [c for d in dexes for c in classes_of_dex(d)]
    if not defined:
        sys.exit(f"FAIL: {app}: no class found in it")
    methods = set()
    with open(mapping, encoding="utf-8") as m:
        lines = m.readlines()
    bad = id_problems(map_ids(dexes), lines) or problems(defined, original_names(lines, methods), expect_player, methods)
    bad += permission_problems(dump(app, "permissions")) + component_problems(dump(app, "xmltree", "--file", "AndroidManifest.xml"))
    for b in bad:
        print(f"FAIL: {b}")
    if not bad:
        print(f"ok: {app}: {len(defined)} classes, none of the player parts the wallet does not use")
    return not bad


def id_problems(ids, mapping):
    named = {m.group(1) for m in (re.match(r"# pg_map_id: ([0-9a-f]+)", line) for line in mapping[:50]) if m}
    if not ids or not named:
        return ["R8's id is missing from the build or from the mapping, and nothing was checked"]
    return [] if ids == named else ["the mapping is another build's: R8's ids differ, and nothing was checked"]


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
             f"{M}datasource.DataSpec$Builder -> a.f:\n", "# comment\n",
             f"{M}datasource.HttpEngineDataSource -> a.i:\n",
             "x.Y -> a.g:\n", f"    1:4:int {M}extractor.flv.FlvExtractor.read(int,x.Z):10:13 -> a\n",
             "x.W -> a.h:\n", f"    1:4:{M}extractor.flv.FlvExtractor read({M}extractor.flv.FlvExtractor):10:13 -> a\n"]
    names = original_names(lines)
    good = classes_of_dex(dex("a.a", "a.b", "a.c", "a.f"))
    met = set()
    original_names(["    1:2:int lost() -> a\n", "x.Y -> a:\n", "    int f -> a\n", "    1:2:int go(int) -> a\n", "    void stay() -> b\n", "    3:4:void x.Z.in(a.B):1:2 -> a\n"], met)
    here = "1f" * 32
    marked = [b'..~~R8{"backend":"dex","pg-map-id":"' + here.encode() + b'","version":"9"}..']
    tree = lambda name: f"""E: manifest (line=2)
  E: application (line=9)
    A: http://schemas.android.com/apk/res/android:name(0x01010003)="a.App" (Raw: "a.App")
    E: service (line=12)
      A: http://schemas.android.com/apk/res/android:name(0x01010003)="{name}" (Raw: "{name}")
      E: meta-data (line=13)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="not.a.Component" (Raw: "not.a.Component")
"""
    cases = [
        ("the wallet's player", problems(good, names, True, PATH), None),
        ("the wallet's player, cut short", problems(good, names, True, PATH[1:]), "cut the player short"),
        ("the methods of a mapping", [] if met == {"x.Y.go", "x.Y.stay", "x.Z.in"} else [str(met)], None),
        ("a new way to open an address", problems(good + ["a.i"], names, True, PATH), "HttpEngineDataSource"),
        ("the build's own mapping", id_problems(map_ids(marked), ["# pg_map_id: " + here + "\n"]), None),
        ("a stale mapping", id_problems(map_ids(marked), ["# pg_map_id: " + "2e" * 32 + "\n"]), "another build's"),
        ("a mapping with no id", id_problems(map_ids(marked), ["a.B -> a:\n"]), "missing"),
        ("the listed components", component_problems(tree("androidx.room.MultiInstanceInvalidationService")), None),
        ("a new service", component_problems(tree("androidx.media3.session.MediaSessionService")), "MediaSessionService"),
        ("a manifest with none", component_problems("E: manifest (line=2)"), "format"),
        ("no player, none expected", problems(["a.c"], names, False), None),
        ("no player, one expected", problems(["a.c"], names, True, PATH), "not in this build"),
        ("a transport stream parser", problems(good + ["a.d"], names, True, PATH), "extractor.ts."),
        ("a class nested in a forbidden one", problems(good + ["a.e"], names, True, PATH), "DefaultHttpDataSource"),
        ("a class merged into another", problems(good + ["a.g"], names, True, PATH), "extractor.flv."),
        ("a class only spoken of", problems(good + ["a.h"], names, True, PATH), None),
        ("one that kept its name", problems(good + [M + "session.MediaSession"], names, True, PATH), "session."),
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
