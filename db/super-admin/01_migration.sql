-- =====================================================================
-- Super admin control - MIGRATION
-- New tables only + one NULLABLE column on users. Nothing existing is
-- changed or deleted. All new tables start EMPTY (no features, no prices):
-- the super admin fills them in from the UI. Safe to run twice.
-- =====================================================================

-- Features the super admin defines (e.g. "WhatsApp Flows"), with the API and
-- page paths they control. Empty list = nothing is restricted.
CREATE TABLE IF NOT EXISTS `platform_features` (
  `id`              BIGINT        NOT NULL AUTO_INCREMENT,
  `code`            VARCHAR(50)   COLLATE utf8mb4_unicode_ci NOT NULL,
  `name`            VARCHAR(150)  COLLATE utf8mb4_unicode_ci NOT NULL,
  `description`     VARCHAR(500)  COLLATE utf8mb4_unicode_ci NULL,
  `api_patterns`    TEXT          COLLATE utf8mb4_unicode_ci NULL,   -- one per line, e.g. /api/flows/**
  `ui_paths`        TEXT          COLLATE utf8mb4_unicode_ci NULL,   -- one per line, e.g. /flows
  `default_enabled` BIT(1)        NOT NULL DEFAULT b'0',             -- new features: OFF until approved
  `active`          BIT(1)        NOT NULL DEFAULT b'1',
  `created_at`      DATETIME(6)   NOT NULL,
  `updated_at`      DATETIME(6)   NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_platform_feature_code` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Per organization on/off (overrides default_enabled)
CREATE TABLE IF NOT EXISTS `organization_features` (
  `id`              BIGINT        NOT NULL AUTO_INCREMENT,
  `organization_id` BIGINT        NOT NULL,
  `feature_id`      BIGINT        NOT NULL,
  `enabled`         BIT(1)        NOT NULL,
  `updated_by`      BIGINT        NULL,
  `updated_at`      DATETIME(6)   NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_org_feature` (`organization_id`, `feature_id`),
  KEY `idx_org_feature_feature` (`feature_id`),
  CONSTRAINT `fk_org_feature_org`     FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
  CONSTRAINT `fk_org_feature_feature` FOREIGN KEY (`feature_id`) REFERENCES `platform_features` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- What each organization pays you (free text plan name; no fixed plans)
CREATE TABLE IF NOT EXISTS `organization_subscriptions` (
  `id`              BIGINT        NOT NULL AUTO_INCREMENT,
  `organization_id` BIGINT        NOT NULL,
  `plan_name`       VARCHAR(100)  COLLATE utf8mb4_unicode_ci NULL,
  `amount`          DECIMAL(12,2) NULL,
  `currency`        VARCHAR(3)    COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'INR',
  `billing_cycle`   VARCHAR(20)   COLLATE utf8mb4_unicode_ci NULL,   -- MONTHLY | QUARTERLY | YEARLY | CUSTOM
  `start_date`      DATE          NULL,
  `next_due_date`   DATE          NULL,
  `notes`           VARCHAR(1000) COLLATE utf8mb4_unicode_ci NULL,
  `created_at`      DATETIME(6)   NOT NULL,
  `updated_at`      DATETIME(6)   NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_org_subscription_org` (`organization_id`),
  CONSTRAINT `fk_org_subscription_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Payments received from organizations (recorded by the super admin)
CREATE TABLE IF NOT EXISTS `organization_payments` (
  `id`              BIGINT        NOT NULL AUTO_INCREMENT,
  `organization_id` BIGINT        NOT NULL,
  `amount`          DECIMAL(12,2) NOT NULL,
  `currency`        VARCHAR(3)    COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'INR',
  `paid_on`         DATE          NOT NULL,
  `method`          VARCHAR(30)   COLLATE utf8mb4_unicode_ci NULL,   -- UPI | BANK | CASH | CARD | OTHER
  `reference`       VARCHAR(150)  COLLATE utf8mb4_unicode_ci NULL,
  `period_from`     DATE          NULL,
  `period_to`       DATE          NULL,
  `notes`           VARCHAR(1000) COLLATE utf8mb4_unicode_ci NULL,
  `recorded_by`     BIGINT        NULL,
  `created_at`      DATETIME(6)   NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_org_payment_org_paid` (`organization_id`, `paid_on`),
  CONSTRAINT `fk_org_payment_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- users.last_login_at (for "active users")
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
CALL sg_add_column('users', 'last_login_at', "DATETIME(6) NULL");
DROP PROCEDURE IF EXISTS sg_add_column;
