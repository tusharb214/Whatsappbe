package com.sitegenius.whatsappbe.enums;

/**
 * One WhatsApp marketing consent status per customer (contacts.marketing_status).
 * Independent of email/SMS consent and of transactional notifications.
 */
public enum MarketingConsentStatus {

    /** No explicit WhatsApp marketing consent recorded. Not eligible for campaigns. */
    UNKNOWN,

    /** Customer explicitly opted in. Eligible for campaigns. */
    OPTED_IN,

    /** Customer opted out (STOP, button, settings...). Never eligible until a new explicit opt-in. */
    OPTED_OUT
}