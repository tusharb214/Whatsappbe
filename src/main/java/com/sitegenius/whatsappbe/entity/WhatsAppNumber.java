package com.sitegenius.whatsappbe.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "whatsapp_numbers")
public class WhatsAppNumber {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "organization_id", nullable = false)
    private Organization organization;

    @Column(nullable = false)
    private String phoneNumber;

    @Column
    private String displayName;

    @Column
    private String phoneNumberId;

    @Column
    private String wabaId;

    @Column(length = 2000)
    private String accessToken;

    @Column(nullable = false)
    private String status;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    // =========================================================
    // ONBOARDING (Embedded Signup follow-up steps)
    // =========================================================

    /*
     * Cloud API registration PIN of this number (its two-step verification
     * PIN), encrypted with SecretCrypto. Never serialized to JSON.
     */
    @JsonIgnore
    @Column(name = "registration_pin_enc", columnDefinition = "TEXT")
    private String registrationPinEnc;

    @Column(name = "webhook_subscribed_at")
    private LocalDateTime webhookSubscribedAt;

    @Column(name = "phone_registered_at")
    private LocalDateTime phoneRegisteredAt;

    @Column(name = "onboarding_checked_at")
    private LocalDateTime onboardingCheckedAt;

    @Column(name = "onboarding_error", length = 1000)
    private String onboardingError;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }

    public WhatsAppNumber() {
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

    public String getPhoneNumber() {
        return phoneNumber;
    }

    public void setPhoneNumber(String phoneNumber) {
        this.phoneNumber = phoneNumber;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getPhoneNumberId() {
        return phoneNumberId;
    }

    public void setPhoneNumberId(String phoneNumberId) {
        this.phoneNumberId = phoneNumberId;
    }

    public String getWabaId() {
        return wabaId;
    }

    public void setWabaId(String wabaId) {
        this.wabaId = wabaId;
    }

    public String getAccessToken() {
        return accessToken;
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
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

    // ---------- onboarding ----------

    @JsonIgnore
    public String getRegistrationPinEnc() {
        return registrationPinEnc;
    }

    public void setRegistrationPinEnc(String registrationPinEnc) {
        this.registrationPinEnc = registrationPinEnc;
    }

    public LocalDateTime getWebhookSubscribedAt() {
        return webhookSubscribedAt;
    }

    public void setWebhookSubscribedAt(LocalDateTime webhookSubscribedAt) {
        this.webhookSubscribedAt = webhookSubscribedAt;
    }

    public LocalDateTime getPhoneRegisteredAt() {
        return phoneRegisteredAt;
    }

    public void setPhoneRegisteredAt(LocalDateTime phoneRegisteredAt) {
        this.phoneRegisteredAt = phoneRegisteredAt;
    }

    public LocalDateTime getOnboardingCheckedAt() {
        return onboardingCheckedAt;
    }

    public void setOnboardingCheckedAt(LocalDateTime onboardingCheckedAt) {
        this.onboardingCheckedAt = onboardingCheckedAt;
    }

    public String getOnboardingError() {
        return onboardingError;
    }

    public void setOnboardingError(String onboardingError) {
        this.onboardingError = onboardingError;
    }
}
