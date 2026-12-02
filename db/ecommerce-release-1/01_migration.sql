-- =====================================================================
-- SiteGenius WhatsApp SaaS - E-commerce release 1
-- 01_migration.sql
--
-- ADDITIVE ONLY:
--   * adds columns, indexes, foreign keys and 7 new tables
--   * relaxes order_items.product_id from NOT NULL to NULL
--   * appends 'SHIPPED' to the orders.status ENUM
-- Nothing is dropped, renamed or deleted. No existing row is changed,
-- except that new columns receive their DEFAULT values.
--
-- SAFE TO RE-RUN: every step checks whether it was already applied.
-- The currently running application keeps working after this script,
-- because every new NOT NULL column has a DEFAULT.
--
-- Run (only after approval and a fresh backup):
--   sudo mysql sitegeniuswhatsapp < 01_migration.sql > ~/migration_output.txt
-- =====================================================================

SET NAMES utf8mb4 COLLATE utf8mb4_unicode_ci;

-- ---------------------------------------------------------------------
-- Temporary helper procedures (dropped at the end of this script)
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS sg_add_column;
DROP PROCEDURE IF EXISTS sg_add_index;
DROP PROCEDURE IF EXISTS sg_add_fk;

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

CREATE PROCEDURE sg_add_fk(IN p_table VARCHAR(64), IN p_fk VARCHAR(64), IN p_definition TEXT)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
        WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = p_table
          AND CONSTRAINT_NAME = p_fk AND CONSTRAINT_TYPE = 'FOREIGN KEY'
    ) THEN
        SET @sg_sql = CONCAT('ALTER TABLE `', p_table, '` ADD CONSTRAINT `', p_fk, '` ', p_definition);
        PREPARE sg_stmt FROM @sg_sql;
        EXECUTE sg_stmt;
        DEALLOCATE PREPARE sg_stmt;
        SELECT CONCAT('added foreign key ', p_table, '.', p_fk) AS result;
    ELSE
        SELECT CONCAT('skip (exists) foreign key ', p_table, '.', p_fk) AS result;
    END IF;
END$$

DELIMITER ;

-- =====================================================================
-- PART A - existing tables
-- =====================================================================

-- ---------- A1. contacts: customer profile, consent, order totals ----------
CALL sg_add_column('contacts', 'source',                   "VARCHAR(30) NULL");
CALL sg_add_column('contacts', 'marketing_status',         "VARCHAR(20) NOT NULL DEFAULT 'UNKNOWN'");
CALL sg_add_column('contacts', 'marketing_consent_source', "VARCHAR(30) NULL");
CALL sg_add_column('contacts', 'marketing_opt_in_at',      "DATETIME(6) NULL");
CALL sg_add_column('contacts', 'marketing_opt_out_at',     "DATETIME(6) NULL");
CALL sg_add_column('contacts', 'total_orders',             "INT NOT NULL DEFAULT 0");
CALL sg_add_column('contacts', 'total_spent',              "DECIMAL(14,2) NOT NULL DEFAULT 0.00");
CALL sg_add_column('contacts', 'first_order_at',           "DATETIME(6) NULL");
CALL sg_add_column('contacts', 'last_order_at',            "DATETIME(6) NULL");
CALL sg_add_column('contacts', 'updated_at',               "DATETIME(6) NULL");

CALL sg_add_index('contacts', 'idx_contacts_org_marketing',
    "INDEX `idx_contacts_org_marketing` (`organization_id`, `marketing_status`)");
CALL sg_add_index('contacts', 'idx_contacts_org_last_order',
    "INDEX `idx_contacts_org_last_order` (`organization_id`, `last_order_at`)");

-- ---------- A2. orders: e-commerce source fields ----------
CALL sg_add_column('orders', 'source',                "VARCHAR(30) NOT NULL DEFAULT 'WHATSAPP'");
CALL sg_add_column('orders', 'integration_id',        "BIGINT NULL");
CALL sg_add_column('orders', 'external_order_id',     "VARCHAR(100) NULL");
CALL sg_add_column('orders', 'external_order_number', "VARCHAR(100) NULL");
CALL sg_add_column('orders', 'external_status',       "VARCHAR(60) NULL");
CALL sg_add_column('orders', 'customer_email',        "VARCHAR(255) NULL");

