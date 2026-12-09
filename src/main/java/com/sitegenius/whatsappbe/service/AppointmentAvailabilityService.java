package com.sitegenius.whatsappbe.service;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/**
 * Free time slots for a service, from the organization's own settings:
 *  - STAFF calendar: each staff member's working hours minus their bookings and time off.
 *    "Any available" = union of all staff who do the service.
 *  - SHARED calendar: business hours; a slot is free while fewer than the service's
 *    capacity bookings overlap it (capacity empty = 1).
 * Business-wide closures (time off without staff) block everyone.
 * A booking blocks [start, start + duration + buffer).
 */
@Service
public class AppointmentAvailabilityService {

    static final List<String> ACTIVE = List.of("PENDING", "CONFIRMED");

    private final JdbcTemplate jdbc;
    private final AppointmentCatalogService catalog;

    public AppointmentAvailabilityService(JdbcTemplate jdbc, AppointmentCatalogService catalog) {
        this.jdbc = jdbc;
        this.catalog = catalog;
    }

    /** One free start time; staffIds = who can take it (empty in SHARED mode). */
    public record Slot(LocalDateTime startUtc, LocalDateTime startLocal, List<Long> staffIds) {
    }

    public record ServiceInfo(Long id, String name, int duration, int buffer, Integer capacity, java.math.BigDecimal price) {
    }

    public ServiceInfo serviceInfo(Long orgId, Long serviceId, boolean mustBeActive) {
        List<ServiceInfo> r = jdbc.query("""
                select id, name, duration_minutes, buffer_minutes, capacity, price, active from appointment_services
                where organization_id = ? and id = ?""", (rs, i) -> {
            if (mustBeActive && !rs.getBoolean("active")) {
                return null;
            }
            return new ServiceInfo(rs.getLong("id"), rs.getString("name"), rs.getInt("duration_minutes"), rs.getInt("buffer_minutes"),
                    rs.getObject("capacity") == null ? null : rs.getInt("capacity"), rs.getBigDecimal("price"));
        }, orgId, serviceId);
        if (r.isEmpty() || r.get(0) == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This service is not available");
        }
        return r.get(0);
    }

    /** Active staff who do this service (STAFF mode). staffId given = only that person (if eligible). */
    public List<Long> eligibleStaff(Long orgId, Long serviceId, Long staffId) {
        List<Long> ids = jdbc.queryForList("""
                select s.id from appointment_staff s join appointment_staff_services ss on ss.staff_id = s.id
                where s.organization_id = ? and s.active = 1 and ss.service_id = ? order by s.sort_order, s.name""",
                Long.class, orgId, serviceId);
        if (staffId != null) {
            return ids.contains(staffId) ? List.of(staffId) : List.of();
        }
        return ids;
    }

    /** Free slots on one business-local date. excludeAppointmentId: ignore this booking (reschedule). */
    public List<Slot> slots(Long orgId, Long serviceId, Long staffId, LocalDate date, Long excludeAppointmentId) {
        AppointmentCatalogService.Settings s = catalog.requireSettings(orgId);
        ZoneId zone = catalog.zone(s);
        ServiceInfo svc = serviceInfo(orgId, serviceId, true);
        LocalDate today = LocalDate.now(zone);
        if (date.isBefore(today) || date.isAfter(today.plusDays(s.maxDaysAhead()))) {
            return List.of();
        }
        LocalDateTime earliestUtc = LocalDateTime.now(ZoneOffset.UTC).plusMinutes(s.minNoticeMinutes());
        LocalDateTime dayStartUtc = date.atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        LocalDateTime dayEndUtc = date.plusDays(1).atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime().plusHours(24);

        TreeMap<LocalDateTime, List<Long>> result = new TreeMap<>();
        if (AppointmentCatalogService.MODE_SHARED.equals(s.calendarMode())) {
            int capacity = svc.capacity() == null ? 1 : svc.capacity();
            List<LocalDateTime[]> busy = bookings(orgId, null, serviceId, dayStartUtc.minusDays(1), dayEndUtc, excludeAppointmentId);
            List<LocalDateTime[]> off = catalog.timeOffRanges(orgId, null, dayStartUtc.minusDays(1), dayEndUtc);
            for (LocalDateTime start : candidates(orgId, null, date, zone, s.slotIntervalMinutes(), svc.duration())) {
                LocalDateTime blockEnd = start.plusMinutes(svc.duration() + svc.buffer());
                if (start.isBefore(earliestUtc) || overlaps(off, start, start.plusMinutes(svc.duration()))) {
                    continue;
                }
                if (countOverlaps(busy, start, blockEnd) < capacity) {
                    result.put(start, new ArrayList<>());
                }
            }
        } else {
            for (Long sid : eligibleStaff(orgId, serviceId, staffId)) {
                List<LocalDateTime[]> busy = bookings(orgId, sid, null, dayStartUtc.minusDays(1), dayEndUtc, excludeAppointmentId);
                List<LocalDateTime[]> off = catalog.timeOffRanges(orgId, sid, dayStartUtc.minusDays(1), dayEndUtc);
                for (LocalDateTime start : candidates(orgId, sid, date, zone, s.slotIntervalMinutes(), svc.duration())) {
                    LocalDateTime blockEnd = start.plusMinutes(svc.duration() + svc.buffer());
                    if (start.isBefore(earliestUtc) || overlaps(off, start, start.plusMinutes(svc.duration()))
                            || countOverlaps(busy, start, blockEnd) > 0) {
                        continue;
                    }
                    result.computeIfAbsent(start, k -> new ArrayList<>()).add(sid);
                }
            }
        }
        List<Slot> out = new ArrayList<>();
        result.forEach((utc, staff) -> out.add(new Slot(utc,
                utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDateTime(), staff)));
        return out;
    }

