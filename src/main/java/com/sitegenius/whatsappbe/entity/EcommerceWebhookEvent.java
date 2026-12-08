package com.sitegenius.whatsappbe.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Every webhook received from a store: used to ignore duplicate deliveries
 * (unique integration_id + external_event_id) and for troubleshooting.
 * The raw payload is kept only when processing failed.
 */
@Entity
@Table(name = "ecommerce_webhook_events")
@Getter
@Setter
@NoArgsConstructor
public class EcommerceWebhookEvent {

    public static final String STATUS_RECEIVED = "RECEIVED";
    public static final String STATUS_PROCESSED = "PROCESSED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_IGNORED = "IGNORED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "organization_id", nullable = false)
    private Long organizationId;

    @Column(name = "integration_id", nullable = false)
    private Long integrationId;

    @Column(name = "external_event_id", nullable = false, length = 191)
    private String externalEventId;

    /** ORDER | CUSTOMER | CONSENT */
    @Column(name = "event_type", nullable = false, length = 30)
    private String eventType;

    @Column(name = "topic", length = 100)
    private String topic;

    @Column(name = "payload_hash", length = 64)
    private String payloadHash;

    @Column(name = "payload", columnDefinition = "LONGTEXT")
    private String payload;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "error_message", length = 1000)
    private String errorMessage;

    @Column(name = "received_at", nullable = false)
    private LocalDateTime receivedAt;

    @Column(name = "processed_at")
    private LocalDateTime processedAt;
}
