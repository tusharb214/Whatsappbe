-- =====================================================================
-- Shopify integration (Phase 3a) - PRECHECK
-- READ-ONLY. Changes nothing. Run it and send the full output.
-- =====================================================================

SELECT VERSION() AS mysql_version, DATABASE() AS current_db;

-- 1. Tables created by ecommerce-release-1 (expect all 4)
SELECT TABLE_NAME, TABLE_ROWS
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('ecommerce_integrations', 'ecommerce_webhook_events',
                     'whatsapp_templates', 'order_notification_templates');

-- 2. Exact structure the Shopify code will write to
SHOW CREATE TABLE ecommerce_integrations\G
SHOW CREATE TABLE ecommerce_webhook_events\G
SHOW CREATE TABLE orders\G
SHOW CREATE TABLE order_items\G
SHOW CREATE TABLE conversations\G

-- 3. Which order columns may be empty (Shopify orders have no WhatsApp chat yet)
SELECT COLUMN_NAME, IS_NULLABLE, COLUMN_TYPE, COLUMN_DEFAULT
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME = 'orders'
ORDER BY ORDINAL_POSITION;

-- 4. Existing data (expect 0 integrations / 0 events so far)
SELECT COUNT(*) AS integrations FROM ecommerce_integrations;
SELECT COUNT(*) AS webhook_events FROM ecommerce_webhook_events;
SELECT source, COUNT(*) AS orders FROM orders GROUP BY source;

-- 5. Order number format in use today (to pick a non-clashing one for Shopify)
SELECT order_number FROM orders ORDER BY id DESC LIMIT 3;
