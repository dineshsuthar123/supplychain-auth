package com.supplychain.productservice.service;

import com.supplychain.productservice.dto.*;
import com.supplychain.productservice.entity.User;
import com.supplychain.productservice.entity.Tenant;
import com.supplychain.productservice.repository.UserRepository;
import com.supplychain.productservice.repository.TenantRepository;
import com.supplychain.productservice.exception.RegistrationConflictException;
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuthService {

    private final UserRepository userRepository;
    private final JwtService jwtService;
    private final TenantRepository tenantRepository;
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    @Value("${supplyprint.auth.allow-self-service-operator-roles:false}")
    private boolean allowSelfServiceOperatorRoles;

    public List<String> registrationRoles() {
        return allowSelfServiceOperatorRoles ? List.of("USER", "MANUFACTURER", "VERIFIER") : List.of("USER");
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        log.info("Registering new user: {}", request.getEmail());

        // Validate unique constraints
        if (userRepository.existsByEmail(request.getEmail())) {
            throw new RegistrationConflictException();
        }
        if (userRepository.existsByUsername(request.getUsername())) {
            throw new RegistrationConflictException();
        }
        if (request.getWalletAddress() != null && userRepository.existsByWalletAddress(request.getWalletAddress())) {
            throw new RegistrationConflictException();
        }

        // Validate role
        String requestedRole = request.getRole() != null ? request.getRole().toUpperCase(Locale.ROOT) : "USER";
        String role = registrationRoles().contains(requestedRole) ? requestedRole : "USER";

        // Create user
        Tenant tenant = tenantRepository.save(new Tenant(request.getCompany() != null && !request.getCompany().isBlank() ? request.getCompany() + "-" + UUID.randomUUID() : request.getUsername() + "-" + UUID.randomUUID()));
        User user = User.builder()
                .tenantId(tenant.getId())
                .email(request.getEmail())
                .username(request.getUsername())
                .passwordHash(passwordEncoder.encode(request.getPassword()))
                .displayName(request.getDisplayName() != null ? request.getDisplayName() : request.getUsername())
                .company(request.getCompany())
                .role(role)
                .walletAddress(request.getWalletAddress())
                .enabled(true)
                .emailVerified(false)
                .build();

        user = userRepository.save(user);
        log.info("User registered successfully: id={}", user.getId());

        return generateAuthResponse(user);
    }

    @Transactional(timeout = 10)
    public AuthResponse login(LoginRequest request) {
        log.info("Login attempt for: {}", request.getEmailOrUsername());

        User user = userRepository.findForSessionUpdateByIdentity(request.getEmailOrUsername())
                .orElseThrow(() -> new BadCredentialsException("Invalid credentials"));

        if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            log.warn("Invalid password for user: {}", user.getEmail());
            throw new BadCredentialsException("Invalid credentials");
        }

        if (!user.isEnabled()) {
            throw new DisabledException("Account is disabled");
        }

        // Update last login
        user.setLastLoginAt(Instant.now());
        userRepository.save(user);

        log.info("Login successful for user: id={}", user.getId());
        return generateAuthResponse(user);
    }

    public String generateNonce(String walletAddress) {
        throw new UnsupportedOperationException("Wallet authentication is disabled until server-side signature verification is implemented");
    }

    public AuthResponse loginWithWallet(SiweLoginRequest request) {
        throw new UnsupportedOperationException("Wallet authentication is disabled until server-side signature verification is implemented");
    }

    @Transactional(timeout = 10)
    public AuthResponse refreshToken(String refreshToken) {
        log.info("Refreshing token");

        UUID userId;
        try {
            var claims = jwtService.parseToken(refreshToken);
            if (!"refresh".equals(claims.get("type", String.class)) || claims.getSubject() == null) {
                throw new BadCredentialsException("Invalid refresh token");
            }
            userId = UUID.fromString(claims.getSubject());
        } catch (JwtException | IllegalArgumentException invalidToken) {
            throw new BadCredentialsException("Invalid refresh token", invalidToken);
        }
        User user = userRepository.findForSessionUpdateById(userId)
                .orElseThrow(() -> new BadCredentialsException("Invalid refresh token"));

        if (!user.isEnabled()) {
            throw new DisabledException("Account is disabled");
        }
        if (user.getRefreshTokenHash() == null || user.getRefreshTokenExpiresAt() == null ||
                !user.getRefreshTokenExpiresAt().isAfter(Instant.now()) || !matchesRefreshToken(refreshToken, user.getRefreshTokenHash())) {
            throw new BadCredentialsException("Refresh token has been rotated or expired");
        }

        // Generate new tokens (rotation)
        return generateAuthResponse(user);
    }

    @Transactional(timeout = 10)
    public void logout(UUID userId) {
        log.info("Logging out user: {}", userId);
        User user = userRepository.findForSessionUpdateById(userId).orElse(null);
        if (user != null) {
            user.setRefreshTokenHash(null);
            user.setRefreshTokenExpiresAt(null);
            userRepository.save(user);
        }
    }

    public Optional<User> getCurrentUser(String token) {
        UUID userId;
        try {
            userId = jwtService.getUserIdFromToken(token);
        } catch (JwtException | IllegalArgumentException invalidToken) {
            return Optional.empty();
        }
        return userRepository.findById(userId);
    }

    private AuthResponse generateAuthResponse(User user) {
        String accessToken = jwtService.generateAccessToken(user.getId(), user.getTenantId(), user.getEmail(), user.getRole());
        String refreshToken = jwtService.generateRefreshToken(user.getId(), user.getTenantId());

        // Refresh tokens contain a random JTI. Hash the entire high-entropy token;
        // BCrypt's password cost and 72-byte input limit are unnecessary here.
        user.setRefreshTokenHash(RefreshTokenDigest.hash(refreshToken));
        user.setRefreshTokenExpiresAt(Instant.now().plusMillis(jwtService.getRefreshTokenExpirationMs()));
        userRepository.save(user);

        return AuthResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .tokenType("Bearer")
                .expiresIn(jwtService.getAccessTokenExpirationSeconds())
                .user(AuthResponse.UserDto.builder()
                        .id(user.getId())
                        .tenantId(user.getTenantId())
                        .email(user.getEmail())
                        .username(user.getUsername())
                        .displayName(user.getDisplayName())
                        .company(user.getCompany())
                        .role(user.getRole())
                        .walletAddress(user.getWalletAddress())
                        .emailVerified(user.isEmailVerified())
                        .build())
                .build();
    }

    private boolean matchesRefreshToken(String token, String storedHash) {
        if (storedHash.startsWith(RefreshTokenDigest.PREFIX)) {
            return RefreshTokenDigest.matches(token, storedHash);
        }
        // Existing sessions migrate on their next successful rotation.
        return storedHash.startsWith("$2") && passwordEncoder.matches(token, storedHash);
    }
}
