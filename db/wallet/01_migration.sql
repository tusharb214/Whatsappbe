-- =====================================================================
-- Wallet + rate card - MIGRATION
-- New tables only. Nothing existing is changed or deleted.
-- All tables start EMPTY: the super admin enters every price.
-- Safe to run twice (CREATE TABLE IF NOT EXISTS).
-- =====================================================================

-- Price list per country prefix and Meta pricing category.
-- country_prefix: dialing prefix of the recipient, e.g. 91 (India), 971 (UAE),
-- or * for "any other country". Longest matching prefix wins.
-- category: Meta's pricing category, e.g. MARKETING, UTILITY, AUTHENTICATION.
CREATE TABLE IF NOT EXISTS `platform_rate_cards` (
  `id`              BIGINT         NOT NULL AUTO_INCREMENT,
  `country_prefix`  VARCHAR(8)     COLLATE utf8mb4_unicode_ci NOT NULL,
  `category`        VARCHAR(40)    COLLATE utf8mb4_unicode_ci NOT NULL,
  `meta_cost`       DECIMAL(12,4)  NOT NULL DEFAULT 0,   -- what Meta charges you per message
  `sell_price`      DECIMAL(12,4)  NOT NULL DEFAULT 0,   -- what you charge the organization
  `currency`        CHAR(3)        COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'INR',
  `active`          BIT(1)         NOT NULL DEFAULT b'1',
  `notes`           VARCHAR(255)   COLLATE utf8mb4_unicode_ci NULL,
  `created_at`      DATETIME(6)    NOT NULL,
  `updated_at`      DATETIME(6)    NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_rate_prefix_category` (`country_prefix`, `category`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Special price for one organization (wins over platform_rate_cards.sell_price)
CREATE TABLE IF NOT EXISTS `organization_rate_overrides` (
  `id`              BIGINT         NOT NULL AUTO_INCREMENT,
  `organization_id` BIGINT         NOT NULL,
  `country_prefix`  VARCHAR(8)     COLLATE utf8mb4_unicode_ci NOT NULL,
  `category`        VARCHAR(40)    COLLATE utf8mb4_unicode_ci NOT NULL,
  `sell_price`      DECIMAL(12,4)  NOT NULL,
  `created_at`      DATETIME(6)    NOT NULL,
  `updated_at`      DATETIME(6)    NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_org_rate` (`organization_id`, `country_prefix`, `category`),
  CONSTRAINT `fk_org_rate_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- One wallet per organization (created automatically on first use)
CREATE TABLE IF NOT EXISTS `organization_wallets` (
  `organization_id`       BIGINT         NOT NULL,
  `balance`               DECIMAL(14,4)  NOT NULL DEFAULT 0,
  `currency`              CHAR(3)        COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'INR',
  `low_balance_threshold` DECIMAL(14,4)  NULL,             -- show "low balance" below this
  `credit_limit`          DECIMAL(14,4)  NOT NULL DEFAULT 0, -- how far below 0 sending is still allowed
  `created_at`            DATETIME(6)    NOT NULL,
  `updated_at`            DATETIME(6)    NULL,
  PRIMARY KEY (`organization_id`),
  CONSTRAINT `fk_wallet_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Ledger. amount is + for RECHARGE / positive ADJUSTMENT, - for DEBIT.
-- whatsapp_message_id and razorpay_payment_id are UNIQUE so nothing is
-- charged or credited twice (MySQL allows many NULLs in a UNIQUE key).
CREATE TABLE IF NOT EXISTS `wallet_transactions` (
  `id`                   BIGINT         NOT NULL AUTO_INCREMENT,
  `organization_id`      BIGINT         NOT NULL,
  `type`                 VARCHAR(20)    COLLATE utf8mb4_unicode_ci NOT NULL,  -- RECHARGE, DEBIT, ADJUSTMENT
  `amount`               DECIMAL(14,4)  NOT NULL,
  `balance_after`        DECIMAL(14,4)  NOT NULL,
  `meta_cost`            DECIMAL(14,4)  NULL,      -- DEBIT only: Meta's cost from the rate card
  `category`             VARCHAR(40)    COLLATE utf8mb4_unicode_ci NULL,
  `country_prefix`       VARCHAR(8)     COLLATE utf8mb4_unicode_ci NULL,
  `recipient`            VARCHAR(20)    COLLATE utf8mb4_unicode_ci NULL,
  `whatsapp_message_id`  VARCHAR(191)   COLLATE utf8mb4_unicode_ci NULL,
  `recharge_order_id`    BIGINT         NULL,
  `razorpay_payment_id`  VARCHAR(64)    COLLATE utf8mb4_unicode_ci NULL,
  `note`                 VARCHAR(500)   COLLATE utf8mb4_unicode_ci NULL,
  `created_by`           BIGINT         NULL,
  `created_at`           DATETIME(6)    NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_wallet_txn_message` (`whatsapp_message_id`),
  UNIQUE KEY `uk_wallet_txn_payment` (`razorpay_payment_id`),
  KEY `idx_wallet_txn_org_created` (`organization_id`, `created_at`),
  CONSTRAINT `fk_wallet_txn_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Razorpay orders created for wallet recharges (SiteGenius' own Razorpay account)
CREATE TABLE IF NOT EXISTS `wallet_recharge_orders` (
  `id`                   BIGINT         NOT NULL AUTO_INCREMENT,
  `organization_id`      BIGINT         NOT NULL,
  `amount`               DECIMAL(14,2)  NOT NULL,
  `currency`             CHAR(3)        COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'INR',
  `razorpay_order_id`    VARCHAR(64)    COLLATE utf8mb4_unicode_ci NOT NULL,
  `razorpay_payment_id`  VARCHAR(64)    COLLATE utf8mb4_unicode_ci NULL,
  `status`               VARCHAR(20)    COLLATE utf8mb4_unicode_ci NOT NULL,  -- CREATED, PAID, FAILED
  `created_by`           BIGINT         NULL,
  `created_at`           DATETIME(6)    NOT NULL,
  `paid_at`              DATETIME(6)    NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_recharge_rzp_order` (`razorpay_order_id`),
  KEY `idx_recharge_org` (`organization_id`, `created_at`),
  CONSTRAINT `fk_recharge_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
