-- Feature catalogue seed - VERIFY (read-only)
SELECT code, name, default_enabled, active, REPLACE(api_patterns, '\n', ' | ') AS api, REPLACE(ui_paths, '\n', ' | ') AS pages
FROM platform_features ORDER BY id;
-- expect the 9 codes above (plus any you created yourself); APPOINTMENTS default_enabled = 0
