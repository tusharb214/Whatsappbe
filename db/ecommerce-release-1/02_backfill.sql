-- =====================================================================
-- SiteGenius WhatsApp SaaS - E-commerce release 1
-- 02_backfill.sql
--
-- DATA UPDATE (needs separate approval). Run only after 01_migration.sql.
-- Updates ONLY the new columns added by 01. No existing column is changed.
--
--   1. marketing_status stays UNKNOWN for every existing contact
--      (no reliable proof of WhatsApp marketing consent exists today).
--   2. source = 'WHATSAPP' for existing contacts (they all came from WhatsApp).
--   3. total_orders / total_spent / first_order_at / last_order_at are
--      calculated from existing orders, EXCLUDING CANCELLED orders.
--
-- Runs in one transaction. Safe to re-run (recalculates the same values).
--
-- Run:  sudo mysql sitegeniuswhatsapp < 02_backfill.sql > ~/backfill_output.txt
-- =====================================================================

SET NAMES utf8mb4 COLLATE utf8mb4_unicode_ci;

SELECT '--- BEFORE ---' AS section;
SELECT marketing_status, source, COUNT(*) AS contacts,
       SUM(total_orders) AS total_orders, SUM(total_spent) AS total_spent
FROM contacts
GROUP BY marketing_status, source;

START TRANSACTION;

-- 1. Consent: everyone without an explicit value is UNKNOWN (never opted in by default)
UPDATE contacts
SET marketing_status = 'UNKNOWN'
WHERE marketing_status IS NULL OR marketing_status = '';

-- 2. Source of existing contacts
UPDATE contacts
SET source = 'WHATSAPP'
WHERE source IS NULL;

-- 3. Order statistics from existing non-cancelled orders (same organization only)
UPDATE contacts c
JOIN (
    SELECT organization_id,
           contact_id,
           COUNT(*)          AS order_count,
           SUM(total_amount) AS spent,
           MIN(created_at)   AS first_at,
           MAX(created_at)   AS last_at
    FROM orders
    WHERE status <> 'CANCELLED'
    GROUP BY organization_id, contact_id
) o ON o.contact_id = c.id
   AND o.organization_id = c.organization_id
SET c.total_orders   = o.order_count,
    c.total_spent    = o.spent,
    c.first_order_at = o.first_at,
    c.last_order_at  = o.last_at;

COMMIT;

SELECT '--- AFTER ---' AS section;
SELECT marketing_status, source, COUNT(*) AS contacts,
       SUM(total_orders) AS total_orders, SUM(total_spent) AS total_spent
FROM contacts
GROUP BY marketing_status, source;

SELECT '--- Cross-check: contacts.total_orders must equal non-cancelled orders (expect 0 rows) ---' AS section;
SELECT c.id AS contact_id, c.total_orders, COUNT(o.id) AS actual_orders
FROM contacts c
LEFT JOIN orders o
       ON o.contact_id = c.id
      AND o.organization_id = c.organization_id
      AND o.status <> 'CANCELLED'
GROUP BY c.id, c.total_orders
HAVING c.total_orders <> COUNT(o.id);

SELECT 'BACKFILL 02 COMPLETE' AS result;
