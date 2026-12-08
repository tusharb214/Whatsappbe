-- =====================================================================
-- Wallet + rate card - ROLLBACK
-- DESTRUCTIVE: drops the 5 wallet tables and every balance, payment record
-- and price in them. Take a backup first and run ONLY if you decide to
-- remove the wallet completely. Existing tables are not touched.
-- =====================================================================
DROP TABLE IF EXISTS `wallet_transactions`;
DROP TABLE IF EXISTS `wallet_recharge_orders`;
DROP TABLE IF EXISTS `organization_wallets`;
DROP TABLE IF EXISTS `organization_rate_overrides`;
DROP TABLE IF EXISTS `platform_rate_cards`;
