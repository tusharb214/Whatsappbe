-- =====================================================================
-- Feature catalogue seed - PRECHECK
-- READ-ONLY. Shows the features that already exist and any per-organization
-- switches, so nothing you created is overwritten. Send the full output.
-- =====================================================================
SELECT id, code, name, default_enabled, active FROM platform_features ORDER BY id;
SELECT o.name AS organization, f.code, ofe.enabled
FROM organization_features ofe
JOIN organizations o ON o.id = ofe.organization_id
JOIN platform_features f ON f.id = ofe.feature_id
ORDER BY o.name, f.code;
