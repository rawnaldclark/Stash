-- stash-claims (binding CLAIMS_DB): which donor each supporter token was given to (src/claim.js, "The Opus pass").
-- Apply with: npx wrangler d1 migrations apply stash-claims --remote   (see ../README.md, "Supporter claim").
--
-- A supporter token is good for unlimited lossless for as long as it is not withdrawn, but playlists made by the
-- larger model are for the month a donation covers. To say whether a token's owner still gives, the tip jar has to
-- know whose it is: tid is the token's 32-hex id, email_hash the donor's (HMAC-SHA256 of the address with
-- EMAIL_PEPPER, as in ACCESS_KV access:<hash>). No address is stored. A token from before this table has no row:
-- its owner claims again with their email to get one.
CREATE TABLE IF NOT EXISTS supporter_tokens (
    tid        TEXT PRIMARY KEY,
    email_hash TEXT NOT NULL,
    issued_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS supporter_tokens_email_hash ON supporter_tokens (email_hash);
