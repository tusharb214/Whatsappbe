package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.WhatsAppTemplateService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * WhatsApp message templates of the logged-in user's organization.
 *
 *   GET    /api/templates?status=&category=
 *   GET    /api/templates/{id}
 *   POST   /api/templates/sync          import / refresh from Meta
 *   POST   /api/templates               create and submit to Meta (ADMIN)
 *   DELETE /api/templates/{id}          delete at Meta (ADMIN)
 */
@RestController
@RequestMapping("/api/templates")
@PreAuthorize("hasAnyRole('ADMIN', 'AGENT')")
public class WhatsAppTemplateController {

    private final WhatsAppTemplateService templateService;

    public WhatsAppTemplateController(WhatsAppTemplateService templateService) {
        this.templateService = templateService;
    }

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list(Authentication authentication,
                                                          @RequestParam(required = false) String status,
                                                          @RequestParam(required = false) String category) {
        return ResponseEntity.ok(templateService.list(orgId(authentication), status, category));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(Authentication authentication, @PathVariable Long id) {
        return ResponseEntity.ok(templateService.get(orgId(authentication), id));
    }

    @PostMapping("/sync")
    public ResponseEntity<Map<String, Object>> sync(Authentication authentication) {
        return ResponseEntity.ok(templateService.sync(orgId(authentication)));
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> create(Authentication authentication,
                                                      @RequestBody WhatsAppTemplateService.CreateRequest body) {
        return ResponseEntity.ok(templateService.create(orgId(authentication), body));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Void> delete(Authentication authentication, @PathVariable Long id) {
        templateService.delete(orgId(authentication), id);
        return ResponseEntity.noContent().build();
    }

    private static Long orgId(Authentication authentication) {
        if (authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d && d.getOrganizationId() != null) {
            return d.getOrganizationId();
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This action needs an organization account");
    }
}
