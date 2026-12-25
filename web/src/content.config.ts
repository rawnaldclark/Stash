/**
 * The wiki's pages: one Markdown file each in src/content/wiki/, served at /wiki/<file name>.
 * How to write one is in web/README.md, "The wiki".
 */
import { defineCollection } from 'astro:content';
import { glob } from 'astro/loaders';
import { z } from 'astro/zod';

const wiki = defineCollection({
  loader: glob({ pattern: '*.md', base: './src/content/wiki' }),
  schema: z.strictObject({
    /** The page's heading, and its <title>. */
    title: z.string(),
    /** A shorter name for the menu, when the title is long. */
    menu: z.string().optional(),
    /** One sentence under the heading, also used for search engines and link previews. */
    description: z.string(),
    /** Which part of the menu it's in (src/data/wiki.ts, GROUPS), and its place there. */
    group: z.enum(['start', 'music', 'listen', 'people', 'devices', 'help']),
    order: z.number(),
    /** An app screenshot beside the heading: a name from src/data/screenshots.ts. */
    shot: z.enum(['home', 'now-playing', 'lyrics', 'library', 'playlists', 'search', 'sync']).optional(),
    /** Other words people search for that the page doesn't use. Never shown. */
    words: z.array(z.coerce.string()).default([]),
    /** Pages to suggest at the end: file names without .md. */
    related: z.array(z.string()).default([]),
    /** Written, but left out of the site. `WIKI_DRAFTS=1 npm run build` and `npm run dev` show it, marked as a draft. */
    draft: z.boolean().default(false),
    /** Only for visitors signed in to the site: nobody else can open it, find it, or see a link to it (web/README.md, "The wiki"). */
    signedIn: z.boolean().default(false),
  }),
});

export const collections = { wiki };
