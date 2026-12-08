package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WhatsApp message templates per organization (table whatsapp_templates).
 *
 *  - sync: imports every template of the organization's WhatsApp Business Account from Meta
 *  - create: validates against Meta's rules, uploads a header sample if needed, submits to Meta
 *  - delete: removes it at Meta (row kept as DELETED when a campaign used it)
 *  - status webhook (message_template_status_update): APPROVED / REJECTED / PAUSED ...
 *
 * Uses the organization's own WhatsApp number (WABA id + access token). Tokens are never logged.
 */
@Service
public class WhatsAppTemplateService {

    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([^{}\\s]+)\\s*}}");
    private static final Pattern OPT_OUT_TEXT = Pattern.compile("(?i).*(stop|unsubscribe).*");
    private static final int MAX_PAGES = 20;
    private static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024;
    private static final long MAX_VIDEO_BYTES = 16L * 1024 * 1024;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final RestClient restClient = RestClient.builder().build();

    @Value("${whatsapp.meta.graph-api-url:https://graph.facebook.com}")
    private String graphApiUrl;

    @Value("${whatsapp.meta.graph-api-version:v23.0}")
    private String graphApiVersion;

    @Value("${whatsapp.meta.app-id:}")
    private String appId;

    @Value("${app.upload.dir:uploads}")
    private String uploadDir;

    @Value("${app.public-base-url:}")
    private String publicBaseUrl;

    public WhatsAppTemplateService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    // =========================================================
    // ACCOUNT
    // =========================================================

    private record Account(Long numberId, String wabaId, String token) {
    }

    private Account account(Long organizationId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select id, waba_id, access_token from whatsapp_numbers
                where organization_id = ? and waba_id is not null and waba_id <> ''
                  and access_token is not null and access_token <> ''
                order by case when status = 'ACTIVE' then 0 else 1 end, id
                limit 1""", organizationId);
        if (rows.isEmpty()) {
            throw bad("Connect a WhatsApp number first (WhatsApp page).");
        }
        Map<String, Object> r = rows.get(0);
        return new Account(((Number) r.get("id")).longValue(), String.valueOf(r.get("waba_id")), (String) r.get("access_token"));
    }

    // =========================================================
    // LIST / GET
    // =========================================================

    public List<Map<String, Object>> list(Long organizationId, String status, String category) {
        StringBuilder sql = new StringBuilder("""
                select id, meta_template_id, name, language, category, status, rejected_reason, quality_rating,
                       header_format, body_param_count, has_marketing_opt_out, components, last_synced_at, updated_at, created_at
                from whatsapp_templates where organization_id = ?""");
        List<Object> args = new ArrayList<>(List.of(organizationId));
        if (status != null && !status.isBlank()) {
            sql.append(" and status = ?");
            args.add(status.trim().toUpperCase(Locale.ROOT));
        } else {
            sql.append(" and status <> 'DELETED'");
        }
        if (category != null && !category.isBlank()) {
            sql.append(" and category = ?");
            args.add(category.trim().toUpperCase(Locale.ROOT));
        }
        sql.append(" order by coalesce(updated_at, created_at) desc, id desc");
        return jdbc.query(sql.toString(), (rs, i) -> row(rs), args.toArray());
    }

    public Map<String, Object> get(Long organizationId, Long id) {
        List<Map<String, Object>> rows = jdbc.query("""
                select id, meta_template_id, name, language, category, status, rejected_reason, quality_rating,
                       header_format, body_param_count, has_marketing_opt_out, components, last_synced_at, updated_at, created_at
                from whatsapp_templates where organization_id = ? and id = ?""", (rs, i) -> row(rs), organizationId, id);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Template not found");
        }
        return rows.get(0);
    }

    private Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("metaTemplateId", rs.getString("meta_template_id"));
        m.put("name", rs.getString("name"));
        m.put("language", rs.getString("language"));
        m.put("category", rs.getString("category"));
        m.put("status", rs.getString("status"));
        m.put("rejectedReason", rs.getString("rejected_reason"));
        m.put("qualityRating", rs.getString("quality_rating"));
        m.put("headerFormat", rs.getString("header_format"));
        m.put("bodyParamCount", rs.getInt("body_param_count"));
        m.put("hasMarketingOptOut", rs.getBoolean("has_marketing_opt_out"));
        // Plain Java lists/maps (not JsonNode): the HTTP layer uses a different
        // Jackson version and would otherwise serialize JsonNode as a bean.
        try {
            Object parsed = objectMapper.readValue(rs.getString("components"), Object.class);
            m.put("components", parsed instanceof List<?> ? parsed : List.of());
        } catch (Exception e) {
            m.put("components", List.of());
        }
        m.put("lastSyncedAt", ts(rs.getTimestamp("last_synced_at")));
        m.put("updatedAt", ts(rs.getTimestamp("updated_at") != null ? rs.getTimestamp("updated_at") : rs.getTimestamp("created_at")));
        return m;
    }

    // =========================================================
    // SYNC FROM META
    // =========================================================

    public Map<String, Object> sync(Long organizationId) {
        Account acc = account(organizationId);
        URI uri = UriComponentsBuilder
                .fromUriString(base() + "/" + acc.wabaId() + "/message_templates")
                .queryParam("fields", "id,name,language,category,status,rejected_reason,quality_score,components")
                .queryParam("limit", 100)
                .encode().build().toUri();

        Set<String> seen = new HashSet<>();
        int saved = 0;
        int pages = 0;
        JsonNode page = get(uri, acc.token());
        while (page != null && pages++ < MAX_PAGES) {
            for (JsonNode t : page.path("data")) {
                upsertFromMeta(organizationId, acc, t);
                seen.add(t.path("name").asText() + "|" + t.path("language").asText());
                saved++;
            }
            String next = page.path("paging").path("next").asText("");
            page = next.isBlank() ? null : get(URI.create(next), acc.token());
        }

        // Templates deleted at Meta: keep the row (campaigns may point to it), mark DELETED.
        int removed = 0;
        for (Map<String, Object> r : jdbc.queryForList(
                "select id, name, language from whatsapp_templates where organization_id = ? and waba_id = ? and status <> 'DELETED'",
                organizationId, acc.wabaId())) {
            if (!seen.contains(r.get("name") + "|" + r.get("language"))) {
                jdbc.update("update whatsapp_templates set status = 'DELETED', updated_at = ? where id = ?", now(), r.get("id"));
                removed++;
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("synced", saved);
        m.put("markedDeleted", removed);
        m.put("message", saved + " templates synced from Meta" + (removed > 0 ? ", " + removed + " no longer at Meta" : "") + ".");
        return m;
    }

    private void upsertFromMeta(Long organizationId, Account acc, JsonNode t) {
        JsonNode components = t.path("components").isArray() ? t.path("components") : objectMapper.createArrayNode();
        Timestamp now = now();
        jdbc.update("""
                insert into whatsapp_templates
                  (organization_id, whatsapp_number_id, waba_id, meta_template_id, name, language, category, status,
                   rejected_reason, quality_rating, header_format, body_param_count, has_marketing_opt_out, components,
                   last_synced_at, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on duplicate key update whatsapp_number_id = values(whatsapp_number_id), meta_template_id = values(meta_template_id),
                  category = values(category), status = values(status), rejected_reason = values(rejected_reason),
                  quality_rating = values(quality_rating), header_format = values(header_format),
                  body_param_count = values(body_param_count), has_marketing_opt_out = values(has_marketing_opt_out),
                  components = values(components), last_synced_at = values(last_synced_at), updated_at = values(last_synced_at)""",
                organizationId, acc.numberId(), acc.wabaId(), t.path("id").asText(null),
                t.path("name").asText(), t.path("language").asText(), upper(t.path("category").asText("MARKETING")),
                upper(t.path("status").asText("PENDING")), rejectedReason(t.path("rejected_reason").asText(null)),
                textOrNull(t.path("quality_score").path("score")), headerFormat(components), bodyParamCount(components),
                hasOptOut(components), components.toString(), now, now);
    }

    // =========================================================
    // STATUS WEBHOOK
    // =========================================================

    /**
     * Webhook field "message_template_status_update". entry.id is the WABA id.
     * value: {event, message_template_id, message_template_name, message_template_language, reason}
     */
    public void applyStatusUpdate(String wabaId, JsonNode value) {
        String event = upper(value.path("event").asText(""));
        if (event.isBlank()) {
            return;
        }
        String metaId = value.path("message_template_id").asText("");
        String name = value.path("message_template_name").asText("");
        String language = value.path("message_template_language").asText("");
        String reason = rejectedReason(value.path("reason").asText(null));
        int n = 0;
        if (!metaId.isBlank()) {
            n = jdbc.update("""
                    update whatsapp_templates set status = ?, rejected_reason = ?, updated_at = ?
                    where waba_id = ? and meta_template_id = ?""", event, reason, now(), wabaId, metaId);
        }
        if (n == 0 && !name.isBlank()) {
            jdbc.update("""
                    update whatsapp_templates set status = ?, rejected_reason = ?, updated_at = ?,
                           meta_template_id = coalesce(meta_template_id, nullif(?, ''))
                    where waba_id = ? and name = ? and (? = '' or language = ?)""",
                    event, reason, now(), metaId, wabaId, name, language, language);
        }
    }

    // =========================================================
    // CREATE
    // =========================================================

    public record ButtonRequest(String type, String text, String url, String urlExample, String phoneNumber) {
    }

    public record CreateRequest(String name, String language, String category,
                                String headerFormat, String headerText, String headerExample, String headerMediaUrl,
                                String body, List<String> bodyExamples,
                                String footer,
                                List<ButtonRequest> buttons) {
    }

    public Map<String, Object> create(Long organizationId, CreateRequest r) {
        if (r == null) {
            throw bad("Nothing to create");
        }
        String name = r.name() == null ? "" : r.name().trim();
        if (!name.matches("^[a-z0-9_]{1,512}$")) {
            throw bad("Name: lowercase letters, numbers and _ only (e.g. diwali_offer_2026)");
        }
        String language = r.language() == null ? "" : r.language().trim();
        if (!language.matches("^[a-z]{2,3}(_[A-Z]{2})?$")) {
            throw bad("Language must be a Meta language code like en, en_US, hi or mr");
        }
        String category = upper(r.category());
        if (!category.equals("MARKETING") && !category.equals("UTILITY")) {
            throw bad("Category must be MARKETING or UTILITY");
        }
        Integer exists = jdbc.queryForObject("""
                select count(*) from whatsapp_templates where organization_id = ? and name = ? and language = ? and status <> 'DELETED'""",
                Integer.class, organizationId, name, language);
        if (exists != null && exists > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A template with this name and language already exists");
        }

        Account acc = account(organizationId);
        ArrayNode components = objectMapper.createArrayNode();

        // ---- header ----
        String headerFormat = r.headerFormat() == null || r.headerFormat().isBlank() ? "NONE" : upper(r.headerFormat());
        switch (headerFormat) {
            case "NONE" -> { }
            case "TEXT" -> {
                String text = required(r.headerText(), "Header text");
                if (text.length() > 60) {
                    throw bad("Header text can be at most 60 characters");
                }
                List<String> vars = variables(text);
                if (vars.size() > 1 || (vars.size() == 1 && !vars.get(0).equals("1"))) {
                    throw bad("Header text can have only one variable, {{1}}");
                }
                ObjectNode h = components.addObject().put("type", "HEADER").put("format", "TEXT").put("text", text);
                if (!vars.isEmpty()) {
                    h.putObject("example").putArray("header_text").add(required(r.headerExample(), "Header sample value"));
                }
            }
            case "IMAGE", "VIDEO" -> {
                String handle = uploadSample(acc, required(r.headerMediaUrl(), "Header sample " + headerFormat.toLowerCase()), headerFormat);
                components.addObject().put("type", "HEADER").put("format", headerFormat)
                        .putObject("example").putArray("header_handle").add(handle);
            }
            default -> throw bad("Header must be NONE, TEXT, IMAGE or VIDEO");
        }

        // ---- body ----
        String body = required(r.body(), "Body");
        if (body.length() > 1024) {
            throw bad("Body can be at most 1024 characters");
        }
        List<String> vars = variables(body);
        for (int i = 0; i < vars.size(); i++) {
            if (!vars.get(i).equals(String.valueOf(i + 1))) {
                throw bad("Body variables must be {{1}}, {{2}}, ... in order, without gaps");
            }
        }
        String trimmed = body.trim();
        if (trimmed.startsWith("{{") || trimmed.endsWith("}}")) {
            throw bad("Body cannot start or end with a variable; add text before/after it");
        }
        ObjectNode bodyNode = components.addObject().put("type", "BODY").put("text", body);
        if (!vars.isEmpty()) {
            List<String> examples = r.bodyExamples() == null ? List.of() : r.bodyExamples();
            if (examples.size() < vars.size() || examples.subList(0, vars.size()).stream().anyMatch(e -> e == null || e.isBlank())) {
                throw bad("Give a sample value for every body variable");
            }
            ArrayNode row = bodyNode.putObject("example").putArray("body_text").addArray();
            for (int i = 0; i < vars.size(); i++) {
                row.add(examples.get(i).trim());
            }
        }

        // ---- footer ----
        if (r.footer() != null && !r.footer().isBlank()) {
            String footer = r.footer().trim();
            if (footer.length() > 60) {
                throw bad("Footer can be at most 60 characters");
            }
            if (!variables(footer).isEmpty()) {
                throw bad("Footer cannot have variables");
            }
            components.addObject().put("type", "FOOTER").put("text", footer);
        }

        // ---- buttons (quick replies grouped first, as Meta requires) ----
        List<ButtonRequest> buttons = r.buttons() == null ? List.of() : r.buttons();
        if (buttons.size() > 10) {
            throw bad("At most 10 buttons");
        }
        if (!buttons.isEmpty()) {
            ArrayNode arr = components.addObject().put("type", "BUTTONS").putArray("buttons");
            List<ButtonRequest> ordered = new ArrayList<>();
            buttons.stream().filter(b -> "QUICK_REPLY".equals(upper(b.type()))).forEach(ordered::add);
            buttons.stream().filter(b -> !"QUICK_REPLY".equals(upper(b.type()))).forEach(ordered::add);
            int urls = 0, phones = 0;
            for (ButtonRequest b : ordered) {
                String type = upper(b.type());
                String text = required(b.text(), "Button text");
                if (text.length() > 25) {
                    throw bad("Button text can be at most 25 characters: " + text);
                }
                switch (type) {
                    case "QUICK_REPLY" -> arr.addObject().put("type", "QUICK_REPLY").put("text", text);
                    case "URL" -> {
                        if (++urls > 2) {
                            throw bad("At most 2 website buttons");
                        }
                        String url = required(b.url(), "Button URL");
                        if (!url.startsWith("https://") && !url.startsWith("http://")) {
                            throw bad("Button URL must start with https://");
                        }
                        ObjectNode u = arr.addObject().put("type", "URL").put("text", text).put("url", url);
                        List<String> uv = variables(url);
                        if (!uv.isEmpty()) {
                            if (uv.size() > 1 || !url.endsWith("{{1}}")) {
                                throw bad("A website button can have one variable, {{1}}, at the end of the URL");
                            }
                            u.putArray("example").add(required(b.urlExample(), "Sample full URL for the button"));
                        }
                    }
                    case "PHONE_NUMBER" -> {
                        if (++phones > 1) {
                            throw bad("Only one call button");
                        }
                        String phone = required(b.phoneNumber(), "Button phone number").replaceAll("[\\s-]", "");
                        if (!phone.matches("^\\+[1-9][0-9]{6,15}$")) {
                            throw bad("Phone number must be in international format, e.g. +919876543210");
                        }
                        arr.addObject().put("type", "PHONE_NUMBER").put("text", text).put("phone_number", phone);
                    }
                    default -> throw bad("Button type must be QUICK_REPLY, URL or PHONE_NUMBER");
                }
            }
        }

        // ---- submit ----
        ObjectNode request = objectMapper.createObjectNode();
        request.put("name", name);
        request.put("language", language);
        request.put("category", category);
        request.set("components", components);
        JsonNode created = post(URI.create(base() + "/" + acc.wabaId() + "/message_templates"), acc.token(), request);

        Timestamp now = now();
        jdbc.update("""
                insert into whatsapp_templates
                  (organization_id, whatsapp_number_id, waba_id, meta_template_id, name, language, category, status,
                   header_format, body_param_count, has_marketing_opt_out, components, last_synced_at, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on duplicate key update meta_template_id = values(meta_template_id), category = values(category),
                  status = values(status), rejected_reason = null, header_format = values(header_format),
                  body_param_count = values(body_param_count), has_marketing_opt_out = values(has_marketing_opt_out),
                  components = values(components), last_synced_at = values(last_synced_at), updated_at = values(last_synced_at)""",
                organizationId, acc.numberId(), acc.wabaId(), created.path("id").asText(null), name, language,
                upper(created.path("category").asText(category)), upper(created.path("status").asText("PENDING")),
                headerFormat(components), bodyParamCount(components), hasOptOut(components), components.toString(), now, now);

        Long id = jdbc.queryForObject(
                "select id from whatsapp_templates where organization_id = ? and waba_id = ? and name = ? and language = ?",
                Long.class, organizationId, acc.wabaId(), name, language);
        return get(organizationId, id);
    }

    // =========================================================
    // DELETE
    // =========================================================

    public void delete(Long organizationId, Long id) {
        Map<String, Object> t = get(organizationId, id);
        Account acc = account(organizationId);
        if (!"DELETED".equals(t.get("status"))) {
            UriComponentsBuilder b = UriComponentsBuilder
                    .fromUriString(base() + "/" + acc.wabaId() + "/message_templates")
                    .queryParam("name", t.get("name"));
            if (t.get("metaTemplateId") != null) {
                b.queryParam("hsm_id", t.get("metaTemplateId"));
            }
            try {
                restClient.delete().uri(b.encode().build().toUri())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + acc.token())
                        .retrieve().body(String.class);
            } catch (RestClientResponseException e) {
                String msg = metaError(e);
                if (!msg.toLowerCase(Locale.ROOT).contains("not found") && !msg.contains("(code 100)")) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Meta: " + msg);
                }
            }
        }
        Integer used = jdbc.queryForObject("select count(*) from campaigns where template_id = ?", Integer.class, id);
        Integer mapped = jdbc.queryForObject("select count(*) from order_notification_templates where template_id = ?", Integer.class, id);
        if ((used != null && used > 0) || (mapped != null && mapped > 0)) {
            jdbc.update("update whatsapp_templates set status = 'DELETED', updated_at = ? where id = ?", now(), id);
        } else {
            jdbc.update("delete from whatsapp_templates where id = ? and organization_id = ?", id, organizationId);
        }
    }

    // =========================================================
    // HEADER SAMPLE UPLOAD (Meta resumable upload API)
    // =========================================================

    /** Uploads one of our own uploaded files as the template header sample; returns Meta's handle. */
    private String uploadSample(Account acc, String fileUrl, String format) {
        if (appId == null || appId.isBlank()) {
            throw bad("META_APP_ID is not set on the server, so header media cannot be uploaded");
        }
        Path file = localUpload(fileUrl, format);
        String mime = mimeType(file, format);
        long size;
        byte[] bytes;
        try {
            size = Files.size(file);
            long max = "VIDEO".equals(format) ? MAX_VIDEO_BYTES : MAX_IMAGE_BYTES;
            if (size > max) {
                throw bad("Header sample is too large (max " + (max / 1024 / 1024) + " MB)");
            }
            bytes = Files.readAllBytes(file);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw bad("Could not read the uploaded file");
        }

        URI session = UriComponentsBuilder.fromUriString(base() + "/" + appId + "/uploads")
                .queryParam("file_name", file.getFileName().toString())
                .queryParam("file_length", size)
                .queryParam("file_type", mime)
                .encode().build().toUri();
        JsonNode started = post(session, acc.token(), objectMapper.createObjectNode());
        String uploadId = started.path("id").asText("");
        if (uploadId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Meta did not start the upload");
        }
        try {
            String res = restClient.post()
                    .uri(URI.create(base() + "/" + uploadId))
                    .header(HttpHeaders.AUTHORIZATION, "OAuth " + acc.token())
                    .header("file_offset", "0")
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(bytes)
                    .retrieve()
                    .body(String.class);
            String handle = objectMapper.readTree(res).path("h").asText("");
            if (handle.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Meta did not return an upload handle");
            }
            return handle;
        } catch (RestClientResponseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Meta upload: " + metaError(e));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Meta upload failed");
        }
    }

    /** Only files uploaded to this platform (…/uploads/images|videos/<file>). */
    private Path localUpload(String fileUrl, String format) {
        String base = trimSlash(publicBaseUrl == null ? "" : publicBaseUrl);
        String prefix = base + "/uploads/";
        if (base.isEmpty() || !fileUrl.startsWith(prefix)) {
            throw bad("Upload the header sample with the upload button first");
        }
        String rest = fileUrl.substring(prefix.length());
        String[] parts = rest.split("/");
        String folder = "VIDEO".equals(format) ? "videos" : "images";
        if (parts.length != 2 || !parts[0].equals(folder) || !parts[1].matches("^[A-Za-z0-9._-]+$") || parts[1].contains("..")) {
            throw bad("Header sample must be an uploaded " + format.toLowerCase());
        }
        Path p = Paths.get(uploadDir, folder, parts[1]).normalize();
        if (!Files.isRegularFile(p)) {
            throw bad("Uploaded file was not found on the server");
        }
        return p;
    }

    private static String mimeType(Path file, String format) {
        String n = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if ("VIDEO".equals(format)) {
            if (n.endsWith(".mp4")) return "video/mp4";
            if (n.endsWith(".3gp")) return "video/3gpp";
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Video sample must be .mp4 or .3gp");
        }
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Image sample must be .jpg or .png");
    }

    // =========================================================
    // META HTTP
    // =========================================================

    private JsonNode get(URI uri, String token) {
        try {
            String body = restClient.get().uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .retrieve().body(String.class);
            return objectMapper.readTree(body == null ? "{}" : body);
        } catch (RestClientResponseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Meta: " + metaError(e));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not reach Meta");
        }
    }

    private JsonNode post(URI uri, String token, JsonNode body) {
        try {
            String res = restClient.post().uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON).body(body.toString())
                    .retrieve().body(String.class);
            return objectMapper.readTree(res == null ? "{}" : res);
        } catch (RestClientResponseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Meta: " + metaError(e));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not reach Meta");
        }
    }

    /** Meta's own explanation (error_user_msg when present). Never includes our token. */
    private String metaError(RestClientResponseException e) {
        try {
            JsonNode err = objectMapper.readTree(e.getResponseBodyAsString()).path("error");
            String user = err.path("error_user_msg").asText("");
            String title = err.path("error_user_title").asText("");
            String msg = err.path("message").asText("request failed");
            String text = !user.isBlank() ? (title.isBlank() ? user : title + ": " + user) : msg;
            return text + " (code " + err.path("code").asText("?") + ")";
        } catch (Exception ex) {
            return "request failed (" + e.getStatusCode().value() + ")";
        }
    }

    // =========================================================
    // HELPERS
    // =========================================================

    static List<String> variables(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        Matcher m = VARIABLE.matcher(text);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    private static String headerFormat(JsonNode components) {
        for (JsonNode c : components) {
            if ("HEADER".equalsIgnoreCase(c.path("type").asText())) {
                return upper(c.path("format").asText("TEXT"));
            }
        }
        return null;
    }

    private static int bodyParamCount(JsonNode components) {
        for (JsonNode c : components) {
            if ("BODY".equalsIgnoreCase(c.path("type").asText())) {
                return (int) variables(c.path("text").asText("")).stream().distinct().count();
            }
        }
        return 0;
    }

    private static boolean hasOptOut(JsonNode components) {
        for (JsonNode c : components) {
            if ("BUTTONS".equalsIgnoreCase(c.path("type").asText())) {
                for (JsonNode b : c.path("buttons")) {
                    if ("QUICK_REPLY".equalsIgnoreCase(b.path("type").asText())
                            && OPT_OUT_TEXT.matcher(b.path("text").asText("")).matches()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String rejectedReason(String reason) {
        if (reason == null || reason.isBlank() || "NONE".equalsIgnoreCase(reason)) {
            return null;
        }
        return reason.length() > 255 ? reason.substring(0, 255) : reason;
    }

    private String base() {
        return trimSlash(graphApiUrl) + "/" + graphApiVersion;
    }

    private static String trimSlash(String s) {
        String v = s == null ? "" : s.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    private static String required(String v, String label) {
        if (v == null || v.isBlank()) {
            throw bad(label + " is required");
        }
        return v.trim();
    }

    private static String upper(String v) {
        return v == null ? "" : v.trim().toUpperCase(Locale.ROOT);
    }

    private static String textOrNull(JsonNode n) {
        return n == null || n.isMissingNode() || n.isNull() || n.asText("").isBlank() ? null : n.asText();
    }

    private static String ts(Timestamp t) {
        return t == null ? null : t.toLocalDateTime().toString();
    }

    private static Timestamp now() {
        return Timestamp.valueOf(LocalDateTime.now());
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
