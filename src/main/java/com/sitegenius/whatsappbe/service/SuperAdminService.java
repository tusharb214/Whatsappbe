package com.sitegenius.whatsappbe.service;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Super admin: features, per-organization access, users, what each organization pays,
 * payments received, and the overview numbers.
 *
 * Uses plain SQL on the super-admin tables (db/super-admin/01_migration.sql) so
 * Hibernate never manages their schema. Nothing is pre-filled: every feature, price
 * and plan name is entered by the super admin.
 */
@Service
public class SuperAdminService {

    private static final int DUE_SOON_DAYS = 7;

    private final JdbcTemplate jdbc;
    private final AccessControlService accessControlService;

    public SuperAdminService(JdbcTemplate jdbc, AccessControlService accessControlService) {
        this.jdbc = jdbc;
        this.accessControlService = accessControlService;
    }

    // =========================================================
    // FEATURES (defined by the super admin)
    // =========================================================

    public record FeatureRequest(String code, String name, String description, String apiPatterns,
                                 String uiPaths, Boolean defaultEnabled, Boolean active) {
    }

    public List<Map<String, Object>> listFeatures() {
        return jdbc.query("""
                select f.*, (select count(*) from organization_features x
                             where x.feature_id = f.id and x.enabled = 1) as orgs_enabled
                from platform_features f order by f.name""",
                (rs, i) -> featureRow(rs));
    }

    public Map<String, Object> createFeature(FeatureRequest r) {
        String code = code(r.code());
        String name = required(r.name(), "Name", 150);
        try {
            jdbc.update("""
                    insert into platform_features
                      (code, name, description, api_patterns, ui_paths, default_enabled, active, created_at, updated_at)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    code, name, cut(r.description(), 500), clean(r.apiPatterns()), clean(r.uiPaths()),
                    Boolean.TRUE.equals(r.defaultEnabled()), r.active() == null || r.active(),
                    now(), now());
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A feature with code " + code + " already exists");
        }
        accessControlService.evictAll();
        return feature(jdbc.queryForObject("select id from platform_features where code = ?", Long.class, code));
    }

    public Map<String, Object> updateFeature(Long id, FeatureRequest r) {
        feature(id);
        int n = jdbc.update("""
                update platform_features set name = ?, description = ?, api_patterns = ?, ui_paths = ?,
                       default_enabled = ?, active = ?, updated_at = ? where id = ?""",
                required(r.name(), "Name", 150), cut(r.description(), 500), clean(r.apiPatterns()),
                clean(r.uiPaths()), Boolean.TRUE.equals(r.defaultEnabled()), r.active() == null || r.active(),
                now(), id);
        if (n == 0) {
            throw notFound("Feature");
        }
        accessControlService.evictAll();
        return feature(id);
    }

    @Transactional
    public void deleteFeature(Long id) {
        jdbc.update("delete from organization_features where feature_id = ?", id);
        if (jdbc.update("delete from platform_features where id = ?", id) == 0) {
            throw notFound("Feature");
        }
        accessControlService.evictAll();
    }

    /** Turn a feature on or off for EVERY organization at once. */
    @Transactional
    public Map<String, Object> setFeatureForAll(Long featureId, boolean enabled, Long byUserId) {
        feature(featureId);
        List<Long> orgIds = jdbc.queryForList("select id from organizations", Long.class);
        for (Long orgId : orgIds) {
            upsertOrgFeature(orgId, featureId, enabled, byUserId);
        }
        accessControlService.evictAll();
        return Map.of("updatedOrganizations", orgIds.size(), "enabled", enabled);
    }

    // =========================================================
    // PER ORGANIZATION ACCESS
    // =========================================================

    public List<Map<String, Object>> organizationFeatures(Long orgId) {
        organization(orgId);
        return jdbc.query("""
                select f.id, f.code, f.name, f.description, f.default_enabled, f.active,
                       x.enabled as org_enabled, x.updated_at as org_updated_at
                from platform_features f
                left join organization_features x on x.feature_id = f.id and x.organization_id = ?
                order by f.name""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("featureId", rs.getLong("id"));
                    m.put("code", rs.getString("code"));
                    m.put("name", rs.getString("name"));
                    m.put("description", rs.getString("description"));
                    m.put("active", rs.getBoolean("active"));
                    boolean defaultEnabled = rs.getBoolean("default_enabled");
                    Object override = rs.getObject("org_enabled");
                    boolean overridden = override != null;
                    m.put("enabled", overridden ? rs.getBoolean("org_enabled") : defaultEnabled);
                    m.put("source", overridden ? "ORGANIZATION" : "DEFAULT");
                    m.put("updatedAt", ts(rs, "org_updated_at"));
                    return m;
                }, orgId);
    }

