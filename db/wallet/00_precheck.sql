-- =====================================================================
-- Wallet + rate card - PRECHECK
-- READ-ONLY. Changes nothing. Run it and send the full output.
-- =====================================================================

SELECT VERSION() AS mysql_version, DATABASE() AS current_db;

-- 1. None of these should exist yet (expect 0 rows)
SELECT TABLE_NAME
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('platform_rate_cards', 'organization_rate_overrides', 'organization_wallets',
                     'wallet_transactions', 'wallet_recharge_orders');

-- 2. organizations.id / users.id must be BIGINT (used by foreign keys)
SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND ((TABLE_NAME = 'organizations' AND COLUMN_NAME = 'id')
    OR (TABLE_NAME = 'users' AND COLUMN_NAME = 'id'));

-- 3. Table engine / collation of organizations
SELECT TABLE_NAME, ENGINE, TABLE_COLLATION
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'organizations';

SELECT id, name, status FROM organizations;
