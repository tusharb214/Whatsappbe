package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.MarketingConsentService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * WhatsApp marketing consent of contacts.
 *
 *   GET /api/marketing-consent/contacts               status of every contact (Contacts page)
 *   GET /api/contacts/{id}/marketing-status           status + history
 *   PUT /api/contacts/{id}/marketing-status           {status: OPTED_IN | OPTED_OUT, note} (ADMIN)
 */
@RestController
@PreAuthorize("hasAnyRole('ADMIN', 'AGENT')")
public class MarketingConsentController {

    public record ChangeRequest(String status, String note) {
    }

    private final MarketingConsentService consentService;

    public MarketingConsentController(MarketingConsentService consentService) {
        this.consentService = consentService;
    }

    @GetMapping("/api/marketing-consent/contacts")
    public ResponseEntity<List<Map<String, Object>>> list(Authentication authentication) {
        return ResponseEntity.ok(consentService.listForOrganization(orgId(authentication)));
    }

    @GetMapping("/api/contacts/{id}/marketing-status")
    public ResponseEntity<Map<String, Object>> status(Authentication authentication, @PathVariable Long id) {
        return ResponseEntity.ok(consentService.statusOf(orgId(authentication), id));
    }

    @PutMapping("/api/contacts/{id}/marketing-status")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> change(Authentication authentication, @PathVariable Long id,
                                                      @RequestBody ChangeRequest body) {
        Long userId = authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d ? d.getUserId() : null;
        return ResponseEntity.ok(consentService.adminChange(orgId(authentication), id, body.status(), body.note(), userId));
    }

    private static Long orgId(Authentication authentication) {
        if (authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d && d.getOrganizationId() != null) {
            return d.getOrganizationId();
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This action needs an organization account");
    }
}
