package com.sitegenius.whatsappbe.service;

import com.sitegenius.whatsappbe.entity.EcommerceIntegration;
import com.sitegenius.whatsappbe.integration.shopify.ShopifyClient;
import com.sitegenius.whatsappbe.repository.EcommerceIntegrationRepository;
import com.sitegenius.whatsappbe.repository.EcommerceWebhookEventRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Store connections per organization (Shopify in this release).
 *
 * Rules:
 *  - organizationId always comes from the logged-in user (controller), never the browser body
 *  - access token and API secret are encrypted; they are never returned
 *  - methods are intentionally NOT @Transactional: Shopify HTTP calls must not hold a DB transaction
 */
@Slf4j
@Service
public class EcommerceIntegrationService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final EcommerceIntegrationRepository integrationRepository;
    private final EcommerceWebhookEventRepository eventRepository;
    private final ShopifyClient shopifyClient;
    private final SecretCrypto secretCrypto;

    @Value("${app.public-base-url:}")
    private String publicBaseUrl;

    public EcommerceIntegrationService(
            EcommerceIntegrationRepository integrationRepository,
            EcommerceWebhookEventRepository eventRepository,
            ShopifyClient shopifyClient,
            SecretCrypto secretCrypto
    ) {
        this.integrationRepository = integrationRepository;
        this.eventRepository = eventRepository;
        this.shopifyClient = shopifyClient;
        this.secretCrypto = secretCrypto;
    }

    public record ShopifyConnectRequest(
            String storeDomain,
            String accessToken,
            String apiSecret,
            String defaultCountryCode
    ) {
    }

    // =========================================================
    // LIST / VIEW
    // =========================================================

    public List<Map<String, Object>> list(Long organizationId) {
        return integrationRepository.findByOrganizationIdOrderByCreatedAtDesc(organizationId)
                .stream()
                .map(this::view)
                .toList();
    }

    public List<Map<String, Object>> recentEvents(Long organizationId, Long integrationId) {
        find(organizationId, integrationId);
        return eventRepository
                .findTop20ByIntegrationIdAndOrganizationIdOrderByReceivedAtDesc(integrationId, organizationId)
                .stream()
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", e.getId());
                    m.put("topic", e.getTopic());
                    m.put("status", e.getStatus());
                    m.put("error", e.getErrorMessage());
                    m.put("receivedAt", e.getReceivedAt());
                    m.put("processedAt", e.getProcessedAt());
                    return m;
                })
                .toList();
    }

    // =========================================================
    // CONNECT SHOPIFY
    // =========================================================

    public Map<String, Object> connectShopify(Long organizationId, Long userId, ShopifyConnectRequest request) {
        if (!secretCrypto.isReady()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Encryption key (APP_ENCRYPTION_KEY) is not configured on the server");
        }
        if (publicBaseUrl == null || !publicBaseUrl.startsWith("https://")) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "PUBLIC_BASE_URL must be an https:// address so Shopify can send webhooks");
        }

        String domain = normalizeDomain(request.storeDomain());
        String token = required(request.accessToken(), "Admin API access token");
        String secret = required(request.apiSecret(), "API secret key");
        String countryCode = request.defaultCountryCode() == null
                ? "91"
                : request.defaultCountryCode().replaceAll("[^0-9]", "");
        if (countryCode.isEmpty() || countryCode.length() > 4) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Default country code must be digits, e.g. 91");
        }

        // A store can feed only one organization at a time
        integrationRepository
                .findFirstByPlatformAndStoreUrlAndStatus(
                        EcommerceIntegration.PLATFORM_SHOPIFY, domain, EcommerceIntegration.STATUS_ACTIVE)
                .ifPresent(existing -> {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            existing.getOrganizationId().equals(organizationId)
                                    ? "This store is already connected. Use Test or Re-register webhooks."
                                    : "This store is already connected to another account.");
                });

        // 1. Token works?
        ShopifyClient.ShopInfo shop;
        try {
            shop = shopifyClient.shop(domain, token);
        } catch (ShopifyClient.ShopifyException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        // 2. Save (encrypted)
        EcommerceIntegration integration = new EcommerceIntegration();
        integration.setOrganizationId(organizationId);
        integration.setPlatform(EcommerceIntegration.PLATFORM_SHOPIFY);
        integration.setName(cut(shop.name().isBlank() ? domain : shop.name(), 150));
        integration.setStoreUrl(domain);
        integration.setIntegrationKey(newKey());
        integration.setAccessTokenEncrypted(secretCrypto.encrypt(token));
        integration.setWebhookSecretEncrypted(secretCrypto.encrypt(secret));
        integration.setDefaultCountryCode(countryCode);
        integration.setStatus(EcommerceIntegration.STATUS_ACTIVE);
        integration.setCreatedBy(userId);
        integration = integrationRepository.save(integration);

        // 3. Webhooks (failure is shown, connection is kept so the admin can retry)
        registerWebhooks(integration);

        return view(integrationRepository.findById(integration.getId()).orElse(integration));
    }

    // =========================================================
    // TEST / RE-REGISTER / DISCONNECT
    // =========================================================

    public Map<String, Object> test(Long organizationId, Long integrationId) {
        EcommerceIntegration integration = find(organizationId, integrationId);
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            ShopifyClient.ShopInfo shop = shopifyClient.shop(integration.getStoreUrl(), token(integration));
            result.put("ok", true);
            result.put("shopName", shop.name());
            result.put("currency", shop.currency());
            integration.setLastError(null);
        } catch (Exception e) {
            result.put("ok", false);
            result.put("error", e.getMessage());
            integration.setLastError(cut(e.getMessage(), 1000));
        }
        integrationRepository.save(integration);
        return result;
    }

    public Map<String, Object> reRegisterWebhooks(Long organizationId, Long integrationId) {
        EcommerceIntegration integration = find(organizationId, integrationId);
        if (!EcommerceIntegration.STATUS_ACTIVE.equals(integration.getStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This store is disconnected");
        }
        registerWebhooks(integration);
        return view(integrationRepository.findById(integrationId).orElse(integration));
    }

    /**
     * Stops receiving orders. The record is kept (imported orders point at it);
     * secrets are wiped.
     */
    public Map<String, Object> disconnect(Long organizationId, Long integrationId) {
        EcommerceIntegration integration = find(organizationId, integrationId);
        try {
            shopifyClient.removeWebhooks(integration.getStoreUrl(), token(integration), webhookAddress(integration));
        } catch (Exception e) {
            log.warn("Could not remove Shopify webhooks for integration {}: {}", integrationId, e.getMessage());
        }
        integration.setStatus(EcommerceIntegration.STATUS_DISABLED);
        integration.setAccessTokenEncrypted(null);
        integration.setWebhookSecretEncrypted(null);
        integration.setWebhooksRegisteredAt(null);
        integrationRepository.save(integration);
        return view(integration);
    }

    // =========================================================
    // HELPERS
    // =========================================================

    private void registerWebhooks(EcommerceIntegration integration) {
        try {
            shopifyClient.ensureWebhooks(integration.getStoreUrl(), token(integration), webhookAddress(integration));
            integration.setWebhooksRegisteredAt(LocalDateTime.now());
            integration.setLastError(null);
        } catch (Exception e) {
            log.warn("Shopify webhook registration failed for integration {}: {}", integration.getId(), e.getMessage());
            integration.setLastError(cut("Webhook registration failed: " + e.getMessage(), 1000));
        }
        integrationRepository.save(integration);
    }

    public String webhookAddress(EcommerceIntegration integration) {
        String base = publicBaseUrl.endsWith("/")
                ? publicBaseUrl.substring(0, publicBaseUrl.length() - 1)
                : publicBaseUrl;
        return base + "/api/webhooks/shopify/" + integration.getIntegrationKey();
    }

    private String token(EcommerceIntegration integration) {
        if (integration.getAccessTokenEncrypted() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No access token stored for this store");
        }
        return secretCrypto.decrypt(integration.getAccessTokenEncrypted());
    }

    private EcommerceIntegration find(Long organizationId, Long integrationId) {
        return integrationRepository.findByIdAndOrganizationId(integrationId, organizationId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Store connection not found"));
    }

    private Map<String, Object> view(EcommerceIntegration i) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", i.getId());
        m.put("platform", i.getPlatform());
        m.put("name", i.getName());
        m.put("storeDomain", i.getStoreUrl());
        m.put("status", i.getStatus());
        m.put("defaultCountryCode", i.getDefaultCountryCode());
        m.put("hasAccessToken", i.getAccessTokenEncrypted() != null);
        m.put("hasApiSecret", i.getWebhookSecretEncrypted() != null);
        m.put("webhooksRegisteredAt", i.getWebhooksRegisteredAt());
        m.put("lastWebhookAt", i.getLastWebhookAt());
        m.put("lastError", i.getLastError());
        m.put("createdAt", i.getCreatedAt());
        return m;
    }

    /** Accepts "mystore", "mystore.myshopify.com" or "https://mystore.myshopify.com/admin". */
    static String normalizeDomain(String input) {
        String v = required(input, "Store domain").toLowerCase(Locale.ROOT).trim();
        v = v.replaceFirst("^https?://", "");
        int slash = v.indexOf('/');
        if (slash >= 0) {
            v = v.substring(0, slash);
        }
        if (!v.contains(".")) {
            v = v + ".myshopify.com";
        }
        if (!v.matches("^[a-z0-9][a-z0-9-]*\\.myshopify\\.com$")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Enter the store's .myshopify.com address, e.g. mystore.myshopify.com");
        }
        return v;
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + " is required");
        }
        return value.trim();
    }

    private static String newKey() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
