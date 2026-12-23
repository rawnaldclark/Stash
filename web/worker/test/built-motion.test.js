import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync, readdirSync } from "node:fs";

/*
 * The home page moves with CSS alone, and nothing says so when a rule stops working: a browser drops what it can't
 * read, and the page just stands still. The build's minifier rewrites animations (it folded `animation-timeline` into
 * the `animation` shorthand, which no browser reads), so this checks what it wrote, not the source. The early-access page's
 * lyrics and the CSS that swaps its two forms are checked the same way.
 */

const DIST = new URL("../../dist/", import.meta.url);
const built = existsSync(new URL("index.html", DIST));

/** Every stylesheet of the build, plus what Astro put in the page itself. */
function builtCss(html) {
    const folder = new URL("_astro/", DIST);
    const files = readdirSync(folder).filter((name) => name.endsWith(".css")).map((name) => readFileSync(new URL(name, folder), "utf8"));
    const inline = [...html.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)].map((m) => m[1]);
    return [...files, ...inline].join("\n");
}

test("the build keeps the CSS that nothing else would miss: the scroll-driven animations, the pause button, the two forms", { skip: !built && "run npm run build first" }, () => {
    const html = readFileSync(new URL("index.html", DIST), "utf8");
    const css = builtCss(html + readFileSync(new URL("gate/front.html", DIST), "utf8"));
    const rules = [...css.matchAll(/([^{}]*)\{([^{}]*)\}/g)].map(([, selector, body]) => ({ selector: selector.trim(), body }));
    const problems = [];
    const need = (ok, what) => ok || problems.push(what);

    // Each animation that follows the scroll keeps its name and its timeline in one rule, and nothing resets it.
    for (const [name, timeline, range] of [["light", "--lyric", true], ["arrive", "scroll(", true], ["progress", "scroll(", false], ["spin", "scroll(", false], ["fall-in", "view(", true]]) {
        const rule = rules.find(({ body }) => new RegExp(`(^|;)\\s*animation-name\\s*:\\s*${name}\\b`).test(body));
        need(rule, `"${name}" isn't set with animation-name`);
        if (!rule) continue;
        need(new RegExp(`(^|;)\\s*animation-timeline\\s*:\\s*${timeline.replace("(", "\\(")}`).test(rule.body), `"${name}" lost its timeline`);
        need(!range || /(^|;)\s*animation-range/.test(rule.body), `"${name}" lost its range`);
    }
    // (A length or a delay may come from a var(), which isn't a timeline.)
    for (const { selector, body } of rules) need(!/(^|;)\s*animation\s*:[^;]*(--[a-z]|scroll\(|view\()/.test(body.replace(/var\([^)]*\)/g, "")), `a timeline inside the shorthand: ${selector}`);

    // The mini player: each title follows a section's timeline, and that section has to declare it.
    const titles = [...html.matchAll(/animation-timeline:\s*(--play-[a-z]+)/g)].map((m) => m[1]);
    need(titles.length >= 9, "the mini player's titles");
    for (const timeline of titles) {
        need(new RegExp(`view-timeline(-name)?\\s*:\\s*${timeline}\\b`).test(css), `no section has the timeline ${timeline}`);
        need(new RegExp(`timeline-scope\\s*:[^;}]*${timeline}\\b`).test(css), `${timeline} isn't in the body's timeline-scope`);
    }
    need(/view-timeline-inset\s*:\s*50%/.test(css), "the timelines aren't narrowed to the middle of the screen");

    // The record's rings, the equalizer's knobs and the dancing crowd move registered numbers; without these they would jump.
    for (const property of ["--flow", "--db", "--beat", "--own", "--sync"]) need(new RegExp(`@property\\s+${property}\\b`).test(css), `@property ${property}`);
    need(/--flowing:[^"]*pow\(/.test(html), "the record's moving rings");
    need(/@supports[^{]*pow\(/.test(css), "the check for pow()");

    // The early-access page's lyrics, and the button that stops them (a checkbox, so it works without a script).
    for (const name of ["sing", "play-on", "count", "slide-out"]) need(new RegExp(`@keyframes\\s+${name}\\b`).test(css), `@keyframes ${name}`);
    need(/@property\s+--elapsed\b/.test(css), "@property --elapsed");
    need(rules.some(({ selector, body }) => /#pause\b[^,]*:checked/.test(selector) && /animation-play-state\s*:\s*paused/.test(body)), "the pause button's rule");
    need(rules.some(({ selector, body }) => /#sign-in\b[^,]*:target/.test(selector) && /display\s*:\s*grid/.test(body)), "the rule that shows the sign-in form");

    const seen = rules.filter(({ body }) => /animation|timeline/.test(body)).map(({ selector, body }) => `${selector} { ${body} }`);
    assert.deepEqual(problems, [], `the built CSS has:\n${seen.join("\n")}`);
});
