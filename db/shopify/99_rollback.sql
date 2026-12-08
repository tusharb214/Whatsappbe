-- Shopify integration - ROLLBACK
-- DESTRUCTIVE: removes stored Shopify access tokens and status columns.
-- Run ONLY if you decide to remove the Shopify feature.
ALTER TABLE `ecommerce_integrations`
    DROP COLUMN `access_token_encrypted`,
    DROP COLUMN `webhooks_registered_at`,
    DROP COLUMN `last_error`;
