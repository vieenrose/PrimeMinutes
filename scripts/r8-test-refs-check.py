#!/usr/bin/env python3
"""Fail if R8 took away something the instrumented APK reaches by name — the device-only way to die.

Why this exists. The instrumented (androidTest) APK does not bundle the app's classes or the Kotlin
stdlib: at runtime its classloader chains to the app APK. So anything R8 renames or shrinks away in
the app, that the test code still references by its real name, surfaces as a ClassNotFoundException /
NoSuchMethodError in the FIRST test — on the device, and nowhere else. That is how every Compose UI
class died under -PminifyDebug (overnight QA 2026-12-09, items 124/140: NoClassDefFoundError
androidx.compose.ui.platform.InfiniteAnimationPolicy$DefaultImpls) while the same APK launched and
rendered fine. No build step and no CI job could see it; two phones were needed to learn it.

This turns that into a build-time failure, with no device and no ADB. It compares three APKs:

    unminified debug app   (what R8 was given)
    minified debug app     (what the device installs under -PminifyDebug)
    the androidTest APK    (what runs on the device)

and reports every class the tests reference that the minified app lost relative to the unminified
one. Comparing against the unminified build is what keeps the check honest: a reference that never
resolved in either build (androidx.test still points at the long-removed android.test.** and
dalvik.annotation.**) is pre-existing and harmless, not something -PminifyDebug broke — the device
fails identically with or without R8 — so it is listed as context, not as a failure.

A missing class is the failure that is worth failing on: it is what killed the suite, and the fix is
one cheap -keep line in app/proguard-debug-tests.pro. A missing member is only printed as a warning:
the reference set comes from the dex method_id/field_id pools, which list names the code may never
invoke (an unexecuted reference is never resolved, so it cannot throw), and a member that only shows
up through inheritance is not comparable this way. Read the warning as "R8 shrinks this, so a test
that starts calling it would need a keep rule", not as a device failure.

Usage — build both app variants and the test APK first. -PminifyDebug minifies the test APK too (any
invocation carrying the property runs minifyDebugAndroidTestWithR8), so pass it to the build whose
APKs you feed in as the minified pair:

    ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest                    # baseline
    cp app/build/outputs/apk/debug/app-debug.apk /tmp/app-debug-unminified.apk
    ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -PminifyDebug       # the variant
    scripts/r8-test-refs-check.py /tmp/app-debug-unminified.apk \
        app/build/outputs/apk/debug/app-debug.apk \
        app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

Or run scripts/test-on-device.sh <serial> --minify, which does all of this and stops before installing
if the check fails.

Exit 0 = the minified app still supplies every class the suite reaches by name (member diffs are
warnings, for the reason above).
Exit 1 = it does not; what it prints is what the device would throw on.

Both variants can be built with -PisolatedTestId too (the id does not change what R8 keeps); pass the
APK paths this script prints in that case — they are the same paths.

Reads the dex directly (no external tools): the map list gives every section's offset and size, and
string_id / type_id / field_id / method_id / class_def items are fixed-size, so the type and member
sets come straight out of those plus the uleb128 lists inside class_data_item.
"""
import os
import struct
import sys
import zipfile

# map_list item types this reader needs, mapped to (name, item size).
SECTIONS = {0x01: ("strings", 4), 0x02: ("types", 4), 0x04: ("fields", 8),
            0x05: ("methods", 8), 0x06: ("classes", 32)}


def _uleb(buf, off):
    result = 0
    shift = 0
    while True:
        b = buf[off]
        off += 1
        result |= (b & 0x7F) << shift
        if not b & 0x80:
            return result, off
        shift += 7


def parse_dex(data):
    """One dex -> (defined, members, supers, referenced, referenced_members).

    members/supers are keyed by class name ("a.b.C"); referenced is every type the dex names (its
    type_ids pool), referenced_members the field/method names it names per declaring class.
    """
    if data[0:4] != b"dex\n":
        raise ValueError("not a dex file")
    map_off = struct.unpack_from("<I", data, 0x34)[0]
    sec = {}
    for i in range(struct.unpack_from("<I", data, map_off)[0]):
        kind, _unused, size, off = struct.unpack_from("<HHII", data, map_off + 4 + 12 * i)
        if kind in SECTIONS:
            sec[SECTIONS[kind][0]] = (off, size)
    missing = [name for name, _ in SECTIONS.values() if name not in sec]
    if missing:
        raise ValueError("dex has no %s section" % ", ".join(missing))

    strings = []
    base, count = sec["strings"]
    for i in range(count):
        off = struct.unpack_from("<I", data, base + 4 * i)[0]
        _utf16_len, off = _uleb(data, off)              # uleb128 length, then NUL-terminated MUTF-8
        strings.append(data[off:data.index(b"\x00", off)].decode("utf-8", "replace"))

    def type_at(idx):
        s = strings[struct.unpack_from("<I", data, sec["types"][0] + 4 * idx)[0]]
        # "Landroid/x/Y;" -> "android.x.Y"; primitives (I, V, [B …) come back as they are.
        return s[1:-1].replace("/", ".") if s.startswith("L") else s

    # field_id_item and method_id_item are both {class_idx, type_or_proto_idx, name_idx}
    def member_at(off):
        cls, _idx, name = struct.unpack_from("<HHI", data, off)
        return type_at(cls), strings[name]

    methods = [member_at(sec["methods"][0] + 8 * i) for i in range(sec["methods"][1])]
    fields = [member_at(sec["fields"][0] + 8 * i) for i in range(sec["fields"][1])]

    defined, members, supers = set(), {}, {}
    base, count = sec["classes"]
    for i in range(count):
        item = base + 32 * i
        cls = type_at(struct.unpack_from("<I", data, item)[0])
        defined.add(cls)
        sup_idx, if_off = struct.unpack_from("<2I", data, item + 8)
        parents = [] if sup_idx == 0 else [type_at(sup_idx)]          # 0 == java.lang.Object
        if if_off:                                                    # type_list: u32 then u16s
            for j in range(struct.unpack_from("<I", data, if_off)[0]):
                parents.append(type_at(struct.unpack_from("<H", data, if_off + 4 + 2 * j)[0]))
        supers[cls] = parents
        names = members.setdefault(cls, set())
        cdo = struct.unpack_from("<I", data, item + 24)[0]
        if not cdo:
            continue
        # class_data_item: four uleb128 counts, then static fields, instance fields, direct methods,
        # virtual methods. encoded_field is {field_idx_diff, access_flags}; encoded_method adds a
        # code_off. Each list's idx diffs accumulate from 0 within that list.
        static_fields, off = _uleb(data, cdo)
        instance_fields, off = _uleb(data, off)
        direct, off = _uleb(data, off)
        virtual, off = _uleb(data, off)
        for n, table, is_field in ((static_fields, fields, True), (instance_fields, fields, True),
                                   (direct, methods, False), (virtual, methods, False)):
            prev = 0
            for _ in range(n):
                diff, off = _uleb(data, off)
                prev += diff
                _access, off = _uleb(data, off)
                if not is_field:
                    _code, off = _uleb(data, off)
                names.add(table[prev][1])
    referenced_types = {type_at(i) for i in range(sec["types"][1])}
    referenced_members = {}
    for cls, name in methods + fields:
        referenced_members.setdefault(cls, set()).add(name)
    return defined, members, supers, referenced_types, referenced_members


