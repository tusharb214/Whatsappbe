package com.sitegenius.whatsappbe.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Meta (WhatsApp) product catalog connection of ONE organization.
 *
 * Every organization connects its own catalog. Nothing is shared and
 * nothing comes from application-wide configuration.
 *
 * Token rule:
 *   accessTokenEnc set   -> that organization's own catalog token (encrypted)
 *   accessTokenEnc null  -> that organization's active WhatsApp number token
 */
@Entity
@Table(name = "organization_catalog_settings")
@Getter
@Setter
@NoArgsConstructor
public class OrganizationCatalogSettings {

    public static final String STATUS_NOT_CONFIGURED = "NOT_CONFIGURED";
    public static final String STATUS_CONNECTED = "CONNECTED";
    public static final String STATUS_ERROR = "ERROR";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "organization_id", nullable = false, unique = true)
    private Long organizationId;

    @Column(name = "catalog_id", length = 64)
    private String catalogId;

    @Column(name = "catalog_name", length = 255)
    private String catalogName;

    @Column(name = "access_token_enc", columnDefinition = "TEXT")
    private String accessTokenEnc;

    @Column(name = "status", nullable = false, length = 20)
    private String status = STATUS_NOT_CONFIGURED;

    @Column(name = "last_verified_at")
    private LocalDateTime lastVerifiedAt;

    @Column(name = "last_error", length = 1000)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        createdAt = now;
        updatedAt = now;
        if (status == null || status.isBlank()) {
            status = STATUS_NOT_CONFIGURED;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
