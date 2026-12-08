package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Prepaid wallet per organization + rate card.
 *
 * - The super admin enters every price (platform_rate_cards, organization_rate_overrides).
 *   Nothing is pre-filled or hardcoded.
 * - An organization recharges with Razorpay on SiteGenius' own account.
 * - When Meta reports a message as DELIVERED (or READ) and billable, the matching
 *   price is deducted once (unique WhatsApp message id). Meta's cost from the rate
 *   card is stored next to it, so profit = charged - Meta cost.
 *
 * Plain SQL on the wallet tables (db/wallet/01_migration.sql); Hibernate does not
 * manage their schema.
 */
@Service
public class WalletService {

    public static final String TYPE_RECHARGE = "RECHARGE";
    public static final String TYPE_DEBIT = "DEBIT";
    public static final String TYPE_ADJUSTMENT = "ADJUSTMENT";

    private static final int MONEY_SCALE = 4;

    private final JdbcTemplate jdbc;
    private final PlatformRazorpayClient razorpay;
    private final TransactionTemplate tx;
    private final TransactionTemplate txNew;
    private final PlatformSettingsService settings;

    public WalletService(JdbcTemplate jdbc, PlatformRazorpayClient razorpay, PlatformSettingsService settings,
                         PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.razorpay = razorpay;
        this.settings = settings;
        this.tx = new TransactionTemplate(transactionManager);
        this.txNew = new TransactionTemplate(transactionManager);
        this.txNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // =========================================================
    // RATE LOOKUP
    // =========================================================

    /** Price that applies to one message. sellPrice null = no price entered for it. */
    public record Rate(String countryPrefix, String category, BigDecimal sellPrice, BigDecimal metaCost, boolean override) {
    }

    /** How "your price" is decided. Chosen by the super admin per rate card row / special price. */
    public static final String MODE_FIXED = "FIXED";
    public static final String MODE_MARKUP_PERCENT = "MARKUP_PERCENT";
    public static final String MODE_FIXED_MARGIN = "FIXED_MARGIN";
    private static final Set<String> MODES = Set.of(MODE_FIXED, MODE_MARKUP_PERCENT, MODE_FIXED_MARGIN);

    private record PrefixPrice(String prefix, BigDecimal sell, BigDecimal meta, String mode, BigDecimal markup) {
    }

    public Rate resolveRate(Long organizationId, String recipient, String category) {
        String digits = digits(recipient);
        String cat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);

        PrefixPrice platform = longestMatch(digits, jdbc.query(
                "select country_prefix, sell_price, meta_cost, price_mode, markup_value from platform_rate_cards where active = 1 and category = ?",
                (rs, i) -> new PrefixPrice(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getString(4), rs.getBigDecimal(5)), cat));

        PrefixPrice special = organizationId == null ? null : longestMatch(digits, jdbc.query(
                "select country_prefix, sell_price, null, price_mode, markup_value from organization_rate_overrides where organization_id = ? and category = ?",
                (rs, i) -> new PrefixPrice(rs.getString(1), rs.getBigDecimal(2), null, rs.getString(4), rs.getBigDecimal(5)), organizationId, cat));

        if (platform == null && special == null) {
            return null;
        }
        BigDecimal metaCost = platform == null ? null : platform.meta();
        if (special != null) {
            return new Rate(special.prefix(), cat, price(special.mode(), special.markup(), special.sell(), metaCost), metaCost, true);
        }
        return new Rate(platform.prefix(), cat, price(platform.mode(), platform.markup(), platform.sell(), metaCost), metaCost, false);
    }

    /**
     * FIXED -> the typed price; MARKUP_PERCENT -> Meta cost x (1 + markup/100);
     * FIXED_MARGIN -> Meta cost + margin. Without a Meta cost, a markup mode falls
     * back to the stored price.
     */
    public static BigDecimal price(String mode, BigDecimal markup, BigDecimal fixedPrice, BigDecimal metaCost) {
        if (MODE_MARKUP_PERCENT.equals(mode) && metaCost != null && markup != null) {
            return metaCost.multiply(BigDecimal.ONE.add(markup.movePointLeft(2))).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        }
        if (MODE_FIXED_MARGIN.equals(mode) && metaCost != null && markup != null) {
            return metaCost.add(markup).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        }
        return fixedPrice;
    }

    /** Longest numeric prefix the number starts with; "*" only when nothing else matches. */
    private static PrefixPrice longestMatch(String digits, List<PrefixPrice> rows) {
        PrefixPrice best = null;
        PrefixPrice any = null;
        for (PrefixPrice r : rows) {
            if ("*".equals(r.prefix())) {
                any = r;
            } else if (digits.startsWith(r.prefix()) && (best == null || r.prefix().length() > best.prefix().length())) {
                best = r;
            }
        }
        return best != null ? best : any;
    }

    // =========================================================
    // CHARGING (called from the WhatsApp status webhook)
    // =========================================================

