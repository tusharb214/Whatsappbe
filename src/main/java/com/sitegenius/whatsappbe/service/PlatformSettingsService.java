package com.sitegenius.whatsappbe.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Platform-level settings entered by the super admin (table platform_settings).
 * Nothing is pre-filled. Secret values (Razorpay key secret, webhook secret) are
 * stored encrypted with SecretCrypto and are never returned to the browser or logged.
 * Values are cached for 30 seconds; saving clears the cache.
 */
@Service
public class PlatformSettingsService {

    public static final String RAZORPAY_KEY_ID = "RAZORPAY_KEY_ID";
    public static final String RAZORPAY_KEY_SECRET = "RAZORPAY_KEY_SECRET";
    public static final String RAZORPAY_WEBHOOK_SECRET = "RAZORPAY_WEBHOOK_SECRET";
    public static final String WALLET_MIN_RECHARGE = "WALLET_MIN_RECHARGE";
    public static final String WALLET_MAX_RECHARGE = "WALLET_MAX_RECHARGE";
    public static final String WALLET_CURRENCY = "WALLET_CURRENCY";
    /** Days of Meta billing used to average Meta cost per message. */
    public static final String META_COST_WINDOW_DAYS = "META_COST_WINDOW_DAYS";
    /** Written by the sync, shown on the pages. */
    public static final String META_COST_LAST_SYNC_AT = "META_COST_LAST_SYNC_AT";
    public static final String META_COST_LAST_SYNC_RESULT = "META_COST_LAST_SYNC_RESULT";

    /** Marketing consent keywords (comma separated) and optional confirmation replies. */
    public static final String CONSENT_STOP_KEYWORDS = "CONSENT_STOP_KEYWORDS";
    public static final String CONSENT_START_KEYWORDS = "CONSENT_START_KEYWORDS";
    public static final String CONSENT_STOP_REPLY = "CONSENT_STOP_REPLY";
    public static final String CONSENT_START_REPLY = "CONSENT_START_REPLY";
    /** Used only while no keywords have been saved (common WhatsApp opt-out / opt-in words). */
    public static final String FALLBACK_STOP_KEYWORDS = "STOP,UNSUBSCRIBE,STOP PROMOTIONS";
    public static final String FALLBACK_START_KEYWORDS = "START,SUBSCRIBE";

    /** Campaign messages sent per second across the platform (Meta's default limit is 80/s per number). */
    public static final String CAMPAIGN_SEND_RATE_PER_SECOND = "CAMPAIGN_SEND_RATE_PER_SECOND";
    public static final int FALLBACK_CAMPAIGN_SEND_RATE = 10;

    /** Used only while no window has been saved. */
    public static final int FALLBACK_META_COST_WINDOW_DAYS = 30;

    /** Used only while no currency has been saved (same as the wallet tables' column default). */
    public static final String FALLBACK_CURRENCY = "INR";

    private static final Set<String> SECRET_KEYS = Set.of(RAZORPAY_KEY_SECRET, RAZORPAY_WEBHOOK_SECRET);
    private static final long CACHE_MS = 30_000;

    private final JdbcTemplate jdbc;
    private final SecretCrypto secretCrypto;

    @Value("${app.public-base-url:}")
    private String publicBaseUrl;

    private volatile Map<String, String> cache;
    private volatile long cachedAt;

    public PlatformSettingsService(JdbcTemplate jdbc, SecretCrypto secretCrypto) {
        this.jdbc = jdbc;
        this.secretCrypto = secretCrypto;
    }

    // =========================================================
    // READ (used by Razorpay client and wallet)
    // =========================================================

    /** Plain value (secrets decrypted), or null when not set. */
    public String get(String key) {
        return values().get(key);
    }

