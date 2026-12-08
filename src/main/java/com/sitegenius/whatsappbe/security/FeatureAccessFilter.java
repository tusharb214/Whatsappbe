package com.sitegenius.whatsappbe.security;

import com.sitegenius.whatsappbe.service.AccessControlService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Blocks API calls that belong to a feature the super admin turned OFF
 * for the caller's organization (403). Super admins are never blocked.
 * Which paths belong to which feature is data (platform_features.api_patterns).
 */
@Component
public class FeatureAccessFilter extends OncePerRequestFilter {

    private final AccessControlService accessControlService;

    public FeatureAccessFilter(AccessControlService accessControlService) {
        this.accessControlService = accessControlService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        String path = request.getRequestURI();
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();

        if (path.startsWith("/api/")
                && !path.startsWith("/api/auth/")
                && !path.equals("/api/me/access")
                && auth != null
                && auth.getDetails() instanceof JwtAuthenticationDetails details
                && details.getOrganizationId() != null
                && auth.getAuthorities().stream().noneMatch(a -> "ROLE_SUPER_ADMIN".equals(a.getAuthority()))
                && !accessControlService.isPathAllowed(details.getOrganizationId(), path)) {

            response.setStatus(403);
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"status\":403,\"code\":\"FEATURE_DISABLED\",\"message\":"
                            + "\"This feature is not enabled for your account. Contact SiteGenius support.\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
