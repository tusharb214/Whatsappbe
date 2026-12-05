package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitegenius.whatsappbe.entity.OrganizationCatalogSettings;
import com.sitegenius.whatsappbe.entity.WhatsAppNumber;
import com.sitegenius.whatsappbe.repository.OrganizationCatalogSettingsRepository;
import com.sitegenius.whatsappbe.repository.WhatsAppNumberRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-organization Meta catalog connection.
 *
 * Every catalog call in the platform resolves the catalog of the
 * organization it is working for through this service. There is no
 * application-wide catalog id or catalog token.
 */
@Service
public class CatalogSettingsService {

    private static final Logger log =
            LoggerFactory.getLogger(CatalogSettingsService.class);

    /** Catalog ids are numeric Meta object ids. */
    private static final String CATALOG_ID_PATTERN = "^[0-9]{5,30}$";

    /** Thrown when an organization has not connected a catalog yet. */
    public static class CatalogNotConfiguredException extends RuntimeException {
        public CatalogNotConfiguredException(String message) {
            super(message);
        }
    }

    /** Catalog id + the token to use for it, resolved for one organization. */
    public record CatalogConnection(
            String catalogId,
            String accessToken,
            boolean usingWhatsAppToken
    ) {
    }

    private final OrganizationCatalogSettingsRepository settingsRepository;
    private final WhatsAppNumberRepository whatsAppNumberRepository;
    private final SecretCrypto crypto;
    private final ObjectMapper objectMapper;
    private final RestClient restClient = RestClient.builder().build();

    @Value("${whatsapp.meta.graph-api-url:https://graph.facebook.com}")
    private String graphApiUrl;

    @Value("${whatsapp.meta.graph-api-version:v23.0}")
    private String graphApiVersion;

    public CatalogSettingsService(
            OrganizationCatalogSettingsRepository settingsRepository,
            WhatsAppNumberRepository whatsAppNumberRepository,
            SecretCrypto crypto,
            ObjectMapper objectMapper
    ) {
        this.settingsRepository = settingsRepository;
        this.whatsAppNumberRepository = whatsAppNumberRepository;
        this.crypto = crypto;
        this.objectMapper = objectMapper;
    }

    // =========================================================
    // RESOLVE (used by WhatsAppCloudApiService)
    // =========================================================

    /**
     * Catalog id of this organization (for sending product messages,
     * which are sent with the organization's WhatsApp token).
     */
    // NOTE: intentionally NOT @Transactional. These are called inside other
    // transactions (e.g. ProductService.createProduct). If a transactional
    // proxy threw CatalogNotConfiguredException here, Spring would mark the
    // caller's transaction rollback-only and the product save would be lost.
    public String resolveCatalogId(Long organizationId) {
        return requireSettings(organizationId).getCatalogId();
    }

    /**
     * Catalog id + token of this organization (for Catalog API calls).
     */
    public CatalogConnection resolveConnection(Long organizationId) {

        OrganizationCatalogSettings settings = requireSettings(organizationId);

        if (!isBlank(settings.getAccessTokenEnc())) {
            if (!crypto.isReady()) {
                throw new CatalogNotConfiguredException(
                        "The server encryption key is not configured, so the saved catalog token cannot be read.");
            }
            return new CatalogConnection(
                    settings.getCatalogId(),
                    crypto.decrypt(settings.getAccessTokenEnc()),
                    false
            );
        }

        WhatsAppNumber number = activeNumber(organizationId);

        if (number == null || isBlank(number.getAccessToken())) {
            throw new CatalogNotConfiguredException(
                    "No catalog token saved and no active WhatsApp number token found for this organization.");
        }

        return new CatalogConnection(settings.getCatalogId(), number.getAccessToken(), true);
    }

    // =========================================================
    // SETTINGS SCREEN
    // =========================================================

    @Transactional(readOnly = true)
    public Map<String, Object> getView(Long organizationId) {
        return view(organizationId, settingsRepository.findByOrganizationId(organizationId).orElse(null));
    }