-- Prevents the same store order being saved twice (duplicate webhooks).
-- Existing orders have NULL integration_id/external_order_id, and MySQL
-- allows repeated NULLs in a unique key, so they are unaffected.
CALL sg_add_index('orders', 'uk_orders_org_integration_external',
    "UNIQUE INDEX `uk_orders_org_integration_external` (`organization_id`, `integration_id`, `external_order_id`)");
CALL sg_add_index('orders', 'idx_orders_org_contact',
    "INDEX `idx_orders_org_contact` (`organization_id`, `contact_id`)");

-- 'SHIPPED' is APPENDED at the end of the ENUM: existing values keep their
-- positions, so no stored row changes. Re-running is harmless.
ALTER TABLE `orders`
    MODIFY COLUMN `status`
    ENUM('CANCELLED','CONFIRMED','DELIVERED','NEW','OUT_FOR_DELIVERY','PROCESSING','READY','SHIPPED')
    COLLATE utf8mb4_unicode_ci NOT NULL;

-- ---------- A3. order_items: allow store items that are not local products ----------
-- Relaxes NOT NULL -> NULL only. Existing rows keep their product_id.
-- The existing manual order API (OrderService) still requires a product id.
ALTER TABLE `order_items` MODIFY COLUMN `product_id` BIGINT NULL;

-- ---------- A4. messages: category + campaign link, wamid lookup index ----------
CALL sg_add_column('messages', 'category',    "VARCHAR(20) NULL");
CALL sg_add_column('messages', 'campaign_id', "BIGINT NULL");

-- Delivery-status webhooks look up messages by whatsapp_message_id; today
-- this column has no index (full table scan on every status update).
CALL sg_add_index('messages', 'idx_messages_whatsapp_message_id',
    "INDEX `idx_messages_whatsapp_message_id` (`whatsapp_message_id`)");
CALL sg_add_index('messages', 'idx_messages_campaign',
    "INDEX `idx_messages_campaign` (`campaign_id`)");

-- =====================================================================
-- PART B - new tables
-- =====================================================================