def load(apk):
    """All dex files of an APK merged into one view (R8 splits into classes*.dex)."""
    defined, members, supers, ref_types, ref_members = set(), {}, {}, set(), {}
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            if not name.endswith(".dex"):
                continue
            d, m, s, r, rm = parse_dex(z.read(name))
            defined |= d
            ref_types |= r
            supers.update(s)
            for k, v in m.items():
                members.setdefault(k, set()).update(v)
            for k, v in rm.items():
                ref_members.setdefault(k, set()).update(v)
    return defined, members, supers, ref_types, ref_members


def ancestors(name, supers, members, seen=frozenset()):
    """Member names declared by name's supertypes that are still present in this same APK."""
    out = set()
    for parent in supers.get(name, ()):
        if parent in seen or parent not in supers:
            continue
        out |= members.get(parent, set()) | ancestors(parent, supers, members, seen | {name})
    return out


def platform_classes(jar):
    with zipfile.ZipFile(jar) as z:
        return {n[:-6].replace("/", ".") for n in z.namelist() if n.endswith(".class")}


def android_jar(arg):
    if arg:
        return arg
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or \
        os.path.expanduser("~/Android/Sdk")
    platforms = os.path.join(sdk, "platforms")
    levels = sorted((d for d in os.listdir(platforms) if os.path.isdir(os.path.join(platforms, d))),
                    reverse=True) if os.path.isdir(platforms) else []
    for level in levels:
        cand = os.path.join(platforms, level, "android.jar")
        if os.path.exists(cand):
            return cand
    return None


def main(argv):
    if len(argv) < 4:
        print(__doc__)
        return 2
    unminified_apk, minified_apk, test_apk = argv[1], argv[2], argv[3]
    jar = android_jar(argv[4] if len(argv) > 4 else None)
    framework = platform_classes(jar) if jar else set()

    un_def, un_mem, _, _, _ = load(unminified_apk)
    min_def, min_mem, min_sup, _, _ = load(minified_apk)
    test_def, _test_mem, _test_sup, test_ref, test_ref_members = load(test_apk)

    if len(un_def) < len(min_def):
        print("WARNING: the baseline defines fewer classes (%d) than the minified APK (%d) — the two "
              "app APKs are probably swapped, which would make this check vacuous"
              % (len(un_def), len(min_def)))

    # Classes the tests reference, that the unminified app had and R8 took away.
    lost_classes = sorted(t for t in test_ref if t in un_def and t not in min_def)
    # …and the ones neither build ever provided (androidx.test's references to classes the platform
    # deleted years ago). Same in a plain debug run, so not a -PminifyDebug problem.
    never = sorted(t for t in test_ref
                   if t not in min_def and t not in un_def and t not in test_def
                   and t not in framework and t[0].islower())  # skips primitives / arrays
    # Members R8 removed from a class that is still there.
    lost_members = sorted(
        "%s.%s" % (cls, m)
        for cls in test_ref & min_def & un_def
        for m in (test_ref_members.get(cls, set()) & un_mem.get(cls, set())
                  - min_mem.get(cls, set()) - ancestors(cls, min_sup, min_mem))
    )

    for it in lost_classes:
        print("class R8 removed, tests reference it: %s" % it)
    for it in lost_members:
        print("warning: member R8 removed, named in the instrumented APK's reference pool: %s"
              % it)
    if never:
        print("note: %d reference(s) no build ever provided (pre-existing, R8 did not do this): %s"
              % (len(never), ", ".join(never[:6])))
    print("%s vs %s: %d classes referenced by the instrumented APK, %d of them in the app, "
          "%d platform classes%s" % (minified_apk, unminified_apk, len(test_ref),
                                      len(test_ref & min_def), len(framework),
                                      "" if jar else " (no android.jar found)"))
    if lost_classes:
        print("FAIL: the instrumented APK would throw on %d class(es) under -PminifyDebug"
              % len(lost_classes))
        return 1
    print("OK: the R8-minified app still supplies every class the tests reach by name")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
