package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SiteGenius' OWN Razorpay account, used only for wallet recharges.
 * (Each organization's Razorpay settings for its own customers are separate.)
 *
 * Keys are entered by the super admin on the Platform settings page and read from
 * platform_settings (secrets stored encrypted). Nothing is in code or .env.
 */
@Component
public class PlatformRazorpayClient {

    private static final String API = "https://api.razorpay.com/v1";

    private final RestClient restClient = RestClient.builder().build();
    private final ObjectMapper objectMapper;

    private final PlatformSettingsService settings;

    public PlatformRazorpayClient(ObjectMapper objectMapper, PlatformSettingsService settings) {
        this.objectMapper = objectMapper;
        this.settings = settings;
    }

    private String keySecret() {
        return settings.get(PlatformSettingsService.RAZORPAY_KEY_SECRET);
    }

    private String webhookSecret() {
        return settings.get(PlatformSettingsService.RAZORPAY_WEBHOOK_SECRET);
    }

    public boolean isConfigured() {
        return notBlank(keyId()) && notBlank(keySecret());
    }

    /** Public key id, needed by Razorpay Checkout in the browser. Not a secret. */
    public String keyId() {
        return settings.get(PlatformSettingsService.RAZORPAY_KEY_ID);
    }

    /** One harmless read call (list 1 order) to check the saved keys. */
    public void testConnection() {
        requireConfigured();
        call(() -> restClient.get()
                .uri(API + "/orders?count=1")
                .header(HttpHeaders.AUTHORIZATION, basic())
                .retrieve()
                .body(String.class));
    }

    /** Creates a Razorpay order. amountPaise = rupees x 100. */
    public JsonNode createOrder(long amountPaise, String currency, String receipt, Map<String, String> notes) {
        requireConfigured();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountPaise);
        body.put("currency", currency);
        body.put("receipt", receipt);
        body.put("notes", notes);
        return call(() -> restClient.post()
                .uri(API + "/orders")
                .header(HttpHeaders.AUTHORIZATION, basic())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class));
    }

    public JsonNode fetchPayment(String paymentId) {
        requireConfigured();
        return call(() -> restClient.get()
                .uri(API + "/payments/{id}", paymentId)
                .header(HttpHeaders.AUTHORIZATION, basic())
                .retrieve()
                .body(String.class));
    }

    /** Captures an authorized payment (only needed when auto-capture is off in Razorpay). */
    public JsonNode capturePayment(String paymentId, long amountPaise, String currency) {
        requireConfigured();
        return call(() -> restClient.post()
                .uri(API + "/payments/{id}/capture", paymentId)
                .header(HttpHeaders.AUTHORIZATION, basic())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", amountPaise, "currency", currency))
                .retrieve()
                .body(String.class));
    }

    /** Checkout handler signature: HMAC_SHA256(order_id + "|" + payment_id, key_secret). */
    public boolean isCheckoutSignatureValid(String orderId, String paymentId, String signature) {
        String secret = keySecret();
        if (!notBlank(secret) || orderId == null || paymentId == null || signature == null) {
            return false;
        }
        return constantTimeEquals(hmacHex(orderId + "|" + paymentId, secret), signature);
    }

    /** Webhook signature: HMAC_SHA256(raw body, webhook secret). */
    public boolean isWebhookSignatureValid(String rawBody, String signature) {
        String secret = webhookSecret();
        if (!notBlank(secret) || rawBody == null || signature == null) {
            return false;
        }
        return constantTimeEquals(hmacHex(rawBody, secret), signature);
    }

    // ---------------------------------------------------------

    private interface Call {
        String run();
    }

    private JsonNode call(Call call) {
        try {
            return objectMapper.readTree(call.run());
        } catch (RestClientResponseException e) {
            // Razorpay's error text; never includes our keys.
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Razorpay error (" + e.getStatusCode().value() + "): " + razorpayMessage(e.getResponseBodyAsString()));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not reach Razorpay");
        }
    }

    private String razorpayMessage(String body) {
        try {
            String d = objectMapper.readTree(body).path("error").path("description").asText("");
            return d.isBlank() ? "request failed" : d;
        } catch (Exception e) {
            return "request failed";
        }
    }

    private void requireConfigured() {
        if (!isConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Wallet recharge is not set up yet. Contact SiteGenius support.");
        }
    }

    private String basic() {
        return "Basic " + Base64.getEncoder()
                .encodeToString((keyId() + ":" + keySecret()).getBytes(StandardCharsets.UTF_8));
    }

    private static String hmacHex(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC failed", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.trim().getBytes(StandardCharsets.UTF_8));
    }

    private static boolean notBlank(String v) {
        return v != null && !v.isBlank();
    }
}
