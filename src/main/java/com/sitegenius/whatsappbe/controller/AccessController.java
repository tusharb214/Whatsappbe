package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.AccessControlService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the logged-in user's organization may see. The frontend hides menu items
 * and pages listed in blockedUiPaths.
 */
@RestController
@RequestMapping("/api/me")
public class AccessController {

    private final AccessControlService accessControlService;

    public AccessController(AccessControlService accessControlService) {
        this.accessControlService = accessControlService;
    }

    @GetMapping("/access")
    public ResponseEntity<Map<String, Object>> access(Authentication authentication) {
        Map<String, Object> body = new LinkedHashMap<>();
        boolean superAdmin = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_SUPER_ADMIN".equals(a.getAuthority()));
        Long orgId = authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d
                ? d.getOrganizationId()
                : null;

        if (superAdmin || orgId == null) {
            body.put("blockedUiPaths", List.of());
            body.put("blockedFeatures", List.of());
            return ResponseEntity.ok(body);
        }
        body.put("blockedUiPaths", accessControlService.blockedUiPaths(orgId));
        body.put("blockedFeatures", accessControlService.blockedFeatures(orgId).stream()
                .map(f -> Map.of("code", f.code(), "name", f.name()))
                .toList());
        return ResponseEntity.ok(body);
    }
}
