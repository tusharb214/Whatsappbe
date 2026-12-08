package com.sitegenius.whatsappbe.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitegenius.whatsappbe.service.WalletService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Razorpay webhook of SiteGenius' OWN account (wallet recharges).
 * Public URL, protected by X-Razorpay-Signature (PLATFORM_RAZORPAY_WEBHOOK_SECRET).
 * Set it in Razorpay Dashboard -> Webhooks:
 *   https://<your domain>/api/webhooks/platform-razorpay   events: payment.captured, order.paid
 */
@RestController
@RequestMapping("/api/webhooks/platform-razorpay")
public class PlatformRazorpayWebhookController {

    private final WalletService walletService;
    private final ObjectMapper objectMapper;

    public PlatformRazorpayWebhookController(WalletService walletService, ObjectMapper objectMapper) {
        this.walletService = walletService;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    public ResponseEntity<String> receive(@RequestBody String rawBody,
                                          @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature) {
        JsonNode payload;
        try {
            payload = objectMapper.readTree(rawBody);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body("invalid json");
        }
        try {
            if (!walletService.handleWebhook(rawBody, signature, payload)) {
                return ResponseEntity.status(401).body("invalid signature");
            }
        } catch (ResponseStatusException e) {
            // A payment we cannot match (e.g. amount mismatch): logged and answered
            // 200 so Razorpay stops retrying. Nothing is credited in that case.
            // Other errors (e.g. database down) return 500, so Razorpay retries.
            System.out.println("Platform Razorpay webhook not applied: " + e.getReason());
        }
        return ResponseEntity.ok("ok");
    }
}
