package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.service.ShopifyWebhookService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Public endpoint Shopify calls. Security = the HMAC signature, checked with the
 * store's own API secret (see ShopifyWebhookService). The key in the URL only
 * says WHICH store connection this is.
 */
@RestController
@RequestMapping("/api/webhooks/shopify")
public class ShopifyWebhookController {

    private final ShopifyWebhookService service;

    public ShopifyWebhookController(ShopifyWebhookService service) {
        this.service = service;
    }

    @PostMapping("/{integrationKey}")
    public ResponseEntity<Void> receive(
            @PathVariable String integrationKey,
            @RequestBody(required = false) byte[] body,
            @RequestHeader(value = "X-Shopify-Hmac-Sha256", required = false) String hmac,
            @RequestHeader(value = "X-Shopify-Topic", required = false) String topic,
            @RequestHeader(value = "X-Shopify-Webhook-Id", required = false) String webhookId
    ) {
        byte[] raw = body == null ? new byte[0] : body;
        return switch (service.receive(integrationKey, raw, hmac, topic, webhookId)) {
            case OK, DUPLICATE -> ResponseEntity.ok().build();
            case BAD_SIGNATURE -> ResponseEntity.status(401).build();
            // Store disconnected / unknown: 404 so Shopify eventually stops retrying
            case UNKNOWN_STORE -> ResponseEntity.notFound().build();
        };
    }
}
