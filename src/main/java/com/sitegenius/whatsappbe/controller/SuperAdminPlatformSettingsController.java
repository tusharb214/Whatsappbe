package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.PlatformRazorpayClient;
import com.sitegenius.whatsappbe.service.PlatformSettingsService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Platform settings (Razorpay keys for wallet recharges, recharge limits). SUPER_ADMIN only.
 * Secrets are write-only: the GET response says only whether they are saved.
 *
 *   GET  /api/super-admin/platform-settings
 *   PUT  /api/super-admin/platform-settings
 *   POST /api/super-admin/platform-settings/test-razorpay
 */
@RestController
@RequestMapping("/api/super-admin/platform-settings")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class SuperAdminPlatformSettingsController {

    private final PlatformSettingsService settings;
    private final PlatformRazorpayClient razorpay;

    public SuperAdminPlatformSettingsController(PlatformSettingsService settings, PlatformRazorpayClient razorpay) {
        this.settings = settings;
        this.razorpay = razorpay;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> get() {
        return ResponseEntity.ok(settings.view());
    }

    @PutMapping
    public ResponseEntity<Map<String, Object>> save(@RequestBody PlatformSettingsService.SaveRequest body, Authentication authentication) {
        Long userId = authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d ? d.getUserId() : null;
        return ResponseEntity.ok(settings.save(body, userId));
    }

    @PostMapping("/test-razorpay")
    public ResponseEntity<Map<String, Object>> testRazorpay() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            razorpay.testConnection();
            m.put("ok", true);
            m.put("message", "Connected to Razorpay with the saved keys.");
        } catch (ResponseStatusException e) {
            m.put("ok", false);
            m.put("message", e.getReason());
        }
        return ResponseEntity.ok(m);
    }
}
