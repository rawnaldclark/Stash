/**
 * The wiki's search: GET /search?q=... (index.js), with no script on the page and nothing stored or logged.
 *
 * The site's build writes every section of every wiki page to /wiki/search-index.json
 * (src/pages/wiki/search-index.json.ts):
 *
 *   { pages: [{ id, name, group, words, sections: [[heading, slug, text], ...] }] }
 *
 * The pages only signed-in visitors get are in a second list, /gate/wiki-index.json, which only their searches look through.
 *
 * `words` are extra words people use for the page (its front matter); the first section is the page's opening, with
 * no slug. A search gives each section points for each word asked: most in its heading, then in the page's name, then
 * in its extra words, then in its text. A section without some of the words loses that share of its points, and the
 * list ends where the answers get much weaker than the first. A word the wiki doesn't have at all is taken for a typo
 * of the nearest one it has.
 */
import { esc } from "./pages.js";

const MAX_QUERY = 120;
const MAX_TERMS = 10;
const MAX_RESULTS = 20;
/** No more than this many sections of one page, so one page can't fill the list. */
const MAX_PER_PAGE = 4;
/** After the first few, answers with less than this share of the best one's points are left out. */
const WORTH_SHOWING = 0.3;
const MIN_RESULTS = 5;
const SNIPPET = 170;

/** Words that say nothing about what's being asked. */
const STOP = new Set(
    "a an and are as at be by can could do does doing did for from get got had has have how i if im in into is it its ive me my no not of on or our please should so some than that the their them then there these they this to use using want was we what when where which who why will with would you your stash app".split(" "),
);

/** What people type, in the wiki's own words. Both sides as stem() writes them. */
const SAME = {
    ban: ["bann", "banned"],
    block: ["blocklist"],
    car: ["auto"],
    colour: ["color"],
    color: ["colour"],
    cover: ["artwork"],
    crash: ["close"],
    delet: ["remov"],
    equalis: ["equaliz"],
    favourit: ["like"],
    favorit: ["like"],
    lag: ["slow"],
    laptop: ["computer"],
    log: ["sign"],
    login: ["sign"],
    pc: ["computer", "window"],
    remov: ["delet"],
    song: ["track"],
    subscription: ["premium"],
    track: ["song"],
    tv: ["cast"],
    upgrad: ["update"],
};

