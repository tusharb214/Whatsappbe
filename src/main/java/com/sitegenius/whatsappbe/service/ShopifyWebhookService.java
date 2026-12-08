package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitegenius.whatsappbe.entity.EcommerceIntegration;
import com.sitegenius.whatsappbe.entity.EcommerceWebhookEvent;
import com.sitegenius.whatsappbe.repository.EcommerceIntegrationRepository;
import com.sitegenius.whatsappbe.repository.EcommerceWebhookEventRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Receives Shopify webhooks:
 *   1. finds the store by the key in the URL
 *   2. checks Shopify's HMAC signature with THAT store's API secret
 *   3. ignores repeated deliveries (same X-Shopify-Webhook-Id)
 *   4. answers Shopify at once and imports the order in the background
 */
@Slf4j
@Service
public class ShopifyWebhookService {

    public enum Result { OK, DUPLICATE, UNKNOWN_STORE, BAD_SIGNATURE }

    private final EcommerceIntegrationRepository integrationRepository;
    private final EcommerceWebhookEventRepository eventRepository;
    private final ShopifyOrderImporter importer;
    private final SecretCrypto secretCrypto;
    private final ObjectMapper objectMapper;
    private final AccessControlService accessControlService;

    /** One worker: keeps "create" before "updated" for the same order. */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shopify-webhooks");
        t.setDaemon(false);
        return t;
    });

    public ShopifyWebhookService(
            EcommerceIntegrationRepository integrationRepository,
            EcommerceWebhookEventRepository eventRepository,
            ShopifyOrderImporter importer,
            SecretCrypto secretCrypto,
            ObjectMapper objectMapper,
            AccessControlService accessControlService
    ) {
        this.integrationRepository = integrationRepository;
        this.eventRepository = eventRepository;
        this.importer = importer;
        this.secretCrypto = secretCrypto;
        this.objectMapper = objectMapper;
        this.accessControlService = accessControlService;
    }

    public Result receive(String integrationKey, byte[] rawBody, String hmacHeader, String topic, String webhookId) {
        EcommerceIntegration integration = integrationRepository.findByIntegrationKey(integrationKey).orElse(null);
        if (integration == null
                || !EcommerceIntegration.STATUS_ACTIVE.equals(integration.getStatus())
                || integration.getWebhookSecretEncrypted() == null) {
            return Result.UNKNOWN_STORE;
        }

        String secret = secretCrypto.decrypt(integration.getWebhookSecretEncrypted());
        if (!validSignature(rawBody, hmacHeader, secret)) {
            log.warn("Shopify webhook with invalid signature for integration {}", integration.getId());
            return Result.BAD_SIGNATURE;
        }

        String payloadHash = sha256(rawBody);
        String eventId = (webhookId == null || webhookId.isBlank()) ? "hash:" + payloadHash : webhookId.trim();
        if (eventRepository.existsByIntegrationIdAndExternalEventId(integration.getId(), eventId)) {
            return Result.DUPLICATE;
        }

        EcommerceWebhookEvent event = new EcommerceWebhookEvent();
        event.setOrganizationId(integration.getOrganizationId());
        event.setIntegrationId(integration.getId());
        event.setExternalEventId(cut(eventId, 191));
        event.setEventType("ORDER");
        event.setTopic(cut(topic, 100));
        event.setPayloadHash(payloadHash);
        event.setStatus(EcommerceWebhookEvent.STATUS_RECEIVED);
        event.setReceivedAt(LocalDateTime.now());
        try {
            event = eventRepository.save(event);
        } catch (DataIntegrityViolationException e) {
            return Result.DUPLICATE; // two deliveries at the same moment
        }

        integration.setLastWebhookAt(LocalDateTime.now());
        integrationRepository.save(integration);

        // Super admin control: suspended organization or Integrations turned off.
        // Answer 200 (so Shopify keeps the webhook) but do not import.
        if (accessControlService.isOrganizationBlocked(integration.getOrganizationId())
                || !accessControlService.isPathAllowed(integration.getOrganizationId(), "/api/integrations")) {
            event.setStatus(EcommerceWebhookEvent.STATUS_IGNORED);
            event.setErrorMessage("Organization suspended or Integrations not enabled");
            event.setProcessedAt(LocalDateTime.now());
            eventRepository.save(event);
            return Result.OK;
        }

        final Long eventPk = event.getId();
        final Long integrationId = integration.getId();
        final String body = new String(rawBody, StandardCharsets.UTF_8);
        worker.execute(() -> process(eventPk, integrationId, topic, body));
        return Result.OK;
    }

    private void process(Long eventPk, Long integrationId, String topic, String body) {
        EcommerceWebhookEvent event = eventRepository.findById(eventPk).orElse(null);
        if (event == null) {
            return;
        }
        try {
            EcommerceIntegration integration = integrationRepository.findById(integrationId).orElseThrow();
            JsonNode payload = objectMapper.readTree(body);

            String outcome = importer.handle(integration, topic, payload);

            event.setStatus(outcome == null ? EcommerceWebhookEvent.STATUS_PROCESSED : EcommerceWebhookEvent.STATUS_IGNORED);
            event.setErrorMessage(cut(outcome, 1000));
        } catch (Exception e) {
            log.warn("Shopify webhook {} ({}) failed: {}", eventPk, topic, e.getMessage());
            event.setStatus(EcommerceWebhookEvent.STATUS_FAILED);
            event.setErrorMessage(cut(e.getMessage(), 1000));
            event.setPayload(body); // kept only on failure, for retry/troubleshooting
        }
        event.setProcessedAt(LocalDateTime.now());
        eventRepository.save(event);
    }

    // ---------------------------------------------------------

    static boolean validSignature(byte[] body, String header, String secret) {
        if (header == null || header.isBlank() || secret == null) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal(body);
            byte[] given = Base64.getDecoder().decode(header.trim());
            return MessageDigest.isEqual(expected, given);
        } catch (Exception e) {
            return false;
        }
    }

    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (Exception e) {
            return null;
        }
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    @PreDestroy
    void shutdown() {
        worker.shutdown();
        try {
            worker.awaitTermination(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
