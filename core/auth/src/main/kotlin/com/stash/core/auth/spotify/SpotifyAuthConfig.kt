package com.stash.core.auth.spotify

/**
 * Static configuration for the Spotify sp_dc cookie-based authentication flow
 * and the GraphQL Partner API.
 *
 * Instead of requiring a Spotify Developer account and OAuth client credentials,
 * this approach uses the sp_dc cookie extracted from the user's browser session
 * to obtain web-player access tokens. This is the same mechanism used by open-source
 * tools such as Spotube and SpotDL.
 *
 * The GraphQL Partner API (api-partner.spotify.com) is the same backend used by the
 * official Spotify web player. It requires both an access token (from sp_dc) and a
 * client token (from the clienttoken endpoint).
 *
 * As of 2025, Spotify requires a TOTP code to be sent alongside the token request.
 * The TOTP is derived from a fixed cipher using a Spotify-specific key derivation
 * scheme (XOR transform -> hex encode -> Base32 decode -> HMAC-SHA1 TOTP).
 */
object SpotifyAuthConfig {

    // -- Token endpoints ------------------------------------------------------

    /** Endpoint that returns a short-lived web-player access token when given a valid sp_dc cookie. */
    const val TOKEN_ENDPOINT = "https://open.spotify.com/api/token"

    /** Endpoint for obtaining a client token required by the GraphQL Partner API. */
    const val CLIENT_TOKEN_ENDPOINT = "https://clienttoken.spotify.com/v1/clienttoken"

    // -- GraphQL Partner API --------------------------------------------------

    /** Base endpoint for all GraphQL persisted queries (Spotify web player backend). */
    const val GRAPHQL_ENDPOINT = "https://api-partner.spotify.com/pathfinder/v1/query"

    /**
     * Fallback web player client version. Used only if scraping the live version
     * from open.spotify.com fails. Updated manually as a last resort.
     */
    const val CLIENT_VERSION_FALLBACK = "1.2.87.311.g2db0c2c4"

    /**
     * Persisted query hash for the `libraryV3` operation.
     * Returns the user's library including playlists, liked songs, and episodes.
     * Scraped from the Spotify web player JS bundles; stable for weeks at a time.
     */
    const val HASH_LIBRARY_V3 = "973e511ca44261fda7eebac8b653155e7caee3675abb4fb110cc1b8c78b091c3"

    /**
     * Persisted query hash for the `fetchPlaylist` operation.
     * Returns track contents of a specific playlist by URI.
     * Scraped from the Spotify web player JS bundles; stable for weeks at a time.
     */
    const val HASH_FETCH_PLAYLIST = "32b05e92e438438408674f95d0fdad8082865dc32acd55bd97f5113b8579092b"

    /**
     * Persisted query hash for the `fetchLibraryTracks` operation.
     * Returns the user's Liked Songs (collection:tracks). This is different from
     * fetchPlaylist because Liked Songs isn't a real playlist — it's a "collection".
     */
    const val HASH_FETCH_LIBRARY_TRACKS = "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240"

    /**
     * Persisted query hash for the `home` operation.
     * Returns the Spotify home feed with personalized sections including
     * Daily Mixes, Discover Weekly, Release Radar, etc.
     *
     * SEED value (web-player.981dd70a.js, 2026-09-06). Every query hash here
     * is a seed: on a `PersistedQueryNotFound` the client re-scrapes the live
     * bundle (SpotifyAuthManager.scrapePersistedQueryHash) and retries once.
     * #471: the previous seed (23e37f2e…) rotated and Daily Mixes vanished.
     */
    const val HASH_HOME = "76243c78b0e20ecdbe41b794dec8cbe73f75e585b0a7201b8d2e84578412847a"

    /**
     * Persisted query hash for the `searchDesktop` operation — the search the
     * Spotify web player uses for search-as-you-type. Unlike the public
     * /v1/search REST endpoint (which hard-rate-limits both client_credentials
     * AND sp_dc tokens — 24h then short 429s), this is the first-party Partner
     * API the web client hammers at high volume, so it tolerates our on-demand
     * lookups. Returns full track metadata (name/artists/duration) so the
     * bulletproof SpotifySearchScorer still runs.
     * Scraped from the web player JS bundles; rotates every few weeks — if
     * searchDesktop starts returning HTTP 400 "PersistedQueryNotFound", refresh
     * this from a current web-player session. Alt recently-seen hash:
     * 21969b655b795601fb2d2204a4243188e75fdc6d3520e7b9cd3f4db2aff9591e
     */
    const val HASH_SEARCH_DESKTOP = "75bbf6bfcfdf85b8fc828417bfad92b7cd66bf7f556d85670f4da8292373ebec"

