-- =====================================================================
-- SiteGenius WhatsApp SaaS - Embedded Signup onboarding steps
-- 01_migration.sql
--
-- ADDITIVE ONLY: 5 NULL-able columns on whatsapp_numbers.
-- Nothing is dropped, renamed or changed. Existing rows get NULL.
-- The currently running application keeps working unchanged.
-- SAFE TO RE-RUN.
--
-- Run (only after approval and a fresh backup):
--   sudo mysql sitegeniuswhatsapp < db/signup-onboarding/01_migration.sql > ~/onboarding_migration_output.txt 2>&1
-- =====================================================================

SET NAMES utf8mb4 COLLATE utf8mb4_unicode_ci;

DROP PROCEDURE IF EXISTS sg_add_column;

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

DELIMITER ;

-- 6-digit Cloud API registration PIN of THIS number (= its two-step
-- verification PIN), encrypted with SecretCrypto. Needed again if the
-- number is ever re-registered. Never returned to the browser.
CALL sg_add_column('whatsapp_numbers', 'registration_pin_enc',  "TEXT NULL");

-- When the app was subscribed to this number's WABA webhooks.
CALL sg_add_column('whatsapp_numbers', 'webhook_subscribed_at', "DATETIME(6) NULL");

-- When this number was registered for the Cloud API (or found already registered).
CALL sg_add_column('whatsapp_numbers', 'phone_registered_at',   "DATETIME(6) NULL");

-- Last onboarding check and the reason of any failed step (shown to the admin, with Retry).
CALL sg_add_column('whatsapp_numbers', 'onboarding_checked_at', "DATETIME(6) NULL");
CALL sg_add_column('whatsapp_numbers', 'onboarding_error',      "VARCHAR(1000) NULL");

DROP PROCEDURE IF EXISTS sg_add_column;

SELECT 'ONBOARDING MIGRATION 01 COMPLETE' AS result;
