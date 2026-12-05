package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitegenius.whatsappbe.entity.WhatsAppNumber;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Uploads an image to Meta ONCE per WhatsApp number and reuses the media ID.
 *
 * Sending "image.link" makes Meta download the image for every single
 * message, which can delay delivery by minutes. Sending "image.id" of an
 * already-uploaded image is delivered immediately.
 *
 * - Cache key: phone number ID + image URL (media IDs belong to one number,
 *   so organizations never share media).
 * - Meta keeps uploaded media for about 30 days; entries are reused for 25.
 * - In memory only: after a restart each image is uploaded again once.
 * - Callers must fall back to "image.link" if this throws.
 */
@Service
public class WhatsAppMediaCache {

    private static final Duration TTL = Duration.ofDays(25);
    private static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024;

    private record Entry(String mediaId, Instant uploadedAt) {
    }

    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    @Value("${whatsapp.meta.graph-api-url:https://graph.facebook.com}")
    private String graphApiUrl;

    @Value("${whatsapp.meta.graph-api-version:v23.0}")
    private String graphApiVersion;

    public WhatsAppMediaCache(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(20));

        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }

    /**
     * Media ID of this image for this number; uploads it on first use.
     */
    public String mediaIdFor(WhatsAppNumber number, String imageUrl) {

        String key = number.getPhoneNumberId() + "|" + imageUrl;
        Entry entry = cache.get(key);

        if (entry != null && entry.uploadedAt().plus(TTL).isAfter(Instant.now())) {
            return entry.mediaId();
        }

        String mediaId = upload(number, imageUrl);
        cache.put(key, new Entry(mediaId, Instant.now()));
        return mediaId;
    }

    private String upload(WhatsAppNumber number, String imageUrl) {

        byte[] bytes = restClient.get()
                .uri(imageUrl)
                .retrieve()
                .body(byte[].class);

        if (bytes == null || bytes.length == 0) {
            throw new IllegalStateException("Image is empty");
        }
        if (bytes.length > MAX_IMAGE_BYTES) {
            throw new IllegalStateException("Image is larger than 5 MB");
        }

        String path = imageUrl.toLowerCase(Locale.ROOT).split("[?#]")[0];
        boolean png = path.endsWith(".png");
        String contentType = png ? "image/png" : "image/jpeg";
        String fileName = png ? "image.png" : "image.jpg";

        ByteArrayResource file = new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return fileName;
            }
        };

        HttpHeaders fileHeaders = new HttpHeaders();
        fileHeaders.setContentType(MediaType.parseMediaType(contentType));

        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        parts.add("messaging_product", "whatsapp");
        parts.add("type", contentType);
        parts.add("file", new HttpEntity<>(file, fileHeaders));

        String response = restClient.post()
                .uri(graphApiUrl + "/" + graphApiVersion + "/" + number.getPhoneNumberId() + "/media")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + number.getAccessToken())
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(parts)
                .retrieve()
                .body(String.class);

        try {
            JsonNode json = objectMapper.readTree(response);
            String id = json.path("id").asText("");
            if (id.isBlank()) {
                throw new IllegalStateException("Meta did not return a media ID");
            }
            return id;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Invalid media upload response", e);
        }
    }
}
