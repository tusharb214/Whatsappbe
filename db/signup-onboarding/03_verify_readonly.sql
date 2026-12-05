-- =====================================================================
-- SiteGenius WhatsApp SaaS - Embedded Signup onboarding steps
-- 03_verify_readonly.sql   (READ-ONLY)
--
-- Run:  sudo mysql sitegeniuswhatsapp < db/signup-onboarding/03_verify_readonly.sql > ~/onboarding_verify_output.txt 2>&1
-- =====================================================================

SELECT x.col AS item, IF(c.COLUMN_NAME IS NULL, 'MISSING', 'OK') AS check_result,
       c.COLUMN_TYPE, c.IS_NULLABLE
FROM (          SELECT 'registration_pin_enc' col
      UNION ALL SELECT 'webhook_subscribed_at'
      UNION ALL SELECT 'phone_registered_at'
      UNION ALL SELECT 'onboarding_checked_at'
      UNION ALL SELECT 'onboarding_error') x
LEFT JOIN information_schema.COLUMNS c
       ON c.TABLE_SCHEMA = DATABASE() AND c.TABLE_NAME = 'whatsapp_numbers' AND c.COLUMN_NAME = x.col;

SELECT '--- existing numbers unchanged (no tokens shown) ---' AS section;
SELECT id, organization_id, status,
       waba_id IS NOT NULL AS has_waba,
       access_token IS NOT NULL AS has_token,
       webhook_subscribed_at, phone_registered_at
FROM whatsapp_numbers;

SELECT '--- END OF ONBOARDING VERIFY ---' AS section;
