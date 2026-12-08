-- =====================================================================
-- Platform settings - ROLLBACK
-- DESTRUCTIVE: deletes the saved Razorpay keys and wallet limits.
-- Run ONLY if you decide to remove this feature. Nothing else is touched.
-- =====================================================================
DROP TABLE IF EXISTS `platform_settings`;
