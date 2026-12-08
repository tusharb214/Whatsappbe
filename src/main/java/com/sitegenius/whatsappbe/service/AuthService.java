package com.sitegenius.whatsappbe.service;

import com.sitegenius.whatsappbe.dto.auth.LoginRequest;
import com.sitegenius.whatsappbe.dto.auth.LoginResponse;
import com.sitegenius.whatsappbe.entity.User;
import com.sitegenius.whatsappbe.repository.UserRepository;
import com.sitegenius.whatsappbe.security.JwtService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import com.sitegenius.whatsappbe.dto.auth.SignupRequest;
import com.sitegenius.whatsappbe.dto.auth.SignupResponse;
import com.sitegenius.whatsappbe.entity.Organization;
import com.sitegenius.whatsappbe.entity.OrganizationStatus;
import com.sitegenius.whatsappbe.enums.Role;
import com.sitegenius.whatsappbe.repository.OrganizationRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Locale;




@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final OrganizationRepository organizationRepository;
    private final JdbcTemplate jdbcTemplate;

    public AuthService(
            UserRepository userRepository,
            OrganizationRepository organizationRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            JdbcTemplate jdbcTemplate) {

        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.jdbcTemplate = jdbcTemplate;
    }



    @Transactional
    public SignupResponse signup(SignupRequest request) {

        String email = request.getEmail()
                .trim()
                .toLowerCase(Locale.ROOT);

        String organizationName = request.getOrganizationName().trim();
        String name = request.getName().trim();

        if (userRepository.existsByEmail(email)
                || organizationRepository.existsByEmail(email)) {
            throw new IllegalArgumentException(
                    "This email is already registered."
            );
        }

        Organization organization = new Organization();
        organization.setName(organizationName);
        organization.setEmail(email);
        organization.setStatus(OrganizationStatus.PENDING);

        organization = organizationRepository.save(organization);

        User user = new User();
        user.setName(name);
        user.setEmail(email);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRole(Role.ADMIN);
        user.setOrganization(organization);
        user.setStatus(com.sitegenius.whatsappbe.entity.UserStatus.ACTIVE);

        user = userRepository.save(user);

        return new SignupResponse(
                "Account created successfully. Your organization is pending approval.",
                user.getId(),
                organization.getId(),
                user.getName(),
                user.getEmail(),
                user.getRole().name()
        );
    }

    public LoginResponse login(LoginRequest request) {

        String email = request.getEmail() == null
                ? ""
                : request.getEmail().trim().toLowerCase(Locale.ROOT);

        // Same message for unknown email and wrong password (401, not 500)
        User user = userRepository
                .findByEmail(email)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.UNAUTHORIZED, "Invalid email or password"));

        if (request.getPassword() == null
                || !passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
        }

        // Super admin control
        if (user.getStatus() == com.sitegenius.whatsappbe.entity.UserStatus.INACTIVE) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Your user account has been disabled. Contact your administrator.");
        }
        if (user.getRole() != Role.SUPER_ADMIN && user.getOrganization() != null) {
            // read with SQL: the organization is lazily loaded
            java.util.List<String> statuses = jdbcTemplate.queryForList(
                    "select status from organizations where id = ?", String.class, user.getOrganization().getId());
            String orgStatus = statuses.isEmpty() ? null : statuses.get(0);
            if ("SUSPENDED".equals(orgStatus)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Your organization's service is suspended. Contact SiteGenius support.");
            }
            if ("REJECTED".equals(orgStatus)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Your organization is not approved. Contact SiteGenius support.");
            }
        }

        // For "active users" on the super admin dashboard (never blocks login)
        try {
            jdbcTemplate.update("update users set last_login_at = ? where id = ?",
                    Timestamp.valueOf(LocalDateTime.now()), user.getId());
        } catch (Exception ignored) {
            // column missing before the migration: login still works
        }

        String token =
                jwtService.generateToken(user);

        Long organizationId = null;

        if (user.getOrganization() != null) {
            organizationId =
                    user.getOrganization().getId();
        }

        return new LoginResponse(
                token,
                user.getId(),
                user.getName(),
                user.getEmail(),
                user.getRole().name(),
                organizationId
        );
    }
}