    /**
     * Save this organization's catalog id and (optionally) its own catalog
     * token, then test the connection with Meta.
     *
     * @param accessToken      new token; null/blank = keep the saved one
     * @param clearAccessToken true = remove the saved token and use the
     *                         organization's WhatsApp number token
     */
    @Transactional
    public Map<String, Object> save(
            Long organizationId,
            String catalogId,
            String accessToken,
            boolean clearAccessToken
    ) {
        String cleanCatalogId = catalogId == null ? "" : catalogId.trim();

        if (!cleanCatalogId.matches(CATALOG_ID_PATTERN)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Catalog ID must be the numeric ID from Meta Commerce Manager.");
        }

        OrganizationCatalogSettings settings = settingsRepository
                .findByOrganizationId(organizationId)
                .orElseGet(() -> {
                    OrganizationCatalogSettings created = new OrganizationCatalogSettings();
                    created.setOrganizationId(organizationId);
                    return created;
                });

        if (!cleanCatalogId.equals(settings.getCatalogId())) {
            settings.setCatalogName(null);
            settings.setLastVerifiedAt(null);
        }
        settings.setCatalogId(cleanCatalogId);

        String cleanToken = accessToken == null ? "" : accessToken.trim();

        if (clearAccessToken) {
            settings.setAccessTokenEnc(null);
        } else if (!cleanToken.isEmpty()) {
            if (!crypto.isReady()) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "The server encryption key is not configured. Ask your administrator.");
            }
            if (cleanToken.length() < 20 || cleanToken.contains(" ")) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "This does not look like a Meta access token.");
            }
            settings.setAccessTokenEnc(crypto.encrypt(cleanToken));
        }

        settingsRepository.save(settings);

        verify(settings);

        settingsRepository.save(settings);

        return view(organizationId, settings);
    }

    /** Test the saved connection with Meta and store the result. */
    @Transactional
    public Map<String, Object> test(Long organizationId) {

        OrganizationCatalogSettings settings = settingsRepository
                .findByOrganizationId(organizationId)
                .orElse(null);

        if (settings == null || isBlank(settings.getCatalogId())) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Save your Catalog ID first.");
        }

        verify(settings);
        settingsRepository.save(settings);

        return view(organizationId, settings);
    }

    /**
     * Catalogs already connected to THIS organization's WhatsApp Business
     * Account, read with this organization's own WhatsApp token.
     */
    @Transactional(readOnly = true)
    public List<Map<String, String>> detectFromWhatsApp(Long organizationId) {

        WhatsAppNumber number = activeNumber(organizationId);

        if (number == null || isBlank(number.getWabaId()) || isBlank(number.getAccessToken())) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Connect your WhatsApp number first.");
        }

        String url = graphApiUrl + "/" + graphApiVersion + "/"
                + number.getWabaId() + "/product_catalogs?fields=id,name";

        try {
            String body = restClient.get()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + number.getAccessToken())
                    .retrieve()
                    .body(String.class);

            List<Map<String, String>> catalogs = new ArrayList<>();
            JsonNode data = objectMapper.readTree(body).path("data");

            for (JsonNode node : data) {
                Map<String, String> item = new LinkedHashMap<>();
                item.put("id", node.path("id").asText(""));
                item.put("name", node.path("name").asText(""));
                catalogs.add(item);
            }
            return catalogs;

        } catch (HttpStatusCodeException e) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Meta: " + metaErrorMessage(e));
        } catch (Exception e) {
            log.warn("Catalog detection failed for organization {}: {}", organizationId, e.getMessage());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Could not reach Meta. Try again.");
        }
    }

    /**
     * Used right after Embedded Signup.
     * Saves the catalog connected to THIS organization's WABA, but only when
     * the organization has no catalog yet and exactly one catalog is found.
     * Never overwrites an existing catalog connection.
     *
     * Intentionally NOT @Transactional (called from onboarding, which must
     * never fail the signup).
     *
     * @return ALREADY_CONFIGURED | CONNECTED | ERROR | NONE_FOUND | MULTIPLE_FOUND
     */
    public String autoConnectFromWhatsApp(Long organizationId) {

        OrganizationCatalogSettings existing = settingsRepository
                .findByOrganizationId(organizationId)
                .orElse(null);

        if (existing != null && !isBlank(existing.getCatalogId())) {
            return "ALREADY_CONFIGURED";
        }

        List<Map<String, String>> catalogs = detectFromWhatsApp(organizationId);

        if (catalogs.isEmpty()) {
            return "NONE_FOUND";
        }
        if (catalogs.size() > 1) {
            return "MULTIPLE_FOUND";
        }

        Map<String, Object> result = save(organizationId, catalogs.get(0).get("id"), null, false);

        return String.valueOf(result.get("status"));
    }

    // =========================================================
    // INTERNAL
    // =========================================================

    private void verify(OrganizationCatalogSettings settings) {

        settings.setLastVerifiedAt(LocalDateTime.now());

        CatalogConnection connection;
        try {
            connection = resolveConnection(settings.getOrganizationId());
        } catch (CatalogNotConfiguredException e) {
            settings.setStatus(OrganizationCatalogSettings.STATUS_ERROR);
            settings.setLastError(truncate(e.getMessage()));
            return;
        }

        String url = graphApiUrl + "/" + graphApiVersion + "/"
                + connection.catalogId() + "?fields=id,name";

        try {
            String body = restClient.get()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + connection.accessToken())
                    .retrieve()
                    .body(String.class);

            JsonNode json = objectMapper.readTree(body);
            settings.setCatalogName(json.path("name").asText(null));
            settings.setStatus(OrganizationCatalogSettings.STATUS_CONNECTED);
            settings.setLastError(null);

        } catch (HttpStatusCodeException e) {
            settings.setStatus(OrganizationCatalogSettings.STATUS_ERROR);
            settings.setLastError(truncate(
                    (connection.usingWhatsAppToken()
                            ? "Using the WhatsApp number token. "
                            : "Using the saved catalog token. ")
                            + "Meta: " + metaErrorMessage(e)));

        } catch (Exception e) {
            log.warn("Catalog verification failed for organization {}: {}",
                    settings.getOrganizationId(), e.getMessage());
            settings.setStatus(OrganizationCatalogSettings.STATUS_ERROR);
            settings.setLastError("Could not reach Meta. Try again.");
        }
    }

    private OrganizationCatalogSettings requireSettings(Long organizationId) {

        if (organizationId == null) {
            throw new CatalogNotConfiguredException("Organization is required");
        }

        OrganizationCatalogSettings settings = settingsRepository
                .findByOrganizationId(organizationId)
                .orElse(null);

        if (settings == null || isBlank(settings.getCatalogId())) {
            throw new CatalogNotConfiguredException(
                    "WhatsApp catalog is not connected for this organization. "
                            + "Open Settings > WhatsApp Catalog.");
        }
        return settings;
    }

    private WhatsAppNumber activeNumber(Long organizationId) {
        return whatsAppNumberRepository
                .findFirstByOrganizationIdAndStatus(organizationId, "ACTIVE")
                .orElse(null);
    }

    private Map<String, Object> view(Long organizationId, OrganizationCatalogSettings settings) {

        WhatsAppNumber number = activeNumber(organizationId);

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("catalogId", settings == null ? "" : nullToEmpty(settings.getCatalogId()));
        map.put("catalogName", settings == null ? "" : nullToEmpty(settings.getCatalogName()));
        map.put("status", settings == null
                ? OrganizationCatalogSettings.STATUS_NOT_CONFIGURED
                : settings.getStatus());
        map.put("hasCatalogToken", settings != null && !isBlank(settings.getAccessTokenEnc()));
        map.put("usesWhatsAppToken", settings == null || isBlank(settings.getAccessTokenEnc()));
        map.put("lastVerifiedAt", settings == null ? null : settings.getLastVerifiedAt());
        map.put("lastError", settings == null ? null : settings.getLastError());
        map.put("whatsAppConnected", number != null
                && !isBlank(number.getWabaId())
                && !isBlank(number.getAccessToken()));
        map.put("encryptionReady", crypto.isReady());
        return map;
    }

    /** Meta's human-readable error message, never the request or token. */
    private String metaErrorMessage(HttpStatusCodeException e) {
        try {
            JsonNode error = objectMapper.readTree(e.getResponseBodyAsString()).path("error");
            String message = error.path("message").asText("");
            String code = error.path("code").asText("");
            if (!message.isBlank()) {
                return code.isBlank() ? message : message + " (code " + code + ")";
            }
        } catch (Exception ignored) {
            // fall through
        }
        return "HTTP " + e.getStatusCode().value();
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

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
