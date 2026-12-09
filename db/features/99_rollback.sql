-- =====================================================================
-- Feature catalogue seed - ROLLBACK
-- DESTRUCTIVE: deletes these 9 feature rows AND every per-organization
-- switch for them (ON DELETE CASCADE). After this nothing is restricted
-- for these modules. Run ONLY with approval.
-- =====================================================================
DELETE FROM platform_features WHERE code IN ('WHATSAPP_FLOWS','TEMPLATES','CAMPAIGNS','CATALOGUE','ORDERS',
  'SUBSCRIPTIONS','PAYMENT_COLLECTION','INTEGRATIONS','APPOINTMENTS');
