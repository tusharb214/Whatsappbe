package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/**
 * WhatsApp booking assistant.
 *
 * Starts when the customer sends one of the organization's booking keywords. Steps use
 * WhatsApp lists / buttons; every reply id starts with "apt:":
 *   apt:new  apt:my  apt:svc:ID  apt:svcp:PAGE  apt:stf:ID (0 = any)  apt:date:YYYY-MM-DD  apt:datep:YYYY-MM-DD
 *   apt:time:EPOCH  apt:timep:PAGE  apt:ok  apt:view:ID  apt:cx:ID  apt:cxy:ID  apt:keep  apt:rs:ID
 * Progress is kept in appointment_chat_sessions (expires after 60 minutes).
 */
@Service
public class AppointmentBotService {

    private static final String P = "apt:";
    private static final int SESSION_MINUTES = 60;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AppointmentCatalogService catalog;
    private final AppointmentAvailabilityService availability;
    private final AppointmentService appointments;
    private final WhatsAppCloudApiService cloudApi;

    public AppointmentBotService(JdbcTemplate jdbc, ObjectMapper objectMapper, AppointmentCatalogService catalog,
                                 AppointmentAvailabilityService availability, AppointmentService appointments,
                                 WhatsAppCloudApiService cloudApi) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.catalog = catalog;
        this.availability = availability;
        this.appointments = appointments;
        this.cloudApi = cloudApi;
    }

    /** @return true when the message belonged to the booking assistant (nothing else should answer it). */
    public boolean handle(Long orgId, Long contactId, String contactName, String phone, String input) {
        if (input == null || input.isBlank()) {
            return false;
        }
        AppointmentCatalogService.Settings s = catalog.settings(orgId);
        if (s == null) {
            return false;
        }
        String text = input.trim();
        boolean action = text.startsWith(P);
        if (!action && !catalog.keywords(s).contains(text.toLowerCase(Locale.ROOT))) {
            return false;
        }
        try {
            if (!action) {
                start(orgId, contactId, phone, s);
            } else {
                act(orgId, contactId, contactName, phone, s, text.substring(P.length()));
            }
        } catch (ResponseStatusException e) {
            say(orgId, phone, e.getReason() == null ? "Sorry, something went wrong. Please try again." : e.getReason());
        } catch (Exception e) {
            System.out.println("Appointment assistant error for org " + orgId + ": " + e.getMessage());
            say(orgId, phone, "Sorry, something went wrong. Please try again.");
        }
        return true;
    }

    // =========================================================
    // STEPS
    // =========================================================

    private void start(Long orgId, Long contactId, String phone, AppointmentCatalogService.Settings s) {
        clearSession(orgId, contactId);
        String welcome = s.welcomeText() == null ? "" : s.welcomeText().trim();
        if (!appointments.upcomingForContact(orgId, contactId).isEmpty()) {
            cloudApi.sendButtonsMessage(orgId, phone, welcome.isEmpty() ? "What would you like to do?" : welcome,
                    List.of(new String[]{P + "new", "Book new"}, new String[]{P + "my", "My bookings"}));
            return;
        }
        sendServices(orgId, phone, 0, welcome);
    }

    private void act(Long orgId, Long contactId, String contactName, String phone, AppointmentCatalogService.Settings s, String cmd) {
        String[] p = cmd.split(":", 2);
        String verb = p[0];
        String arg = p.length > 1 ? p[1] : "";
        Map<String, Object> session = session(orgId, contactId);

        switch (verb) {
            case "new" -> {
                clearSession(orgId, contactId);
                sendServices(orgId, phone, 0, "");
            }
            case "svcp" -> sendServices(orgId, phone, parseInt(arg), "");
            case "svc" -> {
                Long serviceId = Long.parseLong(arg);
                availability.serviceInfo(orgId, serviceId, true);
                Map<String, Object> fresh = new HashMap<>();
                fresh.put("serviceId", serviceId);
                if (session != null && session.get("rescheduleId") != null) {
                    fresh.put("rescheduleId", session.get("rescheduleId"));
                }
                if (AppointmentCatalogService.MODE_STAFF.equals(s.calendarMode())) {
                    List<Long> staff = availability.eligibleStaff(orgId, serviceId, null);
                    if (staff.isEmpty()) {
                        say(orgId, phone, "Sorry, nobody is available for this service right now.");
                        return;
                    }
                    if (staff.size() > 1) {
                        saveSession(orgId, contactId, fresh);
                        sendStaff(orgId, phone, staff);
                        return;
                    }
                    fresh.put("staffId", staff.get(0));
                }
                saveSession(orgId, contactId, fresh);
                sendDates(orgId, phone, fresh, null);
            }
            case "stf" -> {
                Map<String, Object> ss = need(orgId, phone, session);
                if (ss == null) return;
                long id = Long.parseLong(arg);
                ss.put("staffId", id == 0 ? null : id);
                saveSession(orgId, contactId, ss);
                sendDates(orgId, phone, ss, null);
            }
            case "datep" -> {
                Map<String, Object> ss = need(orgId, phone, session);
                if (ss == null) return;
                sendDates(orgId, phone, ss, LocalDate.parse(arg));
            }
            case "date" -> {
                Map<String, Object> ss = need(orgId, phone, session);
                if (ss == null) return;
                ss.put("date", arg);
                saveSession(orgId, contactId, ss);
                sendTimes(orgId, phone, ss, 0);
            }
            case "timep" -> {
                Map<String, Object> ss = need(orgId, phone, session);
                if (ss == null) return;
                sendTimes(orgId, phone, ss, parseInt(arg));
            }
            case "time" -> {
                Map<String, Object> ss = need(orgId, phone, session);
                if (ss == null) return;
                ss.put("startEpoch", Long.parseLong(arg));
                saveSession(orgId, contactId, ss);
                sendConfirm(orgId, phone, s, ss);
            }
            case "ok" -> {
                Map<String, Object> ss = need(orgId, phone, session);
                if (ss == null || ss.get("startEpoch") == null) {
                    if (ss != null) say(orgId, phone, "Please choose a time first.");
                    return;
                }
                String start = Instant.ofEpochSecond(((Number) ss.get("startEpoch")).longValue()).atOffset(ZoneOffset.UTC).toString();
                Long staffId = ss.get("staffId") == null ? null : ((Number) ss.get("staffId")).longValue();
                try {
                    if (ss.get("rescheduleId") != null) {
                        Long rid = ((Number) ss.get("rescheduleId")).longValue();
                        owned(orgId, contactId, rid);
                        appointments.reschedule(orgId, rid, new AppointmentService.RescheduleRequest(start, staffId, false), true);
                        if (!s.confirmationEnabled()) {
                            say(orgId, phone, "Your booking has been moved.");
                        }
                    } else {
                        Map<String, Object> booked = appointments.create(orgId, new AppointmentService.BookRequest(
                                ((Number) ss.get("serviceId")).longValue(), staffId, start, contactName, null, contactId, null, false),
                                AppointmentService.SRC_WHATSAPP, null);
                        if (!s.confirmationEnabled()) {
                            say(orgId, phone, "Booking received. Booking ID: " + booked.get("referenceCode"));
                        }
                    }
                    clearSession(orgId, contactId);
                } catch (ResponseStatusException e) {
                    if (e.getStatusCode().value() == 409) {
                        say(orgId, phone, e.getReason());
                        sendTimes(orgId, phone, ss, 0);
                    } else {
                        throw e;
                    }
                }
            }
            case "my" -> sendMine(orgId, contactId, phone);
            case "view" -> sendOne(orgId, contactId, phone, s, Long.parseLong(arg));
            case "cx" -> {
                Map<String, Object> a = owned(orgId, contactId, Long.parseLong(arg));
                if (!s.allowCancel()) {
                    say(orgId, phone, "Online cancellation is not available. Please contact us.");
                    return;
                }
                cloudApi.sendButtonsMessage(orgId, phone, appointments.fill("Cancel your booking {ref}?\n{service}\n{date} at {time}", a, s),
                        List.of(new String[]{P + "cxy:" + a.get("id"), "Yes, cancel"}, new String[]{P + "keep", "Keep it"}));
            }
            case "cxy" -> {
                owned(orgId, contactId, Long.parseLong(arg));
                appointments.cancel(orgId, Long.parseLong(arg), true, "Cancelled on WhatsApp");
            }
            case "keep" -> say(orgId, phone, "Okay, your booking stays as it is.");
            case "rs" -> {
                Map<String, Object> a = owned(orgId, contactId, Long.parseLong(arg));
                if (!s.allowReschedule()) {
                    say(orgId, phone, "Online rescheduling is not available. Please contact us.");
                    return;
                }
                if (!List.of("PENDING", "CONFIRMED").contains(a.get("status"))) {
                    say(orgId, phone, "This booking can no longer be changed.");
                    return;
                }
                OffsetDateTime startAt = OffsetDateTime.parse((String) a.get("startAt"));
                if (OffsetDateTime.now().plusHours(s.rescheduleCutoffHours()).isAfter(startAt)) {
                    say(orgId, phone, "Bookings can be rescheduled online up to " + s.rescheduleCutoffHours() + " hours before. Please contact us.");
                    return;
                }
                Map<String, Object> ss = new HashMap<>();
                ss.put("rescheduleId", a.get("id"));
                ss.put("serviceId", a.get("serviceId"));
                ss.put("staffId", a.get("staffId"));
                saveSession(orgId, contactId, ss);
                sendDates(orgId, phone, ss, null);
            }
            default -> say(orgId, phone, "Sorry, I did not understand that. Please start again.");
        }
    }

    // =========================================================
    // MESSAGES
    // =========================================================

    private void sendServices(Long orgId, String phone, int page, String intro) {
        AppointmentCatalogService.Settings s = catalog.settings(orgId);
        List<Map<String, Object>> all = catalog.services(orgId, true);
        if (all.isEmpty()) {
            say(orgId, phone, "Sorry, booking is not available right now.");
            return;
        }
        int per = 9;
        int from = Math.max(0, page) * per;
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = from; i < Math.min(all.size(), from + per); i++) {
            Map<String, Object> sv = all.get(i);
            String desc = sv.get("durationMinutes") + " min" + (sv.get("price") == null ? "" : " · " + AppointmentCatalogService.money(sv.get("price"), s));
            rows.add(row(P + "svc:" + sv.get("id"), (String) sv.get("name"), desc));
        }
        if (all.size() > from + per) {
            rows.add(row(P + "svcp:" + (page + 1), "More services", ""));
        }
        String body = (intro == null || intro.isBlank() ? "" : intro + "\n\n") + "Choose a service:";
        cloudApi.sendListMessage(orgId, phone, body, "Services", "Services", rows);
    }

    private void sendStaff(Long orgId, String phone, List<Long> staffIds) {
        Map<Long, String> names = new HashMap<>();
        catalog.staff(orgId, true).forEach(st -> names.put((Long) st.get("id"), (String) st.get("name")));
        List<Map<String, String>> rows = new ArrayList<>();
        rows.add(row(P + "stf:0", "Any available", "First free time with anyone"));
        for (Long id : staffIds) {
            if (rows.size() >= 10) break;
            rows.add(row(P + "stf:" + id, names.getOrDefault(id, "Staff"), ""));
        }
        cloudApi.sendListMessage(orgId, phone, "Who would you like?", "Choose", "Staff", rows);
    }

    private void sendDates(Long orgId, String phone, Map<String, Object> ss, LocalDate from) {
        Long serviceId = ((Number) ss.get("serviceId")).longValue();
        Long staffId = ss.get("staffId") == null ? null : ((Number) ss.get("staffId")).longValue();
        Long exclude = ss.get("rescheduleId") == null ? null : ((Number) ss.get("rescheduleId")).longValue();
        List<LocalDate> dates = availability.availableDates(orgId, serviceId, staffId, from, 10, exclude);
        if (dates.isEmpty()) {
            say(orgId, phone, from == null ? "Sorry, there are no free times in the coming days." : "No more free dates.");
            return;
        }
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 0; i < Math.min(9, dates.size()); i++) {
            rows.add(row(P + "date:" + dates.get(i), appointments.formatDate(dates.get(i)), ""));
        }
        if (dates.size() > 9) {
            rows.add(row(P + "datep:" + dates.get(9), "More dates", ""));
        }
        cloudApi.sendListMessage(orgId, phone, "Choose a date:", "Dates", "Dates", rows);
    }

    private void sendTimes(Long orgId, String phone, Map<String, Object> ss, int page) {
        Long serviceId = ((Number) ss.get("serviceId")).longValue();
        Long staffId = ss.get("staffId") == null ? null : ((Number) ss.get("staffId")).longValue();
        Long exclude = ss.get("rescheduleId") == null ? null : ((Number) ss.get("rescheduleId")).longValue();
        LocalDate date = LocalDate.parse((String) ss.get("date"));
        List<AppointmentAvailabilityService.Slot> slots = availability.slots(orgId, serviceId, staffId, date, exclude);
        if (slots.isEmpty()) {
            say(orgId, phone, "Sorry, that day is now full.");
            sendDates(orgId, phone, ss, null);
            return;
        }
        int per = 9;
        int from = Math.max(0, page) * per;
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = from; i < Math.min(slots.size(), from + per); i++) {
            AppointmentAvailabilityService.Slot sl = slots.get(i);
            rows.add(row(P + "time:" + sl.startUtc().toEpochSecond(ZoneOffset.UTC), appointments.formatSlot(sl.startLocal()), ""));
        }
        if (slots.size() > from + per) {
            rows.add(row(P + "timep:" + (page + 1), "Later times", ""));
        }
        cloudApi.sendListMessage(orgId, phone, appointments.formatDate(date) + ": choose a time", "Times", "Times", rows);
    }

    private void sendConfirm(Long orgId, String phone, AppointmentCatalogService.Settings s, Map<String, Object> ss) {
        Long serviceId = ((Number) ss.get("serviceId")).longValue();
        AppointmentAvailabilityService.ServiceInfo svc = availability.serviceInfo(orgId, serviceId, true);
        ZonedDateTime local = Instant.ofEpochSecond(((Number) ss.get("startEpoch")).longValue()).atZone(catalog.zone(s));
        StringBuilder b = new StringBuilder(ss.get("rescheduleId") != null ? "Move your booking to:\n" : "Please confirm:\n");
        b.append(svc.name()).append(" (").append(svc.duration()).append(" min)");
        if (ss.get("staffId") != null) {
            catalog.staff(orgId, false).stream().filter(st -> st.get("id").equals(((Number) ss.get("staffId")).longValue()))
                    .findFirst().ifPresent(st -> b.append("\nWith ").append(st.get("name")));
        }
        b.append("\n").append(appointments.formatDate(local.toLocalDate())).append(" at ").append(appointments.formatSlot(local.toLocalDateTime()));
        if (svc.price() != null) {
            b.append("\nPrice: ").append(AppointmentCatalogService.money(svc.price(), s));
        }
        cloudApi.sendButtonsMessage(orgId, phone, b.toString(), List.of(
                new String[]{P + "ok", "Confirm"},
                new String[]{P + "date:" + ss.get("date"), "Other time"},
                new String[]{P + "new", "Start over"}));
    }

    private void sendMine(Long orgId, Long contactId, String phone) {
        List<Map<String, Object>> list = appointments.upcomingForContact(orgId, contactId);
        if (list.isEmpty()) {
            say(orgId, phone, "You have no upcoming bookings.");
            return;
        }
        List<Map<String, String>> rows = new ArrayList<>();
        AppointmentCatalogService.Settings s = catalog.requireSettings(orgId);
        for (Map<String, Object> a : list) {
            rows.add(row(P + "view:" + a.get("id"), (String) a.get("serviceName"),
                    appointments.fill("{date} at {time}", a, s) + ("PENDING".equals(a.get("status")) ? " (awaiting confirmation)" : "")));
        }
        cloudApi.sendListMessage(orgId, phone, "Your upcoming bookings:", "View", "Bookings", rows);
    }

    private void sendOne(Long orgId, Long contactId, String phone, AppointmentCatalogService.Settings s, Long id) {
        Map<String, Object> a = owned(orgId, contactId, id);
        String body = appointments.fill("Booking {ref}\n{service}{staff_line}\n{date} at {time}", a, s)
                + ("PENDING".equals(a.get("status")) ? "\nStatus: awaiting confirmation" : "");
        List<String[]> buttons = new ArrayList<>();
        if (List.of("PENDING", "CONFIRMED").contains(a.get("status"))) {
            if (s.allowReschedule()) buttons.add(new String[]{P + "rs:" + id, "Reschedule"});
            if (s.allowCancel()) buttons.add(new String[]{P + "cx:" + id, "Cancel booking"});
        }
        if (buttons.isEmpty()) {
            say(orgId, phone, body);
        } else {
            cloudApi.sendButtonsMessage(orgId, phone, body, buttons);
        }
    }

    // =========================================================
    // SESSION + HELPERS
    // =========================================================

    private Map<String, Object> owned(Long orgId, Long contactId, Long appointmentId) {
        Map<String, Object> a = appointments.get(orgId, appointmentId);
        if (!contactId.equals(a.get("contactId"))) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Booking not found");
        }
        return a;
    }

    private Map<String, Object> need(Long orgId, String phone, Map<String, Object> session) {
        if (session == null || session.get("serviceId") == null) {
            say(orgId, phone, "This booking step has expired. Please start again.");
            return null;
        }
        return session;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> session(Long orgId, Long contactId) {
        List<Map<String, Object>> r = jdbc.queryForList(
                "select data, updated_at from appointment_chat_sessions where organization_id = ? and contact_id = ?", orgId, contactId);
        if (r.isEmpty()) {
            return null;
        }
        Object updated = r.get(0).get("updated_at");
        LocalDateTime at = updated instanceof Timestamp t ? t.toLocalDateTime() : (LocalDateTime) updated;
        if (at.isBefore(LocalDateTime.now().minusMinutes(SESSION_MINUTES))) {
            clearSession(orgId, contactId);
            return null;
        }
        try {
            return objectMapper.readValue((String) r.get(0).get("data"), Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    private void saveSession(Long orgId, Long contactId, Map<String, Object> data) {
        try {
            jdbc.update("""
                    insert into appointment_chat_sessions (organization_id, contact_id, data, updated_at) values (?, ?, ?, ?)
                    on duplicate key update data = values(data), updated_at = values(updated_at)""",
                    orgId, contactId, objectMapper.writeValueAsString(data), AppointmentCatalogService.now());
        } catch (Exception e) {
            throw new IllegalStateException("Could not save booking progress");
        }
    }

    private void clearSession(Long orgId, Long contactId) {
        jdbc.update("delete from appointment_chat_sessions where organization_id = ? and contact_id = ?", orgId, contactId);
    }

    private void say(Long orgId, String phone, String text) {
        try {
            cloudApi.sendTextMessage(orgId, phone, text);
        } catch (Exception e) {
            System.out.println("Appointment assistant reply not sent: " + e.getMessage());
        }
    }

    private static Map<String, String> row(String id, String title, String description) {
        Map<String, String> m = new HashMap<>();
        m.put("id", id);
        m.put("title", cut(title, 24));
        if (description != null && !description.isBlank()) {
            m.put("description", cut(description, 72));
        }
        return m;
    }

    private static String cut(String s, int max) {
        String v = s == null ? "" : s.trim();
        return v.length() > max ? v.substring(0, max - 1) + "…" : v;
    }


    private static int parseInt(String v) {
        try {
            return Integer.parseInt(v);
        } catch (Exception e) {
            return 0;
        }
    }
}
