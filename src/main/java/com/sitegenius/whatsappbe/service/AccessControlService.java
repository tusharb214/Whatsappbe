package com.sitegenius.whatsappbe.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.AntPathMatcher;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Answers "may this organization / user use the platform, and which features are off?".
 *
 * Nothing is hard-coded: features, and the API / page paths they control, come from
 * platform_features (defined by the super admin). With no features defined, nothing
 * is restricted. Results are cached for 30 seconds; super admin changes clear the cache.
 */
@Service
public class AccessControlService {

    private static final long TTL_MS = 30_000;
    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    public record Feature(long id, String code, String name, List<String> apiPatterns,
                          List<String> uiPaths, boolean defaultEnabled) {
    }

    private record Cached<T>(T value, long at) {
        boolean fresh() {
            return System.currentTimeMillis() - at < TTL_MS;
        }
    }

    private final JdbcTemplate jdbc;

    private volatile Cached<List<Feature>> features;
    private final Map<Long, Cached<String>> orgStatus = new ConcurrentHashMap<>();
    private final Map<Long, Cached<String>> userStatus = new ConcurrentHashMap<>();
    private final Map<Long, Cached<Map<Long, Boolean>>> overrides = new ConcurrentHashMap<>();

    public AccessControlService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // =========================================================
    // ACCOUNT STATUS
    // =========================================================

    /** SUSPENDED or REJECTED organizations cannot use the platform. */
    public boolean isOrganizationBlocked(Long organizationId) {
        if (organizationId == null) {
            return false;
        }
        String status = orgStatus(organizationId);
        return "SUSPENDED".equals(status) || "REJECTED".equals(status);
    }

    /**
     * @return a message when this user must be stopped, otherwise null.
     * Super admins are never blocked by an organization.
     */
    public String blockReason(Long userId, Long organizationId, boolean superAdmin) {
        if (userId != null && "INACTIVE".equals(userStatus(userId))) {
            return "Your user account has been disabled. Contact your administrator.";
        }
        if (!superAdmin && isOrganizationBlocked(organizationId)) {
            return "SUSPENDED".equals(orgStatus(organizationId))
                    ? "Your organization's service is suspended. Contact SiteGenius support."
                    : "Your organization is not approved. Contact SiteGenius support.";
        }
        return null;
    }

    // =========================================================
    // FEATURES
    // =========================================================

    /** False when a feature that is OFF for this organization covers the path. */
    public boolean isPathAllowed(Long organizationId, String path) {
        if (organizationId == null || path == null) {
            return true;
        }
        for (Feature f : blockedFeatures(organizationId)) {
            for (String pattern : f.apiPatterns()) {
                if (MATCHER.match(pattern, path)) {
                    return false;
                }
            }
        }
        return true;
    }

    public List<Feature> blockedFeatures(Long organizationId) {
        List<Feature> blocked = new ArrayList<>();
        if (organizationId == null) {
            return blocked;
        }
        Map<Long, Boolean> orgOverrides = overrides(organizationId);
        for (Feature f : features()) {
            boolean enabled = orgOverrides.getOrDefault(f.id(), f.defaultEnabled());
            if (!enabled) {
                blocked.add(f);
            }
        }
        return blocked;
    }

    public List<String> blockedUiPaths(Long organizationId) {
        List<String> paths = new ArrayList<>();
        for (Feature f : blockedFeatures(organizationId)) {
            paths.addAll(f.uiPaths());
        }
        return paths;
    }

    /** Call after any super admin change. */
    public void evictAll() {
        features = null;
        orgStatus.clear();
        userStatus.clear();
        overrides.clear();
    }

    // =========================================================
    // CACHED LOOKUPS
    // =========================================================

    private List<Feature> features() {
        Cached<List<Feature>> c = features;
        if (c != null && c.fresh()) {
            return c.value();
        }
        List<Feature> list = jdbc.query(
                "select id, code, name, api_patterns, ui_paths, default_enabled from platform_features where active = 1",
                (rs, i) -> new Feature(
                        rs.getLong("id"),
                        rs.getString("code"),
                        rs.getString("name"),
                        lines(rs.getString("api_patterns")),
                        lines(rs.getString("ui_paths")),
                        rs.getBoolean("default_enabled")));
        features = new Cached<>(list, System.currentTimeMillis());
        return list;
    }

    private Map<Long, Boolean> overrides(Long organizationId) {
        Cached<Map<Long, Boolean>> c = overrides.get(organizationId);
        if (c != null && c.fresh()) {
            return c.value();
        }
        Map<Long, Boolean> map = new HashMap<>();
        jdbc.query("select feature_id, enabled from organization_features where organization_id = ?",
                rs -> {
                    map.put(rs.getLong("feature_id"), rs.getBoolean("enabled"));
                },
                organizationId);
        overrides.put(organizationId, new Cached<>(map, System.currentTimeMillis()));
        return map;
    }

    private String orgStatus(Long organizationId) {
        Cached<String> c = orgStatus.get(organizationId);
        if (c != null && c.fresh()) {
            return c.value();
        }
        List<String> rows = jdbc.queryForList("select status from organizations where id = ?", String.class, organizationId);
        String status = rows.isEmpty() ? null : rows.get(0);
        orgStatus.put(organizationId, new Cached<>(status, System.currentTimeMillis()));
        return status;
    }

    private String userStatus(Long userId) {
        Cached<String> c = userStatus.get(userId);
        if (c != null && c.fresh()) {
            return c.value();
        }
        List<String> rows = jdbc.queryForList("select status from users where id = ?", String.class, userId);
        String status = rows.isEmpty() ? null : rows.get(0);
        userStatus.put(userId, new Cached<>(status, System.currentTimeMillis()));
        return status;
    }

    static List<String> lines(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        for (String line : text.split("[\\r\\n,]+")) {
            String v = line.trim();
            if (!v.isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }
}
