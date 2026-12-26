#!/usr/bin/env python3
"""Writes the app's list of translation models (data/lyrics/src/main/assets/translate/models.txt) from Mozilla's own.

Mozilla publishes the models Firefox uses in a public bucket, with a list of them. The app doesn't read that list: it has
this copy, so what it downloads is what was tried here, checked by size and SHA-256. Run it again to take newer models:

    python3 tools/lyrics-translation/models.py
    node tools/lyrics-translation/try.cjs --all

For each direction it takes the release for Android where Mozilla has one of its own (Chinese, Japanese, Korean, English to
Russian), else the release for every Firefox. It reads every file once (about 2.5 GB) to know its size and hash.
"""
import concurrent.futures
import hashlib
import json
import pathlib
import urllib.request
import zlib

LIST = "https://storage.googleapis.com/moz-fx-translations-data--303e-prod-translations-data/db/models.json"
OUT = pathlib.Path(__file__).resolve().parents[2] / "data/lyrics/src/main/assets/translate/models.txt"


def quality(model):
    return ((model.get("metrics") or {}).get("flores200-plus") or {}).get("comet22") or 0


def released(models):
    for status in ("Release Android", "Release"):
        found = [m for m in models if m["releaseStatus"] == status]
        if found:
            return max(found, key=quality)
    return None


def read(url, wanted):
    packed = raw = 0
    digest, gunzip = hashlib.sha256(), zlib.decompressobj(31)
    with urllib.request.urlopen(url, timeout=120) as response:
        while block := response.read(1 << 20):
            packed += len(block)
            part = gunzip.decompress(block)
            raw += len(part)
            digest.update(part)
    part = gunzip.flush()
    digest.update(part)
    raw += len(part)
    if wanted and wanted != digest.hexdigest():
        raise ValueError(f"{url}: not the hash Mozilla lists")
    return packed, raw, digest.hexdigest()


def main():
    with urllib.request.urlopen(LIST, timeout=60) as response:
        catalogue = json.load(response)
    base = catalogue["baseUrl"] + "/"
    jobs = []
    for pair, models in sorted(catalogue["models"].items()):
        model = released(models)
        if model:
            jobs += [(pair, kind, f["path"], f.get("uncompressedHash")) for kind, f in sorted(model["files"].items())]
    with concurrent.futures.ThreadPoolExecutor(12) as pool:
        facts = list(pool.map(lambda j: read(base + j[2], j[3]), jobs))
    lines = [
        "# Mozilla's translation models, as Firefox uses them (MPL-2.0). Made by tools/lyrics-translation/models.py",
        f"# from the list of {catalogue['generated'][:10]}. Where they are, then: pair, file, download size, size, SHA-256 of the file, path.",
        base,
    ]
    lines += ["\t".join((pair, kind, str(gz), str(raw), sha, path)) for (pair, kind, path, _), (gz, raw, sha) in zip(jobs, facts)]
    OUT.write_text("\n".join(lines) + "\n")
    print(f"{len({j[0] for j in jobs})} pairs, {len(jobs)} files, {sum(f[0] for f in facts) / 1e9:.2f} GB in all")


if __name__ == "__main__":
    main()
