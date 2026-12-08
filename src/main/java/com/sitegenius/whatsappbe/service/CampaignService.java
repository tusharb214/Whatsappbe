package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitegenius.whatsappbe.enums.ConsentSource;
import com.sitegenius.whatsappbe.enums.MarketingConsentStatus;
import com.sitegenius.whatsappbe.util.PhoneNumberUtil;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.BufferedReader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/**
 * Marketing campaigns (tables campaigns + campaign_recipients).
 *
 * A campaign sends one APPROVED template to an audience:
 *   ALL_ELIGIBLE | ORDER_FILTER (ordered in last N days / never ordered / spent at least X) | MANUAL | CSV.
 * Consent per campaign: OPTED_IN_ONLY or OPTED_IN_AND_UNKNOWN. OPTED_OUT is always excluded.
 *
 * parameter_values JSON:
 *   {"body":[{"source":"FIELD","field":"name","fallback":"Customer"},{"source":"TEXT","value":"20%"}],
 *    "header":{"source":"TEXT","value":"..."},           (text header with {{1}})
 *    "buttons":[{"index":1,"source":"TEXT","value":"diwali"}]}   (website button ending with {{1}})
 * audience_filter JSON:
 *   {"consent":"OPTED_IN_ONLY","orderedWithinDays":30,"neverOrdered":false,"minTotalSpent":500,"contactIds":[1,2]}
 *
 * Launch snapshots the audience into campaign_recipients (QUEUED). CampaignSenderService sends them.
 * scheduled_at is stored in UTC (the server clock).
 */
@Service
public class CampaignService {

    public static final Set<String> FIELDS = Set.of("name", "phone", "email", "totalOrders", "totalSpent", "lastOrderDate");
    private static final Set<String> AUDIENCES = Set.of("ALL_ELIGIBLE", "ORDER_FILTER", "MANUAL", "CSV");
    private static final int MAX_MANUAL = 50_000;
    private static final int MAX_CSV_ROWS = 50_000;
    /** Account-level Meta errors: the campaign pauses, and these recipients can be retried after the fix. */
    static final Set<String> ACCOUNT_ERROR_CODES = Set.of("190", "368", "131031", "131042", "131045", "131057", "132001",
            "132015", "132016", "133010");
    /** Temporary errors that are also safe to retry. */
    private static final Set<String> RETRYABLE_ERROR_CODES = Set.of("1", "2", "4", "80007", "130429", "131000", "131048",
            "131056", "133004", "NETWORK", "INTERRUPTED");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final WalletService walletService;
    private final MarketingConsentService consentService;
    private final TransactionTemplate tx;

    public CampaignService(JdbcTemplate jdbc, ObjectMapper objectMapper, WalletService walletService,
                           MarketingConsentService consentService, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.walletService = walletService;
        this.consentService = consentService;
        this.tx = new TransactionTemplate(tm);
    }

    // =========================================================
    // REQUESTS
    // =========================================================

    public record ParamValue(String source, String field, String value, String fallback, Integer index) {
    }

    public record Parameters(List<ParamValue> body, ParamValue header, List<ParamValue> buttons) {
    }

    public record Audience(String consent, Integer orderedWithinDays, Boolean neverOrdered, BigDecimal minTotalSpent,
                           List<Long> contactIds) {
    }

    public record SaveRequest(String name, String description, Long templateId, Parameters parameters,
                              String headerMediaUrl, String audienceType, Audience audience) {
    }

    // =========================================================
    // CRUD
    // =========================================================

    public List<Map<String, Object>> list(Long orgId) {
        return jdbc.query("""
                select c.*, t.name as template_name, t.category as template_category,
                  (select count(*) from campaign_recipients r where r.campaign_id = c.id and r.status in ('SENT','DELIVERED','READ')) as sent_count,
                  (select count(*) from campaign_recipients r where r.campaign_id = c.id and r.status in ('DELIVERED','READ')) as delivered_count,
                  (select count(*) from campaign_recipients r where r.campaign_id = c.id and r.status = 'READ') as read_count,
                  (select count(*) from campaign_recipients r where r.campaign_id = c.id and r.status = 'FAILED') as failed_count
                from campaigns c join whatsapp_templates t on t.id = c.template_id
                where c.organization_id = ? order by c.id desc""", (rs, i) -> {
            Map<String, Object> m = campaignRow(rs);
            m.put("sent", rs.getLong("sent_count"));
            m.put("delivered", rs.getLong("delivered_count"));
            m.put("read", rs.getLong("read_count"));
            m.put("failed", rs.getLong("failed_count"));
            return m;
        }, orgId);
    }

    public Map<String, Object> get(Long orgId, Long id) {
        List<Map<String, Object>> rows = jdbc.query("""
                select c.*, t.name as template_name, t.category as template_category
                from campaigns c join whatsapp_templates t on t.id = c.template_id
                where c.organization_id = ? and c.id = ?""", (rs, i) -> campaignRow(rs), orgId, id);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Campaign not found");
        }
        Map<String, Object> m = rows.get(0);

