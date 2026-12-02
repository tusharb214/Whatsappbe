-- =====================================================================
-- SiteGenius WhatsApp SaaS - E-commerce release 1
-- 99_rollback.sql
--
-- !!! DESTRUCTIVE - run ONLY with explicit approval !!!
-- Removes everything 01_migration.sql added: the 7 new tables (and any
-- integrations, templates, consent history and campaigns stored in them)
-- plus the new columns and indexes.
--
-- Safety guards (the script refuses and prints a message instead):
--   * orders.status ENUM is reverted only if no order has status SHIPPED
--   * order_items.product_id goes back to NOT NULL only if no row is NULL
--   * orders created by e-commerce integrations block the rollback entirely
--
-- Preferred rollback is restoring the backup taken before migration.
-- Use this script only if the migration must be undone soon after
-- it was applied and no e-commerce data needs to be kept.
--
-- Run:  sudo mysql sitegeniuswhatsapp < 99_rollback.sql > ~/rollback_output.txt
-- =====================================================================

DROP PROCEDURE IF EXISTS sg_rollback;

DELIMITER $$

CREATE PROCEDURE sg_rollback()
proc: BEGIN

    DECLARE v_ecom_orders INT DEFAULT 0;
    DECLARE v_shipped INT DEFAULT 0;
    DECLARE v_null_products INT DEFAULT 0;

    -- Guard 1: never delete real e-commerce orders implicitly
    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'orders' AND COLUMN_NAME = 'integration_id') THEN
        SELECT COUNT(*) INTO v_ecom_orders FROM orders WHERE integration_id IS NOT NULL;
    END IF;

    IF v_ecom_orders > 0 THEN
        SELECT CONCAT('ROLLBACK REFUSED: ', v_ecom_orders,
                      ' e-commerce orders exist. Restore from backup instead.') AS result;
        LEAVE proc;
    END IF;

    -- 1. Drop new tables (children first)
    DROP TABLE IF EXISTS campaign_recipients;
    DROP TABLE IF EXISTS campaigns;
    DROP TABLE IF EXISTS marketing_consent_events;
    DROP TABLE IF EXISTS order_notification_templates;
    DROP TABLE IF EXISTS whatsapp_templates;

    -- orders -> ecommerce_integrations foreign key must go before the parent table
    IF EXISTS (SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
               WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'orders'
                 AND CONSTRAINT_NAME = 'fk_orders_integration') THEN
        ALTER TABLE orders DROP FOREIGN KEY fk_orders_integration;
    END IF;

    DROP TABLE IF EXISTS ecommerce_webhook_events;
    DROP TABLE IF EXISTS ecommerce_integrations;
    SELECT 'dropped new tables' AS result;

    -- 2. orders: indexes and columns
    IF EXISTS (SELECT 1 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'orders' AND INDEX_NAME = 'idx_orders_integration') THEN
        ALTER TABLE orders DROP INDEX idx_orders_integration;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'orders' AND INDEX_NAME = 'uk_orders_org_integration_external') THEN
        ALTER TABLE orders DROP INDEX uk_orders_org_integration_external;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'orders' AND INDEX_NAME = 'idx_orders_org_contact') THEN
        ALTER TABLE orders DROP INDEX idx_orders_org_contact;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'orders' AND COLUMN_NAME = 'source') THEN
        ALTER TABLE orders
            DROP COLUMN source,
            DROP COLUMN integration_id,
            DROP COLUMN external_order_id,
            DROP COLUMN external_order_number,
            DROP COLUMN external_status,
            DROP COLUMN customer_email;
    END IF;

    SELECT COUNT(*) INTO v_shipped FROM orders WHERE status = 'SHIPPED';
    IF v_shipped = 0 THEN
        ALTER TABLE orders MODIFY COLUMN status
            ENUM('CANCELLED','CONFIRMED','DELIVERED','NEW','OUT_FOR_DELIVERY','PROCESSING','READY')
            COLLATE utf8mb4_unicode_ci NOT NULL;
        SELECT 'orders.status ENUM reverted' AS result;
    ELSE
        SELECT CONCAT('KEPT SHIPPED in orders.status: ', v_shipped, ' orders use it') AS result;
    END IF;

    -- 3. order_items.product_id back to NOT NULL only if safe
    SELECT COUNT(*) INTO v_null_products FROM order_items WHERE product_id IS NULL;
    IF v_null_products = 0 THEN
        ALTER TABLE order_items MODIFY COLUMN product_id BIGINT NOT NULL;
        SELECT 'order_items.product_id reverted to NOT NULL' AS result;
    ELSE
        SELECT CONCAT('KEPT order_items.product_id NULLABLE: ', v_null_products, ' rows are NULL') AS result;
    END IF;

    -- 4. messages
    IF EXISTS (SELECT 1 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' AND INDEX_NAME = 'idx_messages_campaign') THEN
        ALTER TABLE messages DROP INDEX idx_messages_campaign;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' AND INDEX_NAME = 'idx_messages_whatsapp_message_id') THEN
        ALTER TABLE messages DROP INDEX idx_messages_whatsapp_message_id;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' AND COLUMN_NAME = 'category') THEN
        ALTER TABLE messages DROP COLUMN category, DROP COLUMN campaign_id;
    END IF;

    -- 5. contacts
    IF EXISTS (SELECT 1 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'contacts' AND INDEX_NAME = 'idx_contacts_org_marketing') THEN
        ALTER TABLE contacts DROP INDEX idx_contacts_org_marketing;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'contacts' AND INDEX_NAME = 'idx_contacts_org_last_order') THEN
        ALTER TABLE contacts DROP INDEX idx_contacts_org_last_order;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'contacts' AND COLUMN_NAME = 'marketing_status') THEN
        ALTER TABLE contacts
            DROP COLUMN source,
            DROP COLUMN marketing_status,
            DROP COLUMN marketing_consent_source,
            DROP COLUMN marketing_opt_in_at,
            DROP COLUMN marketing_opt_out_at,
            DROP COLUMN total_orders,
            DROP COLUMN total_spent,
            DROP COLUMN first_order_at,
            DROP COLUMN last_order_at,
            DROP COLUMN updated_at;
    END IF;

    SELECT 'ROLLBACK COMPLETE' AS result;
END$$

DELIMITER ;

CALL sg_rollback();
DROP PROCEDURE IF EXISTS sg_rollback;
