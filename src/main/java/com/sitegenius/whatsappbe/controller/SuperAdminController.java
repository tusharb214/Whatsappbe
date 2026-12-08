package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.SuperAdminService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Super admin control panel API. SUPER_ADMIN only.
 *
 * Overview
 *   GET  /api/super-admin/summary
 *   GET  /api/super-admin/organizations
 *   GET  /api/super-admin/organizations/{id}
 *   PUT  /api/super-admin/organizations/{id}/status            {status}
 * Features (defined by the super admin; none built in)
 *   GET    /api/super-admin/features
 *   POST   /api/super-admin/features
 *   PUT    /api/super-admin/features/{id}
 *   DELETE /api/super-admin/features/{id}
 *   PUT    /api/super-admin/features/{id}/all-organizations     {enabled}
 *   GET    /api/super-admin/organizations/{id}/features
 *   PUT    /api/super-admin/organizations/{id}/features/{featureId}  {enabled}
 * Users
 *   PUT  /api/super-admin/users/{id}/status                     {status}
 * Billing
 *   PUT    /api/super-admin/organizations/{id}/subscription
 *   POST   /api/super-admin/organizations/{id}/payments
 *   DELETE /api/super-admin/organizations/{id}/payments/{paymentId}
 */
@RestController
@RequestMapping("/api/super-admin")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class SuperAdminController {

    public record EnabledRequest(Boolean enabled) {
    }

    public record StatusRequest(String status) {
    }

    private final SuperAdminService service;

    public SuperAdminController(SuperAdminService service) {
        this.service = service;
    }

    // ---------------- overview ----------------

    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> summary() {
        return ResponseEntity.ok(service.summary());
    }

    @GetMapping("/organizations")
    public ResponseEntity<List<Map<String, Object>>> organizations() {
        return ResponseEntity.ok(service.organizationsOverview());
    }

    @GetMapping("/organizations/{id}")
    public ResponseEntity<Map<String, Object>> organization(@PathVariable Long id) {
        return ResponseEntity.ok(service.organizationDetail(id));
    }

    @PutMapping("/organizations/{id}/status")
    public ResponseEntity<Map<String, Object>> organizationStatus(@PathVariable Long id, @RequestBody StatusRequest body) {
        return ResponseEntity.ok(service.setOrganizationStatus(id, body.status()));
    }

    // ---------------- features ----------------

    @GetMapping("/features")
    public ResponseEntity<List<Map<String, Object>>> features() {
        return ResponseEntity.ok(service.listFeatures());
    }

    @PostMapping("/features")
    public ResponseEntity<Map<String, Object>> createFeature(@RequestBody SuperAdminService.FeatureRequest body) {
        return ResponseEntity.ok(service.createFeature(body));
    }

    @PutMapping("/features/{id}")
    public ResponseEntity<Map<String, Object>> updateFeature(@PathVariable Long id,
                                                             @RequestBody SuperAdminService.FeatureRequest body) {
        return ResponseEntity.ok(service.updateFeature(id, body));
    }

    @DeleteMapping("/features/{id}")
    public ResponseEntity<Void> deleteFeature(@PathVariable Long id) {
        service.deleteFeature(id);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/features/{id}/all-organizations")
    public ResponseEntity<Map<String, Object>> featureForAll(@PathVariable Long id, @RequestBody EnabledRequest body,
                                                             Authentication authentication) {
        return ResponseEntity.ok(service.setFeatureForAll(id, Boolean.TRUE.equals(body.enabled()), userId(authentication)));
    }

    @GetMapping("/organizations/{id}/features")
    public ResponseEntity<List<Map<String, Object>>> organizationFeatures(@PathVariable Long id) {
        return ResponseEntity.ok(service.organizationFeatures(id));
    }

    @PutMapping("/organizations/{id}/features/{featureId}")
    public ResponseEntity<List<Map<String, Object>>> setOrganizationFeature(@PathVariable Long id,
                                                                            @PathVariable Long featureId,
                                                                            @RequestBody EnabledRequest body,
                                                                            Authentication authentication) {
        return ResponseEntity.ok(service.setOrganizationFeature(id, featureId,
                Boolean.TRUE.equals(body.enabled()), userId(authentication)));
    }

    // ---------------- users ----------------

    @PutMapping("/users/{id}/status")
    public ResponseEntity<Map<String, Object>> userStatus(@PathVariable Long id, @RequestBody StatusRequest body) {
        return ResponseEntity.ok(service.setUserStatus(id, body.status()));
    }

    // ---------------- billing ----------------

    @PutMapping("/organizations/{id}/subscription")
    public ResponseEntity<Map<String, Object>> subscription(@PathVariable Long id,
                                                            @RequestBody SuperAdminService.SubscriptionRequest body) {
        return ResponseEntity.ok(service.saveSubscription(id, body));
    }

    @PostMapping("/organizations/{id}/payments")
    public ResponseEntity<Map<String, Object>> addPayment(@PathVariable Long id,
                                                          @RequestBody SuperAdminService.PaymentRequest body,
                                                          Authentication authentication) {
        return ResponseEntity.ok(service.addPayment(id, body, userId(authentication)));
    }

    @DeleteMapping("/organizations/{id}/payments/{paymentId}")
    public ResponseEntity<Map<String, Object>> deletePayment(@PathVariable Long id, @PathVariable Long paymentId) {
        return ResponseEntity.ok(service.deletePayment(id, paymentId));
    }

    private static Long userId(Authentication authentication) {
        return authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d
                ? d.getUserId()
                : null;
    }
}
