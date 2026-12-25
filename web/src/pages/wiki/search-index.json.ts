/**
 * /wiki/search-index.json: every section of every wiki page, made at build time. The Worker's /search reads it
 * (worker/search.js, which says what each field is).
 */
import type { APIRoute } from 'astro';
import { groupOf, menuName, sectionsOf, wikiPages } from '../../data/wiki';

export const GET: APIRoute = async () => {
  const pages = await Promise.all(
    (await wikiPages()).map(async (page) => ({
      id: page.id,
      name: menuName(page),
      group: groupOf(page).title,
      words: page.data.words.join(' '),
      sections: (await sectionsOf(page)).map(({ heading, slug, text }) => [heading, slug, text]),
    })),
  );
  return new Response(JSON.stringify({ pages }), { headers: { 'Content-Type': 'application/json' } });
};
