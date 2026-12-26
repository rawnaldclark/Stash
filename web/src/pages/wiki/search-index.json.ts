/**
 * /wiki/search-index.json: every section of every wiki page that's for everyone, made at build time. The Worker's /search
 * reads it (worker/search.js). Signed-in visitors' pages are in /gate/wiki-index.json instead.
 */
import type { APIRoute } from 'astro';
import { searchIndex } from '../../data/wiki';

export const GET: APIRoute = () => searchIndex({ signedIn: false });
