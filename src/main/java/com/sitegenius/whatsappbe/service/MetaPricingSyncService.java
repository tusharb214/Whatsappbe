package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fetches what Meta actually billed (pricing analytics of each connected WhatsApp
 * Business Account) and keeps it in meta_cost_daily. Then sets the rate card's
 * Meta cost per message = billed cost / billed messages over the last N days
 * (rows with meta_cost_auto = 1 and a real dialing code; "*" rows stay manual).
 * Prices in MARKUP_PERCENT / FIXED_MARGIN mode follow automatically.
 *
 * Runs daily (app.meta-cost-sync-cron, default 21:30 UTC = 03:00 IST) and on demand.
 * Access tokens are read from whatsapp_numbers and are never logged.
 */
@Service
public class MetaPricingSyncService {

    private static final int MAX_PAGES = 30;

    private final JdbcTemplate jdbc;
    private final PlatformSettingsService settings;
    private final ObjectMapper objectMapper;
    private final RestClient restClient = RestClient.builder().build();
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Value("${whatsapp.meta.graph-api-url:https://graph.facebook.com}")
    private String graphApiUrl;

    @Value("${whatsapp.meta.graph-api-version:v23.0}")
    private String graphApiVersion;

    public MetaPricingSyncService(JdbcTemplate jdbc, PlatformSettingsService settings, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.objectMapper = objectMapper;
    }

    @Scheduled(cron = "${app.meta-cost-sync-cron:0 30 21 * * *}", zone = "UTC")
    public void scheduledSync() {
        try {
            syncAll(null);
        } catch (Exception e) {
            System.out.println("Meta cost sync failed: " + e.getMessage());
        }
    }

