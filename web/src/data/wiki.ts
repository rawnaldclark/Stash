/**
 * The wiki's menu and its pages in order. The words are in src/content/wiki/*.md; how to add a page is in
 * web/README.md, "The wiki".
 */
import { getCollection, render, type CollectionEntry } from 'astro:content';
import type { IconName } from '../components/Icon.astro';

/** What the pages were last checked against. Change it when you've gone through them for a new release. */
export const CHECKED = { version: '0.9.129', date: 'December 24, 2026' } as const;

/**
 * The parts of the menu, in order. `colour` is the group's sleeve on the wiki's first page and the top of its pages;
 * on a `dark` one the words are white.
 */
export const GROUPS: { id: CollectionEntry<'wiki'>['data']['group']; title: string; about: string; icon: IconName; colour: string; dark: boolean }[] = [
  { id: 'start', title: 'Start here', about: 'Install Stash and bring your music in.', icon: 'play-circle', colour: '#b792f2', dark: false },
  { id: 'music', title: 'Your music', about: 'Accounts, sync, playlists, downloads and files.', icon: 'library', colour: '#8fcdf0', dark: false },
  { id: 'listen', title: 'Listening', about: 'The player, the sound, and finding something new.', icon: 'headphones', colour: '#f2953f', dark: false },
  { id: 'devices', title: 'Your devices', about: 'Speakers, computers, the iPhone, and a new phone.', icon: 'computer', colour: '#6a2be0', dark: true },
  { id: 'people', title: 'With others', about: 'Share music and listen along.', icon: 'group', colour: '#b2224c', dark: true },
  { id: 'help', title: 'Help', about: "When something's off, and where to ask.", icon: 'forum', colour: '#0b2a7c', dark: true },
];

/** The questions the first page offers under its search box: what people ask most. */
export const POPULAR = [
  { href: '/wiki/sync#a-playlist-is-missing', label: 'A playlist is missing' },
  { href: '/wiki/fix#songs-wont-play', label: "Songs won't play" },
  { href: '/wiki/storage#where-are-my-downloaded-songs', label: 'Where are my downloads?' },
  { href: '/wiki/backup#move-to-a-new-phone', label: 'Move to a new phone' },
  { href: '/wiki/accounts#can-my-account-get-banned-for-using-stash', label: 'Is it safe for my account?' },
  { href: '/wiki/web-player#how-do-i-get-into-the-web-player', label: 'Get into the web player' },
];

export type WikiPage = CollectionEntry<'wiki'>;

/** Drafts are in the dev server and in a build made with WIKI_DRAFTS=1 (a preview), never in the site itself. */
export const SHOW_DRAFTS = import.meta.env.DEV || process.env.WIKI_DRAFTS === '1';

const groupAt = (id: string) => GROUPS.findIndex((group) => group.id === id);

/** Every page, in the menu's order. */
export async function wikiPages(): Promise<WikiPage[]> {
  const pages = await getCollection('wiki', ({ data }) => SHOW_DRAFTS || !data.draft);
  return pages.sort((a, b) => groupAt(a.data.group) - groupAt(b.data.group) || a.data.order - b.data.order || a.id.localeCompare(b.id));
}

export const pageUrl = (page: WikiPage) => `/wiki/${page.id}`;
export const menuName = (page: WikiPage) => page.data.menu ?? page.data.title;

export const groupOf = (page: WikiPage) => GROUPS[groupAt(page.data.group)]!;

/**
 * The data-if for a link to [page]: the Worker takes links to a signed-in visitors' page out for everyone else
 * (worker/pages.js). Every list of pages needs it; a page's own words can't link to one (worker/test/search.test.js).
 */
export const onlyIf = (page: WikiPage) => (page.data.signedIn ? 'signed-in' : undefined);

/** A link to the page before or after, and who gets it: beside a signed-in visitors' page, everyone else goes past it. */
export interface Neighbour {
  page: WikiPage;
  when?: 'signed-in' | 'signed-out';
}

function neighbours(pages: WikiPage[], index: number, step: 1 | -1): Neighbour[] {
  const next = pages[index + step];
  if (!next) return [];
  if (!next.data.signedIn) return [{ page: next }];
  let past = index + step;
  while (pages[past]?.data.signedIn) past += step;
  return [{ page: next, when: 'signed-in' }, ...(pages[past] ? [{ page: pages[past], when: 'signed-out' as const }] : [])];
}

/** The pages to build at one address: everyone's at /wiki/<page>, signed-in visitors' at /gate/wiki/<page>. */
export async function articlePaths({ signedIn }: { signedIn: boolean }) {
  const pages = await wikiPages();
  return pages
    .map((page, index) => ({
      params: { id: page.id },
      props: {
        page,
        before: neighbours(pages, index, -1),
        after: neighbours(pages, index, 1),
        // A related page that's a draft isn't there to link to.
        related: page.data.related.map((id) => pages.find((other) => other.id === id)).filter((other) => other !== undefined),
      },
    }))
    .filter(({ props }) => props.page.data.signedIn === signedIn);
}

/** The menu: each group with its pages. */
export async function wikiMenu() {
  const pages = await wikiPages();
  return GROUPS.map((group) => ({ ...group, pages: pages.filter((page) => page.data.group === group.id) }));
}

export interface Section {
  heading: string;
  /** The heading's id on the page, or '' for the page's own opening. */
  slug: string;
  text: string;
}

/** Markdown as the plain words a search looks through. */
const plain = (markdown: string) =>
  markdown
    .replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1')
    .replace(/^\s*\|?[\s:|-]+\|?\s*$/gm, '')
    .replace(/\s*\|\s*/g, ' ')
    .replace(/^\s*(?:[-*]|\d+\.)\s+/gm, '')
    .replace(/[*`]/g, '')
    .replace(/\s+/g, ' ')
    .trim();

/** A page cut at its headings: what the search finds, and what the list of every question shows. */
export async function sectionsOf(page: WikiPage): Promise<Section[]> {
  const { headings } = await render(page);
  const [opening, ...parts] = (page.body ?? '').split(/^#{2,3} .+$/m);
  if (parts.length !== headings.length) throw new Error(`wiki/${page.id}.md: ${headings.length} headings, but ${parts.length} parts`);
  return [
    { heading: page.data.title, slug: '', text: `${page.data.description} ${plain(opening)}`.trim() },
    ...headings.map((heading, index) => ({ heading: heading.text, slug: heading.slug, text: plain(parts[index]) })),
  ];
}

/** What the Worker's /search reads (worker/search.js says what each field is): everyone's pages, or signed-in visitors'. */
export async function searchIndex({ signedIn }: { signedIn: boolean }): Promise<Response> {
  const pages = await Promise.all(
    (await wikiPages())
      .filter((page) => page.data.signedIn === signedIn)
      .map(async (page) => ({
        id: page.id,
        name: menuName(page),
        group: groupOf(page).title,
        words: page.data.words.join(' '),
        sections: (await sectionsOf(page)).map(({ heading, slug, text }) => [heading, slug, text]),
      })),
  );
  return new Response(JSON.stringify({ pages }), { headers: { 'Content-Type': 'application/json' } });
}