    /**
     * Deducts the price for one Meta status update, if it is billable.
     * Charged when Meta reports DELIVERED or READ (Meta bills on delivery); each
     * WhatsApp message id is charged at most once. Runs in its own transaction.
     *
     * @return true when a new ledger row was written
     */
    public boolean chargeForStatus(Long organizationId, JsonNode status) {
        if (organizationId == null || status == null) {
            return false;
        }
        String deliveryStatus = status.path("status").asText("").toUpperCase(Locale.ROOT);
        if (!"DELIVERED".equals(deliveryStatus) && !"READ".equals(deliveryStatus)) {
            return false;
        }
        JsonNode pricing = status.path("pricing");
        if (pricing.isMissingNode() || !pricing.path("billable").asBoolean(false)) {
            return false;
        }
        String messageId = status.path("id").asText("");
        if (messageId.isBlank()) {
            return false;
        }
        String category = pricing.path("category").asText("").trim().toUpperCase(Locale.ROOT);
        if (category.isBlank()) {
            category = "UNKNOWN";
        }
        String recipient = digits(status.path("recipient_id").asText(""));
        String finalCategory = category;

        try {
            Boolean written = txNew.execute(s -> {
                ensureWallet(organizationId);
                BigDecimal balance = lockBalance(organizationId);

                Integer already = jdbc.queryForObject(
                        "select count(*) from wallet_transactions where whatsapp_message_id = ?", Integer.class, messageId);
                if (already != null && already > 0) {
                    return false;
                }

                Rate rate = resolveRate(organizationId, recipient, finalCategory);
                BigDecimal price = rate == null || rate.sellPrice() == null ? BigDecimal.ZERO : rate.sellPrice();
                BigDecimal after = balance.subtract(price);

                jdbc.update("update organization_wallets set balance = ?, updated_at = ? where organization_id = ?",
                        after, now(), organizationId);
                jdbc.update("""
                                insert into wallet_transactions
                                  (organization_id, type, amount, balance_after, meta_cost, category, country_prefix,
                                   recipient, whatsapp_message_id, note, created_at)
                                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        organizationId, TYPE_DEBIT, price.negate(), after,
                        rate == null ? null : rate.metaCost(), finalCategory,
                        rate == null ? null : rate.countryPrefix(), recipient, messageId,
                        rate == null ? "No rate card price for this category and country" : null, now());
                return true;
            });
            return Boolean.TRUE.equals(written);
        } catch (DuplicateKeyException duplicate) {
            return false; // another thread charged it first
        }
    }

    /**
     * For templates / campaigns: true when the organization can pay for one more
     * message of this category to this number (balance - price >= -credit limit).
     */
    public boolean canSend(Long organizationId, String category, String recipient) {
        Rate rate = resolveRate(organizationId, recipient, category);
        BigDecimal price = rate == null || rate.sellPrice() == null ? BigDecimal.ZERO : rate.sellPrice();
        return hasRoomFor(organizationId, price);
    }

    /** For campaigns: true when the wallet can cover the given total. */
    public boolean hasRoomFor(Long organizationId, BigDecimal amount) {
        ensureWallet(organizationId);
        Map<String, Object> w = jdbc.queryForMap(
                "select balance, credit_limit from organization_wallets where organization_id = ?", organizationId);
        BigDecimal balance = (BigDecimal) w.get("balance");
        BigDecimal credit = (BigDecimal) w.get("credit_limit");
        return balance.subtract(amount == null ? BigDecimal.ZERO : amount).compareTo(credit.negate()) >= 0;
    }

    // =========================================================
    // ORGANIZATION SIDE
    // =========================================================

    public Map<String, Object> summary(Long organizationId) {
        requireOrganization(organizationId);
        ensureWallet(organizationId);
        Map<String, Object> w = jdbc.queryForMap(
                "select balance, currency, low_balance_threshold, credit_limit, updated_at from organization_wallets where organization_id = ?",
                organizationId);

        LocalDateTime monthStart = LocalDate.now().withDayOfMonth(1).atStartOfDay();
        Map<String, Object> month = jdbc.queryForMap("""
                select coalesce(-sum(amount), 0) as spent, count(*) as messages
                from wallet_transactions
                where organization_id = ? and type = 'DEBIT' and created_at >= ?""",
                organizationId, Timestamp.valueOf(monthStart));

        BigDecimal balance = (BigDecimal) w.get("balance");
        BigDecimal threshold = (BigDecimal) w.get("low_balance_threshold");
        BigDecimal credit = (BigDecimal) w.get("credit_limit");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("organizationId", organizationId);
        m.put("balance", balance);
        m.put("currency", w.get("currency"));
        m.put("lowBalanceThreshold", threshold);
        m.put("creditLimit", credit);
        m.put("low", balance.signum() <= 0 || (threshold != null && balance.compareTo(threshold) <= 0));
        m.put("blocked", balance.compareTo(credit.negate()) <= 0);
        m.put("monthSpent", month.get("spent"));
        m.put("monthMessages", ((Number) month.get("messages")).longValue());
        m.put("rechargeEnabled", razorpay.isConfigured());
        m.put("minRecharge", settings.getDecimal(PlatformSettingsService.WALLET_MIN_RECHARGE));
        m.put("maxRecharge", settings.getDecimal(PlatformSettingsService.WALLET_MAX_RECHARGE));
        m.put("updatedAt", dateTimeText(w.get("updated_at")));
        return m;
    }

    public Map<String, Object> transactions(Long organizationId, int page, int size) {
        requireOrganization(organizationId);
        int p = Math.max(0, page);
        int s = Math.min(Math.max(1, size), 200);
        long total = count("select count(*) from wallet_transactions where organization_id = ?", organizationId);
        List<Map<String, Object>> rows = jdbc.query("""
                select id, type, amount, balance_after, category, country_prefix, recipient, whatsapp_message_id,
                       razorpay_payment_id, note, created_at
                from wallet_transactions where organization_id = ?
                order by id desc limit ? offset ?""",
                (rs, i) -> transactionRow(rs, false), organizationId, s, p * s);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", rows);
        m.put("page", p);
        m.put("size", s);
        m.put("total", total);
        return m;
    }

    /** Prices this organization pays (its special prices applied). Meta's cost is NOT shown. */
    public List<Map<String, Object>> ratesForOrganization(Long organizationId) {
        requireOrganization(organizationId);
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        Map<String, BigDecimal> metaByKey = new HashMap<>();
        jdbc.query("""
                select country_prefix, category, sell_price, meta_cost, price_mode, markup_value, currency from platform_rate_cards
                where active = 1 order by category, country_prefix""", rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            metaByKey.put(rs.getString("country_prefix") + "|" + rs.getString("category"), rs.getBigDecimal("meta_cost"));
            m.put("countryPrefix", rs.getString("country_prefix"));
            m.put("category", rs.getString("category"));
            m.put("price", price(rs.getString("price_mode"), rs.getBigDecimal("markup_value"),
                    rs.getBigDecimal("sell_price"), rs.getBigDecimal("meta_cost")));
            m.put("currency", rs.getString("currency"));
            m.put("special", false);
            byKey.put(rs.getString("country_prefix") + "|" + rs.getString("category"), m);
        });
        jdbc.query("""
                select country_prefix, category, sell_price, price_mode, markup_value from organization_rate_overrides
                where organization_id = ? order by category, country_prefix""", rs -> {
            String prefix = rs.getString("country_prefix");
            String category = rs.getString("category");
            Map<String, Object> m = byKey.computeIfAbsent(prefix + "|" + category, k -> {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("countryPrefix", prefix);
                n.put("category", category);
                n.put("currency", settings.walletCurrency());
                return n;
            });
            BigDecimal meta = metaByKey.containsKey(prefix + "|" + category)
                    ? metaByKey.get(prefix + "|" + category) : metaByKey.get("*|" + category);
            m.put("price", price(rs.getString("price_mode"), rs.getBigDecimal("markup_value"), rs.getBigDecimal("sell_price"), meta));
            m.put("special", true);
        }, organizationId);
        return new ArrayList<>(byKey.values());
    }

    // =========================================================
    // RECHARGE (Razorpay on SiteGenius' own account)
    // =========================================================

    public Map<String, Object> createRechargeOrder(Long organizationId, Long userId, BigDecimal amount) {
        requireOrganization(organizationId);
        if (amount == null || amount.signum() <= 0) {
            throw bad("Enter an amount");
        }
        if (amount.scale() > 2 && amount.stripTrailingZeros().scale() > 2) {
            throw bad("Amount can have at most 2 decimals");
        }
        BigDecimal rupees = amount.setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal minRecharge = settings.getDecimal(PlatformSettingsService.WALLET_MIN_RECHARGE);
        BigDecimal maxRecharge = settings.getDecimal(PlatformSettingsService.WALLET_MAX_RECHARGE);
        if (minRecharge != null && rupees.compareTo(minRecharge) < 0) {
            throw bad("Minimum recharge is " + minRecharge.stripTrailingZeros().toPlainString());
        }
        if (maxRecharge != null && rupees.compareTo(maxRecharge) > 0) {
            throw bad("Maximum recharge is " + maxRecharge.stripTrailingZeros().toPlainString());
        }
        long paise = rupees.movePointRight(2).longValueExact();
        String currency = settings.walletCurrency();

        JsonNode order = razorpay.createOrder(paise, currency,
                "wallet_" + organizationId + "_" + System.currentTimeMillis(),
                Map.of("purpose", "wallet_recharge", "organization_id", String.valueOf(organizationId)));
        String razorpayOrderId = order.path("id").asText("");
        if (razorpayOrderId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Razorpay did not return an order id");
        }

        jdbc.update("""
                insert into wallet_recharge_orders
                  (organization_id, amount, currency, razorpay_order_id, status, created_by, created_at)
                values (?, ?, ?, ?, 'CREATED', ?, ?)""",
                organizationId, rupees, currency, razorpayOrderId, userId, now());

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("razorpayOrderId", razorpayOrderId);
        m.put("amount", rupees);
        m.put("amountPaise", paise);
        m.put("currency", currency);
        m.put("keyId", razorpay.keyId());
        m.put("organizationName", organizationName(organizationId));
        return m;
    }

    /** Called by the browser after Razorpay Checkout succeeds. */
    public Map<String, Object> verifyCheckout(Long organizationId, String razorpayOrderId, String paymentId, String signature) {
        requireOrganization(organizationId);
        Map<String, Object> order = findRechargeOrder(razorpayOrderId);
        if (order == null || !organizationId.equals(((Number) order.get("organization_id")).longValue())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Recharge order not found");
        }
        if (!razorpay.isCheckoutSignatureValid(razorpayOrderId, paymentId, signature)) {
            throw bad("Payment signature is not valid");
        }
        confirmWithRazorpay(order, paymentId);
        return summary(organizationId);
    }

    /**
     * Razorpay webhook (payment.captured / order.paid). Returns false only when
     * the signature is wrong. Payments that are not wallet recharges are ignored.
     */
    public boolean handleWebhook(String rawBody, String signature, JsonNode payload) {
        if (!razorpay.isWebhookSignatureValid(rawBody, signature)) {
            return false;
        }
        String event = payload.path("event").asText("");
        if (!"payment.captured".equals(event) && !"order.paid".equals(event)) {
            return true;
        }
        JsonNode payment = payload.path("payload").path("payment").path("entity");
        String paymentId = payment.path("id").asText("");
        String orderId = payment.path("order_id").asText("");
        long paise = payment.path("amount").asLong(-1);
        if (paymentId.isBlank() || orderId.isBlank()) {
            return true;
        }
        Map<String, Object> order = findRechargeOrder(orderId);
        if (order == null) {
            return true; // not a wallet recharge
        }
        if (!"captured".equalsIgnoreCase(payment.path("status").asText("captured"))) {
            return true;
        }
        credit(((Number) order.get("id")).longValue(), paymentId, paise);
        return true;
    }

    private void confirmWithRazorpay(Map<String, Object> order, String paymentId) {
        String orderId = (String) order.get("razorpay_order_id");
        long expectedPaise = ((BigDecimal) order.get("amount")).movePointRight(2).longValueExact();
        String currency = (String) order.get("currency");

        JsonNode payment = razorpay.fetchPayment(paymentId);
        if (!orderId.equals(payment.path("order_id").asText(""))) {
            throw bad("This payment does not belong to this recharge");
        }
        if (payment.path("amount").asLong(-1) != expectedPaise) {
            throw bad("Paid amount does not match the recharge amount");
        }
        String status = payment.path("status").asText("");
        if ("authorized".equals(status)) {
            payment = razorpay.capturePayment(paymentId, expectedPaise, currency);
            status = payment.path("status").asText("");
        }
        if (!"captured".equals(status)) {
            throw bad("Payment is not completed yet (status: " + status + ")");
        }
        credit(((Number) order.get("id")).longValue(), paymentId, expectedPaise);
    }

    /** Credits a recharge once. Safe to call from both the browser and the webhook. */
    private void credit(long rechargeId, String paymentId, long paidPaise) {
        try {
            tx.executeWithoutResult(s -> {
                Map<String, Object> order = jdbc.queryForMap(
                        "select id, organization_id, amount, status from wallet_recharge_orders where id = ? for update", rechargeId);
                if ("PAID".equals(order.get("status"))) {
                    return;
                }
                BigDecimal amount = (BigDecimal) order.get("amount");
                if (amount.movePointRight(2).longValueExact() != paidPaise) {
                    throw bad("Paid amount does not match the recharge amount");
                }
                long orgId = ((Number) order.get("organization_id")).longValue();
                ensureWallet(orgId);
                BigDecimal after = lockBalance(orgId).add(amount);
                jdbc.update("update organization_wallets set balance = ?, updated_at = ? where organization_id = ?",
                        after, now(), orgId);
                jdbc.update("""
                                insert into wallet_transactions
                                  (organization_id, type, amount, balance_after, recharge_order_id, razorpay_payment_id,
                                   note, created_by, created_at)
                                values (?, ?, ?, ?, ?, ?, ?, (select created_by from wallet_recharge_orders where id = ?), ?)""",
                        orgId, TYPE_RECHARGE, amount, after, rechargeId, paymentId, "Razorpay recharge", rechargeId, now());
                jdbc.update("update wallet_recharge_orders set status = 'PAID', razorpay_payment_id = ?, paid_at = ? where id = ?",
                        paymentId, now(), rechargeId);
            });
        } catch (DuplicateKeyException duplicate) {
            // already credited by the other path (browser / webhook)
        }
    }

    private Map<String, Object> findRechargeOrder(String razorpayOrderId) {
        if (razorpayOrderId == null || razorpayOrderId.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, organization_id, amount, currency, razorpay_order_id, status from wallet_recharge_orders where razorpay_order_id = ?",
                razorpayOrderId.trim());
        return rows.isEmpty() ? null : rows.get(0);
    }

    // =========================================================
    // SUPER ADMIN: RATE CARD
    // =========================================================

    /**
     * priceMode: FIXED (sellPrice is used), MARKUP_PERCENT or FIXED_MARGIN (markupValue is used,
     * price follows Meta cost). metaCostAuto: the daily sync updates metaCost from Meta's billing.
     */
    public record RateCardRequest(String countryPrefix, String category, BigDecimal metaCost, BigDecimal sellPrice,
                                  String currency, Boolean active, String notes,
                                  String priceMode, BigDecimal markupValue, Boolean metaCostAuto) {
    }

    public record OverrideRequest(String countryPrefix, String category, BigDecimal sellPrice,
                                  String priceMode, BigDecimal markupValue) {
    }

    public List<Map<String, Object>> listRateCards() {
        return jdbc.query("""
                select id, country_prefix, category, meta_cost, sell_price, currency, active, notes, updated_at, created_at,
                       price_mode, markup_value, meta_cost_auto, meta_cost_synced_at, meta_cost_sample_volume
                from platform_rate_cards order by category, country_prefix""", (rs, i) -> {
            BigDecimal meta = rs.getBigDecimal("meta_cost");
            BigDecimal effective = price(rs.getString("price_mode"), rs.getBigDecimal("markup_value"), rs.getBigDecimal("sell_price"), meta);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("countryPrefix", rs.getString("country_prefix"));
            m.put("category", rs.getString("category"));
            m.put("metaCost", meta);
            m.put("metaCostAuto", rs.getBoolean("meta_cost_auto"));
            m.put("metaCostSyncedAt", ts(rs, "meta_cost_synced_at"));
            m.put("metaCostSampleVolume", rs.getObject("meta_cost_sample_volume") == null ? null : rs.getLong("meta_cost_sample_volume"));
            m.put("priceMode", rs.getString("price_mode"));
            m.put("markupValue", rs.getBigDecimal("markup_value"));
            m.put("fixedPrice", rs.getBigDecimal("sell_price"));
            m.put("sellPrice", effective);
            m.put("margin", effective.subtract(meta));
            m.put("currency", rs.getString("currency"));
            m.put("active", rs.getBoolean("active"));
            m.put("notes", rs.getString("notes"));
            m.put("updatedAt", ts(rs, rs.getTimestamp("updated_at") != null ? "updated_at" : "created_at"));
            return m;
        });
    }

    private record PriceInput(String mode, BigDecimal markup, BigDecimal storedPrice) {
    }

    /** Validates mode + value; stores the current computed price for markup modes. */
    private static PriceInput priceInput(String mode, BigDecimal markupValue, BigDecimal sellPrice, BigDecimal metaCost, String label) {
        String m = mode == null || mode.isBlank() ? MODE_FIXED : mode.trim().toUpperCase(Locale.ROOT);
        if (!MODES.contains(m)) {
            throw bad("Price mode must be FIXED, MARKUP_PERCENT or FIXED_MARGIN");
        }
        if (MODE_FIXED.equals(m)) {
            return new PriceInput(m, null, money(sellPrice, label));
        }
        BigDecimal markup = money(markupValue, MODE_MARKUP_PERCENT.equals(m) ? "Markup %" : "Margin");
        BigDecimal computed = price(m, markup, BigDecimal.ZERO, metaCost == null ? BigDecimal.ZERO : metaCost);
        return new PriceInput(m, markup, computed);
    }

    public List<Map<String, Object>> createRateCard(RateCardRequest r) {
        String prefix = prefix(r.countryPrefix());
        String category = category(r.category());
        BigDecimal meta = money(r.metaCost() == null ? BigDecimal.ZERO : r.metaCost(), "Meta cost");
        PriceInput p = priceInput(r.priceMode(), r.markupValue(), r.sellPrice(), meta, "Your price");
        try {
            jdbc.update("""
                    insert into platform_rate_cards
                      (country_prefix, category, meta_cost, sell_price, currency, active, notes, price_mode, markup_value,
                       meta_cost_auto, created_at)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    prefix, category, meta, p.storedPrice(), currency(r.currency()), r.active() == null || r.active(),
                    notes(r.notes()), p.mode(), p.markup(), r.metaCostAuto() == null || r.metaCostAuto(), now());
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A price for " + prefix + " / " + category + " already exists. Edit that row instead.");
        }
        return listRateCards();
    }

    public List<Map<String, Object>> updateRateCard(Long id, RateCardRequest r) {
        String prefix = prefix(r.countryPrefix());
        String category = category(r.category());
        BigDecimal meta = money(r.metaCost() == null ? BigDecimal.ZERO : r.metaCost(), "Meta cost");
        PriceInput p = priceInput(r.priceMode(), r.markupValue(), r.sellPrice(), meta, "Your price");
        try {
            int n = jdbc.update("""
                    update platform_rate_cards
                    set country_prefix = ?, category = ?, meta_cost = ?, sell_price = ?, currency = ?, active = ?,
                        notes = ?, price_mode = ?, markup_value = ?, meta_cost_auto = ?, updated_at = ?
                    where id = ?""",
                    prefix, category, meta, p.storedPrice(), currency(r.currency()), r.active() == null || r.active(),
                    notes(r.notes()), p.mode(), p.markup(), r.metaCostAuto() == null || r.metaCostAuto(), now(), id);
            if (n == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Price not found");
            }
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A price for " + prefix + " / " + category + " already exists.");
        }
        return listRateCards();
    }

    public List<Map<String, Object>> deleteRateCard(Long id) {
        jdbc.update("delete from platform_rate_cards where id = ?", id);
        return listRateCards();
    }

    public List<Map<String, Object>> listOverrides(Long organizationId) {
        requireOrganization(organizationId);
        Map<String, BigDecimal> metaByKey = new HashMap<>();
        jdbc.query("select country_prefix, category, meta_cost from platform_rate_cards where active = 1",
                rs -> { metaByKey.put(rs.getString(1) + "|" + rs.getString(2), rs.getBigDecimal(3)); });
        return jdbc.query("""
                select id, country_prefix, category, sell_price, price_mode, markup_value from organization_rate_overrides
                where organization_id = ? order by category, country_prefix""", (rs, i) -> {
            String key = rs.getString("country_prefix") + "|" + rs.getString("category");
            BigDecimal meta = metaByKey.containsKey(key) ? metaByKey.get(key) : metaByKey.get("*|" + rs.getString("category"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("countryPrefix", rs.getString("country_prefix"));
            m.put("category", rs.getString("category"));
            m.put("priceMode", rs.getString("price_mode"));
            m.put("markupValue", rs.getBigDecimal("markup_value"));
            m.put("metaCost", meta);
            m.put("sellPrice", price(rs.getString("price_mode"), rs.getBigDecimal("markup_value"), rs.getBigDecimal("sell_price"), meta));
            return m;
        }, organizationId);
    }

    public List<Map<String, Object>> saveOverride(Long organizationId, OverrideRequest r) {
        requireOrganization(organizationId);
        String prefix = prefix(r.countryPrefix());
        String category = category(r.category());
        List<BigDecimal> meta = jdbc.queryForList(
                "select meta_cost from platform_rate_cards where country_prefix = ? and category = ?", BigDecimal.class, prefix, category);
        PriceInput p = priceInput(r.priceMode(), r.markupValue(), r.sellPrice(), meta.isEmpty() ? null : meta.get(0), "Special price");
        jdbc.update("""
                insert into organization_rate_overrides
                  (organization_id, country_prefix, category, sell_price, price_mode, markup_value, created_at)
                values (?, ?, ?, ?, ?, ?, ?)
                on duplicate key update sell_price = values(sell_price), price_mode = values(price_mode),
                                        markup_value = values(markup_value), updated_at = values(created_at)""",
                organizationId, prefix, category, p.storedPrice(), p.mode(), p.markup(), now());
        return listOverrides(organizationId);
    }

    public List<Map<String, Object>> deleteOverride(Long organizationId, Long overrideId) {
        jdbc.update("delete from organization_rate_overrides where id = ? and organization_id = ?", overrideId, organizationId);
        return listOverrides(organizationId);
    }

    // =========================================================
    // SUPER ADMIN: WALLETS
    // =========================================================

    public Map<String, Object> walletDetail(Long organizationId) {
        Map<String, Object> m = summary(organizationId);
        m.put("organizationName", organizationName(organizationId));
        m.put("transactions", jdbc.query("""
                select id, type, amount, balance_after, meta_cost, category, country_prefix, recipient, whatsapp_message_id,
                       razorpay_payment_id, note, created_at
                from wallet_transactions where organization_id = ? order by id desc limit 100""",
                (rs, i) -> transactionRow(rs, true), organizationId));
        m.put("overrides", listOverrides(organizationId));
        m.put("rechargeOrders", jdbc.query("""
                select id, amount, currency, razorpay_order_id, razorpay_payment_id, status, created_at, paid_at
                from wallet_recharge_orders where organization_id = ? order by id desc limit 20""", (rs, i) -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", rs.getLong("id"));
            o.put("amount", rs.getBigDecimal("amount"));
            o.put("currency", rs.getString("currency"));
            o.put("razorpayOrderId", rs.getString("razorpay_order_id"));
            o.put("razorpayPaymentId", rs.getString("razorpay_payment_id"));
            o.put("status", rs.getString("status"));
            o.put("createdAt", ts(rs, "created_at"));
            o.put("paidAt", ts(rs, "paid_at"));
            return o;
        }, organizationId));
        return m;
    }

    /** Manual credit (+) or debit (-) with a reason, e.g. bonus or correction. */
    public Map<String, Object> adjust(Long organizationId, Long userId, BigDecimal amount, String note) {
        requireOrganization(organizationId);
        if (amount == null || amount.signum() == 0) {
            throw bad("Enter an amount (use minus for a debit)");
        }
        if (note == null || note.isBlank()) {
            throw bad("Write a reason");
        }
        BigDecimal value = amount.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        tx.executeWithoutResult(s -> {
            ensureWallet(organizationId);
            BigDecimal after = lockBalance(organizationId).add(value);
            jdbc.update("update organization_wallets set balance = ?, updated_at = ? where organization_id = ?",
                    after, now(), organizationId);
            jdbc.update("""
                    insert into wallet_transactions (organization_id, type, amount, balance_after, note, created_by, created_at)
                    values (?, ?, ?, ?, ?, ?, ?)""",
                    organizationId, TYPE_ADJUSTMENT, value, after, notes(note), userId, now());
        });
        return walletDetail(organizationId);
    }

    public Map<String, Object> updateSettings(Long organizationId, BigDecimal lowBalanceThreshold, BigDecimal creditLimit) {
        requireOrganization(organizationId);
        if (lowBalanceThreshold != null && lowBalanceThreshold.signum() < 0) {
            throw bad("Low balance alert cannot be negative");
        }
        if (creditLimit != null && creditLimit.signum() < 0) {
            throw bad("Credit limit cannot be negative");
        }
        ensureWallet(organizationId);
        jdbc.update("""
                update organization_wallets set low_balance_threshold = ?, credit_limit = ?, updated_at = ?
                where organization_id = ?""",
                lowBalanceThreshold, creditLimit == null ? BigDecimal.ZERO : creditLimit, now(), organizationId);
        return walletDetail(organizationId);
    }

    /** Charged vs Meta cost vs profit for a date range (inclusive). Defaults to this month. */
    public Map<String, Object> report(String from, String to) {
        LocalDate start = parseDate(from, LocalDate.now().withDayOfMonth(1), "From");
        LocalDate end = parseDate(to, LocalDate.now(), "To");
        if (end.isBefore(start)) {
            throw bad("To cannot be before From");
        }
        Timestamp a = Timestamp.valueOf(start.atStartOfDay());
        Timestamp b = Timestamp.valueOf(end.plusDays(1).atStartOfDay());

        List<Map<String, Object>> organizations = jdbc.query("""
                select o.id, o.name, w.balance,
                       coalesce(sum(case when t.type = 'RECHARGE' then t.amount end), 0)    as recharged,
                       coalesce(sum(case when t.type = 'ADJUSTMENT' then t.amount end), 0)  as adjusted,
                       coalesce(-sum(case when t.type = 'DEBIT' then t.amount end), 0)      as charged,
                       coalesce(sum(case when t.type = 'DEBIT' then t.meta_cost end), 0)    as meta_cost,
                       count(case when t.type = 'DEBIT' then 1 end)                          as messages,
                       count(case when t.type = 'DEBIT' and t.meta_cost is null then 1 end)  as unpriced,
                       (select coalesce(sum(d.cost), 0) from meta_cost_daily d
                         where d.organization_id = o.id and d.pricing_type = 'REGULAR'
                           and d.day >= ? and d.day <= ?)                                    as actual_meta_cost
                from organizations o
                left join organization_wallets w on w.organization_id = o.id
                left join wallet_transactions t on t.organization_id = o.id and t.created_at >= ? and t.created_at < ?
                group by o.id, o.name, w.balance
                order by charged desc, o.name""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("organizationId", rs.getLong("id"));
            m.put("organizationName", rs.getString("name"));
            m.put("balance", rs.getBigDecimal("balance") == null ? BigDecimal.ZERO : rs.getBigDecimal("balance"));
            m.put("recharged", rs.getBigDecimal("recharged"));
            m.put("adjusted", rs.getBigDecimal("adjusted"));
            m.put("charged", rs.getBigDecimal("charged"));
            m.put("metaCost", rs.getBigDecimal("meta_cost"));
            m.put("profit", rs.getBigDecimal("charged").subtract(rs.getBigDecimal("meta_cost")));
            m.put("messages", rs.getLong("messages"));
            m.put("unpricedMessages", rs.getLong("unpriced"));
            m.put("actualMetaCost", rs.getBigDecimal("actual_meta_cost"));
            m.put("actualProfit", rs.getBigDecimal("charged").subtract(rs.getBigDecimal("actual_meta_cost")));
            return m;
        }, java.sql.Date.valueOf(start), java.sql.Date.valueOf(end), a, b);

        Map<String, BigDecimal> actualByCategory = new HashMap<>();
        jdbc.query("""
                select pricing_category, coalesce(sum(cost), 0) from meta_cost_daily
                where pricing_type = 'REGULAR' and day >= ? and day <= ? group by pricing_category""",
                rs -> { actualByCategory.put(rs.getString(1), rs.getBigDecimal(2)); },
                java.sql.Date.valueOf(start), java.sql.Date.valueOf(end));

        List<Map<String, Object>> categories = jdbc.query("""
                select category, count(*) as messages, coalesce(-sum(amount), 0) as charged,
                       coalesce(sum(meta_cost), 0) as meta_cost
                from wallet_transactions
                where type = 'DEBIT' and created_at >= ? and created_at < ?
                group by category order by charged desc""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("category", rs.getString("category"));
            m.put("messages", rs.getLong("messages"));
            m.put("charged", rs.getBigDecimal("charged"));
            m.put("metaCost", rs.getBigDecimal("meta_cost"));
            m.put("profit", rs.getBigDecimal("charged").subtract(rs.getBigDecimal("meta_cost")));
            BigDecimal actual = actualByCategory.getOrDefault(rs.getString("category"), BigDecimal.ZERO);
            m.put("actualMetaCost", actual);
            m.put("actualProfit", rs.getBigDecimal("charged").subtract(actual));
            return m;
        }, a, b);

        BigDecimal recharged = BigDecimal.ZERO, charged = BigDecimal.ZERO, meta = BigDecimal.ZERO, balances = BigDecimal.ZERO;
        BigDecimal actualMeta = BigDecimal.ZERO;
        long messages = 0, unpriced = 0;
        for (Map<String, Object> o : organizations) {
            recharged = recharged.add((BigDecimal) o.get("recharged"));
            charged = charged.add((BigDecimal) o.get("charged"));
            meta = meta.add((BigDecimal) o.get("metaCost"));
            balances = balances.add((BigDecimal) o.get("balance"));
            actualMeta = actualMeta.add((BigDecimal) o.get("actualMetaCost"));
            messages += (Long) o.get("messages");
            unpriced += (Long) o.get("unpricedMessages");
        }
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("recharged", recharged);
        totals.put("charged", charged);
        totals.put("metaCost", meta);
        totals.put("profit", charged.subtract(meta));
        totals.put("messages", messages);
        totals.put("unpricedMessages", unpriced);
        totals.put("walletBalances", balances);
        totals.put("actualMetaCost", actualMeta);
        totals.put("actualProfit", charged.subtract(actualMeta));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", start.toString());
        m.put("to", end.toString());
        m.put("currency", settings.walletCurrency());
        m.put("totals", totals);
        m.put("organizations", organizations);
        m.put("categories", categories);
        m.put("metaCostLastSyncAt", settings.get(PlatformSettingsService.META_COST_LAST_SYNC_AT));
        m.put("metaCostLastSyncResult", settings.get(PlatformSettingsService.META_COST_LAST_SYNC_RESULT));
        return m;
    }

    // =========================================================
    // HELPERS
    // =========================================================

    private void ensureWallet(Long organizationId) {
        jdbc.update("""
                insert ignore into organization_wallets (organization_id, balance, currency, credit_limit, created_at)
                values (?, 0, ?, 0, ?)""", organizationId, settings.walletCurrency(), now());
    }

    /** Must run inside a transaction: locks the wallet row until commit. */
    private BigDecimal lockBalance(Long organizationId) {
        return jdbc.queryForObject("select balance from organization_wallets where organization_id = ? for update",
                BigDecimal.class, organizationId);
    }

    private void requireOrganization(Long organizationId) {
        if (organizationId == null) {
            throw bad("This action needs an organization account");
        }
        if (count("select count(*) from organizations where id = ?", organizationId) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Organization not found");
        }
    }

    private String organizationName(Long organizationId) {
        List<String> rows = jdbc.queryForList("select name from organizations where id = ?", String.class, organizationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Map<String, Object> transactionRow(ResultSet rs, boolean withMetaCost) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("type", rs.getString("type"));
        m.put("amount", rs.getBigDecimal("amount"));
        m.put("balanceAfter", rs.getBigDecimal("balance_after"));
        if (withMetaCost) {
            m.put("metaCost", rs.getBigDecimal("meta_cost"));
        }
        m.put("category", rs.getString("category"));
        m.put("countryPrefix", rs.getString("country_prefix"));
        m.put("recipient", rs.getString("recipient"));
        m.put("whatsappMessageId", rs.getString("whatsapp_message_id"));
        m.put("razorpayPaymentId", rs.getString("razorpay_payment_id"));
        m.put("note", rs.getString("note"));
        m.put("createdAt", ts(rs, "created_at"));
        return m;
    }

    private long count(String sql, Object... args) {
        Long v = jdbc.queryForObject(sql, Long.class, args);
        return v == null ? 0 : v;
    }

    private static String ts(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toLocalDateTime().toString();
    }

    /** queryForMap may return Timestamp or LocalDateTime depending on the driver. */
    private static String dateTimeText(Object value) {
        if (value instanceof Timestamp t) {
            return t.toLocalDateTime().toString();
        }
        return value == null ? null : value.toString();
    }

    private static Timestamp now() {
        return Timestamp.valueOf(LocalDateTime.now());
    }

    private static String digits(String value) {
        return value == null ? "" : value.replaceAll("\\D", "");
    }

    private static String prefix(String value) {
        String p = value == null ? "" : value.trim().replace("+", "");
        if (!"*".equals(p) && !p.matches("^[1-9][0-9]{0,6}$")) {
            throw bad("Country code must be digits like 91 (India), or * for all other countries");
        }
        return p;
    }

    private static String category(String value) {
        String c = value == null ? "" : value.trim().toUpperCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
        if (!c.matches("^[A-Z][A-Z0-9_]{1,39}$")) {
            throw bad("Category must be like MARKETING, UTILITY or AUTHENTICATION");
        }
        return c;
    }

    private static BigDecimal money(BigDecimal value, String label) {
        if (value == null) {
            throw bad(label + " is required");
        }
        if (value.signum() < 0) {
            throw bad(label + " cannot be negative");
        }
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private String currency(String value) {
        String c = value == null || value.isBlank() ? settings.walletCurrency() : value.trim();
        c = c.toUpperCase(Locale.ROOT);
        if (!c.matches("^[A-Z]{3}$")) {
            throw bad("Currency must be a 3-letter code like INR");
        }
        return c;
    }

    private static String notes(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        return v.length() > 255 ? v.substring(0, 255) : v;
    }

    private static LocalDate parseDate(String value, LocalDate fallback, String label) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (Exception e) {
            throw bad(label + " must be a date (YYYY-MM-DD)");
        }
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
