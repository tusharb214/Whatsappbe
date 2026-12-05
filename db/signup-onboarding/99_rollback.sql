-- =====================================================================
-- SiteGenius WhatsApp SaaS - Embedded Signup onboarding steps
-- 99_rollback.sql
--
-- !!! DESTRUCTIVE - run ONLY with explicit approval !!!
-- Removes the 5 onboarding columns. Refuses if any number already has a
-- stored registration PIN (that PIN would be lost). Prefer restoring the backup.
--
-- Run:  sudo mysql sitegeniuswhatsapp < db/signup-onboarding/99_rollback.sql > ~/onboarding_rollback_output.txt 2>&1
-- =====================================================================

DROP PROCEDURE IF EXISTS sg_onboarding_rollback;

DELIMITER $$

CREATE PROCEDURE sg_onboarding_rollback()
proc: BEGIN
    DECLARE v_pins INT DEFAULT 0;

    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'whatsapp_numbers'
                     AND COLUMN_NAME = 'registration_pin_enc') THEN
        SELECT 'Nothing to roll back' AS result;
        LEAVE proc;
    END IF;

    SELECT COUNT(*) INTO v_pins FROM whatsapp_numbers WHERE registration_pin_enc IS NOT NULL;

    IF v_pins > 0 THEN
        SELECT CONCAT('ROLLBACK REFUSED: ', v_pins,
                      ' number(s) have a stored registration PIN. Restore from backup instead.') AS result;
        LEAVE proc;
    END IF;

    ALTER TABLE whatsapp_numbers
        DROP COLUMN registration_pin_enc,
        DROP COLUMN webhook_subscribed_at,
        DROP COLUMN phone_registered_at,
        DROP COLUMN onboarding_checked_at,
        DROP COLUMN onboarding_error;

    SELECT 'ONBOARDING ROLLBACK COMPLETE' AS result;
END$$

DELIMITER ;

CALL sg_onboarding_rollback();
DROP PROCEDURE IF EXISTS sg_onboarding_rollback;
