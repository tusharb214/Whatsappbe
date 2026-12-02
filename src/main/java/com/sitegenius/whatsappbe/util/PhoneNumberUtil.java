package com.sitegenius.whatsappbe.util;

/**
 * Shared phone number normalization.
 *
 * Canonical format = digits only, WITH country code, no "+".
 * Example: "+91 98765-43210" -> "919876543210"
 *
 * normalize(String) is identical to the existing private
 * WhatsAppWebhookService.normalizePhoneNumber(...), so contacts
 * created from incoming WhatsApp messages and contacts created
 * from e-commerce orders resolve to the same record.
 */
public final class PhoneNumberUtil {

    /** E.164 allows at most 15 digits including country code. */
    private static final int MAX_E164_DIGITS = 15;

    /** Shortest realistic international number (country code + subscriber). */
    private static final int MIN_E164_DIGITS = 8;

    /** Numbers this short or shorter are treated as national (no country code). */
    private static final int MAX_NATIONAL_DIGITS = 10;

    private PhoneNumberUtil() {
    }

    /**
     * Digits-only normalization. Same behaviour as the existing
     * webhook normalizer. Returns null for null/blank input or
     * input that contains no digits.
     */
    public static String normalize(String phoneNumber) {

        if (phoneNumber == null || phoneNumber.isBlank()) {
            return null;
        }

        String digits = phoneNumber.replaceAll("[^0-9]", "");

        return digits.isEmpty() ? null : digits;
    }

    /**
     * Normalization for numbers coming from websites, which may be
     * entered without a country code.
     *
     * Rules:
     *  - "+<digits>" or "00<digits>"  -> treated as international
     *  - "0XXXXXXXXXX" (trunk prefix)  -> leading 0 removed, country code added
     *  - 10 digits or fewer            -> country code added
     *  - otherwise                     -> assumed to already include a country code
     *
     * @param phoneNumber        raw input from the e-commerce platform
     * @param defaultCountryCode digits only, e.g. "91"; may be null
     * @return canonical digits-only number, or null if it cannot be
     *         turned into a valid international number
     */
    public static String normalize(String phoneNumber, String defaultCountryCode) {

        if (phoneNumber == null || phoneNumber.isBlank()) {
            return null;
        }

        String trimmed = phoneNumber.trim();
        boolean explicitInternational = trimmed.startsWith("+");

        String digits = trimmed.replaceAll("[^0-9]", "");

        if (digits.isEmpty()) {
            return null;
        }

        if (!explicitInternational && digits.startsWith("00")) {
            digits = digits.substring(2);
            explicitInternational = true;
        }

        if (!explicitInternational) {

            String countryCode = normalize(defaultCountryCode);

            if (digits.startsWith("0") && digits.length() > 1) {
                digits = digits.substring(1);

                if (countryCode != null) {
                    digits = countryCode + digits;
                }

            } else if (digits.length() <= MAX_NATIONAL_DIGITS && countryCode != null) {
                digits = countryCode + digits;
            }
        }

        return isValid(digits) ? digits : null;
    }

    /**
     * True when the value is a digits-only number of a valid
     * international length (8 to 15 digits).
     */
    public static boolean isValid(String normalizedPhoneNumber) {

        if (normalizedPhoneNumber == null) {
            return false;
        }

        int length = normalizedPhoneNumber.length();

        return length >= MIN_E164_DIGITS
                && length <= MAX_E164_DIGITS
                && normalizedPhoneNumber.chars().allMatch(Character::isDigit);
    }

    /**
     * Masks a number for logs, e.g. "919876543210" -> "91******3210".
     * Never log full customer numbers.
     */
    public static String mask(String phoneNumber) {

        if (phoneNumber == null || phoneNumber.length() < 6) {
            return "****";
        }

        int visibleStart = 2;
        int visibleEnd = 4;

        return phoneNumber.substring(0, visibleStart)
                + "*".repeat(phoneNumber.length() - visibleStart - visibleEnd)
                + phoneNumber.substring(phoneNumber.length() - visibleEnd);
    }
}