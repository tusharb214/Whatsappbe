package com.sitegenius.whatsappbe.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Extra photos / videos of a product.
 *
 * products.image_url stays the MAIN photo (first carousel card).
 * Rows here are the EXTRA media, shown after it in sort_order.
 *
 * Table created by db/product-media/01_migration.sql
 * (foreign keys to products and organizations live in the database).
 */
@Entity
@Table(
        name = "product_media",
        indexes = {
                @Index(name = "idx_product_media_product_sort", columnList = "product_id, sort_order"),
                @Index(name = "idx_product_media_org", columnList = "organization_id")
        }
)
@Getter
@Setter
@NoArgsConstructor
public class ProductMedia {

    public static final String TYPE_IMAGE = "IMAGE";
    public static final String TYPE_VIDEO = "VIDEO";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "organization_id", nullable = false)
    private Long organizationId;

    @Column(name = "product_id", nullable = false)
    private Long productId;

    /** IMAGE or VIDEO */
    @Column(name = "media_type", nullable = false, length = 10)
    private String mediaType;

    @Column(name = "url", nullable = false, length = 1000)
    private String url;

    @Column(name = "sort_order", nullable = false)
    private Integer sortOrder = 0;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        if (sortOrder == null) {
            sortOrder = 0;
        }
    }
}
