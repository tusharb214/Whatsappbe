-- =====================================================================
-- Shopify integration (Phase 3a) - MIGRATION
-- Adds 3 NULLABLE columns to ecommerce_integrations (table is empty).
-- Does not change or delete any existing column or row.
-- Safe to run twice.
-- =====================================================================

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

-- Store Admin API access token (AES-GCM via SecretCrypto, never returned to the browser)
CALL sg_add_column('ecommerce_integrations', 'access_token_encrypted', "VARCHAR(1000) NULL AFTER `webhook_secret_encrypted`");
-- When our webhooks were last registered in the store
CALL sg_add_column('ecommerce_integrations', 'webhooks_registered_at', "DATETIME(6) NULL AFTER `last_webhook_at`");
-- Last connection / webhook-registration error shown in the UI
CALL sg_add_column('ecommerce_integrations', 'last_error', "VARCHAR(1000) NULL AFTER `webhooks_registered_at`");

DROP PROCEDURE IF EXISTS sg_add_column;
