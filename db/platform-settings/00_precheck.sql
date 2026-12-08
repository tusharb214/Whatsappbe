-- =====================================================================
-- Platform settings - PRECHECK
-- READ-ONLY. Changes nothing. Run it and send the full output.
-- =====================================================================
SELECT VERSION() AS mysql_version, DATABASE() AS current_db;

-- Must not exist yet (expect 0 rows)
SELECT TABLE_NAME FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_settings';

-- Wallet tables from the previous step (expect 5 rows)
SELECT TABLE_NAME FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('platform_rate_cards', 'organization_rate_overrides', 'organization_wallets',
                     'wallet_transactions', 'wallet_recharge_orders');
