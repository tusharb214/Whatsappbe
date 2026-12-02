package com.sitegenius.whatsappbe.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "orders")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long organizationId;

    @Column(nullable = false)
    private Long conversationId;

    @Column(nullable = false)
    private Long contactId;

    @Column(unique = true)
    private String orderNumber;

    @Column(precision = 12, scale = 2, nullable = false)
    @Builder.Default
    private BigDecimal subtotal = BigDecimal.ZERO;

    @Column(precision = 12, scale = 2, nullable = false)
    @Builder.Default
    private BigDecimal taxAmount = BigDecimal.ZERO;

    @Column(precision = 12, scale = 2, nullable = false)
    @Builder.Default
    private BigDecimal discountAmount = BigDecimal.ZERO;

    @Column(precision = 12, scale = 2, nullable = false)
    @Builder.Default
    private BigDecimal totalAmount = BigDecimal.ZERO;

    @Column(length = 10)
    @Builder.Default
    private String currency = "INR";

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    @Builder.Default
    private OrderStatus status = OrderStatus.NEW;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    @Builder.Default
    private PaymentStatus paymentStatus = PaymentStatus.PENDING;

    private String paymentId;

    private String shippingAddress;

    private String customerPhone;

    private String customerName;

    private String whatsappOrderId;

    @Column(length = 20)
    private String paymentMethod;

    @Enumerated(EnumType.STRING)
    @Column(length = 30)
    private OrderStatus lastNotifiedStatus;

    // =========================================================
    // E-COMMERCE SOURCE FIELDS (release 1)
    // =========================================================

    /*
     * WHATSAPP (orders placed through the WhatsApp bot - existing behaviour)
     * SHOPIFY | WOOCOMMERCE | CUSTOM (orders synced from a connected store)
     *
     * The store fields below are READ_ONLY in the JSON API: they are
     * returned in responses but cannot be set through POST /api/orders.
     * They are filled only by the e-commerce sync service.
     */
    @Column(name = "source", nullable = false, length = 30)
    @Builder.Default
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private String source = "WHATSAPP";

    /* ecommerce_integrations.id for store orders; null for WhatsApp orders. */
    @Column(name = "integration_id")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private Long integrationId;

    /* The store's own order id (unique per organization + integration). */
    @Column(name = "external_order_id", length = 100)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private String externalOrderId;

    /* The order number the customer sees on the store, e.g. #1001. */
    @Column(name = "external_order_number", length = 100)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private String externalOrderNumber;

    /* Raw status from the store, kept for troubleshooting. */
    @Column(name = "external_status", length = 60)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private String externalStatus;

    @Column(name = "customer_email", length = 255)
    private String customerEmail;

    @OneToMany(
            mappedBy = "order",
            cascade = CascadeType.ALL,
            fetch = FetchType.EAGER,
            orphanRemoval = true
    )
    @Builder.Default
    private List<OrderItem> items = new ArrayList<>();

    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();

        if (orderNumber == null || orderNumber.isBlank()) {
            orderNumber = "SG-" + System.currentTimeMillis();
        }

        if (source == null || source.isBlank()) {
            source = "WHATSAPP";
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public void addItem(OrderItem item) {
        items.add(item);
        item.setOrder(this);
    }

    public void removeItem(OrderItem item) {
        items.remove(item);
        item.setOrder(null);
    }

    public enum OrderStatus {
        NEW,
        CONFIRMED,
        PROCESSING,
        READY,
        OUT_FOR_DELIVERY,
        DELIVERED,
        CANCELLED
        // SHIPPED exists in the database ENUM since e-commerce release 1.
        // It is added here in Phase 3 together with the OrderingService
        // switch cases, so existing exhaustive switches keep compiling.
    }

    public enum PaymentStatus {
        PENDING,
        PAID,
        FAILED,
        REFUNDED
    }
}