/** Lower case, no accents, no apostrophes: "Can't" and "cant" are the same word. */
export const plain = (text) =>
    String(text)
        .normalize("NFD")
        .replace(/[\u0300-\u036f]/g, "")
        .replace(/['’]/g, "")
        .toLowerCase();

const wordsOf = (text) => plain(text).match(/[\p{L}\p{N}]+/gu) ?? [];

/** "Songs won't play" and "songs don't play" are the same question. */
const NOT = new Set(["arent", "cannot", "cant", "didnt", "doesnt", "dont", "isnt", "wont"]);

/** A word without its ending, so "downloading", "downloads" and "download" meet. */
export function stem(word) {
    if (NOT.has(word)) return "not";
    if (word.length <= 3 || /\d/.test(word)) return word;
    let w = word;
    if (w.endsWith("ies") && w.length > 4) w = `${w.slice(0, -3)}y`;
    else if (w.endsWith("s") && !/(ss|us|is)$/.test(w)) w = w.slice(0, -1);
    if (w.endsWith("ing") && w.length > 5) w = w.slice(0, -3);
    else if (w.endsWith("ed") && w.length > 4) w = w.slice(0, -2);
    if (w.length > 4 && w.endsWith("e")) w = w.slice(0, -1);
    if (w.length > 3 && /([bdglmnprt])\1$/.test(w)) w = w.slice(0, -1);
    return w;
}

const stems = (text) => wordsOf(text).map(stem);

/** Does [word] start with [term], near enough to be about it? "equal" finds "equalizer", but "play" isn't "playlist". */
const begins = (word, term) => term.length >= 3 && word.startsWith(term) && (term.length >= 5 || word.length - term.length <= 3);

/** Letters added, dropped, changed or swapped to get from a to b, or anything over [max] once it can't be less. */
function typos(a, b, max) {
    if (Math.abs(a.length - b.length) > max) return max + 1;
    let before = [];
    let row = Array.from({ length: b.length + 1 }, (_, j) => j);
    for (let i = 1; i <= a.length; i++) {
        const next = [i];
        for (let j = 1; j <= b.length; j++) {
            const change = a[i - 1] === b[j - 1] ? 0 : 1;
            next[j] = Math.min(row[j] + 1, next[j - 1] + 1, row[j - 1] + change);
            if (i > 1 && j > 1 && a[i - 1] === b[j - 2] && a[i - 2] === b[j - 1]) next[j] = Math.min(next[j], before[j - 2] + 1);
        }
        if (Math.min(...next) > max) return max + 1;
        before = row;
        row = next;
    }
    return row[b.length];
}

/** The index as the search uses it: every section with its words ready to look up. */
export function prepare(index) {
    const vocabulary = new Set();
    const counted = (text) => {
        const counts = new Map();
        for (const word of stems(text)) {
            counts.set(word, (counts.get(word) ?? 0) + 1);
            vocabulary.add(word);
        }
        return counts;
    };
    const sections = index.pages.flatMap((page) => {
        const name = counted(page.name);
        const words = counted(page.words);
        return page.sections.map(([heading, slug, text]) => ({
            page: page.id,
            name: page.name,
            group: page.group,
            heading,
            slug,
            text,
            in: { heading: counted(heading), name, words, text: counted(text) },
        }));
    });
    return { sections, vocabulary: [...vocabulary] };
}

/** Points for one word: exact words beat the start of a longer one ("sync" in "synced"). */
function points(counts, term) {
    if (counts.has(term)) return 1;
    for (const word of counts.keys()) if (begins(word, term)) return 0.6;
    return 0;
}

function sectionScore(section, forms) {
    let best = 0;
    for (const [term, worth] of forms) {
        const { heading, name, words, text } = section.in;
        const body = points(text, term);
        const score =
            10 * points(heading, term) +
            // The page's name counts for all its sections, most for its opening.
            (section.slug ? 3 : 8) * points(name, term) +
            (section.slug ? 1.5 : 5) * points(words, term) +
            (body ? 2 * body + Math.min(2, 0.5 * ((text.get(term) ?? 1) - 1)) : 0);
        best = Math.max(best, worth * score);
    }
    return best;
}

/** The words asked for: at most MAX_TERMS, without the ones that say nothing (unless there are no others). */
export function termsOf(query) {
    const words = wordsOf(String(query).slice(0, MAX_QUERY));
    const telling = words.filter((word) => word.length > 1 && !STOP.has(word) && !NOT.has(word));
    return [...new Set((telling.length ? telling : words).map(stem))].slice(0, MAX_TERMS);
}

/** Each word asked with the others that count for it: the wiki's own word for it, or what it's a typo of. */
function formsOf(term, vocabulary) {
    const forms = [[term, 1], ...(SAME[term] ?? []).map((same) => [same, 0.8])];
    const known = forms.some(([form]) => vocabulary.some((word) => word === form || begins(word, form)));
    if (known || term.length < 4 || /\d/.test(term)) return forms;
    const max = term.length < 8 ? 1 : 2;
    let near = max + 1;
    let meant = [];
    for (const word of vocabulary) {
        const distance = typos(term, word, max);
        if (distance < near) [near, meant] = [distance, [word]];
        else if (distance === near && near <= max) meant.push(word);
    }
    return near <= max ? meant.map((word) => [word, 0.7]) : forms;
}

/** The sections that answer [query], best first: { results: [{ page, name, group, heading, slug, text }], forms }. */
export function search(prepared, query) {
    const terms = termsOf(query);
    if (!terms.length) return { results: [], forms: [] };
    const asked = terms.map((term) => formsOf(term, prepared.vocabulary));
    // Everything that was typed, "where are my" too: a heading that asks the same question goes first.
    const typed = [...new Set(stems(String(query).slice(0, MAX_QUERY)))];
    const scored = [];
    for (const section of prepared.sections) {
        const each = asked.map((forms) => sectionScore(section, forms));
        const found = each.filter(Boolean).length;
        if (!found) continue;
        const shared = typed.filter((word) => section.in.heading.has(word)).length;
        const alike = 8 * (shared / typed.length) ** 2 + 6 * (shared / section.in.heading.size);
        const score = (each.reduce((sum, points) => sum + points, 0) + alike) * (found / terms.length);
        scored.push({ section, score });
    }
    scored.sort((a, b) => b.score - a.score);
    const perPage = new Map();
    const results = [];
    for (const { section, score } of scored) {
        if (results.length === MAX_RESULTS || (results.length >= MIN_RESULTS && score < WORTH_SHOWING * scored[0].score)) break;
        const count = perPage.get(section.page) ?? 0;
        if (count >= MAX_PER_PAGE) continue;
        perPage.set(section.page, count + 1);
        results.push(section);
    }
    return { results, forms: asked.flat().map(([form]) => form) };
}

/** [text] as HTML, with the words that were asked for marked. */
function marked(text, forms) {
    let html = "";
    let at = 0;
    for (const match of text.matchAll(/[\p{L}\p{N}'’]+/gu)) {
        const word = stem(plain(match[0]));
        if (!forms.some((form) => word === form || begins(word, form))) continue;
        html += `${esc(text.slice(at, match.index))}<mark>${esc(match[0])}</mark>`;
        at = match.index + match[0].length;
    }
    return html + esc(text.slice(at));
}

/** The part of a section worth showing: around the first word asked for, cut between words. */
export function snippet(text, forms) {
    let from = 0;
    for (const match of text.matchAll(/[\p{L}\p{N}'’]+/gu)) {
        const word = stem(plain(match[0]));
        if (forms.some((form) => word === form || begins(word, form))) {
            if (match.index > 90) from = text.indexOf(" ", match.index - 60) + 1;
            break;
        }
    }
    const short = text.length - from <= SNIPPET ? text.slice(from) : `${text.slice(from, from + SNIPPET).replace(/\s+\S*$/, "")} …`;
    return `${from ? "… " : ""}${marked(short, forms)}`;
}

/** The list on the results page. Every value is escaped here (pages.js data-html takes it as HTML). */
export function resultsHtml({ results, forms }) {
    return results
        .map(({ page, name, group, heading, slug, text }) => {
            const href = `/wiki/${encodeURIComponent(page)}${slug ? `#${encodeURIComponent(slug)}` : ""}`;
            return `<li><a href="${esc(href)}">${marked(heading, forms)}</a><span class="where">${esc(slug ? name : group)}</span><p>${snippet(text, forms)}</p></li>`;
        })
        .join("");
}

const indexes = new WeakMap();

/**
 * The prepared index, everyone's or a signed-in visitor's, read from the site's files once for as long as this Worker
 * instance lives.
 */
export function wikiIndex(env, url, signedIn = false) {
    const kept = indexes.get(env.ASSETS) ?? new Map();
    indexes.set(env.ASSETS, kept);
    if (kept.has(signedIn)) return kept.get(signedIn);
    const loading = (async () => {
        const lists = await Promise.all(
            ["/wiki/search-index.json", ...(signedIn ? ["/gate/wiki-index.json"] : [])].map(async (path) => {
                const res = await env.ASSETS.fetch(new Request(new URL(path, url.origin)));
                if (!res.ok) throw new Error(`no wiki search index at ${path} (${res.status})`);
                return (await res.json()).pages;
            }),
        );
        return prepare({ pages: lists.flat() });
    })();
    kept.set(signedIn, loading);
    loading.catch(() => kept.delete(signedIn));
    return loading;
}

/** What the results page needs for [query] (gatePage's text, html and flags). */
export async function searchFills(env, url, query, signedIn = false) {
    const q = String(query ?? "").trim().slice(0, MAX_QUERY);
    const found = q ? search(await wikiIndex(env, url, signedIn), q) : { results: [], forms: [] };
    const count = found.results.length;
    return {
        text: { q, count: `${count === MAX_RESULTS ? "The best " : ""}${count} ${count === 1 ? "answer" : "answers"}` },
        html: { results: resultsHtml(found) },
        flags: { empty: !q, found: count > 0, nothing: Boolean(q) && count === 0 },
    };
}
