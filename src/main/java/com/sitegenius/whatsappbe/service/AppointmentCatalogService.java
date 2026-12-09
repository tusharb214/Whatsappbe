package com.sitegenius.whatsappbe.service;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/**
 * Appointment setup of one organization: settings, services, staff (with the services
 * they do), working hours and time off. Every value is the organization's own choice;
 * nothing is pre-filled. Booking is only possible once settings are saved.
 */
@Service
public class AppointmentCatalogService {

    public static final String MODE_STAFF = "STAFF";
    public static final String MODE_SHARED = "SHARED";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public AppointmentCatalogService(JdbcTemplate jdbc, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tm);
    }

    // =========================================================
    // SETTINGS
    // =========================================================

    public record Settings(String calendarMode, String timezone, String currency, Integer slotIntervalMinutes, Integer minNoticeMinutes,
                           Integer maxDaysAhead, Boolean autoConfirm, String bookingKeywords, String welcomeText,
                           Boolean confirmationEnabled, String confirmationText, String pendingText,
                           Boolean allowCancel, Integer cancelCutoffHours, Boolean allowReschedule,
                           Integer rescheduleCutoffHours) {
    }

    /** Saved settings, or null when the organization has not set up appointments yet. */
    public Settings settings(Long orgId) {
        List<Settings> rows = jdbc.query("select * from appointment_settings where organization_id = ?", (rs, i) -> new Settings(
                rs.getString("calendar_mode"), rs.getString("timezone"), rs.getString("currency"), rs.getInt("slot_interval_minutes"),
                rs.getInt("min_notice_minutes"), rs.getInt("max_days_ahead"), rs.getBoolean("auto_confirm"),
                rs.getString("booking_keywords"), rs.getString("welcome_text"), rs.getBoolean("confirmation_enabled"),
                rs.getString("confirmation_text"), rs.getString("pending_text"), rs.getBoolean("allow_cancel"),
                rs.getInt("cancel_cutoff_hours"), rs.getBoolean("allow_reschedule"), rs.getInt("reschedule_cutoff_hours")), orgId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Settings requireSettings(Long orgId) {
        Settings s = settings(orgId);
        if (s == null) {
            throw bad("Set up appointments first (Appointments, Settings)");
        }
        return s;
    }

    /** "₹500" for INR, otherwise "USD 20"; plain number when no currency is set. */
    public static String money(Object amount, Settings s) {
        if (amount == null) {
            return "";
        }
        String n = new BigDecimal(String.valueOf(amount)).stripTrailingZeros().toPlainString();
        String c = s == null ? null : s.currency();
        if (c == null) {
            return n;
        }
        try {
            String symbol = java.util.Currency.getInstance(c).getSymbol(Locale.forLanguageTag("en-IN"));
            return symbol.length() <= 2 ? symbol + n : c + " " + n;
        } catch (Exception e) {
            return c + " " + n;
        }
    }

    public ZoneId zone(Settings s) {
        return ZoneId.of(s.timezone());
    }

    public Settings saveSettings(Long orgId, Settings r) {
        if (r == null) {
            throw bad("Nothing to save");
        }
        String mode = upper(r.calendarMode());
        if (!MODE_STAFF.equals(mode) && !MODE_SHARED.equals(mode)) {
            throw bad("Calendar type must be STAFF or SHARED");
        }
        String tz = r.timezone() == null ? "" : r.timezone().trim();
        try {
            ZoneId.of(tz);
        } catch (Exception e) {
            throw bad("Choose a valid time zone, e.g. Asia/Kolkata");
        }
        String currency = r.currency() == null || r.currency().isBlank() ? null : r.currency().trim().toUpperCase(Locale.ROOT);
        if (currency != null && !currency.matches("^[A-Z]{3}$")) {
            throw bad("Currency must be a 3-letter code like INR");
        }
        int interval = range(r.slotIntervalMinutes(), 5, 480, "Slot interval (minutes)");
        int notice = r.minNoticeMinutes() == null ? 0 : range(r.minNoticeMinutes(), 0, 60 * 24 * 30, "Minimum notice (minutes)");
        int ahead = range(r.maxDaysAhead(), 1, 365, "Days ahead customers can book");
        int cancelCut = r.cancelCutoffHours() == null ? 0 : range(r.cancelCutoffHours(), 0, 24 * 30, "Cancel cut-off (hours)");
        int reschCut = r.rescheduleCutoffHours() == null ? 0 : range(r.rescheduleCutoffHours(), 0, 24 * 30, "Reschedule cut-off (hours)");
        jdbc.update("""
                insert into appointment_settings (organization_id, calendar_mode, timezone, currency, slot_interval_minutes, min_notice_minutes,
                  max_days_ahead, auto_confirm, booking_keywords, welcome_text, confirmation_enabled, confirmation_text, pending_text,
                  allow_cancel, cancel_cutoff_hours, allow_reschedule, reschedule_cutoff_hours, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on duplicate key update calendar_mode = values(calendar_mode), timezone = values(timezone), currency = values(currency),
                  slot_interval_minutes = values(slot_interval_minutes), min_notice_minutes = values(min_notice_minutes),
                  max_days_ahead = values(max_days_ahead), auto_confirm = values(auto_confirm),
                  booking_keywords = values(booking_keywords), welcome_text = values(welcome_text),
                  confirmation_enabled = values(confirmation_enabled), confirmation_text = values(confirmation_text),
                  pending_text = values(pending_text), allow_cancel = values(allow_cancel),
                  cancel_cutoff_hours = values(cancel_cutoff_hours), allow_reschedule = values(allow_reschedule),
                  reschedule_cutoff_hours = values(reschedule_cutoff_hours), updated_at = values(created_at)""",
                orgId, mode, tz, currency, interval, notice, ahead, bool(r.autoConfirm()), text(r.bookingKeywords(), 500),
                text(r.welcomeText(), 1000), bool(r.confirmationEnabled()), text(r.confirmationText(), 1000),
                text(r.pendingText(), 1000), bool(r.allowCancel()), cancelCut, bool(r.allowReschedule()), reschCut, now());
        return settings(orgId);
    }

    /** Booking keywords of the organization (lower-case), empty when not set. */
    public Set<String> keywords(Settings s) {
        Set<String> out = new LinkedHashSet<>();
        if (s == null || s.bookingKeywords() == null) {
            return out;
        }
        for (String k : s.bookingKeywords().split("[,\\n]")) {
            String n = k.trim().toLowerCase(Locale.ROOT);
            if (!n.isEmpty()) {
                out.add(n);
            }
        }
        return out;
    }

    // =========================================================
    // SERVICES
    // =========================================================

    public record ServiceRequest(String name, String description, Integer durationMinutes, Integer bufferMinutes,
                                 BigDecimal price, Integer capacity, Boolean active, Integer sortOrder) {
    }

    public List<Map<String, Object>> services(Long orgId, boolean activeOnly) {
        return jdbc.query("select * from appointment_services where organization_id = ?" + (activeOnly ? " and active = 1" : "")
                + " order by sort_order, name", (rs, i) -> serviceRow(rs), orgId);
    }

    public Map<String, Object> service(Long orgId, Long id) {
        List<Map<String, Object>> r = jdbc.query("select * from appointment_services where organization_id = ? and id = ?",
                (rs, i) -> serviceRow(rs), orgId, id);
        if (r.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Service not found");
        }
        return r.get(0);
    }

    public List<Map<String, Object>> saveService(Long orgId, Long id, ServiceRequest r) {
        String name = required(r.name(), "Service name", 150);
        int duration = range(r.durationMinutes(), 5, 24 * 60, "Duration (minutes)");
        int buffer = r.bufferMinutes() == null ? 0 : range(r.bufferMinutes(), 0, 480, "Buffer (minutes)");
        if (r.price() != null && r.price().signum() < 0) {
            throw bad("Price cannot be negative");
        }
        Integer capacity = r.capacity() == null ? null : range(r.capacity(), 1, 1000, "Bookings at the same time");
        if (id == null) {
            jdbc.update("""
                    insert into appointment_services (organization_id, name, description, duration_minutes, buffer_minutes, price,
                      capacity, active, sort_order, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    orgId, name, text(r.description(), 500), duration, buffer, r.price(), capacity,
                    r.active() == null || r.active(), r.sortOrder() == null ? 0 : r.sortOrder(), now());
        } else {
            service(orgId, id);
            jdbc.update("""
                    update appointment_services set name = ?, description = ?, duration_minutes = ?, buffer_minutes = ?, price = ?,
                      capacity = ?, active = ?, sort_order = ?, updated_at = ? where id = ? and organization_id = ?""",
                    name, text(r.description(), 500), duration, buffer, r.price(), capacity,
                    r.active() == null || r.active(), r.sortOrder() == null ? 0 : r.sortOrder(), now(), id, orgId);
        }
        return services(orgId, false);
    }

    public List<Map<String, Object>> deleteService(Long orgId, Long id) {
        service(orgId, id);
        Integer used = jdbc.queryForObject("select count(*) from appointments where service_id = ?", Integer.class, id);
        if (used != null && used > 0) {
            jdbc.update("update appointment_services set active = 0, updated_at = ? where id = ?", now(), id);
        } else {
            jdbc.update("delete from appointment_services where id = ? and organization_id = ?", id, orgId);
        }
        return services(orgId, false);
    }

    private Map<String, Object> serviceRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("name", rs.getString("name"));
        m.put("description", rs.getString("description"));
        m.put("durationMinutes", rs.getInt("duration_minutes"));
        m.put("bufferMinutes", rs.getInt("buffer_minutes"));
        m.put("price", rs.getBigDecimal("price"));
        m.put("capacity", rs.getObject("capacity") == null ? null : rs.getInt("capacity"));
        m.put("active", rs.getBoolean("active"));
        m.put("sortOrder", rs.getInt("sort_order"));
        return m;
    }

    // =========================================================
    // STAFF
    // =========================================================

    public record StaffRequest(String name, String phone, String email, Long userId, Boolean active, Integer sortOrder,
                               List<Long> serviceIds) {
    }

    public List<Map<String, Object>> staff(Long orgId, boolean activeOnly) {
        Map<Long, List<Long>> links = new HashMap<>();
        jdbc.query("""
                select ss.staff_id, ss.service_id from appointment_staff_services ss
                join appointment_staff s on s.id = ss.staff_id where s.organization_id = ?""",
                rs -> { links.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getLong(2)); }, orgId);
        return jdbc.query("select * from appointment_staff where organization_id = ?" + (activeOnly ? " and active = 1" : "")
                + " order by sort_order, name", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            long id = rs.getLong("id");
            m.put("id", id);
            m.put("name", rs.getString("name"));
            m.put("phone", rs.getString("phone"));
            m.put("email", rs.getString("email"));
            m.put("userId", rs.getObject("user_id") == null ? null : rs.getLong("user_id"));
            m.put("active", rs.getBoolean("active"));
            m.put("sortOrder", rs.getInt("sort_order"));
            m.put("serviceIds", links.getOrDefault(id, List.of()));
            return m;
        }, orgId);
    }

    public Map<String, Object> staffMember(Long orgId, Long id) {
        return staff(orgId, false).stream().filter(s -> id.equals(s.get("id"))).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Staff member not found"));
    }

    public List<Map<String, Object>> saveStaff(Long orgId, Long id, StaffRequest r) {
        String name = required(r.name(), "Name", 150);
        if (r.userId() != null) {
            Integer ok = jdbc.queryForObject("select count(*) from users where id = ? and organization_id = ?", Integer.class, r.userId(), orgId);
            if (ok == null || ok == 0) {
                throw bad("That login does not belong to this organization");
            }
        }
        List<Long> serviceIds = r.serviceIds() == null ? List.of() : r.serviceIds().stream().filter(Objects::nonNull).distinct().toList();
        for (Long sid : serviceIds) {
            service(orgId, sid);
        }
        tx.executeWithoutResult(s -> {
            Long staffId = id;
            if (staffId == null) {
                org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                jdbc.update(con -> {
                    java.sql.PreparedStatement ps = con.prepareStatement("""
                            insert into appointment_staff (organization_id, name, phone, email, user_id, active, sort_order, created_at)
                            values (?, ?, ?, ?, ?, ?, ?, ?)""", java.sql.Statement.RETURN_GENERATED_KEYS);
                    ps.setLong(1, orgId);
                    ps.setString(2, name);
                    ps.setString(3, text(r.phone(), 30));
                    ps.setString(4, text(r.email(), 190));
                    ps.setObject(5, r.userId());
                    ps.setBoolean(6, r.active() == null || r.active());
                    ps.setInt(7, r.sortOrder() == null ? 0 : r.sortOrder());
                    ps.setTimestamp(8, now());
                    return ps;
                }, keys);
                staffId = keys.getKey().longValue();
            } else {
                staffMember(orgId, staffId);
                jdbc.update("""
                        update appointment_staff set name = ?, phone = ?, email = ?, user_id = ?, active = ?, sort_order = ?, updated_at = ?
                        where id = ? and organization_id = ?""",
                        name, text(r.phone(), 30), text(r.email(), 190), r.userId(), r.active() == null || r.active(),
                        r.sortOrder() == null ? 0 : r.sortOrder(), now(), staffId, orgId);
                jdbc.update("delete from appointment_staff_services where staff_id = ?", staffId);
            }
            for (Long sid : serviceIds) {
                jdbc.update("insert into appointment_staff_services (staff_id, service_id) values (?, ?)", staffId, sid);
            }
        });
        return staff(orgId, false);
    }

    public List<Map<String, Object>> deleteStaff(Long orgId, Long id) {
        staffMember(orgId, id);
        Integer used = jdbc.queryForObject("select count(*) from appointments where staff_id = ?", Integer.class, id);
        if (used != null && used > 0) {
            jdbc.update("update appointment_staff set active = 0, updated_at = ? where id = ?", now(), id);
        } else {
            jdbc.update("delete from appointment_staff where id = ? and organization_id = ?", id, orgId);
        }
        return staff(orgId, false);
    }

    // =========================================================
    // WORKING HOURS (staffId null = business hours)
    // =========================================================

    public record HoursRow(Integer dayOfWeek, String startTime, String endTime) {
    }

    public record Interval(LocalTime start, LocalTime end) {
    }

    public List<Map<String, Object>> hours(Long orgId, Long staffId) {
        if (staffId != null) {
            staffMember(orgId, staffId);
        }
        return jdbc.query("""
                select day_of_week, start_time, end_time from appointment_working_hours
                where organization_id = ? and staff_id <=> ? order by day_of_week, start_time""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dayOfWeek", rs.getInt(1));
            m.put("startTime", rs.getTime(2).toLocalTime().toString());
            m.put("endTime", rs.getTime(3).toLocalTime().toString());
            return m;
        }, orgId, staffId);
    }

    public List<Map<String, Object>> saveHours(Long orgId, Long staffId, List<HoursRow> rows) {
        if (staffId != null) {
            staffMember(orgId, staffId);
        }
        List<HoursRow> list = rows == null ? List.of() : rows;
        Map<Integer, List<Interval>> byDay = new HashMap<>();
        for (HoursRow h : list) {
            int d = range(h.dayOfWeek(), 1, 7, "Day");
            LocalTime a, b;
            try {
                a = LocalTime.parse(h.startTime());
                b = LocalTime.parse(h.endTime());
            } catch (Exception e) {
                throw bad("Times must be like 09:00");
            }
            if (!b.isAfter(a)) {
                throw bad("End time must be after start time (" + DayOfWeek.of(d) + ")");
            }
            for (Interval other : byDay.getOrDefault(d, List.of())) {
                if (a.isBefore(other.end()) && other.start().isBefore(b)) {
                    throw bad("Times overlap on " + DayOfWeek.of(d));
                }
            }
            byDay.computeIfAbsent(d, k -> new ArrayList<>()).add(new Interval(a, b));
        }
        tx.executeWithoutResult(s -> {
            jdbc.update("delete from appointment_working_hours where organization_id = ? and staff_id <=> ?", orgId, staffId);
            byDay.forEach((d, intervals) -> intervals.forEach(iv -> jdbc.update("""
                    insert into appointment_working_hours (organization_id, staff_id, day_of_week, start_time, end_time)
                    values (?, ?, ?, ?, ?)""", orgId, staffId, d, Time.valueOf(iv.start()), Time.valueOf(iv.end()))));
        });
        return hours(orgId, staffId);
    }

    /** Working intervals for one weekday (business-local clock times). */
    public List<Interval> intervals(Long orgId, Long staffId, DayOfWeek day) {
        return jdbc.query("""
                select start_time, end_time from appointment_working_hours
                where organization_id = ? and staff_id <=> ? and day_of_week = ? order by start_time""",
                (rs, i) -> new Interval(rs.getTime(1).toLocalTime(), rs.getTime(2).toLocalTime()), orgId, staffId, day.getValue());
    }

    // =========================================================
    // TIME OFF (staffId null = whole business closed)
    // =========================================================

    public record TimeOffRequest(Long staffId, String startAt, String endAt, String reason) {
    }

    public List<Map<String, Object>> timeOff(Long orgId) {
        Settings s = settings(orgId);
        ZoneId zone = s == null ? ZoneOffset.UTC : zone(s);
        return jdbc.query("""
                select t.*, st.name as staff_name from appointment_time_off t
                left join appointment_staff st on st.id = t.staff_id
                where t.organization_id = ? and t.end_at >= ? order by t.start_at""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("staffId", rs.getObject("staff_id") == null ? null : rs.getLong("staff_id"));
            m.put("staffName", rs.getString("staff_name"));
            m.put("startAt", iso(rs.getTimestamp("start_at"), zone));
            m.put("endAt", iso(rs.getTimestamp("end_at"), zone));
            m.put("reason", rs.getString("reason"));
            return m;
        }, orgId, Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC).minusDays(1)));
    }

    public List<Map<String, Object>> addTimeOff(Long orgId, TimeOffRequest r) {
        Settings s = requireSettings(orgId);
        if (r.staffId() != null) {
            staffMember(orgId, r.staffId());
        }
        LocalDateTime a = toUtc(r.startAt(), zone(s), "Start");
        LocalDateTime b = toUtc(r.endAt(), zone(s), "End");
        if (!b.isAfter(a)) {
            throw bad("End must be after start");
        }
        jdbc.update("""
                insert into appointment_time_off (organization_id, staff_id, start_at, end_at, reason, created_at)
                values (?, ?, ?, ?, ?, ?)""", orgId, r.staffId(), Timestamp.valueOf(a), Timestamp.valueOf(b), text(r.reason(), 255), now());
        return timeOff(orgId);
    }

    public List<Map<String, Object>> deleteTimeOff(Long orgId, Long id) {
        jdbc.update("delete from appointment_time_off where id = ? and organization_id = ?", id, orgId);
        return timeOff(orgId);
    }

    /** Time-off ranges (UTC) touching [from, to) for a staff member, including whole-business closures. */
    public List<LocalDateTime[]> timeOffRanges(Long orgId, Long staffId, LocalDateTime fromUtc, LocalDateTime toUtc) {
        return jdbc.query("""
                select start_at, end_at from appointment_time_off
                where organization_id = ? and (staff_id is null or staff_id <=> ?) and start_at < ? and end_at > ?""",
                (rs, i) -> new LocalDateTime[]{rs.getTimestamp(1).toLocalDateTime(), rs.getTimestamp(2).toLocalDateTime()},
                orgId, staffId, Timestamp.valueOf(toUtc), Timestamp.valueOf(fromUtc));
    }

    /** Dashboard logins of the organization (to link a staff member). */
    public List<Map<String, Object>> organizationUsers(Long orgId) {
        return jdbc.query("select id, name, email from users where organization_id = ? order by name", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("name", rs.getString("name"));
            m.put("email", rs.getString("email"));
            return m;
        }, orgId);
    }

    // =========================================================
    // HELPERS (shared with the other appointment services)
    // =========================================================

    /** "2026-12-10T10:00:00+05:30" (or with Z) -> UTC LocalDateTime. A value without offset is read in the business zone. */
    public static LocalDateTime toUtc(String value, ZoneId zone, String label) {
        if (value == null || value.isBlank()) {
            throw bad(label + " is required");
        }
        try {
            return OffsetDateTime.parse(value.trim()).atZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        } catch (DateTimeException e) {
            try {
                return LocalDateTime.parse(value.trim()).atZone(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
            } catch (DateTimeException e2) {
                throw bad(label + " must be a date and time like 2026-12-10T10:00");
            }
        }
    }

    /** UTC database time -> ISO string with the business offset (browsers show it correctly). */
    public static String iso(Timestamp utc, ZoneId zone) {
        return utc == null ? null : utc.toLocalDateTime().atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toOffsetDateTime().toString();
    }

    public static String iso(LocalDateTime utc, ZoneId zone) {
        return utc == null ? null : utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toOffsetDateTime().toString();
    }

    static int range(Integer v, int min, int max, String label) {
        if (v == null) {
            throw bad(label + " is required");
        }
        if (v < min || v > max) {
            throw bad(label + " must be between " + min + " and " + max);
        }
        return v;
    }

    static String required(String v, String label, int max) {
        if (v == null || v.isBlank()) {
            throw bad(label + " is required");
        }
        String t = v.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    static String text(String v, int max) {
        if (v == null || v.isBlank()) {
            return null;
        }
        String t = v.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    static boolean bool(Boolean b) {
        return Boolean.TRUE.equals(b);
    }

    static String upper(String v) {
        return v == null ? "" : v.trim().toUpperCase(Locale.ROOT);
    }

    static Timestamp now() {
        return Timestamp.valueOf(LocalDateTime.now());
    }

    static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    static boolean isDuplicate(Exception e) {
        return e instanceof DataIntegrityViolationException;
    }
}
