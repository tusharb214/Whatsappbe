package com.sitegenius.whatsappbe.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * One connected online store (Shopify today; WooCommerce / custom later)
 * belonging to ONE organization.
 *
 * Table: ecommerce_integrations (db/ecommerce-release-1 + db/shopify/01_migration.sql).
 * Secrets are stored encrypted (SecretCrypto) and never sent to the browser.
 */
@Entity
@Table(name = "ecommerce_integrations")
@Getter
@Setter
@NoArgsConstructor
public class EcommerceIntegration {

    public static final String PLATFORM_SHOPIFY = "SHOPIFY";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "organization_id", nullable = false)
    private Long organizationId;

    @Column(name = "platform", nullable = false, length = 30)
    private String platform;

    @Column(name = "name", nullable = false, length = 150)
    private String name;

    /** Shopify: the shop domain, e.g. mystore.myshopify.com */
    @Column(name = "store_url", length = 500)
    private String storeUrl;

    /** Public random id used in the webhook URL. Not a secret by itself. */
    @Column(name = "integration_key", nullable = false, length = 64, unique = true)
    private String integrationKey;

    /** Shopify: API secret key, used to verify webhook signatures. Encrypted. */
    @Column(name = "webhook_secret_encrypted", length = 1000)
    private String webhookSecretEncrypted;

    /** Shopify: Admin API access token. Encrypted. */
    @Column(name = "access_token_encrypted", length = 1000)
    private String accessTokenEncrypted;

    /** Digits only, e.g. 91. Added to store phone numbers without a country code. */
    @Column(name = "default_country_code", nullable = false, length = 5)
    private String defaultCountryCode;

    @Column(name = "consent_field_key", nullable = false, length = 100)
    private String consentFieldKey = "whatsapp_marketing_opt_in";

    @Column(name = "consent_capture_config", columnDefinition = "TEXT")
    private String consentCaptureConfig;

    @Column(name = "consent_text", length = 1000)
    private String consentText;

    @Column(name = "send_order_notifications", nullable = false)
    private Boolean sendOrderNotifications = Boolean.TRUE;

    @Column(name = "status", nullable = false, length = 20)
    private String status = STATUS_ACTIVE;

    @Column(name = "last_webhook_at")
    private LocalDateTime lastWebhookAt;

    @Column(name = "webhooks_registered_at")
    private LocalDateTime webhooksRegisteredAt;

    @Column(name = "last_error", length = 1000)
    private String lastError;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
