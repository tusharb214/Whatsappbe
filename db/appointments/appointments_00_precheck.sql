-- =====================================================================
-- Appointments (Part 1) - PRECHECK
-- READ-ONLY. Changes nothing. Send the full output.
-- =====================================================================
SELECT VERSION() AS mysql_version, DATABASE() AS current_db;

-- 1. None of these may exist yet (expect 0 rows)
SELECT TABLE_NAME FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN
 ('appointment_settings','appointment_services','appointment_staff','appointment_staff_services',
  'appointment_working_hours','appointment_time_off','appointments','appointment_chat_sessions');

-- 2. Tables referenced by foreign keys (expect organizations, contacts, users with id BIGINT)
SELECT TABLE_NAME, COLUMN_TYPE FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE() AND COLUMN_NAME = 'id' AND TABLE_NAME IN ('organizations','contacts','users');

-- 3. Contact columns used when a booking creates a new contact (expect 5 rows)
SELECT COLUMN_NAME, IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'contacts'
  AND COLUMN_NAME IN ('marketing_status','total_orders','total_spent','updated_at','status');

-- 4. The APPOINTMENTS feature row (expect 1 row, default_enabled 0)
SELECT code, default_enabled FROM platform_features WHERE code = 'APPOINTMENTS';
