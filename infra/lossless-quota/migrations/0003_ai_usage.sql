-- What the supporter playlists Worker (infra/ai-playlists) has spent on the AI service, in millionths of a US dollar.
-- One row per UTC month and subject: 't:<supporter token id>' for one supporter, 'all' for everyone together.
-- n = answered requests. Bumped with one upsert after each answer; nothing about the request itself is stored.
-- KEEP IN SYNC: infra/ai-playlists/test/fixtures/quota_0003_ai_usage.sql is a copy for its tests.
CREATE TABLE ai_usage(month TEXT NOT NULL, subject TEXT NOT NULL, micros INTEGER NOT NULL DEFAULT 0, n INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(month, subject));
