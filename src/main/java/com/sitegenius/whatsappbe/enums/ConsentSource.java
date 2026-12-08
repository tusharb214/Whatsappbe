package com.sitegenius.whatsappbe.enums;

/**
 * Where a WhatsApp marketing consent change came from.
 * Stored on contacts.marketing_consent_source and on every
 * marketing_consent_events row for auditing.
 */
public enum ConsentSource {

    // ----- From the e-commerce site -----

    /** Checkbox on the store's registration form. */
    REGISTRATION,

    /** Checkbox shown at first login on the store. */
    LOGIN,

    /** Checkbox at checkout (order webhook field). */
    CHECKOUT,

    /** Customer changed the preference in their store account settings. */
    ACCOUNT_SETTINGS,

    /** Customer changed the preference on our hosted preference page. */
    PREFERENCE_PAGE,

    // ----- WhatsApp channel -----

    /** Customer replied START / SUBSCRIBE on WhatsApp. */
    WHATSAPP_START,

    /** Customer replied STOP / UNSUBSCRIBE on WhatsApp. */
    WHATSAPP_STOP,

    /** Customer tapped the marketing opt-out button in a template. */
    TEMPLATE_OPT_OUT_BUTTON,

    /** Meta rejected a send with error 131050 (recipient stopped marketing messages). */
    META_131050,

    // ----- Internal -----

    /** Dashboard admin marked the customer as opted out (admins cannot opt customers in). */
    ADMIN,

    /** Dashboard admin confirmed the customer agreed (e.g. signed form, verbal consent). */
    ADMIN_OPT_IN,

    /** Imported from a CSV file with an opt-in column. */
    CSV_IMPORT
}