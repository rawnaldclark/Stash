#!/usr/bin/env python3
"""Checks that native libraries are 16 KB-aligned (Android 15+ phones with 16 KB pages refuse to load others).

Usage: check-elf-alignment.py [--only SUBSTRING] FILE...
  FILE is a .so or an .apk/.aar/.zip (every lib/**/*.so inside is checked). --only keeps just the libraries whose
  path contains SUBSTRING (the APK also holds third-party binaries this repo does not build).

For each ELF it reads the program headers (read-only; nothing is executed) and requires, for every LOAD segment,
p_align >= 0x4000 and (p_vaddr - p_offset) % 0x4000 == 0. Exit status 1 if any library fails.
"""
import io
import struct
import sys
import zipfile

PT_LOAD = 1
PAGE = 16384


def load_segments(data):
    """The LOAD program headers of an ELF image: (p_offset, p_vaddr, p_align) each, or None if it is not ELF."""
    if data[:4] != b"\x7fELF":
        return None
    is64 = data[4] == 2
    le = "<" if data[5] == 1 else ">"
    if is64:
        (phoff,) = struct.unpack_from(le + "Q", data, 32)
        phentsize, phnum = struct.unpack_from(le + "HH", data, 54)
    else:
        (phoff,) = struct.unpack_from(le + "I", data, 28)
        phentsize, phnum = struct.unpack_from(le + "HH", data, 42)
    segments = []
    for i in range(phnum):
        at = phoff + i * phentsize
        if is64:
            p_type, _flags, offset, vaddr, _paddr, _filesz, _memsz, align = struct.unpack_from(le + "IIQQQQQQ", data, at)
        else:
            p_type, offset, vaddr, _paddr, _filesz, _memsz, _flags, align = struct.unpack_from(le + "IIIIIIII", data, at)
        if p_type == PT_LOAD:
            segments.append((offset, vaddr, align))
    return segments


def check(name, data):
    """Prints one line for the library and returns whether it passes."""
    segments = load_segments(data)
    if segments is None:
        return True
    aligns = [align for _, _, align in segments]
    congruent = all((vaddr - offset) % PAGE == 0 for offset, vaddr, _ in segments)
    ok = bool(segments) and min(aligns) >= PAGE and congruent
    print(f"{'OK  ' if ok else 'FAIL'} {name}  LOAD p_align={[hex(a) for a in aligns]} congruent={congruent} size={len(data)}")
    return ok


def main(argv):
    only = None
    if argv[:1] == ["--only"]:
        only, argv = argv[1], argv[2:]
    if not argv:
        print(__doc__)
        return 2
    good = True
    seen = 0
    for path in argv:
        if zipfile.is_zipfile(path):
            with zipfile.ZipFile(path) as archive:
                for entry in archive.namelist():
                    if entry.endswith(".so") and (only is None or only in entry):
                        seen += 1
                        good &= check(f"{path}!{entry}", archive.read(entry))
        else:
            if only is None or only in path:
                seen += 1
                with open(path, "rb") as handle:
                    good &= check(path, handle.read())
    if seen == 0:
        print("no matching libraries found")
        return 1
    return 0 if good else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
