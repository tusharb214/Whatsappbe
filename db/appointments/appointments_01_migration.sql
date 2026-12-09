-- =====================================================================
-- Appointments (Part 1) - MIGRATION
-- New tables only; nothing existing is changed. Everything starts EMPTY:
-- each organization enters its own settings, services, staff and hours.
-- Times of bookings / time off are stored in UTC; working hours are the
-- business's local clock times (its own time zone in appointment_settings).
-- Safe to run twice.
-- =====================================================================

-- One row per organization: every rule is the organization's own choice.
CREATE TABLE IF NOT EXISTS `appointment_settings` (
  `organization_id`         BIGINT        NOT NULL,
  `calendar_mode`           VARCHAR(20)   COLLATE utf8mb4_unicode_ci NOT NULL,  -- STAFF | SHARED
  `timezone`                VARCHAR(64)   COLLATE utf8mb4_unicode_ci NOT NULL,  -- e.g. Asia/Kolkata
  `currency`                CHAR(3)       COLLATE utf8mb4_unicode_ci NULL,      -- prices shown in this currency, e.g. INR
  `slot_interval_minutes`   INT           NOT NULL,
  `min_notice_minutes`      INT           NOT NULL DEFAULT 0,
  `max_days_ahead`          INT           NOT NULL,
  `auto_confirm`            BIT(1)        NOT NULL,                             -- 0 = staff approves
  `booking_keywords`        VARCHAR(500)  COLLATE utf8mb4_unicode_ci NULL,       -- comma separated
  `welcome_text`            VARCHAR(1000) COLLATE utf8mb4_unicode_ci NULL,
  `confirmation_enabled`    BIT(1)        NOT NULL,
  `confirmation_text`       VARCHAR(1000) COLLATE utf8mb4_unicode_ci NULL,       -- placeholders {name} {service} ...
  `pending_text`            VARCHAR(1000) COLLATE utf8mb4_unicode_ci NULL,
  `allow_cancel`            BIT(1)        NOT NULL,
  `cancel_cutoff_hours`     INT           NOT NULL DEFAULT 0,
  `allow_reschedule`        BIT(1)        NOT NULL,
  `reschedule_cutoff_hours` INT           NOT NULL DEFAULT 0,
  `created_at`              DATETIME(6)   NOT NULL,
  `updated_at`              DATETIME(6)   NULL,
  PRIMARY KEY (`organization_id`),
  CONSTRAINT `fk_apt_settings_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `appointment_services` (
  `id`               BIGINT        NOT NULL AUTO_INCREMENT,
  `organization_id`  BIGINT        NOT NULL,
  `name`             VARCHAR(150)  COLLATE utf8mb4_unicode_ci NOT NULL,
  `description`      VARCHAR(500)  COLLATE utf8mb4_unicode_ci NULL,
  `duration_minutes` INT           NOT NULL,
  `buffer_minutes`   INT           NOT NULL DEFAULT 0,
  `price`            DECIMAL(12,2) NULL,
  `capacity`         INT           NULL,        -- SHARED calendar: bookings allowed at the same time
  `active`           BIT(1)        NOT NULL DEFAULT b'1',
  `sort_order`       INT           NOT NULL DEFAULT 0,
  `created_at`       DATETIME(6)   NOT NULL,
  `updated_at`       DATETIME(6)   NULL,
  PRIMARY KEY (`id`),
  KEY `idx_apt_service_org` (`organization_id`, `active`, `sort_order`),
  CONSTRAINT `fk_apt_service_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `appointment_staff` (
  `id`               BIGINT        NOT NULL AUTO_INCREMENT,
  `organization_id`  BIGINT        NOT NULL,
  `name`             VARCHAR(150)  COLLATE utf8mb4_unicode_ci NOT NULL,
  `phone`            VARCHAR(30)   COLLATE utf8mb4_unicode_ci NULL,
  `email`            VARCHAR(190)  COLLATE utf8mb4_unicode_ci NULL,
  `user_id`          BIGINT        NULL,        -- optional dashboard login of this staff member
  `active`           BIT(1)        NOT NULL DEFAULT b'1',
  `sort_order`       INT           NOT NULL DEFAULT 0,
  `created_at`       DATETIME(6)   NOT NULL,
  `updated_at`       DATETIME(6)   NULL,
  PRIMARY KEY (`id`),
  KEY `idx_apt_staff_org` (`organization_id`, `active`),
  CONSTRAINT `fk_apt_staff_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
  CONSTRAINT `fk_apt_staff_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `appointment_staff_services` (
  `staff_id`   BIGINT NOT NULL,
  `service_id` BIGINT NOT NULL,
  PRIMARY KEY (`staff_id`, `service_id`),
  KEY `idx_apt_ss_service` (`service_id`),
  CONSTRAINT `fk_apt_ss_staff` FOREIGN KEY (`staff_id`) REFERENCES `appointment_staff` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_apt_ss_service` FOREIGN KEY (`service_id`) REFERENCES `appointment_services` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- staff_id NULL = business hours (used by the SHARED calendar). Several rows per day = breaks.
CREATE TABLE IF NOT EXISTS `appointment_working_hours` (
  `id`               BIGINT      NOT NULL AUTO_INCREMENT,
  `organization_id`  BIGINT      NOT NULL,
  `staff_id`         BIGINT      NULL,
  `day_of_week`      TINYINT     NOT NULL,      -- 1 = Monday ... 7 = Sunday
  `start_time`       TIME        NOT NULL,
  `end_time`         TIME        NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_apt_hours` (`organization_id`, `staff_id`, `day_of_week`),
  CONSTRAINT `fk_apt_hours_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
  CONSTRAINT `fk_apt_hours_staff` FOREIGN KEY (`staff_id`) REFERENCES `appointment_staff` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- staff_id NULL = whole business closed (holiday).
CREATE TABLE IF NOT EXISTS `appointment_time_off` (
  `id`               BIGINT        NOT NULL AUTO_INCREMENT,
  `organization_id`  BIGINT        NOT NULL,
  `staff_id`         BIGINT        NULL,
  `start_at`         DATETIME(6)   NOT NULL,    -- UTC
  `end_at`           DATETIME(6)   NOT NULL,    -- UTC
  `reason`           VARCHAR(255)  COLLATE utf8mb4_unicode_ci NULL,
  `created_at`       DATETIME(6)   NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_apt_off` (`organization_id`, `start_at`),
  CONSTRAINT `fk_apt_off_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
  CONSTRAINT `fk_apt_off_staff` FOREIGN KEY (`staff_id`) REFERENCES `appointment_staff` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `appointments` (
  `id`                 BIGINT        NOT NULL AUTO_INCREMENT,
  `organization_id`    BIGINT        NOT NULL,
  `reference_code`     VARCHAR(20)   COLLATE utf8mb4_unicode_ci NOT NULL,
  `contact_id`         BIGINT        NULL,
  `customer_name`      VARCHAR(190)  COLLATE utf8mb4_unicode_ci NULL,
  `customer_phone`     VARCHAR(30)   COLLATE utf8mb4_unicode_ci NOT NULL,
  `service_id`         BIGINT        NOT NULL,
  `staff_id`           BIGINT        NULL,
  `start_at`           DATETIME(6)   NOT NULL,   -- UTC
  `end_at`             DATETIME(6)   NOT NULL,   -- UTC, start + duration
  `blocked_until`      DATETIME(6)   NOT NULL,   -- UTC, end + buffer (used for overlaps)
  `status`             VARCHAR(20)   COLLATE utf8mb4_unicode_ci NOT NULL,  -- PENDING CONFIRMED CANCELLED COMPLETED NO_SHOW
  `source`             VARCHAR(20)   COLLATE utf8mb4_unicode_ci NOT NULL,  -- WHATSAPP DASHBOARD PUBLIC_PAGE WEBSITE_API
  `price`              DECIMAL(12,2) NULL,
  `notes`              VARCHAR(1000) COLLATE utf8mb4_unicode_ci NULL,
  `reschedule_count`   INT           NOT NULL DEFAULT 0,
  `cancel_reason`      VARCHAR(500)  COLLATE utf8mb4_unicode_ci NULL,
  `cancelled_by`       VARCHAR(20)   COLLATE utf8mb4_unicode_ci NULL,       -- CUSTOMER | STAFF
  `cancelled_at`       DATETIME(6)   NULL,
  `last_notify_error`  VARCHAR(500)  COLLATE utf8mb4_unicode_ci NULL,
  `created_by`         BIGINT        NULL,
  `created_at`         DATETIME(6)   NOT NULL,
  `updated_at`         DATETIME(6)   NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_apt_reference` (`reference_code`),
  KEY `idx_apt_org_start` (`organization_id`, `start_at`),
  KEY `idx_apt_staff_start` (`staff_id`, `start_at`),
  KEY `idx_apt_contact` (`contact_id`, `start_at`),
  CONSTRAINT `fk_apt_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
  CONSTRAINT `fk_apt_contact` FOREIGN KEY (`contact_id`) REFERENCES `contacts` (`id`),
  CONSTRAINT `fk_apt_service` FOREIGN KEY (`service_id`) REFERENCES `appointment_services` (`id`),
  CONSTRAINT `fk_apt_staff` FOREIGN KEY (`staff_id`) REFERENCES `appointment_staff` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Where each customer is in the WhatsApp booking steps (expires automatically).
CREATE TABLE IF NOT EXISTS `appointment_chat_sessions` (
  `organization_id` BIGINT       NOT NULL,
  `contact_id`      BIGINT       NOT NULL,
  `data`            TEXT         COLLATE utf8mb4_unicode_ci NOT NULL,
  `updated_at`      DATETIME(6)  NOT NULL,
  PRIMARY KEY (`organization_id`, `contact_id`),
  CONSTRAINT `fk_apt_chat_org` FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
  CONSTRAINT `fk_apt_chat_contact` FOREIGN KEY (`contact_id`) REFERENCES `contacts` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
