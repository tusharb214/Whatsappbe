package com.sitegenius.whatsappbe.enums;

/**
 * Category of an outgoing WhatsApp message (messages.category).
 * Marketing permission is checked ONLY for MARKETING.
 */
public enum MessageCategory {

    /** Order, payment, shipping, delivery and refund notifications. */
    TRANSACTIONAL,

    /** Campaigns, offers, discounts, re-engagement. Requires OPTED_IN. */
    MARKETING,

    /** Normal inbox replies and bot conversations within the 24-hour window. */
    SERVICE
}