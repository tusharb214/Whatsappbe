-- Super admin control - VERIFY (read-only)
SELECT TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('platform_features','organization_features','organization_subscriptions','organization_payments');
-- expect 4 tables, 0 rows each
SELECT COLUMN_NAME, IS_NULLABLE FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'users' AND COLUMN_NAME = 'last_login_at';
-- expect 1 row, YES
SELECT id, name, status FROM organizations;
