-- =====================================================================
-- SiteGenius WhatsApp SaaS - Per-organization Meta Catalog
-- 03_verify_readonly.sql
--
-- READ-ONLY. Every check prints OK or MISSING.
--
-- Run:  sudo mysql sitegeniuswhatsapp < db/catalog-per-org/03_verify_readonly.sql > ~/catalog_verify_output.txt 2>&1
-- =====================================================================

SELECT '--- 1. Table and constraints ---' AS section;
SELECT 'organization_catalog_settings' AS item,
       IF(COUNT(*) = 1, 'OK', 'MISSING') AS check_result
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'organization_catalog_settings';

SELECT x.name AS item, IF(c.CONSTRAINT_NAME IS NULL, 'MISSING', 'OK') AS check_result
FROM (SELECT 'uq_catalog_settings_org' name UNION ALL SELECT 'fk_catalog_settings_org') x
LEFT JOIN information_schema.TABLE_CONSTRAINTS c
       ON c.CONSTRAINT_SCHEMA = DATABASE()
      AND c.TABLE_NAME = 'organization_catalog_settings'
      AND c.CONSTRAINT_NAME = x.name;

SELECT '--- 2. New products columns ---' AS section;
SELECT x.col AS item, IF(c.COLUMN_NAME IS NULL, 'MISSING', 'OK') AS check_result,
       c.COLUMN_TYPE, c.IS_NULLABLE, c.COLUMN_DEFAULT
FROM (SELECT 'meta_sync_status' col UNION ALL SELECT 'meta_sync_error' UNION ALL SELECT 'meta_synced_at') x
LEFT JOIN information_schema.COLUMNS c
       ON c.TABLE_SCHEMA = DATABASE() AND c.TABLE_NAME = 'products' AND c.COLUMN_NAME = x.col;

SELECT 'idx_products_org_sync_status' AS item,
       IF(COUNT(*) > 0, 'OK', 'MISSING') AS check_result
FROM information_schema.STATISTICS
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'products' AND INDEX_NAME = 'idx_products_org_sync_status';

SELECT '--- 3. Products by sync status (existing data unchanged otherwise) ---' AS section;
SELECT organization_id, meta_sync_status, COUNT(*) AS products
FROM products GROUP BY organization_id, meta_sync_status;

SELECT '--- 4. Consistency: SYNCED must have a meta_product_id (expect 0) ---' AS section;
SELECT COUNT(*) AS inconsistent
FROM products
WHERE meta_sync_status = 'SYNCED' AND (meta_product_id IS NULL OR meta_product_id = '');

SELECT '--- END OF CATALOG VERIFY ---' AS section;
