-- =====================================================================
-- Campaigns - PRECHECK
-- READ-ONLY. Changes nothing. No new tables are needed (created by the
-- e-commerce release migration). Send the full output.
-- =====================================================================
SELECT VERSION() AS mysql_version, DATABASE() AS current_db;

-- 1. Exact structure the campaign code writes to
SHOW CREATE TABLE campaigns\G
SHOW CREATE TABLE campaign_recipients\G

-- 2. Columns used for order filters and the Inbox (expect 4 + 2 rows)
SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND ((TABLE_NAME = 'orders' AND COLUMN_NAME IN ('contact_id', 'total_amount', 'status', 'created_at'))
    OR (TABLE_NAME = 'messages' AND COLUMN_NAME IN ('campaign_id', 'category')))
ORDER BY TABLE_NAME, COLUMN_NAME;

-- 3. Approved templates and existing campaigns (expect 0 campaigns)
SELECT organization_id, status, COUNT(*) AS templates FROM whatsapp_templates GROUP BY organization_id, status;
SELECT COUNT(*) AS campaigns FROM campaigns;
SELECT organization_id, phone_number_id IS NOT NULL AS has_phone_number_id, status FROM whatsapp_numbers;
