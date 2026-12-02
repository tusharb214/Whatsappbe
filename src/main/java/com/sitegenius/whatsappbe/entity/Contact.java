package com.sitegenius.whatsappbe.entity;

import com.sitegenius.whatsappbe.enums.ConsentSource;
import com.sitegenius.whatsappbe.enums.MarketingConsentStatus;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(
        name = "contacts",
        uniqueConstraints = {
                @UniqueConstraint(
                        columnNames = {
                                "organization_id",
                                "phone_number"
                        }
                )
        }
)
public class Contact {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "organization_id", nullable = false)
    private Organization organization;

    @Column(nullable = false)
    private String name;

    @Column(name = "phone_number", nullable = false)
    private String phoneNumber;

    @Column
    private String email;

    @Column
    private String profileName;

    @Column(nullable = false)
    private String status;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    // =========================================================
    // E-COMMERCE CUSTOMER FIELDS (release 1)
    // =========================================================

    /*
     * Where the customer first came from:
     * WHATSAPP | SHOPIFY | WOOCOMMERCE | CUSTOM | MANUAL
     */
    @Column(name = "source", length = 30)
    private String source;

    /*
     * WhatsApp marketing consent. Stored as text (VARCHAR) so that
     * new values never need an ENUM change in the database.
     * Exposed to Java code as MarketingConsentStatus.
     */
    @Column(name = "marketing_status", nullable = false, length = 20)
    private String marketingStatus = MarketingConsentStatus.UNKNOWN.name();

    @Column(name = "marketing_consent_source", length = 30)
    private String marketingConsentSource;

    @Column(name = "marketing_opt_in_at")
    private LocalDateTime marketingOptInAt;

    @Column(name = "marketing_opt_out_at")
    private LocalDateTime marketingOptOutAt;

    @Column(name = "total_orders", nullable = false)
    private Integer totalOrders = 0;

    @Column(name = "total_spent", nullable = false, precision = 14, scale = 2)
    private BigDecimal totalSpent = BigDecimal.ZERO;

    @Column(name = "first_order_at")
    private LocalDateTime firstOrderAt;

    @Column(name = "last_order_at")
    private LocalDateTime lastOrderAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;

        if (marketingStatus == null || marketingStatus.isBlank()) {
            marketingStatus = MarketingConsentStatus.UNKNOWN.name();
        }
        if (totalOrders == null) {
            totalOrders = 0;
        }
        if (totalSpent == null) {
            totalSpent = BigDecimal.ZERO;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public Contact() {
    }

    public Long getId() {
        return id;
    }

    public Organization getOrganization() {
        return organization;
    }

    public void setOrganization(Organization organization) {
        this.organization = organization;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getPhoneNumber() {
        return phoneNumber;
    }

    public void setPhoneNumber(String phoneNumber) {
        this.phoneNumber = phoneNumber;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getProfileName() {
        return profileName;
    }

    public void setProfileName(String profileName) {
        this.profileName = profileName;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    // ---------------- e-commerce customer fields ----------------

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public MarketingConsentStatus getMarketingStatus() {
        if (marketingStatus == null || marketingStatus.isBlank()) {
            return MarketingConsentStatus.UNKNOWN;
        }
        try {
            return MarketingConsentStatus.valueOf(marketingStatus);
        } catch (IllegalArgumentException e) {
            return MarketingConsentStatus.UNKNOWN;
        }
    }

    public void setMarketingStatus(MarketingConsentStatus marketingStatus) {
        this.marketingStatus = marketingStatus == null
                ? MarketingConsentStatus.UNKNOWN.name()
                : marketingStatus.name();
    }

    public ConsentSource getMarketingConsentSource() {
        if (marketingConsentSource == null || marketingConsentSource.isBlank()) {
            return null;
        }
        try {
            return ConsentSource.valueOf(marketingConsentSource);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public void setMarketingConsentSource(ConsentSource marketingConsentSource) {
        this.marketingConsentSource = marketingConsentSource == null
                ? null
                : marketingConsentSource.name();
    }

    public LocalDateTime getMarketingOptInAt() {
        return marketingOptInAt;
    }

    public void setMarketingOptInAt(LocalDateTime marketingOptInAt) {
        this.marketingOptInAt = marketingOptInAt;
    }

    public LocalDateTime getMarketingOptOutAt() {
        return marketingOptOutAt;
    }

    public void setMarketingOptOutAt(LocalDateTime marketingOptOutAt) {
        this.marketingOptOutAt = marketingOptOutAt;
    }

    public Integer getTotalOrders() {
        return totalOrders;
    }

    public void setTotalOrders(Integer totalOrders) {
        this.totalOrders = totalOrders;
    }

    public BigDecimal getTotalSpent() {
        return totalSpent;
    }

    public void setTotalSpent(BigDecimal totalSpent) {
        this.totalSpent = totalSpent;
    }

    public LocalDateTime getFirstOrderAt() {
        return firstOrderAt;
    }

    public void setFirstOrderAt(LocalDateTime firstOrderAt) {
        this.firstOrderAt = firstOrderAt;
    }

    public LocalDateTime getLastOrderAt() {
        return lastOrderAt;
    }

    public void setLastOrderAt(LocalDateTime lastOrderAt) {
        this.lastOrderAt = lastOrderAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
}