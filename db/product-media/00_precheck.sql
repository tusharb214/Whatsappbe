-- =====================================================================
-- Product media (multiple photos / videos per product) - PRECHECK
-- READ-ONLY. Changes nothing. Run it and send the full output.
-- =====================================================================

SELECT VERSION() AS mysql_version, DATABASE() AS current_db;

-- 1. The new table must NOT exist yet (expect: empty result)
SHOW TABLES LIKE 'product_media';

-- 2. Exact structure of the tables the new table will reference
SHOW CREATE TABLE products\G
SHOW CREATE TABLE organizations\G

-- 3. Engine and collation (the new table must match)
SELECT TABLE_NAME, ENGINE, TABLE_COLLATION
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME IN ('products', 'organizations');

-- 4. How many products, and how many already have a main image
SELECT COUNT(*) AS total_products,
       SUM(image_url IS NOT NULL AND image_url <> '') AS with_main_image
FROM products;

-- 5. Products per organization
SELECT organization_id, COUNT(*) AS products
FROM products
GROUP BY organization_id;

-- 6. Any existing foreign keys pointing at products (so nothing clashes)
SELECT TABLE_NAME, CONSTRAINT_NAME, COLUMN_NAME
FROM information_schema.KEY_COLUMN_USAGE
WHERE TABLE_SCHEMA = DATABASE()
  AND REFERENCED_TABLE_NAME = 'products';
