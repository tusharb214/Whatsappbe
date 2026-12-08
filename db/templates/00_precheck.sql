-- =====================================================================
-- Templates + marketing consent - PRECHECK
-- READ-ONLY. Changes nothing. No new tables are needed: these were
-- created by the e-commerce release migration. Send the full output.
-- =====================================================================
SELECT VERSION() AS mysql_version, DATABASE() AS current_db;

-- 1. Expect all 5 tables
SELECT TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('whatsapp_templates', 'marketing_consent_events', 'order_notification_templates',
                     'campaigns', 'campaign_recipients');

-- 2. Exact structure the code writes to
SHOW CREATE TABLE whatsapp_templates\G
SHOW CREATE TABLE marketing_consent_events\G

-- 3. Contact consent columns (expect 4 rows)
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'contacts'
  AND COLUMN_NAME IN ('marketing_status', 'marketing_consent_source', 'marketing_opt_in_at', 'marketing_opt_out_at');

-- 4. Current consent counts and connected WhatsApp accounts (no tokens printed)
SELECT organization_id, marketing_status, COUNT(*) AS contacts FROM contacts GROUP BY organization_id, marketing_status;
SELECT organization_id, waba_id, status, (access_token IS NOT NULL AND access_token <> '') AS has_token FROM whatsapp_numbers;
