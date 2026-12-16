/**
 * The Home ticker's announcements, remote: a JSON document in STASH_KV under `ticker_announcements`, written by
 * scripts/announce.mjs and served inside the supporters response (GET /), so the apps show a new line without an
 * update. Shape:
 *
 *   {"announcements":[{"id":"mission","text":"...","from":"YYYY-MM-DD"?,"until":"YYYY-MM-DD"?,"apps":["android","desktop","web"]?}],"every":3?}
 *
 * Plain text only, trimmed, at most 280 characters; ids are unique slugs; the order is the rotation order.
 * `from` and `until` are inclusive calendar days. Shared by the Worker (serving, lenient: a bad entry is skipped,
 * never a 500) and by the script (writing, strict: a bad entry is an error).
 */

export const ANNOUNCEMENTS_KEY = "ticker_announcements";
export const MAX_TEXT = 280;
export const APPS = ["android", "desktop", "web"];
export const MIN_EVERY = 1;
export const MAX_EVERY = 50;

const ID_RE = /^[a-z0-9][a-z0-9-]{0,39}$/;
const DAY_RE = /^\d{4}-\d{2}-\d{2}$/;

/** True for a real calendar day written YYYY-MM-DD. */
export function isDay(s) {
    if (typeof s !== "string" || !DAY_RE.test(s)) return false;
    const d = new Date(`${s}T00:00:00Z`);
    return !Number.isNaN(d.getTime()) && d.toISOString().slice(0, 10) === s;
}

/** Why `text` can't be an announcement, or null. Markup and links are refused: the apps show plain text. */
export function textProblem(text) {
    if (typeof text !== "string") return "text must be a string";
    const t = text.trim();
    if (!t) return "text is empty";
    if (t.length > MAX_TEXT) return `text is ${t.length} characters; the limit is ${MAX_TEXT}`;
    if (/[<>]/.test(t)) return "text can't contain < or > (plain text only, no markup)";
    if (/(https?:\/\/|www\.)/i.test(t)) return "text can't contain links (plain text only)";
    if (/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/.test(t)) return "text can't contain control characters or line breaks";
    return null;
}

/** Why `e` is not a valid entry (strict, for the script), or null. */
export function entryProblem(e) {
    if (!e || typeof e !== "object" || Array.isArray(e)) return "not an object";
    if (typeof e.id !== "string" || !ID_RE.test(e.id)) return "id must be a lowercase slug (a-z, 0-9, dashes; at most 40 characters)";
    const tp = textProblem(e.text);
    if (tp) return tp;
    if (e.from !== undefined && !isDay(e.from)) return "from must be a real date, YYYY-MM-DD";
    if (e.until !== undefined && !isDay(e.until)) return "until must be a real date, YYYY-MM-DD";
    if (e.from !== undefined && e.until !== undefined && e.until < e.from) return "until is before from";
    if (e.apps !== undefined) {
        if (!Array.isArray(e.apps) || e.apps.length === 0) return "apps must be a non-empty list";
        for (const a of e.apps) if (!APPS.includes(a)) return `unknown app "${a}" (use ${APPS.join(", ")})`;
        if (new Set(e.apps).size !== e.apps.length) return "apps lists an app twice";
    }
    return null;
}

/** Why `every` is not valid, or null. */
export function everyProblem(n) {
    if (!Number.isInteger(n) || n < MIN_EVERY || n > MAX_EVERY) return `every must be a whole number from ${MIN_EVERY} to ${MAX_EVERY}`;
    return null;
}

/** Strict check of a whole document, for the script: the list of problems (empty = fine). */
export function documentProblems(doc) {
    if (!doc || typeof doc !== "object" || !Array.isArray(doc.announcements)) return ['the document needs an "announcements" list'];
    const problems = [];
    const seen = new Set();
    doc.announcements.forEach((e, i) => {
        const p = entryProblem(e);
        const label = e && typeof e.id === "string" ? `"${e.id}"` : `#${i + 1}`;
        if (p) problems.push(`announcement ${label}: ${p}`);
        else if (seen.has(e.id)) problems.push(`announcement "${e.id}": id used twice`);
        else seen.add(e.id);
    });
    if (doc.every !== undefined) {
        const p = everyProblem(doc.every);
        if (p) problems.push(p);
    }
    return problems;
}

/** One entry as the clients get it: only the known fields, text trimmed. */
function publicEntry(e) {
    const out = { id: e.id, text: e.text.trim() };
    if (e.from !== undefined) out.from = e.from;
    if (e.until !== undefined) out.until = e.until;
    if (e.apps !== undefined) out.apps = [...e.apps];
    return out;
}

/** Whether the entry is shown on `today` (YYYY-MM-DD). */
export function activeOn(e, today) {
    return (e.from === undefined || e.from <= today) && (e.until === undefined || today <= e.until);
}

/** `a` or `b`'s app filter: whether the entry is shown in `app`. */
export function showsIn(e, app) {
    return e.apps === undefined || e.apps.includes(app);
}

/**
 * What the supporters response gains: `{announcements, every?}` of the entries active on `today`, or `{}` when the
 * key is missing or unreadable (clients then keep their built-in lines). Lenient: an invalid or repeated entry is
 * left out, a bad `every` is dropped; one typo never blanks the ticker or breaks the supporters response.
 */
export async function announcementFields(env, today) {
    let raw;
    try {
        raw = await env.STASH_KV.get(ANNOUNCEMENTS_KEY);
    } catch (err) {
        console.error("announcements not read:", err && err.message);
        return {};
    }
    if (!raw) return {};
    let doc;
    try {
        doc = JSON.parse(raw);
    } catch {
        console.error("announcements: stored value is not JSON");
        return {};
    }
    if (!doc || !Array.isArray(doc.announcements)) return {};
    const seen = new Set();
    const list = [];
    for (const e of doc.announcements) {
        if (entryProblem(e) || seen.has(e.id)) continue;
        seen.add(e.id);
        if (activeOn(e, today)) list.push(publicEntry(e));
    }
    const out = { announcements: list };
    if (doc.every !== undefined && !everyProblem(doc.every)) out.every = doc.every;
    return out;
}

/** The day on the Worker's clock, UTC. */
export const todayUtc = (now = new Date()) => now.toISOString().slice(0, 10);
