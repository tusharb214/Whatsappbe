package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.service.CatalogSettingsService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Each organization connects its OWN Meta product catalog here.
 * The organization always comes from the logged-in user's token.
 * The catalog token is encrypted and is never sent back to the browser.
 */
@RestController
@RequestMapping("/api/catalog-settings")
public class CatalogSettingsController {

    public record SaveRequest(
            String catalogId,
            String accessToken,
            Boolean clearAccessToken
    ) {
    }

    private final CatalogSettingsService catalogSettingsService;

    public CatalogSettingsController(CatalogSettingsService catalogSettingsService) {
        this.catalogSettingsService = catalogSettingsService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> get(Authentication authentication) {
        return ResponseEntity.ok(
                catalogSettingsService.getView(organizationId(authentication)));
    }

    @PutMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> save(
            @RequestBody SaveRequest request,
            Authentication authentication
    ) {
        return ResponseEntity.ok(
                catalogSettingsService.save(
                        organizationId(authentication),
                        request.catalogId(),
                        request.accessToken(),
                        Boolean.TRUE.equals(request.clearAccessToken())
                ));
    }

    @PostMapping("/test")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> test(Authentication authentication) {
        return ResponseEntity.ok(
                catalogSettingsService.test(organizationId(authentication)));
    }

    @GetMapping("/detect")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<List<Map<String, String>>> detect(Authentication authentication) {
        return ResponseEntity.ok(
                catalogSettingsService.detectFromWhatsApp(organizationId(authentication)));
    }

    /** Same organization lookup as PaymentSettingsController. */
    private Long organizationId(Authentication authentication) {
        try {
            Object details = authentication.getDetails();
            Object value = details.getClass().getMethod("getOrganizationId").invoke(details);
            return Long.valueOf(value.toString());
        } catch (Exception e) {
            throw new RuntimeException("Unable to determine organization from authentication", e);
        }
    }
}
