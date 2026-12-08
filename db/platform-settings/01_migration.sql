-- =====================================================================
-- Platform settings - MIGRATION
-- One new table. Nothing existing is changed or deleted. Starts EMPTY:
-- the super admin enters every value on the Platform settings page.
-- Secret values are stored encrypted (AES-GCM, APP_ENCRYPTION_KEY).
-- Safe to run twice.
-- =====================================================================
CREATE TABLE IF NOT EXISTS `platform_settings` (
  `setting_key`   VARCHAR(100)  COLLATE utf8mb4_unicode_ci NOT NULL,
  `setting_value` TEXT          COLLATE utf8mb4_unicode_ci NULL,     -- encrypted when secret = 1
  `secret`        BIT(1)        NOT NULL DEFAULT b'0',
  `updated_by`    BIGINT        NULL,
  `updated_at`    DATETIME(6)   NOT NULL,
  PRIMARY KEY (`setting_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
