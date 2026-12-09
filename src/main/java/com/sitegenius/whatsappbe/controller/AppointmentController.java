package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.AppointmentAvailabilityService;
import com.sitegenius.whatsappbe.service.AppointmentCatalogService;
import com.sitegenius.whatsappbe.service.AppointmentService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Appointments of the logged-in user's organization. Setup changes need ADMIN;
 * viewing and handling bookings is allowed for ADMIN and AGENT.
 *
 *   GET/PUT  /api/appointments/settings
 *   GET      /api/appointments/services          POST /services   PUT/DELETE /services/{id}
 *   GET      /api/appointments/staff             POST /staff      PUT/DELETE /staff/{id}
 *   GET/PUT  /api/appointments/hours?staffId=    (no staffId = business hours)
 *   GET      /api/appointments/time-off          POST /time-off   DELETE /time-off/{id}
 *   GET      /api/appointments/users             logins that can be linked to staff
 *   GET      /api/appointments/availability?serviceId=&staffId=&date=YYYY-MM-DD
 *   GET      /api/appointments/bookings?from=&to=&status=&staffId=
 *   POST     /api/appointments/bookings
 *   POST     /api/appointments/bookings/{id}/status      {status: CONFIRMED|COMPLETED|NO_SHOW}
 *   POST     /api/appointments/bookings/{id}/cancel      {reason}
 *   POST     /api/appointments/bookings/{id}/reschedule  {start, staffId, overrideHours}
 */
@RestController
@RequestMapping("/api/appointments")
@PreAuthorize("hasAnyRole('ADMIN', 'AGENT')")
public class AppointmentController {

    public record StatusRequest(String status) {
    }

    public record CancelRequest(String reason) {
    }

    private final AppointmentCatalogService catalog;
    private final AppointmentAvailabilityService availability;
    private final AppointmentService appointments;

    public AppointmentController(AppointmentCatalogService catalog, AppointmentAvailabilityService availability,
                                 AppointmentService appointments) {
        this.catalog = catalog;
        this.availability = availability;
        this.appointments = appointments;
    }

    // ---------------- settings ----------------

    @GetMapping("/settings")
    public ResponseEntity<Map<String, Object>> settings(Authentication a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configured", catalog.settings(orgId(a)) != null);
        m.put("settings", catalog.settings(orgId(a)));
        m.put("timezones", ZoneId.getAvailableZoneIds().stream().sorted().toList());
        return ResponseEntity.ok(m);
    }

    @PutMapping("/settings")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AppointmentCatalogService.Settings> saveSettings(Authentication a, @RequestBody AppointmentCatalogService.Settings body) {
        return ResponseEntity.ok(catalog.saveSettings(orgId(a), body));
    }

    // ---------------- services ----------------

    @GetMapping("/services")
    public ResponseEntity<List<Map<String, Object>>> services(Authentication a) {
        return ResponseEntity.ok(catalog.services(orgId(a), false));
    }

    @PostMapping("/services")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> createService(Authentication a, @RequestBody AppointmentCatalogService.ServiceRequest body) {
        return ResponseEntity.ok(catalog.saveService(orgId(a), null, body));
    }

    @PutMapping("/services/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> updateService(Authentication a, @PathVariable Long id, @RequestBody AppointmentCatalogService.ServiceRequest body) {
        return ResponseEntity.ok(catalog.saveService(orgId(a), id, body));
    }

    @DeleteMapping("/services/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> deleteService(Authentication a, @PathVariable Long id) {
        return ResponseEntity.ok(catalog.deleteService(orgId(a), id));
    }

    // ---------------- staff ----------------

    @GetMapping("/staff")
    public ResponseEntity<List<Map<String, Object>>> staff(Authentication a) {
        return ResponseEntity.ok(catalog.staff(orgId(a), false));
    }

    @PostMapping("/staff")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> createStaff(Authentication a, @RequestBody AppointmentCatalogService.StaffRequest body) {
        return ResponseEntity.ok(catalog.saveStaff(orgId(a), null, body));
    }

    @PutMapping("/staff/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> updateStaff(Authentication a, @PathVariable Long id, @RequestBody AppointmentCatalogService.StaffRequest body) {
        return ResponseEntity.ok(catalog.saveStaff(orgId(a), id, body));
    }

