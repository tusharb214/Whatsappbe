package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sitegenius.whatsappbe.entity.Contact;
import com.sitegenius.whatsappbe.entity.Conversation;
import com.sitegenius.whatsappbe.entity.Message;
import com.sitegenius.whatsappbe.enums.ConsentSource;
import com.sitegenius.whatsappbe.enums.MarketingConsentStatus;
import com.sitegenius.whatsappbe.repository.ContactRepository;
import com.sitegenius.whatsappbe.repository.ConversationRepository;
import com.sitegenius.whatsappbe.repository.MessageRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sends queued campaign messages (campaign_recipients) as WhatsApp template messages.
 *
 * Every 2 seconds: starts due SCHEDULED campaigns, sends a batch for every RUNNING campaign
 * (speed = platform setting CAMPAIGN_SEND_RATE_PER_SECOND), and completes finished campaigns.
 *
 * Before each message: consent is re-checked (opted-out contacts are skipped), and the wallet
 * must cover the message; otherwise the campaign pauses ("Wallet balance used up").
 * Temporary Meta errors are retried (3 attempts, growing delay); account-level errors
 * (token, payment, template paused...) pause the campaign; other errors fail that recipient.
 * Sent messages are also stored in the contact's Inbox conversation.
 */
@Service
public class CampaignSenderService {

    private static final int MAX_ATTEMPTS = 3;
    private static final int TICK_SECONDS = 2;
    private static final Set<String> RETRY_CODES = Set.of("1", "2", "4", "80007", "130429", "131000", "131048", "131056", "133004");
    private static final Set<String> PAUSE_CODES = Set.of("190", "368", "131031", "131042", "131045", "131057", "132001",
            "132015", "132016", "133010");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final WalletService walletService;
    private final AccessControlService accessControlService;
    private final MarketingConsentService consentService;
    private final PlatformSettingsService settings;
    private final ContactRepository contactRepository;
    private final ConversationRepository conversationRepository;
    private final MessageRepository messageRepository;
    private final TransactionTemplate tx;
    private final RestClient restClient = RestClient.builder().build();
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Value("${whatsapp.meta.graph-api-url:https://graph.facebook.com}")
    private String graphApiUrl;

    @Value("${whatsapp.meta.graph-api-version:v23.0}")
    private String graphApiVersion;

    public CampaignSenderService(JdbcTemplate jdbc, ObjectMapper objectMapper, WalletService walletService,
                                 AccessControlService accessControlService, MarketingConsentService consentService,
                                 PlatformSettingsService settings, ContactRepository contactRepository,
                                 ConversationRepository conversationRepository, MessageRepository messageRepository,
                                 PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.walletService = walletService;
        this.accessControlService = accessControlService;
        this.consentService = consentService;
        this.settings = settings;
        this.contactRepository = contactRepository;
        this.conversationRepository = conversationRepository;
        this.messageRepository = messageRepository;
        this.tx = new TransactionTemplate(tm);
    }

    @Scheduled(fixedDelay = TICK_SECONDS * 1000, initialDelay = 20_000)
    public void tick() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            jdbc.update("""
                    update campaigns set status = 'RUNNING', started_at = coalesce(started_at, ?), updated_at = ?
                    where status = 'SCHEDULED' and scheduled_at <= ?""", now(), now(), now());
            jdbc.update("""
                    update campaign_recipients set status = 'FAILED', failed_at = ?, error_code = 'INTERRUPTED',
                      error_message = 'Sending was interrupted (server restart); it may or may not have been delivered.'
                    where status = 'SENDING' and next_attempt_at < ?""", now(), Timestamp.valueOf(LocalDateTime.now().minusMinutes(10)));

