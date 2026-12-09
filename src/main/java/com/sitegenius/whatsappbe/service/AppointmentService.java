package com.sitegenius.whatsappbe.service;

import com.sitegenius.whatsappbe.util.PhoneNumberUtil;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Bookings: create (WhatsApp / dashboard), list, confirm, cancel, reschedule, complete, no-show.
 *
 * Double booking is impossible: the staff member's row (STAFF calendar) or the organization's
 * settings row (SHARED calendar) is locked while the slot is re-checked and saved.
 * WhatsApp messages to the customer follow the organization's settings; if WhatsApp refuses
 * (e.g. customer outside the 24-hour window), the reason is stored on the booking.
 */
@Service
public class AppointmentService {

    public static final String SRC_WHATSAPP = "WHATSAPP";
    public static final String SRC_DASHBOARD = "DASHBOARD";
    private static final char[] CODE = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    private final JdbcTemplate jdbc;
    private final AppointmentCatalogService catalog;
    private final AppointmentAvailabilityService availability;
    private final WhatsAppCloudApiService cloudApi;
    private final TransactionTemplate tx;

    public AppointmentService(JdbcTemplate jdbc, AppointmentCatalogService catalog, AppointmentAvailabilityService availability,
                              WhatsAppCloudApiService cloudApi, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.availability = availability;
        this.cloudApi = cloudApi;
        this.tx = new TransactionTemplate(tm);
    }

    // =========================================================
    // CREATE
    // =========================================================

    /**
     * overrideHours: dashboard staff may book outside the offered slots (walk-ins); the time
     * must still be free. contactId may be null: the contact is found or created by phone.
     */
    public record BookRequest(Long serviceId, Long staffId, String start, String customerName, String customerPhone,
                              Long contactId, String notes, Boolean overrideHours) {
    }