    /** Next dates (business-local) that have at least one free slot. */
    public List<LocalDate> availableDates(Long orgId, Long serviceId, Long staffId, LocalDate from, int limit, Long excludeAppointmentId) {
        AppointmentCatalogService.Settings s = catalog.requireSettings(orgId);
        ZoneId zone = catalog.zone(s);
        LocalDate today = LocalDate.now(zone);
        LocalDate d = from == null || from.isBefore(today) ? today : from;
        LocalDate last = today.plusDays(s.maxDaysAhead());
        List<LocalDate> out = new ArrayList<>();
        while (!d.isAfter(last) && out.size() < limit) {
            if (!slots(orgId, serviceId, staffId, d, excludeAppointmentId).isEmpty()) {
                out.add(d);
            }
            d = d.plusDays(1);
        }
        return out;
    }

    /**
     * Throws if the slot is no longer free. Call inside the booking transaction after
     * locking (see AppointmentService), so two customers can never get the same slot.
     */
    public void assertFree(Long orgId, String mode, ServiceInfo svc, Long staffId, LocalDateTime startUtc, Long excludeAppointmentId) {
        LocalDateTime blockEnd = startUtc.plusMinutes(svc.duration() + svc.buffer());
        if (AppointmentCatalogService.MODE_SHARED.equals(mode)) {
            int capacity = svc.capacity() == null ? 1 : svc.capacity();
            if (countOverlaps(bookings(orgId, null, svc.id(), startUtc.minusDays(1), blockEnd, excludeAppointmentId), startUtc, blockEnd) >= capacity) {
                throw taken();
            }
        } else if (countOverlaps(bookings(orgId, staffId, null, startUtc.minusDays(1), blockEnd, excludeAppointmentId), startUtc, blockEnd) > 0) {
            throw taken();
        }
    }

    /** True when startUtc is one of the offered slots (working hours, notice, time off all respected). */
    public boolean isOffered(Long orgId, Long serviceId, Long staffId, LocalDateTime startUtc, Long excludeAppointmentId) {
        AppointmentCatalogService.Settings s = catalog.requireSettings(orgId);
        LocalDate localDate = startUtc.atOffset(ZoneOffset.UTC).atZoneSameInstant(catalog.zone(s)).toLocalDate();
        for (Slot slot : slots(orgId, serviceId, staffId, localDate, excludeAppointmentId)) {
            if (slot.startUtc().equals(startUtc)
                    && (staffId == null || slot.staffIds().isEmpty() || slot.staffIds().contains(staffId))) {
                return true;
            }
        }
        return false;
    }

    // =========================================================

    /** Candidate start times (UTC) inside the working intervals of that weekday. */
    private List<LocalDateTime> candidates(Long orgId, Long staffId, LocalDate date, ZoneId zone, int interval, int duration) {
        List<LocalDateTime> out = new ArrayList<>();
        for (AppointmentCatalogService.Interval iv : catalog.intervals(orgId, staffId, date.getDayOfWeek())) {
            LocalTime t = iv.start();
            while (!t.plusMinutes(duration).isAfter(iv.end()) && !t.plusMinutes(duration).isBefore(t)) {
                out.add(ZonedDateTime.of(date, t, zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime());
                LocalTime next = t.plusMinutes(interval);
                if (!next.isAfter(t)) {
                    break; // passed midnight
                }
                t = next;
            }
        }
        return out;
    }

    /** Active bookings (start, blocked_until) for a staff member or a service, touching [from, to). */
    private List<LocalDateTime[]> bookings(Long orgId, Long staffId, Long serviceId, LocalDateTime fromUtc, LocalDateTime toUtc,
                                           Long excludeId) {
        String filter = staffId != null ? "staff_id = ?" : "service_id = ?";
        return jdbc.query("select start_at, blocked_until from appointments where organization_id = ? and " + filter
                        + " and status in ('PENDING','CONFIRMED') and start_at < ? and blocked_until > ? and id <> ?",
                (rs, i) -> new LocalDateTime[]{rs.getTimestamp(1).toLocalDateTime(), rs.getTimestamp(2).toLocalDateTime()},
                orgId, staffId != null ? staffId : serviceId, Timestamp.valueOf(toUtc), Timestamp.valueOf(fromUtc),
                excludeId == null ? -1L : excludeId);
    }

    private static int countOverlaps(List<LocalDateTime[]> ranges, LocalDateTime a, LocalDateTime b) {
        int n = 0;
        for (LocalDateTime[] r : ranges) {
            if (r[0].isBefore(b) && r[1].isAfter(a)) {
                n++;
            }
        }
        return n;
    }

    private static boolean overlaps(List<LocalDateTime[]> ranges, LocalDateTime a, LocalDateTime b) {
        return countOverlaps(ranges, a, b) > 0;
    }

    private static ResponseStatusException taken() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "This time was just taken. Please choose another time.");
    }
}
