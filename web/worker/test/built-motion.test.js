import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync, readdirSync } from "node:fs";

/*
 * The home page moves with CSS alone, and nothing says so when a rule stops working: a browser drops what it can't
 * read, and the page just stands still. The build's CSS minifier rewrites animations, so this reads what it wrote.
 */

const DIST = new URL("../../dist/", import.meta.url);
const built = existsSync(new URL("index.html", DIST));

/** Every stylesheet of the build, plus what Astro put in the home page itself. */
function builtCss(html) {
    const folder = new URL("_astro/", DIST);
    const files = readdirSync(folder).filter((name) => name.endsWith(".css")).map((name) => readFileSync(new URL(name, folder), "utf8"));
    const inline = [...html.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)].map((m) => m[1]);
    return [...files, ...inline].join("\n");
}

test("the build keeps the home page's scroll-driven animations", { skip: !built && "run npm run build first" }, () => {
    const html = readFileSync(new URL("index.html", DIST), "utf8");
    const css = builtCss(html);
    const rules = [...css.matchAll(/[^{}]*\{([^{}]*)\}/g)].map((m) => m[1]);
    const moving = rules.filter((rule) => /animation-timeline\s*:/.test(rule));
    const seen = `\n${moving.join("\n") || "no rule has an animation-timeline"}`;

    // `animation` resets the timeline and the range, so both have to come after it, and it can't hold a timeline itself.
    for (const [name, timeline] of [["light", "--lyric"], ["arrive", "scroll("], ["progress", "scroll("], ["spin", "scroll("]]) {
        const rule = moving.find((r) => new RegExp(`animation(-name)?\\s*:[^;]*\\b${name}\\b`).test(r));
        assert.ok(rule, `the "${name}" animation lost its timeline${seen}`);
        assert.ok(rule.indexOf(timeline, rule.lastIndexOf("animation-timeline")) > -1, `"${name}" should follow ${timeline}${seen}`);
        const shorthand = rule.search(/(^|;)\s*animation\s*:/);
        assert.ok(shorthand < rule.indexOf("animation-timeline"), `"${name}": the timeline comes before the shorthand that resets it${seen}`);
        const range = rule.indexOf("animation-range");
        assert.ok(range === -1 || shorthand < range, `"${name}": the range comes before the shorthand that resets it${seen}`);
        // Without a duration it's as long as the scroll; an explicit 0s would be over at once.
        assert.doesNotMatch(rule, /(^|;)\s*animation\s*:[^;]*(\s|:)0s/, `"${name}" got a duration of 0s${seen}`);
    }
    for (const name of ["light", "arrive"]) {
        assert.ok(moving.some((r) => r.includes(name) && r.includes("animation-range")), `"${name}" lost its range${seen}`);
    }

    // The mini player: each title follows a section's timeline, and that section has to declare it.
    const titles = [...html.matchAll(/animation-timeline:\s*(--play-[a-z]+)/g)].map((m) => m[1]);
    assert.ok(titles.length >= 9, "the mini player's titles");
    for (const timeline of titles) {
        assert.match(css, new RegExp(`view-timeline(-name)?\\s*:\\s*${timeline}\\b`), `no section has the timeline ${timeline}`);
        assert.match(css, new RegExp(`timeline-scope\\s*:[^;}]*${timeline}\\b`), `${timeline} isn't in the body's timeline-scope`);
    }

    // The record's rings and the equalizer's knobs move a registered number; without these they would jump.
    for (const property of ["--flow", "--db"]) assert.match(css, new RegExp(`@property\\s+${property}\\b`), property);
    assert.match(html, /--flowing:[^"]*pow\(/, "the record's moving rings");
});
