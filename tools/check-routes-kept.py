#!/usr/bin/env python3
"""Checks that the shrunk APK still has what the app's start needs of every page's route.

    python3 tools/check-routes-kept.py <apk> [TopLevelDestination.kt]

NavHost asks for each route's serializer by its class, at the app's start. R8 can't see that, so a route nothing else
uses lost its serializer and 0.9.130 closed at every start, while the unshrunk test builds were fine. This reads the
routes from the source and looks for each one in the APK's dex: an object needs INSTANCE and serializer(), a class
with arguments needs Companion and the companion's serializer(). Exit 1 when one is missing.
"""
import glob
import os
import re
import subprocess
import sys
import tempfile
import zipfile

PACKAGE = "com/stash/app/navigation"
SOURCE = "app/src/main/kotlin/com/stash/app/navigation/TopLevelDestination.kt"


def dexdump():
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    found = sorted(glob.glob(os.path.join(home, "build-tools", "*", "dexdump*")))
    if not found:
        sys.exit("dexdump not found: set ANDROID_HOME")
    return found[-1]


def main():
    apk, source = sys.argv[1], (sys.argv[2:] or [SOURCE])[0]
    text = open(source, encoding="utf-8").read()
    objects = set(re.findall(r"@Serializable\s+(?:data\s+)?object\s+(\w+)", text))
    classes = set(re.findall(r"@Serializable\s+(?:data\s+)?class\s+(\w+)", text))
    if "HomeRoute" not in objects:
        sys.exit(f"no routes found in {source}: has the file moved?")

    members, current = {}, None
    with tempfile.TemporaryDirectory() as folder, zipfile.ZipFile(apk) as z:
        for name in (n for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n)):
            z.extract(name, folder)
            out = subprocess.Popen([dexdump(), os.path.join(folder, name)], stdout=subprocess.PIPE, encoding="utf-8", errors="replace")
            for line in out.stdout:
                if "Class descriptor" in line:
                    hit = re.search(rf"'L{PACKAGE}/([\w$]+);'", line)
                    current = members.setdefault(hit.group(1), set()) if hit else None
                elif current is not None:
                    hit = re.match(r"\s+name\s+: '([^']+)'", line)
                    if hit:
                        current.add(hit.group(1))
            if out.wait():
                sys.exit(f"dexdump failed on {name}")

    missing = [f"{r}: {m}" for r in sorted(objects) for m in ("INSTANCE", "serializer") if m not in members.get(r, ())]
    for r in sorted(classes):
        if "Companion" not in members.get(r, ()):
            missing.append(f"{r}: Companion")
        if "serializer" not in members.get(f"{r}$Companion", ()):
            missing.append(f"{r}: Companion.serializer")
    print(f"{len(objects) + len(classes)} routes, {len(missing)} missing" + "".join(f"\n  {m}" for m in missing))
    sys.exit(1 if missing else 0)


main()
