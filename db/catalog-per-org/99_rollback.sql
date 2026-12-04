-- =====================================================================
-- SiteGenius WhatsApp SaaS - Per-organization Meta Catalog
-- 99_rollback.sql
--
-- !!! DESTRUCTIVE - run ONLY with explicit approval !!!
-- Removes organization_catalog_settings (all saved catalog connections)
-- and the 3 products sync columns.
-- Refuses if any organization has already saved a catalog connection.
-- Preferred rollback is restoring the backup taken before migration.
--
-- Run:  sudo mysql sitegeniuswhatsapp < db/catalog-per-org/99_rollback.sql > ~/catalog_rollback_output.txt 2>&1
-- =====================================================================

DROP PROCEDURE IF EXISTS sg_catalog_rollback;

DELIMITER $$

CREATE PROCEDURE sg_catalog_rollback()
proc: BEGIN

    DECLARE v_configured INT DEFAULT 0;

    IF EXISTS (SELECT 1 FROM information_schema.TABLES
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'organization_catalog_settings') THEN
        SELECT COUNT(*) INTO v_configured
        FROM organization_catalog_settings
        WHERE catalog_id IS NOT NULL AND catalog_id <> '';
    END IF;

    IF v_configured > 0 THEN
        SELECT CONCAT('ROLLBACK REFUSED: ', v_configured,
                      ' organization(s) have saved a catalog. Restore from backup instead.') AS result;
        LEAVE proc;
    END IF;

    DROP TABLE IF EXISTS organization_catalog_settings;
    SELECT 'dropped organization_catalog_settings' AS result;

    IF EXISTS (SELECT 1 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'products'
                 AND INDEX_NAME = 'idx_products_org_sync_status') THEN
        ALTER TABLE products DROP INDEX idx_products_org_sync_status;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'products'
                 AND COLUMN_NAME = 'meta_sync_status') THEN
        ALTER TABLE products
            DROP COLUMN meta_sync_status,
            DROP COLUMN meta_sync_error,
            DROP COLUMN meta_synced_at;
    END IF;

    SELECT 'CATALOG ROLLBACK COMPLETE' AS result;
END$$

DELIMITER ;

CALL sg_catalog_rollback();
DROP PROCEDURE IF EXISTS sg_catalog_rollback;
