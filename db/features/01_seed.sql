-- =====================================================================
-- Feature catalogue seed
-- Adds one row per paid module to platform_features. This is DATA, not code:
-- the super admin can rename, edit paths, switch per organization or delete
-- any of them later on the Features page.
--
-- INSERT IGNORE: a code that already exists is left exactly as it is.
-- Existing modules start ON for everyone (default_enabled = 1) so no current
-- organization loses anything. New modules (Appointments) start OFF and need
-- super admin approval per organization.
-- Core pages are NOT included and can never be blocked: login, dashboard,
-- inbox, contacts, WhatsApp connection, settings, wallet.
-- =====================================================================
INSERT IGNORE INTO platform_features (code, name, description, api_patterns, ui_paths, default_enabled, active, created_at) VALUES
('WHATSAPP_FLOWS', 'WhatsApp flows / chatbot',
 'Flow builder and keyword-triggered automated replies.',
 '/api/flows/**', '/flows\n/flows/**', b'1', b'1', NOW(6)),
('TEMPLATES', 'Message templates',
 'Create, sync and manage WhatsApp templates.',
 '/api/templates/**', '/templates\n/templates/**', b'1', b'1', NOW(6)),
('CAMPAIGNS', 'Marketing campaigns',
 'Bulk template campaigns with audience, scheduling and reports. Needs Templates.',
 '/api/campaigns/**', '/campaigns\n/campaigns/**', b'1', b'1', NOW(6)),
('CATALOGUE', 'Product catalogue',
 'Categories, products, product images/videos and catalogue settings.',
 '/api/catalogue/**\n/api/categories/**\n/api/products/**\n/api/catalog-settings/**', '/catalogue\n/catalogue/**', b'1', b'1', NOW(6)),
('ORDERS', 'WhatsApp ordering & orders',
 'Order bot on WhatsApp and the Orders page. Needs Product catalogue.',
 '/api/orders/**', '/orders\n/orders/**', b'1', b'1', NOW(6)),
('SUBSCRIPTIONS', 'Subscriptions & memberships',
 'Membership plans, rules and member management (gym, cafe, etc.).',
 '/api/subscription-plans/**\n/api/memberships/**', '/subscriptions\n/subscriptions/**\n/memberships\n/memberships/**', b'1', b'1', NOW(6)),
('PAYMENT_COLLECTION', 'Collect payments (Razorpay)',
 'Organization''s own Razorpay keys for payment links (orders, memberships, appointments).',
 '/api/payment-settings/**', '', b'1', b'1', NOW(6)),
('INTEGRATIONS', 'Shopify & e-commerce integrations',
 'Connect Shopify; orders sync into the platform.',
 '/api/integrations/**', '/integrations\n/integrations/**', b'1', b'1', NOW(6)),
('APPOINTMENTS', 'Appointment booking',
 'Services, staff, calendar and WhatsApp booking. New module: OFF until approved.',
 '/api/appointments/**', '/appointments\n/appointments/**', b'0', b'1', NOW(6));
