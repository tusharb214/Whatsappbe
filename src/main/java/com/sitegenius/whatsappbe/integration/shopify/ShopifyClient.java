package com.sitegenius.whatsappbe.integration.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Minimal Shopify Admin REST API client.
 * Every call takes the store's own domain and token: nothing is global.
 */
@Component
public class ShopifyClient {

    /** Topics we listen to. */
    public static final List<String> TOPICS = List.of(
            "orders/create",
            "orders/updated",
            "orders/cancelled",
            "fulfillments/create",
            "fulfillments/update"
    );

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    /** Admin API version, e.g. 2025-10. Change with SHOPIFY_API_VERSION if Shopify retires it. */
    @Value("${SHOPIFY_API_VERSION:2025-10}")
    private String apiVersion;

    public ShopifyClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(15000);
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public record ShopInfo(String name, String domain, String currency, String email) {
    }

    /** Checks the token: GET /shop.json */
    public ShopInfo shop(String shopDomain, String accessToken) {
        JsonNode shop = get(shopDomain, accessToken, "/shop.json").path("shop");
        return new ShopInfo(
                shop.path("name").asText(""),
                shop.path("myshopify_domain").asText(shopDomain),
                shop.path("currency").asText(""),
                shop.path("email").asText(""));
    }

    /**
     * Makes sure each topic has a webhook pointing at our address.
     * Existing webhooks for the same address are kept; missing ones are created.
     * @return number of webhooks created
     */
    public int ensureWebhooks(String shopDomain, String accessToken, String address) {
        JsonNode existing = get(shopDomain, accessToken, "/webhooks.json?limit=250").path("webhooks");

        List<String> present = new ArrayList<>();
        for (JsonNode w : existing) {
            if (address.equals(w.path("address").asText())) {
                present.add(w.path("topic").asText());
            }
        }

        int created = 0;
        for (String topic : TOPICS) {
            if (present.contains(topic)) {
                continue;
            }
            Map<String, Object> body = Map.of("webhook", Map.of(
                    "topic", topic,
                    "address", address,
                    "format", "json"));
            post(shopDomain, accessToken, "/webhooks.json", body);
            created++;
        }
        return created;
    }

    /** Removes our webhooks (best effort, used on disconnect). */
    public void removeWebhooks(String shopDomain, String accessToken, String address) {
        JsonNode existing = get(shopDomain, accessToken, "/webhooks.json?limit=250").path("webhooks");
        for (JsonNode w : existing) {
            if (address.equals(w.path("address").asText())) {
                restClient.delete()
                        .uri(base(shopDomain) + "/webhooks/" + w.path("id").asText() + ".json")
                        .header("X-Shopify-Access-Token", accessToken)
                        .retrieve()
                        .toBodilessEntity();
            }
        }
    }

    // ---------------------------------------------------------

    private String base(String shopDomain) {
        return "https://" + shopDomain + "/admin/api/" + apiVersion;
    }

    private JsonNode get(String shopDomain, String accessToken, String path) {
        try {
            String body = restClient.get()
                    .uri(base(shopDomain) + path)
                    .header("X-Shopify-Access-Token", accessToken)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
            return objectMapper.readTree(body == null ? "{}" : body);
        } catch (RestClientResponseException e) {
            throw new ShopifyException(describe(e), e);
        } catch (Exception e) {
            throw new ShopifyException("Could not reach the Shopify store: " + e.getMessage(), e);
        }
    }

    private void post(String shopDomain, String accessToken, String path, Object body) {
        try {
            restClient.post()
                    .uri(base(shopDomain) + path)
                    .header("X-Shopify-Access-Token", accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException e) {
            throw new ShopifyException(describe(e), e);
        }
    }

    private static String describe(RestClientResponseException e) {
        int code = e.getStatusCode().value();
        String text = e.getResponseBodyAsString();
        if (text != null && text.length() > 300) {
            text = text.substring(0, 300);
        }
        if (code == 401) {
            return "Shopify rejected the access token (401). Check the Admin API access token.";
        }
        if (code == 403) {
            return "The token is missing permissions (403). It needs read_orders and read_customers"
                    + " (and read_fulfillments). Details: " + text;
        }
        if (code == 404) {
            return "Store or API version not found (404). Check the store domain and SHOPIFY_API_VERSION.";
        }
        return "Shopify error " + code + ": " + text;
    }

    public static class ShopifyException extends RuntimeException {
        public ShopifyException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