-- ---------- B1. e-commerce store connections ----------
CREATE TABLE IF NOT EXISTS `ecommerce_integrations` (
    `id`                        BIGINT        NOT NULL AUTO_INCREMENT,
    `organization_id`           BIGINT        NOT NULL,
    `platform`                  VARCHAR(30)   NOT NULL,             -- SHOPIFY | WOOCOMMERCE | CUSTOM
    `name`                      VARCHAR(150)  NOT NULL,
    `store_url`                 VARCHAR(500)  NULL,
    `integration_key`           VARCHAR(64)   NOT NULL,             -- public id used in the webhook URL
    `webhook_secret_encrypted`  VARCHAR(1000) NULL,                 -- AES-GCM via SecretCrypto
    `default_country_code`      VARCHAR(5)    NOT NULL,             -- digits, e.g. 91
    `consent_field_key`         VARCHAR(100)  NOT NULL DEFAULT 'whatsapp_marketing_opt_in',
    `consent_capture_config`    TEXT          NULL,                 -- JSON: registration/login/checkout/account, shopify source
    `consent_text`              VARCHAR(1000) NULL,
    `send_order_notifications`  BIT(1)        NOT NULL DEFAULT b'1',
    `status`                    VARCHAR(20)   NOT NULL DEFAULT 'ACTIVE',  -- ACTIVE | DISABLED
    `last_webhook_at`           DATETIME(6)   NULL,
    `created_by`                BIGINT        NULL,
    `created_at`                DATETIME(6)   NOT NULL,
    `updated_at`                DATETIME(6)   NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_ecom_integration_key` (`integration_key`),
    KEY `idx_ecom_integration_org` (`organization_id`),
    KEY `idx_ecom_integration_created_by` (`created_by`),
    CONSTRAINT `fk_ecom_integration_org`        FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
    CONSTRAINT `fk_ecom_integration_created_by` FOREIGN KEY (`created_by`)      REFERENCES `users` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- B2. received store webhooks (idempotency + troubleshooting) ----------
CREATE TABLE IF NOT EXISTS `ecommerce_webhook_events` (
    `id`                BIGINT        NOT NULL AUTO_INCREMENT,
    `organization_id`   BIGINT        NOT NULL,
    `integration_id`    BIGINT        NOT NULL,
    `external_event_id` VARCHAR(191)  NOT NULL,                     -- Shopify webhook id / Woo delivery id / custom event id
    `event_type`        VARCHAR(30)   NOT NULL,                     -- ORDER | CUSTOMER | CONSENT
    `topic`             VARCHAR(100)  NULL,
    `payload_hash`      CHAR(64)      NULL,                         -- SHA-256 of raw body
    `payload`           LONGTEXT      NULL,                         -- kept ONLY when processing failed (for retry)
    `status`            VARCHAR(20)   NOT NULL,                     -- RECEIVED | PROCESSED | FAILED | IGNORED
    `error_message`     VARCHAR(1000) NULL,
    `received_at`       DATETIME(6)   NOT NULL,
    `processed_at`      DATETIME(6)   NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_ecom_event_integration_external` (`integration_id`, `external_event_id`),
    KEY `idx_ecom_event_org_received` (`organization_id`, `received_at`),
    KEY `idx_ecom_event_status` (`status`),
    CONSTRAINT `fk_ecom_event_org`         FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
    CONSTRAINT `fk_ecom_event_integration` FOREIGN KEY (`integration_id`)  REFERENCES `ecommerce_integrations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- B3. Meta message templates (synced, read-only copy) ----------
CREATE TABLE IF NOT EXISTS `whatsapp_templates` (
    `id`                     BIGINT        NOT NULL AUTO_INCREMENT,
    `organization_id`        BIGINT        NOT NULL,
    `whatsapp_number_id`     BIGINT        NULL,
    `waba_id`                VARCHAR(100)  NOT NULL,
    `meta_template_id`       VARCHAR(100)  NULL,
    `name`                   VARCHAR(512)  NOT NULL,
    `language`               VARCHAR(20)   NOT NULL,
    `category`               VARCHAR(30)   NOT NULL,                -- MARKETING | UTILITY | AUTHENTICATION
    `status`                 VARCHAR(30)   NOT NULL,                -- APPROVED | PENDING | REJECTED | PAUSED | DISABLED ...
    `rejected_reason`        VARCHAR(255)  NULL,
    `quality_rating`         VARCHAR(30)   NULL,
    `header_format`          VARCHAR(20)   NULL,                    -- TEXT | IMAGE | VIDEO | DOCUMENT
    `body_param_count`       INT           NOT NULL DEFAULT 0,
    `has_marketing_opt_out`  BIT(1)        NOT NULL DEFAULT b'0',
    `components`             LONGTEXT      NOT NULL,                -- raw JSON from Meta
    `last_synced_at`         DATETIME(6)   NOT NULL,
    `created_at`             DATETIME(6)   NOT NULL,
    `updated_at`             DATETIME(6)   NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_wa_template_org_waba_name_lang` (`organization_id`, `waba_id`, `name`, `language`),
    KEY `idx_wa_template_org_status` (`organization_id`, `status`, `category`),
    KEY `idx_wa_template_number` (`whatsapp_number_id`),
    CONSTRAINT `fk_wa_template_org`    FOREIGN KEY (`organization_id`)    REFERENCES `organizations` (`id`),
    CONSTRAINT `fk_wa_template_number` FOREIGN KEY (`whatsapp_number_id`) REFERENCES `whatsapp_numbers` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- B4. which template is sent for which order event ----------
CREATE TABLE IF NOT EXISTS `order_notification_templates` (
    `id`                 BIGINT       NOT NULL AUTO_INCREMENT,
    `organization_id`    BIGINT       NOT NULL,
    `event`              VARCHAR(40)  NOT NULL,                     -- ORDER_CONFIRMED | PAYMENT_CONFIRMED | PROCESSING | SHIPPED |
                                                                    -- OUT_FOR_DELIVERY | DELIVERED | CANCELLED | REFUNDED | OPT_IN_CONFIRMATION
    `template_id`        BIGINT       NOT NULL,
    `parameter_mapping`  TEXT         NOT NULL,                     -- JSON: ordered list of order fields
    `enabled`            BIT(1)       NOT NULL DEFAULT b'1',
    `created_at`         DATETIME(6)  NOT NULL,
    `updated_at`         DATETIME(6)  NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_order_notif_org_event` (`organization_id`, `event`),
    KEY `idx_order_notif_template` (`template_id`),
    CONSTRAINT `fk_order_notif_org`      FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
    CONSTRAINT `fk_order_notif_template` FOREIGN KEY (`template_id`)     REFERENCES `whatsapp_templates` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- B5. consent audit history (never updated, only inserted) ----------
CREATE TABLE IF NOT EXISTS `marketing_consent_events` (
    `id`                 BIGINT        NOT NULL AUTO_INCREMENT,
    `organization_id`    BIGINT        NOT NULL,
    `contact_id`         BIGINT        NOT NULL,
    `previous_status`    VARCHAR(20)   NOT NULL,                    -- UNKNOWN | OPTED_IN | OPTED_OUT
    `requested_status`   VARCHAR(20)   NOT NULL,
    `resulting_status`   VARCHAR(20)   NOT NULL,
    `source`             VARCHAR(30)   NOT NULL,                    -- ConsentSource enum
    `result`             VARCHAR(20)   NOT NULL,                    -- APPLIED | NO_CHANGE | IGNORED_STALE | DUPLICATE
    `integration_id`     BIGINT        NULL,
    `external_event_id`  VARCHAR(191)  NULL,                        -- store event id or WhatsApp message id
    `consent_text`       VARCHAR(1000) NULL,
    `ip_address`         VARCHAR(45)   NULL,
    `user_agent`         VARCHAR(500)  NULL,
    `occurred_at`        DATETIME(6)   NOT NULL,                    -- when the customer acted
    `received_at`        DATETIME(6)   NOT NULL,                    -- when we recorded it
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_consent_event_org_source_external` (`organization_id`, `source`, `external_event_id`),
    KEY `idx_consent_event_contact` (`contact_id`, `received_at`),
    KEY `idx_consent_event_org_received` (`organization_id`, `received_at`),
    KEY `idx_consent_event_integration` (`integration_id`),
    CONSTRAINT `fk_consent_event_org`         FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
    CONSTRAINT `fk_consent_event_contact`     FOREIGN KEY (`contact_id`)      REFERENCES `contacts` (`id`),
    CONSTRAINT `fk_consent_event_integration` FOREIGN KEY (`integration_id`)  REFERENCES `ecommerce_integrations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- B6. campaigns ----------
CREATE TABLE IF NOT EXISTS `campaigns` (
    `id`                BIGINT        NOT NULL AUTO_INCREMENT,
    `organization_id`   BIGINT        NOT NULL,
    `name`              VARCHAR(150)  NOT NULL,
    `description`       VARCHAR(500)  NULL,
    `template_id`       BIGINT        NOT NULL,
    `parameter_values`  TEXT          NULL,                         -- JSON
    `header_media_url`  VARCHAR(1000) NULL,
    `audience_type`     VARCHAR(40)   NOT NULL,                     -- ALL_ELIGIBLE | PURCHASED_LAST_30_DAYS | ... | MANUAL
    `audience_filter`   TEXT          NULL,                         -- JSON
    `status`            VARCHAR(20)   NOT NULL,                     -- DRAFT | SCHEDULED | RUNNING | PAUSED | COMPLETED | CANCELLED
    `scheduled_at`      DATETIME(6)   NULL,                         -- stored in UTC
    `started_at`        DATETIME(6)   NULL,
    `completed_at`      DATETIME(6)   NULL,
    `paused_reason`     VARCHAR(500)  NULL,
    `total_targeted`    INT           NOT NULL DEFAULT 0,
    `created_by`        BIGINT        NULL,
    `created_at`        DATETIME(6)   NOT NULL,
    `updated_at`        DATETIME(6)   NULL,
    PRIMARY KEY (`id`),
    KEY `idx_campaign_org_status` (`organization_id`, `status`),
    KEY `idx_campaign_status_scheduled` (`status`, `scheduled_at`),
    KEY `idx_campaign_template` (`template_id`),
    KEY `idx_campaign_created_by` (`created_by`),
    CONSTRAINT `fk_campaign_org`        FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
    CONSTRAINT `fk_campaign_template`   FOREIGN KEY (`template_id`)     REFERENCES `whatsapp_templates` (`id`),
    CONSTRAINT `fk_campaign_created_by` FOREIGN KEY (`created_by`)      REFERENCES `users` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- B7. campaign recipients = send queue + detailed log ----------
CREATE TABLE IF NOT EXISTS `campaign_recipients` (
    `id`                   BIGINT        NOT NULL AUTO_INCREMENT,
    `campaign_id`          BIGINT        NOT NULL,
    `organization_id`      BIGINT        NOT NULL,
    `contact_id`           BIGINT        NOT NULL,
    `phone_number`         VARCHAR(32)   NOT NULL,
    `status`               VARCHAR(30)   NOT NULL,                  -- QUEUED | SENDING | SENT | DELIVERED | READ | FAILED | SKIPPED_OPTED_OUT | CANCELLED
    `whatsapp_message_id`  VARCHAR(255)  NULL,
    `message_id`           BIGINT        NULL,                      -- messages.id of the stored outgoing message
    `attempts`             INT           NOT NULL DEFAULT 0,
    `next_attempt_at`      DATETIME(6)   NULL,
    `error_code`           VARCHAR(30)   NULL,
    `error_message`        VARCHAR(1000) NULL,
    `queued_at`            DATETIME(6)   NOT NULL,
    `sent_at`              DATETIME(6)   NULL,
    `delivered_at`         DATETIME(6)   NULL,
    `read_at`              DATETIME(6)   NULL,
    `failed_at`            DATETIME(6)   NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_campaign_recipient_contact` (`campaign_id`, `contact_id`),
    KEY `idx_campaign_recipient_queue` (`status`, `next_attempt_at`),
    KEY `idx_campaign_recipient_campaign_status` (`campaign_id`, `status`),
    KEY `idx_campaign_recipient_wamid` (`whatsapp_message_id`),
    KEY `idx_campaign_recipient_org` (`organization_id`),
    KEY `idx_campaign_recipient_contact` (`contact_id`),
    CONSTRAINT `fk_campaign_recipient_campaign` FOREIGN KEY (`campaign_id`)     REFERENCES `campaigns` (`id`),
    CONSTRAINT `fk_campaign_recipient_org`      FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
    CONSTRAINT `fk_campaign_recipient_contact`  FOREIGN KEY (`contact_id`)      REFERENCES `contacts` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- =====================================================================
-- PART C - foreign key from orders to integrations (table now exists)
-- =====================================================================
CALL sg_add_index('orders', 'idx_orders_integration',
    "INDEX `idx_orders_integration` (`integration_id`)");
CALL sg_add_fk('orders', 'fk_orders_integration',
    "FOREIGN KEY (`integration_id`) REFERENCES `ecommerce_integrations` (`id`)");

-- ---------------------------------------------------------------------
-- Cleanup helper procedures
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS sg_add_column;
DROP PROCEDURE IF EXISTS sg_add_index;
DROP PROCEDURE IF EXISTS sg_add_fk;

SELECT 'MIGRATION 01 COMPLETE' AS result;
