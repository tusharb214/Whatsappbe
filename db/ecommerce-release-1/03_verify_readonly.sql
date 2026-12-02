-- =====================================================================
-- SiteGenius WhatsApp SaaS - E-commerce release 1
-- 03_verify_readonly.sql
--
-- READ-ONLY. Confirms the migration result. Every check prints OK or MISSING.
--
-- Run:  sudo mysql sitegeniuswhatsapp < 03_verify_readonly.sql > ~/verify_output.txt
-- =====================================================================

SELECT '--- 1. New columns on existing tables (all must be OK) ---' AS section;
SELECT x.tbl, x.col,
       IF(c.COLUMN_NAME IS NULL, 'MISSING', 'OK') AS check_result,
       c.COLUMN_TYPE, c.IS_NULLABLE, c.COLUMN_DEFAULT
FROM (
              SELECT 'contacts' tbl, 'source' col
    UNION ALL SELECT 'contacts', 'marketing_status'
    UNION ALL SELECT 'contacts', 'marketing_consent_source'
    UNION ALL SELECT 'contacts', 'marketing_opt_in_at'
    UNION ALL SELECT 'contacts', 'marketing_opt_out_at'
    UNION ALL SELECT 'contacts', 'total_orders'
    UNION ALL SELECT 'contacts', 'total_spent'
    UNION ALL SELECT 'contacts', 'first_order_at'
    UNION ALL SELECT 'contacts', 'last_order_at'
    UNION ALL SELECT 'contacts', 'updated_at'
    UNION ALL SELECT 'orders',   'source'
    UNION ALL SELECT 'orders',   'integration_id'
    UNION ALL SELECT 'orders',   'external_order_id'
    UNION ALL SELECT 'orders',   'external_order_number'
    UNION ALL SELECT 'orders',   'external_status'
    UNION ALL SELECT 'orders',   'customer_email'
    UNION ALL SELECT 'messages', 'category'
    UNION ALL SELECT 'messages', 'campaign_id'
) x
LEFT JOIN information_schema.COLUMNS c
       ON c.TABLE_SCHEMA = DATABASE() AND c.TABLE_NAME = x.tbl AND c.COLUMN_NAME = x.col;

SELECT '--- 2. Changed column definitions ---' AS section;
SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE,
       CASE
         WHEN TABLE_NAME = 'orders' AND COLUMN_NAME = 'status'
              THEN IF(COLUMN_TYPE LIKE '%''SHIPPED''%', 'OK', 'MISSING SHIPPED')
         WHEN TABLE_NAME = 'order_items' AND COLUMN_NAME = 'product_id'
              THEN IF(IS_NULLABLE = 'YES', 'OK', 'STILL NOT NULL')
       END AS check_result
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND ((TABLE_NAME = 'orders' AND COLUMN_NAME = 'status')
    OR (TABLE_NAME = 'order_items' AND COLUMN_NAME = 'product_id'));

SELECT '--- 3. New tables (all must be OK) ---' AS section;
SELECT x.tbl, IF(t.TABLE_NAME IS NULL, 'MISSING', 'OK') AS check_result, t.TABLE_COLLATION
FROM (
              SELECT 'ecommerce_integrations' tbl
    UNION ALL SELECT 'ecommerce_webhook_events'
    UNION ALL SELECT 'whatsapp_templates'
    UNION ALL SELECT 'order_notification_templates'
    UNION ALL SELECT 'marketing_consent_events'
    UNION ALL SELECT 'campaigns'
    UNION ALL SELECT 'campaign_recipients'
) x
LEFT JOIN information_schema.TABLES t
       ON t.TABLE_SCHEMA = DATABASE() AND t.TABLE_NAME = x.tbl;

SELECT '--- 4. New indexes and foreign keys on existing tables (all must be OK) ---' AS section;
SELECT x.tbl, x.idx, IF(s.INDEX_NAME IS NULL, 'MISSING', 'OK') AS check_result
FROM (
              SELECT 'contacts' tbl, 'idx_contacts_org_marketing' idx
    UNION ALL SELECT 'contacts', 'idx_contacts_org_last_order'
    UNION ALL SELECT 'orders',   'uk_orders_org_integration_external'
    UNION ALL SELECT 'orders',   'idx_orders_org_contact'
    UNION ALL SELECT 'orders',   'idx_orders_integration'
    UNION ALL SELECT 'messages', 'idx_messages_whatsapp_message_id'
    UNION ALL SELECT 'messages', 'idx_messages_campaign'
) x
LEFT JOIN (SELECT DISTINCT TABLE_NAME, INDEX_NAME
           FROM information_schema.STATISTICS
           WHERE TABLE_SCHEMA = DATABASE()) s
       ON s.TABLE_NAME = x.tbl AND s.INDEX_NAME = x.idx;

SELECT 'orders' AS tbl, 'fk_orders_integration' AS fk,
       IF(COUNT(*) = 1, 'OK', 'MISSING') AS check_result
FROM information_schema.TABLE_CONSTRAINTS
WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'orders'
  AND CONSTRAINT_NAME = 'fk_orders_integration' AND CONSTRAINT_TYPE = 'FOREIGN KEY';

SELECT '--- 5. Existing data unchanged (compare with precheck section 5 and 9) ---' AS section;
SELECT 'contacts' AS t, COUNT(*) AS n FROM contacts
UNION ALL SELECT 'orders', COUNT(*) FROM orders
UNION ALL SELECT 'order_items', COUNT(*) FROM order_items
UNION ALL SELECT 'messages', COUNT(*) FROM messages;
SELECT status, payment_status, COUNT(*) AS n FROM orders GROUP BY status, payment_status;

SELECT '--- 6. Consent and source after backfill ---' AS section;
SELECT marketing_status, source, COUNT(*) AS contacts FROM contacts GROUP BY marketing_status, source;
SELECT source, COUNT(*) AS orders FROM orders GROUP BY source;

SELECT '--- END OF VERIFY ---' AS section;
