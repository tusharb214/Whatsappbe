package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitegenius.whatsappbe.entity.WhatsAppNumber;
import com.sitegenius.whatsappbe.repository.WhatsAppNumberRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Follow-up steps after a number is connected through Embedded Signup:
 *
 *   1. subscribe the app to the organization's WABA webhooks
 *   2. register the phone number for the Cloud API (only if not registered yet)
 *   3. auto-connect the catalog of the organization's WABA (only if none saved)
 *
 * Rules:
 *   - every step uses THAT organization's own token
 *   - every step is independent; a failing step never throws to the caller
 *   - the number is always already saved before this runs
 *   - an already-registered number is never re-registered (its PIN is never changed)
 */
@Service
public class WhatsAppOnboardingService {

    private static final Logger log =
            LoggerFactory.getLogger(WhatsAppOnboardingService.class);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final EmbeddedSignupService embeddedSignupService;
    private final CatalogSettingsService catalogSettingsService;
    private final WhatsAppNumberRepository whatsAppNumberRepository;
    private final SecretCrypto crypto;
    private final ObjectMapper objectMapper;

    public WhatsAppOnboardingService(
            EmbeddedSignupService embeddedSignupService,
            CatalogSettingsService catalogSettingsService,
            WhatsAppNumberRepository whatsAppNumberRepository,
            SecretCrypto crypto,
            ObjectMapper objectMapper
    ) {
        this.embeddedSignupService = embeddedSignupService;
        this.catalogSettingsService = catalogSettingsService;
        this.whatsAppNumberRepository = whatsAppNumberRepository;
        this.crypto = crypto;
        this.objectMapper = objectMapper;
    }

    /**
     * Run all steps for one number. Never throws.
     */
    public Map<String, Object> run(WhatsAppNumber number) {

        List<String> errors = new ArrayList<>();
        String catalogResult = "SKIPPED";

        Long organizationId = number.getOrganization() == null
                ? null
                : number.getOrganization().getId();

        String token = number.getAccessToken();

        if (isBlank(token) || isBlank(number.getWabaId()) || isBlank(number.getPhoneNumberId())) {
            errors.add("Number is missing WABA ID, phone number ID or token.");
        } else {

            // ---------- 1. webhooks ----------
            try {
                embeddedSignupService.subscribeAppToWaba(number.getWabaId(), token);
                number.setWebhookSubscribedAt(LocalDateTime.now());
            } catch (Exception e) {
                errors.add("Webhook subscription: " + reason(e));
            }

            // ---------- 2. phone registration ----------
            if (number.getPhoneRegisteredAt() == null) {
                try {
                    if (embeddedSignupService.isRegisteredOnCloudApi(number.getPhoneNumberId(), token)) {
                        // Already registered: record it, never register again.
                        number.setPhoneRegisteredAt(LocalDateTime.now());
                    } else if (!crypto.isReady()) {
                        errors.add("Phone registration: server encryption key is not configured, "
                                + "so the registration PIN cannot be stored safely.");
                    } else {
                        String pin = existingOrNewPin(number);
                        embeddedSignupService.registerPhoneNumber(number.getPhoneNumberId(), token, pin);
                        number.setPhoneRegisteredAt(LocalDateTime.now());
                    }
                } catch (Exception e) {
                    errors.add("Phone registration: " + reason(e));
                }
            }

            // ---------- 3. catalog ----------
            if (organizationId != null) {
                try {
                    catalogResult = catalogSettingsService.autoConnectFromWhatsApp(organizationId);
                } catch (Exception e) {
                    catalogResult = "ERROR";
                    errors.add("Catalog detection: " + reason(e));
                }
            }
        }

        number.setOnboardingCheckedAt(LocalDateTime.now());
        number.setOnboardingError(errors.isEmpty() ? null : truncate(String.join(" | ", errors)));

        try {
            whatsAppNumberRepository.save(number);
        } catch (Exception e) {
            log.warn("Could not store onboarding result for number {}: {}", number.getId(), e.getMessage());
        }

        return status(number, catalogResult, errors);
    }

    /** Current onboarding state of a number (no secrets). */
    public Map<String, Object> status(WhatsAppNumber number, String catalogResult, List<String> errors) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("numberId", number.getId());
        map.put("webhookSubscribed", number.getWebhookSubscribedAt() != null);
        map.put("webhookSubscribedAt", number.getWebhookSubscribedAt());
        map.put("phoneRegistered", number.getPhoneRegisteredAt() != null);
        map.put("phoneRegisteredAt", number.getPhoneRegisteredAt());
        map.put("catalog", catalogResult);
        map.put("checkedAt", number.getOnboardingCheckedAt());
        map.put("errors", errors != null ? errors
                : (number.getOnboardingError() == null ? List.of()
                : List.of(number.getOnboardingError().split(" \\| "))));
        return map;
    }

    /**
     * Keep the stored PIN if there is one (re-registration must use the same
     * PIN); otherwise create and store a new random 6-digit PIN BEFORE calling
     * Meta, so it can never be lost.
     */
    private String existingOrNewPin(WhatsAppNumber number) {

        if (!isBlank(number.getRegistrationPinEnc())) {
            return crypto.decrypt(number.getRegistrationPinEnc());
        }

        String pin = String.format("%06d", RANDOM.nextInt(1_000_000));
        number.setRegistrationPinEnc(crypto.encrypt(pin));
        whatsAppNumberRepository.save(number);
        return pin;
    }

    /** Meta's readable error message; never tokens or request data. */
    private String reason(Exception e) {
        if (e instanceof HttpStatusCodeException http) {
            try {
                JsonNode error = objectMapper.readTree(http.getResponseBodyAsString()).path("error");
                String message = error.path("message").asText("");
                String code = error.path("code").asText("");
                if (!message.isBlank()) {
                    return code.isBlank() ? message : message + " (code " + code + ")";
                }
            } catch (Exception ignored) {
                // fall through
            }
            return "HTTP " + http.getStatusCode().value();
        }
        if (e instanceof ResponseStatusException rse && rse.getReason() != null) {
            return rse.getReason();
        }
        log.warn("Onboarding step failed: {}", e.getMessage());
        return e.getMessage() == null ? "Unexpected error" : truncate(e.getMessage());
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 1000 ? value : value.substring(0, 1000);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
