package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.service.EmbeddedSignupService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.sitegenius.whatsappbe.dto.EmbeddedSignupRequest;
import com.sitegenius.whatsappbe.entity.WhatsAppNumber;
import com.sitegenius.whatsappbe.service.WhatsAppNumberService;
import com.sitegenius.whatsappbe.service.WhatsAppOnboardingService;
import com.sitegenius.whatsappbe.repository.WhatsAppNumberRepository;
import org.springframework.security.core.Authentication;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import java.util.Map;

@RestController
@RequestMapping("/api/whatsapp/embedded-signup")
public class EmbeddedSignupController {

    private final EmbeddedSignupService embeddedSignupService;

    private final WhatsAppNumberService whatsappNumberService;

    private final WhatsAppOnboardingService onboardingService;

    private final WhatsAppNumberRepository whatsAppNumberRepository;

    public EmbeddedSignupController(
            EmbeddedSignupService embeddedSignupService,
            WhatsAppNumberService whatsappNumberService,
            WhatsAppOnboardingService onboardingService,
            WhatsAppNumberRepository whatsAppNumberRepository) {
        this.embeddedSignupService = embeddedSignupService;
        this.whatsappNumberService = whatsappNumberService;
        this.onboardingService = onboardingService;
        this.whatsAppNumberRepository = whatsAppNumberRepository;
    }

    @GetMapping("/callback")
    public ResponseEntity<String> callback(
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String error,
            @RequestParam(name = "error_description", required = false) String errorDescription
    ) {

        if (error != null) {
            return ResponseEntity.badRequest().body(
                    "WhatsApp Embedded Signup failed: " +
                            (errorDescription != null ? errorDescription : error)
            );
        }

        if (code == null || code.isBlank()) {
            return ResponseEntity.badRequest()
                    .body("Missing authorization code.");
        }

        // Exchange Meta authorization code for access token
        String accessToken =
                embeddedSignupService.exchangeCodeForAccessToken(code);

        // Do not expose or log the access token
        if (accessToken == null || accessToken.isBlank()) {
            return ResponseEntity.internalServerError()
                    .body("Failed to obtain WhatsApp access token.");
        }

        return ResponseEntity.ok("""
                <!DOCTYPE html>
                <html>
                <head>
                    <title>WhatsApp Connected</title>
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                </head>
                <body style="font-family: Arial; text-align: center; padding: 60px;">
                    <h2>WhatsApp Connected Successfully</h2>
                    <p>Your WhatsApp Business account authorization was received.</p>
                    <p>You can close this window.</p>
                </body>
                </html>
                """);
    }



    @PostMapping("/connect")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> connect(
            @RequestBody EmbeddedSignupRequest request) {

        if (request.code() == null || request.code().isBlank()
                || request.wabaId() == null || request.wabaId().isBlank()
                || request.phoneNumberId() == null
                || request.phoneNumberId().isBlank()) {
            return ResponseEntity.badRequest().body(
                    Map.of("message", "Missing signup details"));
        }

        try {
            String accessToken =
                    embeddedSignupService.exchangeCodeForAccessToken(
                            request.code());

            boolean verified =
                    embeddedSignupService.wabaContainsPhone(
                            request.wabaId(),
                            request.phoneNumberId(),
                            accessToken);

            if (!verified) {
                return ResponseEntity.badRequest().body(
                        Map.of("message",
                                "Phone number verification failed"));
            }

            Map<?, ?> details =
                    embeddedSignupService.getPhoneDetails(
                            request.phoneNumberId(),
                            accessToken);

            Object phoneValue = details.get("display_phone_number");

            if (phoneValue == null) {
                return ResponseEntity.badRequest().body(
                        Map.of("message",
                                "Meta did not return the phone number"));
            }

            String phoneNumber = phoneValue.toString();

            Object nameValue = details.get("verified_name");
            String displayName = nameValue == null
                    ? phoneNumber
                    : nameValue.toString();

            WhatsAppNumber saved =
                    whatsappNumberService.saveEmbeddedSignupNumber(
                            phoneNumber,
                            displayName,
                            request.phoneNumberId(),
                            request.wabaId(),
                            accessToken);

            // Follow-up steps (webhooks, registration, catalog).
            // The number is already saved: these steps can never fail
            // or block the connection. Failures are stored and can be retried.
            Map<String, Object> onboarding;
            try {
                onboarding = onboardingService.run(saved);
            } catch (Throwable t) {
                onboarding = Map.of(
                        "errors", List.of("Onboarding could not run. Use Retry."));
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", saved.getId());
            body.put("phoneNumber", saved.getPhoneNumber());
            body.put("displayName", saved.getDisplayName());
            body.put("status", saved.getStatus());
            body.put("onboarding", onboarding);

            return ResponseEntity.ok(body);

        } catch (Exception exception) {
            // Never log or return access tokens or authorization codes.
            return ResponseEntity.badRequest().body(
                    Map.of("message",
                            "Connection failed. Check Meta configuration and permissions."));
        }
    }

    // =========================================================
    // ONBOARDING STATUS / RETRY (own organization only)
    // =========================================================

    @GetMapping("/onboarding")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> onboardingStatus(Authentication authentication) {

        WhatsAppNumber number = activeNumberOf(authentication);

        if (number == null) {
            return ResponseEntity.badRequest().body(
                    Map.of("message", "No active WhatsApp number for this organization"));
        }

        return ResponseEntity.ok(onboardingService.status(number, null, null));
    }

    @PostMapping("/onboarding/retry")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> retryOnboarding(Authentication authentication) {

        WhatsAppNumber number = activeNumberOf(authentication);

        if (number == null) {
            return ResponseEntity.badRequest().body(
                    Map.of("message", "No active WhatsApp number for this organization"));
        }

        return ResponseEntity.ok(onboardingService.run(number));
    }

    private WhatsAppNumber activeNumberOf(Authentication authentication) {
        Long organizationId;
        try {
            Object details = authentication.getDetails();
            Object value = details.getClass().getMethod("getOrganizationId").invoke(details);
            organizationId = Long.valueOf(value.toString());
        } catch (Exception e) {
            throw new RuntimeException("Unable to determine organization from authentication", e);
        }

        return whatsAppNumberRepository
                .findFirstByOrganizationIdAndStatus(organizationId, "ACTIVE")
                .orElse(null);
    }
}
