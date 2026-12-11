-- Posts live 90 days, not 30 (src/community.js POST_TTL_MS). A post made before this keeps the 30 days it was stamped with,
-- so give the ones still live the 60 more: expires_at, in ms like created_at, becomes created_at + 90 days.
-- Live = what the Worker counts as live (src/community.js LIMITS_SQL): not taken down, not yet expired. The
-- expires_at - created_at = 30 days guard keeps a second run from adding another 60. Posts already expired, taken down
-- or removed are left alone; the daily cron deletes them as before.
UPDATE posts
   SET expires_at = expires_at + 5184000000
 WHERE removed_at IS NULL
   AND expires_at > CAST(strftime('%s', 'now') AS INTEGER) * 1000
   AND expires_at - created_at = 2592000000;
