/**
 * The sections of the wiki pages only signed-in visitors get. /search adds them for a signed-in visitor (worker/search.js);
 * like everything in /gate/, nobody can open this file itself.
 */
import type { APIRoute } from 'astro';
import { searchIndex } from '../../data/wiki';

export const GET: APIRoute = () => searchIndex({ signedIn: true });
