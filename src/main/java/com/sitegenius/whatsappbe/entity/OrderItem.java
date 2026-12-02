package com.sitegenius.whatsappbe.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;

@Entity
@Table(name = "order_items")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OrderItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", nullable = false)
    private Order order;

    /*
     * Local product id. Null for items synced from an e-commerce store
     * that do not exist in the local products table (column is NULL-able
     * since e-commerce release 1). Manual orders created through
     * OrderService still require it.
     */
    @Column(name = "product_id")
    private Long productId;

    @Column(nullable = false)
    private String productName;

    private String sku;

    @Column(precision = 12, scale = 2, nullable = false)
    private BigDecimal unitPrice;

    @Column(nullable = false)
    private Integer quantity;

    @Column(precision = 12, scale = 2, nullable = false)
    private BigDecimal totalPrice;

    private String currency;

    private String metaProductId;

    private String metaRetailerId;

    @PrePersist
    @PreUpdate
    protected void calculateTotal() {
        if (unitPrice != null && quantity != null) {
            totalPrice = unitPrice.multiply(
                    BigDecimal.valueOf(quantity)
            );
        }

        if (totalPrice == null) {
            totalPrice = BigDecimal.ZERO;
        }

        if (currency == null || currency.isBlank()) {
            currency = "INR";
        }
    }
}