    public Map<String, Object> create(Long orgId, BookRequest r, String source, Long userId) {
        AppointmentCatalogService.Settings s = catalog.requireSettings(orgId);
        ZoneId zone = catalog.zone(s);
        if (r.serviceId() == null) {
            throw AppointmentCatalogService.bad("Choose a service");
        }
        AppointmentAvailabilityService.ServiceInfo svc = availability.serviceInfo(orgId, r.serviceId(), true);
        LocalDateTime startUtc = AppointmentCatalogService.toUtc(r.start(), zone, "Start time");
        boolean override = SRC_DASHBOARD.equals(source) && Boolean.TRUE.equals(r.overrideHours());

        Map<String, Object> contact = contact(orgId, r.contactId(), r.customerPhone(), r.customerName());
        Long staffId = chooseStaff(orgId, s, svc, r.staffId(), startUtc, override, null);

        String status = SRC_DASHBOARD.equals(source) || s.autoConfirm() ? "CONFIRMED" : "PENDING";
        Long id = tx.execute(t -> {
            lock(orgId, s, staffId);
            availability.assertFree(orgId, s.calendarMode(), svc, staffId, startUtc, null);
            for (int attempt = 0; attempt < 5; attempt++) {
                String ref = reference();
                try {
                    org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                    jdbc.update(con -> {
                        java.sql.PreparedStatement ps = con.prepareStatement("""
                                insert into appointments (organization_id, reference_code, contact_id, customer_name, customer_phone,
                                  service_id, staff_id, start_at, end_at, blocked_until, status, source, price, notes, created_by, created_at)
                                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", java.sql.Statement.RETURN_GENERATED_KEYS);
                        ps.setLong(1, orgId);
                        ps.setString(2, ref);
                        ps.setLong(3, (Long) contact.get("id"));
                        ps.setString(4, (String) contact.get("name"));
                        ps.setString(5, (String) contact.get("phone"));
                        ps.setLong(6, svc.id());
                        ps.setObject(7, staffId);
                        ps.setTimestamp(8, Timestamp.valueOf(startUtc));
                        ps.setTimestamp(9, Timestamp.valueOf(startUtc.plusMinutes(svc.duration())));
                        ps.setTimestamp(10, Timestamp.valueOf(startUtc.plusMinutes(svc.duration() + svc.buffer())));
                        ps.setString(11, status);
                        ps.setString(12, source);
                        ps.setBigDecimal(13, svc.price());
                        ps.setString(14, AppointmentCatalogService.text(r.notes(), 1000));
                        ps.setObject(15, userId);
                        ps.setTimestamp(16, AppointmentCatalogService.now());
                        return ps;
                    }, keys);
                    return keys.getKey().longValue();
                } catch (DuplicateKeyException duplicateRef) {
                    // random reference collided; try another
                }
            }
            throw new IllegalStateException("Could not create a booking reference");
        });
        notifyCustomer(orgId, id, "CONFIRMED".equals(status) ? Event.CONFIRMED : Event.PENDING);
        return get(orgId, id);
    }

    // =========================================================
    // READ
    // =========================================================

    public List<Map<String, Object>> list(Long orgId, String from, String to, String status, Long staffId) {
        AppointmentCatalogService.Settings s = catalog.requireSettings(orgId);
        ZoneId zone = catalog.zone(s);
        LocalDateTime a = from == null || from.isBlank() ? LocalDate.now(zone).atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
                : LocalDate.parse(from.trim()).atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        LocalDateTime b = to == null || to.isBlank() ? a.plusDays(7)
                : LocalDate.parse(to.trim()).plusDays(1).atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        StringBuilder sql = new StringBuilder(BASE + " where a.organization_id = ? and a.start_at >= ? and a.start_at < ?");
        List<Object> args = new ArrayList<>(List.of(orgId, Timestamp.valueOf(a), Timestamp.valueOf(b)));
        if (status != null && !status.isBlank()) {
            sql.append(" and a.status = ?");
            args.add(status.trim().toUpperCase(Locale.ROOT));
        }
        if (staffId != null) {
            sql.append(" and a.staff_id = ?");
            args.add(staffId);
        }
        sql.append(" order by a.start_at");
        return jdbc.query(sql.toString(), (rs, i) -> row(rs, zone), args.toArray());
    }

    public Map<String, Object> get(Long orgId, Long id) {
        ZoneId zone = catalog.zone(catalog.requireSettings(orgId));
        List<Map<String, Object>> r = jdbc.query(BASE + " where a.organization_id = ? and a.id = ?", (rs, i) -> row(rs, zone), orgId, id);
        if (r.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Booking not found");
        }
        return r.get(0);
    }

    /** Upcoming active bookings of a WhatsApp contact. */
    public List<Map<String, Object>> upcomingForContact(Long orgId, Long contactId) {
        ZoneId zone = catalog.zone(catalog.requireSettings(orgId));
        return jdbc.query(BASE + " where a.organization_id = ? and a.contact_id = ? and a.status in ('PENDING','CONFIRMED') and a.start_at >= ?"
                + " order by a.start_at limit 10", (rs, i) -> row(rs, zone), orgId, contactId, Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC)));
    }

    private static final String BASE = """
            select a.*, sv.name as service_name, sv.duration_minutes, st.name as staff_name
            from appointments a join appointment_services sv on sv.id = a.service_id
            left join appointment_staff st on st.id = a.staff_id""";

    private Map<String, Object> row(ResultSet rs, ZoneId zone) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("referenceCode", rs.getString("reference_code"));
        m.put("contactId", rs.getObject("contact_id") == null ? null : rs.getLong("contact_id"));
        m.put("customerName", rs.getString("customer_name"));
        m.put("customerPhone", rs.getString("customer_phone"));
        m.put("serviceId", rs.getLong("service_id"));
        m.put("serviceName", rs.getString("service_name"));
        m.put("durationMinutes", rs.getInt("duration_minutes"));
        m.put("staffId", rs.getObject("staff_id") == null ? null : rs.getLong("staff_id"));
        m.put("staffName", rs.getString("staff_name"));
        m.put("startAt", AppointmentCatalogService.iso(rs.getTimestamp("start_at"), zone));
        m.put("endAt", AppointmentCatalogService.iso(rs.getTimestamp("end_at"), zone));
        m.put("status", rs.getString("status"));
        m.put("source", rs.getString("source"));
        m.put("price", rs.getBigDecimal("price"));
        m.put("notes", rs.getString("notes"));
        m.put("rescheduleCount", rs.getInt("reschedule_count"));
        m.put("cancelReason", rs.getString("cancel_reason"));
        m.put("cancelledBy", rs.getString("cancelled_by"));
        m.put("lastNotifyError", rs.getString("last_notify_error"));
        m.put("createdAt", AppointmentCatalogService.iso(rs.getTimestamp("created_at"), zone));
        return m;
    }

    // =========================================================
    // CHANGE
    // =========================================================

    public Map<String, Object> setStatus(Long orgId, Long id, String status) {
        String st = AppointmentCatalogService.upper(status);
        if (!List.of("CONFIRMED", "COMPLETED", "NO_SHOW").contains(st)) {
            throw AppointmentCatalogService.bad("Status must be CONFIRMED, COMPLETED or NO_SHOW");
        }
        Map<String, Object> a = get(orgId, id);
        if ("CANCELLED".equals(a.get("status"))) {
            throw AppointmentCatalogService.bad("This booking is cancelled");
        }
        jdbc.update("update appointments set status = ?, updated_at = ? where id = ? and organization_id = ?",
                st, AppointmentCatalogService.now(), id, orgId);
        if ("CONFIRMED".equals(st) && "PENDING".equals(a.get("status"))) {
            notifyCustomer(orgId, id, Event.CONFIRMED);
        }
        return get(orgId, id);
    }

    /** byCustomer = request from WhatsApp: the organization's cancel rules apply. */
    public Map<String, Object> cancel(Long orgId, Long id, boolean byCustomer, String reason) {
        AppointmentCatalogService.Settings s = catalog.requireSettings(orgId);
        Map<String, Object> a = get(orgId, id);
        if (!List.of("PENDING", "CONFIRMED").contains(a.get("status"))) {
            throw AppointmentCatalogService.bad("This booking can no longer be cancelled");
        }
        if (byCustomer) {
            if (!s.allowCancel()) {
                throw AppointmentCatalogService.bad("Online cancellation is not available. Please contact us.");
            }
            checkCutoff(a, s.cancelCutoffHours(), "cancel");
        }
        jdbc.update("""
                update appointments set status = 'CANCELLED', cancelled_by = ?, cancel_reason = ?, cancelled_at = ?, updated_at = ?
                where id = ? and organization_id = ?""",
                byCustomer ? "CUSTOMER" : "STAFF", AppointmentCatalogService.text(reason, 500),
                AppointmentCatalogService.now(), AppointmentCatalogService.now(), id, orgId);
        notifyCustomer(orgId, id, byCustomer ? Event.CANCELLED_BY_CUSTOMER : Event.CANCELLED_BY_STAFF);
        return get(orgId, id);
    }

    public record RescheduleRequest(String start, Long staffId, Boolean overrideHours) {
    }

    public Map<String, Object> reschedule(Long orgId, Long id, RescheduleRequest r, boolean byCustomer) {
        AppointmentCatalogService.Settings s = catalog.requireSettings(orgId);
        Map<String, Object> a = get(orgId, id);
        if (!List.of("PENDING", "CONFIRMED").contains(a.get("status"))) {
            throw AppointmentCatalogService.bad("This booking can no longer be changed");
        }
        if (byCustomer) {
            if (!s.allowReschedule()) {
                throw AppointmentCatalogService.bad("Online rescheduling is not available. Please contact us.");
            }
            checkCutoff(a, s.rescheduleCutoffHours(), "reschedule");
        }
        AppointmentAvailabilityService.ServiceInfo svc = availability.serviceInfo(orgId, (Long) a.get("serviceId"), false);
        LocalDateTime startUtc = AppointmentCatalogService.toUtc(r.start(), catalog.zone(s), "New time");
        boolean override = !byCustomer && Boolean.TRUE.equals(r.overrideHours());
        Long wanted = r.staffId() != null ? r.staffId() : (byCustomer ? null : (Long) a.get("staffId"));
        Long staffId = chooseStaff(orgId, s, svc, wanted, startUtc, override, id);
        tx.executeWithoutResult(t -> {
            lock(orgId, s, staffId);
            availability.assertFree(orgId, s.calendarMode(), svc, staffId, startUtc, id);
            jdbc.update("""
                    update appointments set start_at = ?, end_at = ?, blocked_until = ?, staff_id = ?, reschedule_count = reschedule_count + 1,
                      updated_at = ? where id = ? and organization_id = ?""",
                    Timestamp.valueOf(startUtc), Timestamp.valueOf(startUtc.plusMinutes(svc.duration())),
                    Timestamp.valueOf(startUtc.plusMinutes(svc.duration() + svc.buffer())), staffId,
                    AppointmentCatalogService.now(), id, orgId);
        });
        notifyCustomer(orgId, id, Event.RESCHEDULED);
        return get(orgId, id);
    }

    // =========================================================
    // CUSTOMER MESSAGES
    // =========================================================

    public enum Event { CONFIRMED, PENDING, RESCHEDULED, CANCELLED_BY_CUSTOMER, CANCELLED_BY_STAFF }

    /** Sends the organization's message for this event (free-form WhatsApp; needs the 24-hour window). */
    public void notifyCustomer(Long orgId, Long id, Event event) {
        AppointmentCatalogService.Settings s = catalog.settings(orgId);
        if (s == null) {
            return;
        }
        Map<String, Object> a;
        try {
            a = get(orgId, id);
        } catch (Exception e) {
            return;
        }
        if ((event == Event.CONFIRMED || event == Event.PENDING || event == Event.RESCHEDULED) && !s.confirmationEnabled()) {
            return;
        }
        String body = switch (event) {
            case CONFIRMED -> fill(s.confirmationText() != null ? s.confirmationText()
                    : "Your booking is confirmed.\n{service}{staff_line}\n{date} at {time}\nBooking ID: {ref}", a, s);
            case PENDING -> fill(s.pendingText() != null ? s.pendingText()
                    : "We received your booking request. We will confirm it shortly.\n{service}{staff_line}\n{date} at {time}\nBooking ID: {ref}", a, s);
            case RESCHEDULED -> fill("Your booking has been moved.\n{service}{staff_line}\n{date} at {time}\nBooking ID: {ref}", a, s);
            case CANCELLED_BY_CUSTOMER -> fill("Your booking {ref} ({service}, {date} at {time}) is cancelled.", a, s);
            case CANCELLED_BY_STAFF -> fill("Sorry, your booking {ref} ({service}, {date} at {time}) has been cancelled by us."
                    + (a.get("cancelReason") == null ? "" : "\nReason: " + a.get("cancelReason")), a, s);
        };
        String phone = (String) a.get("customerPhone");
        try {
            List<String[]> buttons = new ArrayList<>();
            if (event != Event.CANCELLED_BY_CUSTOMER && event != Event.CANCELLED_BY_STAFF) {
                if (s.allowReschedule()) {
                    buttons.add(new String[]{"apt:rs:" + id, "Reschedule"});
                }
                if (s.allowCancel()) {
                    buttons.add(new String[]{"apt:cx:" + id, "Cancel booking"});
                }
            }
            if (buttons.isEmpty()) {
                cloudApi.sendTextMessage(orgId, phone, body);
            } else {
                cloudApi.sendButtonsMessage(orgId, phone, body, buttons);
            }
            jdbc.update("update appointments set last_notify_error = null where id = ?", id);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "WhatsApp message not sent" : e.getMessage();
            jdbc.update("update appointments set last_notify_error = ? where id = ?", msg.length() > 500 ? msg.substring(0, 500) : msg, id);
        }
    }

    /** {name} {service} {staff} {staff_line} {date} {time} {ref} {duration} */
    public String fill(String template, Map<String, Object> a, AppointmentCatalogService.Settings s) {
        ZoneId zone = catalog.zone(s);
        ZonedDateTime start = OffsetDateTime.parse((String) a.get("startAt")).atZoneSameInstant(zone);
        String staff = a.get("staffName") == null ? "" : (String) a.get("staffName");
        String name = a.get("customerName") == null ? "" : (String) a.get("customerName");
        return template
                .replace("{name}", name)
                .replace("{service}", String.valueOf(a.get("serviceName")))
                .replace("{staff_line}", staff.isBlank() ? "" : "\nWith " + staff)
                .replace("{staff}", staff)
                .replace("{date}", start.format(DATE))
                .replace("{time}", start.format(TIME))
                .replace("{duration}", a.get("durationMinutes") + " min")
                .replace("{ref}", String.valueOf(a.get("referenceCode")));
    }

    public String formatSlot(LocalDateTime local) {
        return local.format(TIME);
    }

    public String formatDate(LocalDate d) {
        return d.format(DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH));
    }

    // =========================================================
    // HELPERS
    // =========================================================

    /** STAFF calendar: the chosen person, or the least busy free person that day ("any"). SHARED: null. */
    private Long chooseStaff(Long orgId, AppointmentCatalogService.Settings s, AppointmentAvailabilityService.ServiceInfo svc,
                             Long wanted, LocalDateTime startUtc, boolean override, Long excludeId) {
        if (AppointmentCatalogService.MODE_SHARED.equals(s.calendarMode())) {
            if (!override && !availability.isOffered(orgId, svc.id(), null, startUtc, excludeId)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "This time is not available. Please choose another time.");
            }
            return null;
        }
        if (override) {
            if (wanted == null) {
                throw AppointmentCatalogService.bad("Choose a staff member");
            }
            return wanted;
        }
        LocalDate day = startUtc.atOffset(ZoneOffset.UTC).atZoneSameInstant(catalog.zone(s)).toLocalDate();
        List<Long> free = availability.slots(orgId, svc.id(), wanted, day, excludeId).stream()
                .filter(sl -> sl.startUtc().equals(startUtc)).findFirst()
                .map(AppointmentAvailabilityService.Slot::staffIds).orElse(List.of());
        if (free.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This time is not available. Please choose another time.");
        }
        if (free.size() == 1) {
            return free.get(0);
        }
        Timestamp a = Timestamp.valueOf(day.atStartOfDay(catalog.zone(s)).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime());
        Timestamp b = Timestamp.valueOf(day.plusDays(1).atStartOfDay(catalog.zone(s)).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime());
        Long best = free.get(0);
        long bestCount = Long.MAX_VALUE;
        for (Long sid : free) {
            Long n = jdbc.queryForObject("""
                    select count(*) from appointments where staff_id = ? and status in ('PENDING','CONFIRMED') and start_at >= ? and start_at < ?""",
                    Long.class, sid, a, b);
            if (n != null && n < bestCount) {
                best = sid;
                bestCount = n;
            }
        }
        return best;
    }

    private void lock(Long orgId, AppointmentCatalogService.Settings s, Long staffId) {
        if (staffId != null) {
            jdbc.queryForList("select id from appointment_staff where id = ? and organization_id = ? for update", staffId, orgId);
        } else {
            jdbc.queryForList("select organization_id from appointment_settings where organization_id = ? for update", orgId);
        }
    }

    private void checkCutoff(Map<String, Object> a, int hours, String what) {
        OffsetDateTime start = OffsetDateTime.parse((String) a.get("startAt"));
        if (OffsetDateTime.now().plusHours(hours).isAfter(start)) {
            throw AppointmentCatalogService.bad(hours > 0
                    ? "Bookings can be " + what + "d online up to " + hours + " hours before. Please contact us."
                    : "This booking has already started.");
        }
    }

    /** Existing contact (by id or phone) or a new one. */
    private Map<String, Object> contact(Long orgId, Long contactId, String phone, String name) {
        if (contactId != null) {
            List<Map<String, Object>> r = jdbc.queryForList(
                    "select id, name, phone_number from contacts where id = ? and organization_id = ?", contactId, orgId);
            if (r.isEmpty()) {
                throw AppointmentCatalogService.bad("Contact not found");
            }
            Map<String, Object> m = new HashMap<>();
            m.put("id", ((Number) r.get(0).get("id")).longValue());
            String n = name != null && !name.isBlank() ? name.trim() : Objects.toString(r.get(0).get("name"), "");
            m.put("name", n.isBlank() ? null : n);
            m.put("phone", r.get(0).get("phone_number"));
            return m;
        }
        String normalized = PhoneNumberUtil.normalize(phone, null);
        if (normalized == null) {
            throw AppointmentCatalogService.bad("Enter the phone number with country code, e.g. 919876543210");
        }
        List<Long> found = jdbc.queryForList("select id from contacts where organization_id = ? and phone_number = ? order by id limit 1",
                Long.class, orgId, normalized);
        Long id;
        String n = name == null || name.isBlank() ? null : name.trim();
        if (found.isEmpty()) {
            jdbc.update("""
                    insert into contacts (organization_id, name, phone_number, status, marketing_status, total_orders, total_spent, created_at, updated_at)
                    values (?, ?, ?, 'ACTIVE', 'UNKNOWN', 0, 0, ?, ?)""",
                    orgId, n == null ? normalized : n, normalized, AppointmentCatalogService.now(), AppointmentCatalogService.now());
            id = jdbc.queryForObject("select id from contacts where organization_id = ? and phone_number = ? order by id desc limit 1",
                    Long.class, orgId, normalized);
        } else {
            id = found.get(0);
        }
        Map<String, Object> m = new HashMap<>();
        m.put("id", id);
        m.put("name", n);
        m.put("phone", normalized);
        return m;
    }

    private static String reference() {
        StringBuilder sb = new StringBuilder("AP-");
        for (int i = 0; i < 6; i++) {
            sb.append(CODE[RANDOM.nextInt(CODE.length)]);
        }
        return sb.toString();
    }
}
