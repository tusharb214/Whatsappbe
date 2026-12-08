-- Shopify integration - VERIFY (read-only)
SELECT COLUMN_NAME, IS_NULLABLE, COLUMN_TYPE
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME = 'ecommerce_integrations'
  AND COLUMN_NAME IN ('access_token_encrypted', 'webhooks_registered_at', 'last_error');
-- expect 3 rows, all IS_NULLABLE = YES
SELECT COUNT(*) AS integrations FROM ecommerce_integrations;
