-- =====================================================================
-- Appointments (Part 1) - ROLLBACK
-- DESTRUCTIVE: drops all 8 appointment tables and every booking, service,
-- staff member and setting in them. Take a backup first. Run ONLY with approval.
-- =====================================================================
DROP TABLE IF EXISTS `appointment_chat_sessions`;
DROP TABLE IF EXISTS `appointments`;
DROP TABLE IF EXISTS `appointment_time_off`;
DROP TABLE IF EXISTS `appointment_working_hours`;
DROP TABLE IF EXISTS `appointment_staff_services`;
DROP TABLE IF EXISTS `appointment_staff`;
DROP TABLE IF EXISTS `appointment_services`;
DROP TABLE IF EXISTS `appointment_settings`;
