-- =====================================================================
-- Meta cost sync + price modes - MIGRATION
-- 1 new table + new NULLABLE / defaulted columns on the two rate card
-- tables. Nothing is deleted. Existing prices keep working unchanged
-- (price_mode defaults to FIXED = the price you typed). Safe to run twice.
-- =====================================================================

-- What Meta actually billed, per WhatsApp account, day, country, category.
-- Filled by the daily sync from Meta's pricing analytics.
CREATE TABLE IF NOT EXISTS `meta_cost_daily` (
  `id`               BIGINT         NOT NULL AUTO_INCREMENT,
  `organization_id`  BIGINT         NOT NULL,
  `waba_id`          VARCHAR(64)    COLLATE utf8mb4_unicode_ci NOT NULL,
  `day`              DATE           NOT NULL,                 -- UTC day as reported by Meta
  `country`          VARCHAR(8)     COLLATE utf8mb4_unicode_ci NOT NULL,  -- ISO code from Meta, e.g. IN
  `country_prefix`   VARCHAR(8)     COLLATE utf8mb4_unicode_ci NULL,      -- dialing code, e.g. 91
  `pricing_category` VARCHAR(40)    COLLATE utf8mb4_unicode_ci NOT NULL,
  `pricing_type`     VARCHAR(40)    COLLATE utf8mb4_unicode_ci NOT NULL,  -- REGULAR = billed
  `volume`           BIGINT         NOT NULL DEFAULT 0,
  `cost`             DECIMAL(14,4)  NOT NULL DEFAULT 0,
  `currency`         CHAR(3)        COLLATE utf8mb4_unicode_ci NULL,
  `synced_at`        DATETIME(6)    NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_meta_cost_day` (`waba_id`, `day`, `country`, `pricing_category`, `pricing_type`),
  KEY `idx_meta_cost_org_day` (`organization_id`, `day`),
  KEY `idx_meta_cost_prefix` (`country_prefix`, `pricing_category`, `day`),
  CONSTRAINT `fk_meta_cost_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

DROP PROCEDURE IF EXISTS sg_add_column;
DELIMITER //
CREATE PROCEDURE sg_add_column(IN p_table VARCHAR(64), IN p_column VARCHAR(64), IN p_definition TEXT)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = p_table AND COLUMN_NAME = p_column
    ) THEN
        SET @sql = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN `', p_column, '` ', p_definition);
        PREPARE stmt FROM @sql;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END //
DELIMITER ;

-- How "your price" is decided (chosen by the super admin per row):
--   FIXED          -> sell_price as typed
--   MARKUP_PERCENT -> meta_cost * (1 + markup_value / 100)
--   FIXED_MARGIN   -> meta_cost + markup_value
CALL sg_add_column('platform_rate_cards', 'price_mode',              "VARCHAR(20) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'FIXED'");
CALL sg_add_column('platform_rate_cards', 'markup_value',            "DECIMAL(12,4) NULL");
-- 1 = the daily sync updates meta_cost from Meta's actual billing
CALL sg_add_column('platform_rate_cards', 'meta_cost_auto',          "BIT(1) NOT NULL DEFAULT b'1'");
CALL sg_add_column('platform_rate_cards', 'meta_cost_synced_at',     "DATETIME(6) NULL");
CALL sg_add_column('platform_rate_cards', 'meta_cost_sample_volume', "BIGINT NULL");

CALL sg_add_column('organization_rate_overrides', 'price_mode',   "VARCHAR(20) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'FIXED'");
CALL sg_add_column('organization_rate_overrides', 'markup_value', "DECIMAL(12,4) NULL");

DROP PROCEDURE IF EXISTS sg_add_column;
