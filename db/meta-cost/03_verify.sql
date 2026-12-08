-- Meta cost sync + price modes - VERIFY (read-only)
SELECT TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'meta_cost_daily';
-- expect 1 row

SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND ((TABLE_NAME = 'platform_rate_cards' AND COLUMN_NAME IN ('price_mode', 'markup_value', 'meta_cost_auto', 'meta_cost_synced_at', 'meta_cost_sample_volume'))
    OR (TABLE_NAME = 'organization_rate_overrides' AND COLUMN_NAME IN ('price_mode', 'markup_value')))
ORDER BY TABLE_NAME, COLUMN_NAME;
-- expect 7 rows

-- Existing prices are unchanged and FIXED
SELECT id, country_prefix, category, meta_cost, sell_price, price_mode FROM platform_rate_cards;
