-- Platform settings - VERIFY (read-only)
SELECT TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_settings';
-- expect 1 row, 0 rows in it

-- Only key names and whether each is a secret; values are never printed
SELECT setting_key, secret, updated_at FROM platform_settings ORDER BY setting_key;
