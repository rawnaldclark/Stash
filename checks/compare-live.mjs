// Reads stashfm.app and says what it shows that a build doesn't. It only reads: one GET a page, one a second.
//   node compare_live.mjs <web/dist of a build> [https://stashfm.app]
// Against a build of 10f019d5b it should find nothing: then everything that's live is in GitHub, and so in Friday's build.
import { readdirSync, readFileSync, existsSync } from 'node:fs';
import { join, relative } from 'node:path';

const [dist, site = 'https://stashfm.app'] = process.argv.slice(2);
const NAMES = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ', rsquo: '’' };
const words = (html) => html
  .replace(/<(script|style|template)\b[\s\S]*?<\/\1>/gi, ' ')
  .replace(/<a\b[^>]*\bhref="(https?:[^"]*)"[^>]*>/gi, '\n[$1]\n')        // where links lead counts too
  .replace(/<\/?(p|div|li|ul|ol|h\d|section|article|header|footer|nav|main|td|th|tr|table|button|a|br|summary|details|title)\b[^>]*>/gi, '\n')
  .replace(/<[^>]+>/g, '')
  .replace(/&#x([0-9a-f]+);/gi, (_, n) => String.fromCodePoint(parseInt(n, 16)))
  .replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(+n))
  .replace(/&(\w+);/g, (all, n) => NAMES[n] ?? all)
  .split('\n').map((l) => l.replace(/\s+/g, ' ').trim()).filter(Boolean);
const files = (d) => readdirSync(d, { withFileTypes: true }).flatMap((e) =>
  e.isDirectory() ? files(join(d, e.name)) : e.name.endsWith('.html') ? [join(d, e.name)] : []);
const wait = () => new Promise((r) => setTimeout(r, 1000));

if (!dist || !existsSync(dist)) { console.error('Which dist folder?'); process.exit(2); }
const pages = files(dist).map((f) => '/' + relative(dist, f).replaceAll('\\', '/').replace(/(^|\/)index\.html$/, '$1').replace(/\.html$/, ''))
  .filter((p) => !/^\/(404|link)$|^\/gate\//.test(p));
let found = 0;
for (const p of pages) {
  const r = await fetch(site + p, { redirect: 'manual' });
  if (r.status !== 200) { console.log(`${p}: answers ${r.status}, not compared`); await wait(); continue; }
  const file = [p.endsWith('/') ? p + 'index.html' : p + '.html', p + '/index.html'].map((x) => join(dist, x)).find(existsSync);
  const ours = new Set(words(readFileSync(file, 'utf8')));
  const only = [...new Set(words(await r.text()))].filter((l) => !ours.has(l));
  if (only.length) { found++; console.log(`\n${p}: live has ${only.length} line(s) that this build doesn't`); only.forEach((l) => console.log('  ' + l.slice(0, 300))); }
  await wait();
}
// Pages that are live but not in the build at all
const map = await fetch(site + '/sitemap-0.xml').then((r) => (r.ok ? r.text() : '')).catch(() => '');
const gone = [...map.matchAll(/<loc>([^<]+)<\/loc>/g)].map((m) => new URL(m[1]).pathname).filter((p) => !pages.includes(p));
if (!map) console.log('No sitemap to compare the list of pages with');
if (gone.length) { found++; console.log('Live, but not in this build: ' + gone.join(', ')); }
console.log(`\n${pages.length} pages looked at, ${found ? found + ' with something to look at' : 'nothing live is missing from this build'}`);
