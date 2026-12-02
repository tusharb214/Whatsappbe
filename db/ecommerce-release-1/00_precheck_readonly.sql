-- =====================================================================
-- SiteGenius WhatsApp SaaS - E-commerce release 1
-- 00_precheck_readonly.sql
--
-- READ-ONLY. Changes nothing. Run before the migration and send the
-- output for review.
--
-- Run:  sudo mysql sitegeniuswhatsapp < 00_precheck_readonly.sql > ~/precheck_output.txt
-- =====================================================================

SELECT '--- 1. Server ---' AS section;
SELECT VERSION() AS mysql_version, DATABASE() AS current_db, @@sql_mode AS sql_mode;

SELECT '--- 2. Columns that the migration will add (expect 0 rows) ---' AS section;
SELECT TABLE_NAME, COLUMN_NAME
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND (
        (TABLE_NAME = 'contacts' AND COLUMN_NAME IN
            ('source','marketing_status','marketing_consent_source','marketing_opt_in_at',
             'marketing_opt_out_at','total_orders','total_spent','first_order_at',
             'last_order_at','updated_at'))
     OR (TABLE_NAME = 'orders' AND COLUMN_NAME IN
            ('source','integration_id','external_order_id','external_order_number',
             'external_status','customer_email'))
     OR (TABLE_NAME = 'messages' AND COLUMN_NAME IN ('category','campaign_id'))
  );

SELECT '--- 3. New tables (expect 0 rows) ---' AS section;
SELECT TABLE_NAME
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('ecommerce_integrations','ecommerce_webhook_events','whatsapp_templates',
                     'order_notification_templates','marketing_consent_events',
                     'campaigns','campaign_recipients');

SELECT '--- 4. Key column types used by new foreign keys (expect bigint) ---' AS section;
SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND COLUMN_NAME = 'id'
  AND TABLE_NAME IN ('organizations','users','contacts','orders','whatsapp_numbers','conversations');

SELECT '--- 5. Row counts ---' AS section;
SELECT 'contacts' AS t, COUNT(*) AS n FROM contacts
UNION ALL SELECT 'orders', COUNT(*) FROM orders
UNION ALL SELECT 'order_items', COUNT(*) FROM order_items
UNION ALL SELECT 'messages', COUNT(*) FROM messages
UNION ALL SELECT 'organizations', COUNT(*) FROM organizations
UNION ALL SELECT 'whatsapp_numbers', COUNT(*) FROM whatsapp_numbers;

SELECT '--- 6. Contact phone formats (shape only, no numbers) ---' AS section;
SELECT CASE
         WHEN phone_number REGEXP '^[0-9]+$' THEN 'digits_only'
         WHEN phone_number LIKE '+%'          THEN 'has_plus'
         ELSE 'other_chars'
       END AS format,
       CHAR_LENGTH(phone_number) AS len,
       COUNT(*) AS n
FROM contacts
GROUP BY format, len
ORDER BY n DESC;

SELECT '--- 7. Contacts that are the same person after normalization (expect 0 rows) ---' AS section;
SELECT organization_id,
       COUNT(*) AS duplicates,
       GROUP_CONCAT(id ORDER BY id) AS contact_ids
FROM contacts
GROUP BY organization_id, REGEXP_REPLACE(phone_number, '[^0-9]', '')
HAVING COUNT(*) > 1;

SELECT '--- 8. Contact status values ---' AS section;
SELECT status, COUNT(*) AS n FROM contacts GROUP BY status;

SELECT '--- 9. Order status / payment status values ---' AS section;
SELECT status, payment_status, COUNT(*) AS n FROM orders GROUP BY status, payment_status;

SELECT '--- 10. Orders whose contact is missing or in another organization (expect 0) ---' AS section;
SELECT COUNT(*) AS orphan_orders
FROM orders o
LEFT JOIN contacts c ON c.id = o.contact_id AND c.organization_id = o.organization_id
WHERE c.id IS NULL;

SELECT '--- 11. WhatsApp numbers per organization (no tokens) ---' AS section;
SELECT organization_id,
       waba_id IS NOT NULL AND waba_id <> '' AS has_waba,
       phone_number_id IS NOT NULL AND phone_number_id <> '' AS has_phone_number_id,
       access_token IS NOT NULL AND access_token <> '' AS has_token,
       status,
       COUNT(*) AS numbers
FROM whatsapp_numbers
GROUP BY organization_id, has_waba, has_phone_number_id, has_token, status;

SELECT '--- 12. Duplicate WhatsApp message ids (expect 0 rows) ---' AS section;
SELECT whatsapp_message_id, COUNT(*) AS n
FROM messages
WHERE whatsapp_message_id IS NOT NULL
GROUP BY whatsapp_message_id
HAVING COUNT(*) > 1
LIMIT 20;

SELECT '--- 13. order_items without a product (expect 0; column is NOT NULL today) ---' AS section;
SELECT COUNT(*) AS items_without_product FROM order_items WHERE product_id IS NULL;

SELECT '--- END OF PRECHECK ---' AS section;