    @DeleteMapping("/staff/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> deleteStaff(Authentication a, @PathVariable Long id) {
        return ResponseEntity.ok(catalog.deleteStaff(orgId(a), id));
    }

    @GetMapping("/users")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> users(Authentication a) {
        return ResponseEntity.ok(catalog.organizationUsers(orgId(a)));
    }

    // ---------------- hours / time off ----------------

    @GetMapping("/hours")
    public ResponseEntity<List<Map<String, Object>>> hours(Authentication a, @RequestParam(required = false) Long staffId) {
        return ResponseEntity.ok(catalog.hours(orgId(a), staffId));
    }

    @PutMapping("/hours")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> saveHours(Authentication a, @RequestParam(required = false) Long staffId,
                                                               @RequestBody List<AppointmentCatalogService.HoursRow> body) {
        return ResponseEntity.ok(catalog.saveHours(orgId(a), staffId, body));
    }

    @GetMapping("/time-off")
    public ResponseEntity<List<Map<String, Object>>> timeOff(Authentication a) {
        return ResponseEntity.ok(catalog.timeOff(orgId(a)));
    }

    @PostMapping("/time-off")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> addTimeOff(Authentication a, @RequestBody AppointmentCatalogService.TimeOffRequest body) {
        return ResponseEntity.ok(catalog.addTimeOff(orgId(a), body));
    }

    @DeleteMapping("/time-off/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> deleteTimeOff(Authentication a, @PathVariable Long id) {
        return ResponseEntity.ok(catalog.deleteTimeOff(orgId(a), id));
    }

    // ---------------- availability ----------------

    @GetMapping("/availability")
    public ResponseEntity<List<Map<String, Object>>> availability(Authentication a, @RequestParam Long serviceId,
                                                                  @RequestParam(required = false) Long staffId,
                                                                  @RequestParam String date) {
        Long org = orgId(a);
        ZoneId zone = catalog.zone(catalog.requireSettings(org));
        List<Map<String, Object>> out = new ArrayList<>();
        for (AppointmentAvailabilityService.Slot s : availability.slots(org, serviceId, staffId, LocalDate.parse(date), null)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("start", s.startUtc().atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toOffsetDateTime().toString());
            m.put("staffIds", s.staffIds());
            out.add(m);
        }
        return ResponseEntity.ok(out);
    }

    // ---------------- bookings ----------------

    @GetMapping("/bookings")
    public ResponseEntity<List<Map<String, Object>>> bookings(Authentication a, @RequestParam(required = false) String from,
                                                              @RequestParam(required = false) String to,
                                                              @RequestParam(required = false) String status,
                                                              @RequestParam(required = false) Long staffId) {
        return ResponseEntity.ok(appointments.list(orgId(a), from, to, status, staffId));
    }

    @PostMapping("/bookings")
    public ResponseEntity<Map<String, Object>> book(Authentication a, @RequestBody AppointmentService.BookRequest body) {
        return ResponseEntity.ok(appointments.create(orgId(a), body, AppointmentService.SRC_DASHBOARD, userId(a)));
    }

    @PostMapping("/bookings/{id}/status")
    public ResponseEntity<Map<String, Object>> status(Authentication a, @PathVariable Long id, @RequestBody StatusRequest body) {
        return ResponseEntity.ok(appointments.setStatus(orgId(a), id, body.status()));
    }

    @PostMapping("/bookings/{id}/cancel")
    public ResponseEntity<Map<String, Object>> cancel(Authentication a, @PathVariable Long id, @RequestBody(required = false) CancelRequest body) {
        return ResponseEntity.ok(appointments.cancel(orgId(a), id, false, body == null ? null : body.reason()));
    }

    @PostMapping("/bookings/{id}/reschedule")
    public ResponseEntity<Map<String, Object>> reschedule(Authentication a, @PathVariable Long id,
                                                          @RequestBody AppointmentService.RescheduleRequest body) {
        return ResponseEntity.ok(appointments.reschedule(orgId(a), id, body, false));
    }

    private static Long orgId(Authentication a) {
        if (a != null && a.getDetails() instanceof JwtAuthenticationDetails d && d.getOrganizationId() != null) {
            return d.getOrganizationId();
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This action needs an organization account");
    }

    private static Long userId(Authentication a) {
        return a != null && a.getDetails() instanceof JwtAuthenticationDetails d ? d.getUserId() : null;
    }
}
