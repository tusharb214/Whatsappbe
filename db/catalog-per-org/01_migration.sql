-- =====================================================================
-- SiteGenius WhatsApp SaaS - Per-organization Meta Catalog
-- 01_migration.sql
--
-- ADDITIVE ONLY:
--   * new table organization_catalog_settings (one row per organization)
--   * 3 new columns on products for Meta sync status
--   * products already linked to Meta are marked SYNCED
-- Nothing is dropped, renamed or deleted.
--
-- SAFE TO RE-RUN. The currently running application keeps working,
-- because the new NOT NULL column has a DEFAULT.
--
-- Run (only after approval and a fresh backup):
--   sudo mysql sitegeniuswhatsapp < db/catalog-per-org/01_migration.sql > ~/catalog_migration_output.txt 2>&1
-- =====================================================================

SET NAMES utf8mb4 COLLATE utf8mb4_unicode_ci;

DROP PROCEDURE IF EXISTS sg_add_column;
DROP PROCEDURE IF EXISTS sg_add_index;

DELIMITER $$

CREATE PROCEDURE sg_add_column(IN p_table VARCHAR(64), IN p_column VARCHAR(64), IN p_definition TEXT)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = p_table AND COLUMN_NAME = p_column
    ) THEN
        SET @sg_sql = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN `', p_column, '` ', p_definition);
        PREPARE sg_stmt FROM @sg_sql;
        EXECUTE sg_stmt;
        DEALLOCATE PREPARE sg_stmt;
        SELECT CONCAT('added column ', p_table, '.', p_column) AS result;
    ELSE
        SELECT CONCAT('skip (exists) column ', p_table, '.', p_column) AS result;
    END IF;
END$$

CREATE PROCEDURE sg_add_index(IN p_table VARCHAR(64), IN p_index VARCHAR(64), IN p_definition TEXT)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = p_table AND INDEX_NAME = p_index
    ) THEN
        SET @sg_sql = CONCAT('ALTER TABLE `', p_table, '` ADD ', p_definition);
        PREPARE sg_stmt FROM @sg_sql;
        EXECUTE sg_stmt;
        DEALLOCATE PREPARE sg_stmt;
        SELECT CONCAT('added index ', p_table, '.', p_index) AS result;
    ELSE
        SELECT CONCAT('skip (exists) index ', p_table, '.', p_index) AS result;
    END IF;
END$$

DELIMITER ;

-- ---------------------------------------------------------------------
-- 1. Per-organization catalog connection
--    Same pattern as organization_payment_settings: one row per
--    organization, secrets stored encrypted (SecretCrypto) in *_enc.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `organization_catalog_settings` (
    `id`                BIGINT        NOT NULL AUTO_INCREMENT,
    `organization_id`   BIGINT        NOT NULL,
    `catalog_id`        VARCHAR(64)   NULL,                   -- Meta catalog id of THIS organization
    `catalog_name`      VARCHAR(255)  NULL,                   -- name returned by Meta on test
    `access_token_enc`  TEXT          NULL,                   -- optional catalog token, encrypted;
                                                              -- NULL = use this organization's WhatsApp number token
    `status`            VARCHAR(20)   NOT NULL DEFAULT 'NOT_CONFIGURED',  -- NOT_CONFIGURED | CONNECTED | ERROR
    `last_verified_at`  DATETIME(6)   NULL,
    `last_error`        VARCHAR(1000) NULL,
    `created_at`        DATETIME(6)   NOT NULL,
    `updated_at`        DATETIME(6)   NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uq_catalog_settings_org` (`organization_id`),
    CONSTRAINT `fk_catalog_settings_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

SELECT 'table organization_catalog_settings ready' AS result;

-- ---------------------------------------------------------------------
-- 2. products: Meta sync status (product is saved even if Meta fails)
--    NOT_SYNCED | SYNCED | FAILED | NOT_CONFIGURED
-- ---------------------------------------------------------------------
CALL sg_add_column('products', 'meta_sync_status', "VARCHAR(20) NOT NULL DEFAULT 'NOT_SYNCED'");
CALL sg_add_column('products', 'meta_sync_error',  "VARCHAR(1000) NULL");
CALL sg_add_column('products', 'meta_synced_at',   "DATETIME(6) NULL");

CALL sg_add_index('products', 'idx_products_org_sync_status',
    "INDEX `idx_products_org_sync_status` (`organization_id`, `meta_sync_status`)");

-- ---------------------------------------------------------------------
-- 3. Products that already have a Meta product id are SYNCED
--    (precheck on production: 0 such products)
-- ---------------------------------------------------------------------
UPDATE products
SET meta_sync_status = 'SYNCED'
WHERE meta_product_id IS NOT NULL
  AND meta_product_id <> ''
  AND meta_sync_status <> 'SYNCED';

SELECT CONCAT('products marked SYNCED: ', ROW_COUNT()) AS result;

DROP PROCEDURE IF EXISTS sg_add_column;
DROP PROCEDURE IF EXISTS sg_add_index;

SELECT 'CATALOG MIGRATION 01 COMPLETE' AS result;