    /**
     * Persisted-query hash for `queryArtistOverview` (the web player's artist page), read for the
     * artist's photo gallery and wide header. Variables: `uri`, `locale`, `preReleaseV2`. From
     * web-player.f954508a.js (2026-10-29); a rotated hash is re-scraped by executeGraphQL.
     */
    const val HASH_ARTIST_OVERVIEW = "9f8134ef565e78621f1e1793555bd6633c5ac144ae0f89604ed3ae3f80b3c8e6"

    /**
     * Persisted-query hash for `getAlbum` (the web player's album page), read for a saved album's
     * tracklist in its own order. Variables: `uri`, `locale`, `offset`, `limit` (50 a page). From
     * web-player.c263f3db.js (2026-11-02); a rotated hash is re-scraped by executeGraphQL.
     */
    const val HASH_GET_ALBUM = "0b6ce3511e1b02e4a40fa95440f992acbe85080eb308af9194322d708fc1914f"

    /**
     * Persisted-query hash for `areEntitiesInLibrary` (the tick beside a song in the web player): whether songs are in Liked
     * Songs. Variables: `uris`, full `spotify:track:…` URIs. From web-player.8f01dab7.js (2026-12-31); a rotated hash is
     * re-scraped by executeGraphQL.
     */
    const val HASH_IN_LIBRARY = "134337999233cc6fdd6b1e6dbf94841409f04a946c5c7b744b09ba0dfe5a85ed"

    /** Operation name of the web player's "who is signed in" query; see [HASH_PROFILE_ATTRIBUTES]. */
    const val OP_PROFILE_ATTRIBUTES = "profileAttributes"

    /**
     * Persisted-query hash for `profileAttributes`, the web player's own "who is signed in" query
     * (its top-bar avatar). No variables; answers `data.me.profile` with `username` (the account's
     * Spotify user id, which never changes), `name` (its display name) and `uri`. The only account
     * identity a sign-in has: the token itself is opaque and carries no username (#429's log).
     * From web-player.c263f3db.js (2026-11-02); a rotated hash is re-scraped from the bundle.
     */
    const val HASH_PROFILE_ATTRIBUTES = "08ffb4730af3746e04a8301396f20875dbbce10c75243803091a9274eacc8ac0"

    /**
     * Persisted query hash for the `addToLibrary` / `removeFromLibrary`
     * mutations — the heart button in the Spotify web player. One
     * multi-operation persisted document backs both (also pinLibraryItem /
     * unpinLibraryItem), so the same hash serves add and remove; the
     * `operationName` selects which mutation runs.
     *
     * This is the CORRECT save-a-track path: the public REST `PUT /v1/me/tracks`
     * was deprecated in Spotify's Feb-2026 Web API change AND is hard-throttled
     * for sp_dc web-player tokens (429 → 24h Retry-After). This GraphQL mutation
     * is what the real web player uses, on the same token the app already reads
     * the library with.
     *
     * Extracted 2026-07-04 from web-player.687461f7.js
     * (`new X("addToLibrary","mutation","<hash>",null)`). Rotates with the web
     * player build — this is the SEED value; on a `PersistedQueryNotFound`
     * error the client re-scrapes the live hash (see
     * SpotifyAuthManager.scrapeLibraryMutationHash) and retries.
     */
    const val HASH_LIBRARY_MUTATION = "1ad0d40b3c09660d818b9e770eb1e84745dfbe941df159a64f8772b6fa2bfc3a"

    /**
     * GraphQL variable name carrying the track URIs for the library mutations.
     * The value is an ARRAY of full `spotify:track:…` URIs (NOT bare ids, unlike
     * the old REST endpoint). Confirmed from the web player call sites
     * `await e(op, { libraryItemUris: uris }, ["libraryItemUris"])`.
     */
    const val LIBRARY_MUTATION_URIS_VAR = "libraryItemUris"

    // -- Legacy (kept for reference, no longer used by API client) -------------

    /** Base URL for the Spotify Web API v1 (blocked for sp_dc tokens). */
    const val WEB_API_BASE = "https://api.spotify.com/v1"

    /** Name of the browser cookie that acts as the long-lived authentication credential. */
    const val SP_DC_COOKIE_NAME = "sp_dc"

    // -- TOTP configuration ---------------------------------------------------

    /** TOTP algorithm version expected by the token endpoint. */
    const val TOTP_VERSION = "61"

    /** TOTP time-step interval in seconds (RFC 6238 default). */
    const val TOTP_INTERVAL = 30L

    /** Number of digits in the generated TOTP code. */
    const val TOTP_DIGITS = 6

    /**
     * Cipher bytes for TOTP secret derivation (version 61).
     *
     * These are XOR-transformed with a positional key to produce the raw material
     * that is then hex-encoded and Base32-decoded into the HMAC-SHA1 secret.
     */
    val SECRET_CIPHER = intArrayOf(
        44, 55, 47, 42, 70, 40, 34, 114, 76, 74,
        50, 111, 120, 97, 75, 76, 94, 102, 43, 69,
        49, 120, 118, 80, 64, 78,
    )
}
