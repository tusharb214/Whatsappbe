-- Appointments (Part 1) - VERIFY (read-only)
SELECT TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN
 ('appointment_settings','appointment_services','appointment_staff','appointment_staff_services',
  'appointment_working_hours','appointment_time_off','appointments','appointment_chat_sessions')
ORDER BY TABLE_NAME;
-- expect 8 tables, 0 rows each
SELECT COUNT(*) AS foreign_keys FROM information_schema.TABLE_CONSTRAINTS
WHERE TABLE_SCHEMA = DATABASE() AND CONSTRAINT_TYPE = 'FOREIGN KEY' AND TABLE_NAME LIKE 'appointment%';
-- expect 16
