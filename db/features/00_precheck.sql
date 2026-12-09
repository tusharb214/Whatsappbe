-- =====================================================================
-- Feature catalogue seed - PRECHECK
-- READ-ONLY. Shows the features that already exist and any per-organization
-- switches, so nothing you created is overwritten. Send the full output.
-- =====================================================================
SELECT id, code, name, default_enabled, active FROM platform_features ORDER BY id;
SELECT o.name AS organization, f.code, of.enabled
FROM organization_features of
JOIN organizations o ON o.id = of.organization_id
JOIN platform_features f ON f.id = of.feature_id
ORDER BY o.name, f.code;