            List<Map<String, Object>> campaigns = jdbc.queryForList(
                    "select id, organization_id, template_id, parameter_values, header_media_url, audience_filter from campaigns where status = 'RUNNING' order by id");
            if (!campaigns.isEmpty()) {
                int budget = Math.max(1, settings.campaignSendRatePerSecond() * TICK_SECONDS);
                int perCampaign = Math.max(1, budget / campaigns.size());
                for (Map<String, Object> c : campaigns) {
                    try {
                        sendBatch(c, perCampaign);
                    } catch (Exception e) {
                        System.out.println("Campaign " + c.get("id") + " batch failed: " + e.getMessage());
                    }
                }
            }
            jdbc.update("""
                    update campaigns c set c.status = 'COMPLETED', c.completed_at = ?, c.updated_at = ?
                    where c.status = 'RUNNING' and not exists (
                      select 1 from campaign_recipients r where r.campaign_id = c.id and r.status in ('QUEUED', 'SENDING'))""", now(), now());
        } catch (Exception e) {
            System.out.println("Campaign sender tick failed: " + e.getMessage());
        } finally {
            running.set(false);
        }
    }

    // =========================================================

    private record Account(String phoneNumberId, String token) {
    }

    private void sendBatch(Map<String, Object> c, int limit) {
        Long campaignId = ((Number) c.get("id")).longValue();
        Long orgId = ((Number) c.get("organization_id")).longValue();

        if (accessControlService.isOrganizationBlocked(orgId)) {
            pause(campaignId, "Organization service is suspended");
            return;
        }
        if (!accessControlService.isPathAllowed(orgId, "/api/campaigns")) {
            pause(campaignId, "Campaigns are turned off for this organization");
            return;
        }
        List<Map<String, Object>> tpl = jdbc.queryForList(
                "select name, language, category, status, components from whatsapp_templates where id = ?", c.get("template_id"));
        if (tpl.isEmpty() || !"APPROVED".equals(tpl.get(0).get("status"))) {
            pause(campaignId, "Template is " + (tpl.isEmpty() ? "missing" : tpl.get(0).get("status")) + " at Meta");
            return;
        }
        Map<String, Object> template = tpl.get(0);
        List<Map<String, Object>> acc = jdbc.queryForList("""
                select phone_number_id, access_token from whatsapp_numbers
                where organization_id = ? and phone_number_id is not null and access_token is not null and access_token <> ''
                order by case when status = 'ACTIVE' then 0 else 1 end, id limit 1""", orgId);
        if (acc.isEmpty()) {
            pause(campaignId, "No connected WhatsApp number");
            return;
        }
        Account account = new Account((String) acc.get(0).get("phone_number_id"), (String) acc.get(0).get("access_token"));

        JsonNode params = readJson((String) c.get("parameter_values"));
        JsonNode audience = readJson((String) c.get("audience_filter"));
        boolean optedInOnly = !"OPTED_IN_AND_UNKNOWN".equals(audience.path("consent").asText());
        JsonNode components = readJson((String) template.get("components"));
        String category = (String) template.get("category");

        // Wallet: Meta reports delivery (and the wallet is charged) a little after sending,
        // so messages already sent but not yet charged are reserved here.
        Map<String, BigDecimal> priceCache = new HashMap<>();
        BigDecimal available = availableBalance(orgId, priceCache);

        List<Map<String, Object>> batch = jdbc.queryForList("""
                select id, contact_id, phone_number, attempts from campaign_recipients
                where campaign_id = ? and status = 'QUEUED' and (next_attempt_at is null or next_attempt_at <= ?)
                order by id limit ?""", campaignId, now(), limit);

        int processed = 0;
        for (Map<String, Object> r : batch) {
            if (processed++ % 10 == 0 && !"RUNNING".equals(campaignStatus(campaignId))) {
                return;
            }
            Long rid = ((Number) r.get("id")).longValue();
            if (jdbc.update("""
                    update campaign_recipients set status = 'SENDING', attempts = attempts + 1, next_attempt_at = ?
                    where id = ? and status = 'QUEUED'""", now(), rid) == 0) {
                continue;
            }
            int attempt = ((Number) r.get("attempts")).intValue() + 1;
            Long contactId = ((Number) r.get("contact_id")).longValue();
            String phone = (String) r.get("phone_number");

            Map<String, Object> contact = contactData(orgId, contactId, params);
            String consent = Objects.toString(contact.get("marketing_status"), "UNKNOWN");
            if ("OPTED_OUT".equals(consent) || (optedInOnly && !"OPTED_IN".equals(consent))) {
                jdbc.update("""
                        update campaign_recipients set status = 'SKIPPED_OPTED_OUT', error_message = ? where id = ?""",
                        "OPTED_OUT".equals(consent) ? "Opted out before sending" : "Not opted in", rid);
                continue;
            }
            BigDecimal price = price(orgId, category, phone, priceCache);
            if (available.subtract(price).signum() < 0) {
                release(rid);
                pause(campaignId, "Wallet balance used up. Recharge the wallet and resume.");
                return;
            }

            ObjectNode payload;
            String renderedBody;
            try {
                payload = buildPayload(template, components, params, (String) c.get("header_media_url"), contact, phone);
                renderedBody = renderBody(components, params, contact);
            } catch (Exception e) {
                fail(rid, "BUILD", e.getMessage());
                continue;
            }

            try {
                String res = restClient.post()
                        .uri(URI.create(base() + "/" + account.phoneNumberId() + "/messages"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + account.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(payload.toString())
                        .retrieve()
                        .body(String.class);
                String wamid = objectMapper.readTree(res == null ? "{}" : res).path("messages").path(0).path("id").asText("");
                jdbc.update("""
                        update campaign_recipients set status = 'SENT', whatsapp_message_id = ?, sent_at = ?, error_code = null, error_message = null
                        where id = ?""", wamid.isBlank() ? null : wamid, now(), rid);
                available = available.subtract(price);
                storeInInbox(orgId, contactId, campaignId, wamid, renderedBody, (String) c.get("header_media_url"), category, rid);
            } catch (RestClientResponseException e) {
                handleMetaError(campaignId, orgId, contactId, rid, attempt, e);
                if (!"RUNNING".equals(campaignStatus(campaignId))) {
                    return;
                }
            } catch (Exception e) {
                retryOrFail(rid, attempt, "NETWORK", "Could not reach Meta");
            }
        }
    }

    /** Balance + credit limit - price of campaign messages sent in the last day but not charged yet. */
    private BigDecimal availableBalance(Long orgId, Map<String, BigDecimal> cache) {
        Map<String, Object> wallet = walletService.summary(orgId);
        BigDecimal available = ((BigDecimal) wallet.get("balance")).add((BigDecimal) wallet.get("creditLimit"));
        List<Map<String, Object>> pending = jdbc.queryForList("""
                select r.phone_number, t.category from campaign_recipients r
                join campaigns c on c.id = r.campaign_id
                join whatsapp_templates t on t.id = c.template_id
                where r.organization_id = ? and r.status = 'SENT' and r.whatsapp_message_id is not null and r.sent_at > ?
                  and not exists (select 1 from wallet_transactions x where x.whatsapp_message_id = r.whatsapp_message_id)""",
                orgId, Timestamp.valueOf(LocalDateTime.now().minusDays(1)));
        for (Map<String, Object> p : pending) {
            available = available.subtract(price(orgId, (String) p.get("category"), (String) p.get("phone_number"), cache));
        }
        return available;
    }

    private BigDecimal price(Long orgId, String category, String phone, Map<String, BigDecimal> cache) {
        String key = category + "|" + (phone == null ? "" : phone.substring(0, Math.min(7, phone.length())));
        return cache.computeIfAbsent(key, k -> {
            WalletService.Rate rate = walletService.resolveRate(orgId, phone, category);
            return rate == null || rate.sellPrice() == null ? BigDecimal.ZERO : rate.sellPrice();
        });
    }

    // =========================================================
    // PAYLOAD
    // =========================================================

    private ObjectNode buildPayload(Map<String, Object> template, JsonNode components, JsonNode params, String headerMedia,
                                    Map<String, Object> contact, String phone) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("messaging_product", "whatsapp");
        root.put("recipient_type", "individual");
        root.put("to", phone);
        root.put("type", "template");
        ObjectNode t = root.putObject("template");
        t.put("name", (String) template.get("name"));
        t.putObject("language").put("code", (String) template.get("language"));
        ArrayNode comps = t.putArray("components");

        String headerFormat = "";
        for (JsonNode c : components) {
            if ("HEADER".equalsIgnoreCase(c.path("type").asText())) {
                headerFormat = c.path("format").asText("TEXT").toUpperCase(Locale.ROOT);
            }
        }
        switch (headerFormat) {
            case "IMAGE", "VIDEO", "DOCUMENT" -> {
                String kind = headerFormat.toLowerCase(Locale.ROOT);
                ObjectNode p = comps.addObject().put("type", "header").putArray("parameters").addObject();
                p.put("type", kind);
                p.putObject(kind).put("link", headerMedia);
            }
            case "TEXT" -> {
                if (CampaignService.headerHasVariable(components)) {
                    comps.addObject().put("type", "header").putArray("parameters").addObject()
                            .put("type", "text").put("text", value(params.path("header"), contact));
                }
            }
            default -> { }
        }

        JsonNode body = params.path("body");
        if (body.isArray() && !body.isEmpty()) {
            int needed = bodyVariableCount(components);
            ArrayNode bp = comps.addObject().put("type", "body").putArray("parameters");
            for (int i = 0; i < needed && i < body.size(); i++) {
                bp.addObject().put("type", "text").put("text", value(body.get(i), contact));
            }
        }

        for (Integer idx : CampaignService.urlButtonsWithVariable(components)) {
            JsonNode bv = null;
            for (JsonNode b : params.path("buttons")) {
                if (b.path("index").asInt(-1) == idx) {
                    bv = b;
                }
            }
            comps.addObject().put("type", "button").put("sub_type", "url").put("index", String.valueOf(idx))
                    .putArray("parameters").addObject().put("type", "text").put("text", value(bv, contact));
        }
        if (comps.isEmpty()) {
            t.remove("components");
        }
        return root;
    }

    /** Body text with values filled in, for the Inbox. */
    private String renderBody(JsonNode components, JsonNode params, Map<String, Object> contact) {
        String text = "";
        for (JsonNode c : components) {
            if ("BODY".equalsIgnoreCase(c.path("type").asText())) {
                text = c.path("text").asText("");
            }
        }
        JsonNode body = params.path("body");
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\\{\\s*(\\d+)\\s*}}").matcher(text);
        while (m.find()) {
            int i = Integer.parseInt(m.group(1)) - 1;
            String v = i >= 0 && i < body.size() ? value(body.get(i), contact) : m.group();
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(v));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static int bodyVariableCount(JsonNode components) {
        for (JsonNode c : components) {
            if ("BODY".equalsIgnoreCase(c.path("type").asText())) {
                return (int) WhatsAppTemplateService.variables(c.path("text").asText("")).stream().distinct().count();
            }
        }
        return 0;
    }

    /** Value of one variable for one contact. Meta rejects empty values, new lines, tabs and 4+ spaces. */
    private static String value(JsonNode v, Map<String, Object> contact) {
        if (v == null || v.isMissingNode() || v.isNull()) {
            return "-";
        }
        String result;
        if ("FIELD".equalsIgnoreCase(v.path("source").asText())) {
            Object raw = contact.get(v.path("field").asText());
            result = raw == null ? "" : String.valueOf(raw);
            if (result.isBlank()) {
                result = v.path("fallback").asText("");
            }
        } else {
            result = v.path("value").asText("");
        }
        result = result.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {4,}", "   ").trim();
        return result.isEmpty() ? "-" : (result.length() > 1000 ? result.substring(0, 1000) : result);
    }

    /** Contact values used by variables. Order totals are read from the orders table only when needed. */
    private Map<String, Object> contactData(Long orgId, Long contactId, JsonNode params) {
        Map<String, Object> row = jdbc.queryForMap(
                "select name, profile_name, phone_number, email, marketing_status from contacts where id = ? and organization_id = ?",
                contactId, orgId);
        Map<String, Object> m = new HashMap<>();
        String name = Objects.toString(row.get("name"), "");
        String phone = Objects.toString(row.get("phone_number"), "");
        if (name.isBlank() || name.equals(phone)) {
            name = Objects.toString(row.get("profile_name"), "");
        }
        m.put("name", name.equals(phone) ? "" : name);
        m.put("phone", phone);
        m.put("email", row.get("email"));
        m.put("marketing_status", row.get("marketing_status"));
        String json = params.toString();
        if (json.contains("totalOrders") || json.contains("totalSpent") || json.contains("lastOrderDate")) {
            Map<String, Object> o = jdbc.queryForMap("""
                    select count(*) as n, coalesce(sum(total_amount), 0) as spent, max(created_at) as last_at
                    from orders where organization_id = ? and contact_id = ? and status <> 'CANCELLED'""", orgId, contactId);
            m.put("totalOrders", ((Number) o.get("n")).longValue());
            m.put("totalSpent", ((BigDecimal) o.get("spent")).setScale(2, RoundingMode.HALF_UP).toPlainString());
            Object last = o.get("last_at");
            m.put("lastOrderDate", last == null ? "" : last.toString().substring(0, 10));
        }
        return m;
    }

    // =========================================================
    // ERRORS
    // =========================================================

    private void handleMetaError(Long campaignId, Long orgId, Long contactId, Long rid, int attempt, RestClientResponseException e) {
        String code = "HTTP" + e.getStatusCode().value();
        String message = "Request failed";
        try {
            JsonNode err = objectMapper.readTree(e.getResponseBodyAsString()).path("error");
            code = err.path("code").asText(code);
            String details = err.path("error_data").path("details").asText("");
            message = err.path("message").asText(message) + (details.isBlank() ? "" : ": " + details);
        } catch (Exception ignored) {
            // keep defaults
        }
        if (PAUSE_CODES.contains(code)) {
            release(rid);
            pause(campaignId, "Meta: " + truncate(message, 400) + " (code " + code + ")");
            return;
        }
        if ("131050".equals(code)) {
            fail(rid, code, "Customer stopped marketing messages");
            consentService.change(orgId, contactId, MarketingConsentStatus.OPTED_OUT, ConsentSource.META_131050,
                    "Meta 131050 when sending campaign " + campaignId, "send:" + rid, null);
            return;
        }
        if (RETRY_CODES.contains(code) || e.getStatusCode().is5xxServerError()) {
            retryOrFail(rid, attempt, code, message);
            return;
        }
        fail(rid, code, message);
    }

    private void retryOrFail(Long rid, int attempt, String code, String message) {
        if (attempt >= MAX_ATTEMPTS) {
            fail(rid, code, message + " (after " + attempt + " attempts)");
            return;
        }
        long delaySeconds = 30L * (1L << (attempt - 1));
        jdbc.update("""
                update campaign_recipients set status = 'QUEUED', next_attempt_at = ?, error_code = ?, error_message = ? where id = ?""",
                Timestamp.valueOf(LocalDateTime.now().plusSeconds(delaySeconds)), truncate(code, 30), truncate(message, 1000), rid);
    }

    private void fail(Long rid, String code, String message) {
        jdbc.update("""
                update campaign_recipients set status = 'FAILED', failed_at = ?, error_code = ?, error_message = ? where id = ?""",
                now(), truncate(code, 30), truncate(message, 1000), rid);
    }

    /** Puts a claimed recipient back without counting the attempt. */
    private void release(Long rid) {
        jdbc.update("""
                update campaign_recipients set status = 'QUEUED', attempts = greatest(attempts - 1, 0), next_attempt_at = null
                where id = ? and status = 'SENDING'""", rid);
    }

    private void pause(Long campaignId, String reason) {
        jdbc.update("""
                update campaigns set status = 'PAUSED', paused_reason = ?, updated_at = ? where id = ? and status = 'RUNNING'""",
                truncate(reason, 500), now(), campaignId);
    }

    private String campaignStatus(Long campaignId) {
        List<String> s = jdbc.queryForList("select status from campaigns where id = ?", String.class, campaignId);
        return s.isEmpty() ? "" : s.get(0);
    }

    // =========================================================
    // INBOX
    // =========================================================

    private void storeInInbox(Long orgId, Long contactId, Long campaignId, String wamid, String text, String mediaUrl,
                              String category, Long rid) {
        try {
            tx.executeWithoutResult(s -> {
                Contact contact = contactRepository.findByIdAndOrganizationId(contactId, orgId).orElse(null);
                if (contact == null) {
                    return;
                }
                Conversation conversation = conversationRepository.findByOrganizationIdAndContactId(orgId, contactId)
                        .orElseGet(() -> {
                            Conversation c = new Conversation();
                            c.setOrganization(contact.getOrganization());
                            c.setContact(contact);
                            c.setStatus("OPEN");
                            c.setLastMessageAt(LocalDateTime.now());
                            return conversationRepository.save(c);
                        });
                Message m = new Message();
                m.setOrganization(contact.getOrganization());
                m.setConversation(conversation);
                m.setDirection("OUTGOING");
                m.setMessageType("TEMPLATE");
                m.setMessageText(text);
                if (mediaUrl != null && !mediaUrl.isBlank()) {
                    m.setMediaUrl(mediaUrl);
                }
                m.setWhatsappMessageId(wamid == null || wamid.isBlank() ? null : wamid);
                m.setDeliveryStatus("SENT");
                m.setRead(true);
                m.setCategory(category);
                m.setCampaignId(campaignId);
                Message saved = messageRepository.save(m);
                jdbc.update("update campaign_recipients set message_id = ? where id = ?", saved.getId(), rid);
            });
        } catch (Exception e) {
            System.out.println("Campaign message not stored in inbox: " + e.getMessage());
        }
    }

    // =========================================================

    private JsonNode readJson(String json) {
        try {
            return json == null ? objectMapper.createObjectNode() : objectMapper.readTree(json);
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }

    private String base() {
        String v = graphApiUrl == null ? "" : graphApiUrl.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v + "/" + graphApiVersion;
    }

    private static String truncate(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }

    private static Timestamp now() {
        return Timestamp.valueOf(LocalDateTime.now());
    }
}
