package com.sitegenius.whatsappbe.config;

import com.sitegenius.whatsappbe.security.FeatureAccessFilter;
import com.sitegenius.whatsappbe.security.JwtAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final FeatureAccessFilter featureAccessFilter;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter,
                          FeatureAccessFilter featureAccessFilter) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.featureAccessFilter = featureAccessFilter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http)
            throws Exception {

        // When authenticated user does not have required role
        AccessDeniedHandler forbiddenHandler =
                (request, response, accessDeniedException) -> {

                    response.sendError(
                            403,
                            "Access Denied"
                    );
                };

        http
                // Disable CSRF because we are using JWT
                .csrf(csrf -> csrf.disable())

                // Enable CORS
                .cors(cors -> {})

                // JWT based authentication = stateless
                .sessionManagement(session ->
                        session.sessionCreationPolicy(
                                SessionCreationPolicy.STATELESS
                        )
                )

                // Handle authorization errors
                .exceptionHandling(exception ->
                        exception
                                .accessDeniedHandler(forbiddenHandler)
                )

                .authorizeHttpRequests(auth -> auth

                        // Spring's internal error forward (/error).
                        // Without this, any 400/404/409/500 thrown by a
                        // controller or service reaches the browser as 403.
                        // This does NOT open any API endpoint.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/error").permitAll()

                        // Swagger
                        .requestMatchers(
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/v3/api-docs/**"
                        ).permitAll()


                        // Public authentication endpoints
                        .requestMatchers(
                                "/api/auth/login",
                                "/api/auth/signup"
                        ).permitAll()

                        .requestMatchers(
                                "/api/webhook/whatsapp",
                                "/api/webhook/razorpay/**",
                                // Shopify webhooks: protected by the store's HMAC signature
                                "/api/webhooks/shopify/**",
                                // Wallet recharges: protected by SiteGenius' Razorpay webhook signature
                                "/api/webhooks/platform-razorpay"
                        ).permitAll()


                        // SUPER_ADMIN can create Organization Admin
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/users/organization/*/admin"
                        ).hasRole("SUPER_ADMIN")

                        // Only ADMIN can create users/agents
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/users"
                        ).hasRole("ADMIN")

                        // Remaining API endpoints require login
                        .requestMatchers(
                                "/api/**"
                        ).authenticated()

                        // Everything else requires authentication
                        .anyRequest().authenticated()
                )

                // JWT filter
                .addFilterBefore(
                        jwtAuthenticationFilter,
                        UsernamePasswordAuthenticationFilter.class
                )
                // Super admin control: features turned off for the organization -> 403
                .addFilterAfter(
                        featureAccessFilter,
                        JwtAuthenticationFilter.class
                );

        return http.build();
    }
}
