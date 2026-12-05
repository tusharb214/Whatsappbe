
package com.sitegenius.whatsappbe.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@Service
public class EmbeddedSignupService {

    private final RestClient restClient;

    @Value("${whatsapp.meta.app-id}")
    private String appId;

    @Value("${whatsapp.meta.app-secret}")
    private String appSecret;

    @Value("${whatsapp.meta.graph-api-url:https://graph.facebook.com}")
    private String graphApiUrl;

    @Value("${whatsapp.meta.graph-api-version:v23.0}")
    private String graphApiVersion;

    public EmbeddedSignupService() {
        // Timeouts so a slow Meta response can never hang the signup request.
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(15));

        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }

    public String exchangeCodeForAccessToken(String code) {

        String url = UriComponentsBuilder
                .fromUriString(graphApiUrl)
                .pathSegment(graphApiVersion, "oauth", "access_token")
                .queryParam("client_id", appId)
                .queryParam("client_secret", appSecret)
                .queryParam("code", code)
                .build()
                .toUriString();

        Map<?, ?> response = restClient.get()
                .uri(url)
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(Map.class);

        if (response == null || response.get("access_token") == null) {
            throw new IllegalStateException(
                    "Meta did not return an access token."
            );
        }

        return response.get("access_token").toString();
    }

    public Map<?, ?> getPhoneDetails(
            String phoneNumberId,
            String accessToken
    ) {
        String url = UriComponentsBuilder
                .fromUriString(graphApiUrl)
                .pathSegment(graphApiVersion, phoneNumberId)
                .queryParam("fields", "display_phone_number,verified_name")
                .build()
                .toUriString();

        return restClient.get()
                .uri(url)
                .headers(headers -> headers.setBearerAuth(accessToken))
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(Map.class);
    }

    public boolean wabaContainsPhone(
            String wabaId,
            String phoneNumberId,
            String accessToken
    ) {
        String url = UriComponentsBuilder
                .fromUriString(graphApiUrl)
                .pathSegment(graphApiVersion, wabaId, "phone_numbers")
                .queryParam("fields", "id")
                .build()
                .toUriString();

        Map<?, ?> response = restClient.get()
                .uri(url)
                .headers(headers -> headers.setBearerAuth(accessToken))
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(Map.class);

        if (response == null
                || !(response.get("data") instanceof List<?> data)) {
            return false;
        }

        return data.stream().anyMatch(item ->
                item instanceof Map<?, ?> map
                        && phoneNumberId.equals(
                        String.valueOf(map.get("id"))
                )
        );
    }

    // =========================================================
    // ONBOARDING STEPS (each uses the organization's own token)
    // =========================================================

    /**
     * Subscribe this app to the WABA's webhooks, so incoming messages and
     * status updates of this organization reach the platform. Idempotent.
     */
    public void subscribeAppToWaba(String wabaId, String accessToken) {

        String url = UriComponentsBuilder
                .fromUriString(graphApiUrl)
                .pathSegment(graphApiVersion, wabaId, "subscribed_apps")
                .build()
                .toUriString();

        Map<?, ?> response = restClient.post()
                .uri(url)
                .headers(headers -> headers.setBearerAuth(accessToken))
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(Map.class);

        if (response == null || !Boolean.TRUE.equals(response.get("success"))) {
            throw new IllegalStateException("Meta did not confirm the webhook subscription.");
        }
    }

    /**
     * True when the phone number is already registered on the Cloud API
     * (then it must NOT be registered again, so its PIN is never changed).
     */
    public boolean isRegisteredOnCloudApi(String phoneNumberId, String accessToken) {

        String url = UriComponentsBuilder
                .fromUriString(graphApiUrl)
                .pathSegment(graphApiVersion, phoneNumberId)
                .queryParam("fields", "platform_type")
                .build()
                .toUriString();

        Map<?, ?> response = restClient.get()
                .uri(url)
                .headers(headers -> headers.setBearerAuth(accessToken))
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(Map.class);

        return response != null
                && "CLOUD_API".equalsIgnoreCase(String.valueOf(response.get("platform_type")));
    }

    /**
     * Register the phone number for the Cloud API with a 6-digit PIN
     * (becomes the number's two-step verification PIN).
     */
    public void registerPhoneNumber(String phoneNumberId, String accessToken, String pin) {

        String url = UriComponentsBuilder
                .fromUriString(graphApiUrl)
                .pathSegment(graphApiVersion, phoneNumberId, "register")
                .build()
                .toUriString();

        Map<?, ?> response = restClient.post()
                .uri(url)
                .headers(headers -> headers.setBearerAuth(accessToken))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(Map.of("messaging_product", "whatsapp", "pin", pin))
                .retrieve()
                .body(Map.class);

        if (response == null || !Boolean.TRUE.equals(response.get("success"))) {
            throw new IllegalStateException("Meta did not confirm the phone number registration.");
        }
    }
}
