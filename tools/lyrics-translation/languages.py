#!/usr/bin/env python3
"""Writes what the app knows of each language (data/lyrics/src/main/assets/translate/languages.txt), to tell which one a
song's lyrics are in.

The examples are lines.txt, 121 plain lines written for this in the manner of songs, and what the translator itself makes of
them in every other language. From each language's examples the 600 most telling words, letter pairs and letter triples are
kept, each with how likely it is there. The app adds these up for the languages written in the letters it sees. Run again
after a new model list:

    node tools/lyrics-translation/try.cjs --lines > /tmp/lines.json
    python3 tools/lyrics-translation/languages.py /tmp/lines.json

It also says how often a guess is right on lines it was not shown (12 lines at a time is what a short song has).
"""
import collections
import json
import math
import pathlib
import re
import sys

HERE = pathlib.Path(__file__).resolve().parent
OUT = HERE.parents[1] / "data/lyrics/src/main/assets/translate/languages.txt"
KEEP = 600
# Which letters a language is written in. A language alone in its letters needs no examples, so it has no row.
GROUPS = {"latin": None, "cyrillic": "be bg ru sr uk", "arabic": "ar fa ug ur", "devanagari": "hi mr", "han": "zh zh_hant"}
ALONE = "bn el gu he ja kn ko ml ta te th".split()


def grams(text):
    """Must stay what LanguageGuess.grams does in the app."""
    out = collections.Counter()
    for word in re.sub(r"[\W\d_]+", " ", text.lower()).split():
        edged = f" {word} "
        for n in (2, 3):
            for i in range(len(edged) - n + 1):
                out[edged[i:i + n]] += 1
        out["=" + word] += 2
    return out


def learn(lines):
    counts = collections.Counter()
    for line in lines:
        counts.update(grams(line))
    total = sum(counts.values())
    top = sorted(counts.items(), key=lambda c: (-c[1], c[0]))[:KEEP]
    return {g: math.log(n / total) for g, n in top}, math.log(0.35 / total)


def guess(text, known):
    asked = grams(text)
    return max(known, key=lambda lang: sum(n * known[lang][0].get(g, known[lang][1]) for g, n in asked.items()))


def main():
    texts = json.load(open(sys.argv[1]))
    texts["en"] = (HERE / "lines.txt").read_text().strip().split("\n")
    # One to the translator: Croatian, Bosnian, and Serbian in Latin letters.
    texts["hbs"] = texts.pop("hr") + texts.pop("bs")
    texts["nb"] = texts["nb"] + texts.pop("no")
    grouped = {g: langs.split() for g, langs in GROUPS.items() if langs}
    rest = set(ALONE).union(*grouped.values())
    grouped["latin"] = sorted(set(texts) - rest)
    for size in (1, 4, 12):
        right = asked = 0
        for langs in grouped.values():
            for fold in range(5):
                known = {l: learn([t for i, t in enumerate(texts[l]) if i % 5 != fold]) for l in langs}
                for lang in langs:
                    unseen = [t for i, t in enumerate(texts[lang]) if i % 5 == fold]
                    for at in range(0, len(unseen) - size + 1, size):
                        asked += 1
                        right += guess(" ".join(unseen[at:at + size]), known) == lang
        print(f"{size:>2} lines: {right / asked:.1%} of {asked} right")
    rows = ["# What tells one language from another, made by tools/lyrics-translation/languages.py: letters, language, how unlikely",
            "# anything not listed is, then each word (=), letter pair and triple with how unlikely it is (-100 x its natural log)."]
    for group, langs in sorted(grouped.items()):
        for lang in sorted(langs):
            seen, other = learn(texts[lang])
            rows.append("\t".join([group, lang, str(round(-100 * other)), *(f"{g}{round(-100 * p)}" for g, p in seen.items())]))
    OUT.write_text("\n".join(rows) + "\n")
    print(OUT.stat().st_size, "bytes")


if __name__ == "__main__":
    main()
