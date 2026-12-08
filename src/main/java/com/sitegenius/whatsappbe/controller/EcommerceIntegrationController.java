package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.EcommerceIntegrationService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * Online store connections of the logged-in user's organization.
 *
 * GET    /api/integrations                    list
 * POST   /api/integrations/shopify            connect a Shopify store
 * POST   /api/integrations/{id}/test          check the token
 * POST   /api/integrations/{id}/webhooks      register webhooks again
 * GET    /api/integrations/{id}/events        last 20 webhooks received
 * DELETE /api/integrations/{id}               disconnect
 */
@RestController
@RequestMapping("/api/integrations")
public class EcommerceIntegrationController {

    private final EcommerceIntegrationService service;

    public EcommerceIntegrationController(EcommerceIntegrationService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> list(Authentication authentication) {
        return ResponseEntity.ok(service.list(organizationId(authentication)));
    }

    @PostMapping("/shopify")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> connectShopify(
            @RequestBody EcommerceIntegrationService.ShopifyConnectRequest request,
            Authentication authentication
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.connectShopify(organizationId(authentication), userId(authentication), request));
    }

    @PostMapping("/{id}/test")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> test(@PathVariable Long id, Authentication authentication) {
        return ResponseEntity.ok(service.test(organizationId(authentication), id));
    }

    @PostMapping("/{id}/webhooks")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> webhooks(@PathVariable Long id, Authentication authentication) {
        return ResponseEntity.ok(service.reRegisterWebhooks(organizationId(authentication), id));
    }

    @GetMapping("/{id}/events")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<List<Map<String, Object>>> events(@PathVariable Long id, Authentication authentication) {
        return ResponseEntity.ok(service.recentEvents(organizationId(authentication), id));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> disconnect(@PathVariable Long id, Authentication authentication) {
        return ResponseEntity.ok(service.disconnect(organizationId(authentication), id));
    }

    private static Long organizationId(Authentication authentication) {
        if (authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d
                && d.getOrganizationId() != null) {
            return d.getOrganizationId();
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No organization on this account");
    }

    private static Long userId(Authentication authentication) {
        if (authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d) {
            return d.getUserId();
        }
        return null;
    }
}
