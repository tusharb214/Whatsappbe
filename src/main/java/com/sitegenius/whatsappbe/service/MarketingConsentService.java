package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.sitegenius.whatsappbe.enums.ConsentSource;
import com.sitegenius.whatsappbe.enums.MarketingConsentStatus;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;

/**
 * WhatsApp marketing consent per contact (contacts.marketing_status) with a full
 * audit trail (marketing_consent_events, insert-only).
 *
 * Sources:
 *  - admin buttons on the Contacts page (ADMIN = opt out, ADMIN_OPT_IN = opt in),
 *  - CSV import (CSV_IMPORT),
 *  - the customer on WhatsApp: STOP / START keywords and the template opt-out button,
 *  - Meta error 131050 (customer stopped marketing messages), from the campaign sender.
 *
 * Keywords and confirmation replies are platform settings entered by the super admin.
 */
@Service
public class MarketingConsentService {

    public enum Action { NONE, OPTED_OUT, OPTED_IN }

    private final JdbcTemplate jdbc;
    private final PlatformSettingsService settings;
    private final TransactionTemplate txNew;

    public MarketingConsentService(JdbcTemplate jdbc, PlatformSettingsService settings, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.txNew = new TransactionTemplate(tm);
        this.txNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // =========================================================
    // CHANGE STATUS (all sources go through here)
    // =========================================================

    /**
     * Applies a consent change and records it. externalEventId (e.g. the WhatsApp
     * message id) makes a repeated webhook a no-op. Returns the resulting status.
     */
    public String change(Long organizationId, Long contactId, MarketingConsentStatus requested, ConsentSource source,
                         String consentText, String externalEventId, LocalDateTime occurredAt) {
        Map<String, Object> contact = contactRow(organizationId, contactId);
        String previous = Objects.toString(contact.get("marketing_status"), MarketingConsentStatus.UNKNOWN.name());
        String resulting = requested.name();
        String result = previous.equals(resulting) ? "NO_CHANGE" : "APPLIED";
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        Timestamp when = occurredAt == null ? now : Timestamp.valueOf(occurredAt);

        try {
            txNew.executeWithoutResult(s -> {
                jdbc.update("""
                        insert into marketing_consent_events
                          (organization_id, contact_id, previous_status, requested_status, resulting_status, source, result,
                           external_event_id, consent_text, occurred_at, received_at)
                        values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        organizationId, contactId, previous, requested.name(), resulting, source.name(), result,
                        blankToNull(externalEventId), truncate(consentText, 1000), when, now);
                if ("APPLIED".equals(result)) {
                    jdbc.update("""
                            update contacts
                            set marketing_status = ?, marketing_consent_source = ?,
                                marketing_opt_in_at  = case when ? = 'OPTED_IN'  then ? else marketing_opt_in_at end,
                                marketing_opt_out_at = case when ? = 'OPTED_OUT' then ? else marketing_opt_out_at end,
                                updated_at = ?
                            where id = ? and organization_id = ?""",
                            resulting, source.name(), resulting, when, resulting, when, now, contactId, organizationId);
                }
            });
        } catch (DuplicateKeyException duplicate) {
            return previous; // same external event already recorded
        }
        return resulting;
    }

    /** Contacts page: admin marks a contact opted in / opted out (or back to unknown is not allowed). */
    public Map<String, Object> adminChange(Long organizationId, Long contactId, String status, String note, Long userId) {
        MarketingConsentStatus requested;
        try {
            requested = MarketingConsentStatus.valueOf(status == null ? "" : status.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw bad("Status must be OPTED_IN or OPTED_OUT");
        }
        if (requested == MarketingConsentStatus.UNKNOWN) {
            throw bad("Status must be OPTED_IN or OPTED_OUT");
        }
        String text = (requested == MarketingConsentStatus.OPTED_IN ? "Marked opted-in" : "Marked opted-out")
                + " by user " + userId + (note == null || note.isBlank() ? "" : ": " + note.trim());
        change(organizationId, contactId, requested,
                requested == MarketingConsentStatus.OPTED_IN ? ConsentSource.ADMIN_OPT_IN : ConsentSource.ADMIN,
                text, null, null);
        return statusOf(organizationId, contactId);
    }

    // =========================================================
    // INCOMING WHATSAPP MESSAGES
    // =========================================================

    /**
     * Checks an incoming message for STOP / START keywords or a tap on the marketing
     * opt-out button. Returns what happened so the caller can skip automation.
     */
    public Action handleIncoming(Long organizationId, Long contactId, String messageType, JsonNode message,
                                 String messageText, String whatsappMessageId) {
        String type = messageType == null ? "" : messageType.toLowerCase(Locale.ROOT);
        String tapped = null;
        if ("button".equals(type)) {
            tapped = message.path("button").path("text").asText(message.path("button").path("payload").asText(""));
        } else if ("interactive".equals(type)) {
            tapped = message.path("interactive").path("button_reply").path("title").asText("");
        }

        Set<String> stop = keywords(PlatformSettingsService.CONSENT_STOP_KEYWORDS, PlatformSettingsService.FALLBACK_STOP_KEYWORDS);
        Set<String> start = keywords(PlatformSettingsService.CONSENT_START_KEYWORDS, PlatformSettingsService.FALLBACK_START_KEYWORDS);

        if (tapped != null && !tapped.isBlank() && stop.contains(normalize(tapped))) {
            change(organizationId, contactId, MarketingConsentStatus.OPTED_OUT, ConsentSource.TEMPLATE_OPT_OUT_BUTTON,
                    "Tapped \"" + tapped.trim() + "\"", whatsappMessageId, null);
            return Action.OPTED_OUT;
        }
        if (!"text".equals(type) || messageText == null) {
            return Action.NONE;
        }
        String text = normalize(messageText);
        if (stop.contains(text)) {
            change(organizationId, contactId, MarketingConsentStatus.OPTED_OUT, ConsentSource.WHATSAPP_STOP,
                    "Replied \"" + messageText.trim() + "\"", whatsappMessageId, null);
            return Action.OPTED_OUT;
        }
        if (start.contains(text)) {
            change(organizationId, contactId, MarketingConsentStatus.OPTED_IN, ConsentSource.WHATSAPP_START,
                    "Replied \"" + messageText.trim() + "\"", whatsappMessageId, null);
            return Action.OPTED_IN;
        }
        return Action.NONE;
    }

    /** Confirmation text to send back, or null when the super admin left it empty. */
    public String replyFor(Action action) {
        String key = action == Action.OPTED_OUT ? PlatformSettingsService.CONSENT_STOP_REPLY
                : action == Action.OPTED_IN ? PlatformSettingsService.CONSENT_START_REPLY : null;
        if (key == null) {
            return null;
        }
        String v = settings.get(key);
        return v == null || v.isBlank() ? null : v.trim();
    }

    // =========================================================
    // READ
    // =========================================================

    /** Consent status of every contact of the organization (for the Contacts page). */
    public List<Map<String, Object>> listForOrganization(Long organizationId) {
        return jdbc.query("""
                select id, marketing_status, marketing_consent_source, marketing_opt_in_at, marketing_opt_out_at
                from contacts where organization_id = ?""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contactId", rs.getLong("id"));
            m.put("status", rs.getString("marketing_status"));
            m.put("source", rs.getString("marketing_consent_source"));
            m.put("optInAt", ts(rs.getTimestamp("marketing_opt_in_at")));
            m.put("optOutAt", ts(rs.getTimestamp("marketing_opt_out_at")));
            return m;
        }, organizationId);
    }

    public Map<String, Object> statusOf(Long organizationId, Long contactId) {
        Map<String, Object> c = contactRow(organizationId, contactId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contactId", contactId);
        m.put("status", c.get("marketing_status"));
        m.put("source", c.get("marketing_consent_source"));
        m.put("optInAt", c.get("marketing_opt_in_at") == null ? null : c.get("marketing_opt_in_at").toString());
        m.put("optOutAt", c.get("marketing_opt_out_at") == null ? null : c.get("marketing_opt_out_at").toString());
        m.put("history", jdbc.query("""
                select previous_status, resulting_status, source, result, consent_text, occurred_at
                from marketing_consent_events where organization_id = ? and contact_id = ?
                order by id desc limit 50""", (rs, i) -> {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("previousStatus", rs.getString("previous_status"));
            h.put("resultingStatus", rs.getString("resulting_status"));
            h.put("source", rs.getString("source"));
            h.put("result", rs.getString("result"));
            h.put("text", rs.getString("consent_text"));
            h.put("occurredAt", ts(rs.getTimestamp("occurred_at")));
            return h;
        }, organizationId, contactId));
        return m;
    }

    // =========================================================

    private Map<String, Object> contactRow(Long organizationId, Long contactId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select id, marketing_status, marketing_consent_source, marketing_opt_in_at, marketing_opt_out_at
                from contacts where id = ? and organization_id = ?""", contactId, organizationId);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Contact not found");
        }
        return rows.get(0);
    }

    private Set<String> keywords(String key, String fallback) {
        String v = settings.get(key);
        String list = v == null || v.isBlank() ? fallback : v;
        Set<String> out = new HashSet<>();
        for (String k : list.split("[,\\n]")) {
            String n = normalize(k);
            if (!n.isEmpty()) {
                out.add(n);
            }
        }
        return out;
    }

    private static String normalize(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    private static String ts(Timestamp t) {
        return t == null ? null : t.toLocalDateTime().toString();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String truncate(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