    /** Syncs every connected WhatsApp account, then updates the rate card. */
    public Map<String, Object> syncAll(Long userId) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!running.compareAndSet(false, true)) {
            result.put("ok", false);
            result.put("message", "A sync is already running. Try again in a minute.");
            return result;
        }
        try {
            int windowDays = settings.metaCostWindowDays();
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            long start = today.minusDays(windowDays).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
            long end = today.plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond();

            List<Map<String, Object>> accounts = jdbc.queryForList("""
                    select organization_id, waba_id, max(access_token) as token
                    from whatsapp_numbers
                    where waba_id is not null and waba_id <> '' and access_token is not null and access_token <> ''
                      and organization_id is not null
                    group by organization_id, waba_id""");

            List<Map<String, Object>> perAccount = new ArrayList<>();
            int okCount = 0;
            long rows = 0;
            for (Map<String, Object> a : accounts) {
                Long orgId = ((Number) a.get("organization_id")).longValue();
                String waba = String.valueOf(a.get("waba_id"));
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("organizationId", orgId);
                one.put("wabaId", waba);
                try {
                    int n = syncAccount(orgId, waba, (String) a.get("token"), start, end);
                    one.put("ok", true);
                    one.put("rows", n);
                    okCount++;
                    rows += n;
                } catch (Exception e) {
                    one.put("ok", false);
                    one.put("error", e.getMessage());
                }
                perAccount.add(one);
            }

            int updated = recomputeRateCard(windowDays);

            result.put("ok", okCount == accounts.size());
            result.put("accounts", accounts.size());
            result.put("accountsOk", okCount);
            result.put("rows", rows);
            result.put("rateCardRowsUpdated", updated);
            result.put("windowDays", windowDays);
            result.put("details", perAccount);
            result.put("message", accounts.isEmpty()
                    ? "No connected WhatsApp account to sync."
                    : okCount + " of " + accounts.size() + " accounts synced, " + updated + " rate card rows updated.");

            String at = LocalDateTime.now().toString();
            settings.putSystem(PlatformSettingsService.META_COST_LAST_SYNC_AT, at, userId);
            settings.putSystem(PlatformSettingsService.META_COST_LAST_SYNC_RESULT, shortResult(result, perAccount), userId);
            result.put("syncedAt", at);
            return result;
        } finally {
            running.set(false);
        }
    }

    /** Billed messages Meta reported that have no rate card row yet (to add a price). */
    public List<Map<String, Object>> unpricedUsage() {
        int windowDays = settings.metaCostWindowDays();
        Date from = Date.valueOf(LocalDate.now(ZoneOffset.UTC).minusDays(windowDays));
        return jdbc.query("""
                select d.country_prefix, d.pricing_category, d.currency, sum(d.volume) as volume, sum(d.cost) as cost
                from meta_cost_daily d
                where d.pricing_type = 'REGULAR' and d.day >= ? and d.country_prefix is not null
                  and not exists (select 1 from platform_rate_cards r
                                  where r.country_prefix = d.country_prefix and r.category = d.pricing_category)
                group by d.country_prefix, d.pricing_category, d.currency
                having sum(d.volume) > 0
                order by sum(d.cost) desc""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            long volume = rs.getLong("volume");
            BigDecimal cost = rs.getBigDecimal("cost");
            m.put("countryPrefix", rs.getString("country_prefix"));
            m.put("category", rs.getString("pricing_category"));
            m.put("currency", rs.getString("currency"));
            m.put("volume", volume);
            m.put("cost", cost);
            m.put("metaCostPerMessage", volume == 0 ? null : cost.divide(BigDecimal.valueOf(volume), 4, RoundingMode.HALF_UP));
            return m;
        }, from);
    }

    // =========================================================

    private int syncAccount(Long orgId, String wabaId, String token, long start, long end) throws Exception {
        String fields = "currency,pricing_analytics.start(" + start + ").end(" + end + ")"
                + ".granularity(DAILY).dimensions([\"PRICING_CATEGORY\",\"PRICING_TYPE\",\"COUNTRY\"])";
        URI uri = UriComponentsBuilder
                .fromUriString(trimSlash(graphApiUrl) + "/" + graphApiVersion + "/" + wabaId)
                .queryParam("fields", fields)
                .encode()
                .build()
                .toUri();

        JsonNode root = get(uri, token);
        String currency = textOrNull(root.path("currency"));
        JsonNode analytics = root.path("pricing_analytics");
        if (analytics.isMissingNode()) {
            throw new IllegalStateException("Meta returned no pricing_analytics for this account");
        }

        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        int written = 0;
        int pages = 0;
        JsonNode page = analytics;
        while (page != null && pages++ < MAX_PAGES) {
            for (JsonNode block : page.path("data")) {
                for (JsonNode p : block.path("data_points")) {
                    written += upsert(orgId, wabaId, currency, p, now);
                }
            }
            String next = textOrNull(page.path("paging").path("next"));
            page = next == null ? null : get(URI.create(next), token);
        }
        return written;
    }

    private int upsert(Long orgId, String wabaId, String currency, JsonNode p, Timestamp now) {
        long startEpoch = p.path("start").asLong(0);
        String country = textOrNull(p.path("country"));
        String category = textOrNull(p.path("pricing_category"));
        String type = textOrNull(p.path("pricing_type"));
        if (startEpoch <= 0 || country == null || category == null || type == null) {
            return 0;
        }
        LocalDate day = Instant.ofEpochSecond(startEpoch).atZone(ZoneOffset.UTC).toLocalDate();
        String c = country.trim().toUpperCase(Locale.ROOT);
        jdbc.update("""
                insert into meta_cost_daily
                  (organization_id, waba_id, day, country, country_prefix, pricing_category, pricing_type, volume, cost,
                   currency, synced_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on duplicate key update organization_id = values(organization_id), country_prefix = values(country_prefix),
                  volume = values(volume), cost = values(cost), currency = values(currency), synced_at = values(synced_at)""",
                orgId, wabaId, Date.valueOf(day), c, CountryDialCodes.dialCode(c),
                category.trim().toUpperCase(Locale.ROOT), type.trim().toUpperCase(Locale.ROOT),
                p.path("volume").asLong(0), new BigDecimal(p.path("cost").asText("0")).setScale(4, RoundingMode.HALF_UP),
                currency == null ? null : currency.toUpperCase(Locale.ROOT), now);
        return 1;
    }

    /** Meta cost per message = billed cost / billed messages, same currency only. */
    int recomputeRateCard(int windowDays) {
        Date from = Date.valueOf(LocalDate.now(ZoneOffset.UTC).minusDays(windowDays));
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select id, country_prefix, category, currency, price_mode, markup_value, sell_price
                from platform_rate_cards where meta_cost_auto = 1 and country_prefix <> '*'""");
        int updated = 0;
        for (Map<String, Object> r : rows) {
            Map<String, Object> agg = jdbc.queryForMap("""
                    select coalesce(sum(volume), 0) as volume, coalesce(sum(cost), 0) as cost
                    from meta_cost_daily
                    where pricing_type = 'REGULAR' and country_prefix = ? and pricing_category = ? and day >= ?
                      and (currency = ? or currency is null)""",
                    r.get("country_prefix"), r.get("category"), from, r.get("currency"));
            long volume = ((Number) agg.get("volume")).longValue();
            if (volume <= 0) {
                continue;
            }
            BigDecimal unit = ((BigDecimal) agg.get("cost")).divide(BigDecimal.valueOf(volume), 4, RoundingMode.HALF_UP);
            BigDecimal stored = WalletService.price((String) r.get("price_mode"), (BigDecimal) r.get("markup_value"),
                    (BigDecimal) r.get("sell_price"), unit);
            jdbc.update("""
                    update platform_rate_cards
                    set meta_cost = ?, sell_price = ?, meta_cost_synced_at = ?, meta_cost_sample_volume = ?
                    where id = ?""", unit, stored, now, volume, r.get("id"));
            updated++;
        }
        return updated;
    }

    private JsonNode get(URI uri, String token) throws Exception {
        try {
            String body = restClient.get()
                    .uri(uri)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .retrieve()
                    .body(String.class);
            return objectMapper.readTree(body == null ? "{}" : body);
        } catch (RestClientResponseException e) {
            String message;
            try {
                JsonNode err = objectMapper.readTree(e.getResponseBodyAsString()).path("error");
                message = err.path("message").asText("request failed") + " (code " + err.path("code").asText("?") + ")";
            } catch (Exception parse) {
                message = "request failed";
            }
            throw new IllegalStateException("Meta error " + e.getStatusCode().value() + ": " + message);
        }
    }

    private String shortResult(Map<String, Object> result, List<Map<String, Object>> perAccount) {
        StringBuilder sb = new StringBuilder(String.valueOf(result.get("message")));
        for (Map<String, Object> a : perAccount) {
            if (!Boolean.TRUE.equals(a.get("ok"))) {
                sb.append(" | org ").append(a.get("organizationId")).append(": ").append(a.get("error"));
            }
        }
        String s = sb.toString();
        return s.length() > 1000 ? s.substring(0, 1000) : s;
    }

    private static String textOrNull(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) {
            return null;
        }
        String t = n.asText("");
        return t.isBlank() ? null : t;
    }

    private static String trimSlash(String s) {
        String v = s == null ? "" : s.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }
}
