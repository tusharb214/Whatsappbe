-- Wallet + rate card - VERIFY (read-only)
SELECT TABLE_NAME, TABLE_ROWS
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('platform_rate_cards', 'organization_rate_overrides', 'organization_wallets',
                     'wallet_transactions', 'wallet_recharge_orders');
-- expect 5 tables, 0 rows each

SELECT TABLE_NAME, CONSTRAINT_NAME
FROM information_schema.TABLE_CONSTRAINTS
WHERE TABLE_SCHEMA = DATABASE() AND CONSTRAINT_TYPE IN ('UNIQUE', 'FOREIGN KEY')
  AND TABLE_NAME IN ('platform_rate_cards', 'organization_rate_overrides', 'organization_wallets',
                     'wallet_transactions', 'wallet_recharge_orders')
ORDER BY TABLE_NAME, CONSTRAINT_NAME;
-- expect 9 rows