    public List<Map<String, Object>> setOrganizationFeature(Long orgId, Long featureId, boolean enabled, Long byUserId) {
        organization(orgId);
        feature(featureId);
        upsertOrgFeature(orgId, featureId, enabled, byUserId);
        accessControlService.evictAll();
        return organizationFeatures(orgId);
    }

    private void upsertOrgFeature(Long orgId, Long featureId, boolean enabled, Long byUserId) {
        jdbc.update("""
                insert into organization_features (organization_id, feature_id, enabled, updated_by, updated_at)
                values (?, ?, ?, ?, ?)
                on duplicate key update enabled = values(enabled), updated_by = values(updated_by),
                                        updated_at = values(updated_at)""",
                orgId, featureId, enabled, byUserId, now());
    }

    // =========================================================
    // ORGANIZATION STATUS / USERS
    // =========================================================

    public Map<String, Object> setOrganizationStatus(Long orgId, String status) {
        organization(orgId);
        String s = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!List.of("APPROVED", "SUSPENDED", "PENDING", "REJECTED").contains(s)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Status must be APPROVED, SUSPENDED, PENDING or REJECTED");
        }
        jdbc.update("update organizations set status = ? where id = ?", s, orgId);
        accessControlService.evictAll();
        return organizationDetail(orgId);
    }

    public Map<String, Object> setUserStatus(Long userId, String status) {
        String s = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!List.of("ACTIVE", "INACTIVE").contains(s)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Status must be ACTIVE or INACTIVE");
        }
        List<String> roles = jdbc.queryForList("select role from users where id = ?", String.class, userId);
        if (roles.isEmpty()) {
            throw notFound("User");
        }
        if ("SUPER_ADMIN".equals(roles.get(0))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Super admin users cannot be disabled here");
        }
        jdbc.update("update users set status = ? where id = ?", s, userId);
        accessControlService.evictAll();
        return Map.of("userId", userId, "status", s);
    }

    // =========================================================
    // WHAT THE ORGANIZATION PAYS + PAYMENTS
    // =========================================================

    public record SubscriptionRequest(String planName, BigDecimal amount, String currency, String billingCycle,
                                      String startDate, String nextDueDate, String notes) {
    }

    public record PaymentRequest(BigDecimal amount, String currency, String paidOn, String method, String reference,
                                 String periodFrom, String periodTo, String notes, Boolean moveNextDueDate) {
    }

    public Map<String, Object> saveSubscription(Long orgId, SubscriptionRequest r) {
        organization(orgId);
        String cycle = r.billingCycle() == null || r.billingCycle().isBlank()
                ? null : r.billingCycle().trim().toUpperCase(Locale.ROOT);
        if (cycle != null && !List.of("MONTHLY", "QUARTERLY", "YEARLY", "CUSTOM").contains(cycle)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Billing cycle must be MONTHLY, QUARTERLY, YEARLY or CUSTOM");
        }
        if (r.amount() != null && r.amount().signum() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Amount cannot be negative");
        }
        jdbc.update("""
                insert into organization_subscriptions
                  (organization_id, plan_name, amount, currency, billing_cycle, start_date, next_due_date, notes, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on duplicate key update plan_name = values(plan_name), amount = values(amount),
                  currency = values(currency), billing_cycle = values(billing_cycle), start_date = values(start_date),
                  next_due_date = values(next_due_date), notes = values(notes), updated_at = values(updated_at)""",
                orgId, cut(r.planName(), 100), r.amount(), currency(r.currency()), cycle,
                date(r.startDate(), "Start date"), date(r.nextDueDate(), "Next due date"), cut(r.notes(), 1000),
                now(), now());
        return subscription(orgId);
    }

    @Transactional
    public Map<String, Object> addPayment(Long orgId, PaymentRequest r, Long byUserId) {
        organization(orgId);
        if (r.amount() == null || r.amount().signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Amount must be more than 0");
        }
        LocalDate paidOn = r.paidOn() == null || r.paidOn().isBlank() ? LocalDate.now() : parse(r.paidOn(), "Paid on");
        LocalDate from = parse(r.periodFrom(), "Period from");
        LocalDate to = parse(r.periodTo(), "Period to");
        if (from != null && to != null && to.isBefore(from)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Period to cannot be before period from");
        }
        jdbc.update("""
                insert into organization_payments
                  (organization_id, amount, currency, paid_on, method, reference, period_from, period_to, notes, recorded_by, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                orgId, r.amount(), currency(r.currency()), Date.valueOf(paidOn), cut(upper(r.method()), 30),
                cut(r.reference(), 150), from == null ? null : Date.valueOf(from), to == null ? null : Date.valueOf(to),
                cut(r.notes(), 1000), byUserId, now());

        if (Boolean.TRUE.equals(r.moveNextDueDate())) {
            moveNextDueDate(orgId, to);
        }
        return organizationDetail(orgId);
    }

    public Map<String, Object> deletePayment(Long orgId, Long paymentId) {
        if (jdbc.update("delete from organization_payments where id = ? and organization_id = ?", paymentId, orgId) == 0) {
            throw notFound("Payment");
        }
        return organizationDetail(orgId);
    }

    /** periodTo given: next due = day after it. Otherwise: one billing cycle after the current due date. */
    private void moveNextDueDate(Long orgId, LocalDate periodTo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select billing_cycle, next_due_date from organization_subscriptions where organization_id = ?", orgId);
        LocalDate next;
        if (periodTo != null) {
            next = periodTo.plusDays(1);
        } else {
            if (rows.isEmpty() || rows.get(0).get("next_due_date") == null || rows.get(0).get("billing_cycle") == null) {
                return; // nothing to move from
            }
            LocalDate current = ((Date) rows.get(0).get("next_due_date")).toLocalDate();
            next = switch (String.valueOf(rows.get(0).get("billing_cycle"))) {
                case "MONTHLY" -> current.plusMonths(1);
                case "QUARTERLY" -> current.plusMonths(3);
                case "YEARLY" -> current.plusYears(1);
                default -> current;
            };
        }
        if (rows.isEmpty()) {
            jdbc.update("""
                    insert into organization_subscriptions (organization_id, currency, next_due_date, created_at, updated_at)
                    values (?, 'INR', ?, ?, ?)""", orgId, Date.valueOf(next), now(), now());
        } else {
            jdbc.update("update organization_subscriptions set next_due_date = ?, updated_at = ? where organization_id = ?",
                    Date.valueOf(next), now(), orgId);
        }
    }

    // =========================================================
    // OVERVIEW
    // =========================================================

    public Map<String, Object> summary() {
        LocalDateTime since = LocalDateTime.now().minusDays(30);
        LocalDate today = LocalDate.now();
        Map<String, Object> m = new LinkedHashMap<>();

        Map<String, Object> orgs = new LinkedHashMap<>();
        orgs.put("total", count("select count(*) from organizations"));
        for (String s : List.of("APPROVED", "PENDING", "SUSPENDED", "REJECTED")) {
            orgs.put(s.toLowerCase(Locale.ROOT), count("select count(*) from organizations where status = ?", s));
        }
        m.put("organizations", orgs);

        m.put("users", Map.of(
                "total", count("select count(*) from users where role <> 'SUPER_ADMIN'"),
                "enabled", count("select count(*) from users where role <> 'SUPER_ADMIN' and status = 'ACTIVE'"),
                "activeLast30Days", count("select count(*) from users where role <> 'SUPER_ADMIN' and last_login_at >= ?",
                        Timestamp.valueOf(since))));

        m.put("revenueThisMonth", jdbc.queryForObject(
                "select coalesce(sum(amount), 0) from organization_payments where paid_on >= ?",
                BigDecimal.class, Date.valueOf(today.withDayOfMonth(1))));

        List<Map<String, Object>> list = organizationsOverview();
        Map<String, Integer> byPayment = new LinkedHashMap<>();
        for (String s : List.of("PAID", "DUE_SOON", "OVERDUE", "NOT_SET")) {
            byPayment.put(s, 0);
        }
        List<Map<String, Object>> attention = new ArrayList<>();
        for (Map<String, Object> o : list) {
            String p = String.valueOf(o.get("paymentState"));
            byPayment.merge(p, 1, Integer::sum);
            if ("OVERDUE".equals(p) || "DUE_SOON".equals(p)) {
                attention.add(o);
            }
        }
        m.put("payments", byPayment);
        m.put("needsAttention", attention);
        return m;
    }

    public List<Map<String, Object>> organizationsOverview() {
        Timestamp since = Timestamp.valueOf(LocalDateTime.now().minusDays(30));
        return jdbc.query("""
                select o.id, o.name, o.email, o.status, o.created_at,
                  (select count(*) from users u where u.organization_id = o.id) users_total,
                  (select count(*) from users u where u.organization_id = o.id and u.status = 'ACTIVE') users_enabled,
                  (select count(*) from users u where u.organization_id = o.id and u.last_login_at >= ?) users_active,
                  (select count(*) from whatsapp_numbers w where w.organization_id = o.id and w.status = 'ACTIVE') numbers,
                  (select max(m.created_at) from messages m where m.organization_id = o.id) last_activity,
                  (select max(p.paid_on) from organization_payments p where p.organization_id = o.id) last_paid_on,
                  s.plan_name, s.amount, s.currency, s.billing_cycle, s.next_due_date
                from organizations o
                left join organization_subscriptions s on s.organization_id = o.id
                order by o.created_at desc""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("name", rs.getString("name"));
                    m.put("email", rs.getString("email"));
                    m.put("status", rs.getString("status"));
                    m.put("createdAt", ts(rs, "created_at"));
                    m.put("usersTotal", rs.getInt("users_total"));
                    m.put("usersEnabled", rs.getInt("users_enabled"));
                    m.put("usersActive30d", rs.getInt("users_active"));
                    m.put("whatsappConnected", rs.getInt("numbers") > 0);
                    m.put("lastActivityAt", ts(rs, "last_activity"));
                    m.put("lastPaidOn", d(rs, "last_paid_on"));
                    m.put("planName", rs.getString("plan_name"));
                    m.put("amount", rs.getBigDecimal("amount"));
                    m.put("currency", rs.getString("currency"));
                    m.put("billingCycle", rs.getString("billing_cycle"));
                    m.put("nextDueDate", d(rs, "next_due_date"));
                    m.put("paymentState", paymentState(rs.getDate("next_due_date")));
                    return m;
                }, since);
    }

    public Map<String, Object> organizationDetail(Long orgId) {
        Map<String, Object> m = new LinkedHashMap<>(organization(orgId));
        Timestamp since = Timestamp.valueOf(LocalDateTime.now().minusDays(30));

        m.put("users", jdbc.query("""
                select id, name, email, role, status, last_login_at, created_at
                from users where organization_id = ? order by created_at""",
                (rs, i) -> {
                    Map<String, Object> u = new LinkedHashMap<>();
                    u.put("id", rs.getLong("id"));
                    u.put("name", rs.getString("name"));
                    u.put("email", rs.getString("email"));
                    u.put("role", rs.getString("role"));
                    u.put("status", rs.getString("status"));
                    u.put("lastLoginAt", ts(rs, "last_login_at"));
                    u.put("createdAt", ts(rs, "created_at"));
                    return u;
                }, orgId));

        m.put("whatsappNumbers", jdbc.query(
                "select id, phone_number, status from whatsapp_numbers where organization_id = ? order by id",
                (rs, i) -> Map.of(
                        "id", rs.getLong("id"),
                        "phoneNumber", String.valueOf(rs.getString("phone_number")),
                        "status", String.valueOf(rs.getString("status"))),
                orgId));

        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("contacts", count("select count(*) from contacts where organization_id = ?", orgId));
        usage.put("conversations", count("select count(*) from conversations where organization_id = ?", orgId));
        usage.put("messagesLast30Days", count("select count(*) from messages where organization_id = ? and created_at >= ?", orgId, since));
        usage.put("ordersLast30Days", count("select count(*) from orders where organization_id = ? and created_at >= ?", orgId, since));
        usage.put("ordersTotal", count("select count(*) from orders where organization_id = ?", orgId));
        m.put("usage", usage);

        m.put("subscription", subscription(orgId));
        m.put("payments", jdbc.query("""
                select id, amount, currency, paid_on, method, reference, period_from, period_to, notes, created_at
                from organization_payments where organization_id = ? order by paid_on desc, id desc""",
                (rs, i) -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("id", rs.getLong("id"));
                    p.put("amount", rs.getBigDecimal("amount"));
                    p.put("currency", rs.getString("currency"));
                    p.put("paidOn", d(rs, "paid_on"));
                    p.put("method", rs.getString("method"));
                    p.put("reference", rs.getString("reference"));
                    p.put("periodFrom", d(rs, "period_from"));
                    p.put("periodTo", d(rs, "period_to"));
                    p.put("notes", rs.getString("notes"));
                    p.put("createdAt", ts(rs, "created_at"));
                    return p;
                }, orgId));
        m.put("features", organizationFeatures(orgId));
        return m;
    }

    // =========================================================
    // HELPERS
    // =========================================================

    private Map<String, Object> subscription(Long orgId) {
        List<Map<String, Object>> rows = jdbc.query("""
                select plan_name, amount, currency, billing_cycle, start_date, next_due_date, notes, updated_at
                from organization_subscriptions where organization_id = ?""",
                (rs, i) -> {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("planName", rs.getString("plan_name"));
                    s.put("amount", rs.getBigDecimal("amount"));
                    s.put("currency", rs.getString("currency"));
                    s.put("billingCycle", rs.getString("billing_cycle"));
                    s.put("startDate", d(rs, "start_date"));
                    s.put("nextDueDate", d(rs, "next_due_date"));
                    s.put("notes", rs.getString("notes"));
                    s.put("updatedAt", ts(rs, "updated_at"));
                    s.put("paymentState", paymentState(rs.getDate("next_due_date")));
                    return s;
                }, orgId);
        if (rows.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("paymentState", "NOT_SET");
            return empty;
        }
        return rows.get(0);
    }

    private Map<String, Object> organization(Long orgId) {
        List<Map<String, Object>> rows = jdbc.query(
                "select id, name, email, status, created_at from organizations where id = ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("name", rs.getString("name"));
                    m.put("email", rs.getString("email"));
                    m.put("status", rs.getString("status"));
                    m.put("createdAt", ts(rs, "created_at"));
                    return m;
                }, orgId);
        if (rows.isEmpty()) {
            throw notFound("Organization");
        }
        return rows.get(0);
    }

    private Map<String, Object> feature(Long id) {
        List<Map<String, Object>> rows = jdbc.query("""
                select f.*, (select count(*) from organization_features x
                             where x.feature_id = f.id and x.enabled = 1) as orgs_enabled
                from platform_features f where f.id = ?""",
                (rs, i) -> featureRow(rs), id);
        if (rows.isEmpty()) {
            throw notFound("Feature");
        }
        return rows.get(0);
    }

    private static Map<String, Object> featureRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("code", rs.getString("code"));
        m.put("name", rs.getString("name"));
        m.put("description", rs.getString("description"));
        m.put("apiPatterns", rs.getString("api_patterns"));
        m.put("uiPaths", rs.getString("ui_paths"));
        m.put("defaultEnabled", rs.getBoolean("default_enabled"));
        m.put("active", rs.getBoolean("active"));
        m.put("organizationsEnabled", rs.getInt("orgs_enabled"));
        m.put("createdAt", ts(rs, "created_at"));
        return m;
    }

    /** PAID (due date more than 7 days away) | DUE_SOON | OVERDUE | NOT_SET */
    static String paymentState(Date nextDue) {
        if (nextDue == null) {
            return "NOT_SET";
        }
        long days = ChronoUnit.DAYS.between(LocalDate.now(), nextDue.toLocalDate());
        if (days < 0) {
            return "OVERDUE";
        }
        return days <= DUE_SOON_DAYS ? "DUE_SOON" : "PAID";
    }

    private long count(String sql, Object... args) {
        Long v = jdbc.queryForObject(sql, Long.class, args);
        return v == null ? 0 : v;
    }

    private static String ts(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toLocalDateTime().toString();
    }

    private static String d(ResultSet rs, String column) throws SQLException {
        Date v = rs.getDate(column);
        return v == null ? null : v.toLocalDate().toString();
    }

    private static Timestamp now() {
        return Timestamp.valueOf(LocalDateTime.now());
    }

    private static Date date(String value, String label) {
        LocalDate v = parse(value, label);
        return v == null ? null : Date.valueOf(v);
    }

    private static LocalDate parse(String value, String label) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim().substring(0, Math.min(10, value.trim().length())));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + " must be a date (YYYY-MM-DD)");
        }
    }

    private static String code(String value) {
        String c = required(value, "Code", 50).toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
        if (!c.matches("^[A-Z][A-Z0-9_]*$")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Code must start with a letter (A-Z, 0-9, _)");
        }
        return c;
    }

    private static String currency(String value) {
        return value == null || value.isBlank() ? "INR" : value.trim().toUpperCase(Locale.ROOT).substring(0, Math.min(3, value.trim().length()));
    }

    private static String upper(String value) {
        return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String clean(String text) {
        List<String> lines = AccessControlService.lines(text);
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    private static String required(String value, String label, int max) {
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + " is required");
        }
        return cut(value.trim(), max);
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        return v.length() <= max ? v : v.substring(0, max);
    }

    private static ResponseStatusException notFound(String what) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, what + " not found");
    }
}
