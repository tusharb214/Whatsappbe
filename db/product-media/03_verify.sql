-- =====================================================================
-- Product media - VERIFY (read-only)
-- =====================================================================

-- 1. Table exists with the expected columns, keys and constraints
SHOW CREATE TABLE product_media\G

-- 2. Starts empty (expect 0)
SELECT COUNT(*) AS product_media_rows FROM product_media;

-- 3. Foreign keys (expect 2: product_id -> products, organization_id -> organizations)
SELECT CONSTRAINT_NAME, COLUMN_NAME, REFERENCED_TABLE_NAME, REFERENCED_COLUMN_NAME
FROM information_schema.KEY_COLUMN_USAGE
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME = 'product_media'
  AND REFERENCED_TABLE_NAME IS NOT NULL;

-- 4. Existing products untouched (expect the same numbers as the precheck: 37 / 37)
SELECT COUNT(*) AS total_products,
       SUM(image_url IS NOT NULL AND image_url <> '') AS with_main_image
FROM products;
