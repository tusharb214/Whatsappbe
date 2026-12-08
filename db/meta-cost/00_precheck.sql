-- =====================================================================
-- Meta cost sync + price modes - PRECHECK
-- READ-ONLY. Changes nothing. Run it and send the full output.
-- =====================================================================
SELECT VERSION() AS mysql_version, DATABASE() AS current_db;

-- 1. Must not exist yet (expect 0 rows)
SELECT TABLE_NAME FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'meta_cost_daily';

-- 2. Rate card tables from the wallet step (expect 2 rows)
SELECT TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('platform_rate_cards', 'organization_rate_overrides');

-- 3. New columns must not exist yet (expect 0 rows)
SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND ((TABLE_NAME = 'platform_rate_cards' AND COLUMN_NAME IN ('price_mode', 'markup_value', 'meta_cost_auto', 'meta_cost_synced_at', 'meta_cost_sample_volume'))
    OR (TABLE_NAME = 'organization_rate_overrides' AND COLUMN_NAME IN ('price_mode', 'markup_value')));

-- 4. Connected WhatsApp accounts the sync will read (no tokens printed)
SELECT organization_id, waba_id, status, (access_token IS NOT NULL AND access_token <> '') AS has_token
FROM whatsapp_numbers ORDER BY organization_id;
