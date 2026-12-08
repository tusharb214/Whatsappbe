-- =====================================================================
-- Meta cost sync + price modes - ROLLBACK
-- DESTRUCTIVE: drops meta_cost_daily (synced Meta costs) and the new
-- columns (price modes and markups). Prices typed as FIXED stay.
-- Deploy the previous backend code first. Run ONLY with approval.
-- =====================================================================
DROP TABLE IF EXISTS `meta_cost_daily`;
ALTER TABLE `platform_rate_cards`
  DROP COLUMN `price_mode`, DROP COLUMN `markup_value`, DROP COLUMN `meta_cost_auto`,
  DROP COLUMN `meta_cost_synced_at`, DROP COLUMN `meta_cost_sample_volume`;
ALTER TABLE `organization_rate_overrides`
  DROP COLUMN `price_mode`, DROP COLUMN `markup_value`;