        Map<String, Long> counts = new LinkedHashMap<>();
        for (String s : List.of("QUEUED", "SENDING", "SENT", "DELIVERED", "READ", "FAILED", "SKIPPED_OPTED_OUT", "CANCELLED")) {
            counts.put(s, 0L);
        }
        jdbc.query("select status, count(*) from campaign_recipients where campaign_id = ? group by status",
                rs -> { counts.put(rs.getString(1), rs.getLong(2)); }, id);
        m.put("counts", counts);
        long sent = counts.get("SENT") + counts.get("DELIVERED") + counts.get("READ");
        m.put("sentTotal", sent);
        m.put("deliveredTotal", counts.get("DELIVERED") + counts.get("READ"));

        BigDecimal charged = jdbc.queryForObject("""
                select coalesce(-sum(t.amount), 0) from wallet_transactions t
                join campaign_recipients r on r.whatsapp_message_id = t.whatsapp_message_id
                where r.campaign_id = ? and t.type = 'DEBIT'""", BigDecimal.class, id);
        m.put("charged", charged);
        m.put("retryableFailed", retryableFailedCount(id));
        m.put("errors", jdbc.query("""
                select coalesce(error_code, '-') as code, max(error_message) as message, count(*) as n
                from campaign_recipients where campaign_id = ? and status = 'FAILED'
                group by coalesce(error_code, '-') order by n desc limit 10""", (rs, i) -> {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("code", rs.getString("code"));
            e.put("message", rs.getString("message"));
            e.put("count", rs.getLong("n"));
            return e;
        }, id));
        return m;
    }

    public Map<String, Object> recipients(Long orgId, Long id, String status, int page, int size) {
        get(orgId, id);
        int p = Math.max(0, page);
        int s = Math.min(Math.max(1, size), 200);
        String where = "r.campaign_id = ?" + (status == null || status.isBlank() ? "" : " and r.status = ?");
        List<Object> args = new ArrayList<>(List.of(id));
        if (status != null && !status.isBlank()) {
            args.add(status.trim().toUpperCase(Locale.ROOT));
        }
        Long total = jdbc.queryForObject("select count(*) from campaign_recipients r where " + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add(p * s);
        List<Map<String, Object>> items = jdbc.query("""
                select r.*, c.name as contact_name from campaign_recipients r
                left join contacts c on c.id = r.contact_id
                """ + " where " + where + " order by r.id limit ? offset ?", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("contactId", rs.getLong("contact_id"));
            m.put("contactName", rs.getString("contact_name"));
            m.put("phoneNumber", rs.getString("phone_number"));
            m.put("status", rs.getString("status"));
            m.put("attempts", rs.getInt("attempts"));
            m.put("errorCode", rs.getString("error_code"));
            m.put("errorMessage", rs.getString("error_message"));
            m.put("sentAt", ts(rs.getTimestamp("sent_at")));
            m.put("deliveredAt", ts(rs.getTimestamp("delivered_at")));
            m.put("readAt", ts(rs.getTimestamp("read_at")));
            m.put("failedAt", ts(rs.getTimestamp("failed_at")));
            return m;
        }, pageArgs.toArray());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("total", total == null ? 0 : total);
        m.put("page", p);
        m.put("size", s);
        return m;
    }

    public Map<String, Object> create(Long orgId, Long userId, SaveRequest r) {
        Validated v = validate(orgId, r);
        Timestamp now = now();
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement("""
                    insert into campaigns (organization_id, name, description, template_id, parameter_values, header_media_url,
                      audience_type, audience_filter, status, total_targeted, created_by, created_at)
                    values (?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', 0, ?, ?)""", java.sql.Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, orgId);
            ps.setString(2, v.name);
            ps.setString(3, v.description);
            ps.setLong(4, r.templateId());
            ps.setString(5, v.parametersJson);
            ps.setString(6, v.headerMediaUrl);
            ps.setString(7, v.audienceType);
            ps.setString(8, v.audienceJson);
            ps.setObject(9, userId);
            ps.setTimestamp(10, now);
            return ps;
        }, keys);
        return get(orgId, keys.getKey().longValue());
    }

    public Map<String, Object> update(Long orgId, Long id, SaveRequest r) {
        Map<String, Object> c = get(orgId, id);
        if (!"DRAFT".equals(c.get("status"))) {
            throw bad("Only draft campaigns can be edited");
        }
        Validated v = validate(orgId, r);
        jdbc.update("""
                update campaigns set name = ?, description = ?, template_id = ?, parameter_values = ?, header_media_url = ?,
                  audience_type = ?, audience_filter = ?, updated_at = ? where id = ? and organization_id = ?""",
                v.name, v.description, r.templateId(), v.parametersJson, v.headerMediaUrl, v.audienceType, v.audienceJson,
                now(), id, orgId);
        return get(orgId, id);
    }

    public void delete(Long orgId, Long id) {
        Map<String, Object> c = get(orgId, id);
        if (!"DRAFT".equals(c.get("status"))) {
            throw bad("Only draft campaigns can be deleted. Cancel it instead.");
        }
        jdbc.update("delete from campaigns where id = ? and organization_id = ?", id, orgId);
    }

    // =========================================================
    // AUDIENCE + ESTIMATE
    // =========================================================

    /** Counts and estimated cost for an audience (used live by the wizard). */
    public Map<String, Object> preview(Long orgId, Long templateId, String audienceType, Audience audience) {
        String type = audienceType(audienceType);
        Audience a = audience == null ? new Audience("OPTED_IN_ONLY", null, null, null, null) : audience;
        String consent = consent(a.consent());

        List<Map<String, Object>> matched = matchAudience(orgId, type, a, null);
        long optedIn = matched.stream().filter(m -> "OPTED_IN".equals(m.get("marketing_status"))).count();
        long unknown = matched.stream().filter(m -> "UNKNOWN".equals(m.get("marketing_status"))).count();
        long optedOut = matched.stream().filter(m -> "OPTED_OUT".equals(m.get("marketing_status"))).count();
        List<Map<String, Object>> eligible = matched.stream().filter(m -> eligible(m, consent)).toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("matched", matched.size());
        out.put("optedIn", optedIn);
        out.put("unknown", unknown);
        out.put("optedOut", optedOut);
        out.put("eligible", eligible.size());
        out.put("excludedUnknown", "OPTED_IN_ONLY".equals(consent) ? unknown : 0);

        String category = templateId == null ? null : templateCategory(orgId, templateId);
        BigDecimal cost = category == null ? BigDecimal.ZERO : estimate(orgId, category,
                eligible.stream().map(m -> (String) m.get("phone_number")).toList());
        out.put("estimatedCost", cost);
        Map<String, Object> wallet = walletService.summary(orgId);
        out.put("walletBalance", wallet.get("balance"));
        out.put("walletCurrency", wallet.get("currency"));
        out.put("walletEnough", walletService.hasRoomFor(orgId, cost));
        return out;
    }

    private BigDecimal estimate(Long orgId, String category, List<String> phones) {
        Map<String, BigDecimal> cache = new HashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        for (String p : phones) {
            String key = p == null ? "" : p.substring(0, Math.min(7, p.length()));
            BigDecimal price = cache.computeIfAbsent(key, k -> {
                WalletService.Rate rate = walletService.resolveRate(orgId, p, category);
                return rate == null || rate.sellPrice() == null ? BigDecimal.ZERO : rate.sellPrice();
            });
            total = total.add(price);
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    private static boolean eligible(Map<String, Object> contact, String consent) {
        String s = Objects.toString(contact.get("marketing_status"), "UNKNOWN");
        if ("OPTED_OUT".equals(s)) {
            return false;
        }
        return "OPTED_IN".equals(s) || "OPTED_IN_AND_UNKNOWN".equals(consent);
    }

    /** Contacts matching the audience (consent not applied yet). */
    private List<Map<String, Object>> matchAudience(Long orgId, String type, Audience a, Long limitToCampaign) {
        StringBuilder sql = new StringBuilder("""
                select c.id, c.phone_number, c.marketing_status from contacts c
                where c.organization_id = ? and c.phone_number is not null and c.phone_number <> ''
                  and (c.status is null or c.status <> 'INACTIVE')""");
        List<Object> args = new ArrayList<>(List.of(orgId));
        switch (type) {
            case "ORDER_FILTER" -> {
                boolean any = false;
                if (a.orderedWithinDays() != null && a.orderedWithinDays() > 0) {
                    sql.append(" and exists (select 1 from orders o where o.organization_id = c.organization_id and o.contact_id = c.id")
                            .append(" and o.status <> 'CANCELLED' and o.created_at >= ?)");
                    args.add(Timestamp.valueOf(LocalDateTime.now().minusDays(a.orderedWithinDays())));
                    any = true;
                }
                if (Boolean.TRUE.equals(a.neverOrdered())) {
                    sql.append(" and not exists (select 1 from orders o where o.organization_id = c.organization_id and o.contact_id = c.id")
                            .append(" and o.status <> 'CANCELLED')");
                    any = true;
                }
                if (a.minTotalSpent() != null && a.minTotalSpent().signum() > 0) {
                    sql.append(" and (select coalesce(sum(o.total_amount), 0) from orders o where o.organization_id = c.organization_id")
                            .append(" and o.contact_id = c.id and o.status <> 'CANCELLED') >= ?");
                    args.add(a.minTotalSpent());
                    any = true;
                }
                if (!any) {
                    throw bad("Choose at least one order filter");
                }
            }
            case "MANUAL", "CSV" -> {
                List<Long> ids = a.contactIds() == null ? List.of() : a.contactIds().stream().filter(Objects::nonNull).distinct().toList();
                if (ids.isEmpty()) {
                    return List.of();
                }
                if (ids.size() > MAX_MANUAL) {
                    throw bad("At most " + MAX_MANUAL + " contacts per campaign");
                }
                sql.append(" and c.id in (").append(String.join(",", Collections.nCopies(ids.size(), "?"))).append(")");
                args.addAll(ids);
            }
            default -> { }
        }
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    // =========================================================
    // LAUNCH / PAUSE / RESUME / CANCEL
    // =========================================================

    /** scheduledAt: ISO date-time with offset (e.g. 2026-12-10T10:00:00+05:30), or null = send now. */
    public Map<String, Object> launch(Long orgId, Long id, String scheduledAt) {
        Map<String, Object> c = get(orgId, id);
        if (!"DRAFT".equals(c.get("status"))) {
            throw bad("This campaign was already launched");
        }
        Map<String, Object> template = jdbc.queryForMap(
                "select status, category from whatsapp_templates where id = ? and organization_id = ?", c.get("templateId"), orgId);
        if (!"APPROVED".equals(template.get("status"))) {
            throw bad("The template is " + template.get("status") + ". Only APPROVED templates can be sent.");
        }
        LocalDateTime when = parseSchedule(scheduledAt);

        Audience a = readAudience((String) c.get("audienceFilterJson"));
        String consent = consent(a.consent());
        List<Map<String, Object>> eligible = matchAudience(orgId, (String) c.get("audienceType"), a, null)
                .stream().filter(m -> eligible(m, consent)).toList();
        if (eligible.isEmpty()) {
            throw bad("No eligible contacts in this audience");
        }
        BigDecimal cost = estimate(orgId, (String) template.get("category"),
                eligible.stream().map(m -> (String) m.get("phone_number")).toList());
        if (!walletService.hasRoomFor(orgId, cost)) {
            throw bad("Wallet balance is too low for this campaign (estimated " + cost.toPlainString() + "). Recharge first.");
        }

        Timestamp now = now();
        tx.executeWithoutResult(s -> {
            int changed = jdbc.update("""
                    update campaigns set status = ?, scheduled_at = ?, started_at = ?, total_targeted = ?, paused_reason = null, updated_at = ?
                    where id = ? and organization_id = ? and status = 'DRAFT'""",
                    when == null ? "RUNNING" : "SCHEDULED", when == null ? null : Timestamp.valueOf(when),
                    when == null ? now : null, eligible.size(), now, id, orgId);
            if (changed == 0) {
                throw bad("This campaign was already launched");
            }
            List<Object[]> batch = new ArrayList<>();
            for (Map<String, Object> m : eligible) {
                batch.add(new Object[]{id, orgId, m.get("id"), m.get("phone_number"), now});
            }
            jdbc.batchUpdate("""
                    insert ignore into campaign_recipients (campaign_id, organization_id, contact_id, phone_number, status, attempts, queued_at)
                    values (?, ?, ?, ?, 'QUEUED', 0, ?)""", batch);
        });
        return get(orgId, id);
    }

    public Map<String, Object> pause(Long orgId, Long id) {
        int n = jdbc.update("""
                update campaigns set status = 'PAUSED', paused_reason = 'Paused by user', updated_at = ?
                where id = ? and organization_id = ? and status in ('RUNNING', 'SCHEDULED')""", now(), id, orgId);
        if (n == 0) {
            throw bad("Only running or scheduled campaigns can be paused");
        }
        return get(orgId, id);
    }

    public Map<String, Object> resume(Long orgId, Long id) {
        Map<String, Object> c = get(orgId, id);
        if (!"PAUSED".equals(c.get("status"))) {
            throw bad("Only paused campaigns can be resumed");
        }
        Object scheduled = c.get("scheduledAt");
        boolean future = scheduled != null && LocalDateTime.parse((String) scheduled).isAfter(LocalDateTime.now());
        jdbc.update("""
                update campaigns set status = ?, paused_reason = null, started_at = coalesce(started_at, ?), updated_at = ?
                where id = ? and organization_id = ?""", future ? "SCHEDULED" : "RUNNING", future ? null : now(), now(), id, orgId);
        return get(orgId, id);
    }

    /**
     * Puts recipients that failed for an account-level or temporary reason back in the queue
     * (e.g. after adding a payment method in Meta). Per-person failures (undeliverable,
     * opted out...) are not retried.
     */
    public Map<String, Object> retryFailed(Long orgId, Long id) {
        Map<String, Object> c = get(orgId, id);
        if (!List.of("RUNNING", "PAUSED", "COMPLETED").contains(c.get("status"))) {
            throw bad("Only running, paused or completed campaigns can retry failed messages");
        }
        List<String> codes = new ArrayList<>(ACCOUNT_ERROR_CODES);
        codes.addAll(RETRYABLE_ERROR_CODES);
        String in = String.join(",", Collections.nCopies(codes.size(), "?"));
        tx.executeWithoutResult(s -> {
            List<Object> args = new ArrayList<>(List.of(id));
            args.addAll(codes);
            int n = jdbc.update("""
                    update campaign_recipients set status = 'QUEUED', attempts = 0, next_attempt_at = null,
                      whatsapp_message_id = null, message_id = null, sent_at = null, delivered_at = null, read_at = null,
                      failed_at = null, error_code = null, error_message = null
                    where campaign_id = ? and status = 'FAILED' and (error_code in (""" + in + ") or error_code like 'HTTP5%')",
                    args.toArray());
            if (n == 0) {
                throw bad("No failed messages that can be retried");
            }
            jdbc.update("""
                    update campaigns set status = 'RUNNING', paused_reason = null, completed_at = null,
                      started_at = coalesce(started_at, ?), updated_at = ? where id = ? and organization_id = ?""",
                    now(), now(), id, orgId);
        });
        return get(orgId, id);
    }

    private long retryableFailedCount(Long id) {
        List<String> codes = new ArrayList<>(ACCOUNT_ERROR_CODES);
        codes.addAll(RETRYABLE_ERROR_CODES);
        List<Object> args = new ArrayList<>(List.of(id));
        args.addAll(codes);
        Long n = jdbc.queryForObject("select count(*) from campaign_recipients where campaign_id = ? and status = 'FAILED' and (error_code in ("
                + String.join(",", Collections.nCopies(codes.size(), "?")) + ") or error_code like 'HTTP5%')", Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    public Map<String, Object> cancel(Long orgId, Long id) {
        Map<String, Object> c = get(orgId, id);
        if (!List.of("RUNNING", "SCHEDULED", "PAUSED").contains(c.get("status"))) {
            throw bad("Only running, scheduled or paused campaigns can be cancelled");
        }
        tx.executeWithoutResult(s -> {
            jdbc.update("update campaigns set status = 'CANCELLED', completed_at = ?, updated_at = ? where id = ? and organization_id = ?",
                    now(), now(), id, orgId);
            jdbc.update("update campaign_recipients set status = 'CANCELLED' where campaign_id = ? and status = 'QUEUED'", id);
        });
        return get(orgId, id);
    }

    // =========================================================
    // CSV IMPORT
    // =========================================================

    /**
     * CSV with a header row. Columns (any order, case-insensitive): phone (required), name, opt_in (yes/true/1).
     * Numbers without a country code get defaultCountryCode. Creates missing contacts, updates names,
     * records opt-in (source CSV_IMPORT) when the opt_in column says yes. Returns the contact ids.
     */
    public Map<String, Object> importCsv(Long orgId, String csv, String defaultCountryCode, String consentNote) {
        if (csv == null || csv.isBlank()) {
            throw bad("The file is empty");
        }
        List<List<String>> rows = parseCsv(csv);
        if (rows.size() < 2) {
            throw bad("The file needs a header row and at least one number");
        }
        if (rows.size() - 1 > MAX_CSV_ROWS) {
            throw bad("At most " + MAX_CSV_ROWS + " rows per file");
        }
        List<String> header = rows.get(0).stream().map(h -> h.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s-]+", "_")).toList();
        int phoneCol = indexOf(header, "phone", "phone_number", "mobile", "number", "whatsapp");
        int nameCol = indexOf(header, "name", "full_name", "customer_name");
        int optCol = indexOf(header, "opt_in", "optin", "consent", "marketing_opt_in");
        if (phoneCol < 0) {
            throw bad("No phone column found. Name the column \"phone\".");
        }
        String cc = defaultCountryCode == null ? null : defaultCountryCode.replaceAll("\\D", "");

        Set<Long> ids = new LinkedHashSet<>();
        int created = 0, invalid = 0, optedIn = 0, duplicates = 0;
        Set<String> seen = new HashSet<>();
        Timestamp now = now();
        for (int i = 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            String raw = phoneCol < row.size() ? row.get(phoneCol) : "";
            String phone = PhoneNumberUtil.normalize(raw, cc);
            if (phone == null) {
                if (!raw.isBlank()) {
                    invalid++;
                }
                continue;
            }
            if (!seen.add(phone)) {
                duplicates++;
                continue;
            }
            String name = nameCol >= 0 && nameCol < row.size() ? row.get(nameCol).trim() : "";
            List<Long> existing = jdbc.queryForList(
                    "select id from contacts where organization_id = ? and phone_number = ? order by id limit 1", Long.class, orgId, phone);
            Long contactId;
            if (existing.isEmpty()) {
                jdbc.update("""
                        insert into contacts (organization_id, name, phone_number, status, source, marketing_status, total_orders, total_spent, created_at, updated_at)
                        values (?, ?, ?, 'ACTIVE', 'CSV_IMPORT', 'UNKNOWN', 0, 0, ?, ?)""",
                        orgId, name.isBlank() ? phone : truncate(name, 255), phone, now, now);
                contactId = jdbc.queryForObject(
                        "select id from contacts where organization_id = ? and phone_number = ? order by id desc limit 1", Long.class, orgId, phone);
                created++;
            } else {
                contactId = existing.get(0);
                if (!name.isBlank()) {
                    jdbc.update("""
                            update contacts set name = ?, updated_at = ? where id = ? and (name is null or name = '' or name = phone_number)""",
                            truncate(name, 255), now, contactId);
                }
            }
            ids.add(contactId);
            if (optCol >= 0 && optCol < row.size() && isYes(row.get(optCol))) {
                consentService.change(orgId, contactId, MarketingConsentStatus.OPTED_IN, ConsentSource.CSV_IMPORT,
                        consentNote == null || consentNote.isBlank() ? "CSV import" : "CSV import: " + consentNote.trim(), null, null);
                optedIn++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contactIds", new ArrayList<>(ids));
        m.put("valid", ids.size());
        m.put("created", created);
        m.put("invalid", invalid);
        m.put("duplicates", duplicates);
        m.put("optedIn", optedIn);
        return m;
    }

    /** Manual picker: contacts with consent status, searchable. */
    public List<Map<String, Object>> contactsForPicker(Long orgId, String search) {
        String q = search == null ? "" : search.trim();
        return jdbc.query("""
                select id, name, phone_number, marketing_status from contacts
                where organization_id = ? and (status is null or status <> 'INACTIVE')
                  and (? = '' or name like ? or phone_number like ?)
                order by name limit 500""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("name", rs.getString("name"));
            m.put("phoneNumber", rs.getString("phone_number"));
            m.put("marketingStatus", rs.getString("marketing_status"));
            return m;
        }, orgId, q, "%" + q + "%", "%" + q.replaceAll("\\D", "") + "%");
    }

    // =========================================================
    // STATUS WEBHOOK (per recipient)
    // =========================================================

    /** Updates the recipient row for a WhatsApp message id. Returns true when it was a campaign message. */
    public boolean applyStatus(Long orgId, JsonNode status) {
        String wamid = status.path("id").asText("");
        String s = status.path("status").asText("").toUpperCase(Locale.ROOT);
        if (wamid.isBlank() || s.isBlank()) {
            return false;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, contact_id, status from campaign_recipients where whatsapp_message_id = ? and organization_id = ?", wamid, orgId);
        if (rows.isEmpty()) {
            return false;
        }
        Long rid = ((Number) rows.get(0).get("id")).longValue();
        Long contactId = ((Number) rows.get(0).get("contact_id")).longValue();
        Timestamp at = epoch(status.path("timestamp").asLong(0));
        switch (s) {
            case "SENT" -> jdbc.update("update campaign_recipients set sent_at = coalesce(sent_at, ?) where id = ?", at, rid);
            case "DELIVERED" -> jdbc.update("""
                    update campaign_recipients set delivered_at = coalesce(delivered_at, ?),
                      status = case when status = 'READ' then 'READ' else 'DELIVERED' end where id = ?""", at, rid);
            case "READ" -> jdbc.update("""
                    update campaign_recipients set read_at = coalesce(read_at, ?), delivered_at = coalesce(delivered_at, ?),
                      status = 'READ' where id = ?""", at, at, rid);
            case "FAILED" -> {
                JsonNode err = status.path("errors").path(0);
                String code = err.path("code").asText("");
                String message = err.path("error_data").path("details").asText(err.path("title").asText(err.path("message").asText("")));
                jdbc.update("""
                        update campaign_recipients set status = 'FAILED', failed_at = ?, error_code = ?, error_message = ? where id = ?""",
                        at, truncate(code, 30), truncate(message, 1000), rid);
                if ("131050".equals(code)) {
                    consentService.change(orgId, contactId, MarketingConsentStatus.OPTED_OUT, ConsentSource.META_131050,
                            "Meta 131050: customer stopped marketing messages", wamid + ":131050", null);
                }
                // Account-level problem (e.g. 131042 no payment method): stop the rest of the campaign.
                if (ACCOUNT_ERROR_CODES.contains(code)) {
                    jdbc.update("""
                            update campaigns c join campaign_recipients r on r.campaign_id = c.id
                            set c.status = 'PAUSED', c.paused_reason = ?, c.updated_at = ?
                            where r.id = ? and c.status = 'RUNNING'""",
                            truncate("Meta: " + message + " (code " + code + "). Fix it, then use Retry failed.", 500), now(), rid);
                }
            }
            default -> { }
        }
        return true;
    }

    // =========================================================
    // VALIDATION
    // =========================================================

    private record Validated(String name, String description, String parametersJson, String headerMediaUrl,
                             String audienceType, String audienceJson) {
    }

    private Validated validate(Long orgId, SaveRequest r) {
        if (r == null) {
            throw bad("Nothing to save");
        }
        String name = r.name() == null ? "" : r.name().trim();
        if (name.isEmpty() || name.length() > 150) {
            throw bad("Campaign name is required (max 150 characters)");
        }
        if (r.templateId() == null) {
            throw bad("Choose a template");
        }
        List<Map<String, Object>> t = jdbc.queryForList(
                "select header_format, body_param_count, components, status from whatsapp_templates where id = ? and organization_id = ?",
                r.templateId(), orgId);
        if (t.isEmpty()) {
            throw bad("Template not found");
        }
        String headerFormat = Objects.toString(t.get(0).get("header_format"), "");
        int bodyCount = ((Number) t.get(0).get("body_param_count")).intValue();
        JsonNode components = readJson(Objects.toString(t.get(0).get("components"), "[]"));

        Parameters p = r.parameters() == null ? new Parameters(List.of(), null, List.of()) : r.parameters();
        List<ParamValue> body = p.body() == null ? List.of() : p.body();
        if (body.size() < bodyCount) {
            throw bad("Fill in all " + bodyCount + " variables");
        }
        for (int i = 0; i < bodyCount; i++) {
            checkParam(body.get(i), "Variable {{" + (i + 1) + "}}");
        }
        if ("TEXT".equals(headerFormat) && headerHasVariable(components)) {
            checkParam(p.header(), "Header variable");
        }
        String media = r.headerMediaUrl() == null ? null : r.headerMediaUrl().trim();
        if ("IMAGE".equals(headerFormat) || "VIDEO".equals(headerFormat) || "DOCUMENT".equals(headerFormat)) {
            if (media == null || !media.startsWith("https://")) {
                throw bad("Upload the " + headerFormat.toLowerCase(Locale.ROOT) + " to send in the header");
            }
        } else {
            media = null;
        }
        for (Integer idx : urlButtonsWithVariable(components)) {
            ParamValue bv = (p.buttons() == null ? List.<ParamValue>of() : p.buttons()).stream()
                    .filter(b -> b != null && Objects.equals(b.index(), idx)).findFirst().orElse(null);
            checkParam(bv, "Website button variable");
        }

        String type = audienceType(r.audienceType());
        Audience a = r.audience() == null ? new Audience("OPTED_IN_ONLY", null, null, null, null) : r.audience();
        Audience clean = new Audience(consent(a.consent()), a.orderedWithinDays(), a.neverOrdered(), a.minTotalSpent(),
                ("MANUAL".equals(type) || "CSV".equals(type)) ? (a.contactIds() == null ? List.of() : a.contactIds()) : null);
        if (("MANUAL".equals(type) || "CSV".equals(type)) && clean.contactIds().isEmpty()) {
            throw bad("Choose at least one contact");
        }
        if ("ORDER_FILTER".equals(type)) {
            matchAudience(orgId, type, clean, null); // validates the filters
        }
        try {
            return new Validated(name, r.description() == null || r.description().isBlank() ? null : truncate(r.description().trim(), 500),
                    objectMapper.writeValueAsString(p), media, type, objectMapper.writeValueAsString(clean));
        } catch (Exception e) {
            throw bad("Invalid campaign data");
        }
    }

    private static void checkParam(ParamValue v, String label) {
        if (v == null || v.source() == null) {
            throw bad(label + ": choose a contact field or type a text");
        }
        String src = v.source().toUpperCase(Locale.ROOT);
        if ("TEXT".equals(src)) {
            if (v.value() == null || v.value().isBlank()) {
                throw bad(label + ": text is empty");
            }
        } else if ("FIELD".equals(src)) {
            if (!FIELDS.contains(v.field())) {
                throw bad(label + ": unknown contact field");
            }
            if (v.fallback() == null || v.fallback().isBlank()) {
                throw bad(label + ": add a fallback text for contacts without this value");
            }
        } else {
            throw bad(label + ": source must be FIELD or TEXT");
        }
    }

    static boolean headerHasVariable(JsonNode components) {
        for (JsonNode c : components) {
            if ("HEADER".equalsIgnoreCase(c.path("type").asText()) && c.path("text").asText("").contains("{{")) {
                return true;
            }
        }
        return false;
    }

    /** Positions (0-based, Meta's index) of website buttons whose URL has a variable. */
    static List<Integer> urlButtonsWithVariable(JsonNode components) {
        List<Integer> out = new ArrayList<>();
        for (JsonNode c : components) {
            if ("BUTTONS".equalsIgnoreCase(c.path("type").asText())) {
                int i = 0;
                for (JsonNode b : c.path("buttons")) {
                    if ("URL".equalsIgnoreCase(b.path("type").asText()) && b.path("url").asText("").contains("{{")) {
                        out.add(i);
                    }
                    i++;
                }
            }
        }
        return out;
    }

    // =========================================================
    // HELPERS
    // =========================================================

    private Map<String, Object> campaignRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("name", rs.getString("name"));
        m.put("description", rs.getString("description"));
        m.put("templateId", rs.getLong("template_id"));
        m.put("templateName", rs.getString("template_name"));
        m.put("templateCategory", rs.getString("template_category"));
        m.put("parameters", toPlain(rs.getString("parameter_values")));
        m.put("headerMediaUrl", rs.getString("header_media_url"));
        m.put("audienceType", rs.getString("audience_type"));
        m.put("audience", toPlain(rs.getString("audience_filter")));
        m.put("audienceFilterJson", rs.getString("audience_filter"));
        m.put("status", rs.getString("status"));
        m.put("scheduledAt", ts(rs.getTimestamp("scheduled_at")));
        m.put("startedAt", ts(rs.getTimestamp("started_at")));
        m.put("completedAt", ts(rs.getTimestamp("completed_at")));
        m.put("pausedReason", rs.getString("paused_reason"));
        m.put("totalTargeted", rs.getInt("total_targeted"));
        m.put("createdAt", ts(rs.getTimestamp("created_at")));
        return m;
    }

    /** JSON text -> plain Java maps/lists (safe for the HTTP layer's Jackson version). */
    private Object toPlain(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    Audience readAudience(String json) {
        try {
            return json == null ? new Audience("OPTED_IN_ONLY", null, null, null, null) : objectMapper.readValue(json, Audience.class);
        } catch (Exception e) {
            throw bad("Saved audience is invalid; edit the campaign");
        }
    }

    private JsonNode readJson(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            return objectMapper.createArrayNode();
        }
    }

    private String templateCategory(Long orgId, Long templateId) {
        List<String> r = jdbc.queryForList("select category from whatsapp_templates where id = ? and organization_id = ?",
                String.class, templateId, orgId);
        return r.isEmpty() ? null : r.get(0);
    }

    private static String audienceType(String v) {
        String t = v == null ? "" : v.trim().toUpperCase(Locale.ROOT);
        if (!AUDIENCES.contains(t)) {
            throw bad("Audience must be ALL_ELIGIBLE, ORDER_FILTER, MANUAL or CSV");
        }
        return t;
    }

    private static String consent(String v) {
        String c = v == null ? "" : v.trim().toUpperCase(Locale.ROOT);
        return "OPTED_IN_AND_UNKNOWN".equals(c) ? c : "OPTED_IN_ONLY";
    }

    private static LocalDateTime parseSchedule(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            LocalDateTime utc = OffsetDateTime.parse(v.trim()).atZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
            LocalDateTime serverNow = LocalDateTime.now(ZoneOffset.UTC);
            if (utc.isBefore(serverNow.plusMinutes(1))) {
                return null; // in the past or within a minute: send now
            }
            return utc.atZone(ZoneOffset.UTC).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        } catch (DateTimeException e) {
            throw bad("Schedule time must be an ISO date-time with offset, e.g. 2026-12-10T10:00:00+05:30");
        }
    }

    private static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new StringReader(text.startsWith("﻿") ? text.substring(1) : text))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> cells = new ArrayList<>();
                StringBuilder cur = new StringBuilder();
                boolean quoted = false;
                for (int i = 0; i < line.length(); i++) {
                    char ch = line.charAt(i);
                    if (quoted) {
                        if (ch == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                            cur.append('"');
                            i++;
                        } else if (ch == '"') {
                            quoted = false;
                        } else {
                            cur.append(ch);
                        }
                    } else if (ch == '"') {
                        quoted = true;
                    } else if (ch == ',' || ch == ';' || ch == '\t') {
                        cells.add(cur.toString());
                        cur.setLength(0);
                    } else {
                        cur.append(ch);
                    }
                }
                cells.add(cur.toString());
                rows.add(cells);
            }
        } catch (Exception e) {
            throw bad("Could not read the CSV file");
        }
        return rows;
    }

    private static int indexOf(List<String> header, String... names) {
        for (String n : names) {
            int i = header.indexOf(n);
            if (i >= 0) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isYes(String v) {
        String s = v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
        return s.equals("yes") || s.equals("y") || s.equals("true") || s.equals("1") || s.equals("opted_in") || s.equals("opt_in");
    }

    private static Timestamp epoch(long seconds) {
        return seconds > 0
                ? Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), ZoneId.systemDefault()))
                : now();
    }

    private static String ts(Timestamp t) {
        return t == null ? null : t.toLocalDateTime().toString();
    }

    private static String truncate(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }

    private static Timestamp now() {
        return Timestamp.valueOf(LocalDateTime.now());
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