    public BigDecimal getDecimal(String key) {
        String v = get(key);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public int metaCostWindowDays() {
        BigDecimal v = getDecimal(META_COST_WINDOW_DAYS);
        return v == null || v.intValue() < 1 ? FALLBACK_META_COST_WINDOW_DAYS : Math.min(v.intValue(), 90);
    }

    public int campaignSendRatePerSecond() {
        BigDecimal v = getDecimal(CAMPAIGN_SEND_RATE_PER_SECOND);
        return v == null || v.intValue() < 1 ? FALLBACK_CAMPAIGN_SEND_RATE : Math.min(v.intValue(), 80);
    }

    /** For values the system writes itself (sync status). Not for secrets. */
    public void putSystem(String key, String value, Long userId) {
        if (SECRET_KEYS.contains(key)) {
            throw new IllegalArgumentException("Use save() for secrets");
        }
        put(key, value, userId);
        evict();
    }

    public String walletCurrency() {
        String c = get(WALLET_CURRENCY);
        return c == null || c.isBlank() ? FALLBACK_CURRENCY : c.trim().toUpperCase(Locale.ROOT);
    }

    private Map<String, String> values() {
        Map<String, String> c = cache;
        if (c != null && System.currentTimeMillis() - cachedAt < CACHE_MS) {
            return c;
        }
        Map<String, String> loaded = new HashMap<>();
        jdbc.query("select setting_key, setting_value, secret from platform_settings", rs -> {
            String key = rs.getString("setting_key");
            String value = rs.getString("setting_value");
            if (value == null) {
                return;
            }
            if (rs.getBoolean("secret")) {
                try {
                    loaded.put(key, secretCrypto.decrypt(value));
                } catch (Exception e) {
                    // Wrong/missing APP_ENCRYPTION_KEY: treat as not set. Never log the value.
                    System.out.println("Platform setting " + key + " could not be decrypted; treated as not set.");
                }
            } else {
                loaded.put(key, value);
            }
        });
        cache = Collections.unmodifiableMap(loaded);
        cachedAt = System.currentTimeMillis();
        return cache;
    }

    // =========================================================
    // SUPER ADMIN PAGE
    // =========================================================

    /**
     * Fields left null are not changed. For the two secrets, a blank value also
     * means "keep"; use the clear flags to remove them. For the numbers and the
     * currency, an empty string removes the value.
     */
    public record SaveRequest(String razorpayKeyId, String razorpayKeySecret, Boolean clearRazorpayKeySecret,
                              String razorpayWebhookSecret, Boolean clearRazorpayWebhookSecret,
                              String walletMinRecharge, String walletMaxRecharge, String walletCurrency,
                              String metaCostWindowDays,
                              String consentStopKeywords, String consentStartKeywords,
                              String consentStopReply, String consentStartReply,
                              String campaignSendRatePerSecond) {
    }

    /** What the settings page shows. Secrets only as "saved or not". */
    public Map<String, Object> view() {
        Map<String, String> v = values();
        String keyId = v.get(RAZORPAY_KEY_ID);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("razorpayKeyId", keyId);
        m.put("razorpayMode", keyId == null ? null : keyId.startsWith("rzp_live_") ? "LIVE" : keyId.startsWith("rzp_test_") ? "TEST" : "UNKNOWN");
        m.put("razorpayKeySecretSet", notBlank(v.get(RAZORPAY_KEY_SECRET)));
        m.put("razorpayWebhookSecretSet", notBlank(v.get(RAZORPAY_WEBHOOK_SECRET)));
        m.put("walletMinRecharge", v.get(WALLET_MIN_RECHARGE));
        m.put("walletMaxRecharge", v.get(WALLET_MAX_RECHARGE));
        m.put("walletCurrency", v.get(WALLET_CURRENCY));
        m.put("walletCurrencyInUse", walletCurrency());
        m.put("webhookUrl", webhookUrl());
        m.put("metaCostWindowDays", v.get(META_COST_WINDOW_DAYS));
        m.put("metaCostWindowDaysInUse", metaCostWindowDays());
        m.put("metaCostLastSyncAt", v.get(META_COST_LAST_SYNC_AT));
        m.put("metaCostLastSyncResult", v.get(META_COST_LAST_SYNC_RESULT));
        m.put("consentStopKeywords", v.get(CONSENT_STOP_KEYWORDS));
        m.put("consentStartKeywords", v.get(CONSENT_START_KEYWORDS));
        m.put("consentStopKeywordsInUse", notBlank(v.get(CONSENT_STOP_KEYWORDS)) ? v.get(CONSENT_STOP_KEYWORDS) : FALLBACK_STOP_KEYWORDS);
        m.put("consentStartKeywordsInUse", notBlank(v.get(CONSENT_START_KEYWORDS)) ? v.get(CONSENT_START_KEYWORDS) : FALLBACK_START_KEYWORDS);
        m.put("consentStopReply", v.get(CONSENT_STOP_REPLY));
        m.put("consentStartReply", v.get(CONSENT_START_REPLY));
        m.put("campaignSendRatePerSecond", v.get(CAMPAIGN_SEND_RATE_PER_SECOND));
        m.put("campaignSendRateInUse", campaignSendRatePerSecond());
        m.put("encryptionReady", secretCrypto.isReady());
        m.put("rechargeReady", notBlank(keyId) && notBlank(v.get(RAZORPAY_KEY_SECRET)));

        Map<String, String> updated = new LinkedHashMap<>();
        jdbc.query("select setting_key, updated_at from platform_settings", rs -> {
            Timestamp t = rs.getTimestamp("updated_at");
            updated.put(rs.getString("setting_key"), t == null ? null : t.toLocalDateTime().toString());
        });
        m.put("updatedAt", updated);
        return m;
    }

    public Map<String, Object> save(SaveRequest r, Long userId) {
        if (r == null) {
            throw bad("Nothing to save");
        }

        // ---- validate everything first, then write ----
        String keyId = r.razorpayKeyId() == null ? null : r.razorpayKeyId().trim();
        if (keyId != null && !keyId.isEmpty() && !keyId.matches("^rzp_(test|live)_[A-Za-z0-9]+$")) {
            throw bad("Key ID must look like rzp_test_... or rzp_live_...");
        }
        String keySecret = trimToNull(r.razorpayKeySecret());
        String webhookSecret = trimToNull(r.razorpayWebhookSecret());
        if ((keySecret != null || webhookSecret != null) && !secretCrypto.isReady()) {
            throw bad("APP_ENCRYPTION_KEY is missing or invalid in the server .env, so secrets cannot be stored safely");
        }
        if (keySecret != null && keySecret.length() > 200 || webhookSecret != null && webhookSecret.length() > 200) {
            throw bad("Secret is too long");
        }

        BigDecimal min = amount(r.walletMinRecharge(), "Minimum recharge");
        BigDecimal max = amount(r.walletMaxRecharge(), "Maximum recharge");
        BigDecimal effectiveMin = r.walletMinRecharge() == null ? getDecimal(WALLET_MIN_RECHARGE) : min;
        BigDecimal effectiveMax = r.walletMaxRecharge() == null ? getDecimal(WALLET_MAX_RECHARGE) : max;
        if (effectiveMin != null && effectiveMax != null && effectiveMin.compareTo(effectiveMax) > 0) {
            throw bad("Minimum recharge cannot be more than maximum recharge");
        }

        String currency = r.walletCurrency() == null ? null : r.walletCurrency().trim().toUpperCase(Locale.ROOT);
        if (currency != null && !currency.isEmpty() && !currency.matches("^[A-Z]{3}$")) {
            throw bad("Currency must be a 3-letter code like INR");
        }

        String window = r.metaCostWindowDays() == null ? null : r.metaCostWindowDays().trim();
        if (window != null && !window.isEmpty() && !window.matches("^([1-9]|[1-8][0-9]|90)$")) {
            throw bad("Meta cost window must be 1 to 90 days");
        }

        for (String t : new String[]{r.consentStopKeywords(), r.consentStartKeywords()}) {
            if (t != null && t.length() > 500) {
                throw bad("Keyword list is too long");
            }
        }
        for (String t : new String[]{r.consentStopReply(), r.consentStartReply()}) {
            if (t != null && t.length() > 1000) {
                throw bad("Reply text can be at most 1000 characters");
            }
        }

        String rate = r.campaignSendRatePerSecond() == null ? null : r.campaignSendRatePerSecond().trim();
        if (rate != null && !rate.isEmpty() && !rate.matches("^([1-9]|[1-7][0-9]|80)$")) {
            throw bad("Campaign speed must be 1 to 80 messages per second");
        }

        // ---- write ----
        if (keyId != null) {
            put(RAZORPAY_KEY_ID, keyId, userId);
        }
        if (Boolean.TRUE.equals(r.clearRazorpayKeySecret())) {
            remove(RAZORPAY_KEY_SECRET);
        } else if (keySecret != null) {
            put(RAZORPAY_KEY_SECRET, keySecret, userId);
        }
        if (Boolean.TRUE.equals(r.clearRazorpayWebhookSecret())) {
            remove(RAZORPAY_WEBHOOK_SECRET);
        } else if (webhookSecret != null) {
            put(RAZORPAY_WEBHOOK_SECRET, webhookSecret, userId);
        }
        if (r.walletMinRecharge() != null) {
            put(WALLET_MIN_RECHARGE, min == null ? "" : min.toPlainString(), userId);
        }
        if (r.walletMaxRecharge() != null) {
            put(WALLET_MAX_RECHARGE, max == null ? "" : max.toPlainString(), userId);
        }
        if (currency != null) {
            put(WALLET_CURRENCY, currency, userId);
        }
        if (window != null) {
            put(META_COST_WINDOW_DAYS, window, userId);
        }
        if (rate != null) {
            put(CAMPAIGN_SEND_RATE_PER_SECOND, rate, userId);
        }
        if (r.consentStopKeywords() != null) {
            put(CONSENT_STOP_KEYWORDS, r.consentStopKeywords().trim(), userId);
        }
        if (r.consentStartKeywords() != null) {
            put(CONSENT_START_KEYWORDS, r.consentStartKeywords().trim(), userId);
        }
        if (r.consentStopReply() != null) {
            put(CONSENT_STOP_REPLY, r.consentStopReply().trim(), userId);
        }
        if (r.consentStartReply() != null) {
            put(CONSENT_START_REPLY, r.consentStartReply().trim(), userId);
        }
        evict();
        return view();
    }

    public void evict() {
        cache = null;
    }

    // =========================================================
    // HELPERS
    // =========================================================

    /** Empty value removes the setting. Secrets are encrypted before storing. */
    private void put(String key, String value, Long userId) {
        if (value == null || value.isEmpty()) {
            remove(key);
            return;
        }
        boolean secret = SECRET_KEYS.contains(key);
        String stored = secret ? secretCrypto.encrypt(value) : value;
        jdbc.update("""
                insert into platform_settings (setting_key, setting_value, secret, updated_by, updated_at)
                values (?, ?, ?, ?, ?)
                on duplicate key update setting_value = values(setting_value), secret = values(secret),
                                        updated_by = values(updated_by), updated_at = values(updated_at)""",
                key, stored, secret, userId, Timestamp.valueOf(LocalDateTime.now()));
    }

    private void remove(String key) {
        jdbc.update("delete from platform_settings where setting_key = ?", key);
    }

    private String webhookUrl() {
        if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
            return null;
        }
        String base = publicBaseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/api/webhooks/platform-razorpay";
    }

    private static BigDecimal amount(String value, String label) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            BigDecimal v = new BigDecimal(value.trim());
            if (v.signum() <= 0) {
                throw bad(label + " must be more than 0");
            }
            if (v.stripTrailingZeros().scale() > 2) {
                throw bad(label + " can have at most 2 decimals");
            }
            return v.stripTrailingZeros().scale() < 0 ? v.setScale(0) : v.stripTrailingZeros();
        } catch (NumberFormatException e) {
            throw bad(label + " must be a number");
        }
    }

    private static String trimToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static boolean notBlank(String v) {
        return v != null && !v.isBlank();
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
