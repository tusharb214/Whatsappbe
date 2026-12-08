-- Super admin control - ROLLBACK
-- DESTRUCTIVE: deletes all features, per-organization switches,
-- subscriptions and recorded payments. Run ONLY to remove this feature.
DROP TABLE IF EXISTS `organization_features`;
DROP TABLE IF EXISTS `platform_features`;
DROP TABLE IF EXISTS `organization_payments`;
DROP TABLE IF EXISTS `organization_subscriptions`;
ALTER TABLE `users` DROP COLUMN `last_login_at`;
